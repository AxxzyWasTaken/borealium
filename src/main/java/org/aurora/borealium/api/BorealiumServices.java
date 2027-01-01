package org.aurora.borealium.api;

import org.aurora.borealium.telemetry.BorealiumTelemetryGate;
import org.aurora.borealium.vk2.VulkanFastPathConfig;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Central service registry linking Borealium's modular tracks without circular compile dependencies.
 *
 * <p>Exposes a single volatile {@link #featureBits} bitmask recomputed whenever config, preset,
 * or active state changes so hot render/meshing paths test a feature with one volatile load
 * and bitmask test instead of megamorphic {@link BorealiumConfigView} interface dispatch.</p>
 */
public final class BorealiumServices {
    public static final int BIT_ENABLED                = 1 << 0;
    public static final int BIT_TBDR_SHADER_OPT        = 1 << 1;
    public static final int BIT_FAST_NEAREST           = 1 << 2;
    public static final int BIT_FP16_SHADER_MATH       = 1 << 3;
    public static final int BIT_EARLY_FRAGMENT_TESTS   = 1 << 4;
    public static final int BIT_NEON_QUAD_OPT          = 1 << 5;
    public static final int BIT_GREEDY_QUAD_MERGE      = 1 << 6;
    public static final int BIT_UMA_ZERO_COPY          = 1 << 7;
    public static final int BIT_FRONT_TO_BACK          = 1 << 8;
    public static final int BIT_TIGHT_AABB_CULL        = 1 << 9;
    public static final int BIT_VULKAN_HIZ             = 1 << 10;
    public static final int BIT_INDIRECT_BATCH         = 1 << 11;
    public static final int BIT_PCORE_PINNING          = 1 << 12;
    public static final int BIT_ENTITY_PARTICLE_OPT    = 1 << 13;
    public static final int BIT_F3_TELEMETRY           = 1 << 14;
    public static final int BIT_P2_VULKAN              = 1 << 15;
    public static final int BIT_P2_UMA                 = 1 << 16;
    public static final int BIT_P2_SCHED               = 1 << 17;
    public static final int BIT_P2_HIZ                 = 1 << 18;
    public static final int BIT_P2_SHADER              = 1 << 19;
    public static final int BIT_TERRAIN_SPIRV_OPT      = 1 << 20;
    public static final int BIT_INNER_LEAF_SOLID       = 1 << 21;
    public static final int BIT_CIRCULAR_RD_CULL       = 1 << 22;

    private static volatile BorealiumConfigView config = BorealiumConfigView.DEFAULT;
    private static volatile boolean legacyVulkanHiZMixinsApplied = false;

    /**
     * Single volatile bitmask mirroring active config flags (all optimization bits cleared when
     * {@code enabled() == false}; {@link #BIT_F3_TELEMETRY} remains independent of master enable).
     */
    public static volatile int featureBits = computeFeatureBits(BorealiumConfigView.DEFAULT);

    private static final List<Runnable> initHooks = new CopyOnWriteArrayList<>();
    private static final List<Runnable> frameStartHooks = new CopyOnWriteArrayList<>();

    static {
        BorealiumTelemetryGate.setStateChangeListener(BorealiumServices::refreshFeatureBits);
    }

    private BorealiumServices() {}

    public static void markLegacyVulkanHiZMixinsApplied() {
        legacyVulkanHiZMixinsApplied = true;
    }

    public static boolean areLegacyVulkanHiZMixinsApplied() {
        return legacyVulkanHiZMixinsApplied;
    }

    public static BorealiumConfigView config() {
        return config;
    }

    public static void setConfig(BorealiumConfigView view) {
        if (view != null) {
            config = view;
            int next = computeFeatureBits(view);
            featureBits = next;
            syncPhase2Flags(next, view);
        }
    }

    /**
     * Recomputes {@link #featureBits} from the current {@link #config()} snapshot.
     * Avoids dirtying the cache line when the bitmask has not changed.
     */
    public static void refreshFeatureBits() {
        BorealiumConfigView view = config;
        int next = computeFeatureBits(view);
        if (next != featureBits) {
            featureBits = next;
        }
        syncPhase2Flags(next, view);
    }

    private static void syncPhase2Flags(int bits, BorealiumConfigView view) {
        boolean vk2Active = (bits & BIT_P2_VULKAN) != 0;
        if (VulkanFastPathConfig.enabled != vk2Active) {
            VulkanFastPathConfig.enabled = vk2Active;
        }
        if (view != null) {
            boolean cmdStream = vk2Active && view.nativeCommandStream();
            if (VulkanFastPathConfig.nativeCommandStream != cmdStream) {
                VulkanFastPathConfig.nativeCommandStream = cmdStream;
            }
            boolean uncapped = vk2Active && view.uncappedWaylandPresent();
            if (VulkanFastPathConfig.uncappedWaylandPresent != uncapped) {
                VulkanFastPathConfig.uncappedWaylandPresent = uncapped;
            }
            boolean asyncPresent = vk2Active && view.asyncSwapchainPresent();
            if (VulkanFastPathConfig.asyncSwapchainPresent != asyncPresent) {
                VulkanFastPathConfig.asyncSwapchainPresent = asyncPresent;
            }
        }
    }

    public static int computeFeatureBits(BorealiumConfigView view) {
        if (view == null) {
            return 0;
        }
        int bits = BorealiumTelemetryGate.TELEMETRY_ACTIVE ? BIT_F3_TELEMETRY : 0;
        if (!view.enabled()) {
            return bits;
        }
        bits |= BIT_ENABLED;
        if (view.tbdrShaderOpt()) bits |= BIT_TBDR_SHADER_OPT;
        if (view.fastNearestSampling()) bits |= BIT_FAST_NEAREST;
        if (view.fp16ShaderMath()) bits |= BIT_FP16_SHADER_MATH;
        if (view.earlyFragmentTests()) bits |= BIT_EARLY_FRAGMENT_TESTS;
        if (view.neonQuadOptimizer()) bits |= BIT_NEON_QUAD_OPT;
        if (view.greedyQuadMerging()) bits |= BIT_GREEDY_QUAD_MERGE;
        if (view.umaZeroCopyStaging()) bits |= BIT_UMA_ZERO_COPY;
        if (view.frontToBackSorting()) bits |= BIT_FRONT_TO_BACK;
        if (view.tightAabbCulling()) bits |= BIT_TIGHT_AABB_CULL;
        if (view.vulkanHiZCulling()) bits |= BIT_VULKAN_HIZ;
        if (view.indirectBatchConsolidation()) bits |= BIT_INDIRECT_BATCH;
        if (view.pCoreThreadPinning()) bits |= BIT_PCORE_PINNING;
        if (view.entityParticleOpt()) bits |= BIT_ENTITY_PARTICLE_OPT;
        if (view.phase2VulkanOpt()) bits |= BIT_P2_VULKAN;
        if (view.phase2UmaOpt()) bits |= BIT_P2_UMA;
        if (view.phase2SchedOpt()) bits |= BIT_P2_SCHED;
        if (view.phase2SoftwareHiZ()) bits |= BIT_P2_HIZ;
        if (view.phase2ShaderOpt()) bits |= BIT_P2_SHADER;
        if (view.terrainSpirvOpt()) bits |= BIT_TERRAIN_SPIRV_OPT;
        if (view.innerLeafSolidDemotion()) bits |= BIT_INNER_LEAF_SOLID;
        if (view.circularRenderDistance()) bits |= BIT_CIRCULAR_RD_CULL;
        return bits;
    }

    public static boolean isActive() {
        return (featureBits & BIT_ENABLED) != 0;
    }

    public static boolean hasFeature(int bit) {
        return (featureBits & bit) != 0;
    }

    public static void registerInitHook(Runnable hook) {
        if (hook != null) initHooks.add(hook);
    }

    public static void registerFrameStartHook(Runnable hook) {
        if (hook != null) frameStartHooks.add(hook);
    }

    public static void runInitHooks() {
        BorealiumTelemetryGate.setStateChangeListener(BorealiumServices::refreshFeatureBits);
        refreshFeatureBits();
        for (Runnable r : initHooks) {
            r.run();
        }
    }

    public static void onFrameStart() {
        BorealiumTelemetryGate.onFrameStart();
        if (!frameStartHooks.isEmpty()) {
            for (Runnable r : frameStartHooks) {
                r.run();
            }
        }
    }
}
