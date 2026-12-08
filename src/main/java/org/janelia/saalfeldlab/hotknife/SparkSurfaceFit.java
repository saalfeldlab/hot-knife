/**
 * License: GPL
 *
 * This program is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License 2
 * as published by the Free Software Foundation.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 59 Temple Place - Suite 330, Boston, MA  02111-1307, USA.
 */
package org.janelia.saalfeldlab.hotknife;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;

import org.apache.spark.SparkConf;
import org.apache.spark.api.java.JavaRDD;
import org.apache.spark.api.java.JavaSparkContext;
import org.janelia.saalfeldlab.hotknife.surface.AbstractSurfaceFit;
import org.janelia.saalfeldlab.hotknife.surface.HeightField;
import org.janelia.saalfeldlab.hotknife.surface.MultiSurfaceFit;
import org.janelia.saalfeldlab.hotknife.surface.SurfaceFit;
import org.janelia.saalfeldlab.hotknife.util.Grid;
import org.janelia.saalfeldlab.hotknife.util.N5RetryUtil;
import org.janelia.saalfeldlab.hotknife.util.N5Util;
import org.janelia.saalfeldlab.n5.DataType;
import org.janelia.saalfeldlab.n5.DatasetAttributes;
import org.janelia.saalfeldlab.n5.GzipCompression;
import org.janelia.saalfeldlab.n5.N5Reader;
import org.janelia.saalfeldlab.n5.N5Writer;
import org.janelia.saalfeldlab.n5.imglib2.N5Utils;

import net.imglib2.FinalInterval;
import net.imglib2.IterableInterval;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.converter.Converters;
import net.imglib2.type.Type;
import net.imglib2.type.numeric.IntegerType;
import net.imglib2.type.numeric.NumericType;
import net.imglib2.type.numeric.RealType;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.type.numeric.real.FloatType;
import net.imglib2.util.Intervals;
import net.imglib2.view.IntervalView;
import net.imglib2.view.Views;
import picocli.CommandLine;
import picocli.CommandLine.Option;

import static org.janelia.saalfeldlab.hotknife.AbstractOptions.parseCSLongArray;
import static org.janelia.saalfeldlab.hotknife.surface.AbstractSurfaceFit.costMask;
import static org.janelia.saalfeldlab.hotknife.surface.AbstractSurfaceFit.sumWeightedValues;
import static org.janelia.saalfeldlab.hotknife.surface.AbstractSurfaceFit.weightedAverage;

/**
 *
 *
 * @author Stephan Saalfeld &lt;saalfelds@janelia.hhmi.org&gt;
 */
public class SparkSurfaceFit implements Callable<Void>{

	@Option(names = {"--n5Path"}, required = true, description = "N5 path, e.g. /nrs/flyem/data/tmp/Z0115-22.n5")
	private String n5Path = null;

	@Option(names = {"--n5FieldPath"}, required = true, description = "N5 output path for height fields, e.g. /nrs/flyem/data/tmp/Z0115-22.n5")
	private String n5FieldPath = null;

	@Option(names = {"-i", "--n5CostInput"}, required = true, description = "N5 input group for cost, e.g. /cost-0")
	private String inGroup = null;

	@Option(names = {"--n5Raw"}, description = "ignored, it was only used for visualization")
	private String rawGroup = null;

	@Option(names = {"-o", "--n5SurfaceOutput"}, required = true, description = "N5 output group for , e.g. /surface-1")
	private String outGroup = null;

	@Option(names = {"--firstScale"}, description = "initial scale index, e.g. 8")
	private int firstScaleIndex = 0;

	@Option(names = {"--lastScale"}, description = "terminal scale index, e.g. 1")
	private int lastScaleIndex = 0;

	@Option(names = {"-z", "--maxDeltaZ"}, description = "maximum slope of the surface in original pixels, e.g. 0.25")
	private double maxDeltaZ = 0.25;

	@Option(names = {"--initMaxDeltaZ"}, description = "maximum slope of the surface in original pixels in the first scale level (initialization), e.g. 0.25")
	private double initMaxDeltaZ = 0.25;

	@Option(names = {"--finalMaxDeltaZ"}, description = "maximum slope of the surface in original pixels in the last scale level (s1 usually), e.g. 0.25")
	private double finalMaxDeltaZ = 0.25;

	@Option(names = {"--scaleMaxDeltaZ"}, description = "maximum slope of the surface in original pixels for individual scale levels, as comma separated scale:slope pairs, e.g. 6:0.3 or 6:0.3,5:0.2.  A scale level listed here uses this slope instead of --maxDeltaZ, --initMaxDeltaZ or --finalMaxDeltaZ.")
	private String scaleMaxDeltaZString = null;

	/* slopes parsed from scaleMaxDeltaZString by scale index, parsed on first use */
	private Map<Integer, Double> scaleMaxDeltaZ = null;

	@Option(names = {"--minDistance"}, description = "minimum distance between the both surfaces, e.g. 1000")
	private double minDistance = 1;

	@Option(names = {"--maxDistance"}, description = "maximum distance between the both surfaces, e.g. 3500")
	private double maxDistance = Double.MAX_VALUE;

	@Option(names = {"--multiSem"}, description = "FIB-SEM datasets needed to be permuted, Multi-Sem once not, plus some more parameters are different")
	private boolean multiSem = false;

