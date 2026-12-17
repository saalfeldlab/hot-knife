package org.janelia.saalfeldlab.hotknife;

import java.io.IOException;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.Serializable;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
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
 * one job after the other. The messages of the driver start with the raw name of the slab.
 * <p>
 * By default, the batch stops at the first slab that fails: slabs that have not started yet are skipped, slabs
 * that are already running (with {@code --parallelStacks}) are finished, and then the batch fails. This keeps a
 * problem that affects every slab (e.g. too little memory) from being repeated for all of them. With
 * {@code --continueAfterFailure}, a slab that fails is logged and skipped, and the batch fails after all other
 * slabs are done.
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

        @Option(name = "--continueAfterFailure",
                usage = "Process the remaining datasets after one fails instead of stopping")
        private boolean continueAfterFailure = false;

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

            final List<String> failedStacks = Collections.synchronizedList(new ArrayList<>());
            final List<String> skippedStacks = Collections.synchronizedList(new ArrayList<>());
            final AtomicBoolean stop = new AtomicBoolean(false);
            final List<Callable<Void>> stacks = new ArrayList<>();
            for (int i = 0; i < rawStacks.size(); i++) {

                final RawStack rawStack = rawStacks.get(i);
                final String[] rawStackArgs = listOfArgsForEachRawStack.get(i);

                stacks.add(() -> {
                    logPrefix.set("[" + rawStack.getRawStack() + "] ");

                    if (stop.get()) {
                        skippedStacks.add(rawStack.getRawStack());
                        logMessage(SparkComputeCostMultiSemBatch.class.getName(),
                                   "skipping " + rawStack.getRawStack() + " because an earlier stack failed");
                        return null;
                    }

                    logMessage(SparkComputeCostMultiSemBatch.class.getName(),
                               "process " + rawStack.getRawStack() + " with args " + Arrays.toString(rawStackArgs));

                    // a stack that fails stops the batch unless --continueAfterFailure is specified
                    try {
                        final SparkComputeCostMultiSem.Options stackOptions = new SparkComputeCostMultiSem.Options(rawStackArgs);
                        if (! stackOptions.parsedSuccessfully) {
                            throw new IllegalArgumentException("failed to parse args for " + rawStack.getRawStack());
                        }
                        SparkComputeCostMultiSem.computeCostAndSurfaceFit(stackOptions, sparkContext);
                    } catch (final Exception e) {
                        failedStacks.add(rawStack.getRawStack());
                        if (! batchOptions.continueAfterFailure) {
                            stop.set(true);
                        }
                        final StringWriter stackTrace = new StringWriter();
                        e.printStackTrace(new PrintWriter(stackTrace));
                        logMessage(SparkComputeCostMultiSemBatch.class.getName(),
                                   "FAILED " + rawStack.getRawStack() +
                                   (batchOptions.continueAfterFailure ? ", continuing" : ", stopping the batch") +
                                   ": " + stackTrace);
                    }
                    return null;
                });
            }

            for (final Future<Void> stack : threads.invokeAll(stacks)) {
                stack.get();
            }

            logPrefix.remove();
            if (! failedStacks.isEmpty()) {
                // the output of a failed stack is incomplete, skipped stacks were not started
                String message = failedStacks.size() + " of " + rawStacks.size() + " stacks FAILED: " + failedStacks;
                if (! skippedStacks.isEmpty()) {
                    message += ", " + skippedStacks.size() + " stacks were skipped (not started): " + skippedStacks;
                }
                logMessage(SparkComputeCostMultiSemBatch.class.getName(), message);
                throw new IllegalStateException(message);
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
                        "--bottomLayerCost", "215", // pushed the max surface to where the tissue meets the edge of the image
                        "--surfaceN5Output", hfDataset,
                        "--surfaceBlockSize", "1024,1024",
                        "--surfaceOutputBlockSize", "4096,4096", // fit runs on 1024,1024 blocks, s1 is then copied into 4096,4096 blocks

                        // try 12
                        "--surfaceFirstScale", "4", // fit starts at s4
                        "--surfaceLastScale", "1",
                        "--maxDeltaZ", "0.2", // prevented the jumps of two pixels

                        "--median",
                        "--smoothCost"
                };

                listOfArgsForEachRawStack.add(args);
            }
        }
        return listOfArgsForEachRawStack;
    }
}
