package org.janelia.saalfeldlab.hotknife;

import java.util.Map;

import org.junit.Assert;
import org.junit.Test;

/**
 * Tests which maximum slope {@link SparkSurfaceFit} uses at each scale level.
 */
public class SparkSurfaceFitScaleMaxDeltaZTest {

	private static final double MAX = 0.1;
	private static final double INIT = 0.15;
	private static final double FINAL = 0.2;

	private static SparkSurfaceFit fit(final String scaleMaxDeltaZString) {
		return new SparkSurfaceFit(
				"n5", "n5", "/cost", "/raw", "/heightfields",
				8, 1,
				MAX, INIT, FINAL,
				scaleMaxDeltaZString,
				15, 82,
				true, false);
	}

	@Test
	public void usesInitMaxAndFinalWithoutScaleSlopes() {
		for (final String none : new String[] {null, "", "  "}) {
			final SparkSurfaceFit fit = fit(none);
			Assert.assertEquals(INIT, fit.getMaxDeltaZ(8), 0);
			for (int s = 7; s >= 2; --s)
				Assert.assertEquals("scale " + s, MAX, fit.getMaxDeltaZ(s), 0);
			Assert.assertEquals(FINAL, fit.getMaxDeltaZ(1), 0);
		}
	}

	@Test
	public void olderConstructorHasNoScaleSlopes() {
		final SparkSurfaceFit fit = new SparkSurfaceFit(
				"n5", "n5", "/cost", "/raw", "/heightfields", 8, 1, MAX, INIT, FINAL, 15, 82, true, false);
		Assert.assertEquals(INIT, fit.getMaxDeltaZ(8), 0);
		Assert.assertEquals(MAX, fit.getMaxDeltaZ(6), 0);
		Assert.assertEquals(FINAL, fit.getMaxDeltaZ(1), 0);
	}

	@Test
	public void scaleSlopeOnlyChangesItsOwnScale() {
		final SparkSurfaceFit fit = fit("6:0.3");
		Assert.assertEquals(INIT, fit.getMaxDeltaZ(8), 0);
		Assert.assertEquals(MAX, fit.getMaxDeltaZ(7), 0);
		Assert.assertEquals(0.3, fit.getMaxDeltaZ(6), 0);
		for (int s = 5; s >= 2; --s)
			Assert.assertEquals("scale " + s, MAX, fit.getMaxDeltaZ(s), 0);
		Assert.assertEquals(FINAL, fit.getMaxDeltaZ(1), 0);
	}

	@Test
	public void scaleSlopesReplaceInitAndFinal() {
		final SparkSurfaceFit fit = fit(" 8:0.5 , 5:0.25,1:0.75 ");
		Assert.assertEquals(0.5, fit.getMaxDeltaZ(8), 0);
		Assert.assertEquals(MAX, fit.getMaxDeltaZ(6), 0);
		Assert.assertEquals(0.25, fit.getMaxDeltaZ(5), 0);
		Assert.assertEquals(0.75, fit.getMaxDeltaZ(1), 0);
	}

	@Test
	public void parsesPairs() {
		final Map<Integer, Double> slopes = SparkSurfaceFit.parseScaleMaxDeltaZ("6:0.3,5:0.2", 8, 1);
		Assert.assertEquals(2, slopes.size());
		Assert.assertEquals(0.3, slopes.get(6), 0);
		Assert.assertEquals(0.2, slopes.get(5), 0);
		Assert.assertTrue(SparkSurfaceFit.parseScaleMaxDeltaZ(null, 8, 1).isEmpty());
	}

	@Test
	public void rejectsUnusableScaleSlopes() {
		final String[] unusable = {
				"6",            // no slope
				"6:",           // no slope
				":0.3",         // no scale
				"6=0.3",        // wrong separator
				"6:0.3:1",      // too many parts
				"six:0.3",      // scale is not a number
				"6:steep",      // slope is not a number
				"6.5:0.3",      // scale is not an integer
				"6:0",          // slope is not positive
				"6:-0.1",       // slope is not positive
				"6:NaN",        // slope is not a number
				"6:Infinity",   // slope is not finite
				"6:0.3,6:0.4",  // scale listed twice
				"9:0.3",        // coarser than the first scale
				"0:0.3",        // finer than the last scale
				",6:0.3"        // empty pair
		};
		for (final String scaleMaxDeltaZString : unusable) {
			try {
				SparkSurfaceFit.parseScaleMaxDeltaZ(scaleMaxDeltaZString, 8, 1);
				Assert.fail("'" + scaleMaxDeltaZString + "' should have been rejected");
			} catch (final IllegalArgumentException e) {
				Assert.assertTrue("message for '" + scaleMaxDeltaZString + "' should name the option value: " + e.getMessage(),
								  e.getMessage().contains(scaleMaxDeltaZString));
			}
		}
	}

	private static void assertFitBlockSize(final long expectedX,
										   final long expectedY,
										   final long blockX,
										   final long blockY,
										   final long zPadding) {
		final long[] blockSize = {blockX, blockY};
		final long[] fitBlockSize = SparkSurfaceFit.limitFitBlockSize(blockSize, new long[] {32, 32}, zPadding);
		Assert.assertArrayEquals("block " + blockX + "x" + blockY + " with z-padding " + zPadding,
								 new long[] {expectedX, expectedY}, fitBlockSize);
		Assert.assertArrayEquals("given block size must not be changed", new long[] {blockX, blockY}, blockSize);
	}

	@Test
	public void keepsFitBlocksOfExistingSettings() {
		// z-paddings of a slope of 0.1 from s1 to s7 with cost steps of 2,2,1
		for (final long zPadding : new long[] {5, 7, 13, 27})
			assertFitBlockSize(1024, 1024, 1024, 1024, zPadding);
		// default block size with the smallest z-padding used for FIB-SEM
		assertFitBlockSize(128, 128, 128, 128, 15);
	}

	@Test
	public void usesSmallerFitBlocksForWideZPadding() {
		assertFitBlockSize(512, 512, 1024, 1024, 39);    // slope of 0.3 at s6
		assertFitBlockSize(512, 512, 1024, 1024, 65);    // slope of 0.25 at s7
		assertFitBlockSize(1024, 512, 1024, 512, 39);    // already small enough
		assertFitBlockSize(2048, 2048, 8192, 8192, 5);   // very large blocks are limited as well
		assertFitBlockSize(64, 64, 128, 128, 1000000);   // but never below the minimum
	}

	@Test
	public void fitRejectsUnusableScaleSlopesWhenFirstAsked() {
		final SparkSurfaceFit fit = fit("9:0.3");
		try {
			fit.getMaxDeltaZ(8);
			Assert.fail("scale 9 is not processed and should have been rejected");
		} catch (final IllegalArgumentException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("scale 9"));
		}
	}
}