	@Option(names = "--blockSize", description = "surface block size in pixels, e.g. 128,128")
	private String blockSizeString = "128,128";

	private long[] getBlockSize() {
		return parseCSLongArray(blockSizeString);
	}

	@Option(names = "--outputBlockSize", description = "block size in pixels for the last scale's height fields, e.g. 4096,4096.  The fit still runs on --blockSize blocks and the last scale is copied into these blocks afterwards.  Omit to keep --blockSize.")
	private String outputBlockSizeString = null;

	private long[] getOutputBlockSize() {
		return outputBlockSizeString == null ? null : parseCSLongArray(outputBlockSizeString);
	}

	/* null: the fit that goes with the options */
	private SurfaceFit fit = null;

	/*
	--n5Path /nrs/flyem/render/n5/Z0720_07m_BR
	--n5FieldPath /nrs/flyem/render/n5/Z0720_07m_BR
	--n5CostInput /cost_new/Sec32/v3_acquire_trimmed_align_5_ic___20210503_161648_gauss
	--n5SurfaceOutput=/heightfields/Sec32/v3_acquire_trimmed_align_5_ic___20210503_161648_gauss_slope_sp
	--n5Raw /z_corr/Sec32/v3_acquire_trimmed_align_5_ic___20210503_161648
	--firstScale=8
	--lastScale=1
	--maxDeltaZ=0.15
	--initMaxDeltaZ=0.15
	--minDistance=2000
	--maxDistance=4000
	*/

	public SparkSurfaceFit() {
	}

	/**
	 * @param n5Path container of the cost
	 * @param n5FieldPath container of the height fields
	 * @param inGroup group of the cost pyramid, with the datasets s[lastScaleIndex] to s[firstScaleIndex]
	 * @param outGroup group of the height fields, each surface is written to outGroup/s[scale]/[name]
	 * @param firstScaleIndex scale at which the fit starts from scratch
	 * @param lastScaleIndex scale of the result
	 * @param maxDeltaZ maximum slope of the surfaces in original pixels
	 * @param initMaxDeltaZ maxDeltaZ at firstScaleIndex
	 * @param finalMaxDeltaZ maxDeltaZ at lastScaleIndex
	 * @param normalAxis dimension of the cost along which the surfaces are found (1 or 2)
	 * @param fit which surfaces to fit and how
	 */
	public SparkSurfaceFit(final String n5Path,
						   final String n5FieldPath,
						   final String inGroup,
						   final String outGroup,
						   final int firstScaleIndex,
						   final int lastScaleIndex,
						   final double maxDeltaZ,
						   final double initMaxDeltaZ,
						   final double finalMaxDeltaZ,
						   final int normalAxis,
						   final SurfaceFit fit) {
		this(n5Path, n5FieldPath, inGroup, outGroup, firstScaleIndex, lastScaleIndex,
			 maxDeltaZ, initMaxDeltaZ, finalMaxDeltaZ, null, normalAxis, fit);
	}

	/**
	 * @param scaleMaxDeltaZString maximum slope for individual scale levels as comma separated scale:slope pairs,
	 *                             e.g. 6:0.3, or null to use maxDeltaZ, initMaxDeltaZ and finalMaxDeltaZ everywhere
	 *                             (see {@link #parseScaleMaxDeltaZ})
	 */
	public SparkSurfaceFit(final String n5Path,
						   final String n5FieldPath,
						   final String inGroup,
						   final String outGroup,
						   final int firstScaleIndex,
						   final int lastScaleIndex,
						   final double maxDeltaZ,
						   final double initMaxDeltaZ,
						   final double finalMaxDeltaZ,
						   final String scaleMaxDeltaZString,
						   final int normalAxis,
						   final SurfaceFit fit) {
		this.n5Path = n5Path;
		this.n5FieldPath = n5FieldPath;
		this.inGroup = inGroup;
		this.outGroup = outGroup;
		this.firstScaleIndex = firstScaleIndex;
		this.lastScaleIndex = lastScaleIndex;
		this.maxDeltaZ = maxDeltaZ;
		this.initMaxDeltaZ = initMaxDeltaZ;
		this.finalMaxDeltaZ = finalMaxDeltaZ;
		this.scaleMaxDeltaZString = scaleMaxDeltaZString;
		this.multiSem = normalAxis == 2;
		this.fit = fit;
	}

