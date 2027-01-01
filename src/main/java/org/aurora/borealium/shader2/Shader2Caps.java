package org.aurora.borealium.shader2;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;
import java.util.Set;

/**
 * Runtime Vulkan capability, OS/driver detection, and toggle state for Phase 2 Wave 2F1
 * (Honeykrisp explicit-depth fix, OIT/non-terrain AGX3B shaders, explicit {@code float16_t},
 * {@code shaderc -O}, and persistent SPIR-V disk cache).
 */
public final class Shader2Caps {
    private static final Logger LOGGER = LoggerFactory.getLogger("Borealium/Shader2");

    /** Apple Vulkan PCI vendor ID (0x106B = 4203). */
    public static final int VENDOR_ID_APPLE = 0x106B;

    /** Revision tag included in persistent SPIR-V disk cache keys. */
    public static final String BOREALIUM_SHADER_REV = "p2f5-v5";

    /** Target Minecraft version tag for SPIR-V disk cache keys. */
    public static final String MC_VERSION = "26.3";

    private static volatile FeatureSet shaderFloat16FeatureSet;

    private static volatile boolean shaderFloat16Supported;
    private static volatile boolean explicitDepthSuppressed;
    private static volatile String detectedDeviceName = "";
    private static volatile String detectedDriverInfo = "";
    private static volatile boolean deviceInitialized;

    private static volatile Boolean shadercOptOverride;
    private static volatile Boolean spirvCacheOverride;
    private static volatile Boolean explicitDepthSuppressionOverride;
    private static volatile Boolean oitOptOverride;
    private static volatile Boolean nonTerrainOptOverride;
    private static volatile Boolean fp16WithPolydiumOverride;
    private static volatile Boolean terrainSpirvOptOverride;
    private static volatile Boolean sharedIncludeOptOverride;
    private static volatile Boolean terrainFp16Override;
    private static volatile String osNameOverride;

    private static final boolean DEFAULT_SHADERC_OPT =
        Boolean.parseBoolean(System.getProperty("borealium.shadercOpt", "true"));
    private static final boolean DEFAULT_SPIRV_CACHE =
        Boolean.parseBoolean(System.getProperty("borealium.spirvDiskCache", "true"));
    private static final boolean DEFAULT_EXPLICIT_DEPTH_SUPPRESSION =
        Boolean.parseBoolean(System.getProperty("borealium.suppressHoneykrispExplicitDepth", "true"));
    private static final boolean DEFAULT_FP16_WITH_POLYDIUM =
        Boolean.parseBoolean(System.getProperty("borealium.fp16WithPolydium", "true"));
    private static final boolean DEFAULT_TERRAIN_SPIRV_OPT =
        Boolean.parseBoolean(System.getProperty("borealium.terrainSpirvOpt", "true"));
    private static final boolean DEFAULT_SHARED_INCLUDE_OPT =
        Boolean.parseBoolean(System.getProperty("borealium.sharedIncludeOpt", "true"));
    private static final boolean DEFAULT_TERRAIN_FP16 =
        Boolean.parseBoolean(System.getProperty("borealium.terrainFp16", "true"));

    private Shader2Caps() {}

    /**
     * Returns the optional RenderPearl {@link FeatureSet} requesting
     * {@code VkPhysicalDeviceVulkan12Features.shaderFloat16}.
     */
    public static FeatureSet shaderFloat16FeatureSet() {
        FeatureSet current = shaderFloat16FeatureSet;
        if (current != null) {
            return current;
        }
        synchronized (Shader2Caps.class) {
            if (shaderFloat16FeatureSet == null) {
                VulkanFeature fp16Feature = new VulkanFeature(
                    VulkanFeatureSets.VK12_FEATURES_STRUCT,
                    "shaderFloat16"
                );
                shaderFloat16FeatureSet = new FeatureSet(
                    "Borealium Shader Float16",
                    Set.of(),
                    Set.of(fp16Feature)
                );
            }
            return shaderFloat16FeatureSet;
        }
    }

