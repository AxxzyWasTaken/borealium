package org.aurora.borealium.vk2;

import com.mojang.renderpearl.api.device.GpuSurface;

/**
 * Adaptive Vulkan in-flight pipeline depth policy (Wave 11B).
 *
 * <p>RenderPearl defaults to {@code MAX_SUBMITS_IN_FLIGHT = 2} ({@code awaitSubmitCompletion(S - 2)},
 * which waits on Frame {@code N - 1} right after submitting Frame {@code N}). At 2,000+ FPS
 * (~430–475 µs/frame), GPU completion latency (~500–650 µs) causes a synchronous stall on every
 * frame. Widening the encoder ring to {@code K = 3} with companion widening of
 * {@code VulkanGpuSurface.acquireSemaphores} ({@code 2 -> 4}) and {@code MappableRingBuffer}
 * ({@code 3 -> 4}, compensating for the {@code +1} off-by-one post-submit {@code rotate()})
 * allows uncapped presentation modes ({@code IMMEDIATE} / {@code MAILBOX}) with {@code >= 4}
 * swapchain images to run at lag {@code L = 3} ({@code awaitSubmitCompletion(S - 3)} = Frame
 * {@code N - 2}), while dynamically clamping back to {@code L = 2} on {@code FIFO} / VSync,
 * {@code < 4} swapchain images, or whenever {@code -Dborealium.adaptiveTripleInFlight=false} is
 * active.</p>
 *
 * <p>Dynamic {@code L: 3 <-> 2} switching with fixed {@code K = 3} storage is unconditionally safe:
 * {@code L <= K} always holds, so waiting on {@code S - 2} strictly implies {@code S - 3} (the
 * command pool, destruction bucket, and checkpoint frame being recycled) is already complete.</p>
 */
public final class AdaptiveInFlightPolicy {
    public static final int DEFAULT_IN_FLIGHT_DEPTH = 2;
    public static final int TRIPLE_IN_FLIGHT_DEPTH = 3;

    public static final int DEFAULT_ACQUIRE_SEMAPHORE_COUNT = 2;
    public static final int TRIPLE_ACQUIRE_SEMAPHORE_COUNT = 4;

    public static final int DEFAULT_MAPPABLE_RING_SLOTS = 3;
    public static final int TRIPLE_MAPPABLE_RING_SLOTS = 4;

    public static final int MIN_SWAPCHAIN_IMAGES_FOR_TRIPLE = 4;

    private static final boolean STARTUP_ENABLED = VulkanFastPathConfig.parseDefaultTrue(
            System.getProperty(VulkanFastPathConfig.SYSPROP_ADAPTIVE_TRIPLE_IN_FLIGHT))
            && VulkanFastPathConfig.parseDefaultTrue(
            System.getProperty("borealium.vk2.uncappedTripleInFlight"));

    private static volatile boolean surfaceTripleEligible = false;
    private static volatile GpuSurface.PresentMode activePresentMode = null;
    private static volatile int activeSwapchainImageCount = 0;
    private static volatile int activeAcquireSemaphoreCount = DEFAULT_ACQUIRE_SEMAPHORE_COUNT;

    private AdaptiveInFlightPolicy() {
    }

    /** Whether startup allocation was armed for {@code K = 3} ({@code -Dborealium.adaptiveTripleInFlight}). */
    public static boolean isStartupEnabled() {
        return STARTUP_ENABLED;
    }

    public static int encoderRingDepth(boolean tripleEnabled) {
        return tripleEnabled ? TRIPLE_IN_FLIGHT_DEPTH : DEFAULT_IN_FLIGHT_DEPTH;
    }

    public static int acquireSemaphoreCount(boolean tripleEnabled) {
        return tripleEnabled ? TRIPLE_ACQUIRE_SEMAPHORE_COUNT : DEFAULT_ACQUIRE_SEMAPHORE_COUNT;
    }

    public static int mappableRingBufferSlots(boolean tripleEnabled) {
        return tripleEnabled ? TRIPLE_MAPPABLE_RING_SLOTS : DEFAULT_MAPPABLE_RING_SLOTS;
    }

