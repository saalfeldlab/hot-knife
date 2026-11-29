package org.janelia.saalfeldlab.hotknife;

import static org.junit.Assert.assertArrayEquals;

import java.util.Arrays;
import java.util.Random;

import org.junit.Test;

import ij.process.FloatProcessor;

public class InpaintMaskedTest {

	@Test
	public void replayIsTheSameAsRun() {

		final int width = 37, height = 23;
		final Random random = new Random(1);

		// no, few, many and all pixels masked
		for (final double fraction : new double[] {0, 0.1, 0.5, 0.95, 0.999, 1}) {
			final boolean[] masked = new boolean[width * height];
			// the image starts at an offset
			final int offset = 5;
			final float[] image = new float[offset + masked.length];
			final float[] expected = new float[masked.length];
			for (int i = 0; i < masked.length; ++i) {
				masked[i] = random.nextDouble() < fraction;
				image[offset + i] = random.nextFloat() * 255;
				expected[i] = masked[i] ? Float.NaN : image[offset + i];
			}

			InpaintMasked.run(new FloatProcessor(width, height, expected));
			new InpaintMasked.Replay(masked, width, height).run(image, offset);

			assertArrayEquals("fraction " + fraction, expected, Arrays.copyOfRange(image, offset, image.length), 0);
			assertArrayEquals(new float[offset], Arrays.copyOf(image, offset), 0);
		}
	}
}
