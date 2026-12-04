import java.util.Arrays;

import org.apache.spark.SparkConf;
import org.apache.spark.api.java.JavaSparkContext;
import org.janelia.saalfeldlab.hotknife.SparkComputeCostMultiSem;
import org.janelia.saalfeldlab.hotknife.util.RawStack;
import org.janelia.saalfeldlab.n5.DataType;
import org.janelia.saalfeldlab.n5.GzipCompression;
import org.janelia.saalfeldlab.n5.N5FSReader;
import org.janelia.saalfeldlab.n5.N5FSWriter;
import org.janelia.saalfeldlab.n5.N5Reader;
import org.janelia.saalfeldlab.n5.N5Writer;
import org.janelia.saalfeldlab.n5.imglib2.N5Utils;

import net.imglib2.RandomAccess;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.type.numeric.real.FloatType;
import net.imglib2.view.Views;

/**
 * A small container to run the real entry points (SparkComputeCostMultiSemBatch, SparkComputeCostMultiSem)
 * end to end on a laptop: a crop of the archived cost pyramid, laid out and named like the bucket, so that
 * the cost is found and only the surface fit runs.
 *
 *   make miniN5 localN5 rawStack cropX cropY cropSize
 *        crop the box (s0 voxels, all three a multiple of the coarsest downsampling factor) out of /cost of
 *        the container fetch_blocks.py fills (use its --crop option) into miniN5
 *   fit  miniN5 args...
 *        run SparkComputeCostMultiSem with the given arguments on miniN5 (to try settings other than the
 *        ones compiled into SparkComputeCostMultiSemBatch)
 *   eval miniN5 rawStack x y [heightFieldGroup ...]
 *        how well the max surface of the last scale follows the low-cost line around the s0 position x,y
 *        (same definition as evaluate.py), for the stack's height field group or the given groups
 *
 * rawStack is a name like w61_s070_r00, it only determines the dataset names.
 * See SURFACE_FIT_TUNING.md in the repository root.
 */
public class MiniTools {

	static final String CROP_ORIGIN = "replayCropOrigin";

	public static void main(final String[] args) throws Exception {
		if (args[0].equals("make"))
			make(args[1], args[2], new RawStack(args[3]), Long.parseLong(args[4]), Long.parseLong(args[5]), Long.parseLong(args[6]));
		else if (args[0].equals("fit"))
			fit(Arrays.copyOfRange(args, 2, args.length));
		else if (args[0].equals("eval"))
			eval(args[1], new RawStack(args[2]), Long.parseLong(args[3]), Long.parseLong(args[4]), Arrays.copyOfRange(args, 5, args.length));
		else
			throw new IllegalArgumentException("unknown mode " + args[0]);
		System.exit(0);
	}

	static void make(final String miniN5, final String localN5, final RawStack rawStack,
					 final long cropX, final long cropY, final long cropSize) throws Exception {

		final N5Reader in = new N5FSReader(localN5);
		final N5Writer out = new N5FSWriter(miniN5);
		long nz = 0;
		for (int s = 0; s < 32; ++s) {
			if (!in.exists("/cost/s" + s))
				continue;
			final int[] f = in.getAttribute("/cost/s" + s, "downsamplingFactors", int[].class);
			if ((cropX % f[0] != 0) || (cropY % f[1] != 0) || (cropSize % f[0] != 0) || (cropSize % f[1] != 0))
				throw new IllegalArgumentException("crop " + cropX + "," + cropY + "," + cropSize + " is not a multiple of the downsampling factors of s" + s);
			final RandomAccessibleInterval<UnsignedByteType> full = N5Utils.open(in, "/cost/s" + s);
			nz = full.dimension(2);
			final long x0 = cropX / f[0], y0 = cropY / f[1], w = cropSize / f[0], h = cropSize / f[1];
			final RandomAccessibleInterval<UnsignedByteType> crop = Views.zeroMin(Views.interval(
					full, new long[] {x0, y0, 0}, new long[] {x0 + w - 1, y0 + h - 1, nz - 1}));
			final String dataset = rawStack.getCostDataset() + "/s" + s;
			N5Utils.save(crop, out, dataset, in.getDatasetAttributes("/cost/s" + s).getBlockSize(), new GzipCompression());
			out.setAttribute(dataset, "downsamplingFactors", f);
			System.out.println("MINI|" + dataset + " " + w + "x" + h + "x" + nz);
		}
		// the entry points only check that these exist and read the dimensions of the pixel dataset
		for (final String dataset : new String[] {rawStack.getIC3DPixelDatasetS0(), rawStack.getIC3DMaskDatasetS0()})
			out.createDataset(dataset, new long[] {cropSize, cropSize, nz}, new int[] {1024, 1024, (int)nz}, DataType.UINT8, new GzipCompression());
		out.setAttribute("/", CROP_ORIGIN, new long[] {cropX, cropY});
	}