	/**
	 * Parse the maximum slopes given for individual scale levels.
	 *
	 * @param scaleMaxDeltaZString comma separated scale:slope pairs, e.g. 6:0.3 or 6:0.3,5:0.2 (null or empty for none)
	 * @param firstScaleIndex initial (coarsest) scale index of the fit
	 * @param lastScaleIndex terminal (finest) scale index of the fit
	 *
	 * @return maximum slope by scale index, empty if none are given
	 *
	 * @throws IllegalArgumentException if a pair is malformed, a slope is not a positive number,
	 *                                  a scale is listed twice or a scale is not one the fit processes
	 */
	public static Map<Integer, Double> parseScaleMaxDeltaZ(final String scaleMaxDeltaZString,
														   final int firstScaleIndex,
														   final int lastScaleIndex) {

		final Map<Integer, Double> scaleMaxDeltaZ = new TreeMap<>();
		if ((scaleMaxDeltaZString == null) || scaleMaxDeltaZString.trim().isEmpty())
			return scaleMaxDeltaZ;

		for (final String pair : scaleMaxDeltaZString.split(",")) {

			final String[] scaleAndSlope = pair.split(":");
			final int scaleIndex;
			final double slope;
			try {
				if (scaleAndSlope.length != 2)
					throw new NumberFormatException();
				scaleIndex = Integer.parseInt(scaleAndSlope[0].trim());
				slope = Double.parseDouble(scaleAndSlope[1].trim());
			} catch (final NumberFormatException e) {
				throw new IllegalArgumentException(
						"cannot parse '" + pair + "' in per-scale slopes '" + scaleMaxDeltaZString +
						"', expected comma separated scale:slope pairs, e.g. 6:0.3");
			}

			if (! (slope > 0) || Double.isInfinite(slope))
				throw new IllegalArgumentException(
						"slope for scale " + scaleIndex + " in per-scale slopes '" + scaleMaxDeltaZString +
						"' must be a positive number");

			if ((scaleIndex > firstScaleIndex) || (scaleIndex < lastScaleIndex))
				throw new IllegalArgumentException(
						"scale " + scaleIndex + " in per-scale slopes '" + scaleMaxDeltaZString +
						"' is not processed, the fit runs from scale " + firstScaleIndex + " to scale " + lastScaleIndex);

			if (scaleMaxDeltaZ.put(scaleIndex, slope) != null)
				throw new IllegalArgumentException(
						"scale " + scaleIndex + " is listed more than once in per-scale slopes '" + scaleMaxDeltaZString + "'");
		}

		return scaleMaxDeltaZ;
	}

	/**
	 * @return the maximum slope of the surface in original pixels to use when processing the given scale level:
	 *         the slope given for this scale level if there is one, otherwise initMaxDeltaZ for the first scale level,
	 *         finalMaxDeltaZ for the last scale level and maxDeltaZ for all scale levels in between
	 */
	double getMaxDeltaZ(final int scaleIndex) {

		if (scaleMaxDeltaZ == null)
			scaleMaxDeltaZ = parseScaleMaxDeltaZ(scaleMaxDeltaZString, firstScaleIndex, lastScaleIndex);

		final Double scaleSlope = scaleMaxDeltaZ.get(scaleIndex);
		if (scaleSlope != null)
			return scaleSlope;
		else if (scaleIndex == firstScaleIndex)
			return initMaxDeltaZ;
		else if (scaleIndex == lastScaleIndex)
			return finalMaxDeltaZ;
		else
			return maxDeltaZ;
	}

	/**
	 * The surface fits that go with --multiSem and without it.
	 */
	private static AbstractSurfaceFit defaultFit(final double minDistance, final double maxDistance, final boolean multiSem) {

		return multiSem
				? new MultiSurfaceFit(minDistance, maxDistance, 5, 255)
				: new MultiSurfaceFit(minDistance, maxDistance, 15, null);
	}

	/**
	 * FIB-SEM datasets (x, y, z) need to be permuted because the surfaces are found along y, multi-SEM ones do not.
	 */
	private static int normalAxis(final boolean multiSem) {
		return multiSem ? 2 : 1;
	}

	private static <T> RandomAccessibleInterval<T> normalLast(final RandomAccessibleInterval<T> img, final int normalAxis) {
		return normalAxis == 2 ? img : Views.permute(img, normalAxis, 2);
	}

	private static double[] normalLast(final double[] values, final int normalAxis) {
		return new double[] {values[0], values[3 - normalAxis], values[normalAxis]};
	}

	/**
	 * See {@link AbstractSurfaceFit#maskSlice}.
	 */
	public static <T extends Type<T>, M extends NumericType<M>> void maskSlice(
			final RandomAccessibleInterval<T> slice,
			final RandomAccessibleInterval<M> mask,
			final T value) {

		AbstractSurfaceFit.maskSlice(slice, mask, value);
	}


	private static <T extends RealType<T>> double[] minMax(
			final IterableInterval<T> values) {

		final double[] minMax = new double[]{Double.MAX_VALUE, -Double.MAX_VALUE};

		for (final T value : values) {
			final double v = value.getRealDouble();
			if (minMax[0] > v) minMax[0] = v;
			if (minMax[1] < v) minMax[1] = v;
		}
		return minMax;
	}


	static boolean maskEmpty(final Iterable<UnsignedByteType> mask) {

		for (final UnsignedByteType t : mask)
			if (t.get() != 0)
				return false;
		return true;
	}


