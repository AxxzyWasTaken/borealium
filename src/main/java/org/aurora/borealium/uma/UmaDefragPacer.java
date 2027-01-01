package org.aurora.borealium.uma;

/**
 * Adaptive frame-time and deadline pacer for Sodium's {@code ArenaAggregator} defragmentation.
 * Keeps buffer compaction smooth on Apple Silicon while preventing CPU/GPU stalls above 0.5 ms.
 */
public final class UmaDefragPacer {
    public static final long HARD_DEADLINE_NS = 500_000L; // 0.5 ms
    public static final long MIN_BYTES_PER_FRAME = 512L * 1024L; // 512 KiB
    public static final long MAX_BYTES_PER_FRAME = 16L * 1024L * 1024L; // 16 MiB
    public static final int MIN_COPIES_PER_FRAME = 1;
    public static final int MAX_COPIES_PER_FRAME = 16;

    private static final long HEALTHY_FRAME_NS = 10_000_000L; // 10 ms (100+ FPS)
    private static final long SPIKE_FRAME_NS = 20_000_000L;   // 20 ms (< 50 FPS)
    private static final long IDLE_DT_CUTOFF_NS = 150_000_000L;
    private static final long INITIAL_EMA_NS = 8_333_333L; // 120 Hz baseline

    @FunctionalInterface
    public interface NanoClock {
        long nanoTime();
    }

    private final NanoClock clock;
    private final boolean umaOverride;
    private final boolean umaForced;

    private long lastFrameUpdateNs = Long.MIN_VALUE;
    private long emaFrameTimeNs = INITIAL_EMA_NS;
    private long lastFrameDtNs = INITIAL_EMA_NS;
    private float feedbackScale = 1.0f;
    private int lastBudgetedCopies = MAX_COPIES_PER_FRAME;
    private long lastBudgetedBytes = MAX_BYTES_PER_FRAME;

    public UmaDefragPacer() {
        this(System::nanoTime, false, false);
    }

    public UmaDefragPacer(NanoClock clock, boolean umaActive) {
        this(clock, umaActive, true);
    }

    private UmaDefragPacer(NanoClock clock, boolean umaOverride, boolean umaForced) {
        this.clock = clock;
        this.umaOverride = umaOverride;
        this.umaForced = umaForced;
    }

    public boolean isPacingActive() {
        if (this.umaForced) {
            return this.umaOverride;
        }
        return (org.aurora.borealium.api.BorealiumServices.featureBits
                & org.aurora.borealium.api.BorealiumServices.BIT_UMA_ZERO_COPY) != 0
                && UmaDetector.isCurrentDeviceUma();
    }

    public long beginFrame() {
        long now = this.clock.nanoTime();
        if (this.lastFrameUpdateNs != Long.MIN_VALUE) {
            long dt = now - this.lastFrameUpdateNs;
            if (dt > 0L && dt <= IDLE_DT_CUTOFF_NS) {
                this.lastFrameDtNs = dt;
                // Faster reaction to slow frames, smooth recovery on fast frames.
                long alphaNum = dt > this.emaFrameTimeNs ? 3L : 1L;
                this.emaFrameTimeNs = ((10L - alphaNum) * this.emaFrameTimeNs + alphaNum * dt) / 10L;
            }
        }
        this.lastFrameUpdateNs = now;
        return now;
    }

    public long computeDeadlineNs() {
        return this.clock.nanoTime() + HARD_DEADLINE_NS;
    }

    /**
     * Pure wall-clock deadline check used by {@code DefragBudgetMixin}.
     * Avoids calling {@code clock.nanoTime()} completely while no defrag work has occurred this
     * frame ({@code usedCopies == 0 && usedBytes == 0L}) or when no deadline is armed.
     */
    public static boolean isDeadlineExceeded(
            long deadlineNs,
            int usedCopies,
            long usedBytes,
            NanoClock clock) {
        if (deadlineNs == Long.MAX_VALUE || (usedCopies == 0 && usedBytes == 0L)) {
            return false;
        }
        return clock.nanoTime() >= deadlineNs;
    }

    public int capCopyCount(int sodiumCopies) {
        if (sodiumCopies <= 0 || !isPacingActive()) {
            return sodiumCopies;
        }
        float scale = computeCombinedScale();
        int base = Math.min(sodiumCopies, MAX_COPIES_PER_FRAME);
        int paced = Math.round(base * scale);
        int result = Math.max(MIN_COPIES_PER_FRAME, Math.min(MAX_COPIES_PER_FRAME, paced));
        this.lastBudgetedCopies = result;
        return result;
    }

    public long capCopyBytes(long sodiumBytes) {
        if (sodiumBytes <= 0L || !isPacingActive()) {
            return sodiumBytes;
        }
        float scale = computeCombinedScale();
        long base = Math.min(sodiumBytes, MAX_BYTES_PER_FRAME);
        long paced = Math.round(base * (double) scale);
        long result = Math.max(MIN_BYTES_PER_FRAME, Math.min(MAX_BYTES_PER_FRAME, paced));
        this.lastBudgetedBytes = result;
        return result;
    }

    public void endIdleFrame() {
        if (this.feedbackScale < 1.0f) {
            this.feedbackScale = Math.min(1.0f, this.feedbackScale + 0.05f);
        }
    }

    public void endFrame(long startNs, int usedCopies, long usedBytes) {
        if (!isPacingActive()) {
            return;
        }
        long elapsedNs = Math.max(0L, this.clock.nanoTime() - startNs);
        if (elapsedNs >= HARD_DEADLINE_NS) {
            // Hard backoff whenever compaction hits the 0.5 ms wall-clock cap.
            this.feedbackScale = Math.max(0.25f, this.feedbackScale * 0.5f);
        } else if (elapsedNs >= (HARD_DEADLINE_NS * 3L) / 4L) {
            this.feedbackScale = Math.max(0.25f, this.feedbackScale * 0.8f);
        } else if (usedCopies == 0 || (usedCopies <= this.lastBudgetedCopies && usedBytes <= this.lastBudgetedBytes)) {
            this.feedbackScale = Math.min(1.0f, this.feedbackScale + 0.05f);
        }
    }

    public float currentScale() {
        return computeCombinedScale();
    }

    public long emaFrameTimeNs() {
        return this.emaFrameTimeNs;
    }

    private float computeCombinedScale() {
        long effectiveFrameNs = Math.max(this.emaFrameTimeNs, this.lastFrameDtNs);
        float frameScale;
        if (effectiveFrameNs <= HEALTHY_FRAME_NS) {
            frameScale = 1.0f;
        } else if (effectiveFrameNs >= SPIKE_FRAME_NS) {
            frameScale = 0.25f;
        } else {
            float t = (float) (effectiveFrameNs - HEALTHY_FRAME_NS) / (float) (SPIKE_FRAME_NS - HEALTHY_FRAME_NS);
            frameScale = 1.0f - 0.75f * t;
        }
        return Math.max(0.25f, Math.min(1.0f, frameScale * this.feedbackScale));
    }
}
