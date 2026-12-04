import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.util.Arrays;

import org.apache.spark.SparkConf;
import org.apache.spark.api.java.JavaSparkContext;
import org.janelia.saalfeldlab.hotknife.SparkSurfaceFit;
import org.janelia.saalfeldlab.n5.N5FSReader;
import org.janelia.saalfeldlab.n5.N5FSWriter;
import org.janelia.saalfeldlab.n5.N5Reader;
import org.janelia.saalfeldlab.n5.N5Writer;
import org.janelia.saalfeldlab.n5.imglib2.N5Utils;

import net.imglib2.RandomAccess;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.type.numeric.real.FloatType;

/**
 * Runs one whole scale of the multi-sem surface fit block-wise, the way the cluster does:
 * through the unchanged SparkSurfaceFit.updateHeightFields(sc, ...) with a local Spark context,
 * from the archived height fields of the next coarser scale.  The result is compared with the archived
 * height field of the same scale.
 *
 * The local container is the one fetch_blocks.py fills with --whole-scale <scale>.
 *
 * args: fit  n5Path scale slope outGroup [blockSizeX blockSizeY]
 *       eval n5Path scale outGroup dumpFile
 *
 * Use -Dspark.master=local[N] to choose how many fit tasks run at once and -Xmx for the heap they share.
 * See SURFACE_FIT_TUNING.md in the repository root.
 */
public class ScaleRun {

	public static void main(final String[] args) throws Exception {
		if (args[0].equals("fit"))
			fit(args[1], Integer.parseInt(args[2]), Double.parseDouble(args[3]), args[4],
				args.length > 6 ? new long[] {Long.parseLong(args[5]), Long.parseLong(args[6])} : new long[] {1024, 1024});
		else
			eval(args[1], Integer.parseInt(args[2]), args[3], args[4]);
		System.exit(0);
	}

	static void fit(final String n5Path, final int s, final double slope, final String out, final long[] blockSize) throws Exception {

		final String outGroup = out + "/s" + s;
		final N5Writer n5 = new N5FSWriter(n5Path);
		if (n5.exists(out))
			n5.remove(out);

		final JavaSparkContext sc = new JavaSparkContext(new SparkConf().setAppName("ScaleRun"));
		sc.setLogLevel("ERROR");
		final long t0 = System.currentTimeMillis();
		// the same call SparkSurfaceFit.callWithSparkContext makes for every scale after the first
		SparkSurfaceFit.updateHeightFields(
				sc, n5Path, n5Path, "/cost/s" + s, "/hf/s" + (s + 1), outGroup,
				blockSize, new long[] {32, 32}, slope, 2, true);
		final long t1 = System.currentTimeMillis();
		sc.close();

		long peak = 0;
		for (final MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans())
			if (pool.getType() == MemoryType.HEAP)
				peak += pool.getPeakUsage().getUsed();
		System.out.println(String.format(
				"SCALE|s%d slope %.3f: stored block size %s, %.0f s, peak heap in use %.1f GB (max heap %.1f GB)",
				s, slope, Arrays.toString(n5.getDatasetAttributes(outGroup + "/max").getBlockSize()),
				(t1 - t0) / 1000.0, peak / 1073741824.0, Runtime.getRuntime().maxMemory() / 1073741824.0));
	}