	/**
	 * Fit the height fields for a block.
	 *
	 * @param fullCost the cost with the surface normal as dimension 2
	 * @param priors the height fields to start from, or null to fit the block from scratch
	 * @param scale size of a pixel of priors in pixels of cost, per dimension (without priors, the downsampling
	 *              factors of the cost)
	 * @param n5Field n5 container for the output height fields
	 * @param heightFieldGroupOutput output height field group
	 * @param blockMinOut 2D min coordinates of the output block
	 * @param blockSizeOut 2D size of the output block
	 * @param blockPadding 2D padding of the output block for processing
	 * @param maxStepSize maximum z step size for surface update in output space
	 * @param fit how to update the height fields
	 *
	 * @return value and weight sums of the updated height fields (can be all 0 if everything is masked)
	 */
	public static double[][] processBlock(
			final RandomAccessibleInterval<UnsignedByteType> fullCost,
			final List<HeightField> priors,
			final double[] scale,
			final N5Writer n5Field,
			final String heightFieldGroupOutput,
			final long[] blockMinOut,
			final long[] blockSizeOut,
			final long[] blockPadding,
			final int maxStepSize,
			final SurfaceFit fit ) {

		final long start = System.currentTimeMillis();

		final long[] blockMin = new long[blockMinOut.length];
		Arrays.setAll(
				blockMin,
				i -> Math.max(0, blockMinOut[i] - blockPadding[i]));

		final long[] blockSize = new long[blockMin.length];
		Arrays.setAll(
				blockSize,
				i -> Math.min(
						fullCost.dimension(i) - blockMin[i],
						blockMinOut[i] + blockSizeOut[i] + blockPadding[i] - blockMin[i]));

		final RandomAccessibleInterval<UnsignedByteType> cost =
			Views.interval(
					fullCost,
					new long[] {
							blockMin[0],
							blockMin[1],
							0
					},
					new long[] {
							blockMin[0] + blockSize[0] - 1,
							blockMin[1] + blockSize[1] - 1,
							fullCost.max(2)});
		final RandomAccessibleInterval<UnsignedByteType> mask = costMask(cost);

		final List<String> names = fit.surfaceNames();

		if (maskEmpty(Views.iterable(mask)))
			return new double[names.size()][2];

		System.out.println("mask " + net.imglib2.util.Util.printInterval(mask));

		// the mask needs all of the cost, so the cost is read by now
		final long read = System.currentTimeMillis();

		final List<RandomAccessibleInterval<FloatType>> fields = priors == null ?
				fit.init(cost, mask, maxStepSize, scale[2]) :
				fit.refine(cost, mask, priors, scale, maxStepSize);

		final long fitted = System.currentTimeMillis();

		final FinalInterval cropInterval = new FinalInterval(
				blockMinOut,
				new long[] {
						Math.min(mask.max(0), blockSizeOut[0] + blockMinOut[0] - 1),
						Math.min(mask.max(1), blockSizeOut[1] + blockMinOut[1] - 1)
				});

		System.out.println("crop interval " + net.imglib2.util.Util.printInterval(cropInterval) + " from " + net.imglib2.util.Util.printInterval(fields.get(0)));

		final double[][] sums = new double[names.size()][];
		for (int i = 0; i < sums.length; ++i) {
			final IntervalView<FloatType> fieldOut = Views.interval(fields.get(i), cropInterval);
			final String fieldOutName = heightFieldGroupOutput + "/" + names.get(i);

			N5Utils.saveBlock(
					fieldOut,
					n5Field,
					fieldOutName,
					n5Field.getDatasetAttributes(fieldOutName));

			sums[i] = sumWeightedValues(
					Views.flatIterable(fieldOut),
					Views.flatIterable(Views.interval(mask, cropInterval)));
		}

		System.out.println("block " + Arrays.toString(blockMinOut) + ": read and mask " + (read - start) +
				" ms, fit " + (fitted - read) + " ms, write " + (System.currentTimeMillis() - fitted) + " ms");

		return sums;
	}


	/**
	 * Largest cost crop (padded block area times the depth of the band, in voxels) that a single fit task should
	 * cut. Each fit task cuts a graph with one node per voxel of this crop, so its memory and run time grow with it.
	 * Measured on a multi-sem slab before the fit moved into {@link SurfaceFit}, a task with 1024x1024 blocks needed
	 * about 10 GB of heap for a z-padding of 13 (29 million voxels) and about 30 GB for a z-padding of 39
	 * (87 million voxels). The limit leaves 1024x1024 blocks with a z-padding of up to 27 as they are.
	 */
	static final long MAX_FIT_TASK_VOXELS = 64_000_000L;

	/* fit blocks are not made smaller than this to limit the size of the fit tasks */
	static final long MIN_FIT_BLOCK_SIZE = 64;

	/**
	 * @param blockSize 2D size of the blocks the fit tasks should process
	 * @param blockPadding 2D padding of the blocks for processing
	 * @param zPadding half the depth of the band around a prior surface (see {@link SurfaceFit#padding})
	 *
	 * @return blockSize if the cost crop of a fit task stays within {@link #MAX_FIT_TASK_VOXELS},
	 *         otherwise blockSize halved as often as needed (but not below {@link #MIN_FIT_BLOCK_SIZE})
	 */
	static long[] limitFitBlockSize(final long[] blockSize,
									final long[] blockPadding,
									final long zPadding) {

		final long[] fitBlockSize = blockSize.clone();
		while (((fitBlockSize[0] + 2 * blockPadding[0]) * (fitBlockSize[1] + 2 * blockPadding[1]) * 2 * zPadding > MAX_FIT_TASK_VOXELS) &&
			   (Math.max(fitBlockSize[0], fitBlockSize[1]) > MIN_FIT_BLOCK_SIZE)) {
			fitBlockSize[0] = Math.max(MIN_FIT_BLOCK_SIZE, fitBlockSize[0] / 2);
			fitBlockSize[1] = Math.max(MIN_FIT_BLOCK_SIZE, fitBlockSize[1] / 2);
		}
		return fitBlockSize;
	}

