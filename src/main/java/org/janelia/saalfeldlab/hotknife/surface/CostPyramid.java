package org.janelia.saalfeldlab.hotknife.surface;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.apache.spark.api.java.JavaSparkContext;
import org.janelia.saalfeldlab.hotknife.util.N5PathSupplier;
import org.janelia.saalfeldlab.hotknife.util.N5Util;
import org.janelia.saalfeldlab.n5.DataType;
import org.janelia.saalfeldlab.n5.GzipCompression;
import org.janelia.saalfeldlab.n5.N5Reader;
import org.janelia.saalfeldlab.n5.N5Writer;
import org.janelia.saalfeldlab.n5.imglib2.N5Utils;
import org.janelia.saalfeldlab.n5.spark.downsample.N5DownsamplerSpark;

import net.imglib2.RandomAccessibleInterval;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.util.Intervals;
import net.imglib2.util.Util;
import net.imglib2.util.ValuePair;
import net.imglib2.view.Views;

/**
 * Computes the cost of a raw volume with a {@link CostFunction} as a scale pyramid.
 * <p>
 * A scale is computed from the downsampled raw data (and mask) with the same downsampling factors if they exist
 * next to the raw dataset, see {@link #findScale}. Otherwise, the first scale is computed from the raw data that
 * the cost function subsamples, and each other scale is the downsampled previous scale. Scales that do not depend
 * on each other are computed at the same time.
 * <p>
 * The cost has the axis order and the block size of the raw data. It is computed in tiles that cover one block of
 * the cost in the two lateral dimensions and everything along the surface normal.
 */
public class CostPyramid {

	/**
	 * @param costFunction what to compute
	 * @param n5Path container of the raw data and the mask
	 * @param rawDataset uint8 raw data
	 * @param maskDataset uint8 mask of the raw data (0 = no data), null if there is none
	 * @param normalAxis dimension of the raw data along which the surface is found (1 or 2)
	 * @param costN5Path container of the cost
	 * @param costGroup cost scale i is written to costGroup/s(firstScale + i)
	 * @param firstScale scale index of the first cost dataset
	 * @param steps steps[0] is the subsampling of the first cost scale relative to the raw data, each of the
	 * following is the downsampling relative to the previous cost scale; all in the axis order of the raw data
	 *
	 * @throws IOException if something goes wrong with the n5 containers
	 */
	public static void compute(
			final JavaSparkContext sc,
			final CostFunction costFunction,
			final String n5Path,
			final String rawDataset,
			final String maskDataset,
			final int normalAxis,
			final String costN5Path,
			final String costGroup,
			final int firstScale,
			final int[][] steps) throws IOException {

		final int[] blockSize;
		try (final N5Reader n5 = N5Util.createN5Reader(n5Path)) {
			blockSize = n5.getAttribute(rawDataset, "blockSize", int[].class);
		}
		final N5PathSupplier n5PathSupplier = new N5PathSupplier(costN5Path);

		// one job after the other for scales that depend on the previous one, everything else at the same time
		// ponytail: a failed scale is reported when all other scales are done, cancel their jobs if that is too late
		final ExecutorService threads = Executors.newCachedThreadPool();
		final List<CompletableFuture<Void>> scales = new ArrayList<>();
		final int[] factors = {1, 1, 1};
		for (int i = 0; i < steps.length; ++i) {
			for (int d = 0; d < 3; ++d)
				factors[d] *= steps[i][d];

			final String costDataset = costGroup + "/s" + (firstScale + i);
			final String[] scale = findScale(n5Path, rawDataset, maskDataset, factors);
			final int[] scaleFactors = factors.clone();
			final int[] scaleSteps = steps[i];

			if (scale != null) {
				System.out.println("Computing " + costDataset + " from " + scale[0]);
				scales.add(CompletableFuture.runAsync(
						() -> computeScale(
								sc, costFunction, n5Path, scale[0], scale[1], normalAxis, costN5Path, costDataset,
								new int[] {1, 1, 1}, scaleFactors),
						threads));
			} else if (i == 0) {
				System.out.println("No raw data with the downsampling factors " + Arrays.toString(factors) +
						", computing " + costDataset + " from every " + Arrays.toString(scaleSteps) + " voxel of " + rawDataset);
				scales.add(CompletableFuture.runAsync(
						() -> computeScale(
								sc, costFunction, n5Path, rawDataset, maskDataset, normalAxis, costN5Path, costDataset,
								scaleSteps, scaleFactors),
						threads));
			} else {
				final String previous = costGroup + "/s" + (firstScale + i - 1);
				System.out.println("No raw data with the downsampling factors " + Arrays.toString(factors) +
						", downsampling " + previous + " to " + costDataset);
				scales.add(scales.get(i - 1).thenRunAsync(
						() -> {
							try {
								N5DownsamplerSpark.downsample(sc, n5PathSupplier, previous, costDataset, scaleSteps, blockSize);
							} catch (final IOException e) {
								throw new UncheckedIOException(e);
							}
						},
						threads));
			}
		}

		try {
			CompletableFuture.allOf(scales.toArray(new CompletableFuture[0])).join();
		} catch (final CompletionException e) {
			if (e.getCause() instanceof UncheckedIOException)
				throw ((UncheckedIOException)e.getCause()).getCause();
			throw e.getCause() instanceof RuntimeException ? (RuntimeException)e.getCause() : e;
		} finally {
			threads.shutdown();
		}
	}

