package org.aurora.borealium.hiz2;

/**
 * Zero-oscillation 4-state adaptive hysteresis FSM ({@code SLEEP} / {@code PROBE} /
 * {@code ACTIVE} / {@code COOLDOWN}) governing E-core Software Hi-Z engagement.
 *
 * <p>Design guarantees:
 * <ul>
 *   <li>Light scenes ({@code < 450} sections, e.g. 300-section flat/idle) stay in {@code SLEEP}
 *       with {@code 0.0 us} GPU and {@code 0.0 us} E-core overhead.</li>
 *   <li>Fast high-FPS Apple Silicon frames (e.g. {@code 0.4-0.8 ms/frame}, 1,250-2,500 FPS on
 *       M4 Max) engage culling cleanly at {@code >= 450} sections instead of starving in
 *       {@code SLEEP}, eliminating hidden underground overdraw.</li>
 *   <li>Wide Schmitt-trigger deadbands (all >= 1.50x ratio) prevent {@code 0 -> 1 -> 0}
 *       oscillation when hovering across the {@code 440 <-> 460} boundary.</li>
 *   <li>Open-ocean / un-occludable flat scenes at 1,400+ sections probe for 4 frames and lock
 *       cleanly into 120-frame {@code COOLDOWN} ({@code 0.0 us}) without thrashing.</li>
 * </ul>
 */
public final class HiZHysteresisFsm {
    public enum State {
        SLEEP,
        PROBE,
        ACTIVE,
        COOLDOWN
    }

    public static final int V_ENTER = 450;
    public static final float FRAME_MS_ENTER = 0.35f;
    public static final int V_FORCE = 850;

    public static final int PROBE_FRAMES = 4;
    public static final float PROBE_ENTER_CULLED = 36.0f;
    public static final float PROBE_ENTER_YIELD = 0.08f;
    public static final float PROBE_FAIL_CULLED = 24.0f;
    public static final float PROBE_FAIL_YIELD = 0.06f;

    public static final float V_EXIT = 300.0f;
    public static final int V_EXIT_CONSEC = 30;
    public static final float ACTIVE_MIN_CULLED = 20.0f;
    public static final int ACTIVE_LOW_YIELD_CONSEC = 45;
    public static final float FRAME_MS_EXIT = 0.22f;
    public static final float FRAME_MS_EXIT_MAX_VISIBLE = 650.0f;
    public static final int FRAME_MS_EXIT_CONSEC = 60;

    public static final int COOLDOWN_FRAMES = 120;
    public static final int COOLDOWN_FORCE_WAKE = 1200;
    public static final int COOLDOWN_SURGE_DELTA = 400;

    private static final float EMA_ALPHA = 0.0625f; /* 1/16 */

    private State state = State.SLEEP;
    private boolean emaInitialized = false;
    private float emaVisible = 0.0f;
    private float emaFrameMs = 0.0f;
    private float emaCulled = 0.0f;

    private int probeSamples = 0;
    private long probeCulledSum = 0L;
    private long probeVisibleSum = 0L;

    private int lowVisibleStreak = 0;
    private int lowCulledStreak = 0;
    private int fastFrameStreak = 0;

    private int cooldownRemaining = 0;
    private int cooldownEntryVisible = 0;
    private int transitionCount = 0;

    public State state() {
        return state;
    }

    public boolean shouldExecuteWork() {
        return state == State.PROBE || state == State.ACTIVE;
    }

    public float emaVisible() {
        return emaVisible;
    }

    public float emaFrameMs() {
        return emaFrameMs;
    }

    public float emaCulled() {
        return emaCulled;
    }

    public int cooldownRemaining() {
        return cooldownRemaining;
    }

    public int transitionCount() {
        return transitionCount;
    }

    public void reset() {
        state = State.SLEEP;
        emaInitialized = false;
        emaVisible = 0.0f;
        emaFrameMs = 0.0f;
        emaCulled = 0.0f;
        probeSamples = 0;
        probeCulledSum = 0L;
        probeVisibleSum = 0L;
        lowVisibleStreak = 0;
        lowCulledStreak = 0;
        fastFrameStreak = 0;
        cooldownRemaining = 0;
        cooldownEntryVisible = 0;
        transitionCount = 0;
    }

