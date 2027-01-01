package org.aurora.borealium.vk2;

import java.util.Collection;
import java.util.Locale;

/**
 * Identifies Apple Silicon / Mesa Honeykrisp GPUs and computes optimal
 * Vulkan backend and shader-stage masks for Honeykrisp fast paths.
 */
public final class HoneykrispGpuDetector {
    /** Apple PCI / Khronos vendor ID. */
    public static final int APPLE_VENDOR_ID = 0x106B;

    /** {@code VK_SHADER_STAGE_VERTEX_BIT}. */
    public static final int VK_SHADER_STAGE_VERTEX_BIT = 0x00000001;
    /** {@code VK_SHADER_STAGE_FRAGMENT_BIT}. */
    public static final int VK_SHADER_STAGE_FRAGMENT_BIT = 0x00000010;
    /** {@code VK_SHADER_STAGE_COMPUTE_BIT}. */
    public static final int VK_SHADER_STAGE_COMPUTE_BIT = 0x00000020;
    /** {@code VK_SHADER_STAGE_TASK_BIT_EXT}. */
    public static final int VK_SHADER_STAGE_TASK_BIT_EXT = 0x00000040;
    /** {@code VK_SHADER_STAGE_MESH_BIT_EXT}. */
    public static final int VK_SHADER_STAGE_MESH_BIT_EXT = 0x00000080;
    /** {@code VK_SHADER_STAGE_ALL}. */
    public static final int VK_SHADER_STAGE_ALL = 0x7FFFFFFF;

    /** Exact push-constant stage mask for standard graphics pipelines: VERTEX | FRAGMENT. */
    public static final int GRAPHICS_PUSH_CONSTANT_STAGES =
            VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT;

    /** Push-constant stage mask when VK_EXT_mesh_shader is active: VERTEX | FRAGMENT | TASK_EXT | MESH_EXT. */
    public static final int GRAPHICS_AND_MESH_PUSH_CONSTANT_STAGES =
            GRAPHICS_PUSH_CONSTANT_STAGES | VK_SHADER_STAGE_TASK_BIT_EXT | VK_SHADER_STAGE_MESH_BIT_EXT;

    private static volatile int activeDeviceVendorId = 0;

    private HoneykrispGpuDetector() {
    }

    public static void recordActiveDeviceVendorId(int vendorId) {
        activeDeviceVendorId = vendorId;
    }

    public static int getActiveDeviceVendorId() {
        return activeDeviceVendorId;
    }

    /**
     * Returns {@code true} if the GPU is an Apple Silicon / Mesa Honeykrisp device.
     */
    public static boolean isHoneykrispOrApple(
            int vendorId,
            String deviceName,
            String vendorName,
            String driverInfo) {
        if (vendorId == APPLE_VENDOR_ID) {
            return true;
        }
        return matchesHoneykrispOrApple(deviceName)
                || matchesHoneykrispOrApple(vendorName)
                || matchesHoneykrispOrApple(driverInfo);
    }

    /**
     * Returns {@code true} when Sodium should prefer {@code VK_INDIRECT} over
     * {@code VK_MULTIDRAW} to unlock Honeykrisp's G17P GPU indirect coalescer,
     * preamble hoisting, and tight template emitter.
     */
    public static boolean shouldPreferVkIndirect(
            boolean isVulkan,
            boolean supportsMultiDrawIndirect,
            int vendorId,
            String deviceName,
            String vendorName,
            String driverInfo) {
        if (!VulkanFastPathConfig.isHoneykrispIndirectEnabled()) {
            return false;
        }
        if (!isVulkan || !supportsMultiDrawIndirect) {
            return false;
        }
        return isHoneykrispOrApple(vendorId, deviceName, vendorName, driverInfo);
    }

    /**
     * Computes the exact push-constant {@code VkShaderStageFlags} mask for graphics
     * pipelines, avoiding {@code VK_SHADER_STAGE_ALL} (which dirties compute / RT
     * stage state and stalls fast-path emitters).
     *
     * <p>Never includes {@code VK_SHADER_STAGE_COMPUTE_BIT} or ray-tracing bits.
     */
    public static int computePushConstantStageMask(boolean meshShaderEnabled) {
        if (!VulkanFastPathConfig.isNarrowPushConstantStagesEnabled()) {
            return VK_SHADER_STAGE_ALL;
        }
        return meshShaderEnabled
                ? GRAPHICS_AND_MESH_PUSH_CONSTANT_STAGES
                : GRAPHICS_PUSH_CONSTANT_STAGES;
    }

    /**
     * Detects whether {@code VK_EXT_mesh_shader} is present in a device's enabled
     * extension list (RenderPearl prefixes entries with {@code "Device: "} or uses
     * raw extension names).
     */
    public static boolean hasMeshShaderExtension(Collection<String> extensions) {
        if (extensions == null || extensions.isEmpty()) {
            return false;
        }
        for (String ext : extensions) {
            if (ext != null && ext.contains("VK_EXT_mesh_shader")) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesHoneykrispOrApple(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        String lower = value.toLowerCase(Locale.ROOT);
        if (lower.contains("honeykrisp")) {
            return true;
        }
        return containsWord(lower, "apple");
    }

    private static boolean containsWord(String text, String word) {
        int len = text.length();
        int wlen = word.length();
        int idx = text.indexOf(word);
        while (idx >= 0) {
            boolean leftOk = idx == 0 || !Character.isLetterOrDigit(text.charAt(idx - 1));
            int end = idx + wlen;
            boolean rightOk = end == len || !Character.isLetterOrDigit(text.charAt(end));
            if (leftOk && rightOk) {
                return true;
            }
            idx = text.indexOf(word, idx + 1);
        }
        return false;
    }
}
