/*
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
package org.janelia.saalfeldlab.hotknife.tools;

import ij.ImageJ;
import ij.ImagePlus;
import ij.plugin.filter.RankFilters;
import ij.process.FloatProcessor;

import java.awt.BorderLayout;
import java.awt.Insets;
import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Date;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.swing.JFrame;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.WindowConstants;

import mpicbg.spim.data.sequence.FinalVoxelDimensions;

import org.janelia.saalfeldlab.hotknife.HeightFieldTransform;
import org.janelia.saalfeldlab.hotknife.ops.AbsoluteGradientCenter;
import org.janelia.saalfeldlab.hotknife.tools.actions.HeightFieldKeyActions;
import org.janelia.saalfeldlab.hotknife.tools.proofread.LocationsPanel;
import org.janelia.saalfeldlab.hotknife.util.Lazy;
import org.janelia.saalfeldlab.hotknife.util.N5Util;
import org.janelia.saalfeldlab.hotknife.util.Show;
import org.janelia.saalfeldlab.hotknife.util.Transform;
import org.janelia.saalfeldlab.hotknife.util.Transform.TransformedSource;
import org.janelia.saalfeldlab.hotknife.util.Util;
import org.janelia.saalfeldlab.n5.N5Reader;
import org.janelia.saalfeldlab.n5.imglib2.N5Utils;
import org.scijava.ui.behaviour.io.InputTriggerConfig;
import org.scijava.ui.behaviour.io.InputTriggerDescription;
import org.scijava.ui.behaviour.io.yaml.YamlConfigIO;
import org.scijava.ui.behaviour.util.TriggerBehaviourBindings;

import bdv.ui.BdvDefaultCards;
import bdv.ui.CardPanel;
import bdv.util.BdvFunctions;
import bdv.util.BdvOptions;
import bdv.util.BdvStackSource;
import bdv.util.volatiles.SharedQueue;
import bdv.viewer.Interpolation;
import bdv.viewer.SynchronizedViewerState;
import net.imglib2.Cursor;
import net.imglib2.FinalInterval;
import net.imglib2.Interval;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.RealRandomAccess;
import net.imglib2.RealRandomAccessible;
import net.imglib2.algorithm.gauss3.Gauss3;
import net.imglib2.algorithm.util.Grids;
import net.imglib2.cache.img.CachedCellImg;
import net.imglib2.converter.Converters;
import net.imglib2.img.array.ArrayImg;
import net.imglib2.img.array.ArrayImgFactory;
import net.imglib2.img.array.ArrayImgs;
import net.imglib2.img.cell.CellImgFactory;
import net.imglib2.img.basictypeaccess.AccessFlags;
import net.imglib2.img.basictypeaccess.FloatAccess;
import net.imglib2.img.basictypeaccess.array.FloatArray;
import net.imglib2.img.display.imagej.ImageJFunctions;
import net.imglib2.interpolation.randomaccess.NLinearInterpolatorFactory;
import net.imglib2.realtransform.AffineTransform3D;
import net.imglib2.realtransform.RealViews;
import net.imglib2.type.numeric.ARGBType;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.type.numeric.real.DoubleType;
import net.imglib2.type.numeric.real.FloatType;
import net.imglib2.view.Views;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 *
 *
 * @author Stephan Saalfeld &lt;saalfelds@janelia.hhmi.org&gt;
 */
@Command(name = "heightfield")
public class PaintHeightField implements Callable<Void>{

	private static int[] gradientBlockSize = new int[] {32, 32};

	// cells of the copy of the input gradient if it is too large for an ArrayImg, 4 MB each. With the block size of
	// the height field (e.g. 4096x4096 = 64 MB) the copy needs ~50% more heap, G1 pads such large arrays to 96 MB
	private static int[] gradientCopyBlockSize = new int[] {1024, 1024};

	@Option(names = {"-i", "--n5Path"}, required = true, description = "N5 path, e.g. /nrs/flyem/data/tmp/Z0115-22.n5")
	private String n5Path = null;