	/**
	 * Fit the height fields by splitting into blocks. The containers, the cost and the prior height fields are
	 * opened once per partition.
	 * <p>
	 * Without prior height fields, each block is fit from scratch over the full extent of the surface normal.
	 * The blocks are fit independently, so they only agree at their borders where the cost within the padding
	 * leaves no choice.
	 *
	 * @param n5CostPath n5 container for cost, input only
	 * @param n5FieldPath n5 container for height fields, both in put and output
	 * @param costDataset
	 * @param heightFieldGroup input height field group, or null to fit from scratch
	 * @param heightFieldGroupOutput output height field group
	 * @param blockSizeOut 2D size of the output block, each fit task processes one block. Smaller blocks are used
	 *                     if the band of this scale would make the tasks too large (see {@link #limitFitBlockSize}).
	 * @param blockPadding 2D padding of the output block for processing
	 * @param maxDeltaZ maximum slope of the surfaces in original pixels
	 * @param normalAxis dimension of the cost along which the surfaces are found (1 or 2)
	 * @param fit how to update the height fields
	 */
	public static void updateHeightFields(
			final JavaSparkContext sc,
			final String n5CostPath,
			final String n5FieldPath,
			final String costDataset,
			final String heightFieldGroup,
			final String heightFieldGroupOutput,
			final long[] blockSizeOut,
			final long[] blockPadding,
			final double maxDeltaZ,
			final int normalAxis,
			final SurfaceFit fit ) throws IOException {

        final N5Reader n5Cost = N5Util.createN5Reader(n5CostPath);
        final N5Writer n5Field = N5Util.createN5Writer(n5FieldPath);

		final long[] dimensionsXZY = n5Cost.getAttribute(costDataset, "dimensions", long[].class);
		if (dimensionsXZY == null) {
			throw new IllegalArgumentException("dimensions attribute missing from costDataset " + costDataset);
		}
		final long[] dimensions = new long[] {
				dimensionsXZY[0],
				dimensionsXZY[3 - normalAxis],
				dimensionsXZY[normalAxis]};
		final double[] downsamplingFactorsXZY = n5Cost.getAttribute(costDataset, "downsamplingFactors", double[].class);
		if (downsamplingFactorsXZY == null) {
			throw new IllegalArgumentException("downsamplingFactors attribute missing from costDataset " + costDataset);
		}
		final double[] downsamplingFactors = normalLast(downsamplingFactorsXZY, normalAxis);
		final double dzScale = downsamplingFactors[0] / downsamplingFactors[2];
		final int maxStepSize = (int)Math.max(1, Math.round(dzScale * maxDeltaZ));

		System.out.println( "dzScale " + dzScale + ", downsampling of heightfield " + net.imglib2.util.Util.printCoordinates( downsamplingFactors ));
		final boolean fromScratch = heightFieldGroup == null;
		final long padding = fromScratch ? (dimensions[2] + 1) / 2 : fit.padding(maxStepSize);
		System.out.println("max step size " + maxStepSize + ", z-padding with " + padding + "px");

		final long[] fitBlockSize = limitFitBlockSize(blockSizeOut, blockPadding, padding);
		if (! Arrays.equals(fitBlockSize, blockSizeOut))
			System.out.println("fitting with " + fitBlockSize[0] + "x" + fitBlockSize[1] + " blocks instead of " +
							   blockSizeOut[0] + "x" + blockSizeOut[1] + " blocks to limit the size of the fit tasks for this z-padding");

		final int[] blockSizeOutInt = new int[fitBlockSize.length];
		Arrays.setAll(blockSizeOutInt, i -> (int)fitBlockSize[i]);

		final double[] scale;
		if (fromScratch) {
			scale = downsamplingFactors;
		} else {
			final double[] downsamplingHeightField = n5Field.getAttribute(heightFieldGroup, "downsamplingFactors", double[].class);
			scale = new double[] {
					downsamplingHeightField[0] / downsamplingFactors[0],
					downsamplingHeightField[1] / downsamplingFactors[1],
					downsamplingHeightField[2] / downsamplingFactors[2]};
			System.out.println("scale " + Arrays.toString(scale));
		}

		// a block needs the chunks of cost that it overlaps, over the full extent of the surface normal
		final DatasetAttributes costAttributes = n5Cost.getDatasetAttributes(costDataset);
		final int[] chunkSize = costAttributes.getBlockSize();
		final int chunksPerBlock =
				(int)((fitBlockSize[0] + 2 * blockPadding[0] - 1) / chunkSize[0] + 2) *
				(int)((fitBlockSize[1] + 2 * blockPadding[1] - 1) / chunkSize[3 - normalAxis] + 2) *
				(int)((dimensions[2] - 1) / chunkSize[normalAxis] + 1);
		final DataType costDataType = costAttributes.getDataType();

		N5RetryUtil.executeMetadataWriteWithRetry(() -> {
			n5Field.createGroup(heightFieldGroupOutput);
			n5Field.setAttribute(heightFieldGroupOutput, "downsamplingFactors", downsamplingFactors);
		}, "create " + heightFieldGroupOutput);
		final DatasetAttributes attributes =
				new DatasetAttributes(
						Arrays.copyOf(dimensions, 2),
						blockSizeOutInt,
						DataType.FLOAT32,
						new GzipCompression());
		final List<String> names = fit.surfaceNames();
		for (final String name : names) {
			final String dataset = heightFieldGroupOutput + "/" + name;
			N5RetryUtil.executeMetadataWriteWithRetry(() -> n5Field.createDataset(dataset, attributes), "create " + dataset);
		}

		final JavaRDD<long[][]> grid = sc.parallelize(
				Grid.create(
						Arrays.copyOf(dimensions, 2),
						new int[] {
								(int)fitBlockSize[0],
								(int)fitBlockSize[1]}));
		final JavaRDD<double[][]> avgs = grid.mapPartitions(cells -> {

			final N5Reader n5CostLocal = N5Util.createN5Reader(n5CostPath);
			final N5Writer n5FieldLocal = N5Util.createN5Writer(n5FieldPath);
			final RandomAccessibleInterval<UnsignedByteType> cost = normalLast(
					wrap(N5Utils.openWithBoundedSoftRefCache(n5CostLocal, costDataset, chunksPerBlock), costDataType),
					normalAxis);
			final List<HeightField> priors = fromScratch ? null : new ArrayList<>();
			if (!fromScratch)
				for (final String name : names)
					priors.add(HeightField.open(n5FieldLocal, heightFieldGroup + "/" + name));

			final List<double[][]> sums = new ArrayList<>();
			while (cells.hasNext()) {
				final long[][] cell = cells.next();
				sums.add(processBlock(
						cost,
						priors,
						scale,
						n5FieldLocal,
						heightFieldGroupOutput,
						cell[0],
						cell[1],
						blockPadding,
						maxStepSize,
						fit));
			}
			return sums.iterator();
		});

		final double[][] sumAvgs = avgs.reduce((a, b) -> {

			final double[][] c = new double[a.length][2];
			for (int i = 0; i < c.length; ++i) {
				c[i][0] = a[i][0] + b[i][0];
				c[i][1] = a[i][1] + b[i][1];
			}
			return c;
		});

		N5RetryUtil.executeMetadataWriteWithRetry(() -> {
			for (int i = 0; i < sumAvgs.length; ++i)
				n5Field.setAttribute(heightFieldGroupOutput + "/" + names.get(i), "avg", sumAvgs[i][0] / sumAvgs[i][1]);
		}, "set avg for " + heightFieldGroupOutput);

		n5Cost.close();
		n5Field.close();
	}