	static void eval(final String n5Path, final int s, final String out, final String dumpFile) throws Exception {

		final String outGroup = out + "/s" + s;
		final N5Reader n5 = new N5FSReader(n5Path);
		final RandomAccessibleInterval<FloatType> newMax = N5Utils.open(n5, outGroup + "/max");
		final RandomAccessibleInterval<FloatType> newMin = N5Utils.open(n5, outGroup + "/min");
		final RandomAccessibleInterval<FloatType> archivedMax = N5Utils.open(n5, "/hf/s" + s + "/max");
		final RandomAccessibleInterval<UnsignedByteType> cost = N5Utils.open(n5, "/cost/s" + s);
		final int w = (int)newMax.dimension(0), h = (int)newMax.dimension(1), nz = (int)cost.dimension(2);
		final int[] blockSize = n5.getDatasetAttributes(outGroup + "/max").getBlockSize();

		final float[] a = new float[w * h], b = new float[w * h];
		final int[] costNew = new int[w * h], costArchived = new int[w * h];
		final boolean[] valid = new boolean[w * h];
		final RandomAccess<FloatType> ra = newMax.randomAccess(), rb = archivedMax.randomAccess(), rm = newMin.randomAccess();
		final RandomAccess<UnsignedByteType> rc = cost.randomAccess();
		double minLowest = Double.MAX_VALUE, minHighest = -Double.MAX_VALUE;
		for (int y = 0; y < h; ++y)
			for (int x = 0; x < w; ++x) {
				final int i = y * w + x;
				ra.setPosition(new long[] {x, y});
				rb.setPosition(new long[] {x, y});
				rm.setPosition(new long[] {x, y});
				a[i] = ra.get().get();
				b[i] = rb.get().get();
				// like SparkSurfaceFit.costMask: only columns whose cost is not the same in every layer take part
				rc.setPosition(new long[] {x, y, 0});
				final int c0 = rc.get().get();
				for (int z = 1; z < nz && !valid[i]; ++z) {
					rc.setPosition(new long[] {x, y, z});
					valid[i] = rc.get().get() != c0;
				}
				if (valid[i]) {
					minLowest = Math.min(minLowest, rm.get().get());
					minHighest = Math.max(minHighest, rm.get().get());
					rc.setPosition(new long[] {x, y, Math.max(0, Math.min(nz - 1, Math.round(a[i])))});
					costNew[i] = rc.get().get();
					rc.setPosition(new long[] {x, y, Math.max(0, Math.min(nz - 1, Math.round(b[i])))});
					costArchived[i] = rc.get().get();
				}
			}

		int n = 0, moved1 = 0, moved3 = 0, moved10 = 0, towardsTop = 0, nearTop = 0, cheaper = 0;
		double lowest = Double.MAX_VALUE, highest = -Double.MAX_VALUE, sumNew = 0, sumArchived = 0, movedCostNew = 0, movedCostArchived = 0;
		for (int i = 0; i < w * h; ++i)
			if (valid[i]) {
				++n;
				final double d = Math.abs(a[i] - b[i]);
				if (d > 1) ++moved1;
				if (d > 3) ++moved3;
				if (d > 10) {
					++moved10;
					if (a[i] < b[i]) ++towardsTop;
					if (costNew[i] < costArchived[i]) ++cheaper;
					movedCostNew += costNew[i];
					movedCostArchived += costArchived[i];
				}
				if (a[i] < 5) ++nearTop;
				lowest = Math.min(lowest, a[i]);
				highest = Math.max(highest, a[i]);
				sumNew += a[i];
				sumArchived += b[i];
			}
		System.out.println(String.format("EVAL|s%d %dx%d, %d columns with cost, stored block size %s", s, w, h, n, Arrays.toString(blockSize)));
		System.out.println(String.format(
				"EVAL|max surface compared with the archived run: moved >1 layer %.2f%%, >3 layers %.2f%%, >10 layers %.2f%% (%d columns, %d of them towards the top)",
				100.0 * moved1 / n, 100.0 * moved3 / n, 100.0 * moved10 / n, moved10, towardsTop));
		if (moved10 > 0)
			System.out.println(String.format(
					"EVAL|columns moved >10 layers: mean cost under the new surface %.0f, under the archived surface %.0f, new cost lower in %.1f%%",
					movedCostNew / moved10, movedCostArchived / moved10, 100.0 * cheaper / moved10));
		System.out.println(String.format(
				"EVAL|max surface z %.1f..%.1f, average %.2f (archived %.2f), columns with max surface above z=5 (collapse onto the top): %d; min surface z %.1f..%.1f",
				lowest, highest, sumNew / n, sumArchived / n, nearTop, minLowest, minHighest));

		// steps between neighbouring columns across the borders of the fit blocks, compared with steps inside blocks
		double borderSum = 0, insideSum = 0, archivedBorderSum = 0;
		long borderN = 0, insideN = 0;
		int borderBig = 0, insideBig = 0, archivedBorderBig = 0;
		for (int y = 0; y < h; ++y)
			for (int x = 0; x < w; ++x) {
				final int i = y * w + x;
				if (!valid[i])
					continue;
				for (int direction = 0; direction < 2; ++direction) {
					final int j = direction == 0 ? i + 1 : i + w;
					final boolean inImage = direction == 0 ? x + 1 < w : y + 1 < h;
					if (!inImage || !valid[j])
						continue;
					final boolean border = direction == 0 ? (x + 1) % blockSize[0] == 0 : (y + 1) % blockSize[1] == 0;
					final double d = Math.abs(a[j] - a[i]), dArchived = Math.abs(b[j] - b[i]);
					if (border) {
						borderSum += d; ++borderN; if (d > 5) ++borderBig;
						archivedBorderSum += dArchived; if (dArchived > 5) ++archivedBorderBig;
					} else {
						insideSum += d; ++insideN; if (d > 5) ++insideBig;
					}
				}
			}
		System.out.println(String.format(
				"EVAL|steps between neighbouring columns across fit block borders: mean %.3f layers, >5 layers %.2f%%; inside blocks: mean %.3f, >5 layers %.2f%%; archived run at the same places: mean %.3f, >5 layers %.2f%%",
				borderSum / borderN, 100.0 * borderBig / borderN, insideSum / insideN, 100.0 * insideBig / insideN,
				archivedBorderSum / borderN, 100.0 * archivedBorderBig / borderN));

		// for scale_changes.py: new and archived max height field, NaN where there is no cost
		try (DataOutputStream dump = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(dumpFile)))) {
			dump.writeInt(w);
			dump.writeInt(h);
			for (int i = 0; i < w * h; ++i) dump.writeFloat(valid[i] ? a[i] : Float.NaN);
			for (int i = 0; i < w * h; ++i) dump.writeFloat(valid[i] ? b[i] : Float.NaN);
		}
	}
}
