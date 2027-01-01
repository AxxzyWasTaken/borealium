package org.aurora.borealium.telemetry;

import org.aurora.borealium.api.BorealiumMetrics;

/**
 * Zero-overhead telemetry activation gate for Borealium hot paths.
 *
 * <p>Exposes a single volatile boolean {@link #TELEMETRY_ACTIVE} that remains {@code false}
 * whenever the F3 Borealium HUD is closed, no benchmark is running, no status grace window is
 * open, and profiling is disabled. Every hot-path timer and metric write short-circuits on that
 * single volatile load before any {@link System#nanoTime()} call or {@code Atomic*} {@code stlr}/
 * {@code ldaddal} barrier.</p>
 *
 * <p>Integration wiring hooks:
 * <ul>
 *   <li>{@code BorealiumServices.onFrameStart()} / {@code MinecraftMixin}: call
 *       {@link #onFrameStart()} at frame head so per-frame counters reset cleanly ONLY when
 *       telemetry is active.</li>
 *   <li>{@code BorealiumKeybinds.onEndClientTick}: optionally call
 *       {@link #setF3OverlayVisible(boolean, boolean)} at 20 Hz (in addition to the built-in
 *       automatic TTL armed by {@link BorealiumF3Overlay#appendLines}).</li>
 *   <li>{@code BorealiumServices}: optionally register
 *       {@link #setStateChangeListener(Runnable)} to mirror {@link #TELEMETRY_ACTIVE} into a
 *       {@code BIT_TELEMETRY_ACTIVE} bit in {@code BorealiumServices.featureBits}.</li>
 * </ul>
 */
public final class BorealiumTelemetryGate {
    /** Default TTL keeping telemetry active briefly after F3 overlay renders a frame. */
    public static final long DEFAULT_F3_TTL_NS = 500_000_000L;
    /** Default frame-count TTL fallback when callers invoke no-arg {@link #onFrameStart()}. */
    public static final int DEFAULT_F3_TTL_FRAMES = 4;
    /** Default grace window after {@code /borealium status} so follow-up queries see fresh stats. */
    public static final long DEFAULT_STATUS_GRACE_NS = 2_000_000_000L;

    private static final boolean ALWAYS_ON_PROP =
            Boolean.getBoolean("borealium.telemetry.alwaysOn")
                    || Boolean.getBoolean("borealium.profiling");

    /**
     * Single-load fast-path gate tested by all hot render/meshing/telemetry paths.
     * {@code false} during normal gameplay when F3 HUD is closed, no benchmark is running,
     * and profiling is disabled.
     */
    public static volatile boolean TELEMETRY_ACTIVE = ALWAYS_ON_PROP;

    private static volatile boolean f3ExplicitVisible = false;
    private static volatile boolean f3TtlActive = false;
    private static volatile long f3TtlDeadlineNs = 0L;
    private static volatile int f3TtlFramesRemaining = 0;

    private static volatile boolean benchmarkActive = false;
    private static volatile boolean profilingEnabled = ALWAYS_ON_PROP;

    private static volatile boolean statusGraceActive = false;
    private static volatile long statusGraceDeadlineNs = 0L;

    private static volatile Runnable stateChangeListener = null;

    private BorealiumTelemetryGate() {}

    /**
     * Fast-path check (inlines to a single volatile load of {@link #TELEMETRY_ACTIVE}).
     */
    public static boolean isRecordingEnabled() {
        return TELEMETRY_ACTIVE;
    }

    public static boolean isF3OverlayActive() {
        return f3ExplicitVisible || f3TtlActive;
    }

    public static boolean isBenchmarkActive() {
        return benchmarkActive;
    }

    public static boolean isProfilingEnabled() {
        return profilingEnabled;
    }

    public static boolean isStatusGraceActive() {
        return statusGraceActive;
    }

    /**
     * Registers an optional callback invoked ONLY when {@link #TELEMETRY_ACTIVE} flips
     * between {@code false} and {@code true} (e.g. {@code BorealiumServices::refreshFeatureBits}).
     */
    public static void setStateChangeListener(Runnable listener) {
        stateChangeListener = listener;
    }

    /**
     * Updates explicit F3 overlay visibility (e.g. polled at 20 Hz from client tick).
     */
    public static void setF3OverlayVisible(boolean visible) {
        if (f3ExplicitVisible != visible) {
            f3ExplicitVisible = visible;
            if (!visible) {
                f3TtlActive = false;
                f3TtlFramesRemaining = 0;
                f3TtlDeadlineNs = 0L;
            }
            recompute();
        }
    }

