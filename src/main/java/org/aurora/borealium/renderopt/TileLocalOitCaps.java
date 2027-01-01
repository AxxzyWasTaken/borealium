package org.aurora.borealium.renderopt;

import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.vk2.VulkanCoreDispatch;
import org.aurora.borealium.vk2.VulkanFastPathConfig;
import org.lwjgl.vulkan.KHRDynamicRenderingLocalRead;
import org.lwjgl.vulkan.VK14;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceDynamicRenderingLocalReadFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runtime Vulkan capability registry, feature-set builder, and safety latches for
 * Tile-Local In-Pass Wavelet OIT ({@code VK_KHR_dynamic_rendering_local_read} / Vulkan 1.4).
 *
 * <p>Guarantees zero overhead and 100% transparent fallback when:
 * <ul>
 *   <li>{@code VK_KHR_dynamic_rendering_local_read} (or Vulkan 1.4 core) is unavailable or
 *       {@code dynamicRenderingLocalRead} was not enabled on the logical {@code VkDevice}.</li>
 *   <li>Dispatch entry points ({@code vkCmdSetRenderingAttachmentLocations[KHR]} or
 *       {@code vkCmdSetRenderingInputAttachmentIndices[KHR]}) are absent.</li>
 *   <li>Polydium is loaded (which lowers dynamic rendering to legacy {@code VkRenderPass}).</li>
 *   <li>The kill-switch {@code -Dborealium.tileLocalOit=false} or live Borealium toggle is off.</li>
 *   <li>Any runtime fallback, incompatible pipeline, or non-local read latch fires.</li>
 * </ul>
 */
public final class TileLocalOitCaps {
    private static final Logger LOGGER = LoggerFactory.getLogger("Borealium/TileLocalOit");

    /** System property kill-switch (defaults to {@code true}). */
    public static final String SYSPROP_KEY = "borealium.tileLocalOit";

    private static volatile FeatureSet localReadFeatureSet;

    private static volatile boolean deviceInitialized;
    private static volatile boolean deviceFeatureEnabled;
    private static volatile boolean dispatchAvailable;
    private static volatile int maxColorAttachments;
    private static volatile int vkApiVersion;

    private static volatile boolean incompatiblePipelineLatched;
    private static volatile boolean nonLocalReadLatched;
    private static volatile boolean runtimeFallbackLatched;
    private static volatile boolean compositeShaderVanilla = true;
    private static volatile boolean oitSampleIncludeVanilla = true;
    private static volatile String latchReason = "";

    private static final AtomicBoolean LATCH_LOGGED = new AtomicBoolean(false);
    private static volatile Boolean syspropOverrideForTesting;

    private TileLocalOitCaps() {}

    /**
     * Returns the optional RenderPearl {@link FeatureSet} requesting
     * {@code VK_KHR_dynamic_rendering_local_read} and
     * {@code VkPhysicalDeviceDynamicRenderingLocalReadFeaturesKHR.dynamicRenderingLocalRead}.
     */
    public static FeatureSet dynamicRenderingLocalReadFeatureSet() {
        FeatureSet current = localReadFeatureSet;
        if (current != null) {
            return current;
        }
        synchronized (TileLocalOitCaps.class) {
            if (localReadFeatureSet == null) {
                VulkanPNextStruct localReadStruct =
                        new VulkanPNextStruct(VkPhysicalDeviceDynamicRenderingLocalReadFeaturesKHR.class);
                VulkanFeature localReadFeature =
                        new VulkanFeature(localReadStruct, "dynamicRenderingLocalRead");
                localReadFeatureSet = new FeatureSet(
                        "Borealium Dynamic Rendering Local Read",
                        Set.of(KHRDynamicRenderingLocalRead.VK_KHR_DYNAMIC_RENDERING_LOCAL_READ_EXTENSION_NAME),
                        Set.of(localReadFeature)
                );
            }
            return localReadFeatureSet;
        }
    }

    /**
     * Returns {@code true} unless {@code -Dborealium.tileLocalOit=false} is set.
     */
    public static boolean isSyspropEnabled() {
        Boolean override = syspropOverrideForTesting;
        if (override != null) {
            return override;
        }
        String raw = System.getProperty(SYSPROP_KEY);
        if (raw == null || raw.isEmpty()) {
            return true;
        }
        return Boolean.parseBoolean(raw);
    }

