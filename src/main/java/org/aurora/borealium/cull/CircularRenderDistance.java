package org.aurora.borealium.cull;

/**
 * Optional horizontal cylindrical (XZ) circular render-distance cutoff for {@link SectionCullSorter}.
 *
 * <p>Uses a conservative <b>nearest-point-on-AABB</b> horizontal distance test against
 * {@code RD * 16} blocks (disabled for {@code RD <= 4}):</p>
 * <ul>
 *   <li>Every section containing any point within {@code 16 * RD} horizontal blocks of the camera
 *       is preserved across all sub-chunk camera offsets (zero corner pop-in inside nominal fog).</li>
 *   <li>Y coordinates are ignored so Nether roof, End islands, and high-altitude flight looking
 *       straight down never lose vertical columns.</li>
 *   <li>Off by default because Sodium's {@code OcclusionCuller} already enforces a cylinder
 *       distance test on full-size sections; intended as an opt-in trim for partial tight-AABB
 *       edge sections or fog-occlusion-disabled setups.</li>
 * </ul>
 */
public final class CircularRenderDistance {
    /** Minimum render distance (chunks) at which circular corner culling activates. */
    public static final int MIN_RENDER_DISTANCE_CHUNKS = 5;

    /** Horizontal blocks per Minecraft chunk. */
    public static final float BLOCKS_PER_CHUNK = 16.0f;

    private CircularRenderDistance() {}

    /**
     * Returns {@code true} iff circular render distance culling is active for {@code renderDistanceChunks}.
     * Always {@code false} for low render distances ({@code RD <= 4}).
     */
    public static boolean isActiveForRenderDistance(int renderDistanceChunks) {
        return renderDistanceChunks >= MIN_RENDER_DISTANCE_CHUNKS;
    }

    /**
     * Computes the horizontal (XZ) nearest-point cutoff radius in blocks ({@code RD * 16}),
     * or {@code 0.0f} when disabled ({@code renderDistanceChunks <= 4}).
     */
    public static float computeCutoffBlocks(int renderDistanceChunks) {
        if (renderDistanceChunks < MIN_RENDER_DISTANCE_CHUNKS) {
            return 0.0f;
        }
        return renderDistanceChunks * BLOCKS_PER_CHUNK;
    }

    /**
     * Pure horizontal XZ nearest-point-on-AABB distance test matching the native NEON/C11 kernel
     * in {@code neon_cull.c} and {@link NativeCuller#javaFallbackCullAndSortDirect}.
     * Y coordinates are intentionally ignored.
     */
    public static boolean isSectionWithinRadius(
            float minX, float minZ,
            float maxX, float maxZ,
            float camX, float camZ,
            float cutoffBlocks
    ) {
        if (!(cutoffBlocks > 0.0f) || !Float.isFinite(cutoffBlocks)) {
            return true;
        }
        float dx = Math.max(0.0f, Math.max(minX - camX, camX - maxX));
        float dz = Math.max(0.0f, Math.max(minZ - camZ, camZ - maxZ));
        float cutoffSq = cutoffBlocks * cutoffBlocks;
        return (dx * dx + dz * dz) <= cutoffSq;
    }

    /**
     * Chunk-offset convenience check relative to the camera at chunk {@code (0, 0)} center
     * {@code (8, 8)}, using nearest-point-on-chunk horizontal distance.
     */
    public static boolean isChunkWithinRadius(int dxChunks, int dzChunks, int renderDistanceChunks) {
        if (renderDistanceChunks < MIN_RENDER_DISTANCE_CHUNKS) {
            return true;
        }
        float cutoff = computeCutoffBlocks(renderDistanceChunks);
        float dx = Math.max(0.0f, Math.abs(dxChunks) * BLOCKS_PER_CHUNK - 8.0f);
        float dz = Math.max(0.0f, Math.abs(dzChunks) * BLOCKS_PER_CHUNK - 8.0f);
        return (dx * dx + dz * dz) <= (cutoff * cutoff);
    }
}
