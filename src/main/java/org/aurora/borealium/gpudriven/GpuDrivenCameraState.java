package org.aurora.borealium.gpudriven;

import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/**
 * Per-frame camera, frustum, and two-phase Hi-Z continuity tracker for the zero-readback
 * GPU-driven compute culler.
 *
 * <p>Serializes the exact 320-byte (80-int) {@code CameraCullParams} UBO carrying BOTH
 * {@code prevViewProj} (for Phase 1 previous-frame Hi-Z) AND {@code currViewProj} (for Phase 2
 * current-frame opaque-only Hi-Z), and detects every discontinuity that would make previous-frame
 * depth unsafe (first frame, teleport > 8 blocks, fast spin > 22 deg with 360-deg wrap, viewport
 * resize, FOV jump > 15%, depth convention flip, or non-finite values).</p>
 */
public final class GpuDrivenCameraState {
    /** Teleport / sudden camera jump threshold squared (8.0^2 = 64 blocks^2). */
    public static final double TELEPORT_DIST_SQ = 64.0;
    /** Fast rotation velocity threshold in degrees per frame. */
    public static final float FAST_SPIN_DEG = 22.0f;
    /** Relative projection scale jump threshold (spyglass zoom / dynamic FOV burst). */
    public static final float FOV_JUMP_RATIO = 0.15f;

    // Current frame camera & matrices
    private final Matrix4f currProjection = new Matrix4f();
    private final Matrix4f currModelView = new Matrix4f();
    private final Matrix4f currViewProj = new Matrix4f();
    private final float[] currViewProjArr = new float[16];
    private final float[] currFrustumPlanes = new float[24];

    private double currX, currY, currZ;
    private int currCamIntX, currCamIntY, currCamIntZ;
    private float currCamFracX, currCamFracY, currCamFracZ;
    private float currYaw, currPitch;
    private boolean currYawPitchValid;
    private boolean currReverseZ;
    private float currNearPlane = GpuDrivenCullMath.DEFAULT_NEAR_PLANE;
    private boolean currMatricesValid;
    private boolean currCaptureFrustum;

    // Previous committed frame state (updated ONLY after mid-frame opaque Hi-Z pyramid is built)
    private final Matrix4f prevViewProj = new Matrix4f();
    private final float[] prevViewProjArr = new float[16];
    private double prevX, prevY, prevZ;
    private int prevCamIntX, prevCamIntY, prevCamIntZ;
    private float prevCamFracX, prevCamFracY, prevCamFracZ;
    private float prevYaw, prevPitch;
    private float prevM00, prevM11;
    private int prevViewportW, prevViewportH;
    private boolean prevReverseZ;
    private boolean hasPrevFrame;

    // Last evaluation diagnostics
    private boolean lastHizValid;

    public void invalidateHistory() {
        hasPrevFrame = false;
        lastHizValid = false;
        prevViewportW = 0;
        prevViewportH = 0;
    }

    public void invalidateCurrentFrame() {
        currMatricesValid = false;
        currCaptureFrustum = false;
    }

    public void onSetupTerrain(float yaw, float pitch, boolean captureFrustum) {
        this.currYaw = yaw;
        this.currPitch = pitch;
        this.currYawPitchValid = Float.isFinite(yaw) && Float.isFinite(pitch);
        this.currCaptureFrustum = captureFrustum;
    }

    public boolean onPrepareChunkRendering(
            Matrix4fc projection,
            Matrix4fc modelView,
            double x,
            double y,
            double z
    ) {
        if (projection == null || modelView == null
                || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
            currMatricesValid = false;
            return false;
        }
        currProjection.set(projection);
        currModelView.set(modelView);
        currViewProj.set(projection).mul(modelView);
        if (!isMatrixFinite(currViewProj)) {
            currMatricesValid = false;
            return false;
        }

        currX = x;
        currY = y;
        currZ = z;
        currCamIntX = (int) x;
        currCamIntY = (int) y;
        currCamIntZ = (int) z;
        currCamFracX = (float) (x - currCamIntX);
        currCamFracY = (float) (y - currCamIntY);
        currCamFracZ = (float) (z - currCamIntZ);

        currReverseZ = GpuDrivenCullMath.isReverseZ(currProjection);
        currNearPlane = GpuDrivenCullMath.extractNearPlane(currProjection, currReverseZ);
        GpuDrivenCullMath.extractFrustumPlanes(currViewProj, currFrustumPlanes);
        currMatricesValid = true;
        return true;
    }

    public boolean isCurrentFrameReady() {
        return currMatricesValid && !currCaptureFrustum;
    }

