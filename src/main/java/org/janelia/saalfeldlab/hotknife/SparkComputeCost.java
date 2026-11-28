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

import java.io.IOException;
import java.io.Serializable;

import org.apache.spark.SparkConf;
import org.apache.spark.api.java.JavaSparkContext;
import org.janelia.saalfeldlab.hotknife.surface.CostPyramid;
import org.janelia.saalfeldlab.hotknife.surface.MultiSurfaceFit;
import org.janelia.saalfeldlab.hotknife.surface.ResinCost;
import org.kohsuke.args4j.CmdLineException;
import org.kohsuke.args4j.CmdLineParser;
import org.kohsuke.args4j.Option;

/**
 * Computes the cost pyramid for the two surfaces of a FIB-SEM slab with a {@link ResinCost} and, if
 * {@code --surfaceN5Output} is given, fits both surfaces to it with {@link SparkSurfaceFit}.
 * <p>
 * The surface normal is y. A scale level is computed from the raw data with the same downsampling factors if
 * {@code --inputN5Group} has such a scale level. Otherwise, the first {@code --costSteps} subsamples the raw
 * data, and each further one downsamples the previous scale level, see {@link CostPyramid}. The levels are
 * written to {@code [costN5Group]/s[firstStepScaleNumber]} and up.
 *
 * @author Stephan Saalfeld &lt;saalfelds@janelia.hhmi.org&gt;
 */
public class SparkComputeCost {

	@SuppressWarnings("serial")
	public static class Options extends AbstractOptions implements Serializable {

		@Option(name = "--inputN5Path", required = true, usage = "input N5 path, e.g. /nrs/flyem/data/tmp/Z0115-22.n5")
		private String n5Path = null;

		@Option(name = "--outputN5Path", required = true, usage = "output N5 path, e.g. /nrs/flyem/data/tmp/Z0115-22.n5")
		private String outputN5Path = null;

		@Option(name = "--inputN5Group", required = true, usage = "N5 dataset, e.g. /zcorr/Sec26")
		private String inputDatasetName = null;

		@Option(name = "--costN5Group", required = true, usage = "N5 dataset, e.g. /cost/Sec26")
		private String costDatasetName = null;

		@Option(name = "--firstStepScaleNumber",
				usage = "scale number for first cost step, e.g. 1 for s1")
		private int firstStepScaleNumber = 1;

		public String getCostDatasetName(final int index) {
			return costDatasetName + "/s" + (firstStepScaleNumber + index);
		}

		@Option(name = "--costSteps",
				aliases = { "-f", "--factors" },
				usage = "Step sizes for computing cost, e.g. 6,1,6. " +
						"Specify multiple values for downsampling where each factor builds on the last.")
		private String[] costStepsStrings = {
				"6,1,6", "3,1,3", "3,1,3", "3,1,3", "3,1,3", "1,4,1", "1,4,1", "1,4,1"
		};
		private int[][] costSteps;

		@Option(name = "--bandSize", required = false, usage = "Band size for computing distribution of resin")
		private int bandSize = 20;

		@Option(name = "--minGradient", required = false, usage = "Minimum gradient is an upper limit on gradient magnitude")
		private int minGradient = 20;

		@Option(name = "--slopeCorrXRange", required = false, usage = "The width of the band (along x-axis) for computing slope correction")
    	private int slopeCorrXRange = 10;

		@Option(name = "--slopeCorrBandFactor", required = false, usage = "Factor (times band size) for requiring the start of tissue")
    	private float slopeCorrBandFactor = 3.5f;

		@Option(name = "--maxSlope", required = false, usage = "Max slope of for slope correction")
		private float maxSlope = 0.04f;

		@Option(name = "--minSlope", required = false, usage = "Min slope of for slope correction")
		private float minSlope = 0;

		@Option(name = "--startThresh", required = false, usage = "Start threshold for detecting the start of the band region")
		private int startThresh = 50;

		@Option(name = "--kernelSize", required = false, usage = "Kernel size used for computing gradient used in cost stats calculation")
    	private int kernelSize = 5;// for valsCount

		@Option(name = "--normalizeImage", required = false, usage = "uses contrast normalization and median before cost computation")
		private boolean normalizeImage = false;

