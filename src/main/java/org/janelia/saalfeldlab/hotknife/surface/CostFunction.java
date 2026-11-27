package org.janelia.saalfeldlab.hotknife.surface;

import java.io.Serializable;

import net.imglib2.RandomAccessibleInterval;
import net.imglib2.type.numeric.integer.UnsignedByteType;

/**
 * Turns raw data into the cost volume in which a surface is found as the minimum-cost height field.
 * <p>
 * Implementations work on one tile at a time and know nothing about containers, axis order or Spark; the caller
 * permutes the data such that the surface normal is dimension 2.
 */
public interface CostFunction extends Serializable {

	/**
	 * @param raw one tile of the raw volume, covering the full extent of dimension 2 (the surface normal)
	 * @param mask 0 where there is no data, same interval as raw; null if there is no mask
	 * @param steps subsampling of the cost relative to raw, per dimension
	 * @return zero-min cost in [0, 255], low at the surface, of size raw / steps
	 */
	RandomAccessibleInterval<UnsignedByteType> compute(
			RandomAccessibleInterval<UnsignedByteType> raw,
			RandomAccessibleInterval<UnsignedByteType> mask,
			int[] steps);
}