    public boolean matchesCameraTransform(int intX, int intY, int intZ, float fracX, float fracY, float fracZ) {
        if (!currMatricesValid) {
            return false;
        }
        return intX == currCamIntX
                && intY == currCamIntY
                && intZ == currCamIntZ
                && Math.abs(fracX - currCamFracX) < 1e-4f
                && Math.abs(fracY - currCamFracY) < 1e-4f
                && Math.abs(fracZ - currCamFracZ) < 1e-4f;
    }

    public boolean isCurrentReverseZ() {
        return currReverseZ;
    }

    public float[] currentFrustumPlanes24() {
        return currFrustumPlanes;
    }

    public boolean wasLastHiZValid() {
        return lastHizValid;
    }

    public boolean hasPreviousFrame() {
        return hasPrevFrame;
    }

    public boolean isPrevHiZValidForFrame(boolean hizReady, int hizW, int hizH, int hizMips) {
        if (!currMatricesValid || !hasPrevFrame || !hizReady || hizW <= 0 || hizH <= 0 || hizMips <= 0) {
            return false;
        }
        if (hizW != prevViewportW || hizH != prevViewportH) {
            return false;
        }
        if (currReverseZ != prevReverseZ) {
            return false;
        }

        double dx = currX - prevX;
        double dy = currY - prevY;
        double dz = currZ - prevZ;
        if (dx * dx + dy * dy + dz * dz > TELEPORT_DIST_SQ) {
            return false;
        }

        if (currYawPitchValid) {
            if (wrapDegreesDiff(currYaw, prevYaw) > FAST_SPIN_DEG
                    || Math.abs(currPitch - prevPitch) > FAST_SPIN_DEG) {
                return false;
            }
        }

        float currM00 = currProjection.m00();
        float currM11 = currProjection.m11();
        if (Math.abs(currM00 - prevM00) > FOV_JUMP_RATIO * Math.max(Math.abs(prevM00), 1e-4f)
                || Math.abs(currM11 - prevM11) > FOV_JUMP_RATIO * Math.max(Math.abs(prevM11), 1e-4f)) {
            return false;
        }

        return true;
    }

    /**
     * Serializes the exact 320-byte ({@code 80}-int) {@code CameraCullParams} UBO matching
     * {@code native/shaders/gpu_driven_cull.comp} and {@code BorealiumGpuDrivenCameraUbo}.
     */
    public boolean fillCameraUbo(
            int[] outWords80,
            boolean useBlockFaceCulling,
            boolean hizReady,
            int hizW,
            int hizH,
            int hizMips,
            int sectionHighWater,
            int maxTotalDraws
    ) {
        if (outWords80 == null || outWords80.length < GpuDrivenCullMath.CAMERA_UBO_WORDS || !currMatricesValid) {
            return false;
        }

        boolean hizValid = isPrevHiZValidForFrame(hizReady, hizW, hizH, hizMips);
        lastHizValid = hizValid;

        // [0..23]: frustumPlanes[6][4]
        for (int i = 0; i < 24; i++) {
            outWords80[i] = Float.floatToRawIntBits(currFrustumPlanes[i]);
        }

        // [24..39]: prevViewProj (column-major 16 floats)
        if (hizValid) {
            prevViewProj.get(prevViewProjArr);
        } else {
            currViewProj.get(prevViewProjArr);
        }
        for (int i = 0; i < 16; i++) {
            outWords80[24 + i] = Float.floatToRawIntBits(prevViewProjArr[i]);
        }

        // [40..55]: currViewProj (column-major 16 floats)
        currViewProj.get(currViewProjArr);
        for (int i = 0; i < 16; i++) {
            outWords80[40 + i] = Float.floatToRawIntBits(currViewProjArr[i]);
        }

        // [56..59]: camBlockInt (xyz = currCamInt, w = useBlockFaceCulling)
        outWords80[56] = currCamIntX;
        outWords80[57] = currCamIntY;
        outWords80[58] = currCamIntZ;
        outWords80[59] = useBlockFaceCulling ? 1 : 0;

        // [60..63]: camBlockFrac (xyz = currCamFrac, w = frustumAabbMargin)
        outWords80[60] = Float.floatToRawIntBits(currCamFracX);
        outWords80[61] = Float.floatToRawIntBits(currCamFracY);
        outWords80[62] = Float.floatToRawIntBits(currCamFracZ);
        outWords80[63] = Float.floatToRawIntBits(GpuDrivenCullMath.DEFAULT_FRUSTUM_AABB_MARGIN);

        // [64..67]: prevCamBlockInt (xyz = prevCamInt, w = hizValid)
        outWords80[64] = hizValid ? prevCamIntX : currCamIntX;
        outWords80[65] = hizValid ? prevCamIntY : currCamIntY;
        outWords80[66] = hizValid ? prevCamIntZ : currCamIntZ;
        outWords80[67] = hizValid ? 1 : 0;

        // [68..71]: prevCamBlockFrac (xyz = prevCamFrac, w = hizExpandMargin)
        outWords80[68] = Float.floatToRawIntBits(hizValid ? prevCamFracX : currCamFracX);
        outWords80[69] = Float.floatToRawIntBits(hizValid ? prevCamFracY : currCamFracY);
        outWords80[70] = Float.floatToRawIntBits(hizValid ? prevCamFracZ : currCamFracZ);
        outWords80[71] = Float.floatToRawIntBits(GpuDrivenCullMath.DEFAULT_HIZ_EXPAND_MARGIN);

        // [72..75]: hizParams (width, height, mipCount, reverseZ)
        outWords80[72] = hizValid ? hizW : 0;
        outWords80[73] = hizValid ? hizH : 0;
        outWords80[74] = hizValid ? hizMips : 0;
        outWords80[75] = currReverseZ ? 1 : 0;

        // [76..79]: cullParams (sectionHighWater, maxTotalDraws, depthBiasBits, nearPlaneBits)
        outWords80[76] = sectionHighWater;
        outWords80[77] = maxTotalDraws;
        outWords80[78] = Float.floatToRawIntBits(GpuDrivenCullMath.DEFAULT_DEPTH_BIAS);
        outWords80[79] = Float.floatToRawIntBits(currNearPlane);

        return true;
    }