	@Option(names = {"-j", "--n5FieldPath"}, required = false, description = "N5 output path for height field, e.g. /nrs/flyem/data/tmp/Z0115-22.n5")
	private String n5FieldPath = null;

	@Option(names = {"-d", "--n5Raw"}, required = true, description = "N5 input group for raw, e.g. /raw")
	private String rawGroup = null;

	@Option(names = {"-f", "--n5Field"}, required = true, description = "N5 field dataset, e.g. /surface/s1/min")
	private String fieldGroup = null;

	@Option(names = {"-g", "--n5FieldOutput"}, required = true, description = "N5 field dataset to save, overrides if the same as input, e.g. /surface/s1/min")
	private String fieldGroupOut = null;

	@Option(names = {"-s", "--scale"}, required = true,  split=",", description = "downsampling factors, e.g. 6,6,1")
	private int[] downsamplingFactors = null;

	@Option(names = {"-hfo", "--heightfieldOffset"}, required = false,  split=",", description = "offset of the heightfield (at the respective input resolution), e.g. 46,46,46")
	private int[] heightfieldOffset = null;

	@Option(names = {"-o", "--offset"}, required = true, description = "offset from the target surface, this will be at z=0, e.g. 3")
	private double offset = 0;

	@Option(names = {"--heightFieldMagnitude"}, required = false, description = "allows to adjust the magnitude (multiplicative factor) of heightfield change when moving it (default: 1.0)")
	private double heightFieldMagnitude = 1.0;

	@Option(names = {"--loadThreads"}, required = false, description = "number of height field blocks that are loaded in parallel, each block in flight needs about twice its uncompressed size in memory (default: 64)")
	private int loadThreads = 64;

	@Option(names = {"--locationsFile"},description = "full path for review locations JSON file, e.g. /nrs/flyem/render/n5/Z0720_07m_BR/review/Sec38/v3_acquire_trimmed_sp1_adaptive_ic___20210424_155438_gauss/min/locations.trautmane.json")
	private String locationsFilePath = null;

	@Option(names = {"--multiSem"}, description = "FIB-SEM datasets needed to be permuted, Multi-Sem once not, plus some more parameters are different")
	private boolean multiSem = false;

	FinalVoxelDimensions voxelDimensions = new FinalVoxelDimensions("px", new double[]{1, 1, 1});

	/*
	--n5Path=/nrs/flyem/render/n5/Z0720_07m_BR
	--n5FieldPath=/nrs/flyem/render/n5/Z0720_07m_BR
	--n5Raw=/z_corr/Sec25/v5_acquire_trimmed_align_ic___20210709_144057
	--n5FieldOutput=/heightfields_fix/Sec25/pass1/min
	--n5Field=/heightfields/Sec25/trn_vld_single_head_jitter_flips_12-5-3-2-2-3_s3_s2_ft_20_cosine/s1/min
	--scale=4,4,4
	--heightfieldOffset=62,62,62
	--offset=3

	--n5Path=/nrs/flyem/render/n5/Z0720_07m_BR
	--n5FieldPath=/nrs/flyem/render/n5/Z0720_07m_BR
	--n5Raw=/z_corr/Sec22/v4_acquire_trimmed_align_ic___20210825_210921
	--n5FieldOutput=/heightfields_fix/Sec22/pass1/min
	--n5Field=/heightfields/Sec22/v4_acquire_trimmed_align_ic___20210825_210921_gauss/s1/min
	--scale=6,6,1
	--offset=3
	*/

	static protected InputTriggerConfig getInputTriggerConfig() throws IllegalArgumentException {

		final String[] filenames = {"paintheightfieldkeyconfig.yaml",
				System.getProperty("user.home") + "/.bdv/paintheightfieldkeyconfig.yaml"};

		for (final String filename : filenames) {
			try {
				if (new File(filename).isFile()) {
					System.out.println("reading key config from file " + filename);
					return new InputTriggerConfig(YamlConfigIO.read(filename));
				}
			} catch (final IOException e) {
				System.err.println("Error reading " + filename);
			}
		}

		System.out.println("creating default input trigger config");

		// default input trigger config, disables "control button1" drag in bdv
		// (collides with default of "move annotation")
		final InputTriggerConfig config = new InputTriggerConfig(
				Arrays
						.asList(
								new InputTriggerDescription[]{new InputTriggerDescription(
										new String[]{"not mapped"},
										"drag rotate slow",
										"bdv")}));

		return config;
	}





