package org.aurora.borealium.world;

import org.aurora.borealium.compat.ModCompatMatrix;

/**
 * Runtime coordination helper for micro-tax optimizations whose {@code cpuopt.*} mixins stand down
 * as a group under {@code blindspot}, even though Blindspot 0.6.0 does not touch
 * {@code Lightmap}, {@code DebugRenderer}, or {@code ToastManager}.
 *
 * <p>Returns {@code true} strictly when {@code blindspot} is present and {@code badoptimizations}
 * is absent, guaranteeing zero double-hooking when standalone and full stand-down under
 * {@code badoptimizations}.</p>
 */
public final class BlindspotMicroTaxBridge {
    private BlindspotMicroTaxBridge() {}

    public static boolean isActive() {
        return ModCompatMatrix.hasBlindspot() && !ModCompatMatrix.hasBadOptimizations();
    }
}
