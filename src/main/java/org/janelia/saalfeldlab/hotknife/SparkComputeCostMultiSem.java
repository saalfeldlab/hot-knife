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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import net.imglib2.IterableInterval;
import org.apache.spark.SparkConf;
import org.apache.spark.api.java.JavaRDD;
import org.apache.spark.api.java.JavaSparkContext;
import org.janelia.saalfeldlab.hotknife.surface.CostPyramid;
import org.janelia.saalfeldlab.hotknife.surface.DagmarCost;
import org.janelia.saalfeldlab.hotknife.surface.GradientCost;
import org.janelia.saalfeldlab.hotknife.surface.PreFilter;
import org.janelia.saalfeldlab.hotknife.surface.ViewCost;
import org.janelia.saalfeldlab.hotknife.surface.SingleSurfaceFit;
import org.janelia.saalfeldlab.hotknife.util.N5Path;
import org.janelia.saalfeldlab.hotknife.util.N5PathSupplier;
import org.janelia.saalfeldlab.hotknife.util.N5Util;
import org.janelia.saalfeldlab.n5.DataType;
import org.janelia.saalfeldlab.n5.GzipCompression;
import org.janelia.saalfeldlab.n5.N5Reader;
import org.janelia.saalfeldlab.n5.N5Writer;
import org.janelia.saalfeldlab.n5.imglib2.N5Utils;
import org.janelia.saalfeldlab.n5.spark.downsample.N5DownsamplerSpark;
import org.kohsuke.args4j.CmdLineException;
import org.kohsuke.args4j.CmdLineParser;
import org.kohsuke.args4j.Option;

import ij.process.ByteProcessor;
import net.imglib2.Cursor;
import net.imglib2.FinalInterval;
import net.imglib2.Interval;
import net.imglib2.RandomAccess;
import net.imglib2.RandomAccessible;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.algorithm.gauss3.Gauss3;
import net.imglib2.converter.Converters;
import net.imglib2.img.Img;
import net.imglib2.img.array.ArrayImg;
import net.imglib2.img.array.ArrayImgs;
import net.imglib2.img.basictypeaccess.array.ByteArray;
import net.imglib2.img.display.imagej.ImageJFunctions;
import net.imglib2.multithreading.SimpleMultiThreading;
import net.imglib2.type.numeric.IntegerType;
import net.imglib2.type.numeric.RealType;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.type.numeric.real.DoubleType;
import net.imglib2.type.numeric.real.FloatType;
import net.imglib2.util.Intervals;
import net.imglib2.util.Util;
import net.imglib2.util.ValuePair;
import net.imglib2.view.SubsampleIntervalView;
import net.imglib2.view.Views;

/**
 * Computes the cost pyramid for the surface of a multi-SEM slab with a {@link GradientCost} and, if
 * {@code --surfaceN5Output} is given, fits the surface to it with {@link SparkSurfaceFit}.
 * <p>
 * The surface normal is z. The first {@code --costSteps} subsamples the raw data, each further one downsamples
 * the previous scale level. The levels are written to {@code [costN5Group]/s[firstStepScaleNumber]} and up.
 * <p>
 * Only the surface "max" is fitted. Because everything that flattens does so between two surfaces, an empty
 * dataset "min" is written next to it, which reads as the first layer of the volume.
 * <p>
 * {@code --debugMode} writes nothing and shows the cost of one tile instead, see {@link ViewCost}.
 *
 * @author Stephan Saalfeld &lt;saalfelds@janelia.hhmi.org&gt;
 */
public class SparkComputeCostMultiSem {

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

		//@Option(name = "--outOfBoundsValue", usage = "value to use for out-of-bounds pixels (if not given, estimate from data)")
		//private Integer outOfBoundsValue = null;

		@Option(name = "--bottomLayerCost", usage = "value to use for bottom cost layer (default: 250)")
		private Integer bottomLayerCost = 250;

		@Option(name = "--median", usage = "uses median (r=3 in z) before cost computation")
		private boolean median = false;

		@Option(name = "--smoothCost", usage = "smoothes cost in z (s=1.0)")
		private boolean smoothCost = false;

		@Option(name = "--surfaceN5Output", usage = "N5 output group for surface heighfields, e.g. /heightfields/Sec39/v1_acquire_trimmed_sp1, omit to skip surface fit")
		private String surfaceN5Output = null;

		@Option(name = "--surfaceFirstScale", usage = "initial scale index, e.g. 8")
		private int surfaceFirstScale = 8;

		@Option(name = "--surfaceLastScale", usage = "terminal scale index, e.g. 1")
		private int surfaceLastScale = 1;

