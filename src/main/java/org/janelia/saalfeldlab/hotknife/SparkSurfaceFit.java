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

import com.beust.jcommander.Parameter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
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
import org.janelia.saalfeldlab.hotknife.util.N5Util;
import org.janelia.saalfeldlab.hotknife.util.Show;
import org.janelia.saalfeldlab.hotknife.util.Transform;
import org.janelia.saalfeldlab.hotknife.util.Util;
import org.janelia.saalfeldlab.n5.DataType;
import org.janelia.saalfeldlab.n5.DatasetAttributes;
import org.janelia.saalfeldlab.n5.GzipCompression;
import org.janelia.saalfeldlab.n5.N5Reader;
import org.janelia.saalfeldlab.n5.N5Writer;
import org.janelia.saalfeldlab.n5.imglib2.N5Utils;
import org.janelia.saalfeldlab.n5.zarr.N5ZarrReader;
import org.janelia.saalfeldlab.n5.zarr.N5ZarrWriter;

import bdv.util.BdvOptions;
import bdv.util.BdvStackSource;
import bdv.util.RandomAccessibleIntervalMipmapSource;
import bdv.util.volatiles.SharedQueue;
import bdv.viewer.Source;
import de.mpicbg.scf.mincostsurface.MinCostZSurface;
import ij.ImageJ;
import ij.process.FloatProcessor;
import mpicbg.spim.data.sequence.FinalVoxelDimensions;
import net.imglib2.Cursor;
import net.imglib2.FinalInterval;
import net.imglib2.IterableInterval;
import net.imglib2.RandomAccessible;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.RealRandomAccessible;
import net.imglib2.converter.Converters;
import net.imglib2.img.Img;
import net.imglib2.img.array.ArrayCursor;
import net.imglib2.img.array.ArrayImg;
import net.imglib2.img.array.ArrayImgs;
import net.imglib2.img.basictypeaccess.array.ByteArray;
import net.imglib2.img.basictypeaccess.array.FloatArray;
import net.imglib2.img.display.imagej.ImageJFunctions;
import net.imglib2.interpolation.randomaccess.NLinearInterpolatorFactory;
import net.imglib2.multithreading.SimpleMultiThreading;
import net.imglib2.realtransform.RealTransform;
import net.imglib2.realtransform.RealTransformRandomAccessible;
import net.imglib2.realtransform.RealViews;
import net.imglib2.type.Type;
import net.imglib2.type.numeric.IntegerType;
import net.imglib2.type.numeric.NumericType;
import net.imglib2.type.numeric.RealType;
import net.imglib2.type.numeric.integer.IntType;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.type.numeric.real.DoubleType;
import net.imglib2.type.numeric.real.FloatType;
import net.imglib2.util.Intervals;
import net.imglib2.util.RealSum;
import net.imglib2.util.ValuePair;
import net.imglib2.view.IntervalView;
import net.imglib2.view.Views;
import net.imglib2.view.composite.GenericComposite;
import picocli.CommandLine;
import picocli.CommandLine.Option;

