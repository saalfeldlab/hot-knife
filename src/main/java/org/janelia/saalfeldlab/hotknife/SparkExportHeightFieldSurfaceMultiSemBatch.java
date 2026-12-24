package org.janelia.saalfeldlab.hotknife;

import java.io.IOException;
import java.io.Serializable;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.spark.SparkConf;
import org.apache.spark.api.java.JavaSparkContext;
import org.janelia.saalfeldlab.hotknife.util.N5Util;
import org.janelia.saalfeldlab.hotknife.util.NeuroglancerAttributes;
import org.janelia.saalfeldlab.hotknife.util.RawStack;
import org.janelia.saalfeldlab.hotknife.util.Util;
import org.janelia.saalfeldlab.n5.ByteArrayDataBlock;
import org.janelia.saalfeldlab.n5.DataBlock;
import org.janelia.saalfeldlab.n5.DataType;
import org.janelia.saalfeldlab.n5.DatasetAttributes;
import org.janelia.saalfeldlab.n5.GzipCompression;
import org.janelia.saalfeldlab.n5.N5Reader;
import org.janelia.saalfeldlab.n5.N5Writer;
import org.kohsuke.args4j.CmdLineParser;
import org.kohsuke.args4j.Option;

/**
 * Exports a heightfield as a 3D uint8 "surface" volume that neuroglancer can display, so the surface
 * can be reviewed over the pixel volume it was made from in any XZ or YZ view.
 * <br/>
 * For each x, y column, the heightfield's fractional z is drawn anti-aliased: {@link #SURFACE_VALUE} is split
 * linearly between the two voxels on either side of it (e.g. z 10.25 gives 191 at z 10 and 64 at z 11) and every
 * other voxel is 0 (blocks without any surface voxels are not written).  The heightfield values are z in s0
 * voxels and are converted the same way {@link org.janelia.saalfeldlab.hotknife.util.FlatteningInfo} does:
 * <pre>
 *   s0 z = (value + 0.5) * z factor - 0.5
 * </pre>
 * The surface is written as a single level (s0) with the x and y resolution of the heightfield level
 * (e.g. s1 is 2 x 2 pixel s0 voxels) and full pixel s0 z.  No coarser levels are written.
 * Neuroglancer attributes (resolution and a single scale) are written to the surface group so it lines up
 * with the pixel export.
 * <br/>
 * The surface group is kept outside of the heightfields group (see
 * {@link RawStack#getHeightfieldsSurfaceDataset}) because neuroglancer merges the attributes.json of
 * every parent group into a dataset's attributes.
 */
