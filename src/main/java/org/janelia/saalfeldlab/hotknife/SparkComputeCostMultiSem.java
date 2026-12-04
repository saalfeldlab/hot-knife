/**
 * License: GPL
 * -
 * This program is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License 2
 * as published by the Free Software Foundation.
 * -
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 * -
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 59 Temple Place - Suite 330, Boston, MA  02111-1307, USA.
 */
package org.janelia.saalfeldlab.hotknife;

import java.io.IOException;
import java.io.Serializable;
import java.util.Collections;

import org.apache.spark.SparkConf;
import org.apache.spark.api.java.JavaSparkContext;
import org.janelia.saalfeldlab.hotknife.surface.AbstractSurfaceFit;
import org.janelia.saalfeldlab.hotknife.surface.CostPyramid;
import org.janelia.saalfeldlab.hotknife.surface.GradientCost;
import org.janelia.saalfeldlab.hotknife.surface.HeightField;
import org.janelia.saalfeldlab.hotknife.surface.SingleSurfaceFit;
import org.janelia.saalfeldlab.hotknife.util.N5Path;
import org.janelia.saalfeldlab.hotknife.util.N5RetryUtil;
import org.janelia.saalfeldlab.hotknife.util.N5Util;
import org.janelia.saalfeldlab.n5.N5Reader;
import org.janelia.saalfeldlab.n5.N5Writer;
import org.kohsuke.args4j.CmdLineException;
import org.kohsuke.args4j.CmdLineParser;
import org.kohsuke.args4j.Option;

import bdv.util.Bdv;
import bdv.util.BdvFunctions;
import bdv.util.BdvOptions;
import bdv.util.BdvStackSource;
import bdv.viewer.DisplayMode;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.position.FunctionRandomAccessible;
import net.imglib2.realtransform.AffineTransform3D;
import net.imglib2.type.numeric.ARGBType;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.type.numeric.real.FloatType;
import net.imglib2.util.Util;
import net.imglib2.util.ValuePair;
import net.imglib2.view.Views;

/**
 * Computes the cost pyramid for the surface of a multi-SEM slab with a {@link GradientCost} and, if
 * {@code --surfaceN5Output} is given, fits the surface to it with {@link SparkSurfaceFit}.
 * <p>
 * The surface normal is z. The first scale level is computed from the raw data with the downsampling factors of
 * the first {@code --costSteps} if {@code --inputN5Group} (and {@code --maskN5Group}) have such a scale level,
 * otherwise from the raw data that this step subsamples. Each further step downsamples the previous scale level,
 * see {@link CostPyramid}. The levels are written to {@code [costN5Group]/s[firstStepScaleNumber]} and up.
 * <p>
 * Only the surface "max" is fitted. Because everything that flattens does so between two surfaces, an empty
 * dataset "min" is written next to it, which reads as the first layer of the volume.
 * <p>
 * {@code --debugMode} computes the cost of one tile and fits the surface to it in memory instead. It writes
 * nothing and does not use Spark, but it needs a display, so run it locally or with X11 forwarding. The tile is
 * the one given by {@code --debugBlockX} and {@code --debugBlockY}, or the one in the middle of the volume if they
 * are omitted. The tile that contains the full resolution position (x, y) is
 * (x / (blockSize[0] * costSteps[0]), y / (blockSize[1] * costSteps[1])), with the block size of the raw dataset
 * and the first cost steps.
 * <p>
 * The result is shown in BigDataViewer in the coordinates of the raw data, as sources that shift + their number
 * switches on and off (the input and the surface are on at the start):
 * <ol>
 * <li>Input: the raw data of the tile. Check that it is loaded correctly, that no parts are missing and that the
 * intensity range is reasonable.</li>
 * <li>Mask: 0 is no data, everything else is data. A column with a masked voxel has no data at all. Empty if
 * there is no mask.</li>
 * <li>Derivative: 255 minus the bright-to-dark drop of the inverted raw data along the surface normal. The
 * surface should be a dark band. Noise and imaging artifacts are dark spots elsewhere; {@code --median} reduces
 * them.</li>
 * <li>Cost: the derivative with four times the contrast, smoothed along the surface normal with
 * {@code --smoothCost}, and clamped to 0 to 255. The surface goes where the cost is low, so the minima should be
 * at the boundary of the tissue and nowhere else. If the cost is the same everywhere, the input is empty or
 * constant, or the mask excludes everything.</li>
 * <li>Surface: the surface that fits the cost of this tile. It is close to, but not the same as the surface of
 * a normal run, which goes through all scale levels and sees the neighboring tiles.</li>
 * </ol>
 *
 * @author Stephan Saalfeld &lt;saalfelds@janelia.hhmi.org&gt;
 */
