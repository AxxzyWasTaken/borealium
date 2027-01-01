package org.aurora.borealium.batch;

import org.lwjgl.system.MemoryUtil;

/**
 * Pure helper routines backing {@code DefaultChunkRenderer}'s zero-allocation fast-path:
 * push-constant packing (identical 20-byte std430/Vulkan layout to Sodium's
 * {@code block_layer_opaque.vsh}) and empty-region / redundant-bind predicates.
 */
public final class RegionRenderFastPath {
    /**
     * Byte size of Sodium's {@code DefaultChunkRenderer.PUSH_CONSTANT_RANGE}:
     * {@code vec3 u_RegionOffset (12 B) + int u_CurrentTime (4 B) + uint u_RegionID (4 B) = 20 B}.
     */
    public static final int PUSH_CONSTANT_BYTES = 20;

    private RegionRenderFastPath() {}

    /**
     * Exact replica of Sodium's {@code DefaultChunkRenderer.getCameraTranslation(int, int, float)}.
     */
    public static float cameraTranslation(int regionOriginBlock, int cameraInt, float cameraFrac) {
        return (float) (regionOriginBlock - cameraInt) - cameraFrac;
    }

    /**
     * Packs Sodium's exact 20-byte chunk push-constant block into pre-allocated native memory
     * at {@code dstAddress} with zero heap allocations.
     */
    public static void writeRegionPushConstants(
        long dstAddress,
        int regionOriginX,
        int regionOriginY,
        int regionOriginZ,
        int camIntX,
        int camIntY,
        int camIntZ,
        float camFracX,
        float camFracY,
        float camFracZ,
        long frameTimeMs,
        long regionCreationTimeMs,
        int regionId
    ) {
        MemoryUtil.memPutFloat(dstAddress, cameraTranslation(regionOriginX, camIntX, camFracX));
        MemoryUtil.memPutFloat(dstAddress + 4L, cameraTranslation(regionOriginY, camIntY, camFracY));
        MemoryUtil.memPutFloat(dstAddress + 8L, cameraTranslation(regionOriginZ, camIntZ, camFracZ));
        MemoryUtil.memPutInt(dstAddress + 12L, Math.toIntExact(frameTimeMs - regionCreationTimeMs));
        MemoryUtil.memPutInt(dstAddress + 16L, regionId);
    }

    /**
     * Returns true when a {@code ChunkRenderList} has zero visible sections with geometry and
     * can be skipped before touching {@code RenderRegion} storages, batches, or Vulkan state.
     */
    public static boolean isRegionListEmpty(int sectionsWithGeometryCount) {
        return sectionsWithGeometryCount <= 0;
    }

    /**
     * Returns true if the GPU buffer reference changed and therefore requires a RenderPass bind.
     */
    public static boolean needsBufferBind(Object currentBuffer, Object lastBoundBuffer) {
        return currentBuffer != null && currentBuffer != lastBoundBuffer;
    }
}