    public static int startupEncoderRingDepth() {
        return encoderRingDepth(STARTUP_ENABLED);
    }

    public static int startupAcquireSemaphoreCount() {
        return acquireSemaphoreCount(STARTUP_ENABLED);
    }

    public static int startupMappableRingBufferSlots() {
        return mappableRingBufferSlots(STARTUP_ENABLED);
    }

    /**
     * Pure predicate: true iff the active swapchain supports {@code L = 3} without acquire
     * semaphore reuse or swapchain image starvation.
     */
    public static boolean isSurfaceEligibleForTriple(
            GpuSurface.PresentMode presentMode,
            int swapchainImageCount,
            int acquireSemaphoreCount) {
        return WaylandPresentPolicy.isUncappedMode(presentMode)
                && swapchainImageCount >= MIN_SWAPCHAIN_IMAGES_FOR_TRIPLE
                && acquireSemaphoreCount >= TRIPLE_ACQUIRE_SEMAPHORE_COUNT;
    }

    /**
     * Updates cached swapchain state after {@code VulkanGpuSurface.configure()} succeeds.
     */
    public static void updateSurfaceState(
            GpuSurface.PresentMode presentMode,
            int swapchainImageCount,
            int acquireSemaphoreCount) {
        int safeImages = Math.max(0, swapchainImageCount);
        int safeSems = Math.max(0, acquireSemaphoreCount);
        activePresentMode = presentMode;
        activeSwapchainImageCount = safeImages;
        activeAcquireSemaphoreCount = safeSems;
        surfaceTripleEligible = isSurfaceEligibleForTriple(presentMode, safeImages, safeSems);
    }

    /**
     * Clears swapchain eligibility on swapchain destruction or surface close so any subsequent
     * submission defaults safely to {@code L = 2}.
     */
    public static void clearSurfaceState() {
        activePresentMode = null;
        activeSwapchainImageCount = 0;
        surfaceTripleEligible = false;
    }

    public static boolean isSurfaceTripleEligible() {
        return surfaceTripleEligible;
    }

    public static GpuSurface.PresentMode activePresentMode() {
        return activePresentMode;
    }

    public static int activeSwapchainImageCount() {
        return activeSwapchainImageCount;
    }

    public static int activeAcquireSemaphoreCount() {
        return activeAcquireSemaphoreCount;
    }

    /**
     * Zero-allocation hot-path lag selector invoked inside {@code VulkanCommandEncoder.submit()}.
     */
    public static long selectInFlightLag(int allocatedEncoderDepth) {
        if (STARTUP_ENABLED
                && allocatedEncoderDepth >= TRIPLE_IN_FLIGHT_DEPTH
                && surfaceTripleEligible
                && VulkanFastPathConfig.isAdaptiveTripleInFlightEnabled()) {
            return TRIPLE_IN_FLIGHT_DEPTH;
        }
        return DEFAULT_IN_FLIGHT_DEPTH;
    }

    /**
     * Pure deterministic lag selector for unit testing all boundary conditions and toggles.
     */
    public static long selectInFlightLag(
            boolean featureEnabled,
            int allocatedEncoderDepth,
            int acquireSemaphoreCount,
            int mappableRingSlots,
            GpuSurface.PresentMode presentMode,
            int swapchainImageCount) {
        if (featureEnabled
                && allocatedEncoderDepth >= TRIPLE_IN_FLIGHT_DEPTH
                && mappableRingSlots >= TRIPLE_MAPPABLE_RING_SLOTS
                && isSurfaceEligibleForTriple(presentMode, swapchainImageCount, acquireSemaphoreCount)) {
            return TRIPLE_IN_FLIGHT_DEPTH;
        }
        return DEFAULT_IN_FLIGHT_DEPTH;
    }

    /** Resets cached surface state for isolated unit tests. */
    public static void resetForTesting() {
        activePresentMode = null;
        activeSwapchainImageCount = 0;
        activeAcquireSemaphoreCount = DEFAULT_ACQUIRE_SEMAPHORE_COUNT;
        surfaceTripleEligible = false;
    }
}
