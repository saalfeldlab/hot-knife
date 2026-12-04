import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;

import org.janelia.saalfeldlab.hotknife.SparkSurfaceFit;
import org.janelia.saalfeldlab.n5.DataType;
import org.janelia.saalfeldlab.n5.DatasetAttributes;
import org.janelia.saalfeldlab.n5.GzipCompression;
import org.janelia.saalfeldlab.n5.N5FSWriter;
import org.janelia.saalfeldlab.n5.N5Writer;

/**
 * Runs one real fit task of the multi-sem surface fit (the unchanged SparkSurfaceFit.processBlock) on one block
 * of the archived cost and reports its run time and peak heap use.  Run it with the heap of one cluster executor
 * (-Xmx) to see whether a task with this block size and slope fits.
 *
 * The local container is the one fetch_blocks.py fills with --whole-scale <scale>.
 *
 * args: n5Path scale blockX blockY slope [blockSizeX blockSizeY]
 *
 * See SURFACE_FIT_TUNING.md in the repository root.
 */
public class BlockCost {

	public static void main(final String[] args) throws Exception {

		final String n5Path = args[0];
		final int s = Integer.parseInt(args[1]);
		final long bx = Long.parseLong(args[2]), by = Long.parseLong(args[3]);
		final double slope = Double.parseDouble(args[4]);
		final int[] block = args.length > 6 ? new int[] {Integer.parseInt(args[5]), Integer.parseInt(args[6])} : new int[] {1024, 1024};
		final String out = "/block_cost";
		final String outGroup = out + "/s" + s;

		final N5Writer n5 = new N5FSWriter(n5Path);
		final long[] dims = n5.getAttribute("/cost/s" + s, "dimensions", long[].class);
		final double[] f = n5.getAttribute("/cost/s" + s, "downsamplingFactors", double[].class);

		// the same arithmetic as SparkSurfaceFit.updateHeightFields(sc, ...) for multi-sem
		final int maxStepSize = (int)Math.max(1, Math.round(f[0] / f[2] * slope));
		final int padding = Math.max(maxStepSize + 2, Math.max(5, maxStepSize * 2 + 1));

		if (n5.exists(out))
			n5.remove(out);
		n5.createGroup(outGroup);
		final DatasetAttributes attributes = new DatasetAttributes(
				new long[] {dims[0], dims[1]}, block, DataType.FLOAT32, new GzipCompression());
		n5.createDataset(outGroup + "/min", attributes);
		n5.createDataset(outGroup + "/max", attributes);

		final long[] blockMin = {bx * block[0], by * block[1]};
		final long[] blockSize = {Math.min(block[0], dims[0] - blockMin[0]), Math.min(block[1], dims[1] - blockMin[1])};

		final long t0 = System.currentTimeMillis();
		SparkSurfaceFit.processBlock(
				n5Path, n5Path, "/cost/s" + s, "/hf/s" + (s + 1), outGroup,
				blockMin, blockSize, new long[] {32, 32}, padding, maxStepSize, true);
		final long t1 = System.currentTimeMillis();

		long peak = 0;
		for (final MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans())
			if (pool.getType() == MemoryType.HEAP)
				peak += pool.getPeakUsage().getUsed();

		System.out.println(String.format(
				"BLOCK|s%d block (%d,%d) %dx%d, slope %.3f -> step %d, z-padding %d: %.0f s, peak heap in use %.1f GB (max heap %.1f GB)",
				s, bx, by, blockSize[0], blockSize[1], slope, maxStepSize, padding,
				(t1 - t0) / 1000.0, peak / 1073741824.0, Runtime.getRuntime().maxMemory() / 1073741824.0));
		n5.remove(out);
		System.exit(0);
	}
}