    /**
     * Called once {@code VulkanDevice.<init>} finishes with the resolved {@link DeviceInfo}
     * and the enabled {@link FeatureSet}s.
     */
    public static void onVulkanDeviceInitialized(DeviceInfo deviceInfo, FeatureSet enabledFeatures) {
        boolean fp16 = false;
        if (enabledFeatures != null) {
            try {
                fp16 = enabledFeatures.contains(shaderFloat16FeatureSet());
            } catch (Throwable t) {
                LOGGER.warn("Failed to query shaderFloat16 enabled state: {}", t.getMessage());
            }
        }
        shaderFloat16Supported = fp16;
        detectedDeviceName = deviceInfo != null && deviceInfo.name() != null ? deviceInfo.name() : "";
        detectedDriverInfo = deviceInfo != null && deviceInfo.driverInfo() != null ? deviceInfo.driverInfo() : "";
        deviceInitialized = true;

        LOGGER.info(
            "Shader2 initialized: device='{}', driver='{}', shaderFloat16={}, terrainFp16={}, explicitDepthSuppressed={}, shadercOpt={}, sharedIncludeOpt={}, spirvCache={}",
            detectedDeviceName,
            detectedDriverInfo,
            shaderFloat16Supported,
            isTerrainFp16Enabled(),
            explicitDepthSuppressed,
            isShadercOptEnabled(),
            isSharedIncludeOptEnabled(),
            isSpirvDiskCacheEnabled()
        );
    }

    /**
     * True iff the active Vulkan device enabled {@code VkPhysicalDeviceVulkan12Features.shaderFloat16}.
     */
    public static boolean hasShaderFloat16() {
        return shaderFloat16Supported;
    }

    public static boolean isDeviceInitialized() {
        return deviceInitialized;
    }

    public static boolean wasExplicitDepthSuppressed() {
        return explicitDepthSuppressed;
    }

