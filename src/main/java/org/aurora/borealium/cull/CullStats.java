package org.aurora.borealium.cull;

/**
 * Reusable per-pass culling statistics holder (mirrors {@code BorealiumCullStats} in C).
 */
public final class CullStats {
    public int submitted;
    public int frustumCulled;
    public int fogCulled;
    public int hizCulled;
    public int visible;

    public void reset() {
        submitted = 0;
        frustumCulled = 0;
        fogCulled = 0;
        hizCulled = 0;
        visible = 0;
    }

    public int totalGeometricCulled() {
        return frustumCulled + fogCulled;
    }
}
