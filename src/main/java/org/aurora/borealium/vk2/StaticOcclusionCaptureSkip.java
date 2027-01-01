package org.aurora.borealium.vk2;

import net.minecraft.client.Minecraft;

import java.lang.ref.WeakReference;
import java.util.Arrays;

/**
 * Eliminates redundant Polydium {@code OcclusionDepth} GPU depth captures (which force
 * {@code STORE_OP_STORE}, a mid-frame render-pass split, downsample draw, and GPU-to-CPU readback
 * every {@code STILL_INTERVAL} frames) while the camera pose, world identity, and Sodium section
 * mesh epochs are unchanged and a completed depth pyramid is already live.
 *
 * <p>Fail-closed safety invariants:
 * <ul>
 *   <li>Always allows capture when no capture has been dispatched yet or when
 *       {@code OcclusionDepth.latestVersion()} has not advanced past the version recorded when the
 *       last capture was dispatched (ensuring the completed depth pyramid for the current pose and
 *       meshes is actually live on CPU before any skip can occur).</li>
 *   <li>Immediately allows capture on ANY bitwise change to camera {@code (x, y, z)} or the
 *       16-float {@code projection * modelView} matrix (yaw, pitch, roll, FOV, aspect, teleport),
 *       ANY {@code RenderBatchEpoch} change (block break/place, section mesh upload, region
 *       delete), ANY {@code OcclusionDepth.requestCapture()} call, ANY {@code OcclusionDepth.reset()}
 *       call, or ANY world-object change.</li>
 *   <li>Forces a periodic safety refresh every {@value #SAFETY_REFRESH_FRAMES} frames even on a
 *       completely static scene.</li>
 *   <li>Gated by {@code -Dborealium.skipStaticOcclusionCapture} (default {@code true}).</li>
 * </ul>
 */
public final class StaticOcclusionCaptureSkip {
    public static final String SYSPROP = "borealium.skipStaticOcclusionCapture";
    public static final int SAFETY_REFRESH_FRAMES = 512;
    private static final int MATRIX_FLOATS = 16;

    private static volatile Boolean configuredOverrideForTesting;

    private static final float[] FRAME_MATRIX = new float[MATRIX_FLOATS];
    private static double frameX;
    private static double frameY;
    private static double frameZ;
    private static boolean framePoseFinite;
    private static long frameBatchEpoch;
    private static long frameSpriteEpoch;
    private static long frameCullEpoch;
    private static Object frameWorld;
    private static int frameViewportWidth;
    private static int frameViewportHeight;

    private static boolean hasCapturedPose;
    private static final float[] CAPTURED_MATRIX = new float[MATRIX_FLOATS];
    private static double capturedX;
    private static double capturedY;
    private static double capturedZ;
    private static long capturedBatchEpoch;
    private static long capturedSpriteEpoch;
    private static long capturedCullEpoch;
    private static WeakReference<Object> capturedWorldRef;
    private static int capturedViewportWidth;
    private static int capturedViewportHeight;
    private static long capturedPreVersion;
    private static long capturedSequence;

    private static boolean captureRequested;
    private static int framesSinceLastCapture;

    private static long capturesSkipped;
    private static long capturesAllowed;

    private StaticOcclusionCaptureSkip() {
    }

    public static boolean isEnabled() {
        Boolean override = configuredOverrideForTesting;
        if (override != null) {
            return override && VulkanFastPathConfig.isSkipStaticOcclusionCaptureEnabled();
        }
        return VulkanFastPathConfig.isSkipStaticOcclusionCaptureEnabled();
    }

