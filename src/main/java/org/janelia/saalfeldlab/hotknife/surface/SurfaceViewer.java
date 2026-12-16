package org.janelia.saalfeldlab.hotknife.surface;

import java.util.ArrayList;
import java.util.List;

import org.janelia.saalfeldlab.hotknife.util.N5Util;
import org.janelia.saalfeldlab.n5.N5Reader;
import org.janelia.saalfeldlab.n5.imglib2.N5Utils;
import org.kohsuke.args4j.CmdLineException;
import org.kohsuke.args4j.CmdLineParser;
import org.kohsuke.args4j.Option;

import bdv.cache.SharedQueue;
import bdv.util.Bdv;
import bdv.util.BdvFunctions;
import bdv.util.BdvOptions;
import bdv.util.BdvStackSource;
import bdv.util.RandomAccessibleIntervalMipmapSource;
import bdv.util.volatiles.VolatileViews;
import bdv.viewer.DisplayMode;
import mpicbg.spim.data.sequence.FinalVoxelDimensions;
import net.imglib2.FinalInterval;
import net.imglib2.RandomAccess;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.position.FunctionRandomAccessible;
import net.imglib2.realtransform.AffineTransform3D;
import net.imglib2.type.numeric.ARGBType;
import net.imglib2.type.numeric.NumericType;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.type.numeric.real.FloatType;
import net.imglib2.type.volatiles.VolatileFloatType;
import net.imglib2.type.volatiles.VolatileUnsignedByteType;
import net.imglib2.view.Views;

/**
 * Shows surfaces on top of the volume they were fitted to in BigDataViewer, without flattening anything. The
 * surface normal is z.
 * <p>
 * As a program, it shows a multi-resolution volume and any number of height fields in the coordinates of the
 * full resolution volume, e.g.
 * <pre>
 * --n5Path /data/export.n5 --rawGroup /render/slab/pixel
 * --surfaceN5Path /data/cost-heightfield --surface /heightfield_a/s1/max --surface /heightfield_b/s1/max
 * </pre>
 * The volume and the height fields are loaded in the background. Shift + the number of a source switches it on and off; the first
 * source is the volume, the height fields follow in the order given.
 */
public class SurfaceViewer {

	private static final int[] COLORS = {0xff00ff, 0x00ffff, 0xffff00, 0x00ff00, 0xff8000};

	@Option(name = "--n5Path", required = true, usage = "N5 path of the volume, e.g. /data/export.n5")
	private String n5Path;

	@Option(name = "--rawGroup", required = true, usage = "N5 group of the volume with the scale levels s0, s1, ..., e.g. /render/slab/pixel")
	private String rawGroup;

	@Option(name = "--surfaceN5Path", usage = "N5 path of the height fields, default: the path of the volume")
	private String surfaceN5Path;

	@Option(name = "--surface", required = true, usage = "N5 dataset of a height field, e.g. /heightfield/s1/max, can be given more than once")
	private List<String> surfaces = new ArrayList<>();

	/**
	 * Shows a volume with values from 0 to 255.
	 *
	 * @param bdv the viewer to add the volume to, null opens a new one
	 * @param transform from the pixels of the volume to the coordinates of the viewer
	 * @param active whether the source is switched on at the start
	 */
	public static <T extends NumericType<T>> BdvStackSource<T> show(
			final Bdv bdv,
			final RandomAccessibleInterval<T> img,
			final String name,
			final AffineTransform3D transform,
			final boolean active) {

		final BdvOptions bdvOptions = Bdv.options().sourceTransform(transform);
		final BdvStackSource<T> source = BdvFunctions.show(img, name, bdv == null ? bdvOptions : bdvOptions.addTo(bdv));
		source.setDisplayRange(0, 255);
		source.setActive(active);
		return source;
	}

	/**
	 * Shows a surface as the voxel of each column that it goes through.
	 *
	 * @param bdv the viewer to add the surface to
	 * @param surface the height field, its values are read when they are shown
	 * @param depth number of layers of the volume that the height field belongs to
	 * @param transform from the pixels of the height field and its heights to the coordinates of the viewer
	 */
	public static BdvStackSource<UnsignedByteType> showSurface(
			final Bdv bdv,
			final RandomAccessibleInterval<FloatType> surface,
			final long depth,
			final String name,
			final AffineTransform3D transform,
			final int color) {

		final BdvStackSource<UnsignedByteType> source = show(bdv, surfaceVoxels(surface, depth), name, transform, true);
		source.setColor(new ARGBType(color));
		return source;
	}

	/**
	 * @return a volume with the lateral interval of the surface and the given depth that is 255 in the voxel of
	 * each column that the surface goes through and 0 everywhere else
	 */
	static RandomAccessibleInterval<UnsignedByteType> surfaceVoxels(
			final RandomAccessibleInterval<FloatType> surface,
			final long depth) {

		return Views.interval(
				new FunctionRandomAccessible<>(
						3,
						// one access per thread, because the viewer reads from many threads
						() -> {
							final RandomAccess<FloatType> height = surface.randomAccess();
							return (position, value) -> {
								height.setPosition(position.getLongPosition(0), 0);
								height.setPosition(position.getLongPosition(1), 1);
								value.set(Math.round(height.get().get()) == position.getLongPosition(2) ? 255 : 0);
							};
						},
						UnsignedByteType::new),
				new FinalInterval(
						new long[] {surface.min(0), surface.min(1), 0},
						new long[] {surface.max(0), surface.max(1), depth - 1}));
	}

