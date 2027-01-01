package org.aurora.borealium.vk2;

import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.compat.PolydiumCoexistPolicy;
import org.aurora.borealium.gpudriven.GpuDrivenTerrainController;
import org.aurora.borealium.renderopt.RegionTableConfig;

import java.util.Locale;

/**
 * Policy, runtime switch, and diagnostics for direct CPU-indexed terrain draws
 * ({@code -Dborealium.directTerrainDraws}).
 *
 * <p>On Honeykrisp, {@code vkCmdDrawIndexedIndirect} with {@code >= 16} draws triggers a
 * {@code pre_gfx} CDM compute dispatch ({@code libagx_build_indirect_vdm_coalesce}) and stream-link
 * invalidation before VDM can start. Because Sodium's {@code MultiDrawBatch} already holds the
 * exact CPU-side draw list, emitting a tight native {@code vkCmdDrawIndexed} batch via
 * {@link NativeCommandStreamEncoder#OP_DRAW_INDEXED_BATCH} avoids all per-frame terrain CDM
 * dispatches and hits Honeykrisp's fast direct-draw VDM emitter.</p>
 */
public final class DirectTerrainDraws {
    /** {@code true}, {@code false}, or unset (on in Polydium Mode 2 only). */
    public static final String SYSPROP = "borealium.directTerrainDraws";
    /** {@code true} (default) or {@code false}: emit {@code OP_DRAW_MULTI_INDEXED_EXT} when available. */
    public static final String MULTI_DRAW_SYSPROP = "borealium.terrainMultiDraw";

    private static volatile Boolean configured;
    private static volatile Boolean configuredOverrideForTesting;
    private static volatile Boolean gpuDrivenOverrideForTesting;
    private static volatile Boolean terrainMultiDraw;
    private static volatile Boolean terrainMultiDrawOverrideForTesting;

    // Render-thread-only diagnostic counters (plain longs avoid per-batch atomic RMW barriers).
    private static long batchesDirect;
    private static long drawsDirect;

    private DirectTerrainDraws() {
    }

    /**
     * Unset means enabled in Polydium Mode 2 only. Explicit {@code true} also enables standalone
     * (without Polydium), but never Mode 1 where Borealium's render-pass mixins are stood down.
     */
    public static boolean isConfigured(String property, boolean polydiumLoaded, boolean mode2) {
        String value = property == null ? "" : property.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) {
            return polydiumLoaded && mode2;
        }
        if (!"true".equals(value)) {
            return false;
        }
        return !polydiumLoaded || mode2;
    }

    public static boolean isConfigured() {
        Boolean override = configuredOverrideForTesting;
        if (override != null) {
            return override;
        }
        Boolean value = configured;
        if (value == null) {
            value = isConfigured(
                    System.getProperty(SYSPROP),
                    ModCompatMatrix.hasPolydiumSafe(),
                    PolydiumCoexistPolicy.isVulkanTakeoverActive(PolydiumCoexistPolicy::isModLoadedSafe));
            configured = value;
        }
        return value;
    }

    private static boolean isGpuDrivenActive() {
        Boolean override = gpuDrivenOverrideForTesting;
        if (override != null) {
            return override;
        }
        try {
            return GpuDrivenTerrainController.isFrameActive();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isActive() {
        return isConfigured()
                && VulkanFastPathConfig.isDirectTerrainDrawsEnabled()
                && !isGpuDrivenActive()
                && !RegionTableConfig.isActiveForPipeline();
    }

    public static boolean isTerrainMultiDrawEnabled(String property) {
        if (property == null) {
            return true;
        }
        return !"false".equalsIgnoreCase(property.trim());
    }

    public static boolean isTerrainMultiDrawEnabled() {
        Boolean override = terrainMultiDrawOverrideForTesting;
        if (override != null) {
            return override;
        }
        Boolean value = terrainMultiDraw;
        if (value == null) {
            value = isTerrainMultiDrawEnabled(System.getProperty(MULTI_DRAW_SYSPROP));
            terrainMultiDraw = value;
        }
        return value;
    }

    public static void recordDirectBatch(int drawCount) {
        if (drawCount > 0) {
            batchesDirect++;
            drawsDirect += drawCount;
        }
    }

    public static long batchesDirect() {
        return batchesDirect;
    }

    public static long drawsDirect() {
        return drawsDirect;
    }

    /** {@code directDraws=ON (N)} or {@code directDraws=off}. */
    public static String statusText() {
        if (!isConfigured() || !VulkanFastPathConfig.isDirectTerrainDrawsEnabled()) {
            return "directDraws=off";
        }
        return "directDraws=ON (" + drawsDirect + ")";
    }

    static void setConfiguredForTesting(Boolean value) {
        configuredOverrideForTesting = value;
    }

    static void setGpuDrivenOverrideForTesting(Boolean value) {
        gpuDrivenOverrideForTesting = value;
    }

    static void setTerrainMultiDrawOverrideForTesting(Boolean value) {
        terrainMultiDrawOverrideForTesting = value;
    }

    static void resetForTesting() {
        configuredOverrideForTesting = null;
        gpuDrivenOverrideForTesting = null;
        configured = null;
        terrainMultiDrawOverrideForTesting = null;
        terrainMultiDraw = null;
        batchesDirect = 0L;
        drawsDirect = 0L;
    }
}