    /**
     * Queries whether the active Vulkan device requires RenderPearl's explicit depth invariance
     * workaround (e.g. macOS MoltenVK). Returns {@code false} in headless unit test environments.
     */
    public static boolean isExplicitDepthRequiredForCurrentDevice() {
        try {
            GpuDevice device = RenderSystem.getDevice();
            if (device != null) {
                DeviceInfo info = device.getDeviceInfo();
                if (info != null && info.hintsAndWorkarounds() != null) {
                    return info.hintsAndWorkarounds().isExplicitDepthRequired();
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public static String detectedDeviceName() {
        return detectedDeviceName;
    }

    public static String detectedDriverInfo() {
        return detectedDriverInfo;
    }

    /**
     * True iff running on macOS (where MoltenVK genuinely requires
     * {@code RENDERPEARL_EXPLICIT_DEPTH_INVARIANCE}).
     */
    public static boolean isMacOs() {
        return isMacOsName(currentOsName());
    }

    static boolean isMacOsName(String osName) {
        if (osName == null) {
            return false;
        }
        String lower = osName.toLowerCase(Locale.ROOT);
        return lower.contains("mac") || lower.contains("darwin");
    }

    private static String currentOsName() {
        String override = osNameOverride;
        return override != null ? override : System.getProperty("os.name", "");
    }

    public static boolean isPhase2ShaderActive() {
        return BorealiumServices.hasFeature(BorealiumServices.BIT_P2_SHADER);
    }

    /**
     * Pure predicate determining whether RenderPearl's {@code explicitDepthRequired}
     * ({@code -DRENDERPEARL_EXPLICIT_DEPTH_INVARIANCE}) workaround is a false positive and
     * must be suppressed.
     *
     * <p>Mojang's {@code Util.isAppleSiliconMac(deviceName)} checks {@code deviceName.startsWith("Apple")},
     * which falsely matches Linux Mesa Honeykrisp ({@code "Apple M4 Max (G16C B1)"}) and injects
     * {@code gl_FragDepth = gl_FragCoord.z;} into all OIT shaders, destroying AGX3B Early-Z.
     * On macOS MoltenVK this method ALWAYS returns {@code false} (keeping the workaround intact).
     */
    public static boolean shouldSuppressExplicitDepth(
        String osName,
        String deviceName,
        String driverInfo,
        int vendorId
    ) {
        if (!isPhase2ShaderActive() || !isExplicitDepthSuppressionEnabled()) {
            return false;
        }
        if (isMacOsName(osName)) {
            return false;
        }
        boolean isLinuxOrNonMac = osName != null && !osName.isBlank();
        if (!isLinuxOrNonMac) {
            return false;
        }
        if (vendorId == VENDOR_ID_APPLE) {
            return true;
        }
        if (deviceName != null && deviceName.startsWith("Apple")) {
            return true;
        }
        if (driverInfo != null) {
            String lowerDriver = driverInfo.toLowerCase(Locale.ROOT);
            if (lowerDriver.contains("mesa") || lowerDriver.contains("honeykrisp")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Convenience entry point used by {@code VulkanDeviceShader2Mixin} when redirecting
     * {@code Util.isAppleSiliconMac(deviceName)} inside {@code VulkanDevice.<init>}.
     */
    public static boolean shouldSuppressExplicitDepthForDeviceName(String deviceName) {
        boolean suppress = shouldSuppressExplicitDepth(currentOsName(), deviceName, null, 0);
        if (suppress) {
            explicitDepthSuppressed = true;
        }
        return suppress;
    }

    public static boolean isExplicitDepthSuppressionEnabled() {
        Boolean override = explicitDepthSuppressionOverride;
        return override != null ? override : DEFAULT_EXPLICIT_DEPTH_SUPPRESSION;
    }

    public static boolean isOitOptimizationEnabled() {
        if (!isPhase2ShaderActive()) {
            return false;
        }
        Boolean override = oitOptOverride;
        return override != null ? override : true;
    }

    public static boolean isNonTerrainOptimizationEnabled() {
        if (!isPhase2ShaderActive()) {
            return false;
        }
        Boolean override = nonTerrainOptOverride;
        return override != null ? override : true;
    }

    /**
     * True iff terrain-only SPIR-V relaxed-math ({@code NoContraction} strip on non-OIT terrain FS)
     * and {@code spirv-opt -O} are enabled via config and system property kill-switch
     * ({@code -Dborealium.terrainSpirvOpt=false}).
     */
    public static boolean isTerrainSpirvOptEnabled() {
        if (!isPhase2ShaderActive()
            || !BorealiumServices.hasFeature(BorealiumServices.BIT_TERRAIN_SPIRV_OPT)) {
            return false;
        }
        Boolean override = terrainSpirvOptOverride;
        return override != null ? override : DEFAULT_TERRAIN_SPIRV_OPT;
    }

    public static void setTerrainSpirvOptEnabled(boolean enabled) {
        terrainSpirvOptOverride = enabled;
    }

    /**
     * True iff explicit {@code float16_t} / {@code VK_KHR_shader_float16_int8} is allowed
     * while Polydium is installed. Defaults to {@code true} (override with
     * {@code -Dborealium.fp16WithPolydium=false}).
     */
    public static boolean isFp16AllowedUnderPolydium() {
        Boolean override = fp16WithPolydiumOverride;
        return override != null ? override : DEFAULT_FP16_WITH_POLYDIUM;
    }

    /**
     * True iff Borealium should request {@code VkPhysicalDeviceVulkan12Features.shaderFloat16}
     * from RenderPearl's optional feature set list during Vulkan device initialization.
     */
    public static boolean shouldRequestShaderFloat16FeatureSet() {
        if (!isPhase2ShaderActive()
            || !BorealiumServices.hasFeature(BorealiumServices.BIT_FP16_SHADER_MATH)) {
            return false;
        }
        if (ModCompatMatrix.hasPolydiumSafe() && !isFp16AllowedUnderPolydium()) {
            return false;
        }
        return true;
    }

    /**
     * True iff explicit {@code float16_t} / {@code GL_EXT_shader_explicit_arithmetic_types_float16}
     * emission is enabled AND the Vulkan device actually enabled {@code shaderFloat16}.
     */
    public static boolean isExplicitFloat16Active() {
        if (!shouldRequestShaderFloat16FeatureSet()) {
            return false;
        }
        return shaderFloat16Supported;
    }

    /**
     * True iff shared MC 26.3 and Sodium {@code #include} optimizations (branchless zero-NaN
     * preamble-hoistable {@code fog.glsl} and two-sided squared-derivative {@code texture_sampling.glsl})
     * are enabled (kill-switch: {@code -Dborealium.sharedIncludeOpt=false}).
     */
    public static boolean isSharedIncludeOptEnabled() {
        if (!isNonTerrainOptimizationEnabled()) {
            return false;
        }
        Boolean override = sharedIncludeOptOverride;
        return override != null ? override : DEFAULT_SHARED_INCLUDE_OPT;
    }

    /**
     * True iff Apple AGX3B {@code AGX3_TEX_W16} + RGSS FP16 terrain fragment optimization is enabled
     * (requires Vulkan 1.2 {@code shaderFloat16} enabled; kill-switch: {@code -Dborealium.terrainFp16=false}).
     */
    public static boolean isTerrainFp16Enabled() {
        if (!isExplicitFloat16Active()) {
            return false;
        }
        Boolean override = terrainFp16Override;
        return override != null ? override : DEFAULT_TERRAIN_FP16;
    }

    /**
     * True iff {@code shaderc} should compile at {@code shaderc_optimization_level_performance} (-O)
     * while preserving debug info ({@code OpName} / decoration offsets) for SPIRV-Cross reflection.
     *
     * <p>Defaults to {@code true} (backed by persistent {@link SpirvDiskCache} keyed by shader
     * hash, optimization level, and GPU driver version so warm boots pay zero compile cost);
     * disable via {@code -Dborealium.shadercOpt=false}.</p>
     */
    public static boolean isShadercOptEnabled() {
        if (!isPhase2ShaderActive()) {
            return false;
        }
        Boolean override = shadercOptOverride;
        return override != null ? override : DEFAULT_SHADERC_OPT;
    }

    /**
     * Restricts {@code shaderc -O} to verified Mojang vanilla and Sodium shader namespaces so
     * third-party mod shaders (OneClient, Polyblur, Polydium, etc.) retain Mojang's {@code -O0}
     * semantics and full SPIR-V UBO reflection.
     */
    public static boolean isShadercOptAllowedForShader(String shaderName) {
        if (!isShadercOptEnabled() || shaderName == null) {
            return false;
        }
        return shaderName.startsWith("minecraft:") || shaderName.startsWith("sodium:");
    }

    public static void setShadercOptEnabled(boolean enabled) {
        shadercOptOverride = enabled;
    }

    public static boolean isSpirvDiskCacheEnabled() {
        if (!isPhase2ShaderActive()) {
            return false;
        }
        Boolean override = spirvCacheOverride;
        if (override != null) {
            return override;
        }
        if (ModCompatMatrix.hasPolydiumSafe() && !ModCompatMatrix.isPolydiumSpirvCacheCancelledSafe()) {
            return false;
        }
        return DEFAULT_SPIRV_CACHE;
    }

    public static void setSpirvDiskCacheEnabled(boolean enabled) {
        spirvCacheOverride = enabled;
    }

    // --- Test hooks ---

    public static void setShaderFloat16ForTesting(boolean supported) {
        shaderFloat16Supported = supported;
    }

    public static void setOsNameForTesting(String osName) {
        osNameOverride = osName;
    }

    public static void setExplicitDepthSuppressionForTesting(Boolean enabled) {
        explicitDepthSuppressionOverride = enabled;
    }

    public static void setOitOptForTesting(Boolean enabled) {
        oitOptOverride = enabled;
    }

    public static void setNonTerrainOptForTesting(Boolean enabled) {
        nonTerrainOptOverride = enabled;
    }

    public static void setFp16WithPolydiumForTesting(Boolean enabled) {
        fp16WithPolydiumOverride = enabled;
    }

    public static void setTerrainSpirvOptForTesting(Boolean enabled) {
        terrainSpirvOptOverride = enabled;
    }

    public static void setSharedIncludeOptForTesting(Boolean enabled) {
        sharedIncludeOptOverride = enabled;
    }

    public static void setTerrainFp16ForTesting(Boolean enabled) {
        terrainFp16Override = enabled;
    }

    public static void setDetectedDriverInfoForTesting(String driverInfo) {
        detectedDriverInfo = driverInfo != null ? driverInfo : "";
    }

    public static void resetForTesting() {
        shaderFloat16Supported = false;
        explicitDepthSuppressed = false;
        detectedDeviceName = "";
        detectedDriverInfo = "";
        deviceInitialized = false;
        shadercOptOverride = null;
        spirvCacheOverride = null;
        explicitDepthSuppressionOverride = null;
        oitOptOverride = null;
        nonTerrainOptOverride = null;
        fp16WithPolydiumOverride = null;
        terrainSpirvOptOverride = null;
        sharedIncludeOptOverride = null;
        terrainFp16Override = null;
        osNameOverride = null;
    }
}
