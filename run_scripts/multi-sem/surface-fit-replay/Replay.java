import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.util.Arrays;

import org.janelia.saalfeldlab.hotknife.SparkSurfaceFit;
import org.janelia.saalfeldlab.n5.N5FSReader;
import org.janelia.saalfeldlab.n5.N5Reader;
import org.janelia.saalfeldlab.n5.imglib2.N5Utils;

import net.imglib2.RandomAccess;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.type.numeric.real.FloatType;
import net.imglib2.util.ValuePair;
import net.imglib2.view.Views;

/**
 * Replays the refinement scales of the multi-sem surface fit on a crop around one position.
 *
 * It starts from the archived height fields of the first scale and calls the unchanged
 * SparkSurfaceFit.updateHeightFields (the code every fit task runs) once per scale on a crop of the archived cost,
 * with the slope given for that scale.  With the slopes of the archived run it must reproduce the archived
 * height fields exactly, which is the check that the replay can be trusted for other slopes.
 *
 * The local container is the one fetch_blocks.py fills: /cost/s<N>, /hf/s<N>/{min,max}, optionally /raw/s<last>.
 *
 * args: n5Path outPrefix x0 y0 slopes [windowX windowY margin]
 *
 *   x0 y0     position in s0 voxels
 *   slopes    comma separated slope for every scale after the first, coarse to fine,
 *             e.g. 0.1,0.3,0.1,0.1,0.1,0.1,0.3 for s7,s6,...,s1 of a fit from s8 to s1
 *   window    half size of the evaluated window in s0 voxels (default 450 100) and
 *             margin around it at every scale in pixels of that scale (default 40)
 *
 * Writes for the last scale: outPrefix.hf2d.bin (max height field over the window),
 * outPrefix.cost3d.bin (cost over the window) and, if /raw exists, outPrefix.rawxz.bin (raw x-z slice through y0).
 * See SURFACE_FIT_TUNING.md in the repository root.
 */
public class Replay {