@SuppressWarnings("FieldMayBeFinal")
public class SparkExportHeightFieldSurfaceMultiSemBatch
        implements Serializable {

    public static final byte SURFACE_VALUE = (byte) 255;

    public static class Options extends AbstractOptions implements Serializable {

        @Option(name = "--n5RootPath",
                required = true,
                usage = "N5 root path for the cost, heightfields, and output, e.g. gs://janelia-spark-test/hess_wafers_60_61_export")
        private String n5RootPath = null;

        @Option(name = "--raw",
                required = true,
                usage = "Raw names for dataset(s), repeat for multiple datasets e.g. --raw w61_s079_r00 --raw w61_s080_r00 ...")
        private List<String> rawNameList = new ArrayList<>();

        @Option(name = "--fieldName",
                usage = "Heightfield to export, min (top surface) or max (bottom surface)")
        private String fieldName = "max";

        @Option(name = "--fieldScale",
                usage = "Heightfield scale level to export (s1 is the level used for flattening)")
        private int fieldScale = 1;

        @Option(name = "--blockSize",
                usage = "Size of output blocks, e.g. 256,256,128")
        private String blockSize = "256,256,128";

        @Option(name = "--pixelResolutionNm",
                usage = "Resolution of the pixel export s0 voxels in nanometers (all axes)")
        private double pixelResolutionNm = 8.0;

        public Options(final String[] args) {
            final CmdLineParser parser = new CmdLineParser(this);
            try {
                parser.parseArgument(args);
                if (! ("min".equals(fieldName) || "max".equals(fieldName))) {
                    throw new IllegalArgumentException("--fieldName must be min or max, not '" + fieldName + "'");
                }
                if (fieldScale < 1) {
                    throw new IllegalArgumentException("--fieldScale must be 1 or higher (heightfields have no s0)");
                }
                parseBlockSize();
                parsedSuccessfully = true;
            } catch (final Exception e) {
                e.printStackTrace(System.err);
                parser.printUsage(System.err);
            }
        }

        public int[] parseBlockSize() {
            final int[] size = new int[3];
            if (! parseCSIntArray(blockSize, size) || Arrays.stream(size).anyMatch(s -> s < 1)) {
                throw new IllegalArgumentException("--blockSize must be three positive integers, not '" + blockSize + "'");
            }
            return size;
        }
    }

    /** Everything needed to build the surface for one stack (validated before any Spark work starts). */
    public static class SurfaceInfo implements Serializable {

        private final String n5RootPath;
        private final String rawStack;
        private final String fieldDataset;
        private final String surfaceGroup;
        private final long[] fieldDimensions;   // x, y of the heightfield level
        private final int[] fieldBlockSize;
        private final double[] fieldFactors;    // x, y, z factors of the heightfield level relative to pixel s0
        private final long depth;               // pixel s0 z
        private final int[] blockSize;

        public SurfaceInfo(final Options options,
                           final String rawStackName)
                throws IOException {

            final RawStack rawStack = new RawStack(rawStackName);
            this.n5RootPath = options.n5RootPath;
            this.rawStack = rawStackName;

            final String fieldGroup = rawStack.getHeightfieldsDataset() + "/s" + options.fieldScale;
            this.fieldDataset = fieldGroup + "/" + options.fieldName;
            this.surfaceGroup = rawStack.getHeightfieldsSurfaceDataset(options.fieldName);
            this.blockSize = options.parseBlockSize();

            try (final N5Reader n5 = N5Util.createN5Reader(n5RootPath)) {

                Util.checkDatasetExistence(n5, fieldDataset, true);
                Util.checkDatasetExistence(n5, surfaceGroup + "/s0", false);

                this.fieldFactors = Util.readRequiredAttribute(n5, fieldGroup, "downsamplingFactors", double[].class);
                if (fieldFactors.length != 3) {
                    throw new IOException(fieldGroup + " downsamplingFactors has " + fieldFactors.length +
                                          " values instead of 3");
                }

                final DatasetAttributes fieldAttributes = n5.getDatasetAttributes(fieldDataset);
                if (fieldAttributes.getDataType() != DataType.FLOAT32 || fieldAttributes.getNumDimensions() != 2) {
                    throw new IOException(fieldDataset + " is " + fieldAttributes.getNumDimensions() + "D " +
                                          fieldAttributes.getDataType() + " instead of 2D float32");
                }
                this.fieldDimensions = fieldAttributes.getDimensions();
                this.fieldBlockSize = fieldAttributes.getBlockSize();

                this.depth = readDepth(n5, rawStack, options.fieldScale);
            }
        }

        /**
         * The depth comes from the cost the heightfield was fit to because the cost has the size of the pixel volume
         * it was computed from, which is not always the ic3d pixel export (e.g. it can be an aligned zarr volume).
         * The ic3d pixel export is only used if the cost no longer exists.
         *
         * @return pixel s0 z size of the volume that the heightfield was made for.
         */
        private long readDepth(final N5Reader n5,
                               final RawStack rawStack,
                               final int fieldScale)
                throws IOException {

            String dataset = rawStack.getCostDataset() + "/s" + fieldScale;
            double[] factors = fieldFactors;
            if (! n5.exists(dataset)) {
                dataset = rawStack.getIC3DPixelDatasetS0();
                Util.checkDatasetExistence(n5, dataset, true);
                factors = new double[] { 1, 1, 1 };
            }

            // x and y can differ by a voxel because of rounding when the pixel export is used
            final long[] dimensions = n5.getDatasetAttributes(dataset).getDimensions();
            for (int d = 0; d < 2; d++) {
                final double expected = dimensions[d] * factors[d] / fieldFactors[d];
                if (Math.abs(expected - fieldDimensions[d]) > 1) {
                    throw new IOException(fieldDataset + " dimensions " + Arrays.toString(fieldDimensions) +
                                          " do not match " + dataset + " dimensions " + Arrays.toString(dimensions) +
                                          ", so they were not made from the same pixel volume");
                }
            }

            logMessage("readDepth: using depth of " + dataset + " for " + fieldDataset);
            return Math.round(dimensions[2] * factors[2]);
        }

        /** @return x, y, z size of the surface volume (heightfield x and y, pixel s0 z). */
        public long[] getSurfaceDimensions() {
            return new long[] { fieldDimensions[0], fieldDimensions[1], depth };
        }

        public String getSurfaceDataset() {
            return surfaceGroup + "/s0";
        }

        @Override
        public String toString() {
            return "{rawStack: " + rawStack + ", fieldDataset: " + fieldDataset + ", surfaceGroup: " + surfaceGroup +
                   ", fieldDimensions: " + Arrays.toString(fieldDimensions) +
                   ", fieldFactors: " + Arrays.toString(fieldFactors) + ", depth: " + depth +
                   ", blockSize: " + Arrays.toString(blockSize) + "}";
        }
    }

    public static void main(final String... args) throws Exception {

        logMessage("main: entry, args=" + Arrays.toString(args));

        final Options options = new Options(args);
        if (! options.parsedSuccessfully) {
            throw new IllegalArgumentException("Options were not parsed successfully");
        }

        // validate everything up front so a bad stack does not fail the batch part way through
        final List<SurfaceInfo> infoList = new ArrayList<>();
        for (final String rawStackName : options.rawNameList) {
            final SurfaceInfo info = new SurfaceInfo(options, rawStackName);
            logMessage("main: validated " + info);
            infoList.add(info);
        }

        final SparkConf conf = new SparkConf().setAppName("SparkExportHeightFieldSurfaceMultiSemBatch");
        try (final JavaSparkContext sparkContext = new JavaSparkContext(conf)) {

            sparkContext.setLogLevel("ERROR");

            for (int i = 0; i < infoList.size(); i++) {
                final long start = System.currentTimeMillis();
                final SurfaceInfo info = infoList.get(i);

                exportSurface(sparkContext, info, options.pixelResolutionNm);

                logMessage("main: completed " + info.surfaceGroup + " (dataset " + (i + 1) + " of " + infoList.size() +
                           ") in " + ((System.currentTimeMillis() - start) / 60000) + " minutes");
            }
        }
    }

    public static void exportSurface(final JavaSparkContext sparkContext,
                                     final SurfaceInfo info,
                                     final double pixelResolutionNm)
            throws IOException {

        final String dataset = info.getSurfaceDataset();
        final long[] dimensions = info.getSurfaceDimensions();

        try (final N5Writer n5 = N5Util.createN5Writer(info.n5RootPath)) {
            n5.createDataset(dataset, dimensions, info.blockSize, DataType.UINT8, new GzipCompression());
            // for reference only, neuroglancer uses the resolution and scales attributes of the surface group
            n5.setAttribute(dataset, "downsamplingFactors", info.fieldFactors);
        }

        // Group the x, y block columns by the heightfield block that holds their first x, y, and make each group
        // one Spark task.  Each task then reads its heightfield block once.  Splitting the columns in row order
        // instead makes each task read a whole strip of heightfield blocks for one row of columns, so a large
        // heightfield block (e.g. 4096 x 4096, 64 MB) is read and decompressed by many tasks.
        final Map<String, List<long[]>> columnsByFieldBlock = new LinkedHashMap<>();
        long columnCount = 0;
        for (long y = 0; y < dimensions[1]; y += info.blockSize[1]) {
            for (long x = 0; x < dimensions[0]; x += info.blockSize[0]) {
                final String fieldBlockKey = (y / info.fieldBlockSize[1]) + "," + (x / info.fieldBlockSize[0]);
                columnsByFieldBlock.computeIfAbsent(fieldBlockKey, k -> new ArrayList<>())
                        .add(new long[] { x / info.blockSize[0], y / info.blockSize[1] });
                columnCount++;
            }
        }
        final List<List<long[]>> columnGroups = new ArrayList<>(columnsByFieldBlock.values());

        logMessage("exportSurface: building " + dataset + " with dimensions " +
                   Arrays.toString(dimensions) + " from " + columnCount + " x, y block column(s) in " +
                   columnGroups.size() + " task(s), one per heightfield block " + Arrays.toString(info.fieldBlockSize));

        sparkContext.parallelize(columnGroups, columnGroups.size()).foreach(columnGroup -> {
            try (final N5Writer n5 = N5Util.createN5Writer(info.n5RootPath)) {
                final FieldReader fieldReader = new FieldReader(n5, info);
                for (final long[] xyBlock : columnGroup) {
                    writeBlockColumn(n5, info, fieldReader, xyBlock);
                }
            }
        });

        // the surface voxels are the heightfield level voxels in x and y and pixel s0 voxels in z,
        // there are no downsampled levels so the scales attribute only has s0
        final NeuroglancerAttributes ngAttributes =
                new NeuroglancerAttributes(Arrays.asList(pixelResolutionNm * info.fieldFactors[0],
                                                         pixelResolutionNm * info.fieldFactors[1],
                                                         pixelResolutionNm),
                                           "nm",
                                           0,
                                           new int[] { 2, 2, 1 },
                                           Arrays.asList(0L, 0L, 0L),
                                           NeuroglancerAttributes.NumpyContiguousOrdering.FORTRAN);
        try (final N5Writer n5 = N5Util.createN5Writer(info.n5RootPath)) {
            ngAttributes.write(n5, Paths.get(dataset));
        }
    }

    /** Writes every z block of one x, y block column of the surface (blocks without surface voxels are skipped). */
    private static void writeBlockColumn(final N5Writer n5,
                                         final SurfaceInfo info,
                                         final FieldReader fieldReader,
                                         final long[] xyBlock) {

        final String dataset = info.getSurfaceDataset();
        final long[] dimensions = info.getSurfaceDimensions();
        final DatasetAttributes attributes = new DatasetAttributes(dimensions, info.blockSize, DataType.UINT8, new GzipCompression());

        final long minX = xyBlock[0] * info.blockSize[0];
        final long minY = xyBlock[1] * info.blockSize[1];
        final int sizeX = (int) Math.min(info.blockSize[0], dimensions[0] - minX);
        final int sizeY = (int) Math.min(info.blockSize[1], dimensions[1] - minY);

        // fractional surface s0 z of each x, y in the column (NaN where there is no surface)
        final double[] surfaceZ = new double[sizeX * sizeY];
        for (int y = 0; y < sizeY; y++) {
            for (int x = 0; x < sizeX; x++) {
                final float value = fieldReader.getValue(minX + x, minY + y);
                double z = Double.NaN;
                if (Float.isFinite(value)) {
                    z = (value + 0.5) * info.fieldFactors[2] - 0.5;
                    // keep z values that put some weight inside the volume
                    if ((z <= -1.0) || (z >= info.depth)) {
                        z = Double.NaN;
                    }
                }
                surfaceZ[x + y * sizeX] = z;
            }
        }

        for (long minZ = 0; minZ < info.depth; minZ += info.blockSize[2]) {
            final int sizeZ = (int) Math.min(info.blockSize[2], info.depth - minZ);
            final byte[] data = new byte[sizeX * sizeY * sizeZ];
            boolean hasSurface = false;
            for (int i = 0; i < surfaceZ.length; i++) {
                if (Double.isNaN(surfaceZ[i])) {
                    continue;
                }
                // split the surface value between the voxels below and above the fractional z
                final double floorZ = Math.floor(surfaceZ[i]);
                final double upperWeight = surfaceZ[i] - floorZ;
                final long lowerZ = (long) floorZ - minZ;
                hasSurface |= setWeighted(data, i, lowerZ, sizeZ, 1.0 - upperWeight);
                hasSurface |= setWeighted(data, i, lowerZ + 1, sizeZ, upperWeight);
            }
            if (hasSurface) {
                final long[] gridPosition = { xyBlock[0], xyBlock[1], minZ / info.blockSize[2] };
                n5.writeBlock(dataset, attributes, new ByteArrayDataBlock(new int[] { sizeX, sizeY, sizeZ }, gridPosition, data));
            }
        }
    }

    /**
     * Sets voxel i of block z to the weighted surface value if z is inside the block and the value is not 0.
     *
     * @return true if a voxel was set.
     */
    private static boolean setWeighted(final byte[] data,
                                       final int i,
                                       final long z,
                                       final int sizeZ,
                                       final double weight) {
        final int value = (int) Math.round(weight * (SURFACE_VALUE & 0xff));
        if ((z < 0) || (z >= sizeZ) || (value == 0)) {
            return false;
        }
        // x fastest, then y, then z
        data[i + (int) z * (data.length / sizeZ)] = (byte) value;
        return true;
    }

    /**
     * Reads heightfield values, keeping the blocks it has read.  A task's columns lie in one heightfield block,
     * except columns that cross into the next block when the heightfield block size is not a multiple of the
     * surface block size, so a task only touches a few blocks.
     */
    private static class FieldReader {

        private final N5Reader n5;
        private final String dataset;
        private final DatasetAttributes attributes;
        private final int[] blockSize;
        private static final int MAX_CACHED_FIELD_BLOCKS = 4;

        private final Map<String, DataBlock<?>> blocks = new HashMap<>();

        FieldReader(final N5Reader n5,
                    final SurfaceInfo info) {
            this.n5 = n5;
            this.dataset = info.fieldDataset;
            this.attributes = n5.getDatasetAttributes(dataset);
            this.blockSize = info.fieldBlockSize;
        }

        /** @return the heightfield value at x, y or NaN if its block was never written. */
        float getValue(final long x,
                       final long y) {

            final long blockX = x / blockSize[0];
            final long blockY = y / blockSize[1];
            final String key = blockX + "," + blockY;

            // missing blocks are cached as null too, so they are only looked up once
            if (! blocks.containsKey(key)) {
                // limit memory use, a 4096 x 4096 block is 64 MB
                if (blocks.size() >= MAX_CACHED_FIELD_BLOCKS) {
                    blocks.clear();
                }
                blocks.put(key, n5.readBlock(dataset, attributes, blockX, blockY));
            }

            final DataBlock<?> block = blocks.get(key);
            if (block == null) {
                return Float.NaN;
            }

            final int[] size = block.getSize();
            final long localX = x - blockX * blockSize[0];
            final long localY = y - blockY * blockSize[1];
            if ((localX >= size[0]) || (localY >= size[1])) {
                return Float.NaN;
            }
            return ((float[]) block.getData())[(int) (localX + localY * size[0])];
        }
    }

    private static void logMessage(final String message) {
        Util.logMessage(SparkExportHeightFieldSurfaceMultiSemBatch.class.getName(), message);
    }
}
