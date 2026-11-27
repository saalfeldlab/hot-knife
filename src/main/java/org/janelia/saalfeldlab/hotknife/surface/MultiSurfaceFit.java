package org.janelia.saalfeldlab.hotknife.surface;

import java.util.Arrays;
import java.util.List;

import org.janelia.saalfeldlab.hotknife.FlattenTransform;

import de.mpicbg.scf.mincostsurface.MinCostZSurface;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.RealRandomAccessible;
import net.imglib2.converter.Converters;
import net.imglib2.img.Img;
import net.imglib2.realtransform.InvertibleRealTransform;
import net.imglib2.type.numeric.RealType;
import net.imglib2.type.numeric.integer.IntType;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.type.numeric.real.DoubleType;
import net.imglib2.type.numeric.real.FloatType;
import net.imglib2.view.Views;

/**
 * Fits the two surfaces of a slab, "min" and "max". From scratch, they are found together and cannot get closer
 * than a minimum or farther apart than a maximum distance. For the refinement, the cost is flattened by stretching
 * it between the two prior surfaces, and each surface is refined independently.
 * <p>
 * Two is not a parameter because of the refinement; the fit from scratch works for any number of surfaces.
 */
public class MultiSurfaceFit extends AbstractSurfaceFit {

	private final double minDistance;
	private final double maxDistance;

	/**
	 * @param minDistance minimum distance of the surfaces, in pixels of the full resolution volume
	 * @param maxDistance maximum distance of the surfaces, in pixels of the full resolution volume
	 * @param minPadding see {@link AbstractSurfaceFit#AbstractSurfaceFit}
	 * @param outOfBoundsCost see {@link AbstractSurfaceFit#AbstractSurfaceFit}
	 */
	public MultiSurfaceFit(
			final double minDistance,
			final double maxDistance,
			final int minPadding,
			final Integer outOfBoundsCost) {

		super(minPadding, outOfBoundsCost);
		this.minDistance = minDistance;
		this.maxDistance = maxDistance;
	}

	@Override
	public List<String> surfaceNames() {
		return Arrays.asList("min", "max");
	}

	@Override
	public <T extends RealType<T>> List<RandomAccessibleInterval<FloatType>> init(
			final RandomAccessibleInterval<T> cost,
			final RandomAccessibleInterval<UnsignedByteType> mask,
			final int maxStepSize,
			final double zDownsampling) {

		final RandomAccessibleInterval<FloatType> inpaintedCost = inpaintCost(
				Converters.convert(
						cost,
						(a, b) -> b.set(a.getRealFloat()),
						new FloatType()),
				mask);

		final RandomAccessibleInterval<FloatType>[] heightFields = initHeightFields(
				inpaintedCost,
				mask,
				maxStepSize,
				(int)Math.ceil(minDistance / zDownsampling),
				Math.min((int)inpaintedCost.dimension(2) - 1, (int)Math.ceil(maxDistance / zDownsampling)),
				2);

		final double avg0 = weightedAverage(Views.flatIterable(heightFields[0]), Views.flatIterable(mask));
		final double avg1 = weightedAverage(Views.flatIterable(heightFields[1]), Views.flatIterable(mask));

		return avg0 > avg1
				? Arrays.asList(heightFields[1], heightFields[0])
				: Arrays.asList(heightFields[0], heightFields[1]);
	}

	@Override
	protected InvertibleRealTransform flattenTransform(
			final List<RealRandomAccessible<DoubleType>> priors,
			final double[] positions) {

		return new FlattenTransform<>(priors.get(0), priors.get(1), positions[0], positions[1]);
	}

	/**
	 * Extract surfaces that keep their distance.
	 *
	 * @param cost at target resolution
	 * @param mask serves as both mask and target interval in x,y (don't forget the offsets)
	 * @param minDistance minimum distance between surfaces, in pixels of cost
	 * @param maxDistance maximum distance between surfaces, in pixels of cost
	 */
	public static <T extends RealType<T>, M extends RealType<M>> RandomAccessibleInterval<FloatType>[] initHeightFields(
			final RandomAccessibleInterval<T> cost,
			final RandomAccessibleInterval<M> mask,
			final int maxStepSize,
			final int minDistance,
			final int maxDistance,
			final int numSurfaces) {

		System.out.println( "initHeightFields" );
		System.out.println( "maxStepSize: " + maxStepSize);
		System.out.println( "minDistance:" + minDistance);
		System.out.println( "maxDistance: " + maxDistance );

		final long min = (long)Math.floor(cost.min(2));

		final RandomAccessibleInterval<IntType>[] intHeightFields = extractSurfaces(
				cost,
				maxStepSize,
				minDistance,
				maxDistance,
				numSurfaces);

		@SuppressWarnings("unchecked")
		final RandomAccessibleInterval<FloatType>[] heightFields = new RandomAccessibleInterval[numSurfaces];

		for (int i = 0; i < numSurfaces; ++i) {

			final RandomAccessibleInterval<FloatType> floatHeightField = Converters.convert(
					intHeightFields[i],
					(a, b) -> b.setReal(a.get() - 1 + min),
					new FloatType());

			heightFields[i] = inpaintHeightField(floatHeightField, mask);
		}

		return heightFields;
	}

	/**
	 * Stolen from https://github.com/JaneliaSciComp/SurfaceFit/blob/master/src/main/java/net/preibisch/surface/Test.java
	 *
	 * @param maxDz max delta z, default = 1, constraint on the surface altitude change from one pixel to another
	 * @param minDist Min_distance between surfaces (in pixel), default = 3
	 * @param maxDist Max_distance between surfaces (in pixel), default = 15
	 */
	private static <T extends RealType<T>> RandomAccessibleInterval<IntType>[] extractSurfaces(
			final RandomAccessibleInterval<T> cost,
			final int maxDz,
			final int minDist,
			final int maxDist,
			final int numSurfaces) {

		assert (cost.numDimensions() == 3) : "number of dimensions = 3 required.";

		final MinCostZSurface<T> ZSurface_detector = new MinCostZSurface<>();

		for (int i = 0; i < numSurfaces; ++i)
			ZSurface_detector.Create_Surface_Graph(Views.zeroMin(cost), maxDz);

		for (int i = 0; i < numSurfaces; ++i) {
			for (int j = i + 1; j < numSurfaces; ++j) {
				System.out.println("Adding constraints for " + (i + 1) + ", " + (j + 1));
				ZSurface_detector.Add_NoCrossing_Constraint_Between_Surfaces(i + 1, j + 1, minDist, maxDist);
			}
		}

		ZSurface_detector.Process();

		@SuppressWarnings("unchecked")
		final RandomAccessibleInterval<IntType>[] heightFields = new RandomAccessibleInterval[numSurfaces];

		for (int i = 0; i < numSurfaces; ++i) {
			final Img<IntType> heightMap = ZSurface_detector.get_Altitude_MapInt(i + 1);
			heightFields[i] = Views.translate(heightMap, cost.min(0), cost.min(1));
		}

		return heightFields;
	}
}
