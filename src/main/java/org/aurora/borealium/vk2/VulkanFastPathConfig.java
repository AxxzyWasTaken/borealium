package org.aurora.borealium.vk2;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Runtime feature flags, safe fallback switches, and lightweight telemetry for
 * Borealium's RenderPearl Vulkan / Honeykrisp TBDR fast paths.
 *
 * <p>All flags default to {@code true} and may be toggled cleanly at runtime
 * (for example by isolation commands or config UI wiring).
 */
public final class VulkanFastPathConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("borealium-vk2");

    public static volatile boolean enabled = true;
    public static volatile boolean honeykrispIndirectBackend = true;
    public static volatile boolean guiDepthElision = true;
    public static volatile boolean deferredClearFusion = true;
    public static volatile boolean ephemeralDepthStoreDontCare = true;
    public static volatile boolean scopedBarriersAndCopyBatching = true;
    public static volatile boolean skipEmptyUmaTransientCb = true;
    public static volatile boolean narrowPushConstantStages = true;
    public static volatile boolean texelBufferViewCache = true;
    public static volatile boolean presentBeforeWait = true;
    public static volatile boolean vec4TextureUploadAlign = true;
    public static volatile boolean tileLocalOit = true;
    public static volatile boolean nativeCommandStream = true;
    public static volatile boolean uncappedWaylandPresent = true;
    public static volatile boolean asyncSwapchainPresent = true;
    public static volatile boolean renderPassCoalescing =
            !"false".equalsIgnoreCase(System.getProperty("borealium.vk2.renderPassCoalescing"));
    public static volatile boolean optimalAttachmentLayouts =
            !"false".equalsIgnoreCase(System.getProperty("borealium.vk2.optimalAttachmentLayouts"));
    public static volatile boolean crossPassStateCache =
            !"false".equalsIgnoreCase(System.getProperty("borealium.vk2.crossPassStateCache"));
    public static volatile boolean fastPushDescriptors =
            !"false".equalsIgnoreCase(System.getProperty("borealium.vk2.fastPushDescriptors"));
    public static final String FAST_PUSH_TEXEL_BUFFERS_SYSPROP = "borealium.fastPushTexelBuffers";
    public static volatile boolean fastPushTexelBuffers =
            parseDefaultTrue(System.getProperty(FAST_PUSH_TEXEL_BUFFERS_SYSPROP));
    public static volatile boolean elideEndOfCbBarriers =
            !"false".equalsIgnoreCase(System.getProperty("borealium.elideEndOfCbBarriers"));
    public static final String SYSPROP_ELIDE_SWAP_ACQUIRE_BARRIER = "borealium.elideSwapAcquireBarrier";
    public static volatile boolean elideSwapAcquireBarrier =
            parseDefaultTrue(System.getProperty(SYSPROP_ELIDE_SWAP_ACQUIRE_BARRIER));
    public static final String SYSPROP_ADAPTIVE_TRIPLE_IN_FLIGHT = "borealium.adaptiveTripleInFlight";
    public static volatile boolean adaptiveTripleInFlight =
            parseDefaultTrue(System.getProperty(SYSPROP_ADAPTIVE_TRIPLE_IN_FLIGHT))
                    && parseDefaultTrue(System.getProperty("borealium.vk2.uncappedTripleInFlight"));
    public static volatile boolean skipStaticOcclusionCapture =
            !"false".equalsIgnoreCase(System.getProperty("borealium.skipStaticOcclusionCapture"));
    /** Live switch; {@link DirectSwapchain#isConfigured()} decides at startup if it can work at all. */
    public static volatile boolean directSwapchain = true;
    /** Live switch; {@link DirectTerrainDraws#isConfigured()} decides at startup if it can work at all. */
    public static volatile boolean directTerrainDraws = true;
    /** Live switch; {@link DirectUmaUploads#isConfigured()} decides at startup if it can work at all. */
    public static volatile boolean directUmaUploads = true;

    /**
     * Automatic safety escape hatch: flipped to {@code true} if an unexpected
     * runtime condition occurs during scoped barrier or deferred clear handling.
     */
    public static volatile boolean runtimeBarrierFallback = false;
    private static final AtomicBoolean FALLBACK_LOGGED = new AtomicBoolean(false);

    /**
     * Automatic safety escape hatch: flipped to {@code true} if the native FFM command-stream
     * decoder reports a validation/ABI error at runtime, seamlessly falling back to LWJGL.
     */
    public static volatile boolean runtimeCmdStreamFallback = false;
    private static final AtomicBoolean CMD_STREAM_FALLBACK_LOGGED = new AtomicBoolean(false);

    /** System property to explicitly enable or disable Vulkan render-pass debug group labels. */
    public static final String SYSPROP_DEBUG_LABELS = "borealium.debugLabels";

    /** System property escape hatch forcing non-critical Panama FFM command-stream downcalls. */
    public static final String SYSPROP_FORCE_NON_CRITICAL_CMD_STREAM = "borealium.forceNonCriticalCmdStream";

    /**
     * Set to {@code true} when Vulkan validation layers, {@code VK_EXT_debug_report}, high-verbosity
     * debug messenger callbacks (WARNING/INFO/VERBOSE), or an unknown enabled {@code VulkanDebug}
     * implementation are active on the logical device's instance. Forces normal (non-critical)
     * Panama FFM downcalls so native-to-Java debug callbacks never fire inside
     * {@code Linker.Option.critical(false)}. Bare {@code VK_EXT_debug_utils} label setups leave this
     * {@code false}.
     */
    public static volatile boolean vulkanDebugCallbackActive = false;

    /**
     * Set to {@code true} when per-draw-group Vulkan debug labels ({@code pushDebugGroup} /
     * {@code popDebugGroup}) should flush the native command stream and emit
     * {@code vkCmdBeginDebugUtilsLabelEXT} / {@code vkCmdEndDebugUtilsLabelEXT} (active when
     * validation layers, RenderDoc/capture tools, or {@code -Dborealium.debugLabels=true} are
     * active; {@code false} during normal gameplay so debug-group calls perform zero flushes and
     * zero JNI/UTF-8 stack work).
     */
    public static volatile boolean vulkanDebugLabelsActive = false;

    /**
     * Diagnostic counter collection switch. Defaults to {@code false} so hot Vulkan paths
     * perform zero {@code AtomicLong} RMW barriers unless explicitly enabled (e.g., by tests).
     */
    public static volatile boolean statsEnabled = false;

    // Lightweight diagnostic counters
    public static final AtomicLong STAT_HONEYKRISP_INDIRECT_SELECTED = new AtomicLong();
    public static final AtomicLong STAT_GUI_DEPTH_CLEARS_ELIDED = new AtomicLong();
    public static final AtomicLong STAT_GUI_DEPTH_ATTACHMENTS_ELIDED = new AtomicLong();
    public static final AtomicLong STAT_DEFERRED_CLEARS_FUSED = new AtomicLong();
    public static final AtomicLong STAT_DEFERRED_CLEARS_COALESCED = new AtomicLong();
    public static final AtomicLong STAT_DEFERRED_CLEARS_FLUSHED = new AtomicLong();
    public static final AtomicLong STAT_EPHEMERAL_STORE_DONT_CARE = new AtomicLong();
    public static final AtomicLong STAT_GLOBAL_BARRIERS_ELIMINATED = new AtomicLong();
    public static final AtomicLong STAT_LOCAL_MERGE_BARRIERS = new AtomicLong();
    public static final AtomicLong STAT_UMA_EMPTY_TRANSIENT_CBS_SKIPPED = new AtomicLong();
    public static final AtomicLong STAT_BUFFER_VIEW_CACHE_HITS = new AtomicLong();
    public static final AtomicLong STAT_BUFFER_VIEW_CACHE_MISSES = new AtomicLong();
    public static final AtomicLong STAT_PRESENT_BEFORE_WAIT_COUNT = new AtomicLong();
    public static final AtomicLong STAT_VEC4_TEXTURE_UPLOADS_ALIGNED = new AtomicLong();
    public static final AtomicLong STAT_TILE_LOCAL_OIT_MERGED_PASSES = new AtomicLong();
    public static final AtomicLong STAT_TILE_LOCAL_OIT_BAILOUTS = new AtomicLong();
    public static final AtomicLong STAT_CMD_STREAM_FLUSHES = new AtomicLong();
    public static final AtomicLong STAT_CMD_STREAM_COMMANDS = new AtomicLong();
    public static final AtomicLong STAT_CMD_STREAM_FALLBACKS = new AtomicLong();
    public static final AtomicLong STAT_ASYNC_PRESENTS_DISPATCHED = new AtomicLong();
    public static final AtomicLong STAT_SWAPCHAIN_UNCAPPED_CONFIGS = new AtomicLong();
    public static final AtomicLong STAT_RENDER_PASSES_MERGED = new AtomicLong();
    public static final AtomicLong STAT_RENDER_PASSES_SPLIT = new AtomicLong();
    public static final AtomicLong STAT_OPTIMAL_LAYOUT_TRANSITIONS = new AtomicLong();
    public static final AtomicLong STAT_CB_STATE_ELIDED = new AtomicLong();
    public static final AtomicLong STAT_FAST_DESCRIPTOR_PUSHES = new AtomicLong();
    public static final AtomicLong STAT_DESCRIPTOR_PUSHES_ELIDED = new AtomicLong();
    public static final AtomicLong STAT_END_CB_BARRIERS_ELIDED = new AtomicLong();
    public static final AtomicLong STAT_SWAP_ACQUIRE_BARRIERS_ELIDED = new AtomicLong();

    private VulkanFastPathConfig() {
    }

    public static boolean isHoneykrispIndirectEnabled() {
        return enabled && honeykrispIndirectBackend;
    }

    public static boolean isGuiDepthElisionEnabled() {
        return enabled && guiDepthElision;
    }

    public static boolean isDeferredClearFusionEnabled() {
        return enabled && deferredClearFusion && !runtimeBarrierFallback;
    }

    public static boolean isEphemeralDepthStoreDontCareEnabled() {
        return enabled && ephemeralDepthStoreDontCare && !runtimeBarrierFallback;
    }

    public static boolean isScopedBarriersEnabled() {
        return enabled && scopedBarriersAndCopyBatching && !runtimeBarrierFallback;
    }

    public static boolean isSkipEmptyUmaTransientCbEnabled() {
        return enabled && skipEmptyUmaTransientCb;
    }

    public static boolean isNarrowPushConstantStagesEnabled() {
        return enabled && narrowPushConstantStages;
    }

    public static boolean isTexelBufferViewCacheEnabled() {
        return enabled && texelBufferViewCache;
    }

    public static boolean isPresentBeforeWaitEnabled() {
        return enabled && presentBeforeWait;
    }

    public static boolean isVec4TextureUploadAlignEnabled() {
        return enabled && vec4TextureUploadAlign;
    }

    public static boolean isTileLocalOitEnabled() {
        return enabled && tileLocalOit;
    }

    public static boolean isNativeCommandStreamEnabled() {
        return enabled && nativeCommandStream && !runtimeCmdStreamFallback;
    }

    public static boolean isUncappedWaylandPresentEnabled() {
        return enabled && uncappedWaylandPresent;
    }

    public static boolean isAsyncSwapchainPresentEnabled() {
        return enabled && asyncSwapchainPresent;
    }

    public static boolean isRenderPassCoalescingEnabled() {
        return enabled && renderPassCoalescing && !runtimeBarrierFallback;
    }

    public static boolean isDirectSwapchainEnabled() {
        return enabled && directSwapchain;
    }

    public static boolean isDirectTerrainDrawsEnabled() {
        return enabled && directTerrainDraws;
    }

    public static boolean isDirectUmaUploadsEnabled() {
        return enabled && directUmaUploads;
    }

    public static boolean isOptimalAttachmentLayoutsEnabled() {
        return enabled && optimalAttachmentLayouts && !runtimeBarrierFallback;
    }

    public static boolean isCrossPassStateCacheEnabled() {
        return enabled && crossPassStateCache && !isIrisShaderActiveSafe();
    }

    private static boolean isIrisShaderActiveSafe() {
        try {
            return org.aurora.borealium.compat.ModCompatMatrix.isIrisShaderActive();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isFastPushDescriptorsEnabled() {
        return enabled && fastPushDescriptors;
    }

    public static boolean parseDefaultTrue(String property) {
        if (property == null) {
            return true;
        }
        return !"false".equalsIgnoreCase(property.trim());
    }

    public static boolean isFastPushTexelBuffersEnabled() {
        return enabled && fastPushTexelBuffers && TexelBufferViewCache.isCacheActive();
    }

    public static boolean isElideEndOfCbBarriersEnabled() {
        return enabled && elideEndOfCbBarriers && !runtimeBarrierFallback;
    }

    public static boolean isElideSwapAcquireBarrierEnabled() {
        return enabled && elideSwapAcquireBarrier && !runtimeBarrierFallback;
    }

    public static boolean isAdaptiveTripleInFlightEnabled() {
        return enabled && adaptiveTripleInFlight;
    }

    public static boolean isSkipStaticOcclusionCaptureEnabled() {
        return enabled && skipStaticOcclusionCapture;
    }

    public static boolean isVulkanDebugCallbackActive() {
        return vulkanDebugCallbackActive;
    }

    public static boolean isVulkanDebugLabelsActive() {
        return vulkanDebugLabelsActive;
    }

    public static void triggerRuntimeBarrierFallback(String reason) {
        runtimeBarrierFallback = true;
        if (FALLBACK_LOGGED.compareAndSet(false, true)) {
            LOGGER.warn("[borealium-vk2] Triggering safe global-barrier fallback: {}", reason);
        }
    }

    public static void triggerRuntimeCmdStreamFallback(String reason) {
        runtimeCmdStreamFallback = true;
        if (statsEnabled) {
            STAT_CMD_STREAM_FALLBACKS.incrementAndGet();
        }
        if (CMD_STREAM_FALLBACK_LOGGED.compareAndSet(false, true)) {
            LOGGER.warn("[borealium-vk2] Disabling native FFM command stream (falling back to LWJGL): {}", reason);
        }
    }

    public static void recordHoneykrispIndirectSelected() {
        if (statsEnabled) {
            STAT_HONEYKRISP_INDIRECT_SELECTED.incrementAndGet();
        }
    }

    public static void resetDefaults() {
        enabled = true;
        honeykrispIndirectBackend = true;
        guiDepthElision = true;
        deferredClearFusion = true;
        ephemeralDepthStoreDontCare = true;
        scopedBarriersAndCopyBatching = true;
        skipEmptyUmaTransientCb = true;
        narrowPushConstantStages = true;
        texelBufferViewCache = true;
        presentBeforeWait = true;
        directSwapchain = true;
        directTerrainDraws = true;
        directUmaUploads = true;
        vec4TextureUploadAlign = true;
        tileLocalOit = true;
        nativeCommandStream = true;
        uncappedWaylandPresent = true;
        asyncSwapchainPresent = true;
        renderPassCoalescing = true;
        optimalAttachmentLayouts = true;
        crossPassStateCache = true;
        fastPushDescriptors = true;
        fastPushTexelBuffers = true;
        elideEndOfCbBarriers = true;
        elideSwapAcquireBarrier = true;
        adaptiveTripleInFlight = true;
        skipStaticOcclusionCapture = true;
        runtimeBarrierFallback = false;
        FALLBACK_LOGGED.set(false);
        runtimeCmdStreamFallback = false;
        CMD_STREAM_FALLBACK_LOGGED.set(false);
        vulkanDebugCallbackActive = false;
        vulkanDebugLabelsActive = false;
    }

    public static void disableAll() {
        enabled = false;
        honeykrispIndirectBackend = false;
        guiDepthElision = false;
        deferredClearFusion = false;
        ephemeralDepthStoreDontCare = false;
        scopedBarriersAndCopyBatching = false;
        skipEmptyUmaTransientCb = false;
        narrowPushConstantStages = false;
        texelBufferViewCache = false;
        presentBeforeWait = false;
        directSwapchain = false;
        directTerrainDraws = false;
        directUmaUploads = false;
        vec4TextureUploadAlign = false;
        tileLocalOit = false;
        nativeCommandStream = false;
        uncappedWaylandPresent = false;
        asyncSwapchainPresent = false;
        renderPassCoalescing = false;
        optimalAttachmentLayouts = false;
        crossPassStateCache = false;
        fastPushDescriptors = false;
        fastPushTexelBuffers = false;
        elideEndOfCbBarriers = false;
        elideSwapAcquireBarrier = false;
        adaptiveTripleInFlight = false;
        skipStaticOcclusionCapture = false;
    }

    public static void resetStats() {
        STAT_HONEYKRISP_INDIRECT_SELECTED.set(0);
        STAT_GUI_DEPTH_CLEARS_ELIDED.set(0);
        STAT_GUI_DEPTH_ATTACHMENTS_ELIDED.set(0);
        STAT_DEFERRED_CLEARS_FUSED.set(0);
        STAT_DEFERRED_CLEARS_COALESCED.set(0);
        STAT_DEFERRED_CLEARS_FLUSHED.set(0);
        STAT_EPHEMERAL_STORE_DONT_CARE.set(0);
        STAT_GLOBAL_BARRIERS_ELIMINATED.set(0);
        STAT_LOCAL_MERGE_BARRIERS.set(0);
        STAT_UMA_EMPTY_TRANSIENT_CBS_SKIPPED.set(0);
        STAT_BUFFER_VIEW_CACHE_HITS.set(0);
        STAT_BUFFER_VIEW_CACHE_MISSES.set(0);
        STAT_PRESENT_BEFORE_WAIT_COUNT.set(0);
        STAT_VEC4_TEXTURE_UPLOADS_ALIGNED.set(0);
        STAT_TILE_LOCAL_OIT_MERGED_PASSES.set(0);
        STAT_TILE_LOCAL_OIT_BAILOUTS.set(0);
        STAT_CMD_STREAM_FLUSHES.set(0);
        STAT_CMD_STREAM_COMMANDS.set(0);
        STAT_CMD_STREAM_FALLBACKS.set(0);
        STAT_ASYNC_PRESENTS_DISPATCHED.set(0);
        STAT_SWAPCHAIN_UNCAPPED_CONFIGS.set(0);
        STAT_RENDER_PASSES_MERGED.set(0);
        STAT_RENDER_PASSES_SPLIT.set(0);
        STAT_OPTIMAL_LAYOUT_TRANSITIONS.set(0);
        STAT_CB_STATE_ELIDED.set(0);
        STAT_FAST_DESCRIPTOR_PUSHES.set(0);
        STAT_DESCRIPTOR_PUSHES_ELIDED.set(0);
        STAT_END_CB_BARRIERS_ELIDED.set(0);
        STAT_SWAP_ACQUIRE_BARRIERS_ELIDED.set(0);
    }
}
