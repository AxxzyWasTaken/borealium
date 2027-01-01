package org.aurora.borealium.vk2;

import org.aurora.borealium.compat.ModCompatMatrix;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Zero-allocation probe for Polydium's {@code OcclusionDepth.canCapture()} predicate.
 *
 * <p>Polydium updates {@code OcclusionDepth.captureDue} via {@code OcclusionCuller.cull()} during
 * {@code LevelRenderer.prepareChunkRenders()}, before {@code LevelRenderer.addMainPass()} and
 * before {@code FrameGraphBuilder.execute()} opens any GPU render pass. Querying
 * {@code canCapture()} at {@code addMainPass()} therefore predicts with 100% accuracy whether
 * {@code MixinOcclusionDepthCapture} will split the main render pass and sample {@code mainDepth}
 * on the current frame.
 *
 * <p>Fail-closed: when Polydium is loaded and reflection/lookup fails, this probe returns
 * {@code true} so {@code mainDepth} keeps {@code STORE_OP_STORE}.
 */
public final class PolydiumOcclusionDepthProbe {
    private static final Logger LOGGER = LoggerFactory.getLogger("borealium-vk2");
    private static final String OCCLUSION_DEPTH_CLASS =
            "org.polyfrost.polydium.client.perf.OcclusionDepth";

    private static volatile boolean resolved;
    private static volatile MethodHandle canCaptureHandle;
    private static volatile MethodHandle latestVersionHandle;
    private static volatile MethodHandle captureCountHandle;
    private static volatile MethodHandle latestSequenceHandle;
    private static volatile boolean probeFailed;
    private static volatile boolean latestVersionFailed;
    private static volatile boolean sequenceProbeFailed;
    private static Boolean overrideForTesting;
    private static Long latestVersionOverrideForTesting;
    private static Long captureCountOverrideForTesting;
    private static Long latestSequenceOverrideForTesting;

    private PolydiumOcclusionDepthProbe() {
    }

    /**
     * Returns {@code true} if Polydium will (or might) capture {@code mainDepth} on this frame.
     */
    public static boolean isCaptureDue() {
        Boolean override = overrideForTesting;
        if (override != null) {
            return override;
        }
        if (!ModCompatMatrix.hasPolydiumSafe()) {
            return false;
        }
        MethodHandle handle = resolveHandle();
        if (handle == null) {
            return true;
        }
        try {
            return (boolean) handle.invokeExact();
        } catch (Throwable t) {
            if (!probeFailed) {
                probeFailed = true;
                LOGGER.warn(
                        "[borealium-vk2] Polydium OcclusionDepth.canCapture() invocation failed; keeping STORE_OP_STORE",
                        t);
            }
            return true;
        }
    }

    /**
     * Returns Polydium's {@code OcclusionDepth.latestVersion()} (strictly {@code > 0} once at
     * least one depth capture has completed since the last {@code reset()}), or {@code 0L}
     * (fail-closed) if Polydium is absent or reflection fails.
     */
    public static long latestVersion() {
        Long override = latestVersionOverrideForTesting;
        if (override != null) {
            return override;
        }
        if (!ModCompatMatrix.hasPolydiumSafe()) {
            return 0L;
        }
        resolveHandle();
        MethodHandle handle = latestVersionFailed ? null : latestVersionHandle;
        if (handle == null) {
            return 0L;
        }
        try {
            return (long) handle.invokeExact();
        } catch (Throwable t) {
            if (!latestVersionFailed) {
                latestVersionFailed = true;
                LOGGER.warn(
                        "[borealium-vk2] Polydium OcclusionDepth.latestVersion() invocation failed; keeping static occlusion skip fail-closed",
                        t);
            }
            return 0L;
        }
    }

    /**
     * Returns Polydium's monotonic {@code OcclusionDepth.captureCount()} (incremented only when
     * {@code capture()} actually dispatches a GPU depth downsample + readback), or {@code 0L}
     * (fail-closed) if Polydium is absent or reflection fails.
     */
    public static long captureCount() {
        Long override = captureCountOverrideForTesting;
        if (override != null) {
            return override;
        }
        if (!ModCompatMatrix.hasPolydiumSafe()) {
            return 0L;
        }
        resolveHandle();
        MethodHandle handle = sequenceProbeFailed ? null : captureCountHandle;
        if (handle == null) {
            return 0L;
        }
        try {
            return (long) handle.invokeExact();
        } catch (Throwable t) {
            if (!sequenceProbeFailed) {
                sequenceProbeFailed = true;
                LOGGER.warn(
                        "[borealium-vk2] Polydium OcclusionDepth.captureCount() invocation failed; keeping static occlusion skip fail-closed",
                        t);
            }
            return 0L;
        }
    }

