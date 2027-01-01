package org.aurora.borealium.world;

import org.aurora.borealium.api.BorealiumServices;

/**
 * Animated-sprite section visibility filter for Sodium's {@code RenderSectionManager.tickVisibleRenders()}.
 *
 * <p>Skips marking animated atlas sprites active for terrain sections that are currently outside
 * the camera frustum (e.g. lingering temporal-coherence entries behind the camera) or strictly
 * beyond opaque fog {@code cullDistance}. Because any visible section containing the same sprite
 * still marks that sprite active through Sodium's {@code SpriteUtil}, only sprites residing
 * <em>solely</em> in hidden or fog-culled sections pause their animation ticks and uploads.
 */
public final class AnimatedSpriteFilter {

    /** Conservative near-camera safety distance so blocks straddling the near plane never pause. */
    public static final double NEAR_GRACE_DISTANCE = 24.0;
    public static final double NEAR_GRACE_DISTANCE_SQ = NEAR_GRACE_DISTANCE * NEAR_GRACE_DISTANCE;

    /** Bounding radius from a 16x16x16 section's center to its farthest corner: 8 * sqrt(3) ≈ 13.856. */
    public static final float SECTION_BOUNDING_RADIUS = 14.0f;

    /** Minimum fog alpha considered opaque enough to fully obscure terrain past cullDistance. */
    public static final float OPAQUE_FOG_ALPHA = 0.99f;

    private AnimatedSpriteFilter() {}

    /**
     * Computes section center coordinates from {@code RenderRegion} origin and packed
     * {@code LocalSectionIndex} ({@code ((x & 7) << 5) | ((z & 7) << 2) | (y & 3)}).
     */
    public static int sectionCenterX(int regionOriginX, int localSectionIndex) {
        int lx = (localSectionIndex >> 5) & 7;
        return regionOriginX + (lx << 4) + 8;
    }

    public static int sectionCenterY(int regionOriginY, int localSectionIndex) {
        int ly = localSectionIndex & 3;
        return regionOriginY + (ly << 4) + 8;
    }

    public static int sectionCenterZ(int regionOriginZ, int localSectionIndex) {
        int lz = (localSectionIndex >> 2) & 7;
        return regionOriginZ + (lz << 4) + 8;
    }

    /**
     * Pure section visibility decision used both by {@code RenderSectionManagerMixin} and tests.
     *
     * @param camX camera world X
     * @param camY camera world Y
     * @param camZ camera world Z
     * @param fogAlpha active Sodium {@code FogParameters.alpha()}
     * @param fogCullDistance active Sodium {@code FogParameters.cullDistance()}
     * @param frustumVisible result of {@code viewport.isBoxVisible(cx, cy, cz)} (or {@code true} if no viewport)
     * @param cx section center block X
     * @param cy section center block Y
     * @param cz section center block Z
     * @return {@code true} if animated sprites in this section should be marked active this tick
     */
    public static boolean shouldMarkSectionSprites(
            double camX,
            double camY,
            double camZ,
            float fogAlpha,
            float fogCullDistance,
            boolean frustumVisible,
            int cx,
            int cy,
            int cz) {
        if (!BorealiumServices.isActive() || !BorealiumServices.config().entityParticleOpt()) {
            return true;
        }

        double dx = (cx + 0.5) - camX;
        double dy = (cy + 0.5) - camY;
        double dz = (cz + 0.5) - camZ;
        double distSq = dx * dx + dy * dy + dz * dz;

        return shouldMarkSectionSpritesFast(distSq, fogAlpha, fogCullDistance, frustumVisible);
    }

    /**
     * Hot-path decision taking precomputed squared distance to avoid redundant math and config lookups.
     */
    public static boolean shouldMarkSectionSpritesFast(
            double distSq,
            float fogAlpha,
            float fogCullDistance,
            boolean frustumVisible) {
        if (distSq <= NEAR_GRACE_DISTANCE_SQ) {
            return true;
        }

        if (!frustumVisible) {
            return false;
        }

        if (fogAlpha >= OPAQUE_FOG_ALPHA && fogCullDistance > 0.0f) {
            double effectiveLimit = fogCullDistance + SECTION_BOUNDING_RADIUS;
            if (distSq > effectiveLimit * effectiveLimit) {
                return false;
            }
        }

        return true;
    }
}
