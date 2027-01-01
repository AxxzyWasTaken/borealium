package org.aurora.borealium.vk2;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.compat.PolydiumCoexistPolicy;
import org.aurora.borealium.uma2.UmaHardwareGate;
import org.lwjgl.vulkan.VK10;

import java.util.Locale;

/**
 * Policy, eligibility rules, slot sizing, binding resolution, and diagnostics for zero-copy
 * UMA ring-sliced buffer uploads ({@code -Dborealium.directUmaUploads}).
 *
 * <p>Eliminates per-frame {@code vkCmdCopyBuffer} compute-copy dispatches for small
 * {@code writeToBuffer} targets ({@code <= 128 KiB}, such as {@code GlobalSettingsUniform},
 * {@code ProjectionMatrixBuffer}, and {@code ModelInstancing} texel/instance buffers) by
 * redirecting them into per-buffer persistently-mapped
 * {@code DEVICE_LOCAL | HOST_VISIBLE | HOST_COHERENT} slot rings tracked by submission timeline
 * index so no in-flight GPU frame or earlier render pass in the same frame is ever overwritten.</p>
 */
public final class DirectUmaUploads {
    /** {@code true}, {@code false}, or unset (on in Polydium Mode 2 only). */
    public static final String SYSPROP = "borealium.directUmaUploads";
    /** {@code false} disables {@code USAGE_UNIFORM_TEXEL_BUFFER} ring admission for A/B testing (default {@code true}). */
    public static final String TEXEL_BUFFERS_SYSPROP = "borealium.directUmaTexelBuffers";

    public static final long MAX_DIRECT_BYTES = 128L * 1024L;
    public static final long MIN_SLOT_ALIGNMENT = 256L;

    public static final int ALLOWED_BIND_TARGET_MASK =
            GpuBuffer.USAGE_UNIFORM
                    | GpuBuffer.USAGE_VERTEX
                    | GpuBuffer.USAGE_INDEX
                    | GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER;

    public static final int DISALLOWED_USAGE_MASK =
            GpuBuffer.USAGE_MAP_READ
                    | GpuBuffer.USAGE_MAP_WRITE
                    | GpuBuffer.USAGE_COPY_SRC
                    | GpuBuffer.USAGE_INDIRECT_PARAMETERS;

    private static volatile Boolean configured;
    private static volatile Boolean configuredOverrideForTesting;
    private static volatile Boolean texelBuffersConfigured;
    private static volatile Boolean texelBuffersOverrideForTesting;
    private static volatile Boolean safeUmaOverrideForTesting;

    // Render-thread-only diagnostic counters (plain longs avoid per-upload atomic RMW barriers).
    private static long uploadsDirect;
    private static long fallbacks;
    private static long ringExhaustions;

    private DirectUmaUploads() {
    }

    /**
     * Unset means enabled in Polydium Mode 2 only. Explicit {@code true} also enables standalone
     * (without Polydium), but never Mode 1 where Borealium's encoder/render-pass mixins are stood
     * down.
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

    public static boolean isTexelBuffersEnabled(String property) {
        if (property == null) {
            return true;
        }
        return !"false".equalsIgnoreCase(property.trim());
    }

    public static boolean isTexelBuffersEnabled() {
        Boolean override = texelBuffersOverrideForTesting;
        if (override != null) {
            return override;
        }
        Boolean value = texelBuffersConfigured;
        if (value == null) {
            value = isTexelBuffersEnabled(System.getProperty(TEXEL_BUFFERS_SYSPROP));
            texelBuffersConfigured = value;
        }
        return value;
    }

    public static boolean isSafeUma() {
        Boolean override = safeUmaOverrideForTesting;
        if (override != null) {
            return override;
        }
        return UmaHardwareGate.isSafeCoherentUma();
    }

    public static boolean isActive() {
        return isConfigured()
                && VulkanFastPathConfig.isDirectUmaUploadsEnabled()
                && isSafeUma();
    }

    /**
     * Returns {@code true} when a {@code VulkanGpuBuffer.Direct} with the given usage mask and
     * byte size may be backed by a {@link DirectUmaSlotRing}.
     */
    public static boolean isEligibleBuffer(int usage, long size) {
        return isEligibleBuffer(usage, size, isTexelBuffersEnabled());
    }