public class SparkComputeCostMultiSem {

	/* lateral steps of the first fit of the debug tile, in pixels of cost */
	private static final int DEBUG_FIT_STEPS = 8;

	@SuppressWarnings("DefaultAnnotationParam")
	public static class Options extends AbstractOptions implements Serializable {

		@Option(name = "--inputN5Path", required = true, usage = "input N5 path, e.g. /nrs/flyem/data/tmp/Z0115-22.n5")
		private String n5Path = null;

		@Option(name = "--outputN5Path", required = true, usage = "output N5 path, e.g. /nrs/flyem/data/tmp/Z0115-22.n5")
		private String outputN5Path = null;

		@Option(name = "--inputN5Group", required = true, usage = "N5 dataset, e.g. /zcorr/Sec26")
		private String inputDatasetName = null;

		@Option(name = "--costN5Group", required = true, usage = "N5 dataset, e.g. /cost/Sec26")
		private String costDatasetName = null;

		@Option(name = "--maskN5Group", required = false, usage = "N5 dataset, e.g. /mask/Sec26")
		private String maskDatasetName = null;

		@Option(name = "--firstStepScaleNumber",
				usage = "scale number for first cost step, e.g. 1 for s1")
		private int firstStepScaleNumber = 1;

		public String getCostDatasetName(final int index) {
			return costDatasetName + "/s" + (firstStepScaleNumber + index);
		}

		@Option(name = "--costSteps",
				aliases = { "-f", "--factors" },
				usage = "Step sizes for computing cost, e.g. 6,6,1. " +
						"Specify multiple values for downsampling where each factor builds on the last.")
		private String[] costStepsStrings = {
				"6,6,1", "2,2,1", "2,2,1", "2,2,1", "2,2,1", "2,2,1", "2,2,1", "2,2,1" //, "1,4,1", "1,4,1", "1,4,1" -- no downsampling in Z ever, too small
		};

		private int[][] costSteps;

		@Option(name = "--bottomLayerCost", usage = "value to use for bottom cost layer (default: 250)")
		private int bottomLayerCost = 250;

		@Option(name = "--median", usage = "uses median (r=3 in z) before cost computation")
		private boolean median = false;

		@Option(name = "--smoothCost", usage = "smoothes cost in z (s=1.0)")
		private boolean smoothCost = false;

		@Option(name = "--surfaceN5Output", usage = "N5 output group for surface heightfields, e.g. /heightfields/Sec39/v1_acquire_trimmed_sp1, omit to skip surface fit")
		private String surfaceN5Output = null;

		@Option(name = "--surfaceFirstScale", usage = "initial scale index, e.g. 8")
		private int surfaceFirstScale = 8;

		@Option(name = "--surfaceLastScale", usage = "terminal scale index, e.g. 1")
		private int surfaceLastScale = 1;

		@Option(name = "--maxDeltaZ", usage = "maximum slope of the surface in original pixels, at all scale levels (default: 0.2)")
		private double maxDeltaZ = 0.2;

		@Option(name = "--scaleMaxDeltaZ", usage = "maximum slope of the surface in original pixels for individual scale levels, as comma separated scale:slope pairs, e.g. 6:0.3 to use 0.3 only when processing s6.  A scale level listed here uses this slope instead of --maxDeltaZ.")
		private String scaleMaxDeltaZ = null;

		@Option(name = "--surfaceBlockSize", usage = "surface block size in pixels, e.g. 128,128")
		private String surfaceBlockSizeString = "128,128";

		private long[] getSurfaceBlockSize() {
			return parseCSLongArray(surfaceBlockSizeString);
		}

		@Option(name = "--surfaceOutputBlockSize", usage = "block size in pixels for the last scale's height fields, e.g. 4096,4096.  The surface fit still runs on --surfaceBlockSize blocks and the last scale is copied into these blocks afterwards.  Omit to keep --surfaceBlockSize.")
		private String surfaceOutputBlockSizeString = null;

		private long[] getSurfaceOutputBlockSize() {
			return surfaceOutputBlockSizeString == null ? null : parseCSLongArray(surfaceOutputBlockSizeString);
		}

		@Option(name = "--localSparkBindAddress", usage = "specify Spark bind address as localhost")
		private boolean localSparkBindAddress = false;

