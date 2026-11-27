package org.janelia.saalfeldlab.hotknife.surface;

import ij.ImageJ;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.img.display.imagej.ImageJFunctions;
import net.imglib2.type.numeric.integer.UnsignedByteType;

/**
 * Debugging aid: shows the input and all stages of a {@link GradientCost} for one tile in ImageJ.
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