    /**
     * Updates explicit F3 overlay visibility gated by {@code config.f3TelemetryOverlay()}.
     */
    public static void setF3OverlayVisible(boolean f3Open, boolean f3OverlayConfigEnabled) {
        setF3OverlayVisible(f3Open && f3OverlayConfigEnabled);
    }

    /**
     * Called automatically by {@link BorealiumF3Overlay#appendLines} whenever the F3 Borealium HUD
     * actually renders, arming a short TTL so telemetry stays active while F3 is open and
     * automatically drops back to zero overhead once F3 closes.
     */
    public static void noteF3OverlayRendered(long nowNs) {
        f3TtlDeadlineNs = nowNs + DEFAULT_F3_TTL_NS;
        f3TtlFramesRemaining = DEFAULT_F3_TTL_FRAMES;
        if (!f3TtlActive) {
            f3TtlActive = true;
            recompute();
        }
    }

    /**
     * Toggles benchmark-driven recording (managed automatically by {@code BorealiumBenchmark}).
     */
    public static void setBenchmarkActive(boolean active) {
        if (benchmarkActive != active) {
            benchmarkActive = active;
            recompute();
        }
    }

    /**
     * Toggles explicit profiling mode (e.g. debug/dev profiling without F3 open).
     */
    public static void setProfilingEnabled(boolean enabled) {
        if (profilingEnabled != enabled) {
            profilingEnabled = enabled;
            recompute();
        }
    }

    /**
     * Arms a short grace window after {@code /borealium status} so live counters populate
     * without leaving telemetry permanently enabled.
     */
    public static void armStatusGraceWindow() {
        armStatusGraceWindow(System.nanoTime(), DEFAULT_STATUS_GRACE_NS);
    }

    public static void armStatusGraceWindow(long nowNs) {
        armStatusGraceWindow(nowNs, DEFAULT_STATUS_GRACE_NS);
    }

    public static void armStatusGraceWindow(long nowNs, long durationNs) {
        long clamped = Math.max(0L, durationNs);
        if (clamped == 0L) {
            if (statusGraceActive) {
                statusGraceActive = false;
                statusGraceDeadlineNs = 0L;
                recompute();
            }
            return;
        }
        statusGraceDeadlineNs = nowNs + clamped;
        if (!statusGraceActive) {
            statusGraceActive = true;
            recompute();
        }
    }

    /**
     * Per-frame hook wired from {@code BorealiumServices.onFrameStart()} / {@code MinecraftMixin}.
     *
     * <p>When {@link #TELEMETRY_ACTIVE} is {@code false}, returns immediately in a single volatile
     * load with zero {@link System#nanoTime()} calls and zero metric counter writes. When active,
     * expires any elapsed TTL windows and calls {@link BorealiumMetrics#beginFrame()} so per-frame
     * counters reset cleanly every frame.</p>
     */
    public static void onFrameStart() {
        if (!TELEMETRY_ACTIVE) {
            return;
        }
        onFrameStartSlow(BorealiumMetrics.INSTANCE, -1L);
    }

    /**
     * Deterministic clock overload for tests and callers that already have {@code nowNs}.
     */
    public static void onFrameStart(long nowNs) {
        if (!TELEMETRY_ACTIVE) {
            return;
        }
        onFrameStartSlow(BorealiumMetrics.INSTANCE, nowNs);
    }

    /**
     * Explicit {@link BorealiumMetrics} overload for unit tests and direct delegation.
     */
    public static void onFrameStart(BorealiumMetrics metrics, long nowNs) {
        if (!TELEMETRY_ACTIVE) {
            return;
        }
        onFrameStartSlow(metrics != null ? metrics : BorealiumMetrics.INSTANCE, nowNs);
    }

    private static void onFrameStartSlow(BorealiumMetrics metrics, long nowNs) {
        boolean needRecompute = false;

        if (f3TtlActive) {
            if (nowNs >= 0L) {
                if ((nowNs - f3TtlDeadlineNs) >= 0L) {
                    f3TtlActive = false;
                    f3TtlFramesRemaining = 0;
                    needRecompute = true;
                }
            } else {
                int rem = f3TtlFramesRemaining - 1;
                f3TtlFramesRemaining = rem;
                if (rem <= 0) {
                    f3TtlActive = false;
                    needRecompute = true;
                }
            }
        }

        if (statusGraceActive) {
            long ts = (nowNs >= 0L) ? nowNs : System.nanoTime();
            if ((ts - statusGraceDeadlineNs) >= 0L) {
                statusGraceActive = false;
                needRecompute = true;
            }
        }

        if (needRecompute) {
            recompute();
            if (!TELEMETRY_ACTIVE) {
                return;
            }
        }

        metrics.beginFrame();
    }

