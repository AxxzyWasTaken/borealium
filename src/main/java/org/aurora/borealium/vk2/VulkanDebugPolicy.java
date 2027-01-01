package org.aurora.borealium.vk2;

import com.mojang.renderpearl.backend.vulkan.VulkanDebug;
import com.mojang.renderpearl.backend.vulkan.VulkanInstance;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.EXTDebugUtils;
import org.lwjgl.vulkan.EXTToolingInfo;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VKCapabilitiesInstance;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceToolProperties;

import java.lang.reflect.Field;
import java.nio.IntBuffer;
import java.util.Locale;
import java.util.Set;

/**
 * Classifies RenderPearl's active Vulkan debug state once at {@code VulkanDevice} initialization
 * so Borealium's command-stream and debug-group fast paths distinguish between:
 * <ul>
 *   <li>Bare {@code VK_EXT_debug_utils} label/default-error-level setups (e.g. MC's default
 *       {@code glDebugVerbosity=1} or {@code -DMC_DEBUG_ENABLED=true} / {@code --renderDebugLabels}
 *       with no validation layers or capture tools attached), where Panama FFM
 *       {@code Linker.Option.critical(false)} is safe and per-draw-group debug labels would only
 *       cause pointless stream flushes and JNI calls.</li>
 *   <li>Actual validation layers ({@code VK_LAYER_KHRONOS_validation} / {@code --vulkanValidation} /
 *       {@code VK_TOOL_PURPOSE_VALIDATION_BIT} / {@code VK_INSTANCE_LAYERS}), high-verbosity debug
 *       messengers ({@code glDebugVerbosity >= 2} with WARNING/INFO/VERBOSE bits), legacy
 *       {@code VK_EXT_debug_report}, or unknown {@code VulkanDebug} implementations, where
 *       non-critical Panama FFM downcalls MUST be used so JVM upcalls never fire inside
 *       {@code Linker.Option.critical(false)}.</li>
 *   <li>GPU capture / validation tools (RenderDoc, tracing/debug-marker tools, validation layers, or
 *       explicit {@code -Dborealium.debugLabels=true}), where {@code pushDebugGroup} /
 *       {@code popDebugGroup} flush the command stream and emit ordered
 *       {@code vkCmdBeginDebugUtilsLabelEXT} / {@code vkCmdEndDebugUtilsLabelEXT} markers.</li>
 * </ul>
 */
public final class VulkanDebugPolicy {
    public record Result(boolean debugCallbackActive, boolean debugLabelsActive) {
    }

    private static final int VALIDATION_TOOL_PURPOSES =
            VK13.VK_TOOL_PURPOSE_VALIDATION_BIT | EXTToolingInfo.VK_TOOL_PURPOSE_DEBUG_REPORTING_BIT_EXT;

    private static final int CAPTURE_TOOL_PURPOSES =
            EXTToolingInfo.VK_TOOL_PURPOSE_DEBUG_MARKERS_BIT_EXT | VK13.VK_TOOL_PURPOSE_TRACING_BIT;

    private VulkanDebugPolicy() {
    }

    /**
     * Inspects the live RenderPearl {@link VulkanInstance} and {@link VulkanPhysicalDevice} once at
     * logical device initialization.
     */
    public static Result inspect(VulkanInstance instance, VulkanPhysicalDevice physicalDevice) {
        boolean debugEnabled = false;
        boolean knownEnabledImpl = false;
        boolean wantsDebugLabels = false;
        int severityBitmask = 0;
        long messengerHandle = 0L;
        boolean debugReportExt = false;

        if (instance != null) {
            Set<String> exts = instance.getEnabledExtensions();
            if (exts != null && exts.contains("VK_EXT_debug_report")) {
                debugReportExt = true;
            }
            VulkanDebug debug = instance.debug();
            if (debug != null && debug.enabled()) {
                debugEnabled = true;
                if (debug instanceof VulkanDebug.Enabled enabledDebug) {
                    try {
                        wantsDebugLabels = readBooleanField(enabledDebug, "wantsDebugLabels");
                        severityBitmask = readIntField(enabledDebug, "severityBitmask");
                        messengerHandle = readLongField(enabledDebug, "messenger");
                        knownEnabledImpl = true;
                    } catch (Throwable ignored) {
                        // Fail safe on unrecognized field layout in future MC builds.
                        knownEnabledImpl = false;
                    }
                }
            }
        }

        int toolPurposes = queryPhysicalDeviceToolPurposes(physicalDevice);

        return evaluate(
                debugEnabled,
                knownEnabledImpl,
                wantsDebugLabels,
                severityBitmask,
                messengerHandle,
                debugReportExt,
                toolPurposes,
                System.getenv("VK_INSTANCE_LAYERS"),
                System.getenv("VK_LOADER_LAYERS_ENABLE"),
                System.getenv("ENABLE_VULKAN_RENDERDOC_CAPTURE"),
                System.getenv("RENDERDOC_CAPFILE"),
                System.getProperty("sun.java.command"),
                System.getProperty(VulkanFastPathConfig.SYSPROP_DEBUG_LABELS),
                System.getProperty(VulkanFastPathConfig.SYSPROP_FORCE_NON_CRITICAL_CMD_STREAM)
        );
    }