    /**
     * Returns {@code true} iff Borealium should append {@link #dynamicRenderingLocalReadFeatureSet()}
     * to RenderPearl's optional Vulkan feature sets at device creation.
     */
    public static boolean shouldRequestFeatureSet() {
        if (!isSyspropEnabled()) {
            return false;
        }
        if (RenderOptConfig.isPolydiumLegacyVulkanActiveSafe()) {
            return false;
        }
        return BorealiumServices.hasFeature(BorealiumServices.BIT_P2_VULKAN);
    }

    /**
     * Pure capability evaluator for unit tests and live device initialization.
     */
    public static boolean evaluateDeviceSupport(
            boolean featureEnabled,
            boolean hasDynamicRendering,
            boolean hasSynchronization2,
            boolean hasLocalReadDispatch,
            int deviceMaxColorAttachments) {
        return featureEnabled
                && hasDynamicRendering
                && hasSynchronization2
                && hasLocalReadDispatch
                && deviceMaxColorAttachments >= TileLocalOitMapping.COLOR_ATTACHMENT_COUNT;
    }

    /**
     * Called from {@code VulkanDeviceVk2Mixin} during {@code VulkanDevice.<init>} while
     * {@code physicalDevice} is still open.
     */
    public static void onVulkanDeviceInitialized(
            VkDevice vkDevice,
            VulkanPhysicalDevice physicalDevice,
            FeatureSet enabledFeatures) {
        boolean featureOn = false;
        if (enabledFeatures != null) {
            try {
                featureOn = enabledFeatures.contains(dynamicRenderingLocalReadFeatureSet());
            } catch (Throwable t) {
                LOGGER.warn("Failed to query dynamicRenderingLocalRead enabled state: {}", t.getMessage());
            }
        }
        int apiVer = 0;
        int maxColorAtts = 0;
        if (physicalDevice != null) {
            VkPhysicalDeviceProperties props = physicalDevice.vkPhysicalDeviceProperties();
            if (props != null) {
                apiVer = props.apiVersion();
                if (props.limits() != null) {
                    maxColorAtts = props.limits().maxColorAttachments();
                }
            }
        }
        boolean hasDyn = VulkanCoreDispatch.hasDynamicRendering(vkDevice);
        boolean hasSync2 = VulkanCoreDispatch.hasSynchronization2(vkDevice);
        boolean hasLocalRead = VulkanCoreDispatch.hasDynamicRenderingLocalRead(vkDevice);

        // If a Vulkan 1.4 logical device enabled dynamicRenderingLocalRead without the KHR
        // extension name in enabledFeatures, only trust it if enabledFeatures explicitly
        // contains the feature struct (RenderPearl always creates VK 1.2 instances + KHR).
        boolean core14Present = apiVer >= VK14.VK_API_VERSION_1_4
                && vkDevice != null
                && vkDevice.getCapabilities() != null
                && vkDevice.getCapabilities().vkCmdSetRenderingAttachmentLocations != 0L;

        deviceFeatureEnabled = featureOn;
        dispatchAvailable = hasDyn && hasSync2 && hasLocalRead;
        maxColorAttachments = maxColorAtts;
        vkApiVersion = apiVer;
        incompatiblePipelineLatched = false;
        nonLocalReadLatched = false;
        runtimeFallbackLatched = false;
        compositeShaderVanilla = true;
        oitSampleIncludeVanilla = true;
        latchReason = "";
        LATCH_LOGGED.set(false);
        deviceInitialized = true;

        boolean supported = evaluateDeviceSupport(featureOn, hasDyn, hasSync2, hasLocalRead, maxColorAtts);
        LOGGER.info(
                "TileLocalOit initialized: supported={} (feature={}, dispatch={}, core14={}, maxColorAttachments={}, sysprop={})",
                supported,
                featureOn,
                hasLocalRead,
                core14Present,
                maxColorAtts,
                isSyspropEnabled());
    }

    /**
     * Resets device capabilities and latches when {@code VulkanDevice.close()} executes.
     */
    public static void onDeviceClosed() {
        deviceInitialized = false;
        deviceFeatureEnabled = false;
        dispatchAvailable = false;
        maxColorAttachments = 0;
        vkApiVersion = 0;
        incompatiblePipelineLatched = false;
        nonLocalReadLatched = false;
        runtimeFallbackLatched = false;
        compositeShaderVanilla = true;
        oitSampleIncludeVanilla = true;
        latchReason = "";
        LATCH_LOGGED.set(false);
    }

