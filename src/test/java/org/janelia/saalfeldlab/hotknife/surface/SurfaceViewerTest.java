package org.janelia.saalfeldlab.hotknife.surface;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.imglib2.RandomAccessibleInterval;
import net.imglib2.FinalInterval;
import net.imglib2.RandomAccess;
import net.imglib2.img.array.ArrayImgs;
import net.imglib2.position.FunctionRandomAccessible;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.type.volatiles.VolatileFloatType;
import net.imglib2.type.volatiles.VolatileUnsignedByteType;
import net.imglib2.view.Views;

public class SurfaceViewerTest {

	@Test
	public void surfaceVoxelsMarkTheRoundedHeightOfEachColumn() {

		final RandomAccessibleInterval<UnsignedByteType> voxels = SurfaceViewer.surfaceVoxels(
				ArrayImgs.floats(new float[] {0f, 1.4f, 1.6f, 3f}, 2, 2), 4);

		assertArrayEquals(new long[] {2, 2, 4}, voxels.dimensionsAsLongArray());
		final int[] heights = {0, 1, 2, 3};
		int k = 0;
		for (final UnsignedByteType voxel : Views.flatIterable(voxels)) {
			final int column = k % 4, z = k / 4;
			assertEquals("column " + column + ", z " + z, heights[column] == z ? 255 : 0, voxel.get());
			++k;
		}
	}

	@Test
	public void volatileSurfaceVoxelsAreInvalidWhereTheHeightIsNotLoaded() {

		// height 1 everywhere, only the column x = 0 is loaded
		final RandomAccessibleInterval<VolatileFloatType> surface = Views.interval(
				new FunctionRandomAccessible<>(
						2,
						(position, value) -> {
							value.setValid(position.getLongPosition(0) == 0);
							value.get().set(1f);
						},
						VolatileFloatType::new),
				new FinalInterval(2, 1));
		final RandomAccess<VolatileUnsignedByteType> voxels = SurfaceViewer.volatileSurfaceVoxels(surface, 3).randomAccess();

		assertTrue(voxels.setPositionAndGet(0, 0, 1).isValid());
		assertEquals(255, voxels.setPositionAndGet(0, 0, 1).get().get());
		assertEquals(0, voxels.setPositionAndGet(0, 0, 2).get().get());
		assertFalse(voxels.setPositionAndGet(1, 0, 1).isValid());
	}

	@Test
	public void scaleTransformPutsAPixelInTheMiddleOfThePixelsItCovers() {

		final double[] target = new double[3];
		SurfaceViewer.scaleTransform(new double[] {2, 4, 1}).apply(new double[] {3, 1, 5}, target);
		assertArrayEquals(new double[] {6.5, 5.5, 5}, target, 0);
	}
}
