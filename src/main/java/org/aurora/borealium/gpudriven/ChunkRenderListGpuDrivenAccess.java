package org.aurora.borealium.gpudriven;

/**
 * Duck interface implemented on Sodium's {@code ChunkRenderList} exposing the 256-bit (4-long)
 * BFS/fog visibility bitmask in O(1) without per-section CPU iteration.
 */
public interface ChunkRenderListGpuDrivenAccess {
    long[] gpudriven$sectionsWithGeometryMap();
}