	@SuppressWarnings("unchecked")
	public static void main(final String[] args) throws Exception {

		final String n5Path = args[0];
		final String outPrefix = args[1];
		final long x0 = Long.parseLong(args[2]);
		final long y0 = Long.parseLong(args[3]);
		final double[] slopes = Arrays.stream(args[4].split(",")).mapToDouble(Double::parseDouble).toArray();
		final long windowX = args.length > 5 ? Long.parseLong(args[5]) : 450;
		final long windowY = args.length > 6 ? Long.parseLong(args[6]) : 100;
		final long margin = args.length > 7 ? Long.parseLong(args[7]) : 40;

		final N5Reader n5 = new N5FSReader(n5Path);

		int lastScale = 0;
		while (!n5.exists("/cost/s" + lastScale))
			++lastScale;
		int firstScale = lastScale;
		while (n5.exists("/cost/s" + (firstScale + 1)))
			++firstScale;
		if (slopes.length != firstScale - lastScale)
			throw new IllegalArgumentException(
					"the fit runs from s" + firstScale + " to s" + lastScale + ", so " + (firstScale - lastScale) +
					" slopes are needed (s" + (firstScale - 1) + " to s" + lastScale + "), not " + slopes.length);

		// private in SparkSurfaceFit, masks the columns that have no cost
		final Method costMask = SparkSurfaceFit.class.getDeclaredMethod("costMask", RandomAccessibleInterval.class);
		costMask.setAccessible(true);

		RandomAccessibleInterval<FloatType> minField = N5Utils.open(n5, "/hf/s" + firstScale + "/min");
		RandomAccessibleInterval<FloatType> maxField = N5Utils.open(n5, "/hf/s" + firstScale + "/max");

		for (int s = firstScale - 1; s >= lastScale; --s) {

			final double[] f = n5.getAttribute("/cost/s" + s, "downsamplingFactors", double[].class);
			final double[] fPrevious = n5.getAttribute("/cost/s" + (s + 1), "downsamplingFactors", double[].class);
			final double[] scale = {fPrevious[0] / f[0], fPrevious[1] / f[1], fPrevious[2] / f[2]};

			final RandomAccessibleInterval<UnsignedByteType> fullCost = N5Utils.open(n5, "/cost/s" + s);
			final long x1 = (long)Math.floor((x0 - windowX) / f[0]), x2 = (long)Math.floor((x0 + windowX) / f[0]);
			final long y1 = (long)Math.floor((y0 - windowY) / f[1]), y2 = (long)Math.floor((y0 + windowY) / f[1]);
			final long xa = Math.max(0, x1 - margin), xb = Math.min(fullCost.max(0), x2 + margin);
			final long ya = Math.max(0, y1 - margin), yb = Math.min(fullCost.max(1), y2 + margin);

			final RandomAccessibleInterval<UnsignedByteType> cost = Views.interval(
					fullCost,
					new long[] {xa, ya, 0},
					new long[] {xb, yb, fullCost.max(2)});
			final RandomAccessibleInterval<UnsignedByteType> mask =
					(RandomAccessibleInterval<UnsignedByteType>)costMask.invoke(null, cost);

			// the same arithmetic as SparkSurfaceFit.updateHeightFields(sc, ...) for multi-sem
			final double slope = slopes[firstScale - 1 - s];
			final int maxStepSize = (int)Math.max(1, Math.round(f[0] / f[2] * slope));
			final int padding = Math.max(maxStepSize + 2, Math.max(5, maxStepSize * 2 + 1));

			// the fit uses the slab-wide averages of the previous scale, taken here from the archived run
			final double minAvg = n5.getAttribute("/hf/s" + (s + 1) + "/min", "avg", double.class);
			final double maxAvg = n5.getAttribute("/hf/s" + (s + 1) + "/max", "avg", double.class);

			final ValuePair<RandomAccessibleInterval<FloatType>, RandomAccessibleInterval<FloatType>> updated =
					SparkSurfaceFit.updateHeightFields(
							cost, mask, minField, maxField, minAvg, maxAvg, scale, padding, maxStepSize, true);
			minField = updated.getA();
			maxField = updated.getB();

			final RandomAccess<FloatType> max = maxField.randomAccess();
			final long y = (long)Math.floor(y0 / f[1]);

			// largest difference to the archived max height field along the row through the position
			// (not for the last scale, its archived blocks are not downloaded)
			String difference = "n/a";
			if (s > lastScale) {
				final RandomAccess<FloatType> archived = ((RandomAccessibleInterval<FloatType>)N5Utils.open(n5, "/hf/s" + s + "/max")).randomAccess();
				double maxDifference = 0;
				for (long x = x1; x <= x2; ++x) {
					max.setPosition(new long[] {x, y});
					archived.setPosition(new long[] {x, y});
					maxDifference = Math.max(maxDifference, Math.abs(max.get().getRealDouble() - archived.get().getRealDouble()));
				}
				difference = String.format("%.2f", maxDifference);
			}

			double lowest = Double.MAX_VALUE, highest = -Double.MAX_VALUE;
			for (long yy = y1; yy <= y2; ++yy)
				for (long x = x1; x <= x2; ++x) {
					max.setPosition(new long[] {x, yy});
					lowest = Math.min(lowest, max.get().getRealDouble());
					highest = Math.max(highest, max.get().getRealDouble());
				}
			System.out.println(String.format(
					"REPLAY|s%d slope=%.3f step=%d zPadding=%d maxSurface=%.1f..%.1f differenceToArchived=%s",
					s, slope, maxStepSize, padding, lowest, highest, difference));

			if (s == lastScale) {
				final int w = (int)(x2 - x1 + 1), h = (int)(y2 - y1 + 1), nz = (int)fullCost.dimension(2);
				try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(outPrefix + ".hf2d.bin")))) {
					out.writeInt(w);
					out.writeInt(h);
					for (long yy = y1; yy <= y2; ++yy)
						for (long x = x1; x <= x2; ++x) {
							max.setPosition(new long[] {x, yy});
							out.writeFloat(max.get().get());
						}
				}
				final RandomAccess<UnsignedByteType> c = fullCost.randomAccess();
				try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(outPrefix + ".cost3d.bin")))) {
					out.writeInt(w);
					out.writeInt(h);
					out.writeInt(nz);
					for (int z = 0; z < nz; ++z)
						for (long yy = y1; yy <= y2; ++yy)
							for (long x = x1; x <= x2; ++x) {
								c.setPosition(new long[] {x, yy, z});
								out.writeByte(c.get().get());
							}
				}
				if (n5.exists("/raw/s" + s)) {
					final RandomAccess<UnsignedByteType> raw = ((RandomAccessibleInterval<UnsignedByteType>)N5Utils.open(n5, "/raw/s" + s)).randomAccess();
					try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(outPrefix + ".rawxz.bin")))) {
						out.writeInt(w);
						out.writeInt(nz);
						for (int z = 0; z < nz; ++z)
							for (long x = x1; x <= x2; ++x) {
								raw.setPosition(new long[] {x, y, z});
								out.writeByte(raw.get().get());
							}
					}
				}
			}
		}
		System.exit(0);
	}
}
