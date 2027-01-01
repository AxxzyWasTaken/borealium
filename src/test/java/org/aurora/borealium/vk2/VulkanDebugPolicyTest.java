package org.aurora.borealium.vk2;

import com.mojang.renderpearl.backend.vulkan.VulkanDebug;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.EXTDebugUtils;
import org.lwjgl.vulkan.EXTToolingInfo;
import org.lwjgl.vulkan.VK13;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VulkanDebugPolicyTest {

    private static final int ERR_BIT = EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT;
    private static final int WARN_BIT = EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_WARNING_BIT_EXT;
    private static final int INFO_BIT = EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_INFO_BIT_EXT;

    @Test
    void defaultMcErrorVerbosityWithoutValidationKeepsCriticalDowncallsAndSkipsDebugLabels() {
        // Exact default Minecraft 26.3 state: Options.glDebugVerbosity=1, wantsDebugLabels=false,
        // no validation layers, no RenderDoc.
        VulkanDebugPolicy.Result res = VulkanDebugPolicy.evaluate(
                true, true, false, ERR_BIT, 0x1234L,
                false, 0,
                null, null, null, null,
                "net.minecraft.client.main.Main --version 26.3",
                null, null
        );
        assertFalse(res.debugCallbackActive(), "Default MC glDebugVerbosity=1 without validation must allow critical(false)");
        assertFalse(res.debugLabelsActive(), "Default MC without capture/validation must not flush/emit debug labels");
    }

    @Test
    void labelsOnlyDebugUtilsWithoutCaptureOrValidationKeepsCriticalDowncallsAndSkipsDebugLabels() {
        // -DMC_DEBUG_ENABLED=true / --renderDebugLabels with glDebugVerbosity=0 or 1, no capture tool.
        VulkanDebugPolicy.Result zeroVerbosity = VulkanDebugPolicy.evaluate(
                true, true, true, 0, 0L,
                false, 0,
                null, null, null, null,
                "net.minecraft.client.main.Main --renderDebugLabels",
                null, null
        );
        assertFalse(zeroVerbosity.debugCallbackActive(), "Bare VK_EXT_debug_utils labels must not disable critical(false)");
        assertFalse(zeroVerbosity.debugLabelsActive(), "Labels without RenderDoc/validation/opt-in must stay off");

        VulkanDebugPolicy.Result defaultVerbosityWithLabels = VulkanDebugPolicy.evaluate(
                true, true, true, ERR_BIT, 0x5678L,
                false, 0,
                null, null, null, null,
                "net.minecraft.client.main.Main --renderDebugLabels",
                null, null
        );
        assertFalse(defaultVerbosityWithLabels.debugCallbackActive());
        assertFalse(defaultVerbosityWithLabels.debugLabelsActive());
    }

    @Test
    void validationLayersForceNonCriticalAndEnableOrderedDebugLabels() {
        // 1. VK_TOOL_PURPOSE_VALIDATION_BIT (Khronos Validation Layer via vkGetPhysicalDeviceToolProperties)
        VulkanDebugPolicy.Result viaTool = VulkanDebugPolicy.evaluate(
                true, true, true, ERR_BIT, 0x1000L,
                false, VK13.VK_TOOL_PURPOSE_VALIDATION_BIT,
                null, null, null, null,
                "net.minecraft.client.main.Main",
                null, null
        );
        assertTrue(viaTool.debugCallbackActive(), "Validation tool MUST disable critical(false)");
        assertTrue(viaTool.debugLabelsActive(), "Validation tool with wantsDebugLabels MUST emit ordered labels");

        // 2. VK_INSTANCE_LAYERS env var
        VulkanDebugPolicy.Result viaEnv = VulkanDebugPolicy.evaluate(
                true, true, true, ERR_BIT, 0x1000L,
                false, 0,
                "VK_LAYER_KHRONOS_validation", null, null, null,
                "net.minecraft.client.main.Main",
                null, null
        );
        assertTrue(viaEnv.debugCallbackActive(), "VK_INSTANCE_LAYERS validation MUST disable critical(false)");
        assertTrue(viaEnv.debugLabelsActive());

        // 3. --vulkanValidation CLI flag
        VulkanDebugPolicy.Result viaCli = VulkanDebugPolicy.evaluate(
                true, true, true, ERR_BIT, 0x1000L,
                false, 0,
                null, null, null, null,
                "net.minecraft.client.main.Main --vulkanValidation",
                null, null
        );
        assertTrue(viaCli.debugCallbackActive(), "--vulkanValidation MUST disable critical(false)");
        assertTrue(viaCli.debugLabelsActive());
    }

    @Test
    void renderDocAndCaptureToolsEnableOrderedDebugLabelsWithoutDisablingCritical() {
        VulkanDebugPolicy.Result renderDocEnv = VulkanDebugPolicy.evaluate(
                true, true, true, ERR_BIT, 0x2000L,
                false, 0,
                null, null, "1", null,
                "net.minecraft.client.main.Main",
                null, null
        );
        assertFalse(renderDocEnv.debugCallbackActive(), "RenderDoc alone does not install a JVM debug callback");
        assertTrue(renderDocEnv.debugLabelsActive(), "RenderDoc MUST receive ordered debug group labels");

        VulkanDebugPolicy.Result toolMarker = VulkanDebugPolicy.evaluate(
                true, true, true, 0, 0L,
                false, EXTToolingInfo.VK_TOOL_PURPOSE_DEBUG_MARKERS_BIT_EXT,
                null, null, null, null,
                "net.minecraft.client.main.Main",
                null, null
        );
        assertFalse(toolMarker.debugCallbackActive());
        assertTrue(toolMarker.debugLabelsActive(), "Debug-marker tool MUST receive ordered debug group labels");
    }

    @Test
    void highVerbosityMessengerDebugReportUnknownImplAndEscapeHatchForceNonCritical() {
        // glDebugVerbosity >= 2 (WARNING / INFO) with live messenger -> must disable critical(false)
        VulkanDebugPolicy.Result warnMessenger = VulkanDebugPolicy.evaluate(
                true, true, false, ERR_BIT | WARN_BIT | INFO_BIT, 0x9999L,
                false, 0,
                null, null, null, null,
                "net.minecraft.client.main.Main",
                null, null
        );
        assertTrue(warnMessenger.debugCallbackActive(), "WARNING/INFO messenger MUST disable critical(false)");
        assertFalse(warnMessenger.debugLabelsActive());

        // Legacy VK_EXT_debug_report extension -> fail safe
        VulkanDebugPolicy.Result debugReport = VulkanDebugPolicy.evaluate(
                false, false, false, 0, 0L,
                true, 0,
                null, null, null, null,
                null, null, null
        );
        assertTrue(debugReport.debugCallbackActive(), "VK_EXT_debug_report MUST disable critical(false)");

        // Unknown VulkanDebug implementation with enabled() == true -> fail safe
        VulkanDebugPolicy.Result unknownDebug = VulkanDebugPolicy.evaluate(
                true, false, false, 0, 0L,
                false, 0,
                null, null, null, null,
                null, null, null
        );
        assertTrue(unknownDebug.debugCallbackActive(), "Unknown enabled VulkanDebug impl MUST fail safe");

        // Explicit -Dborealium.forceNonCriticalCmdStream=true
        VulkanDebugPolicy.Result forced = VulkanDebugPolicy.evaluate(
                false, false, false, 0, 0L,
                false, 0,
                null, null, null, null,
                null, null, "true"
        );
        assertTrue(forced.debugCallbackActive(), "forceNonCriticalCmdStream=true MUST disable critical(false)");
    }

    @Test
    void explicitDebugLabelsSystemPropertyOverridesAutoDetection() {
        VulkanDebugPolicy.Result forcedOn = VulkanDebugPolicy.evaluate(
                true, true, true, 0, 0L,
                false, 0,
                null, null, null, null,
                null, "true", null
        );
        assertFalse(forcedOn.debugCallbackActive());
        assertTrue(forcedOn.debugLabelsActive(), "-Dborealium.debugLabels=true must enable labels when VulkanDebug is enabled");

        // When VulkanDebug is Disabled, MC beginDebugGroup is a no-op so debugLabelsActive stays false.
        VulkanDebugPolicy.Result forcedOnDisabled = VulkanDebugPolicy.evaluate(
                false, false, false, 0, 0L,
                false, 0,
                null, null, null, null,
                null, "true", null
        );
        assertFalse(forcedOnDisabled.debugLabelsActive());

        // Explicit opt-out even under RenderDoc
        VulkanDebugPolicy.Result forcedOff = VulkanDebugPolicy.evaluate(
                true, true, true, 0, 0L,
                false, EXTToolingInfo.VK_TOOL_PURPOSE_DEBUG_MARKERS_BIT_EXT,
                null, null, "1", null,
                null, "false", null
        );
        assertFalse(forcedOff.debugLabelsActive(), "-Dborealium.debugLabels=false must force labels off");
    }

    @Test
    void mcVulkanDebugEnabledFieldNamesMatchReflectiveInspection() throws Exception {
        // Guard against MC version drift silently breaking VulkanDebugPolicy's field reads.
        VulkanDebug.Enabled labelsOnly = new VulkanDebug.Enabled(0, true);
        Field wantsField = VulkanDebug.Enabled.class.getDeclaredField("wantsDebugLabels");
        Field severityField = VulkanDebug.Enabled.class.getDeclaredField("severityBitmask");
        Field messengerField = VulkanDebug.Enabled.class.getDeclaredField("messenger");
        wantsField.setAccessible(true);
        severityField.setAccessible(true);
        messengerField.setAccessible(true);

        assertTrue(wantsField.getBoolean(labelsOnly));
        assertTrue(severityField.getInt(labelsOnly) == 0);
        assertTrue(messengerField.getLong(labelsOnly) == 0L);

        VulkanDebug.Enabled defaultErr = new VulkanDebug.Enabled(1, false);
        assertFalse(wantsField.getBoolean(defaultErr));
        assertTrue(severityField.getInt(defaultErr) == ERR_BIT);
    }
}
