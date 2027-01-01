package org.aurora.borealium.sched2;

/**
 * Decouples per-frame chunk upload byte &amp; duration budgets from Sodium's staging ring capacity.
 *
 * <p>Vanilla Sodium returns {@code capacity * 0.8f} from {@code MappedStagingBuffer.getUploadSizeLimit},
 * which causes two symmetric bugs:
 * <ol>
 *   <li>On a 64–96 MiB UMA staging ring, it inflates single-frame upload bursts to 51–76 MiB,
 *       producing multi-millisecond 0.1% low spikes during fly-throughs.</li>
 *   <li>On small rings or high-FPS frames, tying budget directly to ring size ignores actual
 *       frame pacing.</li>
 * </ol>
 */
public final class UploadPacingBudget {
    public static final long MIB = 1024L * 1024L;
    /** Target upload rate: ~512 KiB per millisecond of frame time (~4 MiB @ 120 FPS, ~8 MiB @ 60 FPS). */
    public static final long BYTES_PER_MS = 512L * 1024L;
    public static final long MIN_UPLOAD_BYTES = 2L * MIB;
    public static final long MAX_UPLOAD_BYTES = 12L * MIB;
    public static final long DEFAULT_UPLOAD_BYTES = 4L * MIB;

    /**
     * Sub-2.0 ms (> 500 FPS) ultra-high-FPS pacing thresholds. Above 500 FPS (e.g. 2,000–4,000 FPS,
     * 0.25–0.50 ms/frame), a fixed 2 MiB / 1.5 ms upload floor lets Sodium submit 3–5 full frames
     * of chunk-upload work in a single frame, producing 0.9–1.5 ms 1%-low spikes. Smoothly
     * down-scaling below 2.0 ms keeps 1% lows flat while preserving identical 30–500 FPS behavior.
     */
    public static final long ULTRA_HIGH_FPS_THRESHOLD_NS = 2_000_000L; // 2.0 ms (500 FPS)
    public static final long ULTRA_HIGH_FPS_MIN_UPLOAD_BYTES = 256L * 1024L; // 256 KiB
    public static final long ULTRA_HIGH_FPS_MIN_DURATION_FLOOR_NS = 180_000L; // 180 us

    public static final long MIN_DURATION_FLOOR_NS = 1_500_000L; // 1.5 ms
    public static final long MAX_DURATION_FLOOR_NS = 5_000_000L; // 5.0 ms

    private UploadPacingBudget() {}

    /**
     * Computes a steady frame-time-adaptive upload byte cap independent of 64/96 MiB staging ring capacity,
     * while safely clamping below 80% of physical ring capacity if a very small ring is configured.
     */
    public static long computeUploadByteLimit(long frameDurationNs, int stagingCapacityBytes) {
        long safeRingCap = (stagingCapacityBytes > 0)
                ? (long) (stagingCapacityBytes * 0.8f)
                : MAX_UPLOAD_BYTES;
        if (safeRingCap <= 0L) {
            return DEFAULT_UPLOAD_BYTES;
        }

        long adaptive;
        if (frameDurationNs <= 0L) {
            adaptive = DEFAULT_UPLOAD_BYTES;
        } else if (frameDurationNs < ULTRA_HIGH_FPS_THRESHOLD_NS) {
            double ratio = (double) frameDurationNs / (double) ULTRA_HIGH_FPS_THRESHOLD_NS;
            adaptive = (long) (MIN_UPLOAD_BYTES * ratio);
            if (adaptive < ULTRA_HIGH_FPS_MIN_UPLOAD_BYTES) {
                adaptive = ULTRA_HIGH_FPS_MIN_UPLOAD_BYTES;
            }
        } else {
            double frameMs = frameDurationNs / 1_000_000.0;
            adaptive = (long) (frameMs * BYTES_PER_MS);
            if (adaptive < MIN_UPLOAD_BYTES) {
                adaptive = MIN_UPLOAD_BYTES;
            } else if (adaptive > MAX_UPLOAD_BYTES) {
                adaptive = MAX_UPLOAD_BYTES;
            }
        }

        return Math.min(adaptive, safeRingCap);
    }

    /**
     * Replaces Sodium's hardcoded 10 ms {@code MIN_UPLOAD_DURATION_BUDGET} floor with an adaptive
     * floor (180 us–1.5 ms above 500 FPS; 1.5–5.0 ms at 30–500 FPS) so high-FPS frames don't
     * submit multi-frame upload bursts at once.
     */
    public static long computeDurationFloorNs(long averageFrameDurationNs) {
        if (averageFrameDurationNs <= 0L) {
            return 2_500_000L;
        }
        if (averageFrameDurationNs < ULTRA_HIGH_FPS_THRESHOLD_NS) {
            long scaled = (long) (averageFrameDurationNs * 0.45);
            if (scaled < ULTRA_HIGH_FPS_MIN_DURATION_FLOOR_NS) {
                return ULTRA_HIGH_FPS_MIN_DURATION_FLOOR_NS;
            }
            return Math.min(scaled, MIN_DURATION_FLOOR_NS);
        }
        long scaled = (long) (averageFrameDurationNs * 0.25);
        if (scaled < MIN_DURATION_FLOOR_NS) {
            return MIN_DURATION_FLOOR_NS;
        }
        if (scaled > MAX_DURATION_FLOOR_NS) {
            return MAX_DURATION_FLOOR_NS;
        }
        return scaled;
    }
}