		@Option(name = "--debugMode", usage = "show the cost and the surface of a single tile instead of computing anything")
		private boolean debugMode = false;

		@Option(name = "--debugBlockX", usage = "X coordinate of the tile to show in debug mode (e.g., 53), default: the middle")
		private Long debugBlockX = null;

		@Option(name = "--debugBlockY", usage = "Y coordinate of the tile to show in debug mode (e.g., 34), default: the middle")
		private Long debugBlockY = null;

		public Options(final String[] args) {

			final CmdLineParser parser = new CmdLineParser(this);

			try {
				parser.parseArgument(args);
				costSteps = new int[costStepsStrings.length][3];

				for (int i = 0; i < costStepsStrings.length; i++) {
					if (!parseCSIntArray(costStepsStrings[i], costSteps[i]))
						throw new CmdLineException(
								parser,
								"--costSteps must be three comma-separated integers, e.g. 6,6,1, not '" + costStepsStrings[i] + "'",
								null);
				}

				// fail here rather than after the cost has been computed if the per-scale slopes are not usable
				try {
					SparkSurfaceFit.parseScaleMaxDeltaZ(scaleMaxDeltaZ, surfaceFirstScale, surfaceLastScale);
				} catch (final IllegalArgumentException e) {
					throw new CmdLineException(parser, "--scaleMaxDeltaZ: " + e.getMessage(), e);
				}

				parsedSuccessfully = true;
			} catch (final CmdLineException e) {
				System.err.println(e.getMessage());
				parser.printUsage(System.err);
			}
		}

		public int[] getCostSteps(final int index) {
			return costSteps[index];
		}
	}

	private static void computeCost(
			final JavaSparkContext sparkContext,
			final Options options) throws IOException {

		logMessage("computeCost: entry");

		System.out.println("median Z: " + options.median );
		System.out.println("smooth cost Z: " + options.smoothCost );
		System.out.println("surfaceBlockSize: " + Util.printCoordinates(options.getSurfaceBlockSize()) );

		CostPyramid.compute(
				sparkContext,
				costFunction(options),
				options.n5Path,
				options.inputDatasetName,
				options.maskDatasetName,
				2, // the surface normal of multi-sem is z
				options.outputN5Path,
				options.costDatasetName,
				options.firstStepScaleNumber,
				options.costSteps);

		logMessage("computeCost: exit");
	}

	private static void computeSurfaceFit(
			final JavaSparkContext sparkContext,
			final Options options) throws IOException {

		logMessage("computeSurfaceFit: entry, n5Path=" + options.outputN5Path + ", outGroup=" + options.surfaceN5Output);

		// multi-sem: no need to permute
		final SparkSurfaceFit sparkSurfaceFit = new SparkSurfaceFit(
				options.outputN5Path,
				options.outputN5Path,
				options.costDatasetName,
				options.surfaceN5Output,
				options.surfaceFirstScale,
				options.surfaceLastScale,
				options.maxDeltaZ,
				options.maxDeltaZ,
				options.maxDeltaZ,
				options.scaleMaxDeltaZ,
				2,
				surfaceFit());
		sparkSurfaceFit.callWithSparkContext(sparkContext, options.getSurfaceBlockSize(), options.getSurfaceOutputBlockSize());

		// everything that flattens does so between two surfaces, the other one is the first layer of the volume
		// (blocks that do not exist are 0)
		try (final N5Writer n5 = N5Util.createN5Writer(options.outputN5Path)) {
			for (int s = options.surfaceLastScale; s <= options.surfaceFirstScale; ++s) {
				final String group = options.surfaceN5Output + "/s" + s;
				N5RetryUtil.executeMetadataWriteWithRetry(() -> {
					n5.createDataset(group + "/min", n5.getDatasetAttributes(group + "/max"));
					n5.setAttribute(group + "/min", "avg", 0.0);
				}, "create " + group + "/min");
			}
		}

		logMessage("computeSurfaceFit: exit");
	}

	private static GradientCost costFunction(final Options options) {
		return new GradientCost(options.median, options.smoothCost, options.bottomLayerCost);
	}

	// multi-sem: thin band, nothing to find outside the volume
	private static SingleSurfaceFit surfaceFit() {
		return new SingleSurfaceFit("max", 5, 255);
	}