    /**
     * Resets per-frame counters on {@code metrics} ONLY if {@link #TELEMETRY_ACTIVE} is set.
     *
     * @return {@code true} if {@link BorealiumMetrics#beginFrame()} was executed
     */
    public static boolean beginFrameIfActive(BorealiumMetrics metrics) {
        if (!TELEMETRY_ACTIVE) {
            return false;
        }
        (metrics != null ? metrics : BorealiumMetrics.INSTANCE).beginFrame();
        return true;
    }

    // ---- Zero-overhead short-circuiting BorealiumMetrics helpers ----

    /**
     * Returns {@link System#nanoTime()} ONLY when telemetry is active; otherwise {@code 0L} with
     * zero clock syscall / vDSO overhead.
     */
    public static long nanoTimeIfActive() {
        return TELEMETRY_ACTIVE ? System.nanoTime() : 0L;
    }

    public static void recordCullTimeFrom(long startNs) {
        if (!TELEMETRY_ACTIVE || startNs == 0L) {
            return;
        }
        BorealiumMetrics.INSTANCE.lastCullTimeNs.set(Math.max(0L, System.nanoTime() - startNs));
    }

    public static void recordHiZTimeFrom(long startNs) {
        if (!TELEMETRY_ACTIVE || startNs == 0L) {
            return;
        }
        BorealiumMetrics.INSTANCE.lastHiZTimeNs.set(Math.max(0L, System.nanoTime() - startNs));
    }

    public static void recordDrawPrepTimeFrom(long startNs) {
        if (!TELEMETRY_ACTIVE || startNs == 0L) {
            return;
        }
        BorealiumMetrics.INSTANCE.lastDrawPrepTimeNs.set(Math.max(0L, System.nanoTime() - startNs));
    }

    public static void recordEntityOptTimeFrom(long startNs) {
        if (!TELEMETRY_ACTIVE || startNs == 0L) {
            return;
        }
        BorealiumMetrics.INSTANCE.lastEntityOptTimeNs.set(Math.max(0L, System.nanoTime() - startNs));
    }

    public static void setCullTimeNs(long durationNs) {
        setCullTimeNs(BorealiumMetrics.INSTANCE, durationNs);
    }

    public static void setCullTimeNs(BorealiumMetrics metrics, long durationNs) {
        if (!TELEMETRY_ACTIVE) {
            return;
        }
        metrics.lastCullTimeNs.set(Math.max(0L, durationNs));
    }

    public static void setHiZTimeNs(long durationNs) {
        setHiZTimeNs(BorealiumMetrics.INSTANCE, durationNs);
    }

    public static void setHiZTimeNs(BorealiumMetrics metrics, long durationNs) {
        if (!TELEMETRY_ACTIVE) {
            return;
        }
        metrics.lastHiZTimeNs.set(Math.max(0L, durationNs));
    }

    public static void setDrawPrepTimeNs(long durationNs) {
        setDrawPrepTimeNs(BorealiumMetrics.INSTANCE, durationNs);
    }

    public static void setDrawPrepTimeNs(BorealiumMetrics metrics, long durationNs) {
        if (!TELEMETRY_ACTIVE) {
            return;
        }
        metrics.lastDrawPrepTimeNs.set(Math.max(0L, durationNs));
    }

    public static void setEntityOptTimeNs(long durationNs) {
        setEntityOptTimeNs(BorealiumMetrics.INSTANCE, durationNs);
    }

    public static void setEntityOptTimeNs(BorealiumMetrics metrics, long durationNs) {
        if (!TELEMETRY_ACTIVE) {
            return;
        }
        metrics.lastEntityOptTimeNs.set(Math.max(0L, durationNs));
    }

    public static void setSectionCounts(int submitted, int frustumCulled, int hizCulled, int drawn) {
        setSectionCounts(BorealiumMetrics.INSTANCE, submitted, frustumCulled, hizCulled, drawn);
    }

    public static void setSectionCounts(
            BorealiumMetrics metrics,
            int submitted,
            int frustumCulled,
            int hizCulled,
            int drawn
    ) {
        if (!TELEMETRY_ACTIVE) {
            return;
        }
        metrics.sectionsSubmitted.set(Math.max(0, submitted));
        metrics.sectionsFrustumCulled.set(Math.max(0, frustumCulled));
        metrics.sectionsHiZCulled.set(Math.max(0, hizCulled));
        metrics.sectionsDrawn.set(Math.max(0, drawn));
    }

