package org.aurora.borealium.entities;

import net.minecraft.util.Mth;
import org.aurora.borealium.api.BorealiumServices;
import org.joml.Quaternionf;
import org.joml.Vector3fc;

/**
 * Eliminates per-burning-entity {@code new Quaternionf()} and trig overhead inside
 * {@code EntityRenderDispatcher.submit} by caching the Y-axis camera flame rotation per distinct
 * camera orientation.
 *
 * <p><strong>Aliasing Safety:</strong> {@code SubmitNodeCollection.submitFlame} retains the
 * {@link Quaternionf} reference until {@code FlameFeatureRenderer} reads it (read-only via
 * {@code Pose.rotate(Quaternionfc)}). Therefore a previously published {@link Quaternionf} is
 * NEVER mutated; a fresh instance is allocated only when {@code cameraOrientation} changes
 * (typically once per frame rather than once per burning entity).</p>
 */
public final class FlameRotationCache {
    private static final ThreadLocal<CacheState> STATE = ThreadLocal.withInitial(CacheState::new);

    private FlameRotationCache() {}

    public static boolean isEnabled() {
        return (BorealiumServices.featureBits & BorealiumServices.BIT_ENTITY_PARTICLE_OPT) != 0;
    }

    /**
     * Returns a reusable scratch destination for the redirected {@code new Quaternionf()} call
     * when enabled, or a fresh {@link Quaternionf} when disabled.
     */
    public static Quaternionf scratchOrNew() {
        if (!isEnabled()) {
            return new Quaternionf();
        }
        return STATE.get().dummyDest;
    }

    /**
     * Returns an immutable-after-publish {@link Quaternionf} equal to
     * {@code Mth.rotationAroundAxis(axis, cameraOrientation, new Quaternionf())}.
     */
    public static Quaternionf rotationAroundAxisCached(
            Vector3fc axis,
            Quaternionf cameraOrientation,
            Quaternionf dest
    ) {
        CacheState state = STATE.get();
        if (!isEnabled() || axis != Mth.Y_AXIS || cameraOrientation == null) {
            Quaternionf safeDest = (dest == null || dest == state.dummyDest) ? new Quaternionf() : dest;
            return Mth.rotationAroundAxis(axis, cameraOrientation, safeDest);
        }
        int qx = Float.floatToRawIntBits(cameraOrientation.x);
        int qy = Float.floatToRawIntBits(cameraOrientation.y);
        int qz = Float.floatToRawIntBits(cameraOrientation.z);
        int qw = Float.floatToRawIntBits(cameraOrientation.w);
        if (state.cached != null
                && state.lastQx == qx
                && state.lastQy == qy
                && state.lastQz == qz
                && state.lastQw == qw) {
            return state.cached;
        }
        Quaternionf fresh = Mth.rotationAroundAxis(axis, cameraOrientation, new Quaternionf());
        state.lastQx = qx;
        state.lastQy = qy;
        state.lastQz = qz;
        state.lastQw = qw;
        state.cached = fresh;
        return fresh;
    }

    private static final class CacheState {
        final Quaternionf dummyDest = new Quaternionf();
        int lastQx;
        int lastQy;
        int lastQz;
        int lastQw;
        Quaternionf cached;
    }
}