	/**
	 * Finds the downsampled versions of a raw dataset and its mask among the datasets of their groups, by the
	 * attribute "downsamplingFactors". A dataset without the attribute is not downsampled.
	 *
	 * @param maskDataset null if there is no mask
	 * @param factors downsampling factors relative to rawDataset
	 * @return the datasets of the raw data and the mask (null if there is none) with these factors, or null if
	 * one of them does not exist
	 */
	public static String[] findScale(
			final String n5Path,
			final String rawDataset,
			final String maskDataset,
			final int[] factors) {

		try (final N5Reader n5 = N5Util.createN5Reader(n5Path)) {
			final String raw = findScale(n5, rawDataset, factors);
			final String mask = maskDataset == null ? null : findScale(n5, maskDataset, factors);
			return raw == null || (maskDataset != null && mask == null) ? null : new String[] {raw, mask};
		}
	}

	private static String findScale(final N5Reader n5, final String dataset, final int[] factors) {

		final double[] target = downsamplingFactors(n5, dataset);
		for (int d = 0; d < 3; ++d)
			target[d] *= factors[d];

		if (Arrays.equals(target, downsamplingFactors(n5, dataset)))
			return dataset;

		final String group = dataset.substring(0, Math.max(0, dataset.lastIndexOf('/')));
		for (final String name : n5.list(group)) {
			final String candidate = group + "/" + name;
			if (n5.datasetExists(candidate) &&
					n5.getAttribute(candidate, "downsamplingFactors", double[].class) != null &&
					Arrays.equals(target, downsamplingFactors(n5, candidate)))
				return candidate;
		}
		return null;
	}

	private static double[] downsamplingFactors(final N5Reader n5, final String dataset) {

		final double[] factors = n5.getAttribute(dataset, "downsamplingFactors", double[].class);
		return factors == null ? new double[] {1, 1, 1} : factors;
	}

	/**
	 * @param steps subsampling of the cost relative to rawDataset
	 * @param factors downsampling factors of the cost
	 */
	private static void computeScale(
			final JavaSparkContext sc,
			final CostFunction costFunction,
			final String n5Path,
			final String rawDataset,
			final String maskDataset,
			final int normalAxis,
			final String costN5Path,
			final String costDataset,
			final int[] steps,
			final int[] factors) {

		final List<long[]> grid = new ArrayList<>();

		try (final N5Reader n5 = N5Util.createN5Reader(n5Path); final N5Writer n5w = N5Util.createN5Writer(costN5Path)) {

			final int[] blockSize = n5.getAttribute(rawDataset, "blockSize", int[].class);
			final long[] size = n5.getAttribute(rawDataset, "dimensions", long[].class);
			final long[] costSize = new long[] {size[0] / steps[0], size[1] / steps[1], size[2] / steps[2]};

			System.out.println("Computing cost on: " + n5Path + " " + rawDataset + " " + Util.printCoordinates(size));
			System.out.println("Cost output: " + costN5Path + " " + costDataset + " " + Util.printCoordinates(costSize));

			n5w.createDataset(costDataset, costSize, blockSize, DataType.UINT8, new GzipCompression());
			n5w.setAttribute(costDataset, "downsamplingFactors", factors);

			final int[] lateral = lateralAxes(normalAxis);
			for (long a = 0; a * blockSize[lateral[0]] < costSize[lateral[0]]; ++a)
				for (long b = 0; b * blockSize[lateral[1]] < costSize[lateral[1]]; ++b)
					grid.add(new long[] {a, b});
		}

		System.out.println("Processing " + grid.size() + " tiles of " + costDataset + ".");

		sc.parallelize(grid).foreach(gridCoord ->
				computeTile(costFunction, n5Path, rawDataset, maskDataset, normalAxis, costN5Path, costDataset, steps, gridCoord));
	}