    public static void setIndirectDraws(int before, int after) {
        setIndirectDraws(BorealiumMetrics.INSTANCE, before, after);
    }

    public static void setIndirectDraws(BorealiumMetrics metrics, int before, int after) {
        if (!TELEMETRY_ACTIVE) {
            return;
        }
        metrics.indirectDrawsBefore.set(Math.max(0, before));
        metrics.indirectDrawsAfter.set(Math.max(0, after));
    }

    public static void addIndirectDraws(int beforeDelta, int afterDelta) {
        addIndirectDraws(BorealiumMetrics.INSTANCE, beforeDelta, afterDelta);
    }

    public static void addIndirectDraws(BorealiumMetrics metrics, int beforeDelta, int afterDelta) {
        if (!TELEMETRY_ACTIVE) {
            return;
        }
        if (beforeDelta > 0) {
            metrics.indirectDrawsBefore.addAndGet(beforeDelta);
        }
        if (afterDelta > 0) {
            metrics.indirectDrawsAfter.addAndGet(afterDelta);
        }
    }

    public static void addEntitiesCulled(int delta) {
        addEntitiesCulled(BorealiumMetrics.INSTANCE, delta);
    }

    public static void addEntitiesCulled(BorealiumMetrics metrics, int delta) {
        if (!TELEMETRY_ACTIVE || delta <= 0) {
            return;
        }
        metrics.entitiesCulled.addAndGet(delta);
    }

    public static void addParticlesCulled(int delta) {
        addParticlesCulled(BorealiumMetrics.INSTANCE, delta);
    }

    public static void addParticlesCulled(BorealiumMetrics metrics, int delta) {
        if (!TELEMETRY_ACTIVE || delta <= 0) {
            return;
        }
        metrics.particlesCulled.addAndGet(delta);
    }

    public static void addSectionsHiZCulled(int delta) {
        addSectionsHiZCulled(BorealiumMetrics.INSTANCE, delta);
    }

    public static void addSectionsHiZCulled(BorealiumMetrics metrics, int delta) {
        if (!TELEMETRY_ACTIVE || delta <= 0) {
            return;
        }
        metrics.sectionsHiZCulled.addAndGet(delta);
    }

    public static void recordQuadStats(long before, long after, long merged, long degenerateCulled) {
        recordQuadStats(BorealiumMetrics.INSTANCE, before, after, merged, degenerateCulled);
    }

    public static void recordQuadStats(
            BorealiumMetrics metrics,
            long before,
            long after,
            long merged,
            long degenerateCulled
    ) {
        if (!TELEMETRY_ACTIVE) {
            return;
        }
        if (before > 0L) metrics.quadsBefore.addAndGet(before);
        if (after > 0L) metrics.quadsAfter.addAndGet(after);
        if (merged > 0L) metrics.quadsMerged.addAndGet(merged);
        if (degenerateCulled > 0L) metrics.quadsDegenerateCulled.addAndGet(degenerateCulled);
    }

    public static void addStagingBytesSaved(long bytes) {
        addStagingBytesSaved(BorealiumMetrics.INSTANCE, bytes);
    }

    public static void addStagingBytesSaved(BorealiumMetrics metrics, long bytes) {
        if (!TELEMETRY_ACTIVE || bytes <= 0L) {
            return;
        }
        metrics.stagingBytesSaved.addAndGet(bytes);
    }

    public static void incrementStagingCopiesCoalesced() {
        incrementStagingCopiesCoalesced(BorealiumMetrics.INSTANCE);
    }

    public static void incrementStagingCopiesCoalesced(BorealiumMetrics metrics) {
        if (!TELEMETRY_ACTIVE) {
            return;
        }
        metrics.stagingCopiesCoalesced.incrementAndGet();
    }

    /**
     * Resets all gate sources to inactive (for deterministic unit tests).
     */
    public static void resetForTests() {
        f3ExplicitVisible = false;
        f3TtlActive = false;
        f3TtlDeadlineNs = 0L;
        f3TtlFramesRemaining = 0;
        benchmarkActive = false;
        profilingEnabled = false;
        statusGraceActive = false;
        statusGraceDeadlineNs = 0L;
        stateChangeListener = null;
        TELEMETRY_ACTIVE = false;
    }

    private static void recompute() {
        boolean next = f3ExplicitVisible
                || f3TtlActive
                || benchmarkActive
                || profilingEnabled
                || statusGraceActive;
        if (TELEMETRY_ACTIVE != next) {
            TELEMETRY_ACTIVE = next;
            Runnable listener = stateChangeListener;
            if (listener != null) {
                listener.run();
            }
        }
    }
}