	public static final void main(final String... args) throws IOException, InterruptedException, ExecutionException {

		CommandLine.call(new PaintHeightField(), args);
	}

	@SuppressWarnings("unchecked")
	@Override
	public final Void call() throws IOException, InterruptedException, ExecutionException {

		//new ImageJ();

		System.out.println( "n5Path: " + n5Path );
		System.out.println( "n5FieldPath: " + n5FieldPath );

		final N5Reader n5 = N5Util.createN5Reader(n5Path);
		final N5Reader n5Field = N5Util.createN5Reader(n5FieldPath);

		/*
		 * raw data
		 */
		final int numProc = Runtime.getRuntime().availableProcessors();
		final SharedQueue queue = new SharedQueue(Math.min(12, Math.max(1, numProc - 2)));

		// Count only scale levels (s0, s1, s2, ...), ignoring other directories
		int numScales = 0;
		final String[] listing = n5.list(rawGroup);
		for (final String entry : listing) {
			if (entry.matches("s[0-9]+")) {
				numScales++;
			}
		}

		final double[][] scales = new double[numScales][];
		final RandomAccessibleInterval<UnsignedByteType>[] rawMipmaps = new RandomAccessibleInterval[numScales];
		for (int s = 0; s < numScales; ++s) {

			final String mipmapName = rawGroup + "/s" + s;
			System.out.println( mipmapName );
			final RandomAccessibleInterval<UnsignedByteType> raw = (RandomAccessibleInterval<UnsignedByteType>)N5Utils.openVolatile(n5, mipmapName);
			rawMipmaps[s] = multiSem ? raw : Views.permute(raw, 1, 2);
			double[] scale = n5.getAttribute(mipmapName, "downsamplingFactors", double[].class);
			if (scale == null)
				scale = new double[] {1, 1, 1};

			scales[s] = scale;
		}

		final BdvOptions options =
				BdvOptions.options()
				.screenScales(new double[] {0.5})
				.numRenderingThreads(Runtime.getRuntime().availableProcessors());

		BdvStackSource<?> bdv = null;

		/* raw */
		if ( !n5Field.datasetExists( fieldGroup ) )
		{
			System.out.println( "heightfield dataset does not exist: " + n5FieldPath + fieldGroup );
			System.exit( 0 );
		}

		RandomAccessibleInterval<FloatType> heightFieldSource = N5Utils.open(n5Field, fieldGroup);

		// add offsets from DL prediction
		if ( heightfieldOffset != null )
		{
			System.out.println( "correcting heighfield offset (from DL predictions): " + net.imglib2.util.Util.printCoordinates( heightfieldOffset ) );

			final long[] min = new long[] { 0, 0 };
			final long[] max = new long[] { heightFieldSource.dimension( 0 ) + heightfieldOffset[ 0 ] * 2, heightFieldSource.dimension( 1 ) + heightfieldOffset[ 1 ] * 2  };
			heightFieldSource = Views.interval( Views.translate( Views.extendBorder( heightFieldSource ), new long[] { heightfieldOffset[ 0 ], heightfieldOffset[ 1 ] } ), min, max);

			// correct the location of the surface
			heightFieldSource = Converters.convert( heightFieldSource, (i,o) -> o.set( (i.get() + heightfieldOffset[ 2 ]) /* downsamplingFactors[ 2 ]*/), new FloatType() );
			//downsamplingFactors[ 2 ] = 1;
		}

		// Use ArrayImg for small height fields, CellImg for large ones
		final long numElements = heightFieldSource.dimension(0) * heightFieldSource.dimension(1);
		final boolean useArrayImg = numElements <= Integer.MAX_VALUE;

		final int[] heightFieldBlockSize = n5Field.getDatasetAttributes(fieldGroup).getBlockSize();
		System.out.println("("+ new Date( System.currentTimeMillis() ) +"): Height field block size: " + Arrays.toString( heightFieldBlockSize ));

		final RandomAccessibleInterval<FloatType> heightField;
		if (useArrayImg) {
			System.out.println("("+ new Date( System.currentTimeMillis() ) +"): Using ArrayImg for height field (" + numElements + " elements)");
			heightField = new ArrayImgFactory<>(new FloatType()).create(heightFieldSource);
		} else {
			System.out.println("("+ new Date( System.currentTimeMillis() ) +"): Using CellImg for height field (" + numElements + " elements, exceeds ArrayImg limit)");
			heightField = new CellImgFactory<>(new FloatType(), heightFieldBlockSize).create(heightFieldSource);
		}

		// multi-threaded copy, one task per height field block so that each block is fetched exactly once;
		// loading is network-bound, so we use many more threads than cores. The pool is still bounded because
		// N5 holds each block in flight twice (byte buffer + array) and small blocks would mean thousands of threads
		System.out.println("("+ new Date( System.currentTimeMillis() ) +"): Loading height field " + n5FieldPath + fieldGroup + " (" + loadThreads + " threads) ... " );
		final ExecutorService service = Executors.newFixedThreadPool( loadThreads );
		Util.copy(heightFieldSource, heightField, heightFieldBlockSize, service );
		System.out.println("("+ new Date( System.currentTimeMillis() ) +"): done.");

		//System.out.print("Loading MANUAL heightfield.");
		//float[] hf = (float[])new ImagePlus( "/Users/preibischs/Documents/Janelia/Projects/Male CNS+VNC Alignment/07m/VNC-Sec 29/heighfield_max_hybrid.tif" ).getProcessor().getPixels();
		//heightField = ArrayImgs.floats( hf, heightFieldSource.dimensionsAsLongArray() );
		//for ( final FloatType t : heightField )
		//	if ( t.get() <= 0 )
		//		t.set( 0 );
		//heightField = fix07mBRSec28HeightField( heightField );

		//System.out.print("SMOOTHING heightfield.");
		//Gauss3.gauss( 2.0, Views.extendBorder( heightField ), heightField );
		//System.out.println("done.");

		//System.out.print("MEDIAN-FILTERING heightfield.");
		//final FloatProcessor fp = new FloatProcessor( (int)heightField.dimension( 0 ), (int)heightField.dimension( 1 ), ((FloatArray)heightField.update( null )).getCurrentStorageArray() );
		//new RankFilters().rank( fp, 30, RankFilters.MEDIAN );
		//System.out.println("done.");

		//System.out.print("adding offset to heightfield.");
		//for ( final FloatType t : heightField )
		//	t.set( t.get() + 1f );

		final double avg = n5Field.getAttribute(fieldGroup, "avg", double.class);
		//final double min = (avg + 0.5) * downsamplingFactors[2] - 0.5;

		final HeightFieldTransform<DoubleType> heightFieldTransform = new HeightFieldTransform<>(
					Transform.scaleAndShiftHeightFieldAndValues(
							heightField,
							new double[]{
									downsamplingFactors[0],
									downsamplingFactors[1],
									downsamplingFactors[2]}),
					0);

		final TransformedSource<?> mipmapSource =
				Show.createTransformedMipmapSliceSource(
						heightFieldTransform.inverse(),
						rawMipmaps,
						scales,
						voxelDimensions,
						fieldGroup,
						offset,
						queue);

		bdv = Show.mipmapSource( mipmapSource, bdv, options.addTo(bdv) );

		System.out.println("Setting up gradients ... ");

		/* gradients */
		final AbsoluteGradientCenter<FloatType> gradientOp =
				new AbsoluteGradientCenter<>(
						Views.extendBorder( heightField ) /*,
						new double[] { 0.5, 0.5 }*/);
		// NOTE: the gradient cells have to be small (and not e.g. the block size of the height field), every brush
		// event invalidates the cells it touches and they are recomputed before the next frame can be shown
		final CachedCellImg<FloatType, ?> gradient = Lazy.process( new FinalInterval( heightField ), gradientBlockSize, new FloatType(), AccessFlags.setOf(), gradientOp);

		final RandomAccessibleInterval<FloatType> gradientCopy;
		if ( useArrayImg )
		{
			System.out.println("Copying gradients ... ");
			gradientCopy = new ArrayImgFactory<>(new FloatType()).create(gradient);
			Util.copy(gradient, gradientCopy, service, true);
		}
		else
		{
			// too large for an ArrayImg: compute the gradients directly into a CellImg, one task per cell. This is
			// deliberately not a copy of the lazy gradient, which would load (and softly cache) millions of its small cells
			System.out.println("Computing input gradients (CellImg) ... ");
			gradientCopy = new CellImgFactory<>(new FloatType(), gradientCopyBlockSize).create(heightField);
			Grids.collectAllContainedIntervals(heightField.dimensionsAsLongArray(), gradientCopyBlockSize).parallelStream().forEach(
					block -> gradientOp.accept(Views.interval(gradientCopy, block)));
		}
		service.shutdown();

		/*
		new ImageJ();
		ImageJFunctions.show( heightField ).setTitle( "heighfield");
		ImagePlus grad = ImageJFunctions.show( gradientCopy );
		grad.setTitle( "gradients");
		grad.setDisplayRange(0, 10);
		grad.updateAndDraw();
		//SimpleMultiThreading.threadHaltUnClean(); 
		*/

		final RealRandomAccessible< FloatType > gradientFull =
				RealViews.affineReal(
						Views.interpolate(
								Views.extendZero(
										gradient ), // TODO: the error comes from the gradient computation
								new NLinearInterpolatorFactory<>()),
						Transform.createTopLeftScaleShift(new double[] {downsamplingFactors[0], downsamplingFactors[1]}) );

		final RealRandomAccessible< FloatType > gradientCopyFull =
				RealViews.affineReal(
						Views.interpolate(
								Views.extendZero(
										gradientCopy ),
								new NLinearInterpolatorFactory<>()),
						Transform.createTopLeftScaleShift(new double[] {downsamplingFactors[0], downsamplingFactors[1]}) );

		final Interval gradientFullInterval = new FinalInterval(
				new long[] { rawMipmaps[ 0 ].min( 0 ), rawMipmaps[ 0 ].min( 1 ) },
				new long[] { rawMipmaps[ 0 ].max( 0 ), rawMipmaps[ 0 ].max( 1 ) } );

		bdv = BdvFunctions.show( gradientFull, gradientFullInterval, "current gradient", options.addTo( bdv ) );
		bdv.setDisplayRangeBounds( 0, 500 );
		bdv.setDisplayRange(0, 25);
		bdv.setColor( new ARGBType( ARGBType.rgba( 0, 255, 0, 0 ) ) );

		bdv = BdvFunctions.show( gradientCopyFull, gradientFullInterval, "input gradient", options.addTo( bdv ) );
		bdv.setDisplayRangeBounds( 0, 500 );
		bdv.setDisplayRange(0, 25);
		bdv.setColor( new ARGBType( ARGBType.rgba( 255, 0, 0, 0 ) ) );
		bdv.setActive( false );

		final BdvStackSource< ? > bdvGradient = bdv;

		/* Controls */
		final InputTriggerConfig config = getInputTriggerConfig();
		final TriggerBehaviourBindings bindings = bdv.getBdvHandle().getTriggerbindings();

		final HeightFieldBrushController brushController = new HeightFieldBrushController(
				bdv.getBdvHandle().getViewerPanel(),
				heightField,
				Transform.createTopLeftScaleShift(
						new double[] {
								downsamplingFactors[0],
								downsamplingFactors[1]}),
				gradient, // just for invalidation
				heightFieldMagnitude,
				config);

		final HeightFieldSmoothController smoothController = new HeightFieldSmoothController(
				bdv.getBdvHandle().getViewerPanel(),
				heightField,
				Transform.createTopLeftScaleShift(
						new double[] {
								downsamplingFactors[0],
								downsamplingFactors[1]}),
				gradient, // just for invalidation
				config);

		final HeightFieldWeightedSmoothController weightedSmoothController = new HeightFieldWeightedSmoothController(
				bdv.getBdvHandle().getViewerPanel(),
				heightField,
				Transform.createTopLeftScaleShift(
						new double[] {
								downsamplingFactors[0],
								downsamplingFactors[1]}),
				gradientCopy,
				bdvGradient,
				gradient, // just for invalidation
				config);

		new HeightFieldKeyActions(
				bdv.getBdvHandle().getViewerPanel(),
				heightField,
				avg,
				downsamplingFactors,
				n5Path,
				fieldGroupOut,
				config,
				bdv.getBdvHandle().getKeybindings());

		bindings.addBehaviourMap("brush", brushController.getBehaviourMap());
		bindings.addInputTriggerMap("brush", brushController.getInputTriggerMap());
		bdv.getBdvHandle().getViewerPanel().getDisplay().overlays().add(brushController.getBrushOverlay());

		bindings.addBehaviourMap("smooth", smoothController.getBehaviourMap());
		bindings.addInputTriggerMap("smooth", smoothController.getInputTriggerMap());
		bdv.getBdvHandle().getViewerPanel().getDisplay().overlays().add(smoothController.getBrushOverlay());

		bindings.addBehaviourMap("weightedsmooth", weightedSmoothController.getBehaviourMap());
		bindings.addInputTriggerMap("weightedsmooth", weightedSmoothController.getInputTriggerMap());
		bdv.getBdvHandle().getViewerPanel().getDisplay().overlays().add(weightedSmoothController.getBrushOverlay());

		bdv.getBdvHandle().getViewerPanel().setInterpolation(Interpolation.NLINEAR);
		final SynchronizedViewerState viewerState = bdv.getBdvHandle().getViewerPanel().state();
		final AffineTransform3D transform = new AffineTransform3D();
		viewerState.getViewerTransform(transform);
		transform.set(0, 3, 4);
		viewerState.setViewerTransform(transform);

		final CardPanel cardPanel = bdv.getBdvHandle().getCardPanel();

		final JPanel heightFieldMagnitudePanel = new JPanel(new BorderLayout());
		heightFieldMagnitudePanel.add(brushController.getMagnitudePanel(), BorderLayout.CENTER);
		cardPanel.addCard("HeightFieldMagnitude",
						  "Height Field Magnitude",
						  heightFieldMagnitudePanel,
						  false,
						  new Insets(0, 4, 0, 0));

		final LocationsPanel locationsPanel = new LocationsPanel(bdv.getBdvHandle().getViewerPanel(),
																 locationsFilePath);
		cardPanel.addCard(LocationsPanel.KEY,
						  "Locations",
						  locationsPanel,
						  true,
						  new Insets(0, 4, 0, 0));
		cardPanel.setCardExpanded(BdvDefaultCards.DEFAULT_VIEWERMODES_CARD, false);
		cardPanel.setCardExpanded(BdvDefaultCards.DEFAULT_SOURCES_CARD, false);
		cardPanel.setCardExpanded(BdvDefaultCards.DEFAULT_SOURCEGROUPS_CARD, false);

//		bdv.getBdvHandle().getViewerPanel().transformChanged(transform);
		bdv.getBdvHandle().getViewerPanel().setCurrentViewerTransform( transform );
		bdv.getBdvHandle().getViewerPanel().requestRepaint();

		((JFrame)SwingUtilities.getWindowAncestor(bdv.getBdvHandle().getViewerPanel())).setDefaultCloseOperation(WindowConstants.EXIT_ON_CLOSE);

		// Display keyboard shortcuts
		printKeyboardShortcuts();

		return null;
	}

