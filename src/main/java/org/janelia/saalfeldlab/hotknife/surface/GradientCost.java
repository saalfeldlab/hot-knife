package org.janelia.saalfeldlab.hotknife.surface;

import net.imglib2.Cursor;
import net.imglib2.RandomAccess;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.algorithm.gauss3.Gauss3;
import net.imglib2.converter.Converters;
import net.imglib2.img.array.ArrayImgs;
import net.imglib2.type.numeric.RealType;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.type.numeric.real.DoubleType;
import net.imglib2.util.Util;
import net.imglib2.view.Views;

/**
 * Cost from the derivative of the raw data along the surface normal: low where the intensity drops from one layer
 * to the next (bright-to-dark only). Used for multi-SEM, where material is bright after inversion and the surface
 * is the last layer with material.
 * <p>
 * The last layer has no derivative but a constant cost, which is where the surface ends up if there is no edge.
 * Columns with a masked voxel have the same cost everywhere, which is how the surface fit recognizes columns
 * without data.
 */
public class GradientCost implements CostFunction {

	private final boolean median;
	private final boolean smooth;
	private final int bottomLayerCost;

	/**
	 * @param median 3-tap median along the surface normal before the derivative
	 * @param smooth Gaussian smoothing (sigma = 1) of the cost along the surface normal
	 * @param bottomLayerCost cost of the last layer
	 */
	public GradientCost(final boolean median, final boolean smooth, final int bottomLayerCost) {

		this.median = median;
		this.smooth = smooth;
		this.bottomLayerCost = bottomLayerCost;
	}

	@Override
	public RandomAccessibleInterval<UnsignedByteType> compute(
			final RandomAccessibleInterval<UnsignedByteType> raw,
			final RandomAccessibleInterval<UnsignedByteType> mask,
			final int[] steps) {

		final RandomAccessibleInterval<DoubleType> amplified = amplify(derivative(raw, mask, steps));
		return Converters.convertRAI(
				smooth ? smooth(amplified) : amplified,
				(i, o) -> o.set((int)Math.round(Math.max(0, Math.min(255.0, i.get())))),
				new UnsignedByteType());
	}

	/**
	 * First stage of {@link #compute}: 255 - max(0, derivative), with the constant last layer.
	 * Columns with a masked voxel anywhere along the surface normal are 255 everywhere.
	 */
	public RandomAccessibleInterval<UnsignedByteType> derivative(
			final RandomAccessibleInterval<UnsignedByteType> raw,
			final RandomAccessibleInterval<UnsignedByteType> mask,
			final int[] steps) {

		final RandomAccess<UnsignedByteType> in = Views.extendBorder(
				Converters.convertRAI(raw, (i, o) -> o.set(255 - i.get()), new UnsignedByteType())).randomAccess();

		// by default, there is data everywhere (255)
		// if at any pixel in z there is no data, the whole column has no data
		final RandomAccessibleInterval<UnsignedByteType> hasData = Views.translate(
				ArrayImgs.unsignedBytes(raw.dimension(0), raw.dimension(1)),
				raw.min(0), raw.min(1));

		for (final UnsignedByteType v : Views.iterable(hasData))
			v.set(255);

		if (mask != null) {
			final Cursor<UnsignedByteType> c = Views.iterable(hasData).localizingCursor();
			final RandomAccess<UnsignedByteType> maskData = mask.randomAccess();

			while (c.hasNext()) {
				final UnsignedByteType v = c.next();
				maskData.setPosition(c.getIntPosition(0), 0);
				maskData.setPosition(c.getIntPosition(1), 1);

				for (long z = raw.min(2); z <= raw.max(2); ++z) {
					maskData.setPosition(z, 2);
					if (maskData.get().get() < 1) {
						v.set(0);
						break;
					}
				}
			}
		}

		final long[] dim = raw.dimensionsAsLongArray();
		for (int d = 0; d < dim.length; ++d)
			dim[d] /= steps[d];

		final RandomAccessibleInterval<UnsignedByteType> derivative = ArrayImgs.unsignedBytes(dim);
		final Cursor<UnsignedByteType> out = Views.iterable(derivative).localizingCursor();

		final RandomAccess<UnsignedByteType> m = hasData.randomAccess();
		final int n = out.numDimensions();
		final long[] pos = new long[n];
		final double[] medianTmp = new double[3];

		// TODO: the derivative is offset by 0.5 pixels
		while (out.hasNext()) {
			final UnsignedByteType v = out.next();
			out.localize(pos);

			// transform pos[] to raw coordinates
			for (int d = 0; d < n; ++d)
				pos[d] = pos[d] * steps[d] + raw.min(d);

			m.setPosition(pos[0], 0);
			m.setPosition(pos[1], 1);

			if (m.get().get() == 0) {
				// no data available in at least one of the z-layers (or all)
				v.set(255);
			} else if (pos[2] == raw.max(2)) {
				v.set(bottomLayerCost);
			} else {
				in.setPosition(pos);

				final int x0 = median ? (int)Math.round(medianZ3(in, medianTmp)) : in.get().get();
				in.fwd(2);
				final int x1 = median ? (int)Math.round(medianZ3(in, medianTmp)) : in.get().get();
				v.set(255 - Math.max(0, x1 - x0)); // only keep "negative" derivatives (only bright-to-dark)
			}
		}

		return derivative;
	}

	/**
	 * Second stage of {@link #compute}: the derivative is typically between 105 and 255, scale it
	 * (2.5 brings it back to 105 after a Gauss of {0,0,1}).
	 */
	public RandomAccessibleInterval<DoubleType> amplify(final RandomAccessibleInterval<UnsignedByteType> derivative) {

		return Converters.convertRAI(
				derivative,
				(i, o) -> o.setReal(255.0 - ((255.0 - i.getRealDouble()) * 4)),
				new DoubleType());
	}

	private static RandomAccessibleInterval<DoubleType> smooth(final RandomAccessibleInterval<DoubleType> cost) {

		final RandomAccessibleInterval<DoubleType> smoothed = ArrayImgs.doubles(cost.dimensionsAsLongArray());
		Gauss3.gauss(new double[] {0, 0, 1}, Views.extendValue(cost, 255), smoothed);
		return smoothed;
	}

	private static double medianZ3(final RandomAccess<? extends RealType<?>> in, final double[] medianTmp) {

		medianTmp[0] = in.get().getRealDouble();
		in.fwd(2);
		medianTmp[1] = in.get().getRealDouble();
		in.bck(2);
		in.bck(2);
		medianTmp[2] = in.get().getRealDouble();
		in.fwd(2);

		return Util.median(medianTmp);
	}
}