    /**
     * Resolves the current client world object without leaking strong references or crashing in
     * headless unit tests.
     */
    public static Object currentWorldObject() {
        try {
            Minecraft mc = Minecraft.getInstance();
            return mc != null ? mc.level : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Returns the current framebuffer width, or {@code 0} in headless unit tests. */
    public static int currentViewportWidth() {
        try {
            Minecraft mc = Minecraft.getInstance();
            return (mc != null && mc.getWindow() != null) ? mc.getWindow().getWidth() : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** Returns the current framebuffer height, or {@code 0} in headless unit tests. */
    public static int currentViewportHeight() {
        try {
            Minecraft mc = Minecraft.getInstance();
            return (mc != null && mc.getWindow() != null) ? mc.getWindow().getHeight() : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /**
     * Called at {@code OcclusionDepth.describeFrame(float[] matrix, double x, double y, double z)}
     * HEAD, immediately before Polydium evaluates {@code isCaptureDue()}.
     */
    public static void onDescribeFrame(
            float[] matrix,
            double x,
            double y,
            double z,
            long batchEpoch,
            long spriteEpoch,
            long cullEpoch,
            Object worldObject) {
        onDescribeFrame(matrix, x, y, z, batchEpoch, spriteEpoch, cullEpoch, worldObject, 0, 0);
    }

    /**
     * Called at {@code OcclusionDepth.describeFrame(float[] matrix, double x, double y, double z)}
     * HEAD with explicit viewport dimensions (catching same-aspect window resizes where the
     * projection matrix is bitwise unchanged).
     */
    public static void onDescribeFrame(
            float[] matrix,
            double x,
            double y,
            double z,
            long batchEpoch,
            long spriteEpoch,
            long cullEpoch,
            Object worldObject,
            int viewportWidth,
            int viewportHeight) {
        framesSinceLastCapture++;
        frameX = x;
        frameY = y;
        frameZ = z;
        frameBatchEpoch = batchEpoch;
        frameSpriteEpoch = spriteEpoch;
        frameCullEpoch = cullEpoch;
        frameWorld = worldObject;
        frameViewportWidth = viewportWidth;
        frameViewportHeight = viewportHeight;

        boolean finite = Double.isFinite(x)
                && Double.isFinite(y)
                && Double.isFinite(z)
                && matrix != null
                && matrix.length >= MATRIX_FLOATS;
        if (finite) {
            for (int i = 0; i < MATRIX_FLOATS; i++) {
                float v = matrix[i];
                FRAME_MATRIX[i] = v;
                if (!Float.isFinite(v)) {
                    finite = false;
                }
            }
        }
        framePoseFinite = finite;
    }

    /**
     * Convenience overload for callers/tests checking only {@code latestVersion}.
     */
    public static boolean shouldAllowCapture(long currentLatestVersion) {
        return shouldAllowCapture(currentLatestVersion, capturedSequence);
    }

    /**
     * Called when Polydium's {@code isCaptureDue()} returns {@code true}. Returns {@code false}
     * to elide a redundant GPU capture on a static camera with unchanged chunk meshes and a valid
     * completed depth pyramid, or {@code true} to let Polydium run the capture normally.
     *
     * <p>Requires BOTH {@code currentLatestVersion > capturedPreVersion} AND
     * {@code currentLatestSequence >= capturedSequence} (when a sequence was recorded), preventing
     * an earlier in-flight pose's readback from masking a still-pending capture for the current
     * pose.
     */
    public static boolean shouldAllowCapture(long currentLatestVersion, long currentLatestSequence) {
        if (!isEnabled()) {
            capturesAllowed++;
            return true;
        }
        if (!hasCapturedPose || captureRequested || !framePoseFinite) {
            capturesAllowed++;
            return true;
        }
        if (currentLatestVersion <= 0L || currentLatestVersion <= capturedPreVersion) {
            capturesAllowed++;
            return true;
        }
        if (capturedSequence > 0L && currentLatestSequence < capturedSequence) {
            capturesAllowed++;
            return true;
        }
        if (framesSinceLastCapture >= SAFETY_REFRESH_FRAMES) {
            capturesAllowed++;
            return true;
        }
        if (frameBatchEpoch != capturedBatchEpoch
                || frameSpriteEpoch != capturedSpriteEpoch
                || frameCullEpoch != capturedCullEpoch) {
            capturesAllowed++;
            return true;
        }
        Object capturedWorld = capturedWorldRef != null ? capturedWorldRef.get() : null;
        if (capturedWorld != frameWorld) {
            capturesAllowed++;
            return true;
        }
        if (frameViewportWidth != capturedViewportWidth
                || frameViewportHeight != capturedViewportHeight) {
            capturesAllowed++;
            return true;
        }
        if (Double.doubleToRawLongBits(frameX) != Double.doubleToRawLongBits(capturedX)
                || Double.doubleToRawLongBits(frameY) != Double.doubleToRawLongBits(capturedY)
                || Double.doubleToRawLongBits(frameZ) != Double.doubleToRawLongBits(capturedZ)
                || !Arrays.equals(FRAME_MATRIX, CAPTURED_MATRIX)) {
            capturesAllowed++;
            return true;
        }
        capturesSkipped++;
        return false;
    }

    /**
     * Convenience overload recording a dispatched capture without an explicit sequence number.
     */
    public static void onCaptureDispatched(long preCaptureLatestVersion) {
        onCaptureDispatched(preCaptureLatestVersion, 0L);
    }

    /**
     * Called after {@code OcclusionDepth.capture(RenderTarget)} dispatches a GPU depth capture.
     *
     * @param preCaptureLatestVersion value of {@code OcclusionDepth.latestVersion()} immediately
     *                                BEFORE {@code capture()} ran.
     * @param dispatchedSequence      value of {@code OcclusionDepth.captureCount()} immediately
     *                                AFTER {@code capture()} ran ({@code 0} if unavailable).
     */
    public static void onCaptureDispatched(long preCaptureLatestVersion, long dispatchedSequence) {
        if (!framePoseFinite) {
            hasCapturedPose = false;
            return;
        }
        System.arraycopy(FRAME_MATRIX, 0, CAPTURED_MATRIX, 0, MATRIX_FLOATS);
        capturedX = frameX;
        capturedY = frameY;
        capturedZ = frameZ;
        capturedBatchEpoch = frameBatchEpoch;
        capturedSpriteEpoch = frameSpriteEpoch;
        capturedCullEpoch = frameCullEpoch;
        Object prevWorld = capturedWorldRef != null ? capturedWorldRef.get() : null;
        if (frameWorld == null) {
            capturedWorldRef = null;
        } else if (prevWorld != frameWorld) {
            capturedWorldRef = new WeakReference<>(frameWorld);
        }
        capturedViewportWidth = frameViewportWidth;
        capturedViewportHeight = frameViewportHeight;
        capturedPreVersion = preCaptureLatestVersion;
        capturedSequence = dispatchedSequence;
        hasCapturedPose = true;
        captureRequested = false;
        framesSinceLastCapture = 0;
    }

    /** Called at {@code OcclusionDepth.requestCapture()} HEAD. */
    public static void onCaptureRequested() {
        captureRequested = true;
    }

    /** Called at {@code OcclusionDepth.reset()} HEAD (world change / renderer reset). */
    public static void onReset() {
        hasCapturedPose = false;
        captureRequested = false;
        framesSinceLastCapture = 0;
        capturedPreVersion = 0L;
        capturedWorldRef = null;
        frameWorld = null;
        capturedViewportWidth = 0;
        capturedViewportHeight = 0;
        Arrays.fill(CAPTURED_MATRIX, 0.0f);
    }

    public static long capturesSkipped() {
        return capturesSkipped;
    }

    public static long capturesAllowed() {
        return capturesAllowed;
    }

    public static int framesSinceLastCapture() {
        return framesSinceLastCapture;
    }

    static void setConfiguredForTesting(Boolean value) {
        configuredOverrideForTesting = value;
    }

    static void resetForTesting() {
        configuredOverrideForTesting = null;
        Arrays.fill(FRAME_MATRIX, 0.0f);
        frameX = 0.0;
        frameY = 0.0;
        frameZ = 0.0;
        framePoseFinite = false;
        frameBatchEpoch = 0L;
        frameSpriteEpoch = 0L;
        frameCullEpoch = 0L;
        frameWorld = null;
        frameViewportWidth = 0;
        frameViewportHeight = 0;
        hasCapturedPose = false;
        Arrays.fill(CAPTURED_MATRIX, 0.0f);
        capturedX = 0.0;
        capturedY = 0.0;
        capturedZ = 0.0;
        capturedBatchEpoch = 0L;
        capturedSpriteEpoch = 0L;
        capturedCullEpoch = 0L;
        capturedWorldRef = null;
        capturedViewportWidth = 0;
        capturedViewportHeight = 0;
        capturedPreVersion = 0L;
        capturedSequence = 0L;
        captureRequested = false;
        framesSinceLastCapture = 0;
        capturesSkipped = 0L;
        capturesAllowed = 0L;
    }
}