	@Override
	public Void call() throws IOException {

		final SparkConf conf = new SparkConf().setAppName(getClass().getCanonicalName());
		final JavaSparkContext sc = new JavaSparkContext(conf);
		sc.setLogLevel("ERROR");

		callWithSparkContext(sc,
							 getBlockSize(),
							 getOutputBlockSize());

		sc.close();

		return null;
	}

	/**
	 * @param dataType of the dataset that in was opened from
	 * @return in as uint8
	 */
	@SuppressWarnings({"unchecked", "rawtypes"})
	public static RandomAccessibleInterval<UnsignedByteType> wrap(final RandomAccessibleInterval in, final DataType dataType) {

		switch (dataType) {
		case UINT8:
			return in;
		case UINT16:
		case UINT32:
		case UINT64:
		case INT8:
		case INT16:
		case INT32:
		case INT64:
			return Converters.convert((RandomAccessibleInterval<IntegerType>)in, (i, o) -> o.setInteger(i.getInteger()), new UnsignedByteType());
		default:
			throw new RuntimeException("Unsupported type " + dataType + ". Please implement Converter");
		}
	}

	public void callWithSparkContext(final JavaSparkContext sc) throws IOException {
		callWithSparkContext(sc, new long[] {1024, 1024});
	}

	public void callWithSparkContext(final JavaSparkContext sc, final long[] blockSize) throws IOException {
		callWithSparkContext(sc, blockSize, null);
	}

