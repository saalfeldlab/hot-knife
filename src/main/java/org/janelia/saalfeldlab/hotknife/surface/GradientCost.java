package org.janelia.saalfeldlab.hotknife.surface;

import net.imglib2.RandomAccess;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.algorithm.gauss3.Gauss3;
import net.imglib2.converter.Converters;
import net.imglib2.img.array.ArrayImgs;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.type.numeric.real.DoubleType;

/**
 * Cost from the derivative of the raw data along the surface normal: low where the intensity drops from one layer
 * to the next (bright-to-dark only). Used for multi-SEM, where material is bright after inversion and the surface
 * is where the material ends.
 * <p>
 * The derivative from one layer to the next belongs to the position between them, so the cost of a layer is the
 * mean of the derivatives on both of its sides.
 * The last layer has no derivative but a constant cost, which is where the surface ends up if there is no edge.
 * Columns with a masked voxel have the same cost everywhere, which is how the surface fit recognizes columns
 * without data.
 */
public class GradientCost implements CostFunction {

	/* half of the symmetric kernel for sigma = 1, starting at the center */
	private static final double[] KERNEL = Gauss3.halfkernels(new double[] {1})[0];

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

		return columns(raw, mask, steps, false);
	}

	/**
	 * First stage of {@link #compute}: 255 - max(0, derivative), with the constant last layer.
	 * Columns with a masked voxel anywhere along the surface normal are 255 everywhere.
	 */
	public RandomAccessibleInterval<UnsignedByteType> derivative(
			final RandomAccessibleInterval<UnsignedByteType> raw,
			final RandomAccessibleInterval<UnsignedByteType> mask,
			final int[] steps) {

		return columns(raw, mask, steps, true);
	}

	/**
	 * Second stage of {@link #compute}: the derivative is typically between 105 and 255, scale it
	 * (2.5 brings it back to 105 after a Gauss of {0,0,1}).
	 */
	public RandomAccessibleInterval<DoubleType> amplify(final RandomAccessibleInterval<UnsignedByteType> derivative) {

		return Converters.convertRAI(derivative, (i, o) -> o.setReal(amplify(i.get())), new DoubleType());
	}

	private static double amplify(final double derivative) {
		return 255.0 - ((255.0 - derivative) * 4);
	}

	/**
	 * All stages, one column of the output at a time. Only the columns that survive the subsampling are read.
	 *
	 * @param derivativeOnly stop after the first stage
	 */
	private RandomAccessibleInterval<UnsignedByteType> columns(
			final RandomAccessibleInterval<UnsignedByteType> raw,
			final RandomAccessibleInterval<UnsignedByteType> mask,
			final int[] steps,
			final boolean derivativeOnly) {

		final long[] dim = raw.dimensionsAsLongArray();
		for (int d = 0; d < dim.length; ++d)
			dim[d] /= steps[d];

		final int nx = (int)dim[0], ny = (int)dim[1], nz = (int)dim[2];
		final int depth = (int)raw.dimension(2);
		final byte[] cost = new byte[Math.toIntExact(dim[0] * dim[1] * dim[2])];

		final RandomAccess<UnsignedByteType> in = raw.randomAccess(raw);
		final RandomAccess<UnsignedByteType> maskData = mask == null ? null : mask.randomAccess(mask);
		final int[] column = new int[depth];
		final int[] filtered = median ? new int[depth] : column;
		final double[] amplified = new double[nz];

		for (int y = 0; y < ny; ++y) {
			for (int x = 0; x < nx; ++x) {
				final int offset = x + nx * y;
				final long rawX = (long)x * steps[0] + raw.min(0);
				final long rawY = (long)y * steps[1] + raw.min(1);

				// if at any pixel in z there is no data, the whole column has no data
				if (maskData != null && hasMasked(maskData, rawX, rawY, raw.min(2), depth)) {
					for (int z = 0; z < nz; ++z)
						cost[offset + nx * ny * z] = (byte)255;
					continue;
				}

				// bright material, as the 3-tap median along the column if requested
				in.setPosition(rawX, 0);
				in.setPosition(rawY, 1);
				in.setPosition(raw.min(2), 2);
				for (int z = 0; z < depth; ++z) {
					column[z] = 255 - in.get().get();
					if (z < depth - 1)
						in.fwd(2);
				}
				if (median)
					for (int z = 0; z < depth; ++z)
						filtered[z] = median(column[Math.max(0, z - 1)], column[z], column[Math.min(depth - 1, z + 1)]);

				for (int z = 0; z < nz; ++z) {
					final int rawZ = z * steps[2];
					final double derivative = rawZ == depth - 1
							? bottomLayerCost & 0xff
							: 255 - (drop(filtered, rawZ - 1) + drop(filtered, rawZ)) / 2.0;
					if (derivativeOnly)
						cost[offset + nx * ny * z] = (byte)Math.round(derivative);
					else
						amplified[z] = amplify(derivative);
				}
				if (derivativeOnly)
					continue;

				for (int z = 0; z < nz; ++z) {
					final double value = smooth ? smooth(amplified, z) : amplified[z];
					cost[offset + nx * ny * z] = (byte)Math.round(Math.max(0, Math.min(255.0, value)));
				}
			}
		}

		return ArrayImgs.unsignedBytes(cost, dim);
	}

	private static boolean hasMasked(
			final RandomAccess<UnsignedByteType> mask,
			final long x,
			final long y,
			final long minZ,
			final int depth) {

		mask.setPosition(x, 0);
		mask.setPosition(y, 1);
		for (int z = 0; z < depth; ++z) {
			mask.setPosition(minZ + z, 2);
			if (mask.get().get() < 1)
				return true;
		}
		return false;
	}

	/**
	 * @return the derivative from z to z + 1, only "negative" derivatives are kept (only bright-to-dark)
	 */
	private static int drop(final int[] column, final int z) {
		return z < 0 ? 0 : Math.max(0, column[z + 1] - column[z]);
	}

	private static int median(final int a, final int b, final int c) {
		return Math.max(Math.min(a, b), Math.min(Math.max(a, b), c));
	}

	/**
	 * Gauss (sigma = 1) of a column at z, with 255 outside of the column. The terms are added in the order of the
	 * line convolver of {@link Gauss3}, so that the result is the same to the last bit.
	 */
	private static double smooth(final double[] column, final int z) {

		double sum = 0;
		for (int i = -KERNEL.length + 1; i < KERNEL.length; ++i) {
			final int k = z + i;
			sum = (k < 0 || k >= column.length ? 255.0 : column[k]) * KERNEL[Math.abs(i)] + sum;
		}
		return sum;
	}
}