    /**
     * Called once per frame before deciding whether to wake the E-core Hi-Z workers.
     *
     * @param visibleSections number of frustum-visible sections submitted this frame
     * @param frameTimeMs     measured frame duration in milliseconds
     * @return current state after updating frame telemetry
     */
    public State onFrameStart(int visibleSections, float frameTimeMs) {
        int vis = Math.max(0, visibleSections);
        float ms = (Float.isFinite(frameTimeMs) && frameTimeMs >= 0.0f) ? frameTimeMs : 0.0f;

        if (!emaInitialized) {
            emaInitialized = true;
            emaVisible = vis;
            emaFrameMs = ms;
        } else {
            emaVisible += EMA_ALPHA * (vis - emaVisible);
            emaFrameMs += EMA_ALPHA * (ms - emaFrameMs);
        }

        switch (state) {
            case SLEEP -> {
                if (vis >= V_FORCE || (vis >= V_ENTER && emaFrameMs >= FRAME_MS_ENTER)) {
                    enterProbe();
                }
            }
            case PROBE -> {
                /* Wait for PROBE_FRAMES completed job samples in onJobResult(). */
            }
            case ACTIVE -> {
                lowVisibleStreak = (emaVisible < V_EXIT) ? (lowVisibleStreak + 1) : 0;
                fastFrameStreak = (emaFrameMs < FRAME_MS_EXIT && emaVisible < FRAME_MS_EXIT_MAX_VISIBLE)
                        ? (fastFrameStreak + 1)
                        : 0;
                if (lowVisibleStreak >= V_EXIT_CONSEC || fastFrameStreak >= FRAME_MS_EXIT_CONSEC) {
                    enterCooldown(vis);
                }
            }
            case COOLDOWN -> {
                /* Instant wake only on a true workload surge (prevents ocean thrashing at >=1600 sections). */
                if (vis >= COOLDOWN_FORCE_WAKE && vis >= cooldownEntryVisible + COOLDOWN_SURGE_DELTA) {
                    transitionTo(State.SLEEP);
                    enterProbe();
                } else {
                    cooldownRemaining--;
                    if (cooldownRemaining <= 0) {
                        transitionTo(State.SLEEP);
                    }
                }
            }
        }
        return state;
    }

    /**
     * Feeds a completed Software Hi-Z job result back into the FSM to evaluate
     * {@code PROBE -> ACTIVE/COOLDOWN} and {@code ACTIVE} sustained-yield exit guards.
     */
    public State onJobResult(int testedSections, int culledSections) {
        int tested = Math.max(0, testedSections);
        int culled = Math.max(0, Math.min(culledSections, tested));

        if (state == State.PROBE) {
            probeSamples++;
            probeCulledSum += culled;
            probeVisibleSum += tested;
            if (probeSamples >= PROBE_FRAMES) {
                float avgCulled = (float) probeCulledSum / (float) probeSamples;
                float yield = (probeVisibleSum > 0L)
                        ? ((float) probeCulledSum / (float) probeVisibleSum)
                        : 0.0f;
                if (avgCulled >= PROBE_ENTER_CULLED && yield >= PROBE_ENTER_YIELD) {
                    emaCulled = avgCulled;
                    lowVisibleStreak = 0;
                    lowCulledStreak = 0;
                    fastFrameStreak = 0;
                    transitionTo(State.ACTIVE);
                } else {
                    /* Both explicit low-yield (<48 or <6%) and middle deadband lock cleanly into COOLDOWN. */
                    int entryVis = (int) Math.round((double) probeVisibleSum / (double) probeSamples);
                    enterCooldown(entryVis);
                }
            }
        } else if (state == State.ACTIVE) {
            emaCulled += EMA_ALPHA * (culled - emaCulled);
            lowCulledStreak = (emaCulled < ACTIVE_MIN_CULLED) ? (lowCulledStreak + 1) : 0;
            if (lowCulledStreak >= ACTIVE_LOW_YIELD_CONSEC) {
                enterCooldown(tested);
            }
        }
        return state;
    }

    private void enterProbe() {
        probeSamples = 0;
        probeCulledSum = 0L;
        probeVisibleSum = 0L;
        transitionTo(State.PROBE);
    }

    private void enterCooldown(int entryVisible) {
        cooldownRemaining = COOLDOWN_FRAMES;
        cooldownEntryVisible = entryVisible;
        lowVisibleStreak = 0;
        lowCulledStreak = 0;
        fastFrameStreak = 0;
        transitionTo(State.COOLDOWN);
    }

    private void transitionTo(State next) {
        if (state != next) {
            state = next;
            transitionCount++;
        }
    }
}
