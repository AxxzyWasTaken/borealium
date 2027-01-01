package org.aurora.borealium.renderopt;

/**
 * Duck-typed scan tag attached to Sodium's {@code BuiltSectionMeshParts} so worker threads can
 * scan {@code CUTOUT} vertex alpha once off the render thread and hand the verified result to
 * {@code RenderRegionManager.uploadResults}.
 */
public interface CutoutMeshScanAccess {
    byte STATE_UNSCANNED = 0;
    byte STATE_CLEAN = 1;
    byte STATE_NEEDS_FULL = 2;

    byte borealium$getCutoutScanState();

    void borealium$setCutoutScanState(byte state);
}
