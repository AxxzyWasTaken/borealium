package org.aurora.borealium.hw;

import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumServices;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Track 1 bootstrap and scheduler coordinator: detects Apple Silicon topology once
 * and coordinates Sodium ChunkBuilder worker sizing and worker-side P-core thread affinity.
 *
 * <p>The client render thread is intentionally left on the full online CPU mask so Linux
 * {@link Runtime#availableProcessors()} stays accurate and {@code clone()} affinity
 * inheritance never clamps worker pools spawned lazily from the render thread.
 */
public final class BorealiumTrack1Bootstrap {
    private static final Logger LOGGER = LoggerFactory.getLogger("Borealium/HW");
    private static final AtomicBoolean INITIALIZED = new AtomicBoolean(false);

    private BorealiumTrack1Bootstrap() {}

    /**
     * Initializes Track 1 hardware detection and logs the detected SoC/core layout once.
     * Never narrows the client render thread's affinity mask.
     */
    public static void init() {
        if (!INITIALIZED.compareAndSet(false, true)) {
            return;
        }

        AppleHwProfile profile = AppleHwDetector.detectAndPublish();
        LOGGER.info("Detected hardware topology: {}", profile.summary());
    }

    /**
     * Pins the calling Sodium {@code ChunkBuilder} worker thread to the P-core cluster
     * when Borealium P-core pinning is active on Apple Silicon.
     */
    public static boolean pinChunkWorkerThreadIfEnabled() {
        if (!BorealiumServices.isActive()) {
            return false;
        }
        BorealiumConfigView cfg = BorealiumServices.config();
        if (!cfg.pCoreThreadPinning()) {
            return false;
        }
        AppleHwProfile profile = AppleHwDetector.getProfile();
        if (!profile.shouldPinToPCores()) {
            return false;
        }
        return AppleHwNative.pinCurrentThreadToPCores();
    }

    /**
     * Resolves the optimal Sodium {@code ChunkBuilder} worker count when Sodium's
     * {@code chunk_builder_threads == 0} (auto). Returns {@code -1} to defer to Sodium's default.
     */
    public static int resolveOptimalChunkBuilderThreads() {
        return resolveOptimalChunkBuilderThreads(
                AppleHwDetector.getProfile(),
                BorealiumServices.config(),
                Runtime.getRuntime().availableProcessors()
        );
    }

    /**
     * Pure testable resolver for optimal Sodium {@code ChunkBuilder} thread count.
     * Returns {@code -1} when Borealium should not override Sodium's auto thread count.
     */
    public static int resolveOptimalChunkBuilderThreads(AppleHwProfile profile,
                                                        BorealiumConfigView cfg,
                                                        int maxAvailableThreads) {
        if (cfg == null || !cfg.enabled()) {
            return -1;
        }
        int safeMax = Math.max(1, maxAvailableThreads);
        int explicitOverride = cfg.chunkBuilderThreadsOverride();
        if (explicitOverride > 0) {
            return Math.min(explicitOverride, safeMax);
        }
        if (!cfg.pCoreThreadPinning() || profile == null || !profile.shouldPinToPCores()) {
            return -1;
        }
        return Math.min(profile.optimalChunkBuilderThreads(), safeMax);
    }
}