		@Option(name = "--surfaceMaxDeltaZ", usage = "maximum slope of the surface in original pixels, e.g. 0.25")
		private double surfaceMaxDeltaZ = 0.2;

		@Option(name = "--surfaceInitMaxDeltaZ", usage = "maximum slope of the surface in original pixels in the first scale level (initialization), e.g. 0.3")
		private double surfaceInitMaxDeltaZ = .2;

		@Option(name = "--finalMaxDeltaZ", usage = "maximum slope of the surface in original pixels in the last scale level (s1 usually), e.g. 0.25")
		private double finalMaxDeltaZ = 0.25;

		@Option(name = "--surfaceBlockSize", usage = "surface block size in pixels, e.g. 128,128")
		private String surfaceBlockSizeString = "128,128";

		private long[] getSurfaceBlockSize() {
			return parseCSLongArray(surfaceBlockSizeString);
		}

		@Option(name = "--localSparkBindAddress", usage = "specify Spark bind address as localhost")
		private boolean localSparkBindAddress = false;

		@Option(name = "--debugMode", usage = "enable debug mode to process only specific blocks")
		private boolean debugMode = false;

		@Option(name = "--debugBlockX", usage = "X coordinate of block to process in debug mode (e.g., 53)")
		private Long debugBlockX = null;

		@Option(name = "--debugBlockY", usage = "Y coordinate of block to process in debug mode (e.g., 34)")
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

		/*
		final int outOfBoundsValue;
		if (options.outOfBoundsValue == null) {

			final String s5DatasetName;
			if (options.inputDatasetName.endsWith("s0")) {
				s5DatasetName = options.inputDatasetName.replaceFirst("s0$", "s5");
			} else {
				s5DatasetName = options.inputDatasetName + "/s5";
			}

			if (n5.datasetExists(s5DatasetName)) {
				final IterableInterval<UnsignedByteType> lastLayer = getLastLayer(n5, s5DatasetName);
				outOfBoundsValue = median(lastLayer);
				System.out.println("Out of bounds value automatically computed to be " + outOfBoundsValue);
			} else {
				throw new RuntimeException("Cannot compute out of bounds value automatically because " + s5DatasetName +
                                           " does not exist under " + n5Path);
			}

		} else {
			outOfBoundsValue = options.outOfBoundsValue;
		}

		System.out.println( "outOfBoundsValue=" + outOfBoundsValue );
		System.exit( 0 );
		*/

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

    private static void computeSurfaceFit(final JavaSparkContext sparkContext,
                                          final Options options)
            throws IOException {

        logMessage("computeSurfaceFit: entry, n5Path=" + options.outputN5Path +
                   ", outGroup=" + options.surfaceN5Output);

        // multi-sem: no need to permute, thin band, nothing to find outside of the volume
        final SparkSurfaceFit sparkSurfaceFit = new SparkSurfaceFit(options.outputN5Path,
                                                                    options.outputN5Path,
                                                                    options.costDatasetName,
                                                                    options.surfaceN5Output,
                                                                    options.surfaceFirstScale,
                                                                    options.surfaceLastScale,
                                                                    options.surfaceMaxDeltaZ,
                                                                    options.surfaceInitMaxDeltaZ,
                                                                    options.finalMaxDeltaZ,
                                                                    2,
                                                                    new SingleSurfaceFit("max", 5, 255));
        sparkSurfaceFit.callWithSparkContext(sparkContext,
                                             options.getSurfaceBlockSize());

        // everything that flattens does so between two surfaces, the other one is the first layer of the volume
        // (blocks that do not exist are 0)
        try (final N5Writer n5 = N5Util.createN5Writer(options.outputN5Path)) {
            for (int s = options.surfaceLastScale; s <= options.surfaceFirstScale; ++s) {
                final String group = options.surfaceN5Output + "/s" + s;
                n5.createDataset(group + "/min", n5.getDatasetAttributes(group + "/max"));
                n5.setAttribute(group + "/min", "avg", 0.0);
            }
        }

        logMessage("computeSurfaceFit: exit");
    }

	private static IterableInterval<UnsignedByteType> getLastLayer(final N5Reader n5Reader, final String dataset) {
		final Img<UnsignedByteType> data = N5Utils.open(n5Reader, dataset);
		final long lastLayerIndex = data.dimension(2) - 1;
		return Views.iterable(Views.hyperSlice(data, 2, lastLayerIndex));
	}

