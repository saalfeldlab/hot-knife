package org.janelia.saalfeldlab.hotknife.surface;

import org.janelia.saalfeldlab.n5.N5Reader;
import org.janelia.saalfeldlab.n5.imglib2.N5Utils;

import net.imglib2.RandomAccessibleInterval;
import net.imglib2.type.numeric.real.FloatType;

/**
 * A surface as its position along the surface normal for each lateral position, and the average position, which
 * is where the surface ends up after flattening.
 */
public final class HeightField {

	public final RandomAccessibleInterval<FloatType> heights;
	public final double avg;

	public HeightField(final RandomAccessibleInterval<FloatType> heights, final double avg) {

		this.heights = heights;
		this.avg = avg;
	}

	/**
	 * @param dataset float32 height field with the attribute "avg"
	 */
	public static HeightField open(final N5Reader n5, final String dataset) {

		return new HeightField(N5Utils.open(n5, dataset), n5.getAttribute(dataset, "avg", double.class));
	}
}
