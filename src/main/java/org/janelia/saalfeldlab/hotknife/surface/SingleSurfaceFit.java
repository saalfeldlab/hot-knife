package org.janelia.saalfeldlab.hotknife.surface;

import java.util.Collections;
import java.util.List;

import net.imglib2.RandomAccessibleInterval;
import net.imglib2.converter.Converters;
import net.imglib2.type.numeric.RealType;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.type.numeric.real.FloatType;

/**
 * Fits one surface. For the refinement, the cost is flattened by shifting each column such that the prior surface
 * becomes a plane.
 */
public class SingleSurfaceFit extends AbstractSurfaceFit {

	private final String name;

	/**
	 * @param name of the surface
	 * @param minPadding see {@link AbstractSurfaceFit#AbstractSurfaceFit}
	 * @param outOfBoundsCost see {@link AbstractSurfaceFit#AbstractSurfaceFit}
	 * @param costOffset see {@link AbstractSurfaceFit#AbstractSurfaceFit}
	 */
	public SingleSurfaceFit(final String name, final int minPadding, final Integer outOfBoundsCost, final double costOffset) {
		super(minPadding, outOfBoundsCost, costOffset);
		this.name = name;
	}

	@Override
	public List<String> surfaceNames() {
		return Collections.singletonList(name);
	}

	@Override
	public <T extends RealType<T>> List<RandomAccessibleInterval<FloatType>> init(
			final RandomAccessibleInterval<T> cost,
			final RandomAccessibleInterval<UnsignedByteType> mask,
			final int maxStepSize,
			final double zDownsampling) {

		final RandomAccessibleInterval<FloatType> inpaintedCost = inpaintCost(
				Converters.convert(
						cost,
						(a, b) -> b.set(a.getRealFloat()),
						new FloatType()),
				mask);

		final long min = cost.min(2);
		final RandomAccessibleInterval<FloatType> heightField = Converters.convert(
				extractSurface(inpaintedCost, maxStepSize),
				(a, b) -> b.setReal(a.get() - 1 + min + costOffset),
				new FloatType());

		return Collections.singletonList(inpaintHeightField(heightField, mask));
	}

	@Override
	protected double costZ(final double[] priors, final double[] positions, final double z) {
		return z - positions[0] + priors[0];
	}
}