	public static int median(final IterableInterval<UnsignedByteType> pixels2D) {
		int[] intensities = new int[(int) pixels2D.dimension(0) * (int) pixels2D.dimension(1)];
		int count = 0;
		for (final UnsignedByteType pixel : pixels2D) {
			final int value = pixel.get();
			if (value > 0) {
				// threshold to avoid background pixels
				intensities[count++] = value;
			}
		}

		intensities = Arrays.copyOf(intensities, count);
		Arrays.sort(intensities);
		final int median;
		if (count % 2 == 1) {
			median = intensities[count / 2];
		} else {
			median = (intensities[count / 2] + intensities[count / 2 - 1]) / 2;
		}

		return median;
	}

	private static RandomAccessibleInterval<UnsignedByteType> mergeCosts(RandomAccessibleInterval<UnsignedByteType> topCost, RandomAccessibleInterval<UnsignedByteType> botCost) {

        Img<UnsignedByteType> outCost = ArrayImgs.unsignedBytes(topCost.dimension(0), topCost.dimension(1));

        RandomAccess<UnsignedByteType> topAccess = topCost.randomAccess();
        RandomAccess<UnsignedByteType> botAccess = botCost.randomAccess();

        Cursor<UnsignedByteType> outCur = outCost.localizingCursor();
        while (outCur.hasNext()) {
            outCur.fwd();
            topAccess.setPosition(outCur);
            botAccess.setPosition(outCur);

            outCur.get().set(Math.min(topAccess.get().get(), botAccess.get().get()));
        }

        return outCost;
	}

	private static GradientCost costFunction(final Options options) {
		return new GradientCost(options.median, options.smoothCost, options.bottomLayerCost);
	}

	/**
	 * Debug mode: shows the cost of a single tile instead of computing anything.
	 */
	private static void viewCost(final Options options) {

		final int[] costSteps = options.getCostSteps(0);

		// the given tile or the one in the middle
		final long[] gridCoord;
		if (options.debugBlockX != null && options.debugBlockY != null) {
			gridCoord = new long[] {options.debugBlockX, options.debugBlockY};
		} else {
			final N5Reader n5 = N5Util.createN5Reader(options.n5Path);
			final int[] blockSize = n5.getAttribute(options.inputDatasetName, "blockSize", int[].class);
			final long[] size = n5.getAttribute(options.inputDatasetName, "dimensions", long[].class);
			gridCoord = new long[] {
					(long)Math.ceil(size[0] / costSteps[0] / (float)blockSize[0]) / 2,
					(long)Math.ceil(size[1] / costSteps[1] / (float)blockSize[1]) / 2};
		}

		final ValuePair<RandomAccessibleInterval<UnsignedByteType>, RandomAccessibleInterval<UnsignedByteType>> tile =
				CostPyramid.openTile(options.n5Path, options.inputDatasetName, options.maskDatasetName, 2, costSteps, gridCoord);
		ViewCost.show(tile.getA(), tile.getB(), costFunction(options), costSteps, "[" + gridCoord[0] + "," + gridCoord[1] + "]");
	}

	protected static < T extends IntegerType<T>> boolean isAnyXYNeighboringPixelBlack( final RandomAccess<T> in )
	{
		// is it outside image boundaries??
		for ( int e = 0; e <=1; ++e )
		{
			in.bck( e );
			if ( in.get().getInteger() == 0 )
				return true;
			in.fwd( e );
			in.fwd( e );
			if ( in.get().getInteger() == 0 )
				return true;
			in.bck( e );
		}
		return false;
	}

