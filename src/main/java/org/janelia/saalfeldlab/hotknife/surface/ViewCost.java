package org.janelia.saalfeldlab.hotknife.surface;

import ij.ImageJ;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.img.display.imagej.ImageJFunctions;
import net.imglib2.type.numeric.integer.UnsignedByteType;

/**
 * Debugging aid: shows the input and all stages of a {@link GradientCost} for one tile in ImageJ. Nothing is
 * written. It needs a display, so run it locally or with X11 forwarding.
 * <p>
 * {@code SparkComputeCostMultiSem --debugMode} shows the tile given by {@code --debugBlockX} and
 * {@code --debugBlockY}, or the one in the middle of the volume if they are omitted. The tile that contains the
 * full resolution position (x, y) is (x / (blockSize[0] * costSteps[0]), y / (blockSize[1] * costSteps[1])), with
 * the block size of the raw dataset and the first cost steps.
 * <p>
 * The windows and what to look for in them:
 * <ul>
 * <li>Input: the raw data of the tile. Check that it is loaded correctly, that no parts are missing and that the
 * intensity range is reasonable.</li>
 * <li>Mask (only if there is one): 0 is no data, everything else is data. A column with a masked voxel has no
 * data at all.</li>
 * <li>Derivative: 255 minus the bright-to-dark drop of the inverted raw data along the surface normal. The
 * surface should be a dark band. Noise and imaging artifacts are dark spots elsewhere; the median of the cost
 * function reduces them.</li>
 * <li>Derivative Amplified: the same with four times the contrast, shown from 0 to 255.</li>
 * <li>Cost: the result, which is the amplified derivative, smoothed along the surface normal if the cost
 * function does so, and clamped to 0 to 255. The surface goes where the cost is low, so the minima should be at
 * the boundary of the tissue and nowhere else.</li>
 * </ul>
 * If the cost is the same everywhere, the input is empty or constant, or the mask excludes everything.
 */
public class ViewCost {

	/**
	 * @param raw see {@link CostFunction#compute}
	 * @param mask see {@link CostFunction#compute}
	 * @param cost the cost function to look at
	 * @param steps see {@link CostFunction#compute}
	 * @param title appended to the window titles, e.g. the grid position of the tile
	 */
	public static void show(
			final RandomAccessibleInterval<UnsignedByteType> raw,
			final RandomAccessibleInterval<UnsignedByteType> mask,
			final GradientCost cost,
			final int[] steps,
			final String title) {

		new ImageJ();

		ImageJFunctions.show(raw, "Input " + title);
		if (mask != null)
			ImageJFunctions.show(mask, "Mask " + title);

		final RandomAccessibleInterval<UnsignedByteType> derivative = cost.derivative(raw, mask, steps);
		ImageJFunctions.show(derivative, "Derivative " + title);
		ImageJFunctions.show(cost.amplify(derivative), "Derivative Amplified " + title).setDisplayRange(0, 255);
		ImageJFunctions.show(cost.compute(raw, mask, steps), "Cost " + title);
	}
}