	/**
	 * Fit the height fields from firstScaleIndex down to lastScaleIndex.
	 *
	 * @param sc spark context
	 * @param blockSize 2D block size for the fit tasks and the stored height fields at each scale after the first
	 *                  (the first scale is fit in one piece and stored with 1024,1024 blocks if its cost is not
	 *                  larger than {@link #MAX_FIT_TASK_VOXELS}, otherwise it is fit from scratch in these blocks)
	 * @param outputBlockSize 2D block size for the stored last scale height fields, or null to use blockSize.
	 *                        The last scale is still fit on blockSize blocks into a temporary group and then
	 *                        copied into outputBlockSize blocks, so larger output blocks do not make the fit
	 *                        tasks larger (see {@link #reblockHeightFields} for why).
	 *
	 * @throws IOException if something goes wrong with the n5 containers
	 */
	public void callWithSparkContext(final JavaSparkContext sc,
									 final long[] blockSize,
									 final long[] outputBlockSize)
			throws IOException {

		final SurfaceFit fit = this.fit != null ? this.fit : defaultFit(minDistance, maxDistance, multiSem);
		final int normalAxis = normalAxis(multiSem);

		// a first scale that is too large for one graph cut is fit in blocks, each from scratch
		final String firstScaleDataset = inGroup + "/s" + firstScaleIndex;
		final long[] firstScaleDimensions;
		try (final N5Reader n5 = N5Util.createN5Reader(n5Path)) {
			firstScaleDimensions = n5.getDatasetAttributes(firstScaleDataset).getDimensions();
		}
		final boolean blockedInit = Intervals.numElements(firstScaleDimensions) > MAX_FIT_TASK_VOXELS;

		final boolean reblockLastScale = (outputBlockSize != null) &&
										 ((lastScaleIndex < firstScaleIndex) || blockedInit) &&
										 (! Arrays.equals(outputBlockSize, blockSize));
		final String lastScaleGroup = outGroup + "/s" + lastScaleIndex;
		final String lastScaleFitGroup = lastScaleGroup + "_fit";

		// when only one scale is processed, the initialization writes it directly with the output block size
		final int[] initBlockSize = ((outputBlockSize != null) && (lastScaleIndex == firstScaleIndex)) ?
									new int[] {(int) outputBlockSize[0], (int) outputBlockSize[1]} :
									new int[] {1024, 1024};

		if (reblockLastScale) {
			// remove anything left by an earlier run that failed before it finished copying
			final N5Writer n5Field = N5Util.createN5Writer(n5FieldPath);
			if (n5Field.exists(lastScaleFitGroup)) {
				N5RetryUtil.executeMetadataWriteWithRetry(() -> n5Field.remove(lastScaleFitGroup),
													  "remove " + lastScaleFitGroup);
			}
		}

		final long[] blockPadding = new long[] {32, 32};

		// initialize
		{ // scope to declare variables with duplicate names
			System.out.println( "Processing scale: " + firstScaleIndex + ", maxDeltaZ: " + getMaxDeltaZ(firstScaleIndex) );

			final String n5Path = this.n5Path;
			final String n5FieldPath = this.n5FieldPath;
			final String groupName = outGroup + "/s" + firstScaleIndex;
			final double initMaxDeltaZ = getMaxDeltaZ(firstScaleIndex);
			if (blockedInit) {
				System.out.println(firstScaleDataset + " has more than " + MAX_FIT_TASK_VOXELS +
								   " voxels, fitting it from scratch in blocks");
				updateHeightFields(
						sc,
						n5Path,
						n5FieldPath,
						firstScaleDataset,
						null,
						((firstScaleIndex == lastScaleIndex) && reblockLastScale) ? lastScaleFitGroup : groupName,
						blockSize,
						blockPadding,
						initMaxDeltaZ,
						normalAxis,
						fit);
			} else {
				// a job with one task so that the fit does not run on the driver
				sc.parallelize(Collections.singletonList(0), 1).foreach(
						i -> fitFromScratch(n5Path, n5FieldPath, firstScaleDataset, groupName, initMaxDeltaZ, normalAxis, fit, initBlockSize));
			}
		}

		for (int s = firstScaleIndex - 1; s >= lastScaleIndex; --s) {

			final double maxDeltaZ = getMaxDeltaZ(s);
			System.out.println( "Processing scale: " + s + ", maxDeltaZ: " + maxDeltaZ );

			updateHeightFields(
					sc,
					n5Path,
					n5FieldPath,
					inGroup + "/s" + s,
					outGroup + "/s" + (s + 1),
					((s == lastScaleIndex) && reblockLastScale) ? lastScaleFitGroup : outGroup + "/s" + s,
					blockSize,
					blockPadding,
					maxDeltaZ,
					normalAxis,
					fit );
		}

		if (reblockLastScale) {
			reblockHeightFields(sc, n5FieldPath, lastScaleFitGroup, lastScaleGroup, fit.surfaceNames(), outputBlockSize);
			final N5Writer n5Field = N5Util.createN5Writer(n5FieldPath);
			N5RetryUtil.executeMetadataWriteWithRetry(() -> n5Field.remove(lastScaleFitGroup),
													  "remove " + lastScaleFitGroup);
		}
	}

