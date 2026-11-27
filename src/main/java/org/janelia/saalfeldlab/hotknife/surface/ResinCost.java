package org.janelia.saalfeldlab.hotknife.surface;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import ij.process.ByteProcessor;
import net.imglib2.Cursor;
import net.imglib2.FinalInterval;
import net.imglib2.Interval;
import net.imglib2.RandomAccess;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.algorithm.gauss3.Gauss3;
import net.imglib2.converter.Converters;
import net.imglib2.img.Img;
import net.imglib2.img.array.ArrayImg;
import net.imglib2.img.array.ArrayImgs;
import net.imglib2.img.basictypeaccess.array.ByteArray;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.type.numeric.real.FloatType;
import net.imglib2.view.Views;

/**
 * Cost from {@link DagmarCost}, which detects the resin on both sides of a FIB-SEM slab. It works on 2D images,
 * so the tile is processed as slices along dimension 1, each spanning dimension 0 and the surface normal.
 * <p>
 * The cost is computed at full resolution in dimension 0 and then subsampled, and for every steps[1]-th slice;
 * steps[2] has to be 1. Raw intensity 0 means no data, the mask is ignored.
 */
public class ResinCost implements CostFunction {

	private final boolean normalize;
	private final boolean gauss;
	private final int bandSize;
	private final int minGradient;
	private final int slopeCorrXRange;
	private final float slopeCorrBandFactor;
	private final float maxSlope;
	private final float minSlope;
	private final int startThresh;
	private final int kernelSize;

	/**
	 * @param normalize contrast normalization and median before the cost computation, see {@link PreFilter}
	 * @param gauss smooth the cost along dimension 0 before subsampling it
	 * The remaining parameters are those of {@link DagmarCost}.
	 */
	public ResinCost(
			final boolean normalize,
			final boolean gauss,
			final int bandSize,
			final int minGradient,
			final int slopeCorrXRange,
			final float slopeCorrBandFactor,
			final float maxSlope,
			final float minSlope,
			final int startThresh,
			final int kernelSize) {

		this.normalize = normalize;
		this.gauss = gauss;
		this.bandSize = bandSize;
		this.minGradient = minGradient;
		this.slopeCorrXRange = slopeCorrXRange;
		this.slopeCorrBandFactor = slopeCorrBandFactor;
		this.maxSlope = maxSlope;
		this.minSlope = minSlope;
		this.startThresh = startThresh;
		this.kernelSize = kernelSize;
	}

	@Override
	public RandomAccessibleInterval<UnsignedByteType> compute(
			final RandomAccessibleInterval<UnsignedByteType> raw,
			final RandomAccessibleInterval<UnsignedByteType> mask,
			final int[] steps) {

		final Img<UnsignedByteType> cost = ArrayImgs.unsignedBytes(
				(long)Math.ceil((float)raw.dimension(0) / (float)steps[0]),
				(long)Math.ceil((float)raw.dimension(1) / (float)steps[1]),
				(long)Math.ceil((float)raw.dimension(2) / (float)steps[2]));

		final ExecutorService executorService = Executors.newFixedThreadPool(1); // runs out of threads otherwise
		try {
			for (int i = 0; i < raw.dimension(1); i += steps[1])
				costSlice(
						Views.zeroMin(Views.hyperSlice(raw, 1, i + raw.min(1))),
						Views.hyperSlice(cost, 1, i / steps[1]),
						steps[0],
						executorService);
		} catch (final Exception e) {
			throw new RuntimeException(e);
		} finally {
			executorService.shutdown();
		}

		return cost;
	}

	private void costSlice(
			final RandomAccessibleInterval<UnsignedByteType> slice,
			final RandomAccessibleInterval<UnsignedByteType> cost,
			final int step,
			final ExecutorService executorService) throws Exception {

		final ArrayImg<UnsignedByteType, ByteArray> sliceCopy = ArrayImgs.unsignedBytes(slice.dimension(0), slice.dimension(1));
		final RandomAccess<UnsignedByteType> sliceAccess = slice.randomAccess();
		final Cursor<UnsignedByteType> cc = sliceCopy.localizingCursor();
		while (cc.hasNext()) {
			cc.fwd();
			sliceAccess.setPosition(cc);
			cc.get().set(sliceAccess.get());
		}

		final DagmarCost costFn = new DagmarCost();
		costFn.setBandSize(bandSize);
		costFn.setMinGradient(minGradient);
		costFn.setSlopeCorrXRange(slopeCorrXRange);
		costFn.setSlopeCorrBandFactor(slopeCorrBandFactor);
		costFn.setMaxSlope(maxSlope);
		costFn.setMinSlope(minSlope);
		costFn.setStartThresh(startThresh);
		costFn.setKernelSize(kernelSize);

		final Interval originalInterval = new FinalInterval(slice.dimension(0), slice.dimension(1));
		final Interval interval = PreFilter.filter(
				new ByteProcessor((int)slice.dimension(0), (int)slice.dimension(1), sliceCopy.update(null).getCurrentStorageArray()),
				normalize);

		final RandomAccessibleInterval<FloatType> costSliceFullRes;

		if (interval != null) {
			// not completely empty (otherwise just stays black)

			// run on the cut-out area where there are actual images (influences cost function!)
			RandomAccessibleInterval<FloatType> costSliceFullResRaw =
					costFn.computeResin(Views.interval(sliceCopy, interval), true, false, executorService);

			if (gauss) {
				final double s = step;
				Gauss3.gauss(new double[] {Math.sqrt(s * s - 0.5 * 0.5), 0}, Views.extendBorder(costSliceFullResRaw), costSliceFullResRaw);
			}

			costSliceFullResRaw = Views.interval(
					Views.extendZero(Views.translate(costSliceFullResRaw, interval.min(0), interval.min(1))),
					originalInterval);

			// TODO? if an entire column is full of zeros, cost should be uniformly 255
			// right now: wherever the intensity is 0 the cost is 255
			costSliceFullRes = Converters.convertRAI(
					sliceCopy,
					costSliceFullResRaw,
					(i0, i1, o) -> { if (i0.get() == 0) o.set(255); else o.set(i1.get()); },
					new FloatType());
		} else {
			costSliceFullRes = Converters.convertRAI(sliceCopy, (i0, o) -> o.set(255), new FloatType());
		}

		final RandomAccess<UnsignedByteType> costAccess = cost.randomAccess();
		final Cursor<FloatType> csCur = Views.iterable(Views.subsample(costSliceFullRes, step, 1)).localizingCursor();
		while (csCur.hasNext()) {
			csCur.fwd();
			costAccess.setPosition(csCur);
			costAccess.get().set((int)csCur.get().get());
		}
	}
}