	private static void printKeyboardShortcuts() {
		System.out.println("\n=== PaintHeightField Keyboard Shortcuts ===");
		System.out.println("\nFile Operations:");
		System.out.println("  Ctrl+S - Save height field to N5");
		System.out.println("  Ctrl+U - Undo (reload height field from disk)");
		System.out.println("\nNavigation:");
		System.out.println("  Ctrl+C - Go to z=0 surface");
		System.out.println("  Ctrl+0 - Toggle z=0 line overlay");
		System.out.println("  Ctrl+2 - Toggle scale display overlay");
		System.out.println("  Ctrl+F - Move horizontal right");
		System.out.println("  Ctrl+D - Move horizontal left");
		System.out.println("  Ctrl+R - Move vertical up");
		System.out.println("  Ctrl+V - Move vertical down");
		System.out.println("\nHeight Field Editing Tools:");
		System.out.println("  Push/Pull Brush:");
		System.out.println("    SPACE + Left Mouse  - Push height field up");
		System.out.println("    SPACE + Right Mouse - Pull height field down");
		System.out.println("    SPACE + Scroll      - Change brush radius");
		System.out.println("  Smooth Brush:");
		System.out.println("    Q + Left Mouse      - Apply Gaussian smoothing");
		System.out.println("    Q + Scroll          - Change brush radius");
		System.out.println("    Shift+Q + Scroll    - Change smoothing sigma");
		System.out.println("  Weighted Smooth Brush:");
		System.out.println("    W + Left Mouse      - Apply gradient-weighted smoothing");
		System.out.println("    W + Scroll          - Change brush radius");
		System.out.println("    Shift+W + Scroll    - Change smoothing sigma");
		System.out.println("\nSee PAINTHEIGHTFIELD_SHORTCUTS.md for full documentation");
		System.out.println("============================================\n");
	}

