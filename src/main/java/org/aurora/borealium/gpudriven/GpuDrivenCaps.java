package org.aurora.borealium.gpudriven;

import com.mojang.renderpearl.api.device.DeviceFeatures;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.vk2.VulkanCoreDispatch;
import org.lwjgl.vulkan.VkDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.service.MixinService;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Runtime capability gate and optional Vulkan 1.2 {@code drawIndirectCount} feature-set
 * registration for Borealium's zero-readback two-phase GPU-driven compute terrain pipeline.
 *
 * <p>Requires ALL of:
 * <ul>
 *   <li>{@code VkPhysicalDeviceVulkan12Features.drawIndirectCount} enabled on the logical device</li>
 *   <li>{@code vkCmdDrawIndexedIndirectCount} (Vulkan 1.2 core or KHR) dispatch entry point</li>
 *   <li>{@code DeviceFeatures.drawIndirect()} and {@code DeviceFeatures.multiDrawIndirect()}</li>
 *   <li>Dynamic rendering ({@code vkCmdBeginRendering}/{@code vkCmdEndRendering} core or KHR) for
 *       mid-frame opaque-only Hi-Z capture + Phase 2 indirect compute cull</li>
 *   <li>Core {@code gpudriven} mixins applied cleanly when running inside the Mixin environment</li>
 * </ul>
 * When any requirement is absent (or Polydium legacy Vulkan mode / an active Iris shader pack is
 * present), returns {@code false} so terrain rendering falls back 100% seamlessly to Borealium's
 * CPU {@code IndirectDrawCoalescer} path.</p>
 */
public final class GpuDrivenCaps {
    private static final Logger LOGGER = LoggerFactory.getLogger("Borealium/GpuDriven");

    /**
     * Opt-in by default until M4 Max A/B/B/A hardware benchmarks confirm zero regressions across
     * contrasting workloads (open terrain, dense foliage, and occluded scenes).
     *
     * <p>Enabling GPU-driven terrain requires two settings:
     * <ol>
     *   <li>Startup JVM property {@code -Dborealium.gpuDrivenTerrain=true}, which requests Vulkan
     *       1.2 {@code drawIndirectCount} during logical device creation and keeps incremental
     *       section metadata synchronized across live config toggles.</li>
     *   <li>Runtime Borealium config flags {@code enabled = true} and
     *       {@code vulkanHiZCulling = true} (e.g. {@code MAX_FPS} preset or enabling
     *       {@code vulkanHiZCulling} in {@code config/borealium.json}); these can be toggled live
     *       via F8, the config screen, or {@code BorealiumBenchmark} A/B/B/A legs without losing
     *       section metadata synchronization.</li>
     * </ol>
     * When {@code -Dborealium.gpuDrivenTerrain=true} is not set, {@code drawIndirectCount} is not
     * requested, metadata tracking stays disabled, and {@link GpuDrivenTerrainController}'s backing
     * tables are never allocated.</p>
     */
    private static final boolean DEFAULT_ENABLED =
            Boolean.parseBoolean(System.getProperty("borealium.gpuDrivenTerrain", "false"));

    /**
     * Core runtime mixin suffixes required for two-phase GPU-driven terrain rendering, mapped to
     * their target class FQCNs so lazy-unloaded targets (e.g. {@code SectionRenderDataStorage}
     * before the first chunk upload) are distinguished from genuine {@code postApply} failures.
     */
    private static final Map<String, String> REQUIRED_RUNTIME_MIXIN_TARGETS = Map.ofEntries(
            Map.entry(".gpudriven.VulkanCommandEncoderGpuDrivenMixin",
                    "com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder"),
            Map.entry(".gpudriven.VulkanRenderPassGpuDrivenMixin",
                    "com.mojang.renderpearl.backend.vulkan.VulkanRenderPass"),
            Map.entry(".gpudriven.FrontendRenderPassGpuDrivenMixin",
                    "com.mojang.renderpearl.frontend.FrontendRenderPass"),
            Map.entry(".gpudriven.VulkanGpuTextureGpuDrivenMixin",
                    "com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture"),
            Map.entry(".gpudriven.DefaultChunkRendererGpuDrivenMixin",
                    "net.caffeinemc.mods.sodium.client.render.chunk.DefaultChunkRenderer"),
            Map.entry(".gpudriven.SodiumWorldRendererGpuDrivenMixin",
                    "net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer"),
            Map.entry(".gpudriven.RenderRegionGpuDrivenMixin",
                    "net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion"),
            Map.entry(".gpudriven.RenderRegionManagerGpuDrivenMixin",
                    "net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegionManager"),
            Map.entry(".gpudriven.SectionRenderDataStorageGpuDrivenMixin",
                    "net.caffeinemc.mods.sodium.client.render.chunk.data.SectionRenderDataStorage"),
            Map.entry(".gpudriven.ChunkRenderListGpuDrivenMixin",
                    "net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList"),
            Map.entry(".gpudriven.LevelRendererGpuDrivenMixin",
                    "net.minecraft.client.renderer.LevelRenderer")
    );

