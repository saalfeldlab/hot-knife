package org.janelia.saalfeldlab.hotknife.surface;

import java.io.Serializable;
import java.util.List;

import net.imglib2.RandomAccessibleInterval;
import net.imglib2.type.numeric.RealType;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.type.numeric.real.FloatType;

/**
 * Finds one or more surfaces as minimum-cost height fields in a cost volume, coarse to fine: {@link #init} on a
 * coarse scale, then {@link #refine} with the result of the previous scale on each finer scale.
 * <p>
 * Implementations work in memory on what they are given and know nothing about containers, axis order or Spark;
 * the caller permutes the cost such that the surface normal is dimension 2.
 */
public interface SurfaceFit extends Serializable {

	/**
	 * @return the name of each surface, in the order in which {@link #init} and {@link #refine} return them
	 */
	List<String> surfaceNames();

	/**
	 * Fit from scratch.
	 *
	 * @param cost the whole cost volume, low at the surface
	 * @param mask 0 for the columns of cost without data, 2D
	 * @param maxStepSize maximum change of a surface from one pixel to the next, in pixels of cost
	 * @param zDownsampling downsampling factor of cost along the surface normal
	 * @return the height fields, in pixels of cost, on the interval of mask
	 */
	<T extends RealType<T>> List<RandomAccessibleInterval<FloatType>> init(
			RandomAccessibleInterval<T> cost,
			RandomAccessibleInterval<UnsignedByteType> mask,
			int maxStepSize,
			double zDownsampling);

	/**
	 * @param maxStepSize maximum change of a surface from one pixel to the next, in pixels of cost
	 * @return half the depth of the band of cost that {@link #refine} cuts around each prior surface, in pixels
	 *         of cost
	 */
	long padding(int maxStepSize);

	/**
	 * Fit in a band around given surfaces.
	 *
	 * @param cost one block of the cost volume, covering the full extent of dimension 2
	 * @param mask 0 for the columns of cost without data, 2D
	 * @param priors the surfaces to start from, usually from a coarser scale
	 * @param scale size of a pixel of priors in pixels of cost, per dimension
	 * @param maxStepSize maximum change of a surface from one pixel to the next, in pixels of cost
	 * @return the height fields, in pixels of cost, on the interval of mask
	 */
	<T extends RealType<T>> List<RandomAccessibleInterval<FloatType>> refine(
			RandomAccessibleInterval<T> cost,
			RandomAccessibleInterval<UnsignedByteType> mask,
			List<HeightField> priors,
			double[] scale,
			int maxStepSize);
}