	public static RandomAccessibleInterval<UnsignedByteType> processColumnAlongAxis(
			final RandomAccessibleInterval<UnsignedByteType> zcorr,
			final Interval zcorrInterval,
			final boolean filter,
			final boolean gauss,
			long[] zcorrSize,
			int[] costSteps,
			int costAxis,
			Long[] gridCoord,
			ExecutorService executorService,
			int bandSize,
			int minGradient,
			int slopeCorrXRange,
			float slopeCorrBandFactor,
			float maxSlope,
			float minSlope,
			int startThresh,
			int kernelSize) throws Exception {

		/*
		final N5Reader n5 = new N5FSReader(n5Path);

		RandomAccessibleInterval<UnsignedByteType> zcorr = N5Utils.open(n5, zcorrDataset);

		// The cost function is implemented to be processed along dimension = 2, costAxis should be 0 or 2 with the current image data
		zcorr = Views.permute(zcorr, costAxis, 2);

		RandomAccessible<UnsignedByteType> zcorrExtended = Views.extendZero(zcorr);

		Interval zcorrInterval = getZcorrInterval(gridCoord[0], gridCoord[1], zcorrSize, zcorrBlockSize, costSteps);

		zcorr = Views.interval( zcorrExtended, zcorrInterval );
		*/

		Img<UnsignedByteType> cost = ArrayImgs.unsignedBytes(
								     (long) Math.ceil((float)zcorrInterval.dimension(0) / (float)costSteps[0]),
								     (long) Math.ceil((float)zcorrInterval.dimension(1) / (float)costSteps[1]),
								     (long) Math.ceil((float)zcorrInterval.dimension(2) / (float)costSteps[2]));
		RandomAccess<UnsignedByteType> costAccess = cost.randomAccess();

		//System.out.println("Zcorr block size: " + Arrays.toString( zcorrBlockSize ) );
		System.out.println("Zcorr interval: " + Util.printInterval( zcorrInterval ) );
		System.out.println("Cost dimensions: " + Arrays.toString(Intervals.dimensionsAsIntArray(cost)) );

		//new ij.ImageJ();
		//ImageJFunctions.show( zcorr );
		//SimpleMultiThreading.threadHaltUnClean();

		// Loop over slices and populate cost
		int maxZ = (int) Math.min(zcorrInterval.dimension(2), (zcorrSize[2] - gridCoord[1] * zcorrInterval.dimension(2)));// handle remaining boundary
		for( int zIdx = 0; zIdx < maxZ; zIdx += costSteps[2] ) {
		    RandomAccessibleInterval<UnsignedByteType> slice = Views.zeroMin(Views.hyperSlice(zcorr, 2, zIdx + zcorrInterval.min(2)));

			RandomAccess<UnsignedByteType> sliceAccess = slice.randomAccess();
			ArrayImg<UnsignedByteType, ByteArray> sliceCopy = ArrayImgs.unsignedBytes(slice.dimension(0), slice.dimension(1));

			System.out.println( zIdx + " " + zcorr.max(2) + " Slice dimensions: " + Arrays.toString(Intervals.dimensionsAsIntArray(slice)));
			System.out.println("Slice copy dimensions: " + Arrays.toString(Intervals.dimensionsAsIntArray(sliceCopy)));

			Cursor<UnsignedByteType> cc = Views.zeroMin(sliceCopy).localizingCursor();
			try {
			while( cc.hasNext() ) {
				cc.fwd();
				sliceAccess.setPosition(cc);
				cc.get().set(sliceAccess.get());// FIXME: currently getting an index error here from the set() call
			}
			} catch (Exception e) {
				System.out.println("Exception: " + zIdx + ":" + gridCoord[0] + ", " + gridCoord[1] + " :: " + cc.getDoublePosition(0) + ", " + cc.getDoublePosition(1));
				e.printStackTrace();
			}

			//ImageJFunctions.show( sliceCopy ).setTitle( "sliceCopy");

			System.out.println("Compute resin.");

			DagmarCost costFn = new DagmarCost();

			costFn.setBandSize(bandSize);
			costFn.setMinGradient(minGradient);
			costFn.setSlopeCorrXRange(slopeCorrXRange);
			costFn.setSlopeCorrBandFactor(slopeCorrBandFactor);
			costFn.setMaxSlope(maxSlope);
			costFn.setMinSlope(minSlope);
			costFn.setStartThresh(startThresh);
			costFn.setKernelSize(kernelSize);

			// Compute cost on subsampled
			//Img<FloatType> costSlice = DagmarCost.computeResin(sliceCopy, costSteps[0], executorService);

			//ImagePlus imp = new ImagePlus("/Users/spreibi/Documents/Janelia/Projects/Male CNS+VNC Alignment/07m/BR-Sec37/raw.tif");
			//sliceCopy = ArrayImgs.unsignedBytes( (byte[])imp.getProcessor().getPixels(), new long[] { imp.getWidth(), imp.getHeight() } );
			//ImageJFunctions.show( sliceCopy );

			final Interval originalInterval = new FinalInterval( new long[] { 0, 0}, new long[] { slice.dimension(0) - 1, slice.dimension(1) - 1 } );
			final Interval interval =
					PreFilter.filter(
							new ByteProcessor( (int)slice.dimension(0), (int)slice.dimension(1), sliceCopy.update( null ).getCurrentStorageArray() ),
							filter );

			final RandomAccessibleInterval< FloatType > costSliceFullRes;

			if ( interval != null )
			{
				// not completely empty (otherwise just stays black)

				// run on the cut out area where there are actual images (influences cost function!)
				RandomAccessibleInterval<FloatType> costSliceFullResRaw = costFn.computeResin( Views.interval( sliceCopy, interval ), true, false, executorService);

				if ( gauss )
				{
					double s = costSteps[0];
					System.out.println( Math.sqrt( s*s - 0.5*0.5 ) );
					Gauss3.gauss( new double[] { Math.sqrt( s*s - 0.5*0.5 ), 0 }, Views.extendBorder( costSliceFullResRaw ), costSliceFullResRaw );
				}

				costSliceFullResRaw = Views.interval( Views.extendZero( Views.translate( costSliceFullResRaw, interval.min( 0 ), interval.min( 1 ) ) ), originalInterval );

				// TODO? if an entire column is full of zeros, cost should be uniformly 255
				// right now: wherever the intensity is 0 the cost is 255
				costSliceFullRes =
						Converters.convertRAI(
								sliceCopy,
								costSliceFullResRaw,
								(i0, i1, o) -> { if ( i0.get() == 0 ) o.set( 255 ); else o.set( i1.get() ); },
								new FloatType() );
			}
			else
			{
				costSliceFullRes = 
						Converters.convertRAI(
								sliceCopy,
								(i0, o) -> o.set(255),
								new FloatType() );
			}

			//ImageJFunctions.show( costSliceFullRes ).setDisplayRange(0, 255);;
			//SimpleMultiThreading.threadHaltUnClean();

			SubsampleIntervalView<FloatType> costSlice =
					Views.subsample(
							costSliceFullRes,
							costSteps[0],
							1);

			//ImageJFunctions.show( costSlice );
			//SimpleMultiThreading.threadHaltUnClean();

			//System.out.println("Cost slice dimensions: " + Arrays.toString(Intervals.dimensionsAsIntArray(costSlice)));

			costAccess = Views.hyperSlice( cost, 2, zIdx / costSteps[2] ).randomAccess();

			Cursor<FloatType> csCur = Views.iterable(costSlice).localizingCursor();
			while( csCur.hasNext() ) {
				csCur.fwd();
				costAccess.setPosition(csCur);

				costAccess.get().set((int) csCur.get().get());
			}


			//ImageJFunctions.show( cost );
			//SimpleMultiThreading.threadHaltUnClean();
		}

		return cost;
	}