import static org.janelia.saalfeldlab.hotknife.AbstractOptions.parseCSLongArray;
import static org.janelia.saalfeldlab.hotknife.surface.AbstractSurfaceFit.costMask;
import static org.janelia.saalfeldlab.hotknife.surface.AbstractSurfaceFit.inpaintCost;
import static org.janelia.saalfeldlab.hotknife.surface.AbstractSurfaceFit.sumWeightedValues;
import static org.janelia.saalfeldlab.hotknife.surface.AbstractSurfaceFit.weightedAverage;
import static org.janelia.saalfeldlab.hotknife.surface.MultiSurfaceFit.initHeightFields;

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

	@Option(names = {"--n5Raw"}, description = "N5 input group for cost, e.g. /raw")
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

	private boolean useVisualization = false;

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

	public SparkSurfaceFit(final String n5Path,
						   final String n5FieldPath,
						   final String inGroup,
						   final String rawGroup,
						   final String outGroup,
						   final int firstScaleIndex,
						   final int lastScaleIndex,
						   final double maxDeltaZ,
						   final double initMaxDeltaZ,
						   final double finalMaxDeltaZ,
						   final double minDistance,
						   final double maxDistance,
						   final boolean multiSem,
						   final boolean useVisualization) {
		this.n5Path = n5Path;
		this.n5FieldPath = n5FieldPath;
		this.inGroup = inGroup;
		this.rawGroup = rawGroup;
		this.outGroup = outGroup;
		this.firstScaleIndex = firstScaleIndex;
		this.lastScaleIndex = lastScaleIndex;
		this.maxDeltaZ = maxDeltaZ;
		this.initMaxDeltaZ = initMaxDeltaZ;
		this.finalMaxDeltaZ = finalMaxDeltaZ;
		this.minDistance = minDistance;
		this.maxDistance = maxDistance;
		this.multiSem = multiSem;
		this.useVisualization = useVisualization;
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
		this.n5Path = n5Path;
		this.n5FieldPath = n5FieldPath;
		this.inGroup = inGroup;
		this.outGroup = outGroup;
		this.firstScaleIndex = firstScaleIndex;
		this.lastScaleIndex = lastScaleIndex;
		this.maxDeltaZ = maxDeltaZ;
		this.initMaxDeltaZ = initMaxDeltaZ;
		this.finalMaxDeltaZ = finalMaxDeltaZ;
		this.multiSem = normalAxis == 2;
		this.fit = fit;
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


	/**
	 * Only used by {@link #callSingle()}, see {@link SurfaceFit#refine}.
	 *
	 * @param padding range of the cost function around the prior surfaces
	 */
	public static <T extends RealType<T>> ValuePair<RandomAccessibleInterval<FloatType>, RandomAccessibleInterval<FloatType>> updateHeightFields(
			final RandomAccessibleInterval<T> cost,
			final RandomAccessibleInterval<UnsignedByteType> mask,
			final RandomAccessibleInterval<FloatType> minField,
			final RandomAccessibleInterval<FloatType> maxField,
			final double minAvg,
			final double maxAvg,
			final double[] scale,
			final long padding,
			final int maxStepSize,
			final boolean multiSem ) {

		final List<RandomAccessibleInterval<FloatType>> fields = defaultFit(0, 0, multiSem).refine(
				cost,
				mask,
				Arrays.asList(new HeightField(minField, minAvg), new HeightField(maxField, maxAvg)),
				scale,
				padding,
				maxStepSize);

		return new ValuePair<>(fields.get(0), fields.get(1));
	}


	private static boolean maskEmpty(final Iterable<UnsignedByteType> mask) {

		for (final UnsignedByteType t : mask)
			if (t.get() != 0)
				return false;
		return true;
	}


	/**
	 * Update the height fields for a block.
	 *
	 * @param n5CostPath n5 container for cost, input only
	 * @param n5FieldPath n5 container for height fields, both in put and output
	 * @param costDataset
	 * @param heightFieldGroup input height field group
	 * @param heightFieldGroupOutput output height field group
	 * @param blockMinOut 2D min coordinates of the out put block
	 * @param blockSizeOut 2D size of the output block
	 * @param blockPadding 2D padding of the output block for processing
	 * @param maxStepSize maximum z step size for surface update in output space
	 * @param normalAxis dimension of the cost along which the surfaces are found (1 or 2)
	 * @param fit how to update the height fields
	 *
	 * @return value and weight sums of the updated height fields (can be all 0 if everything is masked)
	 *
	 * @throws IOException if something goes wrong with the n5 containers
	 */
	public static double[][] processBlock(
			final String n5CostPath,
			final String n5FieldPath,
			final String costDataset,
			final String heightFieldGroup,
			final String heightFieldGroupOutput,
			final long[] blockMinOut,
			final long[] blockSizeOut,
			final long[] blockPadding,
			final int maxStepSize,
			final int normalAxis,
			final SurfaceFit fit ) throws IOException {

		final N5Reader n5Cost = N5Util.createN5Reader(n5CostPath);
		final N5Writer n5Field = N5Util.createN5Writer(n5FieldPath);

		final RandomAccessibleInterval<UnsignedByteType> fullCost = normalLast(wrap( N5Utils.open(n5Cost, costDataset) ), normalAxis);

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

		final double[] downsamplingFactors = normalLast(n5Cost.getAttribute(costDataset, "downsamplingFactors", double[].class), normalAxis);
		final double[] downsamplingHeightField = n5Field.getAttribute(heightFieldGroup, "downsamplingFactors", double[].class);
		final double[] scale = new double[] {
				downsamplingHeightField[0] / downsamplingFactors[0],
				downsamplingHeightField[1] / downsamplingFactors[1],
				downsamplingHeightField[2] / downsamplingFactors[2]};

		System.out.println("scale " + Arrays.toString(scale));
		System.out.println("mask " + net.imglib2.util.Util.printInterval(mask));

		final List<HeightField> priors = new ArrayList<>();
		for (final String name : names)
			priors.add(HeightField.open(n5Field, heightFieldGroup + "/" + name));

		final List<RandomAccessibleInterval<FloatType>> fields = fit.refine(cost, mask, priors, scale, maxStepSize);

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
					Views.flatIterable(mask));
		}
		return sums;
	}


	/**
	 * Update the height fields by splitting into blocks.
	 *
	 * @param n5CostPath n5 container for cost, input only
	 * @param n5FieldPath n5 container for height fields, both in put and output
	 * @param costDataset
	 * @param heightFieldGroup input height field group
	 * @param heightFieldGroupOutput output height field group
	 * @param blockSizeOut 2D size of the output block
	 * @param blockPadding 2D padding of the output block for processing
	 * @param maxDeltaZ maximum slope of the surfaces in original pixels
	 * @param normalAxis dimension of the cost along which the surfaces are found (1 or 2)
	 * @param fit how to update the height fields
	 *
	 * @throws IOException if something goes wrong with the n5 containers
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

		final int[] blockSizeOutInt = new int[blockSizeOut.length];
		Arrays.setAll(blockSizeOutInt, i -> (int)blockSizeOut[i]);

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
		System.out.println("max step size " + maxStepSize);

		n5Field.createGroup(heightFieldGroupOutput);
		n5Field.setAttribute(heightFieldGroupOutput, "downsamplingFactors", downsamplingFactors);
		final DatasetAttributes attributes =
				new DatasetAttributes(
						Arrays.copyOf(dimensions, 2),
						blockSizeOutInt,
						DataType.FLOAT32,
						new GzipCompression());
		final List<String> names = fit.surfaceNames();
		for (final String name : names)
			n5Field.createDataset(heightFieldGroupOutput + "/" + name, attributes);

		final JavaRDD<long[][]> grid = sc.parallelize(
				Grid.create(
						Arrays.copyOf(dimensions, 2),
						new int[] {
								(int)blockSizeOut[0],
								(int)blockSizeOut[1]}));
		final JavaRDD<double[][]> avgs =
				grid.map(cell ->
					processBlock(
							n5CostPath,
							n5FieldPath,
							costDataset,
							heightFieldGroup,
							heightFieldGroupOutput,
							cell[0],
							cell[1],
							blockPadding,
							maxStepSize,
							normalAxis,
							fit));

		final double[][] sumAvgs = avgs.reduce((a, b) -> {

			final double[][] c = new double[a.length][2];
			for (int i = 0; i < c.length; ++i) {
				c[i][0] = a[i][0] + b[i][0];
				c[i][1] = a[i][1] + b[i][1];
			}
			return c;
		});

		for (int i = 0; i < sumAvgs.length; ++i)
			n5Field.setAttribute(heightFieldGroupOutput + "/" + names.get(i), "avg", sumAvgs[i][0] / sumAvgs[i][1]);
	}


	/**
	 * Only used by {@link #callSparkAndVisualization()}.
	 *
	 * @param maxDeltaZTimes ignored, the fit decides how deep the band around the previous surface is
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
			final int maxDeltaZTimes,
			final boolean multiSem ) throws IOException {

		updateHeightFields(
				sc,
				n5CostPath,
				n5FieldPath,
				costDataset,
				heightFieldGroup,
				heightFieldGroupOutput,
				blockSizeOut,
				blockPadding,
				maxDeltaZ,
				normalAxis(multiSem),
				defaultFit(0, 0, multiSem));
	}


	@SuppressWarnings("unchecked")
	public Void callSingle() throws IOException {

		new ImageJ();
        final N5Reader n5 = N5Util.createN5Reader(n5Path);

		//final SparkConf conf = new SparkConf().setAppName(getClass().getCanonicalName());
		//final JavaSparkContext sc = new JavaSparkContext(conf);
		//sc.setLogLevel("ERROR");


		/* visualization */

		/*
		 * raw data
		 */
		int numScales = 8;
		double[][] scales = null;
		boolean useVolatile = false;
		BdvOptions options = null;
		BdvStackSource<?> bdv = null;
		SharedQueue queue = null;
		RandomAccessibleInterval<UnsignedByteType>[] rawMipmaps = null;
		FinalVoxelDimensions voxelDimensions = null;

		if( useVisualization ) {
			final int numProc = Runtime.getRuntime().availableProcessors();
			queue = new SharedQueue(Math.min(24, Math.max(1, numProc - 2)));

			numScales = n5.list(rawGroup).length;
			scales = new double[numScales][];
			rawMipmaps = new RandomAccessibleInterval[numScales];
			for (int s = 0; s < numScales; ++s) {

				final String mipmapName = rawGroup + "/s" + s;
				rawMipmaps[s] = Views.permute((RandomAccessibleInterval<UnsignedByteType>) wrap( N5Utils.openVolatile(n5, mipmapName) ), 1, 2);
				double[] scale = n5.getAttribute(mipmapName, "downsamplingFactors", double[].class);
				if (scale == null)
					scale = new double[]{1, 1, 1};

				scales[s] = scale;
			}

			voxelDimensions = new FinalVoxelDimensions("px", 1, 1, 1);

			useVolatile = true;

			final RandomAccessibleIntervalMipmapSource<UnsignedByteType> rawMipmapSource = new RandomAccessibleIntervalMipmapSource<>(
					rawMipmaps,
					new UnsignedByteType(),
					scales,
					voxelDimensions,
					"raw");

			options = BdvOptions.options().screenScales(new double[]{0.5}).numRenderingThreads(10);

			bdv = null;

			bdv = Show.mipmapSource(useVolatile ? rawMipmapSource.asVolatile(queue) : rawMipmapSource, bdv, options.addTo(bdv));
		}



		/* initialize */
		double minAvg;
		double maxAvg;

		final double[] downsamplingFactors;

		RandomAccessibleInterval<FloatType> minField;
		RandomAccessibleInterval<FloatType> maxField;
		{
            final N5Writer n5Writer = N5Util.createN5Writer(n5FieldPath);

			final String dataset = inGroup + "/s" + firstScaleIndex;
			final RandomAccessibleInterval<UnsignedByteType> cost = wrap( N5Utils.openVolatile(n5, dataset) );
			final RandomAccessibleInterval<UnsignedByteType> permutedCost = multiSem ? cost : Views.permute(cost, 1, 2);
			final RandomAccessibleInterval<UnsignedByteType> mask = costMask(permutedCost);
			final RandomAccessibleInterval<FloatType> inpaintedCost = inpaintCost(
					Converters.convert(
								permutedCost,
								(a, b) -> b.set(a.getRealFloat()),
								new FloatType()),
					mask);

			//ImageJFunctions.show( cost ).setTitle( "cost" );
			//ImageJFunctions.show( mask ).setTitle( "mask" );
			//ImageJFunctions.show( inpaintedCost ).setTitle( "inpainted cost" );
			final double[] downsamplingFactorsXZY = n5.getAttribute(dataset, "downsamplingFactors", double[].class);

			downsamplingFactors = new double[ 3 ];
			downsamplingFactors[0] = downsamplingFactorsXZY[0];
			downsamplingFactors[1] = downsamplingFactorsXZY[multiSem ? 1 : 2];
			downsamplingFactors[2] = downsamplingFactorsXZY[multiSem ? 2 : 1];

			final double dzScale = downsamplingFactors[0] / downsamplingFactors[2];

			System.out.println( "dzScale: " + downsamplingFactors[0] + "/" + downsamplingFactors[2 ] + "=" + dzScale );

			final RandomAccessibleInterval<FloatType>[] heightFields = initHeightFields(
					inpaintedCost,
					mask,
					(int)Math.max(1, Math.round(dzScale * initMaxDeltaZ)),
					(int)Math.ceil(minDistance / downsamplingFactors[2]),
					Math.min((int)inpaintedCost.dimension(2) - 1, (int)Math.ceil(maxDistance / downsamplingFactors[2])),
					2);

			minAvg = weightedAverage(Views.iterable(heightFields[0]), Views.iterable(mask));
			maxAvg = weightedAverage(Views.iterable(heightFields[1]), Views.iterable(mask));

			ImageJFunctions.show( heightFields[ 0 ], "heightFields[ 0 ]" );
			ImageJFunctions.show( heightFields[ 1 ], "heightFields[ 1 ]" );

			if (minAvg > maxAvg) {
				final double a = minAvg;
				minAvg = maxAvg;
				maxAvg = a;
				minField = heightFields[1];
				maxField = heightFields[0];
			} else {
				minField = heightFields[0];
				maxField = heightFields[1];
			}

			System.out.println(minAvg + ", " + maxAvg);

			final String groupName = outGroup + "/s" + firstScaleIndex;
			n5Writer.createGroup(groupName);
			n5Writer.setAttribute(groupName, "downsamplingFactors", downsamplingFactors);
			final String minDataset = groupName + "/min";
			N5Utils.save(minField, n5Writer, minDataset, new int[] {1024, 1024}, new GzipCompression());
			n5Writer.setAttribute(minDataset, "avg", minAvg);
			final String maxDataset = groupName + "/max";
			N5Utils.save(maxField, n5Writer, maxDataset, new int[] {1024, 1024}, new GzipCompression());
			n5Writer.setAttribute(maxDataset, "avg", maxAvg);
		}

		//SimpleMultiThreading.threadHaltUnClean();

		for (int s = firstScaleIndex - 1; s >= lastScaleIndex; --s) {

			final String dataset = inGroup + "/s" + s;
			final RandomAccessibleInterval<UnsignedByteType> cost = wrap( N5Utils.openVolatile(n5, dataset) );
			final RandomAccessibleInterval<UnsignedByteType> permutedCost = multiSem ? cost : Views.permute(cost, 1, 2);
			final RandomAccessibleInterval<UnsignedByteType> mask = costMask(permutedCost);
			final RandomAccessibleInterval<FloatType> inpaintedCost = inpaintCost(
					Converters.convert(
								permutedCost,
								(a, b) -> b.set(a.getRealFloat()),
								new FloatType()),
					mask);

			ImageJFunctions.show( cost ).setTitle( "cost s/"+s );
			//ImageJFunctions.show( mask ).setTitle( "mask s/"+s );
			//ImageJFunctions.show( inpaintedCost ).setTitle( "inpainted cost s/"+s );

			final double[] newDownsamplingFactorsXZY = n5.getAttribute(dataset, "downsamplingFactors", double[].class);
			final double[] scale = new double[] {
					downsamplingFactors[0] / newDownsamplingFactorsXZY[0],
					downsamplingFactors[1] / newDownsamplingFactorsXZY[ multiSem ? 1 : 2],
					downsamplingFactors[2] / newDownsamplingFactorsXZY[ multiSem ? 2 : 1]};
			downsamplingFactors[0] = newDownsamplingFactorsXZY[0];
			downsamplingFactors[1] = newDownsamplingFactorsXZY[multiSem ? 1 : 2];
			downsamplingFactors[2] = newDownsamplingFactorsXZY[multiSem ? 2 : 1];

			final double dzScale = downsamplingFactors[0] / downsamplingFactors[2];

			final int padding;

			if ( multiSem )
				padding = 2 * (int)Math.round(scale[2]) * 2 + 1;
			else
				padding = 8 * (int)Math.round(scale[2]) * 2 + 1;

			System.out.println("dzScale: " + dzScale);
			System.out.println("scale: " + Arrays.toString(scale));
			System.out.println("downsamplingFactors: " +Arrays.toString(downsamplingFactors));

			final double maxDeltaZ = (s == lastScaleIndex ) ? this.finalMaxDeltaZ : this.maxDeltaZ;

			final ValuePair<RandomAccessibleInterval<FloatType>, RandomAccessibleInterval<FloatType>> updatedHeightFields = updateHeightFields(
					inpaintedCost,
					mask,
					minField,
					maxField,
					minAvg,
					maxAvg,
					scale,
					padding,
					(int)Math.max(1, Math.round(dzScale * maxDeltaZ)),
					multiSem );
//					(int)Math.round(scale[2]) * 2);

			minField = updatedHeightFields.getA();
			maxField = updatedHeightFields.getB();

			ImageJFunctions.show(minField, "updated min height field " + s);
			ImageJFunctions.show(maxField, "updated max height field " + s);

			minAvg = weightedAverage(
					Views.flatIterable(minField),
					Views.flatIterable(mask));
			maxAvg = weightedAverage(
					Views.flatIterable(maxField),
					Views.flatIterable(mask));

			System.out.println(minAvg + ", " + maxAvg);

			//SimpleMultiThreading.threadHaltUnClean();


			/* visualization again ... */

			if( useVisualization ) {
				final FlattenTransform<DoubleType> flattenTransform = new FlattenTransform<>(
						Transform.scaleAndShiftHeightFieldAndValues(minField, downsamplingFactors),
						Transform.scaleAndShiftHeightFieldAndValues(maxField, downsamplingFactors),
						(minAvg + 0.5) * downsamplingFactors[2] - 0.5,
						(maxAvg + 0.5) * downsamplingFactors[2] - 0.5);

				final RandomAccessibleIntervalMipmapSource<UnsignedByteType> mipmapSource =
						Show.createTransformedMipmapSource(
								flattenTransform.inverse(),
								rawMipmaps,
								scales,
								voxelDimensions,
								"" + s);

				final Source<?> volatileMipmapSource;
				if (useVolatile)
					volatileMipmapSource = mipmapSource.asVolatile(queue);
				else
					volatileMipmapSource = mipmapSource;

				bdv = Show.mipmapSource(volatileMipmapSource, bdv, options.addTo(bdv));
			}
		}


		//sc.close();

		return null;
	}