    /**
     * Returns Polydium's {@code OcclusionDepth.latestSequence()} (the {@code captureCount()}
     * sequence number of the most recently completed GPU readback), or {@code 0L} (fail-closed)
     * if Polydium is absent or reflection fails.
     */
    public static long latestSequence() {
        Long override = latestSequenceOverrideForTesting;
        if (override != null) {
            return override;
        }
        if (!ModCompatMatrix.hasPolydiumSafe()) {
            return 0L;
        }
        resolveHandle();
        MethodHandle handle = sequenceProbeFailed ? null : latestSequenceHandle;
        if (handle == null) {
            return 0L;
        }
        try {
            return (long) handle.invokeExact();
        } catch (Throwable t) {
            if (!sequenceProbeFailed) {
                sequenceProbeFailed = true;
                LOGGER.warn(
                        "[borealium-vk2] Polydium OcclusionDepth.latestSequence() invocation failed; keeping static occlusion skip fail-closed",
                        t);
            }
            return 0L;
        }
    }

    private static MethodHandle resolveHandle() {
        if (resolved) {
            return probeFailed ? null : canCaptureHandle;
        }
        synchronized (PolydiumOcclusionDepthProbe.class) {
            if (resolved) {
                return probeFailed ? null : canCaptureHandle;
            }
            try {
                Class<?> cls = Class.forName(
                        OCCLUSION_DEPTH_CLASS,
                        false,
                        PolydiumOcclusionDepthProbe.class.getClassLoader());
                MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                canCaptureHandle = lookup.findStatic(
                        cls, "canCapture", MethodType.methodType(boolean.class));
                try {
                    latestVersionHandle = lookup.findStatic(
                            cls, "latestVersion", MethodType.methodType(long.class));
                } catch (Throwable t) {
                    latestVersionFailed = true;
                    latestVersionHandle = null;
                    LOGGER.warn(
                            "[borealium-vk2] Unable to resolve {}.latestVersion(); keeping static occlusion skip fail-closed",
                            OCCLUSION_DEPTH_CLASS,
                            t);
                }
                try {
                    captureCountHandle = lookup.findStatic(
                            cls, "captureCount", MethodType.methodType(long.class));
                    latestSequenceHandle = lookup.findStatic(
                            cls, "latestSequence", MethodType.methodType(long.class));
                } catch (Throwable t) {
                    sequenceProbeFailed = true;
                    captureCountHandle = null;
                    latestSequenceHandle = null;
                    LOGGER.warn(
                            "[borealium-vk2] Unable to resolve {}.captureCount()/latestSequence(); keeping static occlusion skip fail-closed",
                            OCCLUSION_DEPTH_CLASS,
                            t);
                }
            } catch (Throwable t) {
                probeFailed = true;
                latestVersionFailed = true;
                sequenceProbeFailed = true;
                canCaptureHandle = null;
                latestVersionHandle = null;
                captureCountHandle = null;
                latestSequenceHandle = null;
                LOGGER.warn(
                        "[borealium-vk2] Unable to resolve {}.canCapture(); keeping mainDepth STORE_OP_STORE",
                        OCCLUSION_DEPTH_CLASS,
                        t);
            }
            resolved = true;
            return probeFailed ? null : canCaptureHandle;
        }
    }

    static void setCaptureOverrideForTesting(Boolean value) {
        overrideForTesting = value;
    }

    static void setLatestVersionOverrideForTesting(Long value) {
        latestVersionOverrideForTesting = value;
    }

    static void setCaptureCountOverrideForTesting(Long value) {
        captureCountOverrideForTesting = value;
    }

    static void setLatestSequenceOverrideForTesting(Long value) {
        latestSequenceOverrideForTesting = value;
    }

    static void resetForTesting() {
        overrideForTesting = null;
        latestVersionOverrideForTesting = null;
        captureCountOverrideForTesting = null;
        latestSequenceOverrideForTesting = null;
    }
}
