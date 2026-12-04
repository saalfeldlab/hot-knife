package org.janelia.saalfeldlab.hotknife.surface;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import net.imglib2.view.composite.Composite;
import org.janelia.saalfeldlab.hotknife.InpaintMasked;
import org.janelia.saalfeldlab.hotknife.util.Transform;
import org.janelia.saalfeldlab.hotknife.util.Util;

import de.mpicbg.scf.mincostsurface.MinCostZSurface;
import ij.process.FloatProcessor;
import net.imglib2.Cursor;
import net.imglib2.IterableInterval;
import net.imglib2.RandomAccess;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.RealRandomAccess;
import net.imglib2.converter.Converters;
import net.imglib2.img.Img;
import net.imglib2.img.array.ArrayCursor;
import net.imglib2.img.array.ArrayImg;
import net.imglib2.img.array.ArrayImgs;
import net.imglib2.img.basictypeaccess.array.ByteArray;
import net.imglib2.img.basictypeaccess.array.FloatArray;
import net.imglib2.type.Type;
import net.imglib2.type.numeric.NumericType;
import net.imglib2.type.numeric.RealType;
import net.imglib2.type.numeric.integer.IntType;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.type.numeric.real.DoubleType;
import net.imglib2.type.numeric.real.FloatType;
import net.imglib2.util.Intervals;
import net.imglib2.util.RealSum;
import net.imglib2.view.Views;

/**
 * What all surface fits have in common: masking and inpainting of columns without data, the graph cut, and the
 * refinement, which flattens the cost with the prior surfaces and cuts a thin band around each of them.
 * <p>
 * Subclasses decide how to fit from scratch and how the prior surfaces flatten the cost.
 */
public abstract class AbstractSurfaceFit implements SurfaceFit {
	/* the band around a prior surface has room for this many maximum steps, in both directions */
	private static final int PADDING_STEPS = 2;

	private final int minPadding;
	private final Integer outOfBoundsCost;

	/**
	 * @param minPadding minimum of half the depth of the band around a prior surface, in pixels of cost
	 * @param outOfBoundsCost cost outside the volume, null to repeat the border
	 */
	protected AbstractSurfaceFit(final int minPadding, final Integer outOfBoundsCost) {
		this.minPadding = minPadding;
		this.outOfBoundsCost = outOfBoundsCost;
	}

	/**
	 * The inverse of flattening, which only moves the cost along the surface normal.
	 *
	 * @param priors the prior surfaces at one lateral position, in pixels of cost
	 * @param positions where each of the prior surfaces is in the flattened cost
	 * @param z position along the surface normal in the flattened cost
	 * @return the position in cost that is at z in the flattened cost
	 */
	protected abstract double costZ(double[] priors, double[] positions, double z);

	@Override
	public long padding(final int maxStepSize) {
		return Math.max(minPadding, Math.max(maxStepSize + 2, maxStepSize * PADDING_STEPS + 1));
	}

	@Override
	public <T extends RealType<T>> List<RandomAccessibleInterval<FloatType>> refine(
			final RandomAccessibleInterval<T> cost,
			final RandomAccessibleInterval<UnsignedByteType> mask,
			final List<HeightField> priors,
			final double[] scale,
			final int maxStepSize) {

		return refine(cost, mask, priors, scale, padding(maxStepSize), maxStepSize);
	}