    /**
     * Pure decision function for deterministic unit testing across all Vulkan debug, validation,
     * capture, and system-property combinations.
     */
    public static Result evaluate(
            boolean debugEnabled,
            boolean knownEnabledImpl,
            boolean wantsDebugLabels,
            int severityBitmask,
            long messengerHandle,
            boolean debugReportExt,
            int toolPurposes,
            String vkInstanceLayersEnv,
            String vkLoaderLayersEnableEnv,
            String renderDocEnv,
            String renderDocCapFileEnv,
            String javaCommandProp,
            String debugLabelsSysProp,
            String forceNonCriticalSysProp
    ) {
        boolean forceNonCritical = parseTrue(forceNonCriticalSysProp);
        boolean validationLayerActive =
                (toolPurposes & VALIDATION_TOOL_PURPOSES) != 0
                        || containsIgnoreCase(vkInstanceLayersEnv, "validation")
                        || containsIgnoreCase(vkLoaderLayersEnableEnv, "validation")
                        || containsCommandArg(javaCommandProp, "--vulkanValidation");

        boolean captureToolActive =
                "1".equals(trimOrNull(renderDocEnv))
                        || (renderDocCapFileEnv != null && !renderDocCapFileEnv.isBlank())
                        || (toolPurposes & CAPTURE_TOOL_PURPOSES) != 0;

        // MC's Options.glDebugVerbosity defaults to 1 (ERROR_BIT only) even with no validation
        // layers loaded. Any higher verbosity (WARNING / INFO / VERBOSE) can emit callbacks on
        // regular Vulkan commands, so force non-critical downcalls whenever non-ERROR bits are set.
        boolean nonErrorSeverityCallback =
                messengerHandle != 0L
                        && (severityBitmask & ~EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT) != 0;

        boolean unknownEnabledDebug = debugEnabled && !knownEnabledImpl;

        boolean debugCallbackActive =
                forceNonCritical
                        || debugReportExt
                        || validationLayerActive
                        || nonErrorSeverityCallback
                        || unknownEnabledDebug;

        boolean debugLabelsActive;
        String labelsProp = trimOrNull(debugLabelsSysProp);
        if ("true".equalsIgnoreCase(labelsProp)) {
            debugLabelsActive = debugEnabled;
        } else if ("false".equalsIgnoreCase(labelsProp)) {
            debugLabelsActive = false;
        } else if (!debugEnabled) {
            debugLabelsActive = false;
        } else if (knownEnabledImpl) {
            debugLabelsActive = wantsDebugLabels && (validationLayerActive || captureToolActive);
        } else {
            debugLabelsActive = validationLayerActive || captureToolActive;
        }

        return new Result(debugCallbackActive, debugLabelsActive);
    }

    private static int queryPhysicalDeviceToolPurposes(VulkanPhysicalDevice physicalDevice) {
        if (physicalDevice == null) {
            return 0;
        }
        VkPhysicalDevice vkPhys;
        try {
            vkPhys = physicalDevice.vkPhysicalDevice();
        } catch (Throwable ignored) {
            return 0;
        }
        if (vkPhys == null) {
            return 0;
        }
        VKCapabilitiesInstance instCaps = vkPhys.getCapabilities();
        if (instCaps == null) {
            return 0;
        }
        boolean useCore = instCaps.vkGetPhysicalDeviceToolProperties != 0L;
        boolean useExt = !useCore && instCaps.vkGetPhysicalDeviceToolPropertiesEXT != 0L;
        if (!useCore && !useExt) {
            return 0;
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer countBuf = stack.ints(0);
            int rc = useCore
                    ? VK13.vkGetPhysicalDeviceToolProperties(vkPhys, countBuf, null)
                    : EXTToolingInfo.vkGetPhysicalDeviceToolPropertiesEXT(vkPhys, countBuf, null);
            if (rc != VK10.VK_SUCCESS) {
                return 0;
            }
            int count = countBuf.get(0);
            if (count <= 0) {
                return 0;
            }
            // Cap to a sane upper bound to avoid huge stack allocations on pathological loaders.
            int capped = Math.min(count, 32);
            countBuf.put(0, capped);
            VkPhysicalDeviceToolProperties.Buffer props = VkPhysicalDeviceToolProperties.calloc(capped, stack);
            for (int i = 0; i < capped; i++) {
                props.get(i).sType$Default();
            }
            rc = useCore
                    ? VK13.vkGetPhysicalDeviceToolProperties(vkPhys, countBuf, props)
                    : EXTToolingInfo.vkGetPhysicalDeviceToolPropertiesEXT(vkPhys, countBuf, props);
            if (rc != VK10.VK_SUCCESS && rc != VK10.VK_INCOMPLETE) {
                return 0;
            }
            int returned = Math.min(countBuf.get(0), capped);
            int purposes = 0;
            for (int i = 0; i < returned; i++) {
                purposes |= props.get(i).purposes();
            }
            return purposes;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static boolean readBooleanField(Object target, String name) throws ReflectiveOperationException {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.getBoolean(target);
    }

    private static int readIntField(Object target, String name) throws ReflectiveOperationException {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.getInt(target);
    }

    private static long readLongField(Object target, String name) throws ReflectiveOperationException {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.getLong(target);
    }

    private static boolean parseTrue(String raw) {
        return raw != null && "true".equalsIgnoreCase(raw.trim());
    }

    private static String trimOrNull(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static boolean containsIgnoreCase(String haystack, String needle) {
        if (haystack == null || haystack.isEmpty()) {
            return false;
        }
        return haystack.toLowerCase(Locale.ROOT).contains(needle.toLowerCase(Locale.ROOT));
    }

    private static boolean containsCommandArg(String cmdLine, String flag) {
        if (cmdLine == null || cmdLine.isEmpty()) {
            return false;
        }
        int idx = 0;
        int flagLen = flag.length();
        int len = cmdLine.length();
        while ((idx = cmdLine.indexOf(flag, idx)) >= 0) {
            boolean startOk = idx == 0 || Character.isWhitespace(cmdLine.charAt(idx - 1));
            int end = idx + flagLen;
            boolean endOk = end == len || Character.isWhitespace(cmdLine.charAt(end));
            if (startOk && endOk) {
                return true;
            }
            idx = end;
        }
        return false;
    }
}
