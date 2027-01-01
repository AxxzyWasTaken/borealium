package org.aurora.borealium.renderopt;

import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;

/**
 * Render-thread single-entry cache for Sodium's immutable {@link CameraTransform}.
 *
 * <p>In MC 26.3 + Sodium 0.9.4, {@code RenderSectionManager.prepareChunkRendering()} and each
 * {@code SodiumWorldRenderer.renderLayer()} call (SOLID, CUTOUT, plus up to 3 OIT TRANSLUCENT
 * stages) construct identical {@code new CameraTransform(x, y, z)} instances with the exact
 * same coordinates every frame. Since all 9 fields of {@link CameraTransform} are
 * {@code public final}, reusing the cached instance on exact IEEE-754 bit match eliminates
 * 5-6 allocations per frame while remaining 100% bit-identical (including {@code -0.0} and
 * {@code NaN}).</p>
 */
public final class CameraTransformCache {
    private static final ThreadLocal<CameraTransformCache> LOCAL =
            ThreadLocal.withInitial(CameraTransformCache::new);

    private CameraTransform cached;
    private long lastXBits;
    private long lastYBits;
    private long lastZBits;

    public static CameraTransform getOrCreate(double x, double y, double z) {
        if (!RenderOptConfig.isEnabled()) {
            return new CameraTransform(x, y, z);
        }
        return LOCAL.get().resolve(x, y, z);
    }

    public CameraTransform resolve(double x, double y, double z) {
        long xBits = Double.doubleToRawLongBits(x);
        long yBits = Double.doubleToRawLongBits(y);
        long zBits = Double.doubleToRawLongBits(z);
        CameraTransform current = this.cached;
        if (current != null
                && xBits == this.lastXBits
                && yBits == this.lastYBits
                && zBits == this.lastZBits) {
            return current;
        }
        CameraTransform created = new CameraTransform(x, y, z);
        this.cached = created;
        this.lastXBits = xBits;
        this.lastYBits = yBits;
        this.lastZBits = zBits;
        return created;
    }

    public void clear() {
        this.cached = null;
        this.lastXBits = 0L;
        this.lastYBits = 0L;
        this.lastZBits = 0L;
    }
}
