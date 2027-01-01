package org.aurora.borealium.gpudriven;

/**
 * Duck interface implemented on Sodium's {@code BuiltSectionMeshParts} carrying exact per-pass
 * tight AABB bounds computed by {@code NeonQuadOptimizer} directly from the ChunkBuilder worker
 * to render-thread upload (eliminating cross-pass blending and worker-before-upload races).
 */
public interface MeshBoundsAccess {
    void gpudriven$setBounds(float minX, float minY, float minZ, float maxX, float maxY, float maxZ);

    boolean gpudriven$hasBounds();

    float gpudriven$minX();

    float gpudriven$minY();

    float gpudriven$minZ();

    float gpudriven$maxX();

    float gpudriven$maxY();

    float gpudriven$maxZ();
}
