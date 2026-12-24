package org.janelia.saalfeldlab.hotknife.surface;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.apache.spark.api.java.JavaSparkContext;
import org.janelia.saalfeldlab.hotknife.util.N5PathSupplier;
import org.janelia.saalfeldlab.hotknife.util.N5RetryUtil;
import org.janelia.saalfeldlab.hotknife.util.N5Util;
import org.janelia.saalfeldlab.n5.DataType;
import org.janelia.saalfeldlab.n5.DatasetAttributes;
import org.janelia.saalfeldlab.n5.GzipCompression;
import org.janelia.saalfeldlab.n5.N5Reader;
import org.janelia.saalfeldlab.n5.N5Writer;
import org.janelia.saalfeldlab.n5.imglib2.N5Utils;
import org.janelia.saalfeldlab.n5.spark.downsample.N5DownsamplerSpark;
import org.janelia.saalfeldlab.n5.zarr.ZarrKeyValueReader;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import net.imglib2.RandomAccessibleInterval;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.util.Intervals;
import net.imglib2.util.Util;
import net.imglib2.util.ValuePair;
import net.imglib2.view.Views;

/**
 * Computes the cost of a raw volume with a {@link CostFunction} as a scale pyramid.
 * <p>
 * The first scale is computed from the downsampled raw data (and mask) with the same downsampling factors if they
 * exist next to the raw dataset, see {@link #findScale}. Otherwise, it is computed from the raw data that the cost
 * function subsamples. Each other scale is the downsampled previous scale.
 * <p>
 * The raw data (and mask) can be in an N5 or, if the path ends with .zarr, in a zarr container. The cost is N5.
 * <p>
 * The cost has the axis order and, unless specified, the block size of the raw data. It is computed in tiles that cover one block of
 * the cost in the two lateral dimensions and everything along the surface normal.
 */
public class CostPyramid {

	/**
	 * @param costFunction what to compute
	 * @param n5Path container of the raw data
	 * @param rawDataset uint8 raw data
	 * @param maskN5Path container of the mask, ignored if there is none
	 * @param maskDataset uint8 mask of the raw data (0 = no data), null if there is none
	 * @param normalAxis dimension of the raw data along which the surface is found (1 or 2)
	 * @param costN5Path container of the cost
	 * @param costGroup cost scale i is written to costGroup/s(firstScale + i)
	 * @param firstScale scale index of the first cost dataset
	 * @param steps steps[0] is the subsampling of the first cost scale relative to the raw data, each of the
	 * following is the downsampling relative to the previous cost scale; all in the axis order of the raw data
	 * @param costBlockSize block size of the cost in the axis order of the raw data, null to use that of the raw data
	 *
	 * @throws IOException if something goes wrong with the n5 containers
	 */
	public static void compute(
			final JavaSparkContext sc,
			final CostFunction costFunction,
			final String n5Path,
			final String rawDataset,
			final String maskN5Path,
			final String maskDataset,
			final int normalAxis,
			final String costN5Path,
			final String costGroup,
			final int firstScale,
			final int[][] steps,
			final int[] costBlockSize) throws IOException {

		final int[] blockSize;
		if (costBlockSize != null) {
			blockSize = costBlockSize;
		} else {
			try (final N5Reader n5 = N5Util.createN5OrZarrReader(n5Path)) {
				blockSize = n5.getDatasetAttributes(rawDataset).getBlockSize();
			}
		}
		final N5PathSupplier n5PathSupplier = new N5PathSupplier(costN5Path);

		final String firstDataset = costGroup + "/s" + firstScale;
		final String[] scale = findScale(n5Path, rawDataset, maskN5Path, maskDataset, steps[0]);
		if (scale != null) {
			System.out.println("Computing " + firstDataset + " from " + scale[0]);
			computeScale(
					sc, costFunction, n5Path, scale[0], maskN5Path, scale[1], normalAxis, costN5Path, firstDataset,
					new int[] {1, 1, 1}, steps[0], costBlockSize);
		} else {
			System.out.println("No raw data with the downsampling factors " + Arrays.toString(steps[0]) +
					", computing " + firstDataset + " from every " + Arrays.toString(steps[0]) + " voxel of " + rawDataset);
			computeScale(
					sc, costFunction, n5Path, rawDataset, maskN5Path, maskDataset, normalAxis, costN5Path, firstDataset,
					steps[0], steps[0], costBlockSize);
		}

		for (int i = 1; i < steps.length; ++i)
			N5DownsamplerSpark.downsample(
					sc, n5PathSupplier, costGroup + "/s" + (firstScale + i - 1), costGroup + "/s" + (firstScale + i), steps[i], blockSize);
	}