    public static boolean isDeviceInitialized() {
        return deviceInitialized;
    }

    public static boolean isDeviceFeatureEnabled() {
        return deviceFeatureEnabled;
    }

    public static boolean isDispatchAvailable() {
        return dispatchAvailable;
    }

    public static int maxColorAttachments() {
        return maxColorAttachments;
    }

    public static int vkApiVersion() {
        return vkApiVersion;
    }

    /**
     * Returns {@code true} iff the active Vulkan device enabled
     * {@code dynamicRenderingLocalRead}, exposes all required dispatch pointers, and supports at
     * least 2 color attachments.
     */
    public static boolean isDeviceSupported() {
        return deviceInitialized
                && deviceFeatureEnabled
                && dispatchAvailable
                && maxColorAttachments >= TileLocalOitMapping.COLOR_ATTACHMENT_COUNT;
    }

    /**
     * Returns {@code true} iff Tile-Local OIT is enabled and healthy at runtime (device supported,
     * sysprop/toggle enabled, no incompatible pipeline / non-local-read / runtime fallback latched).
     */
    public static boolean isUsable() {
        return isDeviceSupported()
                && isSyspropEnabled()
                && RenderOptConfig.isEnabled()
                && VulkanFastPathConfig.isTileLocalOitEnabled()
                && isCompositeShaderVanilla()
                && !incompatiblePipelineLatched
                && !nonLocalReadLatched
                && !runtimeFallbackLatched;
    }

    /**
     * Returns {@code true} iff neither {@code core/oit_composite.fsh} nor
     * {@code oit_sample.glsl} has been overridden by a custom resource pack or mod.
     */
    public static boolean isCompositeShaderVanilla() {
        return compositeShaderVanilla && oitSampleIncludeVanilla;
    }

    public static void setCompositeShaderVanilla(boolean vanilla) {
        compositeShaderVanilla = vanilla;
    }

    public static void setOitSampleIncludeVanilla(boolean vanilla) {
        oitSampleIncludeVanilla = vanilla;
    }

    public static boolean isIncompatiblePipelineLatched() {
        return incompatiblePipelineLatched;
    }

    public static boolean isNonLocalReadLatched() {
        return nonLocalReadLatched;
    }

    public static boolean isRuntimeFallbackLatched() {
        return runtimeFallbackLatched;
    }

    public static String latchReason() {
        return latchReason;
    }

    public static void markIncompatiblePipeline(String reason) {
        incompatiblePipelineLatched = true;
        latchReason = reason != null ? reason : "incompatible pipeline";
        if (LATCH_LOGGED.compareAndSet(false, true)) {
            LOGGER.warn("Disabling Tile-Local OIT (incompatible pipeline): {}", latchReason);
        }
    }

    public static void markNonLocalReadDetected(String reason) {
        nonLocalReadLatched = true;
        latchReason = reason != null ? reason : "non-local read detected";
        if (LATCH_LOGGED.compareAndSet(false, true)) {
            LOGGER.warn("Disabling Tile-Local OIT (non-local attachment read detected): {}", latchReason);
        }
    }

    public static void tripRuntimeFallback(String reason) {
        runtimeFallbackLatched = true;
        latchReason = reason != null ? reason : "runtime fallback";
        if (LATCH_LOGGED.compareAndSet(false, true)) {
            LOGGER.warn("Falling back from Tile-Local OIT to standard OIT: {}", latchReason);
        }
    }

    // --- Test hooks ---

    public static void setDeviceSupportForTesting(
            boolean featureEnabled,
            boolean hasDispatch,
            int maxColorAtts,
            int apiVersion) {
        deviceInitialized = true;
        deviceFeatureEnabled = featureEnabled;
        dispatchAvailable = hasDispatch;
        maxColorAttachments = maxColorAtts;
        vkApiVersion = apiVersion;
    }

    public static void setSyspropOverrideForTesting(Boolean enabled) {
        syspropOverrideForTesting = enabled;
    }

    public static void resetForTesting() {
        onDeviceClosed();
        syspropOverrideForTesting = null;
    }
}
