package org.janelia.saalfeldlab.hotknife.surface;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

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
 * Computes the cost of a raw volume with a {@link CostFunction} and downsamples it into a scale pyramid.
 *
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

		final String costDataset = costGroup + "/s" + firstScale;
		final int[] blockSize;
		final List<long[]> grid = new ArrayList<>();

		try (final N5Reader n5 = N5Util.createN5Reader(n5Path); final N5Writer n5w = N5Util.createN5Writer(costN5Path)) {

			blockSize = n5.getAttribute(rawDataset, "blockSize", int[].class);
			final long[] size = n5.getAttribute(rawDataset, "dimensions", long[].class);
			final long[] costSize = new long[] {size[0] / steps[0][0], size[1] / steps[0][1], size[2] / steps[0][2]};

			System.out.println("Computing cost on: " + n5Path + " " + rawDataset + " " + Util.printCoordinates(size));
			System.out.println("Cost output: " + costN5Path + " " + costDataset + " " + Util.printCoordinates(costSize));

			n5w.createDataset(costDataset, costSize, blockSize, DataType.UINT8, new GzipCompression());
			n5w.setAttribute(costDataset, "downsamplingFactors", steps[0]);

			final int[] lateral = lateralAxes(normalAxis);
			for (long a = 0; a * blockSize[lateral[0]] < costSize[lateral[0]]; ++a)
				for (long b = 0; b * blockSize[lateral[1]] < costSize[lateral[1]]; ++b)
					grid.add(new long[] {a, b});
		}

		System.out.println("Processing " + grid.size() + " tiles.");

		sc.parallelize(grid).foreach(gridCoord ->
				computeTile(costFunction, n5Path, rawDataset, maskDataset, normalAxis, costN5Path, costDataset, steps[0], gridCoord));

		final N5PathSupplier n5PathSupplier = new N5PathSupplier(costN5Path);
		for (int i = 1; i < steps.length; i++)
			N5DownsamplerSpark.downsample(
					sc,
					n5PathSupplier,
					costGroup + "/s" + (firstScale + i - 1),
					costGroup + "/s" + (firstScale + i),
					steps[i],
					blockSize);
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
