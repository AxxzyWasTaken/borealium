package org.aurora.borealium.api;

/**
 * Read-only configuration snapshot shared across all Borealium subsystems.
 * Track 9 provides the live mutable implementation and UI; all other tracks read through this interface.
 */
public interface BorealiumConfigView {
    boolean enabled();
    boolean tbdrShaderOpt();
    boolean fastNearestSampling();
    boolean fp16ShaderMath();
    boolean earlyFragmentTests();
    boolean neonQuadOptimizer();
    boolean greedyQuadMerging();
    boolean umaZeroCopyStaging();
    int stagingRingMiB();
    boolean frontToBackSorting();
    boolean tightAabbCulling();
    boolean vulkanHiZCulling();
    boolean indirectBatchConsolidation();
    boolean pCoreThreadPinning();
    int chunkBuilderThreadsOverride();
    boolean entityParticleOpt();
    boolean f3TelemetryOverlay();

    default boolean phase2VulkanOpt() { return enabled(); }
    default boolean phase2UmaOpt() { return enabled(); }
    default boolean phase2SchedOpt() { return enabled(); }
    default boolean phase2SoftwareHiZ() { return enabled(); }
    default boolean phase2ShaderOpt() { return enabled(); }
    default boolean terrainSpirvOpt() { return phase2ShaderOpt(); }
    default boolean innerLeafSolidDemotion() { return enabled(); }
    default boolean circularRenderDistance() { return false; }
    default boolean nativeCommandStream() { return phase2VulkanOpt(); }
    default boolean uncappedWaylandPresent() { return phase2VulkanOpt(); }
    default boolean asyncSwapchainPresent() { return false; }

    BorealiumConfigView DEFAULT = new BorealiumConfigView() {
        @Override public boolean enabled() { return true; }
        @Override public boolean tbdrShaderOpt() { return true; }
        @Override public boolean fastNearestSampling() { return true; }
        @Override public boolean fp16ShaderMath() { return true; }
        @Override public boolean earlyFragmentTests() { return true; }
        @Override public boolean neonQuadOptimizer() { return true; }
        @Override public boolean greedyQuadMerging() { return false; }
        @Override public boolean umaZeroCopyStaging() { return true; }
        @Override public int stagingRingMiB() { return 64; }
        @Override public boolean frontToBackSorting() { return true; }
        @Override public boolean tightAabbCulling() { return true; }
        @Override public boolean vulkanHiZCulling() { return true; }
        @Override public boolean indirectBatchConsolidation() { return true; }
        @Override public boolean pCoreThreadPinning() { return true; }
        @Override public int chunkBuilderThreadsOverride() { return 0; }
        @Override public boolean entityParticleOpt() { return true; }
        @Override public boolean f3TelemetryOverlay() { return true; }
    };
}
