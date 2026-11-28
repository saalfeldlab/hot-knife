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
import net.imglib2.RandomAccessible;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.RealRandomAccessible;
import net.imglib2.converter.Converters;
import net.imglib2.img.Img;
import net.imglib2.img.array.ArrayCursor;
import net.imglib2.img.array.ArrayImg;
import net.imglib2.img.array.ArrayImgs;
import net.imglib2.img.basictypeaccess.array.ByteArray;
import net.imglib2.img.basictypeaccess.array.FloatArray;
import net.imglib2.interpolation.randomaccess.NLinearInterpolatorFactory;
import net.imglib2.realtransform.InvertibleRealTransform;
import net.imglib2.realtransform.RealViews;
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
	 * @param priors the prior surfaces as functions of the lateral position in cost, in pixels of cost
	 * @param positions where to put each of the prior surfaces
	 * @return transformation from cost to flattened cost, in which prior i is the plane at positions[i]. It must
	 * not change anything but dimension 2.
	 */
	protected abstract InvertibleRealTransform flattenTransform(
			List<RealRandomAccessible<DoubleType>> priors,
			double[] positions);

	@Override
	public <T extends RealType<T>> List<RandomAccessibleInterval<FloatType>> refine(
			final RandomAccessibleInterval<T> cost,
			final RandomAccessibleInterval<UnsignedByteType> mask,
			final List<HeightField> priors,
			final double[] scale,
			final int maxStepSize) {

		return refine(
				cost,
				mask,
				priors,
				scale,
				Math.max(minPadding, Math.max(maxStepSize + 2, maxStepSize * PADDING_STEPS + 1)),
				maxStepSize);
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

		final List<RealRandomAccessible<DoubleType>> scaledPriors = new ArrayList<>();
		final double[] positions = new double[priors.size()];
		for (int i = 0; i < positions.length; ++i) {
			scaledPriors.add(
					Transform.scaleAndShiftHeightField(
							Transform.scaleAndShiftHeightFieldValues(priors.get(i).heights, scale[2], 0),
							Arrays.copyOf(scale, 2)));
			positions[i] = (priors.get(i).avg + 0.5) * scale[2] - 0.5;
		}

		final RandomAccessible<T> flattenedCost = RealViews.transform(
				Views.interpolate(
						outOfBoundsCost == null ? Views.extendBorder(cost) : Views.extendValue(cost, outOfBoundsCost.floatValue()),
						new NLinearInterpolatorFactory<>()),
				flattenTransform(scaledPriors, positions));

		final List<RandomAccessibleInterval<FloatType>> heightFields = new ArrayList<>();
		for (int i = 0; i < positions.length; ++i)
			heightFields.add(calculateHeightField(flattenedCost, mask, scaledPriors.get(i), positions[i], padding, maxStepSize));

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
		final boolean[] masked = new boolean[(int)Intervals.numElements(mask)];
		int i = 0;
		for (final M m : Views.flatIterable(mask))
			masked[i++] = m.getRealDouble() == 0;
		final InpaintMasked.Replay inpaint = new InpaintMasked.Replay(masked, (int)mask.dimension(0), (int)mask.dimension(1));

		final ArrayList<ArrayImg<FloatType, FloatArray>> slices = new ArrayList<>();
		for (long z = cost.min(2); z <= cost.max(2); ++z) {
			final FloatProcessor fpSlice = Util.materialize(Views.hyperSlice(cost, 2, z));
			inpaint.run((float[])fpSlice.getPixels());
			slices.add(ArrayImgs.floats((float[])fpSlice.getPixels(), fpSlice.getWidth(), fpSlice.getHeight()));
		}

		final long[] min = new long[cost.numDimensions()];
		cost.min(min);
		return Views.translate(Views.stack(slices), min);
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
		boolean succeeded = zSurface.Create_Surface_Graph(Views.zeroMin(cost), maxDz);
		succeeded &= zSurface.Process();

		if (!succeeded) {
			throw new IllegalStateException("Surface extraction did not succeed");
		}

		final Img<IntType> heightField = zSurface.get_Altitude_MapInt(1);
		return Views.translate(heightField, cost.min(0), cost.min(1));
	}

	/**
	 * Cut a band around a flattened prior surface and add the surface found in the band to the prior.
	 *
	 * @param flattenedCost cost in which the prior surface is the plane at position
	 * @param mask serves as both mask and target interval (don't forget the offsets)
	 * @param prior the prior surface, in pixels of cost
	 * @param position of the flattened prior surface
	 * @param padding half the depth of the band
	 */
	private static <T extends RealType<T>, M extends RealType<M>> RandomAccessibleInterval<FloatType> calculateHeightField(
			final RandomAccessible<T> flattenedCost,
			final RandomAccessibleInterval<M> mask,
			final RealRandomAccessible<DoubleType> prior,
			final double position,
			final long padding,
			final int maxStepSize) {

		final long min = (long)Math.floor(position - padding);

		final RandomAccessibleInterval<T> band = Views.interval(
				flattenedCost,
				new long[] {mask.min(0), mask.min(1), min},
				new long[] {mask.max(0), mask.max(1), min + padding * 2 - 1});

		final RandomAccessibleInterval<FloatType> inpaintedBand = inpaintCost(
				Converters.convert(
						band,
						(a, b) -> b.set(a.getRealFloat()),
						new FloatType()),
				mask);

		final RandomAccessibleInterval<IntType> heightFieldUpdate = extractSurface(inpaintedBand, maxStepSize);

		System.out.println("height field update " + net.imglib2.util.Util.printInterval(heightFieldUpdate));

		final RandomAccessibleInterval<DoubleType> relativeUpdate = Converters.convert(
				heightFieldUpdate,
				(a, b) -> b.setReal(a.get() - 1 - padding),
				new DoubleType());

		final RandomAccessibleInterval<FloatType> updated = Converters.convert(
			Views.collapseReal(
					Views.stack(
						Views.interval(
								Views.raster(prior),
								heightFieldUpdate),
						relativeUpdate)),
			(a, b) -> b.set(a.get(0).getRealFloat() + a.get(1).getRealFloat()),
			new FloatType());

		return inpaintHeightField(updated, mask);
	}
}