    public static boolean isEligibleBuffer(int usage, long size, boolean allowTexelBuffers) {
        if (size <= 0L || size > MAX_DIRECT_BYTES) {
            return false;
        }
        if ((usage & GpuBuffer.USAGE_COPY_DST) == 0 || (usage & DISALLOWED_USAGE_MASK) != 0) {
            return false;
        }
        if (!allowTexelBuffers && (usage & GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER) != 0) {
            return false;
        }
        int allowedMask = allowTexelBuffers
                ? ALLOWED_BIND_TARGET_MASK
                : (ALLOWED_BIND_TARGET_MASK & ~GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER);
        return (usage & allowedMask) != 0;
    }

    /**
     * Computes a safe slot alignment that satisfies {@code minUniformBufferOffsetAlignment},
     * {@code minTexelBufferOffsetAlignment}, and cache-line / UMA alignment (>= 256 bytes).
     */
    public static long computeSlotAlignment(long minUniformBufferOffsetAlignment) {
        return computeSlotAlignment(minUniformBufferOffsetAlignment, 0L);
    }

    public static long computeSlotAlignment(
            long minUniformBufferOffsetAlignment,
            long minTexelBufferOffsetAlignment) {
        long align = Math.max(
                MIN_SLOT_ALIGNMENT,
                Math.max(minUniformBufferOffsetAlignment, minTexelBufferOffsetAlignment));
        // Round non-power-of-two values up to the next power of two (capped safely).
        if ((align & (align - 1L)) != 0L) {
            long highest = Long.highestOneBit(align);
            align = highest > 0L && highest < (1L << 30) ? (highest << 1) : MIN_SLOT_ALIGNMENT;
        }
        return align;
    }

    public static long computeSlotStride(long bufferSize, long alignment) {
        return computeSlotStride(bufferSize, alignment, 0L);
    }

    public static long computeSlotStride(
            long bufferSize,
            long minUniformBufferOffsetAlignment,
            long minTexelBufferOffsetAlignment) {
        long safeAlign = computeSlotAlignment(minUniformBufferOffsetAlignment, minTexelBufferOffsetAlignment);
        long safeSize = Math.max(1L, bufferSize);
        return ((safeSize + safeAlign - 1L) / safeAlign) * safeAlign;
    }

    public static int computeSlotCount(long bufferSize) {
        if (bufferSize <= 4096L) {
            return 16;
        }
        if (bufferSize <= 16384L) {
            return 12;
        }
        return 8;
    }

    public static int toVkBufferUsageFlags(int gpuUsage) {
        int vkUsage = VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
        if ((gpuUsage & GpuBuffer.USAGE_UNIFORM) != 0) {
            vkUsage |= VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT;
        }
        if ((gpuUsage & GpuBuffer.USAGE_VERTEX) != 0) {
            vkUsage |= VK10.VK_BUFFER_USAGE_VERTEX_BUFFER_BIT;
        }
        if ((gpuUsage & GpuBuffer.USAGE_INDEX) != 0) {
            vkUsage |= VK10.VK_BUFFER_USAGE_INDEX_BUFFER_BIT;
        }
        if ((gpuUsage & GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER) != 0) {
            vkUsage |= VK10.VK_BUFFER_USAGE_UNIFORM_TEXEL_BUFFER_BIT;
        }
        return vkUsage;
    }

    /**
     * Returns {@code true} when {@code vkBuffer} matches either a persistent
     * {@code VulkanGpuBuffer.Direct}'s base handle or its active {@link DirectUmaSlotRing} handle.
     */
    public static boolean isPersistentDirectVkBuffer(Object gpuBuffer, long vkBuffer) {
        if (vkBuffer == 0L) {
            return false;
        }
        if (gpuBuffer instanceof VulkanGpuBuffer.Direct direct && direct.vkBuffer() == vkBuffer) {
            return true;
        }
        return resolveActiveVkBuffer(gpuBuffer) == vkBuffer;
    }