    /**
     * Commits the current frame's matrices & viewport dimensions as the previous-frame snapshot
     * immediately after the mid-frame opaque-only Hi-Z pyramid pass has been recorded.
     */
    public void commitFrameAsPrevious(int viewportWidth, int viewportHeight) {
        if (!currMatricesValid || viewportWidth <= 0 || viewportHeight <= 0) {
            invalidateHistory();
            return;
        }
        prevViewProj.set(currViewProj);
        prevX = currX;
        prevY = currY;
        prevZ = currZ;
        prevCamIntX = currCamIntX;
        prevCamIntY = currCamIntY;
        prevCamIntZ = currCamIntZ;
        prevCamFracX = currCamFracX;
        prevCamFracY = currCamFracY;
        prevCamFracZ = currCamFracZ;
        prevYaw = currYaw;
        prevPitch = currPitch;
        prevM00 = currProjection.m00();
        prevM11 = currProjection.m11();
        prevViewportW = viewportWidth;
        prevViewportH = viewportHeight;
        prevReverseZ = currReverseZ;
        hasPrevFrame = true;
    }

    public boolean isRegionPotentiallyVisible(int originX, int originY, int originZ) {
        if (!currMatricesValid) {
            return true;
        }
        float ox = (float) (originX - currCamIntX) - currCamFracX;
        float oy = (float) (originY - currCamIntY) - currCamFracY;
        float oz = (float) (originZ - currCamIntZ) - currCamFracZ;
        final float pad = 20.0f;
        return GpuDrivenCullMath.testFrustumAabb(
                currFrustumPlanes,
                ox - pad, oy - pad, oz - pad,
                ox + 128.0f + pad, oy + 64.0f + pad, oz + 128.0f + pad
        );
    }

    public float regionCenterDistSq(int originX, int originY, int originZ) {
        float cx = (float) (originX + 64 - currCamIntX) - currCamFracX;
        float cy = (float) (originY + 32 - currCamIntY) - currCamFracY;
        float cz = (float) (originZ + 64 - currCamIntZ) - currCamFracZ;
        return cx * cx + cy * cy + cz * cz;
    }

    public static float wrapDegreesDiff(float a, float b) {
        float d = (a - b) % 360.0f;
        if (d > 180.0f) d -= 360.0f;
        if (d < -180.0f) d += 360.0f;
        return Math.abs(d);
    }

    private static boolean isMatrixFinite(Matrix4fc m) {
        return Float.isFinite(m.m00()) && Float.isFinite(m.m01()) && Float.isFinite(m.m02()) && Float.isFinite(m.m03())
                && Float.isFinite(m.m10()) && Float.isFinite(m.m11()) && Float.isFinite(m.m12()) && Float.isFinite(m.m13())
                && Float.isFinite(m.m20()) && Float.isFinite(m.m21()) && Float.isFinite(m.m22()) && Float.isFinite(m.m23())
                && Float.isFinite(m.m30()) && Float.isFinite(m.m31()) && Float.isFinite(m.m32()) && Float.isFinite(m.m33());
    }
}