	/**
	 * Debug mode: computes the cost and the surface of a single tile in memory and shows them.
	 */
	private static void debug(final Options options) {

		// what the first scale level is computed from
		final String[] scale = CostPyramid.findScale(
				options.n5Path, options.inputDatasetName, options.maskDatasetName, options.getCostSteps(0));
		final String rawDataset = scale == null ? options.inputDatasetName : scale[0];
		final String maskDataset = scale == null ? options.maskDatasetName : scale[1];
		final int[] costSteps = scale == null ? options.getCostSteps(0) : new int[] {1, 1, 1};

		// the given tile or the one in the middle
		final long[] gridCoord;
		if (options.debugBlockX != null && options.debugBlockY != null) {
			gridCoord = new long[] {options.debugBlockX, options.debugBlockY};
		} else {
			try (final N5Reader n5 = N5Util.createN5Reader(options.n5Path)) {
				final int[] blockSize = n5.getAttribute(rawDataset, "blockSize", int[].class);
				final long[] size = n5.getAttribute(rawDataset, "dimensions", long[].class);
				gridCoord = new long[]{
						(long) Math.ceil((float) size[0] / costSteps[0] / blockSize[0]) / 2,
						(long) Math.ceil((float) size[1] / costSteps[1] / blockSize[1]) / 2};
			}
		}

		final ValuePair<RandomAccessibleInterval<UnsignedByteType>, RandomAccessibleInterval<UnsignedByteType>> tile =
				CostPyramid.openTile(options.n5Path, rawDataset, maskDataset, 2, costSteps, gridCoord);
		final RandomAccessibleInterval<UnsignedByteType> raw = tile.getA();
		final RandomAccessibleInterval<UnsignedByteType> mask = tile.getB();

		final GradientCost costFunction = costFunction(options);
		final RandomAccessibleInterval<UnsignedByteType> cost = costFunction.compute(raw, mask, costSteps);
		final RandomAccessibleInterval<FloatType> surface = fitTile(cost, options);

		// in the coordinates of the raw data
		final AffineTransform3D rawTransform = new AffineTransform3D();
		rawTransform.translate(raw.min(0), raw.min(1), raw.min(2));
		final AffineTransform3D costTransform = new AffineTransform3D();
		costTransform.set(
				costSteps[0], 0, 0, raw.min(0),
				0, costSteps[1], 0, raw.min(1),
				0, 0, costSteps[2], raw.min(2));

		final String title = " [" + gridCoord[0] + "," + gridCoord[1] + "]";
		final Bdv bdv = show(null, Views.zeroMin(raw), "Input" + title, rawTransform, true);
		// without a mask, an empty source keeps the numbers of the sources the same
		show(bdv, mask == null ? Views.interval(empty(), cost) : Views.zeroMin(mask), "Mask" + title, mask == null ? costTransform : rawTransform, false);
		show(bdv, costFunction.derivative(raw, mask, costSteps), "Derivative" + title, costTransform, false);
		show(bdv, cost, "Cost" + title, costTransform, false).setColor(new ARGBType(0x00ff00));
		if (surface == null)
			System.out.println("The cost of the tile is the same everywhere, there is no surface to fit.");
		show(bdv, surface == null ? Views.interval(empty(), cost) : surfaceVoxels(surface, cost), "Surface" + title, costTransform, true)
				.setColor(new ARGBType(0xff00ff));
		bdv.getBdvHandle().getViewerPanel().state().setDisplayMode(DisplayMode.FUSED);
	}

	private static BdvStackSource<UnsignedByteType> show(
			final Bdv bdv,
			final RandomAccessibleInterval<UnsignedByteType> img,
			final String name,
			final AffineTransform3D transform,
			final boolean active) {

		final BdvOptions bdvOptions = Bdv.options().sourceTransform(transform);
		final BdvStackSource<UnsignedByteType> source = BdvFunctions.show(img, name, bdv == null ? bdvOptions : bdvOptions.addTo(bdv));
		source.setDisplayRange(0, 255);
		source.setActive(active);
		return source;
	}

	private static FunctionRandomAccessible<UnsignedByteType> empty() {
		return new FunctionRandomAccessible<>(3, (position, value) -> value.set(0), UnsignedByteType::new);
	}