	static void fit(final String[] args) throws Exception {
		final SparkComputeCostMultiSem.Options options = new SparkComputeCostMultiSem.Options(args);
		if (!options.isParsedSuccessfully())
			throw new IllegalArgumentException("arguments were not parsed successfully");
		final JavaSparkContext sc = new JavaSparkContext(new SparkConf().setAppName("MiniTools"));
		sc.setLogLevel("ERROR");
		SparkComputeCostMultiSem.computeCostAndSurfaceFit(options, sc);
		sc.close();
	}

	@SuppressWarnings("unchecked")
	static void eval(final String miniN5, final RawStack rawStack, final long x, final long y, final String[] groups) throws Exception {

		final N5Reader n5 = new N5FSReader(miniN5);
		final long[] origin = n5.getAttribute("/", CROP_ORIGIN, long[].class);
		int s = 0;
		while (!n5.exists(rawStack.getCostDataset() + "/s" + s))
			++s;
		final String costDataset = rawStack.getCostDataset() + "/s" + s;
		final double[] f = n5.getAttribute(costDataset, "downsamplingFactors", double[].class);
		final RandomAccessibleInterval<UnsignedByteType> cost = N5Utils.open(n5, costDataset);
		final RandomAccess<UnsignedByteType> c = cost.randomAccess();
		final int nz = (int)cost.dimension(2);
		final long px = (long)Math.floor((x - origin[0]) / f[0]), py = (long)Math.floor((y - origin[1]) / f[1]);
		final long wx = (long)(450 / f[0]), wy = (long)(100 / f[1]);

		for (final String group : groups.length > 0 ? groups : new String[] {rawStack.getHeightfieldsDataset()}) {
			final RandomAccess<FloatType> max = ((RandomAccessibleInterval<FloatType>)N5Utils.open(n5, group + "/s" + s + "/max")).randomAccess();
			int withLine = 0, onLine = 0;
			double lowest = Double.MAX_VALUE, highest = -Double.MAX_VALUE;
			for (long yy = Math.max(0, py - wy); yy <= Math.min(cost.max(1), py + wy); ++yy)
				for (long xx = Math.max(0, px - wx); xx <= Math.min(cost.max(0), px + wx); ++xx) {
					int lineZ = -1, lineCost = Integer.MAX_VALUE;
					for (int z = 5; z <= Math.min(nz - 1, 76); ++z) {
						c.setPosition(new long[] {xx, yy, z});
						if (c.get().get() < lineCost) {
							lineCost = c.get().get();
							lineZ = z;
						}
					}
					max.setPosition(new long[] {xx, yy});
					final double height = max.get().getRealDouble();
					lowest = Math.min(lowest, height);
					highest = Math.max(highest, height);
					if (lineCost <= 110) {
						++withLine;
						if (Math.abs(height - lineZ) <= 3)
							++onLine;
					}
				}
			System.out.println(String.format(
					"MINI|%s: s%d max surface on the low-cost line in %.1f%% of %d columns, z %.1f..%.1f, stored block size %s",
					group, s, 100.0 * onLine / Math.max(1, withLine), withLine, lowest, highest,
					Arrays.toString(n5.getDatasetAttributes(group + "/s" + s + "/max").getBlockSize())));
		}
	}
}
