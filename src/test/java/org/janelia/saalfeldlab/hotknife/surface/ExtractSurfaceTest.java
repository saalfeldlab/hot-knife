package org.janelia.saalfeldlab.hotknife.surface;

import static org.junit.Assert.assertEquals;

import java.util.Arrays;

import org.junit.Test;

import net.imglib2.img.array.ArrayImgs;
import net.imglib2.type.numeric.integer.IntType;
import net.imglib2.view.Views;

public class ExtractSurfaceTest {

	@Test
	public void surfaceWithoutEdgeIsOnTheCheapLastLayer() {

		// no edge anywhere, the last layer is cheaper: a zero in the first voxel would pull the first column up
		final int width = 8, height = 8, depth = 10;
		final float[] cost = new float[width * height * depth];
		Arrays.fill(cost, 255);
		Arrays.fill(cost, width * height * (depth - 1), cost.length, 191);
		final float[] expected = cost.clone();

		for (final IntType altitude : Views.iterable(
				AbstractSurfaceFit.extractSurface(ArrayImgs.floats(cost, width, height, depth), depth - 2)))
			assertEquals(depth, altitude.get());
		assertEquals("the cost is not changed", expected[0], cost[0], 0);
	}
}