	/**
	 * @return a volume on the interval of cost that is 255 in the voxel of each column that the surface goes
	 * through and 0 everywhere else
	 */
	private static RandomAccessibleInterval<UnsignedByteType> surfaceVoxels(
			final RandomAccessibleInterval<FloatType> surface,
			final RandomAccessibleInterval<UnsignedByteType> cost) {

		// a copy, because the viewer reads from many threads
		final int width = (int)cost.dimension(0);
		final float[] heights = new float[width * (int)cost.dimension(1)];
		int k = 0;
		for (final FloatType height : Views.flatIterable(surface))
			heights[k++] = height.get();

		return Views.interval(
				new FunctionRandomAccessible<>(
						3,
						(position, value) -> {
							final float height = heights[position.getIntPosition(0) + width * position.getIntPosition(1)];
							value.set(Math.round(height) == position.getIntPosition(2) ? 255 : 0);
						},
						UnsignedByteType::new),
				cost);
	}

	/**
	 * Fits the surface of one tile in memory: from scratch on every {@link #DEBUG_FIT_STEPS}-th column, then
	 * refined on all columns. This is not what {@link SparkSurfaceFit} finds, which goes through all scale levels
	 * and sees the neighboring tiles.
	 *
	 * @param cost the cost of the tile, with the minimum at 0
	 * @return the height field in pixels of cost, null if no column of the tile has data
	 */
	static RandomAccessibleInterval<FloatType> fitTile(
			final RandomAccessibleInterval<UnsignedByteType> cost,
			final Options options) {

		final int[] factors = options.getCostSteps(0);
		final double dzScale = (double)factors[0] / factors[2];
		final SingleSurfaceFit fit = surfaceFit();

		// ponytail: the column in the middle of each DEBUG_FIT_STEPS x DEBUG_FIT_STEPS columns instead of their
		// mean, which is what the cost pyramid has; average if the first fit turns out too noisy
		final long offset = DEBUG_FIT_STEPS / 2;
		final RandomAccessibleInterval<UnsignedByteType> coarse = Views.subsample(
				Views.offsetInterval(
						cost,
						new long[] {offset, offset, 0},
						new long[] {cost.dimension(0) - offset, cost.dimension(1) - offset, cost.dimension(2)}),
				DEBUG_FIT_STEPS, DEBUG_FIT_STEPS, 1);
		final RandomAccessibleInterval<UnsignedByteType> coarseMask = AbstractSurfaceFit.costMask(coarse);
		if (SparkSurfaceFit.maskEmpty(Views.iterable(coarseMask)))
			return null;

		final RandomAccessibleInterval<FloatType> prior = fit.init(
				coarse,
				coarseMask,
				(int)Math.max(1, Math.round(DEBUG_FIT_STEPS * dzScale * options.maxDeltaZ)),
				factors[2]).get(0);
		final double avg = AbstractSurfaceFit.weightedAverage(Views.flatIterable(prior), Views.flatIterable(coarseMask));

		return fit.refine(
				cost,
				AbstractSurfaceFit.costMask(cost),
				Collections.singletonList(new HeightField(prior, avg)),
				new double[] {DEBUG_FIT_STEPS, DEBUG_FIT_STEPS, 1},
				(int)Math.max(1, Math.round(dzScale * options.maxDeltaZ))).get(0);
	}

	public static void main(final String... args) throws IOException {

		final Options options = new Options(args);

		if (!options.parsedSuccessfully)
			return;

		if (options.debugMode) {
			debug(options);
			return;
		}

		final SparkConf conf = new SparkConf().setAppName("SparkComputeCostMultiSem");
		if (options.localSparkBindAddress) {
			conf.set("spark.driver.bindAddress", "127.0.0.1");
		}
		final JavaSparkContext sc = new JavaSparkContext(conf);

		computeCostAndSurfaceFit(options, sc);

		sc.close();
	}

	/**
	 * Computes the cost unless its first scale level exists already, then fits the surface if
	 * {@code --surfaceN5Output} is given.
	 */
	public static void computeCostAndSurfaceFit(
			final Options options,
			final JavaSparkContext sc) throws IOException {

		try (final N5Reader n5 = new N5Path(options.outputN5Path).openReader()) {

			final String firstCostDataset = options.getCostDatasetName(0);
			if (n5.exists(firstCostDataset)) {
				logMessage("computeCostAndSurfaceFit: outputN5Path " + options.outputN5Path +
						   " firstCostDataset " + firstCostDataset + " already exists, skipping cost computation");
			} else {
				computeCost(sc, options);
			}

		}

		if (options.surfaceN5Output != null)
			computeSurfaceFit(sc, options);
	}

	private static void logMessage(final String message) {
		org.janelia.saalfeldlab.hotknife.util.Util.logMessage(SparkComputeCostMultiSem.class.getName(), message);
	}
}