	/**
	 * @param padding half the depth of the band around a prior surface, in pixels of cost
	 */
	public <T extends RealType<T>> List<RandomAccessibleInterval<FloatType>> refine(
			final RandomAccessibleInterval<T> cost,
			final RandomAccessibleInterval<UnsignedByteType> mask,
			final List<HeightField> priors,
			final double[] scale,
			final long padding,
			final int maxStepSize) {

		final int width = (int)mask.dimension(0);
		final int height = (int)mask.dimension(1);

		// the prior surfaces in pixels of cost, row by row on the interval of mask
		final double[][] heights = new double[priors.size()][width * height];
		final double[] positions = new double[priors.size()];
		for (int i = 0; i < positions.length; ++i) {
			final RealRandomAccess<DoubleType> prior = Transform.scaleAndShiftHeightField(
					Transform.scaleAndShiftHeightFieldValues(priors.get(i).heights, scale[2], 0),
					Arrays.copyOf(scale, 2)).realRandomAccess();
			for (int y = 0, k = 0; y < height; ++y) {
				prior.setPosition(mask.min(1) + y, 1);
				for (int x = 0; x < width; ++x, ++k) {
					prior.setPosition(mask.min(0) + x, 0);
					heights[i][k] = prior.get().getRealDouble();
				}
			}
			positions[i] = (priors.get(i).avg + 0.5) * scale[2] - 0.5;
		}

		final InpaintMasked.Replay inpaint = inpainting(mask);

		final List<RandomAccessibleInterval<FloatType>> heightFields = new ArrayList<>();
		for (int i = 0; i < positions.length; ++i)
			heightFields.add(calculateHeightField(cost, mask, inpaint, heights, positions, i, padding, maxStepSize));

		return heightFields;
	}

	/**
	 * Mask (0) all voxel z-columns with all equal cost.
	 */
	public static <T extends Type<T>> RandomAccessibleInterval<UnsignedByteType> costMask(final RandomAccessibleInterval<T> cost) {

		System.out.println(net.imglib2.util.Util.printInterval(cost));
		final ArrayImg<UnsignedByteType, ByteArray> mask = ArrayImgs.unsignedBytes(cost.dimension(0), cost.dimension(1));
		final T reference = net.imglib2.util.Util.getTypeFromInterval(cost).createVariable();
		final ArrayCursor<UnsignedByteType> maskCursor = mask.cursor();
		final long depth = cost.dimension(2);
		final Cursor<? extends Composite<T>> costCursor = Views.flatIterable(Views.collapse(cost)).cursor();
		while (maskCursor.hasNext()) {
			final UnsignedByteType maskValue = maskCursor.next();
			final Composite<T> costValue = costCursor.next();
			reference.set(costValue.get(0));
			for (long z = 1; z < depth; ++z) {
				if (!reference.valueEquals(costValue.get(z))) {
					maskValue.set(1);
					break;
				}
			}
		}
		return Views.translate(mask, cost.min(0), cost.min(1));
	}

	/**
	 * Set all values in slice that are 0 in mask to value.
	 * Ignores offsets and assumes that slice and mask have the same size.
	 */
	public static <T extends Type<T>, M extends NumericType<M>> void maskSlice(
			final RandomAccessibleInterval<T> slice,
			final RandomAccessibleInterval<M> mask,
			final T value) {

		final M zero = net.imglib2.util.Util.getTypeFromInterval(mask).createVariable();
		zero.setZero();

		final Cursor<M> maskCursor = Views.flatIterable(mask).cursor();
		final Cursor<T> sliceCursor = Views.flatIterable(slice).cursor();
		while (sliceCursor.hasNext()) {
			sliceCursor.fwd();
			if (maskCursor.next().valueEquals(zero))
				sliceCursor.get().set(value);
		}
	}

	public static <M extends RealType<M>> RandomAccessibleInterval<FloatType> inpaintCost(
			final RandomAccessibleInterval<FloatType> cost,
			final RandomAccessibleInterval<M> mask) {

		// all slices have the same mask
		final InpaintMasked.Replay inpaint = inpainting(mask);

		final ArrayList<ArrayImg<FloatType, FloatArray>> slices = new ArrayList<>();
		for (long z = cost.min(2); z <= cost.max(2); ++z) {
			final FloatProcessor fpSlice = Util.materialize(Views.hyperSlice(cost, 2, z));
			inpaint.run((float[])fpSlice.getPixels(), 0);
			slices.add(ArrayImgs.floats((float[])fpSlice.getPixels(), fpSlice.getWidth(), fpSlice.getHeight()));
		}

		final long[] min = new long[cost.numDimensions()];
		cost.min(min);
		return Views.translate(Views.stack(slices), min);
	}

