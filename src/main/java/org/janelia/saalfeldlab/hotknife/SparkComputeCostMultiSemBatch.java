package org.janelia.saalfeldlab.hotknife;

import java.io.IOException;
import java.io.PrintStream;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

import org.apache.spark.SparkConf;
import org.apache.spark.api.java.JavaSparkContext;
import org.janelia.saalfeldlab.hotknife.util.N5Util;
import org.janelia.saalfeldlab.hotknife.util.RawStack;
import org.janelia.saalfeldlab.hotknife.util.Util;
import org.janelia.saalfeldlab.n5.N5Reader;
import org.kohsuke.args4j.CmdLineParser;
import org.kohsuke.args4j.Option;

import static org.janelia.saalfeldlab.hotknife.util.Util.logMessage;

/**
 * Runs {@link SparkComputeCostMultiSem} for a list of multi-SEM slabs in one Spark context, with the same fixed
 * parameters for every slab. The datasets of a slab follow from its raw name, see {@link RawStack}.
 * <p>
 * {@code --parallelStacks} slabs are processed at the same time, each in its own thread on the driver that submits
 * one job after the other. The messages of the driver start with the raw name of the slab. If one slab fails, the
 * jobs of the others are cancelled.
 */
public class SparkComputeCostMultiSemBatch
{

    public static class BatchOptions extends AbstractOptions implements Serializable {

        @Option(name = "--n5PathInput",
                required = true,
                usage = "Input N5 path, e.g. gs://janelia-spark-test/hess_wafers_60_61_export")
        private String n5PathInput = null;

        @Option(name = "--raw",
                required = true,
                usage = "Raw names for dataset(s), repeat for multiple datasets e.g. --raw w61_s079_r00 --raw w61_s080_r00 ...")
        private List<String> rawNameList = new ArrayList<>();

        @Option(name = "--parallelStacks",
                usage = "Number of datasets to process at the same time")
        private int parallelStacks = 1;

        public BatchOptions(final String[] args) {
            final CmdLineParser parser = new CmdLineParser(this);
            try {
                parser.parseArgument(args);
                parsedSuccessfully = true;
            } catch (final Exception e) {
                e.printStackTrace(System.err);
                parser.printUsage(System.err);
            }
        }

        public List<RawStack> buildRawStackList() {
            return rawNameList.stream().map(RawStack::new).collect(Collectors.toList());
        }
    }

    public static void main(final String... args) throws Exception {

        final BatchOptions batchOptions = new BatchOptions(args);
        if (! batchOptions.parsedSuccessfully) {
            throw new IllegalArgumentException("Options were not parsed successfully");
        }

        final List<RawStack> rawStacks = batchOptions.buildRawStackList();
        final List<String[]> listOfArgsForEachRawStack = buildListOfArgsForEachRawStack(batchOptions.n5PathInput,
                                                                                        rawStacks);
        final SparkConf conf = new SparkConf().setAppName("SparkComputeCostMultiSemBatch");

        // prefix what the thread of a stack and the threads it starts print on the driver
        final InheritableThreadLocal<String> logPrefix = new InheritableThreadLocal<>();
        System.setOut(new PrintStream(System.out, true) {
            @Override
            public void println(final String message) {
                final String prefix = logPrefix.get();
                super.println(prefix == null ? message : prefix + message);
            }
        });

        final ExecutorService threads = Executors.newFixedThreadPool(batchOptions.parallelStacks);
        try (final JavaSparkContext sparkContext = new JavaSparkContext(conf)) {

            final ExecutorCompletionService<Void> stacks = new ExecutorCompletionService<>(threads);
            for (int i = 0; i < rawStacks.size(); i++) {

                final RawStack rawStack = rawStacks.get(i);
                final String[] rawStackArgs = listOfArgsForEachRawStack.get(i);

                stacks.submit(() -> {
                    logPrefix.set("[" + rawStack.getRawStack() + "] ");
                    logMessage(SparkComputeCostMultiSemBatch.class.getName(),
                               "process " + rawStack.getRawStack() + " with args " + Arrays.toString(rawStackArgs));

                    final SparkComputeCostMultiSem.Options stackOptions = new SparkComputeCostMultiSem.Options(rawStackArgs);
                    if (! stackOptions.parsedSuccessfully) {
                        throw new IllegalArgumentException("failed to parse args for " + rawStack.getRawStack());
                    }
                    SparkComputeCostMultiSem.computeCostAndSurfaceFit(stackOptions, sparkContext);
                    return null;
                });
            }

            // fail fast: the first stack that fails stops the others
            try {
                for (int i = 0; i < rawStacks.size(); i++) {
                    stacks.take().get();
                }
            } catch (final ExecutionException e) {
                threads.shutdownNow();
                sparkContext.cancelAllJobs();
                throw e.getCause() instanceof Exception ? (Exception) e.getCause() : e;
            }
        } finally {
            threads.shutdown();
        }
    }

    private static List<String[]> buildListOfArgsForEachRawStack(final String n5PathInput,
                                                                 final List<RawStack> rawStackList)
            throws IOException {

        final List<String[]> listOfArgsForEachRawStack = new ArrayList<>();

        try (final N5Reader n5Input = N5Util.createN5Reader(n5PathInput)) {

            for (final RawStack rawStack : rawStackList) {

                final String pixelDatasetS0 = rawStack.getIC3DPixelDatasetS0();
                Util.checkDatasetExistence(n5Input, pixelDatasetS0, true);

                final String maskDatasetS0 = rawStack.getIC3DMaskDatasetS0();
                Util.checkDatasetExistence(n5Input, maskDatasetS0, true);

                // skip check that cost dataset does not exist because this might be a re-run for heightfields

                final String hfDataset = rawStack.getHeightfieldsDataset();
                Util.checkDatasetExistence(n5Input, hfDataset, false);

                final String[] args = {
                        "--inputN5Path", n5PathInput,
                        "--inputN5Group", pixelDatasetS0,
                        "--outputN5Path", n5PathInput,
                        "--costN5Group", rawStack.getCostDataset(),
                        "--maskN5Group", maskDatasetS0,
                        "--firstStepScaleNumber", "1",
                        "--costSteps", "2,2,1",
                        "--costSteps", "2,2,1",
                        "--costSteps", "2,2,1",
                        "--costSteps", "2,2,1",
                        "--costSteps", "2,2,1",
                        "--costSteps", "2,2,1",
                        "--costSteps", "2,2,1",
                        "--costSteps", "2,2,1",
                        "--costSteps", "2,2,1",
                        "--bottomLayerCost", "250",
                        "--surfaceN5Output", hfDataset,
                        "--surfaceBlockSize", "1024,1024",
                        "--surfaceFirstScale", "8",
                        "--surfaceLastScale", "1",
                        "--surfaceInitMaxDeltaZ", "0.1",
                        "--surfaceMaxDeltaZ", "0.1",
                        "--finalMaxDeltaZ", "0.2",
                        "--median",
                        "--smoothCost"
                };

                listOfArgsForEachRawStack.add(args);
            }
        }
        return listOfArgsForEachRawStack;
    }
}