	/**
	 * Copy the height fields of one scale into datasets with a different block size.
	 * Each Spark task writes one output block, and output blocks that are all 0 (no surface) are not written,
	 * the same as the fit leaves blocks with an empty mask unwritten.
	 * <p>
	 * Why the last scale is fit at one block size and then copied, rather than written directly with larger blocks:
	 * the fit block size is also the Spark task grid, because each fit task processes and writes exactly one
	 * height field block.  An n5 block can only be written whole, so several small fit tasks cannot share one
	 * large output block.  Fitting directly with large blocks would therefore make each task fit a much larger
	 * area (16 times the area for 4096 instead of 1024 blocks), which needs far more memory per task and leaves
	 * 1/16 as many tasks to spread across the executors.  Copying after keeps the fit tasks small and only
	 * costs one extra, much cheaper pass over the last scale.
	 *
	 * @param sc spark context
	 * @param n5FieldPath n5 container for height fields, both input and output
	 * @param inGroup input height field scale group, e.g. /heightfields/w61_s070_r00/s1_fit
	 * @param outGroup output height field scale group, e.g. /heightfields/w61_s070_r00/s1
	 * @param fieldNames names of the height field datasets in the groups
	 * @param outBlockSize 2D block size for the output datasets
	 *
	 * @throws IOException if something goes wrong with the n5 container
	 */
	public static void reblockHeightFields(
			final JavaSparkContext sc,
			final String n5FieldPath,
			final String inGroup,
			final String outGroup,
			final List<String> fieldNames,
			final long[] outBlockSize) throws IOException {

		final N5Writer n5Field = N5Util.createN5Writer(n5FieldPath);

		final double[] downsamplingFactors = n5Field.getAttribute(inGroup, "downsamplingFactors", double[].class);
		N5RetryUtil.executeMetadataWriteWithRetry(() -> {
			n5Field.createGroup(outGroup);
			n5Field.setAttribute(outGroup, "downsamplingFactors", downsamplingFactors);
		}, "create " + outGroup);

		final int[] outBlockSizeInt = new int[] {(int) outBlockSize[0], (int) outBlockSize[1]};
		final long[] dimensions = n5Field.getDatasetAttributes(inGroup + "/" + fieldNames.get(0)).getDimensions();

		for (final String fieldName : fieldNames) {
			final String inDataset = inGroup + "/" + fieldName;
			final String outDataset = outGroup + "/" + fieldName;
			final DatasetAttributes outAttributes = new DatasetAttributes(dimensions,
																		  outBlockSizeInt,
																		  DataType.FLOAT32,
																		  new GzipCompression());
			final Double avg = n5Field.getAttribute(inDataset, "avg", Double.class);
			N5RetryUtil.executeMetadataWriteWithRetry(() -> {
				n5Field.createDataset(outDataset, outAttributes);
				if (avg != null) {
					n5Field.setAttribute(outDataset, "avg", avg);
				}
			}, "create " + outDataset);
		}

		System.out.println("reblock " + inGroup + " to " + outGroup + " with block size " +
						   Arrays.toString(outBlockSizeInt));

		final JavaRDD<long[][]> grid = sc.parallelize(Grid.create(dimensions, outBlockSizeInt));
		grid.foreach(cell -> {
			final N5Writer n5 = N5Util.createN5Writer(n5FieldPath);
			final long[] max = new long[cell[0].length];
			Arrays.setAll(max, d -> cell[0][d] + cell[1][d] - 1);
			final FinalInterval interval = new FinalInterval(cell[0], max);
			for (final String fieldName : fieldNames) {
				final RandomAccessibleInterval<FloatType> field = N5Utils.open(n5, inGroup + "/" + fieldName);
				final IntervalView<FloatType> block = Views.interval(field, interval);
				if (isAllZero(block)) {
					continue;
				}
				final String outDataset = outGroup + "/" + fieldName;
				N5Utils.saveBlock(block, n5, outDataset, n5.getDatasetAttributes(outDataset));
			}
		});
	}

	private static boolean isAllZero(final Iterable<FloatType> values) {
		for (final FloatType value : values) {
			if (value.get() != 0) {
				return false;
			}
		}
		return true;
	}

	/**
	 * Fit the whole cost volume without priors and write the height fields with their averages.
	 *
	 * @param dataset the cost
	 * @param groupName group of the height fields
	 * @param initMaxDeltaZ maximum slope of the surfaces in original pixels
	 * @param blockSize 2D block size of the height fields
	 */
	private static void fitFromScratch(
			final String n5Path,
			final String n5FieldPath,
			final String dataset,
			final String groupName,
			final double initMaxDeltaZ,
			final int normalAxis,
			final SurfaceFit fit,
			final int[] blockSize) throws IOException {

		final N5Reader n5 = N5Util.createN5Reader(n5Path);
		final N5Writer n5Writer = N5Util.createN5Writer(n5FieldPath);

		final RandomAccessibleInterval<UnsignedByteType> cost = normalLast(
				wrap(N5Utils.openVolatile(n5, dataset), n5.getDatasetAttributes(dataset).getDataType()),
				normalAxis);
		final RandomAccessibleInterval<UnsignedByteType> mask = costMask(cost);

		final double[] downsamplingFactors = normalLast(n5.getAttribute(dataset, "downsamplingFactors", double[].class), normalAxis);
		final double dzScale = downsamplingFactors[0] / downsamplingFactors[2];

		System.out.println( "dzScale " + dzScale + ", downsampling of heightfield " + net.imglib2.util.Util.printCoordinates( downsamplingFactors ));

		final long start = System.currentTimeMillis();
		final List<RandomAccessibleInterval<FloatType>> heightFields = fit.init(
				cost,
				mask,
				(int)Math.max(1, Math.round(dzScale * initMaxDeltaZ)),
				downsamplingFactors[2]);
		System.out.println("fit from scratch: " + (System.currentTimeMillis() - start) + " ms");

		N5RetryUtil.executeMetadataWriteWithRetry(() -> {
			n5Writer.createGroup(groupName);
			n5Writer.setAttribute(groupName, "downsamplingFactors", downsamplingFactors);
		}, "create " + groupName);
		for (int i = 0; i < heightFields.size(); ++i) {
			final String heightFieldDataset = groupName + "/" + fit.surfaceNames().get(i);
			final RandomAccessibleInterval<FloatType> heightField = heightFields.get(i);
			final double avg = weightedAverage(Views.flatIterable(heightField), Views.flatIterable(mask));
			System.out.println( heightFieldDataset + " avg: " + avg );
			N5RetryUtil.executeMetadataWriteWithRetry(() -> {
				N5Utils.save(heightField, n5Writer, heightFieldDataset, blockSize, new GzipCompression());
				n5Writer.setAttribute(heightFieldDataset, "avg", avg);
			}, "save " + heightFieldDataset);
		}
	}

	public static void main(final String... args) throws IOException, InterruptedException, ExecutionException {

		new CommandLine(new SparkSurfaceFit()).execute(args);
	}
}