	private static <M extends RealType<M>> InpaintMasked.Replay inpainting(final RandomAccessibleInterval<M> mask) {

		final boolean[] masked = new boolean[(int)Intervals.numElements(mask)];
		int i = 0;
		for (final M m : Views.flatIterable(mask))
			masked[i++] = m.getRealDouble() == 0;
		return new InpaintMasked.Replay(masked, (int)mask.dimension(0), (int)mask.dimension(1));
	}

	public static <M extends RealType<M>> RandomAccessibleInterval<FloatType> inpaintHeightField(
			final RandomAccessibleInterval<FloatType> heightField,
			final RandomAccessibleInterval<M> mask) {

		final FloatProcessor fpSlice = Util.materialize(heightField);
		final ArrayImg<FloatType, FloatArray> slice =
				ArrayImgs.floats(
						(float[])fpSlice.getPixels(),
						fpSlice.getWidth(),
						fpSlice.getHeight());
		maskSlice(slice, mask, new FloatType(Float.NaN));
		InpaintMasked.run(fpSlice);

		return Views.translate(
				slice,
				Intervals.minAsLongArray(mask));
	}

	/**
	 * @return the sum of values * weights and the sum of weights
	 */
	public static <T extends RealType<T>, M extends RealType<M>> double[] sumWeightedValues(
			final IterableInterval<T> values,
			final IterableInterval<M> weights) {

		final RealSum valueSum = new RealSum();
		final RealSum weightSum = new RealSum();

		final Cursor<M> weightsCursor = weights.cursor();
		final Cursor<T> valuesCursor = values.cursor();
		while (valuesCursor.hasNext()) {
			final double weight = weightsCursor.next().getRealDouble();
			weightSum.add(weight);
			valueSum.add(valuesCursor.next().getRealDouble() * weight);

			if (Double.isNaN(valuesCursor.get().getRealDouble()))
				System.out.println(weight);
		}
		return new double[]{valueSum.getSum(), weightSum.getSum()};
	}

	public static <T extends RealType<T>, M extends RealType<M>> double weightedAverage(
			final IterableInterval<T> values,
			final IterableInterval<M> weights) {

		final double[] sums = sumWeightedValues(values, weights);
		return sums[0] / sums[1];
	}

	/**
	 * {@link MinCostZSurface} sets the first voxel of its input to zero, which makes the top of the first column
	 * the cheapest position of the surface.
	 *
	 * @return a view of cost that cannot be written to, with its minimum at zero
	 */
	static <T extends RealType<T>> RandomAccessibleInterval<T> graphCutInput(final RandomAccessibleInterval<T> cost) {

		final RandomAccessibleInterval<T> zeroMin = Views.zeroMin(cost);
		return Converters.convert(zeroMin, (a, b) -> b.set(a), net.imglib2.util.Util.getTypeFromInterval(cost).createVariable());
	}

	/**
	 * Extract a single surface.
	 * <p>
	 * Stolen from https://github.com/JaneliaSciComp/SurfaceFit/blob/master/src/main/java/net/preibisch/surface/Test.java
	 *
	 * @param maxDz max delta z, default = 1, constraint on the surface altitude change from one pixel to another
	 * @return the height field, 1 for the first layer of cost
	 */
	public static <T extends RealType<T>> RandomAccessibleInterval<IntType> extractSurface(
			final RandomAccessibleInterval<T> cost,
			final int maxDz) {

		if (cost.numDimensions() != 3) {
			throw new AssertionError("number of dimensions = 3 required.");
		}

		final MinCostZSurface<T> zSurface = new MinCostZSurface<>();
		boolean succeeded = zSurface.Create_Surface_Graph(graphCutInput(cost), maxDz);
		succeeded &= zSurface.Process();

		if (!succeeded) {
			throw new IllegalStateException("Surface extraction did not succeed");
		}

		final Img<IntType> heightField = zSurface.get_Altitude_MapInt(1);
		return Views.translate(heightField, cost.min(0), cost.min(1));
	}

