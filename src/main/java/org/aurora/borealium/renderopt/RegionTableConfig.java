package org.aurora.borealium.renderopt;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.DeviceFeatures;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.api.device.GpuDevice;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.gpudriven.GpuDrivenCaps;
import org.aurora.borealium.shader.BorealiumShaderOptimizer;
import org.aurora.borealium.shader.BorealiumShaderTransformer;
import org.aurora.borealium.shader2.ShaderPackCompatGuard;

/**
 * Runtime configuration and Vulkan capability gating for Target #4 ({@code u_RegionTable[256]}
 * UBO + {@code gl_BaseInstance}, eliminating per-region {@code vkCmdPushConstants} root-table
 * rebuilds in Honeykrisp).
 *
 * <p>Controlled via {@code -Dborealium.regionTableUbo} (default {@code false}, opt-in only;
 * live M4 Max A/B proved Honeykrisp's push-only fast path beats UBO indirection).</p>
 */
public final class RegionTableConfig {
    public static final String SYSPROP_REGION_TABLE_UBO = "borealium.regionTableUbo";

    private static final boolean DEFAULT_ENABLED =
        Boolean.getBoolean(SYSPROP_REGION_TABLE_UBO);

    private static volatile Boolean enabledOverrideForTest;
    private static volatile Boolean deviceSupportedOverrideForTest;
    private static volatile Boolean deviceSupportedCached;

    private RegionTableConfig() {}

    public static boolean isSyspropEnabled() {
        Boolean override = enabledOverrideForTest;
        return override != null ? override : DEFAULT_ENABLED;
    }

    /**
     * Returns {@code true} iff the active RenderPearl device is Vulkan and exposes
     * {@code shaderDrawParameters} (required for {@code gl_BaseInstance}).
     */
    public static boolean isDeviceSupported() {
        Boolean override = deviceSupportedOverrideForTest;
        if (override != null) {
            return override;
        }
        Boolean cached = deviceSupportedCached;
        if (cached != null) {
            return cached;
        }
        try {
            GpuDevice device = RenderSystem.tryGetDevice();
            if (device == null) {
                return false;
            }
            DeviceInfo info = device.getDeviceInfo();
            if (info == null) {
                return false;
            }
            DeviceFeatures features = info.features();
            boolean supported = "Vulkan".equals(info.backendName())
                && features != null
                && features.shaderDrawParameters();
            deviceSupportedCached = supported;
            return supported;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Master gate determining whether Sodium terrain pipelines should be compiled with
     * {@code u_RegionTable[256]} UBO + {@code pushConstantSize = 0} instead of per-region
     * 20-byte push constants.
     */
    public static boolean isActiveForPipeline() {
        if (!isSyspropEnabled()) {
            return false;
        }
        if (!BorealiumServices.isActive()
            || !BorealiumServices.hasFeature(BorealiumServices.BIT_TBDR_SHADER_OPT)
            || !RenderOptConfig.isEnabled()) {
            return false;
        }
        if (!isDeviceSupported()) {
            return false;
        }
        if (ShaderPackCompatGuard.isExternalShaderPackActive()) {
            return false;
        }
        if (BorealiumShaderTransformer.isCompanionTerrainPatchDetected()) {
            return false;
        }
        // When SGVulkanite active split yields to DefaultChunkRendererNoFadeMixin (which uses
        // Sodium's vanilla push-constant loop), keep push constants so pipeline layout matches.
        if (BorealiumShaderOptimizer.isNoFadeSplitActive()) {
            return false;
        }
        // Experimental GPU-driven compute culling submits its own push constants.
        if (GpuDrivenCaps.isStartupOptInEnabled()) {
            return false;
        }
        return true;
    }

    public static void setEnabledForTesting(Boolean override) {
        enabledOverrideForTest = override;
    }

    public static void setDeviceSupportedForTesting(Boolean override) {
        deviceSupportedOverrideForTest = override;
    }

    public static void resetForTesting() {
        enabledOverrideForTest = null;
        deviceSupportedOverrideForTest = null;
        deviceSupportedCached = null;
    }
}
