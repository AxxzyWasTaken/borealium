package org.aurora.borealium.telemetry;

import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.uma.UmaDetector;

import java.util.List;

/**
 * Zero-allocation F3 debug overlay formatter for Borealium telemetry.
 * Reuses internal buffers and refreshes formatted lines at most once every 250ms.
 */
public final class BorealiumF3Overlay {
    public static final BorealiumF3Overlay INSTANCE = new BorealiumF3Overlay();
    public static final long REFRESH_INTERVAL_NS = 250_000_000L;

    private final StringBuilder sb = new StringBuilder(192);
    private final String[] cachedLines = new String[3];
    private int cachedCount = 0;
    private long lastRefreshNs = Long.MIN_VALUE;
    private boolean lastEnabled = false;
    private boolean lastIris = false;
    private boolean lastNative = false;

    public BorealiumF3Overlay() {}

    public void appendLines(List<String> lines) {
        appendLines(lines, System.nanoTime(), BorealiumMetrics.INSTANCE, BorealiumServices.config());
    }

    public synchronized void appendLines(
            List<String> lines,
            long nowNs,
            BorealiumMetrics metrics,
            BorealiumConfigView cfg
    ) {
        if (lines == null || metrics == null || cfg == null || !cfg.f3TelemetryOverlay()) {
            return;
        }
        BorealiumTelemetryGate.noteF3OverlayRendered(nowNs);
        boolean enabled = cfg.enabled();
        boolean iris = metrics.irisShaderPackActive();
        boolean nativeOk = metrics.nativeLoaded();

        boolean stateChanged = cachedCount == 0
                || lastEnabled != enabled
                || lastIris != iris
                || lastNative != nativeOk;
        boolean intervalElapsed = lastRefreshNs == Long.MIN_VALUE
                || (nowNs - lastRefreshNs) >= REFRESH_INTERVAL_NS;

        if (stateChanged || intervalElapsed) {
            rebuildLines(metrics, enabled, iris, nativeOk);
            lastRefreshNs = nowNs;
            lastEnabled = enabled;
            lastIris = iris;
            lastNative = nativeOk;
        }

        for (int i = 0; i < cachedCount; i++) {
            lines.add(cachedLines[i]);
        }
    }

    public synchronized void invalidate() {
        cachedCount = 0;
        lastRefreshNs = Long.MIN_VALUE;
    }

    private void rebuildLines(BorealiumMetrics metrics, boolean enabled, boolean iris, boolean nativeOk) {
        if ("detecting".equalsIgnoreCase(metrics.activeGpuName())) {
            UmaDetector.refreshActiveGpuName();
        }
        sb.setLength(0);
        sb.append("[Borealium] ");
        if (!enabled) {
            sb.append("OFF");
        } else if (iris) {
            sb.append("YIELDED");
        } else {
            sb.append("ON");
        }

        sb.append(" | ");
        appendDeviceLabel(sb, metrics);
        sb.append(" | Native: ").append(nativeOk ? "OK" : "fallback");
        sb.append(" | Iris: ").append(iris ? "ON" : "off");
        cachedLines[0] = sb.toString();

        if (!enabled) {
            cachedLines[1] = "[Borealium] Disabled (use /borealium toggle or settings to enable)";
            cachedLines[2] = null;
            cachedCount = 2;
            return;
        }

        if (iris) {
            cachedLines[1] = "[Borealium] Shader/TBDR passes yielded to active Iris shader pack";
            cachedLines[2] = null;
            cachedCount = 2;
            return;
        }

        int drawn = metrics.sectionsDrawn.get();
        int submitted = metrics.sectionsSubmitted.get();
        int frustumCulled = metrics.sectionsFrustumCulled.get();
        int hizCulled = metrics.sectionsHiZCulled.get();
        int drawsBefore = metrics.indirectDrawsBefore.get();
        int drawsAfter = metrics.indirectDrawsAfter.get();
        long drawDeltaPct = percentDelta(drawsAfter, drawsBefore);

        sb.setLength(0);
        sb.append("[Borealium] Sections: ")
                .append(drawn).append('/').append(submitted)
                .append(" (Frustum:-").append(frustumCulled)
                .append(" HiZ:-").append(hizCulled)
                .append(") | Draws: ")
                .append(drawsAfter).append('/').append(drawsBefore)
                .append(" (");
        appendSignedPercent(sb, drawDeltaPct);
        sb.append(')');
        cachedLines[1] = sb.toString();

        long quadsBefore = metrics.quadsBefore.get();
        long quadsAfter = metrics.quadsAfter.get();
        long quadDeltaPct = percentDelta(quadsAfter, quadsBefore);
        long merged = metrics.quadsMerged.get();
        long degen = metrics.quadsDegenerateCulled.get();
        long umaSavedMb = Math.max(0L, metrics.stagingBytesSaved.get()) / (1024L * 1024L);
        long cullTimeNs = Math.max(0L, metrics.lastCullTimeNs.get());

        sb.setLength(0);
        sb.append("[Borealium] Quads: ");
        appendSignedPercent(sb, quadDeltaPct);
        sb.append(" (merged ").append(merged)
                .append(", degen ").append(degen)
                .append(") | UMA saved: ").append(umaSavedMb)
                .append(" MB | Cull: ");
        appendMillis2(sb, cullTimeNs);
        sb.append(" ms");
        cachedLines[2] = sb.toString();
        cachedCount = 3;
    }

    private static void appendDeviceLabel(StringBuilder out, BorealiumMetrics metrics) {
        String soc = metrics.activeSocName();
        String gpu = metrics.activeGpuName();
        String label;
        if (soc != null && !soc.isBlank() && !"unknown".equalsIgnoreCase(soc)) {
            label = soc;
        } else if (gpu != null && !gpu.isBlank() && !"detecting".equalsIgnoreCase(gpu)) {
            label = gpu;
        } else {
            label = "Host CPU";
        }
        out.append(label);
        int p = metrics.pCoreCount();
        int e = metrics.eCoreCount();
        if (p > 0 || e > 0) {
            out.append(" (").append(p).append("P+").append(e).append("E)");
        }
    }

    private static long percentDelta(long after, long before) {
        if (before <= 0L) {
            return 0L;
        }
        return Math.round(((after - before) * 100.0) / before);
    }

    private static void appendSignedPercent(StringBuilder out, long pct) {
        if (pct > 0L) {
            out.append('+').append(pct).append('%');
        } else {
            out.append(pct).append('%');
        }
    }

    private static void appendMillis2(StringBuilder out, long ns) {
        long hundredths = Math.round(ns / 10_000.0);
        long whole = hundredths / 100L;
        long frac = hundredths % 100L;
        out.append(whole).append('.');
        if (frac < 10L) {
            out.append('0');
        }
        out.append(frac);
    }
}