	/**
	 * Flatten a band of cost around a prior surface, cut it, and add the surface found in the band to the prior.
	 *
	 * @param cost covers the interval of mask
	 * @param mask serves as both mask and target interval (don't forget the offsets)
	 * @param inpaint fills the masked columns
	 * @param heights the prior surfaces in pixels of cost, row by row on the interval of mask
	 * @param positions of the flattened prior surfaces
	 * @param surface index of the prior surface to update
	 * @param padding half the depth of the band
	 */
	private <T extends RealType<T>, M extends RealType<M>> RandomAccessibleInterval<FloatType> calculateHeightField(
			final RandomAccessibleInterval<T> cost,
			final RandomAccessibleInterval<M> mask,
			final InpaintMasked.Replay inpaint,
			final double[][] heights,
			final double[] positions,
			final int surface,
			final long padding,
			final int maxStepSize) {

		final int width = (int)mask.dimension(0);
		final int height = (int)mask.dimension(1);
		final int depth = (int)(padding * 2);
		final long min = (long)Math.floor(positions[surface] - padding);

		final long start = System.currentTimeMillis();

		// the band, slice by slice: linear interpolation of each column of cost at the positions of the slices
		final float[] band = new float[width * height * depth];
		final RandomAccess<T> access = cost.randomAccess(cost);
		final double[] column = new double[heights.length];
		for (int y = 0, k = 0; y < height; ++y) {
			access.setPosition(mask.min(1) + y, 1);
			for (int x = 0; x < width; ++x, ++k) {
				access.setPosition(mask.min(0) + x, 0);
				for (int i = 0; i < column.length; ++i)
					column[i] = heights[i][k];

				// the upper value of one slice is the lower value of the next if the slices are one pixel apart
				long upper = Long.MIN_VALUE;
				double upperValue = 0;
				for (int s = 0; s < depth; ++s) {
					final double z = costZ(column, positions, min + s);
					final long lower = z < 0 ? (long)z - 1 : (long)z;
					final double w = z - lower;
					final double lowerValue = lower == upper ? upperValue : value(access, cost, lower);
					upper = lower + 1;
					upperValue = value(access, cost, upper);
					band[k + width * height * s] = (float)(lowerValue * (1.0 - w) + upperValue * w);
				}
			}
		}

		final long banded = System.currentTimeMillis();

		for (int s = 0; s < depth; ++s)
			inpaint.run(band, width * height * s);

		final long inpainted = System.currentTimeMillis();

		final RandomAccessibleInterval<IntType> heightFieldUpdate = extractSurface(
				Views.translate(ArrayImgs.floats(band, width, height, depth), mask.min(0), mask.min(1), min),
				maxStepSize);

		System.out.println("height field update " + net.imglib2.util.Util.printInterval(heightFieldUpdate) +
				": band " + (banded - start) + " ms, inpaint " + (inpainted - banded) +
				" ms, graph cut " + (System.currentTimeMillis() - inpainted) + " ms");

		// the height is where the slice of the cut was sampled
		final float[] updated = new float[width * height];
		int k = 0;
		for (final IntType update : Views.flatIterable(heightFieldUpdate)) {
			for (int i = 0; i < column.length; ++i)
				column[i] = heights[i][k];
			updated[k++] = (float)costZ(column, positions, min + update.get() - 1);
		}

		return inpaintHeightField(
				Views.translate(ArrayImgs.floats(updated, width, height), mask.min(0), mask.min(1)),
				mask);
	}

	/**
	 * @return the cost at z in the column of access, with the out-of-bounds rule of this fit
	 */
	private <T extends RealType<T>> double value(final RandomAccess<T> access, final RandomAccessibleInterval<T> cost, final long z) {

		if (z >= cost.min(2) && z <= cost.max(2))
			access.setPosition(z, 2);
		else if (outOfBoundsCost != null)
			return outOfBoundsCost;
		else
			access.setPosition(Math.max(cost.min(2), Math.min(cost.max(2), z)), 2);
		return access.get().getRealDouble();
	}
}