//	@Override
//	public Void call() throws IOException {
	@SuppressWarnings("unchecked")
	public Void callSparkAndVisualization() throws IOException {

		if( useVisualization)
			new ImageJ();

        final N5Reader n5 = N5Util.createN5Reader(n5Path);

		final SparkConf conf = new SparkConf().setAppName(getClass().getCanonicalName());
		final JavaSparkContext sc = new JavaSparkContext(conf);
		sc.setLogLevel("ERROR");


		/* visualization */

		/*
		 * raw data
		 */

		int numScales = 8;
		double[][] scales = null;
		boolean useVolatile = false;
		BdvOptions options = null;
		BdvStackSource<?> bdv = null;
		SharedQueue queue = null;
		RandomAccessibleInterval<UnsignedByteType>[] rawMipmaps = null;
		FinalVoxelDimensions voxelDimensions = null;

		if( useVisualization ) {
			final int numProc = Runtime.getRuntime().availableProcessors();
			queue = new SharedQueue(Math.min(24, Math.max(1, numProc - 2)));

			numScales = n5.list(rawGroup).length;
			scales = new double[numScales][];
			rawMipmaps = new RandomAccessibleInterval[numScales];
			for (int s = 0; s < numScales; ++s) {

				final String mipmapName = rawGroup + "/s" + s;
				rawMipmaps[s] = Views.permute((RandomAccessibleInterval<UnsignedByteType>) wrap( N5Utils.openVolatile(n5, mipmapName) ), 1, 2);
				double[] scale = n5.getAttribute(mipmapName, "downsamplingFactors", double[].class);
				if (scale == null)
					scale = new double[]{1, 1, 1};

				scales[s] = scale;
			}

			voxelDimensions = new FinalVoxelDimensions("px", 1, 1, 1);

			useVolatile = true;

			final RandomAccessibleIntervalMipmapSource<UnsignedByteType> rawMipmapSource = new RandomAccessibleIntervalMipmapSource<>(
					rawMipmaps,
					new UnsignedByteType(),
					scales,
					voxelDimensions,
					"raw");

			options = BdvOptions.options().screenScales(new double[]{0.5}).numRenderingThreads(10);

			bdv = null;

			bdv = Show.mipmapSource(useVolatile ? rawMipmapSource.asVolatile(queue) : rawMipmapSource, bdv, options.addTo(bdv));
		}




		/* initialize */
		double minAvg;
		double maxAvg;

		double[] downsamplingFactors = new double[3];

		RandomAccessibleInterval<FloatType> minField;
		RandomAccessibleInterval<FloatType> maxField;
		{
            final N5Writer n5Writer = N5Util.createN5Writer(n5FieldPath);

			final String dataset = inGroup + "/s" + firstScaleIndex;
			final RandomAccessibleInterval<UnsignedByteType> cost = wrap( N5Utils.openVolatile(n5, dataset) );
			final RandomAccessibleInterval<UnsignedByteType> permutedCost = multiSem ? cost : Views.permute(cost, 1, 2);
			final RandomAccessibleInterval<UnsignedByteType> mask = costMask(permutedCost);
			final RandomAccessibleInterval<FloatType> inpaintedCost = inpaintCost(
					Converters.convert(
								permutedCost,
								(a, b) -> b.set(a.getRealFloat()),
								new FloatType()),
					mask);

			final double[] downsamplingFactorsXZY = n5.getAttribute(dataset, "downsamplingFactors", double[].class);
			if ( multiSem )
			{
				downsamplingFactors[0] = downsamplingFactorsXZY[0];
				downsamplingFactors[1] = downsamplingFactorsXZY[1];
				downsamplingFactors[2] = downsamplingFactorsXZY[2];
			}
			else
			{
				downsamplingFactors[0] = downsamplingFactorsXZY[0];
				downsamplingFactors[1] = downsamplingFactorsXZY[2];
				downsamplingFactors[2] = downsamplingFactorsXZY[1];
			}
			final double dzScale = downsamplingFactors[0] / downsamplingFactors[2];

			final RandomAccessibleInterval<FloatType>[] heightFields = initHeightFields(
					inpaintedCost,
					mask,
					(int)Math.max(1, Math.round(dzScale * initMaxDeltaZ)),
					(int)Math.ceil(minDistance / downsamplingFactors[2]),
					Math.min((int)inpaintedCost.dimension(2) - 1, (int)Math.ceil(maxDistance / downsamplingFactors[2])),
					2);

			minAvg = weightedAverage(Views.flatIterable(heightFields[0]), Views.flatIterable(mask));
			maxAvg = weightedAverage(Views.flatIterable(heightFields[1]), Views.flatIterable(mask));

			System.out.println(minAvg + ", " + maxAvg);

			if (minAvg > maxAvg) {
				final double a = minAvg;
				minAvg = maxAvg;
				maxAvg = a;
				minField = heightFields[1];
				maxField = heightFields[0];
			} else {
				minField = heightFields[0];
				maxField = heightFields[1];
			}

			final String groupName = outGroup + "/s" + firstScaleIndex;
			n5Writer.createGroup(groupName);
			n5Writer.setAttribute(groupName, "downsamplingFactors", downsamplingFactors);
			final String minDataset = groupName + "/min";
			N5Utils.save(minField, n5Writer, minDataset, new int[] {1024, 1024}, new GzipCompression());
			n5Writer.setAttribute(minDataset, "avg", minAvg);
			final String maxDataset = groupName + "/max";
			N5Utils.save(maxField, n5Writer, maxDataset, new int[] {1024, 1024}, new GzipCompression());
			n5Writer.setAttribute(maxDataset, "avg", maxAvg);
		}

		for (int s = firstScaleIndex - 1; s >= lastScaleIndex; --s) {

			final long[] blockSize = new long[] {128, 128};
			final long[] blockPadding = new long[] {32, 32};

			final double maxDeltaZ = (s == lastScaleIndex ) ? this.finalMaxDeltaZ : this.maxDeltaZ;

			updateHeightFields(
					sc,
					n5Path,
					n5FieldPath,
					inGroup + "/s" + s,
					outGroup + "/s" + (s + 1),
					outGroup + "/s" + s,
					blockSize,
					blockPadding,
					maxDeltaZ,
					2,
					multiSem );


			/* visualization again ... */
			if( useVisualization ) {
                final N5Reader n5Field = N5Util.createN5Reader(n5FieldPath);
				final String groupName = outGroup + "/s" + s;
				final String minFieldName = groupName + "/min";
				final String maxFieldName = groupName + "/max";

				minField = N5Utils.open(n5Field, minFieldName);
				maxField = N5Utils.open(n5Field, maxFieldName);

				downsamplingFactors = n5Field.getAttribute(groupName, "downsamplingFactors", double[].class);
				minAvg = n5Field.getAttribute(minFieldName, "avg", double.class);
				maxAvg = n5Field.getAttribute(maxFieldName, "avg", double.class);

				final FlattenTransform<DoubleType> flattenTransform = new FlattenTransform<>(
						Transform.scaleAndShiftHeightFieldAndValues(minField, downsamplingFactors),
						Transform.scaleAndShiftHeightFieldAndValues(maxField, downsamplingFactors),
						(minAvg + 0.5) * downsamplingFactors[2] - 0.5,
						(maxAvg + 0.5) * downsamplingFactors[2] - 0.5);

				final RandomAccessibleIntervalMipmapSource<UnsignedByteType> mipmapSource =
						Show.createTransformedMipmapSource(
								flattenTransform.inverse(),
								rawMipmaps,
								scales,
								voxelDimensions,
								"" + s);

				final Source<?> volatileMipmapSource;
				if (useVolatile)
					volatileMipmapSource = mipmapSource.asVolatile(queue);
				else
					volatileMipmapSource = mipmapSource;

				bdv = Show.mipmapSource(volatileMipmapSource, bdv, options.addTo(bdv));
			}
		}


		sc.close();

		return null;
	}


	//public Void callSpark() throws IOException {
	@Override
	public Void call() throws IOException {

		//callSingle();
		//SimpleMultiThreading.threadHaltUnClean();

		final SparkConf conf = new SparkConf().setAppName(getClass().getCanonicalName());
		final JavaSparkContext sc = new JavaSparkContext(conf);
		sc.setLogLevel("ERROR");

		callWithSparkContext(sc,
							 getBlockSize());

		sc.close();

		return null;
	}

	// TODO: this should not be here, but is private in n5-utils
	public static boolean isZarr(final String containerPath) {

		return containerPath.toLowerCase().endsWith(".zarr") ||
				(Files.isDirectory(Paths.get(containerPath)) &&
						(Files.isRegularFile(Paths.get(containerPath, ".zarray")) ||
								Files.isRegularFile(Paths.get(containerPath, ".zgroup"))));
	}

	public static RandomAccessibleInterval<UnsignedByteType> wrap( final RandomAccessibleInterval in )
	{
		final Object t = Views.iterable( in ).firstElement();

		System.out.println( "datatype: " + t.getClass().getSimpleName() + ", first value=" + t );

		if ( UnsignedByteType.class.isInstance( t ) )
			return (RandomAccessibleInterval<UnsignedByteType>)in;
		else if ( IntegerType.class.isInstance( t ) )
			return Converters.convert( (RandomAccessibleInterval<IntegerType>)in, (i,o) -> o.setInteger( i.getInteger()), new UnsignedByteType() );
		else
			throw new RuntimeException( "Unsuported Type. Please implement Converter" );
	}

	public void callWithSparkContext(final JavaSparkContext sc)
			throws IOException {
		callWithSparkContext(sc, new long[] {1024, 1024});
	}

	public void callWithSparkContext(final JavaSparkContext sc,
									 final long[] blockSize)
			throws IOException {

		final SurfaceFit fit = this.fit != null ? this.fit : defaultFit(minDistance, maxDistance, multiSem);
		final int normalAxis = normalAxis(multiSem);

		/* initialize */
		{
			System.out.println( "Processing scale: " + firstScaleIndex );

			final N5Reader n5 = N5Util.createN5Reader(n5Path);
			final N5Writer n5Writer = N5Util.createN5Writer(n5FieldPath);

			final String dataset = inGroup + "/s" + firstScaleIndex;
			final RandomAccessibleInterval<UnsignedByteType> cost = normalLast(wrap( N5Utils.openVolatile(n5, dataset) ), normalAxis);
			final RandomAccessibleInterval<UnsignedByteType> mask = costMask(cost);

			final double[] downsamplingFactors = normalLast(n5.getAttribute(dataset, "downsamplingFactors", double[].class), normalAxis);
			final double dzScale = downsamplingFactors[0] / downsamplingFactors[2];

			System.out.println( "dzScale " + dzScale + ", downsampling of heightfield " + net.imglib2.util.Util.printCoordinates( downsamplingFactors ));

			final List<RandomAccessibleInterval<FloatType>> heightFields = fit.init(
					cost,
					mask,
					(int)Math.max(1, Math.round(dzScale * initMaxDeltaZ)),
					downsamplingFactors[2]);

			final String groupName = outGroup + "/s" + firstScaleIndex;
			n5Writer.createGroup(groupName);
			n5Writer.setAttribute(groupName, "downsamplingFactors", downsamplingFactors);
			for (int i = 0; i < heightFields.size(); ++i) {
				final String heightFieldDataset = groupName + "/" + fit.surfaceNames().get(i);
				final double avg = weightedAverage(Views.flatIterable(heightFields.get(i)), Views.flatIterable(mask));
				System.out.println( heightFieldDataset + " avg: " + avg );
				N5Utils.save(heightFields.get(i), n5Writer, heightFieldDataset, new int[] {1024, 1024}, new GzipCompression());
				n5Writer.setAttribute(heightFieldDataset, "avg", avg);
			}
		}

		for (int s = firstScaleIndex - 1; s >= lastScaleIndex; --s) {

			System.out.println( "Processing scale: " + s );

			final long[] blockPadding = new long[] {32, 32};

			final double maxDeltaZ = (s == lastScaleIndex ) ? this.finalMaxDeltaZ : this.maxDeltaZ;

			updateHeightFields(
					sc,
					n5Path, // TODO
					n5FieldPath, // TODO
					inGroup + "/s" + s,
					outGroup + "/s" + (s + 1),
					outGroup + "/s" + s,
					blockSize,
					blockPadding,
					maxDeltaZ,
					normalAxis,
					fit );
		}
	}

	public static final void main(final String... args) throws IOException, InterruptedException, ExecutionException {

		CommandLine.call(new SparkSurfaceFit(), args);
	}
}