	protected static Interval getZcorrInterval(Long gridX, Long gridY, long[] zcorrSize, int[] zcorrBlockSize, int[] costSteps) {
		long startX = ( gridX * costSteps[0] ) * zcorrBlockSize[0];
		long startZ = 0;
		long startY = ( gridY * costSteps[1] ) * zcorrBlockSize[1];
		long stopX = ( ( gridX + 1 ) * costSteps[0] ) * zcorrBlockSize[0] - 1;
		long stopZ = zcorrSize[2] - 1;
		long stopY = ( ( gridY + 1 ) * costSteps[1] ) * zcorrBlockSize[1] - 1;
		return new FinalInterval(
				new long[]{startX, startY, startZ},
				new long[]{stopX, stopY, stopZ});
	}

	public static void main(final String... args) throws IOException, InterruptedException, ExecutionException {

		final Options options = new Options(args);

		if (!options.parsedSuccessfully)
			return;

		if (options.debugMode) {
			viewCost(options);
			return;
		}

		final SparkConf conf = new SparkConf().setAppName("SparkComputeCostMultiSem");
		if (options.localSparkBindAddress) {
			conf.set("spark.driver.bindAddress", "127.0.0.1");
		}
		final JavaSparkContext sc = new JavaSparkContext(conf);

		//final JavaSparkContext sc = null;

		computeCostAndSurfaceFit(options, sc);

		sc.close();

	}

	public static void computeCostAndSurfaceFit(final Options options,
												final JavaSparkContext sc)
			throws IOException {

		try (final N5Reader n5 = new N5Path(options.outputN5Path).openReader()) {

			final String firstCostDataset = options.getCostDatasetName(0);
			if (n5.exists(firstCostDataset)) {
				logMessage("computeCostAndSurfaceFit: outputN5Path " + options.outputN5Path +
						   " firstCostDataset " + firstCostDataset + " already exists, skipping cost computation");
			} else {
				computeCost(sc, options);
			}

			if (options.surfaceN5Output != null) {

				if (n5.exists(options.surfaceN5Output)) {
					logMessage("computeCostAndSurfaceFit: outputN5Path " + options.outputN5Path +
							   " surfaceN5Output " + options.surfaceN5Output + " already exists, skipping surface fitting");
				} else {
					computeSurfaceFit(sc, options);
				}

			}
		}
	}

	private static void logMessage(final String message) {
		org.janelia.saalfeldlab.hotknife.util.Util.logMessage(SparkComputeCostMultiSem.class.getName(), message);
	}
}