		@Option(name = "--downsampleCostX", required = false, usage = "properly downsamples cost according to the cost step size (e.g. 6)")
		private boolean downsampleCostX = false;

		@Option(name = "--surfaceN5Output", usage = "N5 output group for surface heighfields, e.g. /heightfields/Sec39/v1_acquire_trimmed_sp1, omit to skip surface fit")
		private String surfaceN5Output = null;

		@Option(name = "--surfaceFirstScale", usage = "initial scale index, e.g. 8")
		private int surfaceFirstScale = 8;

		@Option(name = "--surfaceLastScale", usage = "terminal scale index, e.g. 1")
		private int surfaceLastScale = 1;

		@Option(name = "--surfaceMaxDeltaZ", usage = "maximum slope of the surface in original pixels, e.g. 0.25")
		private double surfaceMaxDeltaZ = 0.25;

		@Option(name = "--surfaceInitMaxDeltaZ", usage = "maximum slope of the surface in original pixels in the first scale level (initialization), e.g. 0.3")
		private double surfaceInitMaxDeltaZ = .3;

		@Option(name = "--surfaceMinDistance", usage = "minimum distance between the both surfaces, e.g. 2000")
		private double surfaceMinDistance = 2000;

		@Option(name = "--surfaceMaxDistance", usage = "maximum distance between the both surfaces, e.g. 4000")
		private double surfaceMaxDistance = 4000;

		@Option(name = "--localSparkBindAddress", usage = "specify Spark bind address as localhost")
		private boolean localSparkBindAddress = false;

		public Options(final String[] args) {

			final CmdLineParser parser = new CmdLineParser(this);

			try {
				parser.parseArgument(args);
				costSteps = new int[costStepsStrings.length][3];

				for (int i = 0; i < costStepsStrings.length; i++) {
					if (!parseCSIntArray(costStepsStrings[i], costSteps[i]))
						throw new CmdLineException(
								parser,
								"--costSteps must be three comma-separated integers, e.g. 6,1,6, not '" + costStepsStrings[i] + "'",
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

	public static void computeCost(
			final JavaSparkContext sparkContext,
			final Options options) throws IOException {

		CostPyramid.compute(
				sparkContext,
				new ResinCost(
						options.normalizeImage, options.downsampleCostX,
						options.bandSize, options.minGradient, options.slopeCorrXRange, options.slopeCorrBandFactor,
						options.maxSlope, options.minSlope, options.startThresh, options.kernelSize),
				options.n5Path,
				options.inputDatasetName,
				null,
				1,
				options.outputN5Path,
				options.costDatasetName,
				options.firstStepScaleNumber,
				options.costSteps);
		computeSurfaceFit(sparkContext, options);
	}

	private static void computeSurfaceFit(
			final JavaSparkContext sparkContext,
			final Options options) throws IOException {

		if (options.surfaceN5Output != null) {
			// FIB-SEM: the surface normal is y, wide band, the border of the cost is repeated outside of the volume
			final SparkSurfaceFit sparkSurfaceFit = new SparkSurfaceFit(
					options.outputN5Path,
					options.outputN5Path,
					options.costDatasetName,
					options.surfaceN5Output,
					options.surfaceFirstScale,
					options.surfaceLastScale,
					options.surfaceMaxDeltaZ,
					options.surfaceInitMaxDeltaZ,
					options.surfaceMaxDeltaZ, // finalMaxDeltaZ
					1,
					new MultiSurfaceFit(options.surfaceMinDistance, options.surfaceMaxDistance, 15, null));
			sparkSurfaceFit.callWithSparkContext(sparkContext);
		}
	}

	public static final void main(final String... args) throws IOException {

		final Options options = new Options(args);

		if (!options.parsedSuccessfully)
			return;

		final SparkConf conf = new SparkConf().setAppName("SparkComputeCost");

		if (options.localSparkBindAddress) {
			conf.set("spark.driver.bindAddress", "127.0.0.1");
		}
		final JavaSparkContext sc = new JavaSparkContext(conf);
		
		//final JavaSparkContext sc = null;
		
		computeCost(sc, options);

		sc.close();

	}
}