	/**
	 * @return the same as {@link #surfaceVoxels} for a surface that is loaded in the background: the voxels of
	 * a column are invalid as long as its height is
	 */
	static RandomAccessibleInterval<VolatileUnsignedByteType> volatileSurfaceVoxels(
			final RandomAccessibleInterval<VolatileFloatType> surface,
			final long depth) {

		return Views.interval(
				new FunctionRandomAccessible<>(
						3,
						() -> {
							final RandomAccess<VolatileFloatType> height = surface.randomAccess();
							return (position, value) -> {
								height.setPosition(position.getLongPosition(0), 0);
								height.setPosition(position.getLongPosition(1), 1);
								final VolatileFloatType h = height.get();
								value.setValid(h.isValid());
								value.get().set(h.isValid() && Math.round(h.get().get()) == position.getLongPosition(2) ? 255 : 0);
							};
						},
						VolatileUnsignedByteType::new),
				new FinalInterval(
						new long[] {surface.min(0), surface.min(1), 0},
						new long[] {surface.max(0), surface.max(1), depth - 1}));
	}

	/**
	 * @return the transformation from the pixels of a scale level to those of the full resolution, where the
	 * first pixel of the scale level covers the first factor pixels of the full resolution
	 */
	static AffineTransform3D scaleTransform(final double[] factors) {

		final AffineTransform3D transform = new AffineTransform3D();
		transform.set(
				factors[0], 0, 0, 0.5 * (factors[0] - 1),
				0, factors[1], 0, 0.5 * (factors[1] - 1),
				0, 0, factors[2], 0.5 * (factors[2] - 1));
		return transform;
	}

	private static double[] factors(final N5Reader n5, final String group) {

		final double[] factors = n5.getAttribute(group, "downsamplingFactors", double[].class);
		return factors == null ? new double[] {1, 1, 1} : factors;
	}

	@SuppressWarnings("unchecked")
	private void run() {

		final N5Reader n5 = N5Util.createN5Reader(n5Path);
		int numScales = 0;
		while (n5.datasetExists(rawGroup + "/s" + numScales))
			++numScales;
		if (numScales == 0)
			throw new IllegalArgumentException(n5Path + rawGroup + " has no scale level s0");

		final RandomAccessibleInterval<UnsignedByteType>[] mipmaps = new RandomAccessibleInterval[numScales];
		final double[][] scales = new double[numScales][];
		for (int s = 0; s < numScales; ++s) {
			mipmaps[s] = N5Utils.openVolatile(n5, rawGroup + "/s" + s);
			scales[s] = factors(n5, rawGroup + "/s" + s);
		}

		final int numThreads = Math.max(1, Runtime.getRuntime().availableProcessors() - 2);
		final SharedQueue queue = new SharedQueue(numThreads);
		final BdvStackSource<?> bdv = BdvFunctions.show(
				new RandomAccessibleIntervalMipmapSource<>(
						mipmaps, new UnsignedByteType(), scales, new FinalVoxelDimensions("px", 1, 1, 1), rawGroup)
						.asVolatile(new VolatileUnsignedByteType(), queue),
				Bdv.options().numRenderingThreads(numThreads));
		bdv.setDisplayRange(0, 255);

		final N5Reader surfaceN5 = surfaceN5Path == null ? n5 : N5Util.createN5Reader(surfaceN5Path);
		for (int i = 0; i < surfaces.size(); ++i) {
			final String dataset = surfaces.get(i);
			// the scale level of a height field is its group, e.g. /heightfield/s1 of /heightfield/s1/max
			final double[] factors = factors(surfaceN5, dataset.substring(0, Math.max(0, dataset.lastIndexOf('/'))));
			final RandomAccessibleInterval<VolatileFloatType> heights =
					VolatileViews.wrapAsVolatile(N5Utils.<FloatType>openVolatile(surfaceN5, dataset), queue);
			show(
					bdv,
					volatileSurfaceVoxels(heights, (long)Math.ceil(mipmaps[0].dimension(2) / factors[2])),
					dataset,
					scaleTransform(factors),
					true)
					.setColor(new ARGBType(COLORS[i % COLORS.length]));
		}
		bdv.getBdvHandle().getViewerPanel().state().setDisplayMode(DisplayMode.FUSED);
	}

	public static void main(final String... args) {

		final SurfaceViewer viewer = new SurfaceViewer();
		final CmdLineParser parser = new CmdLineParser(viewer);
		try {
			parser.parseArgument(args);
		} catch (final CmdLineException e) {
			System.err.println(e.getMessage());
			parser.printUsage(System.err);
			return;
		}
		viewer.run();
	}
}