	/**
	 * @param steps subsampling of the cost relative to the raw data, in the axis order of the raw data
	 * @param gridCoord position of the tile in the grid of cost blocks, in the two lateral dimensions
	 *
	 * @return the raw data (A) and the mask (B, null if there is none) of one tile as a {@link CostFunction}
	 * expects them, i.e. with the surface normal as dimension 2. Zero outside of the volume.
	 */
	public static ValuePair<RandomAccessibleInterval<UnsignedByteType>, RandomAccessibleInterval<UnsignedByteType>> openTile(
			final String n5Path,
			final String rawDataset,
			final String maskDataset,
			final int normalAxis,
			final int[] steps,
			final long[] gridCoord) {

		final N5Reader n5 = N5Util.createN5Reader(n5Path);
		final int[] blockSize = n5.getAttribute(rawDataset, "blockSize", int[].class);
		final RandomAccessibleInterval<UnsignedByteType> raw = N5Utils.open(n5, rawDataset);

		final long[] min = new long[3];
		final long[] max = raw.maxAsLongArray();
		final int[] lateral = lateralAxes(normalAxis);
		for (int i = 0; i < 2; ++i) {
			final int d = lateral[i];
			min[d] = gridCoord[i] * steps[d] * blockSize[d];
			max[d] = (gridCoord[i] + 1) * steps[d] * blockSize[d] - 1;
		}

		RandomAccessibleInterval<UnsignedByteType> mask = null;
		if (maskDataset != null) {
			final RandomAccessibleInterval<UnsignedByteType> fullMask = N5Utils.open(n5, maskDataset);
			if (!Intervals.equals(raw, fullMask))
				throw new IllegalArgumentException(
						"raw interval [" + Util.printInterval(raw) + "] and mask interval [" + Util.printInterval(fullMask) + "] are not the same");
			mask = normalLast(Views.interval(Views.extendZero(fullMask), min, max), normalAxis);
		}

		return new ValuePair<>(normalLast(Views.interval(Views.extendZero(raw), min, max), normalAxis), mask);
	}

	private static void computeTile(
			final CostFunction costFunction,
			final String n5Path,
			final String rawDataset,
			final String maskDataset,
			final int normalAxis,
			final String costN5Path,
			final String costDataset,
			final int[] steps,
			final long[] gridCoord) {

		System.out.println("Processing tile " + gridCoord[0] + ", " + gridCoord[1]);

		final ValuePair<RandomAccessibleInterval<UnsignedByteType>, RandomAccessibleInterval<UnsignedByteType>> tile =
				openTile(n5Path, rawDataset, maskDataset, normalAxis, steps, gridCoord);

		// back to the axis order of the raw data
		final RandomAccessibleInterval<UnsignedByteType> cost = normalLast(
				costFunction.compute(
						tile.getA(),
						tile.getB(),
						normalAxis == 2 ? steps : new int[] {steps[0], steps[2], steps[1]}),
				normalAxis);

		final N5Writer n5w = N5Util.createN5Writer(costN5Path);
		final int[] blockSize = n5w.getDatasetAttributes(costDataset).getBlockSize();

		// the tile is one block in the lateral dimensions and a column of blocks along the surface normal
		final int[] lateral = lateralAxes(normalAxis);
		final long[] gridOffset = new long[3];
		gridOffset[lateral[0]] = gridCoord[0];
		gridOffset[lateral[1]] = gridCoord[1];
		final long[] min = new long[3];
		final long[] max = cost.maxAsLongArray();
		for (int i = 0; (long)i * blockSize[normalAxis] < cost.dimension(normalAxis); ++i) {
			gridOffset[normalAxis] = i;
			min[normalAxis] = (long)i * blockSize[normalAxis];
			max[normalAxis] = min[normalAxis] + blockSize[normalAxis] - 1;
			N5Utils.saveBlock(Views.interval(Views.extendZero(cost), min, max), n5w, costDataset, gridOffset);
		}
	}

	private static int[] lateralAxes(final int normalAxis) {
		return new int[] {0, 3 - normalAxis};
	}

	/** Moves the surface normal to dimension 2, or back (swapping two axes is its own inverse). */
	private static RandomAccessibleInterval<UnsignedByteType> normalLast(
			final RandomAccessibleInterval<UnsignedByteType> img,
			final int normalAxis) {

		return normalAxis == 2 ? img : Views.permute(img, normalAxis, 2);
	}
}