	private ArrayImg<FloatType, ?> fix07mBRSec28HeightField( ArrayImg<FloatType, ?> hf )
	{
		final ArrayImg<FloatType, ?> hfNew = ArrayImgs.floats( hf.dimensionsAsLongArray() );

		final RealRandomAccess< FloatType > rra = 
				Views.interpolate( Views.extendBorder( hf ), new NLinearInterpolatorFactory<>() ).realRandomAccess();

		final Cursor< FloatType > c = hfNew.cursor();
		final double[] l = new double[ hf.numDimensions() ];

		while ( c.hasNext() )
		{
			final FloatType out = c.next();
			c.localize( l );

			// within fixed zcorr range
			if ( l[ 1 ] > 909.9370789 && l[ 1 ] < 940.6729431 )
			{
				if ( l[ 0 ] == 0 )
					System.out.print( l[ 1 ] + " >>> " + ( ( l[ 1 ] - 909.9370789 ) / ( 940.6729431 - 909.9370789 ) ) + " >>> ");

				l[ 1 ] += ( ( l[ 1 ] - 909.9370789 ) / ( 940.6729431 - 909.9370789 ) ) * 11.06491106;

				if ( l[ 0 ] == 0 )
					System.out.println( l[ 1 ] );
			}
			else if ( l[ 1 ] > 940.6729431 ) // 5644.037658 / 6.0
			{
				// fixed zcorr ends

				if ( l[ 0 ] == 0 && l[ 1 ] == 941 )
					System.out.print( l[ 1 ] + " >>> " + ( ( l[ 1 ] - 909.9370789 ) / ( 940.6729431 - 909.9370789 ) ) + " >>> ");

				// move heightfield 11.06 pixels up, = (5710.427125-5644.037658)/6.0
				l[ 1 ] += 11.06491106; 

				if ( l[ 0 ] == 0 && c.getIntPosition( 1 ) == 941 )
					System.out.println( l[ 1 ] );
			}

			rra.setPosition( l );
			out.set( rra.get() );
		}

		return hfNew;
	}
}
