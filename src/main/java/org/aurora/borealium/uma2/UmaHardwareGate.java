package org.aurora.borealium.uma2;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import org.aurora.borealium.api.BorealiumServices;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;

/**
 * Strict hardware gate for Apple Silicon / true Unified Memory Architecture (UMA) zero-copy paths.
 *
 * <p>Requires ALL of:
 * <ul>
 *   <li>Not disabled via {@code -Dborealium.uma.disable=true} or {@code -Dborealium.uma.p2.disable=true}</li>
 *   <li>Persistent VMA mapping active ({@code !borealium.uma.persistentMap.disable})</li>
 *   <li>{@code VkPhysicalDeviceProperties.deviceType == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU}</li>
 *   <li>{@code VkPhysicalDeviceMemoryProperties.memoryHeapCount == 1}</li>
 *   <li>Single heap has {@code VK_MEMORY_HEAP_DEVICE_LOCAL_BIT}</li>
 *   <li>At least one memory type has {@code DEVICE_LOCAL | HOST_VISIBLE | HOST_COHERENT}</li>
 * </ul>
 *
 * <p>This explicitly blocks discrete GPUs, including ReBAR / Smart Access Memory GPUs that expose
 * {@code DEVICE_LOCAL | HOST_VISIBLE | HOST_COHERENT} BAR memory over PCIe, as well as multi-heap
 * hybrid architectures.
 */
public final class UmaHardwareGate {
    private static final Logger LOGGER = LoggerFactory.getLogger("Borealium/UmaGate");

    public static final int REQUIRED_COHERENT_UMA_TYPE_FLAGS =
            VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT
                    | VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT
                    | VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;

    private static final boolean PERSISTENT_MAP_DISABLED =
            Boolean.getBoolean("borealium.uma.persistentMap.disable");
    private static final boolean UMA_KILL_SWITCHED =
            Boolean.getBoolean("borealium.uma.disable")
                    || Boolean.getBoolean("borealium.uma.p2.disable");

    private static volatile Boolean cachedSafeUma;
    private static volatile Field frontendBackendField;
    private static volatile boolean backendFieldLookupAttempted;

    private UmaHardwareGate() {}

    /**
     * Returns true when Phase 2B (UMA &amp; Render-Thread cache) optimizations are enabled
     * via {@link BorealiumServices#featureBits} (automatically turns OFF during A/B/B/A baseline
     * phases and non-p2uma track isolation).
     */
    public static boolean isPhase2UmaActive() {
        return (BorealiumServices.featureBits & BorealiumServices.BIT_P2_UMA) != 0;
    }

    /**
     * Layer 0 (persistent VMA mapping for host-visible buffers) is safe on all Vulkan GPUs
     * unless explicitly disabled via system property.
     */
    public static boolean isPersistentMappingEnabled() {
        return !PERSISTENT_MAP_DISABLED;
    }

    /**
     * Runtime gate combining the persistent-mapping property switch with live Phase 2B enable state.
     */
    public static boolean isPersistentMappingActive() {
        return isPhase2UmaActive() && isPersistentMappingEnabled();
    }

    /**
     * Returns true only when the active Vulkan physical device is proven to be a single-heap
     * integrated UMA GPU with coherent device-local host-visible memory and persistent mapping.
     */
    public static boolean isSafeCoherentUma() {
        if (!isPhase2UmaActive() || isKillSwitched() || !isPersistentMappingEnabled()) {
            return false;
        }
        Boolean cached = cachedSafeUma;
        if (cached != null) {
            return cached;
        }
        VulkanDevice vkDev = tryGetActiveVulkanDevice();
        if (vkDev == null) {
            return false;
        }
        boolean verified = probeVulkanDevice(vkDev);
        cachedSafeUma = verified;
        LOGGER.info("UMA zero-copy hardware gate result: {}", verified ? "ENABLED (verified single-heap coherent iGPU)" : "DISABLED (non-UMA or unsupported memory topology)");
        return verified;
    }