    private static final Set<String> REQUIRED_RUNTIME_MIXIN_SUFFIXES = REQUIRED_RUNTIME_MIXIN_TARGETS.keySet();

    private static final Set<String> appliedMixins = ConcurrentHashMap.newKeySet();
    private static volatile boolean mixinVerificationEnabled;

    private static volatile FeatureSet drawIndirectCountFeatureSet;

    private static volatile boolean drawIndirectCountSupported;
    private static volatile boolean deviceInitialized;

    // Test overrides (null = live runtime query)
    private static volatile Boolean startupOptInOverride;
    private static volatile Boolean enabledOverride;
    private static volatile Boolean polydiumOverride;
    private static volatile Boolean irisActiveOverride;
    private static volatile Boolean mixinsAppliedOverride;

    private GpuDrivenCaps() {}

    /**
     * Called by {@code BorealiumMixinPlugin.onLoad} when running inside Fabric/Mixin so missing
     * target hooks cleanly disable GPU-driven terrain rather than silently running half-wired.
     */
    public static void enableMixinVerification() {
        mixinVerificationEnabled = true;
    }

    /**
     * Records a {@code gpudriven.*} mixin class whose {@code postApply} succeeded.
     */
    public static void markMixinApplied(String mixinClassName) {
        if (mixinClassName == null) {
            return;
        }
        int idx = mixinClassName.indexOf(".gpudriven.");
        if (idx >= 0) {
            appliedMixins.add(mixinClassName.substring(idx));
        }
    }

    public static boolean areRequiredMixinsApplied() {
        Boolean override = mixinsAppliedOverride;
        if (override != null) {
            return override;
        }
        if (!mixinVerificationEnabled) {
            return true;
        }
        return appliedMixins.containsAll(REQUIRED_RUNTIME_MIXIN_SUFFIXES);
    }

    /**
     * Returns a sorted list of required {@code gpudriven.*} mixin suffixes that have not yet passed
     * {@code postApply} bytecode verification (empty when all applied or verification is disabled).
     */
    public static List<String> missingRequiredMixins() {
        Boolean override = mixinsAppliedOverride;
        if (override != null) {
            return override ? List.of() : sortedRequiredMixins();
        }
        if (!mixinVerificationEnabled) {
            return List.of();
        }
        List<String> missing = new ArrayList<>();
        for (String suffix : REQUIRED_RUNTIME_MIXIN_SUFFIXES) {
            if (!appliedMixins.contains(suffix)) {
                missing.add(suffix);
            }
        }
        Collections.sort(missing);
        return Collections.unmodifiableList(missing);
    }

    /**
     * Returns only those missing required {@code gpudriven.*} mixins whose target class has
     * ALREADY been loaded in the JVM (true {@code postApply} failures), filtering out lazily
     * unloaded classes like {@code SectionRenderDataStorage} before the first chunk section upload.
     */
    public static List<String> failedLoadedRequiredMixins() {
        return failedLoadedRequiredMixins(GpuDrivenCaps::isTargetClassLoadedSafe);
    }

    static List<String> failedLoadedRequiredMixins(Predicate<String> isTargetLoaded) {
        Boolean override = mixinsAppliedOverride;
        if (override != null) {
            return override ? List.of() : sortedRequiredMixins();
        }
        if (!mixinVerificationEnabled) {
            return List.of();
        }
        List<String> failed = new ArrayList<>();
        for (Map.Entry<String, String> entry : REQUIRED_RUNTIME_MIXIN_TARGETS.entrySet()) {
            String suffix = entry.getKey();
            if (!appliedMixins.contains(suffix)
                    && isTargetLoaded != null
                    && isTargetLoaded.test(entry.getValue())) {
                failed.add(suffix);
            }
        }
        Collections.sort(failed);
        return Collections.unmodifiableList(failed);
    }