    /**
     * Evicts all cached {@code VkBufferView} handles belonging to {@code ring.vkBuffer()} strictly
     * before destroying the ring's backing {@code VkBuffer} via VMA.
     */
    public static void destroyRingAfterEvictingViews(
            DirectUmaSlotRing ring,
            VulkanDeviceVk2Access deviceAccess,
            long vmaAllocator) {
        if (ring == null) {
            return;
        }
        long ringHandle = ring.vkBuffer();
        if (deviceAccess != null && ringHandle != 0L) {
            deviceAccess.vk2$invalidateBufferViews(ringHandle);
        }
        ring.destroy(vmaAllocator);
    }

    public static boolean hasActiveRing(Object gpuBuffer) {
        if (gpuBuffer instanceof DirectUmaBufferAccess acc) {
            DirectUmaSlotRing ring = acc.vk2$directUmaRing();
            return ring != null && ring.isActive();
        }
        return false;
    }

    /** Returns the active ring's {@code VkBuffer} handle, or {@code 0L} if no ring is active. */
    public static long resolveActiveVkBuffer(Object gpuBuffer) {
        if (gpuBuffer instanceof DirectUmaBufferAccess acc) {
            DirectUmaSlotRing ring = acc.vk2$directUmaRing();
            if (ring != null && ring.isActive()) {
                return ring.vkBuffer();
            }
        }
        return 0L;
    }

    public static long resolveVkBuffer(VulkanGpuBuffer buffer) {
        long direct = resolveActiveVkBuffer(buffer);
        return direct != 0L ? direct : buffer.vkBuffer();
    }

    public static long resolveOffset(Object gpuBuffer, long sliceOffset) {
        if (gpuBuffer instanceof DirectUmaBufferAccess acc) {
            DirectUmaSlotRing ring = acc.vk2$directUmaRing();
            if (ring != null && ring.isActive()) {
                return ring.activeOffset() + sliceOffset;
            }
        }
        return sliceOffset;
    }

    public static void markBound(Object gpuBuffer, long currentSubmitIndex) {
        if (currentSubmitIndex <= 0L) {
            return;
        }
        if (gpuBuffer instanceof DirectUmaBufferAccess acc) {
            DirectUmaSlotRing ring = acc.vk2$directUmaRing();
            if (ring != null && ring.isActive()) {
                ring.markBound(currentSubmitIndex);
            }
        }
    }

    public static void recordDirectUpload() {
        uploadsDirect++;
    }

    public static void recordFallback() {
        fallbacks++;
    }

    public static void recordRingExhaustion() {
        ringExhaustions++;
        fallbacks++;
    }

    public static long uploadsDirect() {
        return uploadsDirect;
    }

    public static long fallbacks() {
        return fallbacks;
    }

    public static long ringExhaustions() {
        return ringExhaustions;
    }

    /** {@code umaDirect=ON (N, fallbacks=F)} or {@code umaDirect=off}. */
    public static String statusText() {
        if (!isConfigured() || !VulkanFastPathConfig.isDirectUmaUploadsEnabled()) {
            return "umaDirect=off";
        }
        return "umaDirect=ON (" + uploadsDirect + ", fallbacks=" + fallbacks + ")";
    }

    static void setConfiguredForTesting(Boolean value) {
        configuredOverrideForTesting = value;
    }

    static void setTexelBuffersEnabledForTesting(Boolean value) {
        texelBuffersOverrideForTesting = value;
    }

    static void setSafeUmaOverrideForTesting(Boolean value) {
        safeUmaOverrideForTesting = value;
    }

    static void resetForTesting() {
        configuredOverrideForTesting = null;
        texelBuffersOverrideForTesting = null;
        safeUmaOverrideForTesting = null;
        configured = null;
        texelBuffersConfigured = null;
        uploadsDirect = 0L;
        fallbacks = 0L;
        ringExhaustions = 0L;
    }
}