	/**
	 * Finds the downsampled versions of a raw dataset and its mask among the datasets of their groups, by the
	 * attribute "downsamplingFactors" or, for zarr, the OME-Zarr "multiscales" of the group. A dataset without
	 * either is not downsampled.
	 *
	 * @param maskN5Path container of the mask, ignored if there is none
	 * @param maskDataset null if there is no mask
	 * @param factors downsampling factors relative to rawDataset
	 * @return the datasets of the raw data and the mask (null if there is none) with these factors, or null if
	 * one of them does not exist
	 */
	public static String[] findScale(
			final String n5Path,
			final String rawDataset,
			final String maskN5Path,
			final String maskDataset,
			final int[] factors) {

		try (final N5Reader n5 = N5Util.createN5OrZarrReader(n5Path)) {
			final String raw = findScale(n5, rawDataset, factors);
			if (raw == null || maskDataset == null)
				return raw == null ? null : new String[] {raw, null};
			try (final N5Reader n5Mask = N5Util.createN5OrZarrReader(maskN5Path)) {
				final String mask = findScale(n5Mask, maskDataset, factors);
				return mask == null ? null : new String[] {raw, mask};
			}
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
					Arrays.equals(target, storedDownsamplingFactors(n5, candidate)))
				return candidate;
		}
		return null;
	}

	private static double[] downsamplingFactors(final N5Reader n5, final String dataset) {

		final double[] factors = storedDownsamplingFactors(n5, dataset);
		return factors == null ? new double[] {1, 1, 1} : factors;
	}

	/** @return null if the container does not say how the dataset is downsampled */
	private static double[] storedDownsamplingFactors(final N5Reader n5, final String dataset) {

		final double[] factors = n5.getAttribute(dataset, "downsamplingFactors", double[].class);
		return factors == null && n5 instanceof ZarrKeyValueReader ? omeZarrDownsamplingFactors(n5, dataset) : factors;
	}

	/**
	 * @return the scale of the dataset relative to the first dataset of the OME-Zarr multiscales of its group, in
	 * the (reversed) axis order that N5 uses for zarr arrays, or null if it is not listed there
	 */
	private static double[] omeZarrDownsamplingFactors(final N5Reader n5, final String dataset) {

		final int slash = dataset.lastIndexOf('/');
		final String group = dataset.substring(0, Math.max(0, slash));
		final String name = dataset.substring(slash + 1);

		final JsonArray multiscales = n5.getAttribute(group, "multiscales", JsonArray.class);
		if (multiscales == null || multiscales.size() == 0)
			return null;

		final JsonArray datasets = multiscales.get(0).getAsJsonObject().getAsJsonArray("datasets");
		final double[] fullScale = omeZarrScale(datasets.get(0).getAsJsonObject());
		for (final JsonElement element : datasets) {
			if (!name.equals(element.getAsJsonObject().get("path").getAsString()))
				continue;
			final double[] scale = omeZarrScale(element.getAsJsonObject());
			if (fullScale == null || scale == null)
				return null;
			final double[] factors = new double[scale.length];
			for (int d = 0; d < scale.length; ++d)
				factors[d] = scale[scale.length - 1 - d] / fullScale[scale.length - 1 - d];
			return factors;
		}
		return null;
	}

	private static double[] omeZarrScale(final JsonObject dataset) {

		for (final JsonElement transformation : dataset.getAsJsonArray("coordinateTransformations")) {
			final JsonArray values = transformation.getAsJsonObject().getAsJsonArray("scale");
			if (values != null) {
				final double[] scale = new double[values.size()];
				for (int d = 0; d < scale.length; ++d)
					scale[d] = values.get(d).getAsDouble();
				return scale;
			}
		}
		return null;
	}

	/**
	 * @param steps subsampling of the cost relative to rawDataset
	 * @param factors downsampling factors of the cost
	 * @param costBlockSize block size of the cost, null to use that of the raw data
	 */
	private static void computeScale(
			final JavaSparkContext sc,
			final CostFunction costFunction,
			final String n5Path,
			final String rawDataset,
			final String maskN5Path,
			final String maskDataset,
			final int normalAxis,
			final String costN5Path,
			final String costDataset,
			final int[] steps,
			final int[] factors,
			final int[] costBlockSize) throws IOException {

		final List<long[]> grid = new ArrayList<>();

		try (final N5Reader n5 = N5Util.createN5OrZarrReader(n5Path); final N5Writer n5w = N5Util.createN5Writer(costN5Path)) {

			final DatasetAttributes rawAttributes = n5.getDatasetAttributes(rawDataset);
			final int[] blockSize = costBlockSize == null ? rawAttributes.getBlockSize() : costBlockSize;
			final long[] size = rawAttributes.getDimensions();
			final long[] costSize = new long[] {size[0] / steps[0], size[1] / steps[1], size[2] / steps[2]};

			System.out.println("Computing cost on: " + n5Path + " " + rawDataset + " " + Util.printCoordinates(size));
			System.out.println("Cost output: " + costN5Path + " " + costDataset + " " + Util.printCoordinates(costSize));

			N5RetryUtil.executeMetadataWriteWithRetry(() -> {
				n5w.createDataset(costDataset, costSize, blockSize, DataType.UINT8, new GzipCompression());
				n5w.setAttribute(costDataset, "downsamplingFactors", factors);
			}, "create " + costDataset);

			final int[] lateral = lateralAxes(normalAxis);
			for (long a = 0; a * blockSize[lateral[0]] < costSize[lateral[0]]; ++a)
				for (long b = 0; b * blockSize[lateral[1]] < costSize[lateral[1]]; ++b)
					grid.add(new long[] {a, b});
		}

		System.out.println("Processing " + grid.size() + " tiles of " + costDataset + ".");

		sc.parallelize(grid).foreach(gridCoord ->
				computeTile(costFunction, n5Path, rawDataset, maskN5Path, maskDataset, normalAxis, costN5Path, costDataset, steps, gridCoord));
	}

	/**
	 * @param steps subsampling of the cost relative to the raw data, in the axis order of the raw data
	 * @param blockSize block size of the cost, in the axis order of the raw data
	 * @param gridCoord position of the tile in the grid of cost blocks, in the two lateral dimensions
	 *
	 * @return the raw data (A) and the mask (B, null if there is none) of one tile as a {@link CostFunction}
	 * expects them, i.e. with the surface normal as dimension 2. Zero outside the volume.
	 */
	public static ValuePair<RandomAccessibleInterval<UnsignedByteType>, RandomAccessibleInterval<UnsignedByteType>> openTile(
			final String n5Path,
			final String rawDataset,
			final String maskN5Path,
			final String maskDataset,
			final int normalAxis,
			final int[] steps,
			final int[] blockSize,
			final long[] gridCoord) {

		final N5Reader n5 = N5Util.createN5OrZarrReader(n5Path);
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
			final RandomAccessibleInterval<UnsignedByteType> fullMask = N5Utils.open(N5Util.createN5OrZarrReader(maskN5Path), maskDataset);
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
			final String maskN5Path,
			final String maskDataset,
			final int normalAxis,
			final String costN5Path,
			final String costDataset,
			final int[] steps,
			final long[] gridCoord) {

		System.out.println("Processing tile " + gridCoord[0] + ", " + gridCoord[1]);

		final N5Writer n5w = N5Util.createN5Writer(costN5Path);
		final int[] blockSize = n5w.getDatasetAttributes(costDataset).getBlockSize();

		final ValuePair<RandomAccessibleInterval<UnsignedByteType>, RandomAccessibleInterval<UnsignedByteType>> tile =
				openTile(n5Path, rawDataset, maskN5Path, maskDataset, normalAxis, steps, blockSize, gridCoord);

		// back to the axis order of the raw data
		final RandomAccessibleInterval<UnsignedByteType> cost = normalLast(
				costFunction.compute(
						tile.getA(),
						tile.getB(),
						normalAxis == 2 ? steps : new int[] {steps[0], steps[2], steps[1]}),
				normalAxis);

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
