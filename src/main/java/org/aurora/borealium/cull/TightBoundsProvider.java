package org.aurora.borealium.cull;

/**
 * Lock-free provider of tight occupied section-local AABB bounds (in {@code [0..16]} block units).
 *
 * <p>Defaults to {@link #FULL_SECTION}. Track 3's {@code SectionBoundsRegistry} plugs into this
 * interface at integration time without creating circular dependencies between tracks.
 */
@FunctionalInterface
public interface TightBoundsProvider {
    /**
     * Default provider returning the full 16x16x16 section cube.
     */
    TightBoundsProvider FULL_SECTION = (sectionX, sectionY, sectionZ, outLocalBounds6) -> {
        outLocalBounds6[0] = 0.0f;
        outLocalBounds6[1] = 0.0f;
        outLocalBounds6[2] = 0.0f;
        outLocalBounds6[3] = 16.0f;
        outLocalBounds6[4] = 16.0f;
        outLocalBounds6[5] = 16.0f;
        return true;
    };

    /**
     * Writes tight local AABB bounds {@code [minX, minY, minZ, maxX, maxY, maxZ]} (in local
     * {@code [0..16]} block coordinates) for chunk section {@code (sectionX, sectionY, sectionZ)}
     * into {@code outLocalBounds6}.
     *
     * @param sectionX        chunk section X coordinate
     * @param sectionY        chunk section Y coordinate
     * @param sectionZ        chunk section Z coordinate
     * @param outLocalBounds6 caller-supplied float[6] receiving {@code [minX, minY, minZ, maxX, maxY, maxZ]}
     * @return {@code true} if tight bounds were written; {@code false} if no tight bounds are
     *         known for this section (caller falls back to conservative full-section bounds)
     */
    boolean getLocalBounds(int sectionX, int sectionY, int sectionZ, float[] outLocalBounds6);
}