    /**
     * Pure deterministic gate evaluator for unit tests and runtime probing.
     */
    public static boolean evaluate(
            int deviceType,
            int memoryHeapCount,
            int heap0Flags,
            int[] memoryTypeFlags,
            boolean persistentMappingEnabled,
            boolean disabled
    ) {
        if (disabled || !persistentMappingEnabled) {
            return false;
        }
        if (deviceType != VK10.VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU) {
            return false;
        }
        if (memoryHeapCount != 1) {
            return false;
        }
        if ((heap0Flags & VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) == 0) {
            return false;
        }
        if (memoryTypeFlags == null || memoryTypeFlags.length == 0) {
            return false;
        }
        for (int flags : memoryTypeFlags) {
            if ((flags & REQUIRED_COHERENT_UMA_TYPE_FLAGS) == REQUIRED_COHERENT_UMA_TYPE_FLAGS) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns true if the memory types include a write-combined coherent device-local type
     * ({@code DEVICE_LOCAL | HOST_VISIBLE | HOST_COHERENT} without {@code HOST_CACHED}),
     * matching Honeykrisp Type 1 WC memory.
     */
    public static boolean hasWriteCombinedCoherentType(int[] memoryTypeFlags) {
        if (memoryTypeFlags == null) {
            return false;
        }
        for (int flags : memoryTypeFlags) {
            if ((flags & REQUIRED_COHERENT_UMA_TYPE_FLAGS) == REQUIRED_COHERENT_UMA_TYPE_FLAGS
                    && (flags & VK10.VK_MEMORY_PROPERTY_HOST_CACHED_BIT) == 0) {
                return true;
            }
        }
        return false;
    }

    private static boolean isKillSwitched() {
        return UMA_KILL_SWITCHED;
    }

    private static boolean probeVulkanDevice(VulkanDevice vulkanDevice) {
        try {
            VkDevice vkDevice = vulkanDevice.vkDevice();
            if (vkDevice == null) {
                return false;
            }
            VkPhysicalDevice physicalDevice = vkDevice.getPhysicalDevice();
            if (physicalDevice == null) {
                return false;
            }
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
                VK10.vkGetPhysicalDeviceProperties(physicalDevice, props);
                int deviceType = props.deviceType();

                VkPhysicalDeviceMemoryProperties memProps = VkPhysicalDeviceMemoryProperties.calloc(stack);
                VK10.vkGetPhysicalDeviceMemoryProperties(physicalDevice, memProps);
                int heapCount = memProps.memoryHeapCount();
                int heap0Flags = heapCount > 0 ? memProps.memoryHeaps(0).flags() : 0;

                int typeCount = memProps.memoryTypeCount();
                int[] typeFlags = new int[typeCount];
                for (int i = 0; i < typeCount; i++) {
                    typeFlags[i] = memProps.memoryTypes(i).propertyFlags();
                }

                return evaluate(
                        deviceType,
                        heapCount,
                        heap0Flags,
                        typeFlags,
                        isPersistentMappingEnabled(),
                        isKillSwitched()
                );
            }
        } catch (Throwable t) {
            LOGGER.warn("Failed to probe Vulkan physical device for UMA gate; defaulting to disabled", t);
            return false;
        }
    }

    static VulkanDevice tryGetActiveVulkanDevice() {
        try {
            GpuDevice device = RenderSystem.tryGetDevice();
            if (device instanceof FrontendGpuDevice frontend) {
                Field f = frontendBackendField;
                if (f == null && !backendFieldLookupAttempted) {
                    backendFieldLookupAttempted = true;
                    f = FrontendGpuDevice.class.getDeclaredField("backend");
                    f.setAccessible(true);
                    frontendBackendField = f;
                }
                if (f != null) {
                    Object backend = f.get(frontend);
                    if (backend instanceof VulkanDevice vkDev) {
                        return vkDev;
                    }
                }
            }
        } catch (Throwable ignored) {
            // Headless / pre-init / non-Vulkan backend.
        }
        return null;
    }

    static void resetCacheForTesting() {
        cachedSafeUma = null;
    }
}