    private static boolean isTargetClassLoadedSafe(String targetClassName) {
        try {
            var service = MixinService.getService();
            var tracker = service != null ? service.getClassTracker() : null;
            return tracker != null && tracker.isClassLoaded(targetClassName);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static List<String> sortedRequiredMixins() {
        List<String> all = new ArrayList<>(REQUIRED_RUNTIME_MIXIN_SUFFIXES);
        Collections.sort(all);
        return Collections.unmodifiableList(all);
    }

    /**
     * Returns the optional RenderPearl {@link FeatureSet} requesting
     * {@code VkPhysicalDeviceVulkan12Features.drawIndirectCount}.
     */
    public static FeatureSet drawIndirectCountFeatureSet() {
        FeatureSet current = drawIndirectCountFeatureSet;
        if (current != null) {
            return current;
        }
        synchronized (GpuDrivenCaps.class) {
            if (drawIndirectCountFeatureSet == null) {
                VulkanFeature dicFeature = new VulkanFeature(
                        VulkanFeatureSets.VK12_FEATURES_STRUCT,
                        "drawIndirectCount"
                );
                drawIndirectCountFeatureSet = new FeatureSet(
                        "Borealium Draw Indirect Count",
                        Set.of(),
                        Set.of(dicFeature)
                );
            }
            return drawIndirectCountFeatureSet;
        }
    }

    /**
     * Returns {@code true} when the immutable startup opt-in ({@code -Dborealium.gpuDrivenTerrain=true}
     * or test override) is enabled, independent of live {@link BorealiumServices#featureBits} toggles.
     */
    public static boolean isStartupOptInEnabled() {
        Boolean startup = startupOptInOverride;
        if (startup != null) {
            return startup;
        }
        Boolean enabled = enabledOverride;
        if (enabled != null) {
            return enabled;
        }
        return DEFAULT_ENABLED;
    }

    /**
     * Returns {@code true} when RenderPearl should request optional
     * {@code VkPhysicalDeviceVulkan12Features.drawIndirectCount} during logical device creation.
     * Gated on the immutable startup opt-in (not live {@code vulkanHiZCulling}) so opting in via
     * {@code -Dborealium.gpuDrivenTerrain=true} works even when {@code vulkanHiZCulling} is toggled
     * on later in-game or during A/B/B/A benchmark legs.
     */
    public static boolean shouldRequestDrawIndirectCountFeatureSet() {
        if (!isStartupOptInEnabled()) {
            return false;
        }
        return !hasPolydiumSafe();
    }

    /**
     * Pure capability evaluation helper (also callable from unit tests).
     */
    public static boolean evaluateHardwareSupport(
            boolean drawIndirectCountFeatureEnabled,
            boolean drawIndirectCountDispatchAvailable,
            boolean drawIndirectSupported,
            boolean multiDrawIndirectSupported,
            boolean dynamicRenderingSupported
    ) {
        return drawIndirectCountFeatureEnabled
                && drawIndirectCountDispatchAvailable
                && drawIndirectSupported
                && multiDrawIndirectSupported
                && dynamicRenderingSupported;
    }

    /**
     * Called once {@code VulkanDevice.<init>} completes with the resolved logical {@link VkDevice},
     * enabled {@link FeatureSet}, and {@link DeviceInfo}.
     */
    public static void onVulkanDeviceInitialized(
            VkDevice vkDevice,
            FeatureSet enabledFeatures,
            DeviceInfo deviceInfo
    ) {
        boolean featureEnabled = false;
        if (enabledFeatures != null) {
            try {
                featureEnabled = enabledFeatures.contains(drawIndirectCountFeatureSet());
            } catch (Throwable t) {
                LOGGER.warn("Failed to query drawIndirectCount enabled state: {}", t.getMessage());
            }
        }
        boolean dispatchAvailable = vkDevice != null && VulkanCoreDispatch.hasDrawIndirectCount(vkDevice);
        boolean dynamicRendering = vkDevice != null && VulkanCoreDispatch.hasDynamicRendering(vkDevice);
        DeviceFeatures features = deviceInfo != null ? deviceInfo.features() : null;
        boolean drawIndirect = features != null && features.drawIndirect();
        boolean multiDrawIndirect = features != null && features.multiDrawIndirect();

        drawIndirectCountSupported = evaluateHardwareSupport(
                featureEnabled,
                dispatchAvailable,
                drawIndirect,
                multiDrawIndirect,
                dynamicRendering
        );
        deviceInitialized = true;

        LOGGER.info(
                "GPU-driven terrain device init: hwSupported={} (drawIndirectCountFeature={}, dispatch={}, drawIndirect={}, multiDrawIndirect={}, dynamicRendering={}), startupOptIn={}, configEnabled={}, activeNow={}, pendingMixins={}",
                drawIndirectCountSupported,
                featureEnabled,
                dispatchAvailable,
                drawIndirect,
                multiDrawIndirect,
                dynamicRendering,
                isStartupOptInEnabled(),
                isConfigEnabled(),
                isGpuDrivenActive(),
                missingRequiredMixins()
        );
    }

    public static boolean isDeviceInitialized() {
        return deviceInitialized;
    }

    public static boolean hasDrawIndirectCount() {
        return drawIndirectCountSupported;
    }

    public static boolean isConfigEnabled() {
        Boolean override = enabledOverride;
        if (override != null) {
            return override;
        }
        if (!isStartupOptInEnabled()) {
            return false;
        }
        int bits = BorealiumServices.featureBits;
        return (bits & (BorealiumServices.BIT_ENABLED | BorealiumServices.BIT_VULKAN_HIZ))
                == (BorealiumServices.BIT_ENABLED | BorealiumServices.BIT_VULKAN_HIZ);
    }

    /**
     * Returns {@code true} iff all hardware, compatibility, shader-pack, mixin-integrity, and
     * configuration gates pass for zero-readback two-phase GPU-driven terrain culling.
     */
    public static boolean isGpuDrivenActive() {
        return drawIndirectCountSupported
                && isConfigEnabled()
                && !hasPolydiumSafe()
                && !isIrisShaderActiveSafe()
                && areRequiredMixinsApplied();
    }

    /**
     * Returns {@code true} when incremental section metadata tracking should stay synchronized.
     *
     * <p>Gated on the immutable startup opt-in ({@link #isStartupOptInEnabled()}) rather than live
     * {@link BorealiumServices#featureBits} so toggling Borealium off/on via F8, the config UI,
     * Iris shader packs, or {@code BorealiumBenchmark} A/B/B/A legs never drops section uploads,
     * removals, or arena {@code baseVertex} moves. Users who did not opt in at startup still pay
     * zero tracking CPU or memory overhead.</p>
     */
    public static boolean shouldTrackSectionMetadata() {
        return drawIndirectCountSupported && isStartupOptInEnabled() && !hasPolydiumSafe();
    }

    private static boolean hasPolydiumSafe() {
        Boolean override = polydiumOverride;
        if (override != null) {
            return override;
        }
        if (!ModCompatMatrix.hasPolydiumSafe()) {
            return false;
        }
        return !(ModCompatMatrix.isPolydiumVulkanTakeoverActiveSafe()
                && ModCompatMatrix.isPolydiumOcclusionTakeoverActiveSafe());
    }

    private static boolean isIrisShaderActiveSafe() {
        Boolean override = irisActiveOverride;
        if (override != null) {
            return override;
        }
        try {
            return ModCompatMatrix.isIrisShaderActive();
        } catch (Throwable ignored) {
            return false;
        }
    }

    // --- Test hooks ---

    public static void setDrawIndirectCountForTesting(boolean supported) {
        drawIndirectCountSupported = supported;
        deviceInitialized = true;
    }

    public static void setStartupOptInForTesting(Boolean startupOptIn) {
        startupOptInOverride = startupOptIn;
    }

    public static void setEnabledForTesting(Boolean enabled) {
        enabledOverride = enabled;
    }

    public static void setPolydiumOverrideForTesting(Boolean polydiumLoaded) {
        polydiumOverride = polydiumLoaded;
    }

    public static void setIrisActiveOverrideForTesting(Boolean irisActive) {
        irisActiveOverride = irisActive;
    }

    public static void setRequiredMixinsAppliedForTesting(Boolean applied) {
        mixinsAppliedOverride = applied;
    }

    public static void resetForTesting() {
        drawIndirectCountSupported = false;
        deviceInitialized = false;
        startupOptInOverride = null;
        enabledOverride = null;
        polydiumOverride = null;
        irisActiveOverride = null;
        mixinsAppliedOverride = null;
        mixinVerificationEnabled = false;
        appliedMixins.clear();
    }
}
