package org.aurora.borealium.bench;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.sched2.TerrainCacheInvalidator;
import org.aurora.borealium.telemetry.BorealiumTelemetryGate;
import org.aurora.borealium.uma.UmaDetector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Lock-free 4096-sample frametime ring buffer, automated A/B/B/A benchmark state machine,
 * live track isolation, and honest paired {@code A1 -> B1 -> B2 -> A2} per-track benchmark engine
 * with drift guard, silent measurement HUD, selective pre-leg invalidation, CSV/JSON reporting,
 * and safe auto-disable support.
 *
 * <p>Render-thread hot path guarantees:
 * <ul>
 *   <li>When {@link Phase#IDLE} and {@link BorealiumTelemetryGate#TELEMETRY_ACTIVE} is
 *       {@code false}, {@link #onFrameDurationNs(long)} returns immediately with zero ring writes,
 *       zero locks, and zero {@code System.nanoTime()} calls.</li>
 *   <li>During active measurement, {@link #onFrameDurationNs(long)} appends samples directly into
 *       a pre-sized {@code long[65536]} render-thread buffer and accumulates
 *       {@code phaseElapsedNs += frameDurationNs} with zero {@code synchronized} locks and zero
 *       extra {@code System.nanoTime()} calls.</li>
 * </ul>
 */
public final class BorealiumBenchmark {
    public static final BorealiumBenchmark INSTANCE = new BorealiumBenchmark();
    private static final Logger LOGGER = LoggerFactory.getLogger("BorealiumBench");
    private static final AtomicBoolean PROBE_ERROR_LOGGED = new AtomicBoolean(false);

    public static final int RING_CAPACITY = 4096;
    private static final int RING_MASK = RING_CAPACITY - 1;

    /** Pre-sized lock-free render-thread recording buffer capacity per active leg (65,536 frames = >21 s at 3000 FPS). */
    public static final int LEG_BUFFER_CAPACITY = 65_536;

    public static final long DEFAULT_WARMUP_NS = 2_000_000_000L;
    public static final long DEFAULT_PHASE_NS = 5_000_000_000L;
    public static final long DEFAULT_TRACK_PHASE_NS = 2_000_000_000L;
    public static final int DEFAULT_SETTLE_FRAMES = 36;
    /** Maximum time to hold post-transition settling while waiting for Sodium terrain remeshing. */
    static final long MAX_MESH_REBUILD_WAIT_NS = 15_000_000_000L;
    /** Minimum consecutive idle frames required before releasing a mesh-rebuild wait. */
    static final int MESH_QUIESCE_MIN_FRAMES = 30;
    /** Minimum continuous idle duration required before releasing a mesh-rebuild wait (500 ms). */
    static final long MESH_QUIESCE_MIN_NS = 500_000_000L;

    enum MeshRebuildState {
        /** No active Sodium world renderer (headless test JVM or unloaded world). */
        NO_RENDERER,
        /** Sodium has pending cull, rebuild, worker, or upload work. */
        BUSY,
        /** Sodium reports all rebuild queues, workers, and upload deques are idle. */
        IDLE
    }

    // Hybrid settle & measurement defaults for paired per-track A/B/B/A sweeps
    public static final int DEFAULT_TRACK_WARMUP_FRAMES = 240;
    public static final long DEFAULT_TRACK_WARMUP_NS = 1_500_000_000L;
    public static final int DEFAULT_TRACK_SETTLE_FRAMES = 120;
    public static final long DEFAULT_TRACK_SETTLE_NS = 500_000_000L;
    public static final int DEFAULT_SHADER_SETTLE_FRAMES = 180;
    public static final long DEFAULT_SHADER_SETTLE_NS = 1_000_000_000L;
    public static final int DEFAULT_TRACK_LEG_MIN_FRAMES = 300;
    public static final long DEFAULT_TRACK_LEG_NS = 2_000_000_000L;

    // Statistical classification thresholds (per audit specification)
    public static final double DELTA_THRESHOLD_PCT = 0.5;
    public static final double LOW1_NEUTRAL_THRESHOLD_PCT = 1.0;
    public static final double LOW1_LOSS_THRESHOLD_PCT = 2.0;
    public static final double DRIFT_NOISY_THRESHOLD_PCT = 1.5;

    private static final DateTimeFormatter REPORT_TS_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT);
    private static final Gson PRETTY_GSON = new GsonBuilder()
            .setPrettyPrinting()
            .disableHtmlEscaping()
            .create();

    public enum Phase {
        IDLE,
        WARMUP,
        PHASE_A1,
        PHASE_B1,
        PHASE_B2,
        PHASE_A2,
        TRACK_SWEEP
    }

    public enum TrackCapability {
        FULL,
        PARTIAL,
        RESTART_REQUIRED
    }

    public enum TrackBenchMode {
        ISOLATED("isolated"),
        ABLATION("ablation");

        private final String cliName;

        TrackBenchMode(String cliName) {
            this.cliName = cliName;
        }

        public String cliName() {
            return cliName;
        }

        public static TrackBenchMode parse(String raw) {
            if (raw == null) {
                return null;
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "isolated", "isolate", "iso" -> ISOLATED;
                case "ablation", "marginal", "leave-one-out", "loo" -> ABLATION;
                default -> null;
            };
        }
    }

    public enum TrackVerdict {
        WIN("WIN"),
        NEUTRAL("NEUTRAL"),
        LOSS("LOSS"),
        NOISY("NOISY (retry)"),
        SKIPPED_POLYDIUM("SKIPPED (Polydium)"),
        RESTART_REQUIRED("RESTART_REQUIRED");

        private final String label;

        TrackVerdict(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }

        /**
         * Strictly {@code true} ONLY for statistically clean {@link #LOSS} verdicts.
         * Never returns {@code true} for {@link #NOISY}, {@link #SKIPPED_POLYDIUM}, or
         * {@link #RESTART_REQUIRED}.
         */
        public boolean isAutoDisableCandidate() {
            return this == LOSS;
        }
    }

    public enum Track {
        T1("t1", "P-Core Thread Pinning", TrackCapability.RESTART_REQUIRED, false),
        T2("t2", "TBDR Shaders", TrackCapability.FULL, false),
        T3("t3", "NEON Quad Mesh Opt", TrackCapability.RESTART_REQUIRED, false),
        T4("t4", "UMA Staging & Defrag", TrackCapability.PARTIAL, false),
        T5("t5", "NEON Cull & F2B Sort", TrackCapability.FULL, false),
        T6("t6", "Vulkan Hi-Z Culling", TrackCapability.FULL, true),
        T7("t7", "Indirect Draw Coalescing", TrackCapability.FULL, false),
        T8("t8", "World / Entity / Particle / Sprite Opt", TrackCapability.FULL, false),
        P2VK("p2vk", "Phase 2A Vulkan TBDR & Scoped Barriers", TrackCapability.PARTIAL, true),
        P2UMA("p2uma", "Phase 2B UMA Persistent Map & Render Cache", TrackCapability.FULL, true),
        P2SCHED("p2sched", "Phase 2C M4 L2-Cluster Sched & Steady-Camera", TrackCapability.PARTIAL, false),
        P2HIZ("p2hiz", "Phase 2E E-Core NEON Software Hi-Z", TrackCapability.FULL, true),
        P2SHADER("p2shader", "Phase 2F1 OIT/Non-Terrain AGX3B Shaders & SPIR-V Cache", TrackCapability.PARTIAL, false);

        private final String id;
        private final String description;
        private final TrackCapability capability;
        private final boolean stoodDownUnderPolydium;

        Track(String id, String description, TrackCapability capability, boolean stoodDownUnderPolydium) {
            this.id = id;
            this.description = description;
            this.capability = capability;
            this.stoodDownUnderPolydium = stoodDownUnderPolydium;
        }

        public String id() { return id; }
        public String description() { return description; }
        public TrackCapability capability() { return capability; }
        public boolean stoodDownUnderPolydium() { return stoodDownUnderPolydium; }

        public boolean isStoodDown(boolean polydiumActive, boolean p2hizWithPolydium) {
            if (!polydiumActive) {
                return false;
            }
            if (this == P2HIZ && p2hizWithPolydium) {
                return false;
            }
            return stoodDownUnderPolydium;
        }

        public static Track parse(String raw) {
            if (raw == null) {
                return null;
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "t1", "1", "hw", "threads", "pinning" -> T1;
                case "t2", "2", "shader", "shaders", "tbdr" -> T2;
                case "t3", "3", "mesh", "quad", "quads" -> T3;
                case "t4", "4", "uma", "staging", "defrag" -> T4;
                case "t5", "5", "cull", "sort", "f2b" -> T5;
                case "t6", "6", "hiz", "hi-z", "occlusion" -> T6;
                case "t7", "7", "batch", "indirect", "coalesce" -> T7;
                case "t8", "8", "world", "entity", "particle", "sprite" -> T8;
                case "p2vk", "vk2", "tbdr-vk" -> P2VK;
                case "p2uma", "uma2", "render-cache" -> P2UMA;
                case "p2sched", "sched2", "cluster" -> P2SCHED;
                case "p2hiz", "hiz2", "sw-hiz", "ecore-hiz" -> P2HIZ;
                case "p2shader", "shader2", "oit", "p2oit", "p2f1" -> P2SHADER;
                default -> null;
            };
        }
    }

    /**
     * Configuration for a paired {@code A1 -> B1 -> B2 -> A2} {@code /borealium bench-tracks} run.
     */
    public record TrackBenchOptions(
            TrackBenchMode mode,
            boolean autoDisable,
            Track singleTrack,
            int warmupMinFrames,
            long warmupDurationNs,
            int settleMinFrames,
            long settleDurationNs,
            int shaderSettleMinFrames,
            long shaderSettleDurationNs,
            int legMinFrames,
            long legDurationNs,
            boolean polydiumActive,
            boolean p2hizWithPolydium
    ) {
        public static TrackBenchOptions defaults(TrackBenchMode mode, boolean autoDisable) {
            return new TrackBenchOptions(
                    mode != null ? mode : TrackBenchMode.ISOLATED,
                    autoDisable,
                    null,
                    DEFAULT_TRACK_WARMUP_FRAMES,
                    DEFAULT_TRACK_WARMUP_NS,
                    DEFAULT_TRACK_SETTLE_FRAMES,
                    DEFAULT_TRACK_SETTLE_NS,
                    DEFAULT_SHADER_SETTLE_FRAMES,
                    DEFAULT_SHADER_SETTLE_NS,
                    DEFAULT_TRACK_LEG_MIN_FRAMES,
                    DEFAULT_TRACK_LEG_NS,
                    ModCompatMatrix.isPolydiumLegacyVulkanActiveSafe(),
                    ModCompatMatrix.isPolydiumOcclusionTakeoverActiveSafe()
                            || Boolean.parseBoolean(System.getProperty("borealium.p2hizWithPolydium", "false"))
            );
        }

        public static TrackBenchOptions singleTrack(Track track, TrackBenchMode mode, boolean autoDisable) {
            TrackBenchOptions base = defaults(mode, autoDisable);
            return new TrackBenchOptions(
                    base.mode(),
                    base.autoDisable(),
                    track,
                    base.warmupMinFrames(),
                    base.warmupDurationNs(),
                    base.settleMinFrames(),
                    base.settleDurationNs(),
                    base.shaderSettleMinFrames(),
                    base.shaderSettleDurationNs(),
                    base.legMinFrames(),
                    base.legDurationNs(),
                    base.polydiumActive(),
                    base.p2hizWithPolydium()
            );
        }
    }

    /**
     * Callback wired by integration so {@code /borealium bench-tracks ... auto-disable} persists
     * disabled {@link TrackVerdict#LOSS} tracks in {@code BorealiumConfig}, refreshes
     * {@link BorealiumServices#featureBits}, and saves {@code borealium.json}.
     */
    @FunctionalInterface
    public interface AutoDisableHandler {
        /**
         * @param lossTracks strictly tracks with verdict {@link TrackVerdict#LOSS} (never NOISY)
         * @return list of tracks successfully persisted as disabled
         */
        List<Track> disableTracksAndSave(List<Track> lossTracks);
    }

    private enum BenchMode {
        NONE,
        ABBA,
        TRACKS_PAIRED
    }

    private static final int LEG_A1 = 0;
    private static final int LEG_B1 = 1;
    private static final int LEG_B2 = 2;
    private static final int LEG_A2 = 3;

    private static final class PairedPlanItem {
        final String id;
        final String label;
        final Track track; // null for "ALL"
        final TrackCapability capability;
        final TrackVerdict preclassifiedVerdict; // non-null if skipped / restart-required

        long[] a1Raw;
        long[] b1Raw;
        long[] b2Raw;
        long[] a2Raw;

        PairedPlanItem(String id, String label, Track track, TrackCapability capability, TrackVerdict preclassifiedVerdict) {
            this.id = id;
            this.label = label;
            this.track = track;
            this.capability = capability;
            this.preclassifiedVerdict = preclassifiedVerdict;
        }

        boolean isExecutable() {
            return preclassifiedVerdict == null;
        }
    }

    public record FrametimeStats(
            int sampleCount,
            double meanFps,
            double onePercentLowFps,
            double pointOnePercentLowFps,
            double meanMs,
            double p50Ms,
            double p95Ms,
            double p99Ms,
            double jitterStddevMs
    ) {
        public static final FrametimeStats EMPTY = new FrametimeStats(0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0);
    }

    public record BenchmarkResult(
            FrametimeStats aCombined,
            FrametimeStats bCombined,
            FrametimeStats a1,
            FrametimeStats b1,
            FrametimeStats b2,
            FrametimeStats a2,
            double avgFpsDeltaPct,
            double onePercentLowDeltaPct,
            double pointOnePercentLowDeltaPct,
            double p50DeltaMs,
            double p99DeltaMs,
            Path csvPath
    ) {}

    public record TrackBenchEntry(
            String id,
            String label,
            Track track,
            TrackCapability capability,
            TrackVerdict verdict,
            boolean autoDisabled,
            FrametimeStats aCombined,
            FrametimeStats bCombined,
            FrametimeStats a1,
            FrametimeStats b1,
            FrametimeStats b2,
            FrametimeStats a2,
            double avgFpsDeltaPct,
            double p50DeltaMs,
            double p50DeltaPct,
            double p99DeltaMs,
            double onePercentLowDeltaPct,
            double pointOnePercentLowDeltaPct,
            double jitterDeltaMs,
            double baseDriftPct,
            boolean legAgreement
    ) {
        public FrametimeStats stats() {
            return aCombined;
        }
    }

    public record TrackBenchResult(
            TrackBenchMode mode,
            boolean polydiumActive,
            boolean autoDisableRequested,
            List<Track> autoDisabledTracks,
            List<TrackBenchEntry> tracks,
            Path csvPath,
            Path jsonPath
    ) {}

    public interface FeedbackSink {
        void sendInfo(String message);
        void sendError(String message);
    }

    // ---- Lock-free 4096-sample ring buffer (single-writer Render Thread) ----
    private final long[] ringNs = new long[RING_CAPACITY];
    private final long[] ringSortScratch = new long[RING_CAPACITY];
    private volatile long ringSeq = 0L;

    // ---- Pre-sized lock-free render-thread active leg buffer (ZERO locks, ZERO allocs) ----
    private final long[] activeLegBuf = new long[LEG_BUFFER_CAPACITY];
    private int activeLegCount = 0;

    // ---- Legacy A/B/B/A leg storage (copied once at leg boundary, never per frame) ----
    private long[] abbaA1Raw = new long[0];
    private long[] abbaB1Raw = new long[0];
    private long[] abbaB2Raw = new long[0];
    private long[] abbaA2Raw = new long[0];

    // ---- Paired per-track sweep state ----
    private List<PairedPlanItem> allPlanItems = Collections.emptyList();
    private List<PairedPlanItem> activePlanItems = Collections.emptyList();
    private TrackBenchOptions activeTrackOptions = null;
    private int activeTrackIndex = 0;
    private int activeLegIndex = 0;

    // ---- State machine timing fields (accumulated from frameDurationNs; zero nanoTime!) ----
    private volatile Phase phase = Phase.IDLE;
    private volatile BenchMode mode = BenchMode.NONE;
    private volatile boolean cancelRequested = false;

    private long phaseElapsedNs = 0L;
    private int warmupFramesSeen = 0;
    private int warmupMinFrames = 0;
    private long warmupDurationNs = DEFAULT_WARMUP_NS;
    private int legMinFrames = 0;
    private long phaseDurationNs = DEFAULT_PHASE_NS;

    private int settleFramesPerTransition = DEFAULT_SETTLE_FRAMES;
    private long settleDurationPerTransitionNs = 0L;
    private int shaderSettleFramesPerTransition = DEFAULT_SETTLE_FRAMES;
    private long shaderSettleDurationPerTransitionNs = 0L;

    private volatile int settleFramesRemaining = 0;
    private long settleElapsedNs = 0L;
    private long settleTargetNs = 0L;
    private volatile boolean waitingForMeshRebuild = false;
    private long meshRebuildWaitElapsedNs = 0L;
    private int meshQuiesceFrames = 0;
    private long meshQuiesceElapsedNs = 0L;
    private volatile boolean meshRebuildTimedOut = false;
    private volatile Supplier<MeshRebuildState> meshRebuildStateSupplier =
            BorealiumBenchmark::probeSodiumMeshRebuildState;

    private Path benchConfigDir = Path.of("config");
    private FeedbackSink activeSink = null;
    private BorealiumConfigView savedBaseConfig = null;
    private volatile Track activeIsolatedTrack = null;
    private volatile BenchmarkResult lastResult = null;
    private volatile TrackBenchResult lastTrackBenchResult = null;

    private volatile BenchInvalidationHooks invalidationHooks = BenchInvalidationHooks.DEFAULT;
    private volatile AutoDisableHandler autoDisableHandler = null;

    public BorealiumBenchmark() {}

    /**
     * Registers integration-level pre-leg invalidation hooks.
     */
    public void setInvalidationHooks(BenchInvalidationHooks hooks) {
        this.invalidationHooks = (hooks != null) ? hooks : BenchInvalidationHooks.NOOP;
    }

    public BenchInvalidationHooks invalidationHooks() {
        return this.invalidationHooks;
    }

    /**
     * Registers integration-level persistent auto-disable callback.
     */
    public void setAutoDisableHandler(AutoDisableHandler handler) {
        this.autoDisableHandler = handler;
    }

    public AutoDisableHandler autoDisableHandler() {
        return this.autoDisableHandler;
    }

    /**
     * Overrides the terrain-rebuild quiescence probe (package-private for deterministic unit tests).
     */
    void setMeshRebuildStateSupplier(Supplier<MeshRebuildState> supplier) {
        this.meshRebuildStateSupplier = (supplier != null)
                ? supplier
                : BorealiumBenchmark::probeSodiumMeshRebuildState;
    }

    boolean isWaitingForMeshRebuild() {
        return this.waitingForMeshRebuild;
    }

    public boolean didMeshRebuildTimeOut() {
        return this.meshRebuildTimedOut;
    }

    private static MeshRebuildState probeSodiumMeshRebuildState() {
        try {
            SodiumWorldRenderer renderer = SodiumWorldRenderer.instanceNullable();
            if (renderer == null) {
                return MeshRebuildState.NO_RENDERER;
            }
            boolean idle = (renderer instanceof TerrainCacheInvalidator inv)
                    ? inv.borealium$isMeshRebuildIdle()
                    : renderer.isTerrainRenderComplete();
            return idle ? MeshRebuildState.IDLE : MeshRebuildState.BUSY;
        } catch (LinkageError ignored) {
            return MeshRebuildState.NO_RENDERER;
        } catch (Throwable t) {
            if (PROBE_ERROR_LOGGED.compareAndSet(false, true)) {
                LOGGER.warn("[Borealium Bench] Mesh rebuild idle probe failed; falling back to immediate settle", t);
            }
            return MeshRebuildState.NO_RENDERER;
        }
    }

    /**
     * Render-thread hot path:
     * <ul>
     *   <li>When {@link Phase#IDLE} and {@link BorealiumTelemetryGate#TELEMETRY_ACTIVE} is
     *       {@code false}, returns immediately with zero ring writes, zero locks, and zero
     *       {@link System#nanoTime()} calls.</li>
     *   <li>When a benchmark is active, records into the pre-sized {@code long[65536]} buffer and
     *       accumulates {@code phaseElapsedNs += frameDurationNs} completely lock-free with zero
     *       {@link System#nanoTime()} calls.</li>
     * </ul>
     */
    public void onFrameDurationNs(long frameDurationNs) {
        Phase curPhase = this.phase;
        if (curPhase == Phase.IDLE) {
            if (BorealiumTelemetryGate.TELEMETRY_ACTIVE) {
                recordRingSample(frameDurationNs);
            }
            return;
        }
        onActiveFrameLockFree(curPhase, frameDurationNs);
    }

    /**
     * Deterministic overload retained for existing tests; delegates to the exact same lock-free
     * recording path with zero synchronization during measurement.
     */
    public void onFrameDurationNs(long frameDurationNs, long nowNs) {
        onFrameDurationNs(frameDurationNs);
    }

    private void recordRingSample(long frameDurationNs) {
        if (frameDurationNs > 0L) {
            long seq = this.ringSeq;
            this.ringNs[(int) (seq & RING_MASK)] = frameDurationNs;
            this.ringSeq = seq + 1L;
        }
    }

    /**
     * Lock-free render-thread frame recorder for active benchmarks.
     * Performs ZERO {@code synchronized} locking, ZERO heap allocations, and ZERO
     * {@code System.nanoTime()} calls on every frame; only transitions at rare leg boundaries.
     */
    private void onActiveFrameLockFree(Phase curPhase, long frameDurationNs) {
        if (this.cancelRequested) {
            return;
        }
        recordRingSample(frameDurationNs);

        long dt = Math.max(0L, frameDurationNs);

        // Hold settling while Sodium rebuilds chunk meshes after a mesh-bit transition (e.g. innerLeafSolidDemotion).
        if (this.waitingForMeshRebuild) {
            MeshRebuildState state = this.meshRebuildStateSupplier.get();
            if (state == null || state == MeshRebuildState.NO_RENDERER) {
                this.waitingForMeshRebuild = false;
                this.meshQuiesceFrames = 0;
                this.meshQuiesceElapsedNs = 0L;
            } else {
                this.meshRebuildWaitElapsedNs += dt;
                if (state == MeshRebuildState.IDLE) {
                    this.meshQuiesceFrames++;
                    this.meshQuiesceElapsedNs += dt;
                } else {
                    this.meshQuiesceFrames = 0;
                    this.meshQuiesceElapsedNs = 0L;
                }
                boolean quiesced = this.meshQuiesceFrames >= MESH_QUIESCE_MIN_FRAMES
                        && this.meshQuiesceElapsedNs >= MESH_QUIESCE_MIN_NS;
                boolean timedOut = !quiesced && this.meshRebuildWaitElapsedNs >= MAX_MESH_REBUILD_WAIT_NS;
                if (quiesced || timedOut) {
                    this.waitingForMeshRebuild = false;
                    if (timedOut) {
                        this.meshRebuildTimedOut = true;
                        onMeshRebuildWaitTimedOut();
                    }
                    if (this.settleFramesRemaining == 0 && this.settleElapsedNs >= this.settleTargetNs) {
                        this.phaseElapsedNs = 0L;
                        this.activeLegCount = 0;
                    }
                }
                return;
            }
        }

        // Discard post-transition settle frames until BOTH frame floor AND time floor are satisfied.
        int remSettle = this.settleFramesRemaining;
        long targetSettleNs = this.settleTargetNs;
        if (remSettle > 0 || this.settleElapsedNs < targetSettleNs) {
            if (remSettle > 0) {
                remSettle--;
                this.settleFramesRemaining = remSettle;
            }
            this.settleElapsedNs += dt;
            if (remSettle == 0 && this.settleElapsedNs >= targetSettleNs) {
                this.phaseElapsedNs = 0L;
                this.activeLegCount = 0;
            }
            return;
        }

        if (curPhase == Phase.WARMUP) {
            this.warmupFramesSeen++;
            this.phaseElapsedNs += dt;
            if (this.phaseElapsedNs >= this.warmupDurationNs && this.warmupFramesSeen >= this.warmupMinFrames) {
                advancePhaseBoundary();
            }
            return;
        }

        if (dt > 0L && this.activeLegCount < LEG_BUFFER_CAPACITY) {
            this.activeLegBuf[this.activeLegCount++] = dt;
        }
        this.phaseElapsedNs += dt;

        boolean reachedDuration = this.phaseElapsedNs >= this.phaseDurationNs;
        boolean reachedMinFrames = this.activeLegCount >= this.legMinFrames;
        boolean bufferFull = this.activeLegCount >= LEG_BUFFER_CAPACITY;
        if ((reachedDuration && reachedMinFrames) || bufferFull) {
            advancePhaseBoundary();
        }
    }

    public synchronized FrametimeStats snapshotLiveStats() {
        long seq = this.ringSeq;
        if (seq <= 0L) {
            return FrametimeStats.EMPTY;
        }
        int count = (int) Math.min(seq, RING_CAPACITY);
        long startSeq = seq - count;
        for (int i = 0; i < count; i++) {
            ringSortScratch[i] = ringNs[(int) ((startSeq + i) & RING_MASK)];
        }
        return computeStatsInPlace(ringSortScratch, count);
    }

    public int ringSampleCount() {
        return (int) Math.min(this.ringSeq, RING_CAPACITY);
    }

    public Phase currentPhase() {
        return this.phase;
    }

    public int settleFramesRemaining() {
        return this.settleFramesRemaining;
    }

    public int activeLegSampleCount() {
        return this.activeLegCount;
    }

    public Track activeIsolatedTrack() {
        return this.activeIsolatedTrack;
    }

    public long remainingPhaseMillis(long nowNs) {
        Phase cur = this.phase;
        if (cur == Phase.IDLE) {
            return 0L;
        }
        long target = (cur == Phase.WARMUP) ? this.warmupDurationNs : this.phaseDurationNs;
        long remNs = Math.max(0L, target - this.phaseElapsedNs);
        return remNs / 1_000_000L;
    }

    public BenchmarkResult lastResult() {
        return lastResult;
    }

    public TrackBenchResult lastTrackBenchResult() {
        return lastTrackBenchResult;
    }

    // ---- Legacy A/B/B/A full-stack benchmark (/borealium bench) ----

    public synchronized boolean startBenchmark(Path configDir, FeedbackSink sink) {
        return startBenchmark(
                configDir, sink, DEFAULT_WARMUP_NS, DEFAULT_PHASE_NS, DEFAULT_SETTLE_FRAMES, 0L
        );
    }

    public synchronized boolean startBenchmark(
            Path configDir,
            FeedbackSink sink,
            long warmupNs,
            long phaseNs,
            long nowNs
    ) {
        return startBenchmark(configDir, sink, warmupNs, phaseNs, DEFAULT_SETTLE_FRAMES, nowNs);
    }

    public synchronized boolean startBenchmark(
            Path configDir,
            FeedbackSink sink,
            long warmupNs,
            long phaseNs,
            int settleFrames,
            long nowNs
    ) {
        if (phase != Phase.IDLE) {
            if (sink != null) {
                double remSec = remainingPhaseMillis(nowNs) / 1000.0;
                sink.sendError(String.format(
                        Locale.ROOT,
                        "[Borealium Bench] Already running (%s, %.1fs remaining). Use /borealium bench cancel to abort.",
                        phase,
                        remSec
                ));
            }
            return false;
        }

        this.cancelRequested = false;
        this.mode = BenchMode.ABBA;
        this.warmupMinFrames = 0;
        this.warmupDurationNs = Math.max(1L, warmupNs);
        this.legMinFrames = 0;
        this.phaseDurationNs = Math.max(1L, phaseNs);
        this.settleFramesPerTransition = Math.max(0, settleFrames);
        this.settleDurationPerTransitionNs = 0L;
        this.shaderSettleFramesPerTransition = Math.max(0, settleFrames);
        this.shaderSettleDurationPerTransitionNs = 0L;
        this.settleFramesRemaining = 0;
        this.settleElapsedNs = 0L;
        this.settleTargetNs = 0L;
        this.waitingForMeshRebuild = false;
        this.meshRebuildWaitElapsedNs = 0L;
        this.meshQuiesceFrames = 0;
        this.meshQuiesceElapsedNs = 0L;
        this.meshRebuildTimedOut = false;
        this.phaseElapsedNs = 0L;
        this.warmupFramesSeen = 0;
        this.activeLegCount = 0;
        this.abbaA1Raw = new long[0];
        this.abbaB1Raw = new long[0];
        this.abbaB2Raw = new long[0];
        this.abbaA2Raw = new long[0];
        this.benchConfigDir = (configDir != null) ? configDir : Path.of("config");
        this.activeSink = sink;
        this.savedBaseConfig = unwrapConfig(BorealiumServices.config());
        this.activeIsolatedTrack = null;

        BorealiumTelemetryGate.setBenchmarkActive(true);
        UmaDetector.refreshActiveGpuName();
        int initialDelta = applyConfigWithTransition(new EnabledOverrideConfigView(this.savedBaseConfig, true));
        this.waitingForMeshRebuild = BenchInvalidationHooks.meshRebuildBitsChanged(0, initialDelta);
        this.phase = Phase.WARMUP;

        if (sink != null) {
            double totalSec = (this.warmupDurationNs + 4.0 * this.phaseDurationNs) / 1_000_000_000.0;
            sink.sendInfo(String.format(
                    Locale.ROOT,
                    "[Borealium Bench] Starting A/B/B/A benchmark (%.0fs + %d settle frames/switch: warmup + ON/OFF/OFF/ON). Hold camera steady!",
                    totalSec,
                    this.settleFramesPerTransition
            ));
        }
        return true;
    }

    // ---- Paired A/B/B/A per-track benchmark (/borealium bench-tracks) ----

    public synchronized boolean startTrackBenchmark(Path configDir, FeedbackSink sink) {
        return startTrackBenchmark(configDir, sink, TrackBenchOptions.defaults(TrackBenchMode.ISOLATED, false));
    }

    public synchronized boolean startTrackBenchmark(
            Path configDir,
            FeedbackSink sink,
            TrackBenchMode benchMode,
            boolean autoDisable
    ) {
        return startTrackBenchmark(configDir, sink, TrackBenchOptions.defaults(benchMode, autoDisable));
    }

    public synchronized boolean startTrackBenchmark(
            Path configDir,
            FeedbackSink sink,
            Track singleTrack,
            TrackBenchMode benchMode,
            boolean autoDisable
    ) {
        return startTrackBenchmark(
                configDir,
                sink,
                TrackBenchOptions.singleTrack(singleTrack, benchMode, autoDisable)
        );
    }

    /**
     * Starts a paired {@code A1 -> B1 -> B2 -> A2} per-track benchmark with explicit options.
     * Suppresses all mid-benchmark chat messages (logging leg transitions via {@code LOGGER.info})
     * and emits one clean summary table plus CSV and JSON reports on completion.
     */
    public synchronized boolean startTrackBenchmark(
            Path configDir,
            FeedbackSink sink,
            TrackBenchOptions options
    ) {
        if (phase != Phase.IDLE) {
            if (sink != null) {
                double remSec = remainingPhaseMillis(0L) / 1000.0;
                sink.sendError(String.format(
                        Locale.ROOT,
                        "[Borealium Bench] Already running (%s, %.1fs remaining). Use /borealium bench-tracks cancel to abort.",
                        phase,
                        remSec
                ));
            }
            return false;
        }

        TrackBenchOptions opts = (options != null)
                ? options
                : TrackBenchOptions.defaults(TrackBenchMode.ISOLATED, false);

        List<PairedPlanItem> plan = buildTrackSweepPlan(opts);
        List<PairedPlanItem> executable = new ArrayList<>();
        for (PairedPlanItem item : plan) {
            if (item.isExecutable()) {
                executable.add(item);
            }
        }

        this.cancelRequested = false;
        this.benchConfigDir = (configDir != null) ? configDir : Path.of("config");
        this.activeSink = sink;
        this.savedBaseConfig = unwrapConfig(BorealiumServices.config());
        this.activeIsolatedTrack = null;
        this.allPlanItems = plan;
        this.activePlanItems = executable;
        this.activeTrackOptions = opts;
        this.activeTrackIndex = 0;
        this.activeLegIndex = LEG_A1;

        // If every requested track is SKIPPED or RESTART_REQUIRED (e.g. single-track T1 or P2VK under Polydium),
        // finish immediately with honest verdicts and zero wasted frames.
        if (executable.isEmpty()) {
            finishTrackBenchmark();
            return true;
        }

        this.mode = BenchMode.TRACKS_PAIRED;
        this.warmupMinFrames = Math.max(0, opts.warmupMinFrames());
        this.warmupDurationNs = Math.max(1L, opts.warmupDurationNs());
        this.legMinFrames = Math.max(0, opts.legMinFrames());
        this.phaseDurationNs = Math.max(1L, opts.legDurationNs());
        this.settleFramesPerTransition = Math.max(0, opts.settleMinFrames());
        this.settleDurationPerTransitionNs = Math.max(0L, opts.settleDurationNs());
        this.shaderSettleFramesPerTransition = Math.max(0, opts.shaderSettleMinFrames());
        this.shaderSettleDurationPerTransitionNs = Math.max(0L, opts.shaderSettleDurationNs());

        this.settleFramesRemaining = 0;
        this.settleElapsedNs = 0L;
        this.settleTargetNs = 0L;
        this.waitingForMeshRebuild = false;
        this.meshRebuildWaitElapsedNs = 0L;
        this.meshQuiesceFrames = 0;
        this.meshQuiesceElapsedNs = 0L;
        this.meshRebuildTimedOut = false;
        this.phaseElapsedNs = 0L;
        this.warmupFramesSeen = 0;
        this.activeLegCount = 0;

        BorealiumTelemetryGate.setBenchmarkActive(true);
        UmaDetector.refreshActiveGpuName();

        // Warm up directly in the first executable track's A config so A1 starts cleanly without redundant flip.
        BorealiumConfigView firstA = configForPairedLeg(executable.get(0), LEG_A1, opts.mode(), this.savedBaseConfig);
        int initialDelta = applyConfigWithTransition(firstA);
        this.waitingForMeshRebuild = BenchInvalidationHooks.meshRebuildBitsChanged(0, initialDelta);
        this.phase = Phase.WARMUP;

        double estSec = (this.warmupDurationNs
                + executable.size() * (4.0 * this.phaseDurationNs + 3.0 * this.settleDurationPerTransitionNs))
                / 1_000_000_000.0;
        LOGGER.info(
                "Starting paired A/B/B/A bench-tracks: mode={}, polydium={}, autoDisable={}, executableTracks={}, totalRows={}",
                opts.mode().cliName(), opts.polydiumActive(), opts.autoDisable(), executable.size(), plan.size()
        );
        if (sink != null) {
            sink.sendInfo(String.format(
                    Locale.ROOT,
                    "[Borealium Bench-Tracks] Starting paired A/B/B/A sweep (mode=%s, Polydium=%s, %d active tracks, ~%.0fs%s). Chat silenced until completion; hold camera steady!",
                    opts.mode().cliName(),
                    opts.polydiumActive() ? "ON" : "OFF",
                    executable.size(),
                    estSec,
                    opts.autoDisable() ? ", auto-disable=ON" : ""
            ));
        }
        return true;
    }

    /**
     * Convenience overload preserving the 6-arg signature while running the paired A/B/B/A engine.
     */
    public synchronized boolean startTrackBenchmark(
            Path configDir,
            FeedbackSink sink,
            long warmupNs,
            long stepPhaseNs,
            int settleFrames,
            long nowNs
    ) {
        TrackBenchOptions opts = new TrackBenchOptions(
                TrackBenchMode.ISOLATED,
                false,
                null,
                0,
                Math.max(1L, warmupNs),
                Math.max(0, settleFrames),
                0L,
                Math.max(0, settleFrames),
                0L,
                1,
                Math.max(1L, stepPhaseNs),
                ModCompatMatrix.isPolydiumLegacyVulkanActiveSafe(),
                ModCompatMatrix.isPolydiumOcclusionTakeoverActiveSafe()
                        || Boolean.parseBoolean(System.getProperty("borealium.p2hizWithPolydium", "false"))
        );
        return startTrackBenchmark(configDir, sink, opts);
    }

    /**
     * Isolates a single Borealium track (or restores {@code all}/{@code reset} or disables via
     * {@code off}/{@code baseline}) for live manual A/B profiling.
     */
    public synchronized boolean isolateTrack(String spec, FeedbackSink sink) {
        if (phase != Phase.IDLE) {
            if (sink != null) {
                sink.sendError("[Borealium] Cannot change track isolation while a benchmark is running.");
            }
            return false;
        }
        String norm = (spec == null) ? "" : spec.trim().toLowerCase(Locale.ROOT);
        BorealiumConfigView base = unwrapConfig(BorealiumServices.config());

        if ("all".equals(norm) || "reset".equals(norm) || "none".equals(norm)) {
            this.activeIsolatedTrack = null;
            applyConfigWithTransition(base);
            if (sink != null) {
                sink.sendInfo("[Borealium] Track isolation cleared; full configuration restored.");
            }
            return true;
        }

        if ("off".equals(norm) || "baseline".equals(norm)) {
            this.activeIsolatedTrack = null;
            applyConfigWithTransition(new EnabledOverrideConfigView(base, false));
            if (sink != null) {
                sink.sendInfo("[Borealium] Isolated baseline: ALL Borealium tracks OFF (pure Sodium).");
            }
            return true;
        }

        Track track = Track.parse(norm);
        if (track == null) {
            if (sink != null) {
                sink.sendError("[Borealium] Unknown track '" + spec
                        + "'. Valid: t1, t2, t3, t4, t5, t6, t7, t8, p2vk, p2uma, p2sched, p2hiz, p2shader, all, off, reset");
            }
            return false;
        }

        this.activeIsolatedTrack = track;
        applyConfigWithTransition(new TrackIsolationConfigView(base, track));
        if (sink != null) {
            sink.sendInfo(String.format(
                    Locale.ROOT,
                    "[Borealium] Isolated %s (%s) — all other tracks OFF. Use '/borealium isolate reset' to restore.",
                    track.name(),
                    track.description()
            ));
        }
        return true;
    }

    public synchronized boolean cancelBenchmark(FeedbackSink sink) {
        if (phase == Phase.IDLE) {
            if (sink != null) {
                sink.sendError("[Borealium Bench] No benchmark is currently running.");
            }
            return false;
        }
        this.cancelRequested = true;
        this.phase = Phase.IDLE;
        this.mode = BenchMode.NONE;
        this.settleFramesRemaining = 0;
        this.settleElapsedNs = 0L;
        this.settleTargetNs = 0L;
        this.waitingForMeshRebuild = false;
        this.meshRebuildWaitElapsedNs = 0L;
        this.meshQuiesceFrames = 0;
        this.meshQuiesceElapsedNs = 0L;
        this.meshRebuildTimedOut = false;
        this.phaseElapsedNs = 0L;
        this.activeLegCount = 0;
        restoreBaseConfig();
        BorealiumTelemetryGate.setBenchmarkActive(false);
        this.activeSink = null;
        this.cancelRequested = false;
        if (sink != null) {
            sink.sendInfo("[Borealium Bench] Benchmark cancelled; configuration restored.");
        }
        return true;
    }

    public synchronized boolean toggleEnabled() {
        BorealiumConfigView current = BorealiumServices.config();
        boolean next = !current.enabled();
        BorealiumConfigView base = unwrapConfig(current);
        this.activeIsolatedTrack = null;
        BorealiumConfigView target = (next == base.enabled())
                ? base
                : new EnabledOverrideConfigView(base, next);
        applyConfigWithTransition(target);
        return next;
    }

    public synchronized void resetForTests() {
        this.cancelRequested = false;
        this.phase = Phase.IDLE;
        this.mode = BenchMode.NONE;
        restoreBaseConfig();
        BorealiumTelemetryGate.setBenchmarkActive(false);
        Arrays.fill(ringNs, 0L);
        ringSeq = 0L;
        activeLegCount = 0;
        abbaA1Raw = new long[0];
        abbaB1Raw = new long[0];
        abbaB2Raw = new long[0];
        abbaA2Raw = new long[0];
        allPlanItems = Collections.emptyList();
        activePlanItems = Collections.emptyList();
        activeTrackOptions = null;
        activeTrackIndex = 0;
        activeLegIndex = 0;
        phaseElapsedNs = 0L;
        warmupFramesSeen = 0;
        warmupMinFrames = 0;
        legMinFrames = 0;
        settleFramesPerTransition = DEFAULT_SETTLE_FRAMES;
        settleDurationPerTransitionNs = 0L;
        shaderSettleFramesPerTransition = DEFAULT_SETTLE_FRAMES;
        shaderSettleDurationPerTransitionNs = 0L;
        settleFramesRemaining = 0;
        settleElapsedNs = 0L;
        settleTargetNs = 0L;
        waitingForMeshRebuild = false;
        meshRebuildWaitElapsedNs = 0L;
        meshQuiesceFrames = 0;
        meshQuiesceElapsedNs = 0L;
        meshRebuildTimedOut = false;
        meshRebuildStateSupplier = BorealiumBenchmark::probeSodiumMeshRebuildState;
        activeSink = null;
        activeIsolatedTrack = null;
        lastResult = null;
        lastTrackBenchResult = null;
        invalidationHooks = BenchInvalidationHooks.DEFAULT;
        autoDisableHandler = null;
    }

    // ---- Phase boundary transitions (called ONLY once per leg, never per frame) ----

    private synchronized void advancePhaseBoundary() {
        if (this.cancelRequested || this.phase == Phase.IDLE) {
            return;
        }
        if (this.mode == BenchMode.TRACKS_PAIRED) {
            advancePairedTrackPhase();
            return;
        }
        advanceLegacyAbbaPhase();
    }

    private void advanceLegacyAbbaPhase() {
        switch (phase) {
            case WARMUP -> {
                phase = Phase.PHASE_A1;
                phaseElapsedNs = 0L;
                activeLegCount = 0;
                armSettle(0, 0L);
                int delta = applyConfigWithTransition(new EnabledOverrideConfigView(baseConfigSnapshot(), true));
                if (BenchInvalidationHooks.meshRebuildBitsChanged(0, delta)) {
                    armTransitionSettle(delta);
                }
                LOGGER.info("[Borealium Bench] Phase 1/4: Borealium ON (A1)");
            }
            case PHASE_A1 -> {
                abbaA1Raw = snapshotActiveLeg();
                phase = Phase.PHASE_B1;
                phaseElapsedNs = 0L;
                activeLegCount = 0;
                int changedBits = applyConfigWithTransition(
                        new EnabledOverrideConfigView(baseConfigSnapshot(), false)
                );
                armTransitionSettle(changedBits);
                LOGGER.info("[Borealium Bench] Phase 2/4: Sodium Baseline OFF (B1, settling {} frames, meshWait={})",
                        settleFramesRemaining, waitingForMeshRebuild);
            }
            case PHASE_B1 -> {
                abbaB1Raw = snapshotActiveLeg();
                phase = Phase.PHASE_B2;
                phaseElapsedNs = 0L;
                activeLegCount = 0;
                armSettle(0, 0L);
                LOGGER.info("[Borealium Bench] Phase 3/4: Sodium Baseline OFF (B2)");
            }
            case PHASE_B2 -> {
                abbaB2Raw = snapshotActiveLeg();
                phase = Phase.PHASE_A2;
                phaseElapsedNs = 0L;
                activeLegCount = 0;
                int changedBits = applyConfigWithTransition(
                        new EnabledOverrideConfigView(baseConfigSnapshot(), true)
                );
                armTransitionSettle(changedBits);
                LOGGER.info("[Borealium Bench] Phase 4/4: Borealium ON (A2, settling {} frames, meshWait={})",
                        settleFramesRemaining, waitingForMeshRebuild);
            }
            case PHASE_A2 -> {
                abbaA2Raw = snapshotActiveLeg();
                finishLegacyBenchmark();
            }
            case TRACK_SWEEP, IDLE -> {}
        }
    }

    private void advancePairedTrackPhase() {
        if (phase == Phase.WARMUP) {
            activeTrackIndex = 0;
            activeLegIndex = LEG_A1;
            phase = Phase.TRACK_SWEEP;
            phaseElapsedNs = 0L;
            activeLegCount = 0;
            armSettle(0, 0L);
            PairedPlanItem first = activePlanItems.get(0);
            LOGGER.info("[Borealium Bench-Tracks] Track 1/{} {} leg A1 (warmed up)",
                    activePlanItems.size(), first.id);
            return;
        }

        // Persist the just-completed leg's raw samples (single copy once per leg boundary).
        PairedPlanItem current = activePlanItems.get(activeTrackIndex);
        long[] legData = snapshotActiveLeg();
        switch (activeLegIndex) {
            case LEG_A1 -> current.a1Raw = legData;
            case LEG_B1 -> current.b1Raw = legData;
            case LEG_B2 -> current.b2Raw = legData;
            case LEG_A2 -> current.a2Raw = legData;
            default -> {}
        }

        // Advance to next leg (A1 -> B1 -> B2 -> A2 -> next track A1 -> finish).
        int nextLeg = activeLegIndex + 1;
        int nextTrack = activeTrackIndex;
        if (nextLeg > LEG_A2) {
            nextLeg = LEG_A1;
            nextTrack = activeTrackIndex + 1;
        }

        if (nextTrack >= activePlanItems.size()) {
            finishTrackBenchmark();
            return;
        }

        activeTrackIndex = nextTrack;
        activeLegIndex = nextLeg;
        phaseElapsedNs = 0L;
        activeLegCount = 0;

        PairedPlanItem targetItem = activePlanItems.get(nextTrack);
        BorealiumConfigView nextCfg = configForPairedLeg(
                targetItem, nextLeg, activeTrackOptions.mode(), baseConfigSnapshot()
        );
        int prevBits = BorealiumServices.featureBits;
        boolean configChanged = (prevBits != BorealiumServices.computeFeatureBits(nextCfg));
        int changedBits = applyConfigWithTransition(nextCfg);
        boolean shaderChanged = BenchInvalidationHooks.shaderBitsChanged(0, changedBits);

        // B1 -> B2 has identical config & zero invalidation -> zero settle frames!
        if (!configChanged) {
            armSettle(0, 0L);
        } else {
            armTransitionSettle(changedBits);
        }

        LOGGER.info(
                "[Borealium Bench-Tracks] Track {}/{} {} leg {} (settle={}f/{}ms, shaderFlip={}, meshWait={})",
                nextTrack + 1,
                activePlanItems.size(),
                targetItem.id,
                legName(nextLeg),
                settleFramesRemaining,
                settleTargetNs / 1_000_000L,
                shaderChanged,
                waitingForMeshRebuild
        );
    }

    private long[] snapshotActiveLeg() {
        int n = activeLegCount;
        if (n <= 0) {
            return new long[0];
        }
        return Arrays.copyOf(activeLegBuf, n);
    }

    private void armSettle(int frames, long durationNs) {
        this.settleFramesRemaining = Math.max(0, frames);
        this.settleTargetNs = Math.max(0L, durationNs);
        this.settleElapsedNs = 0L;
        this.waitingForMeshRebuild = false;
        this.meshRebuildWaitElapsedNs = 0L;
        this.meshQuiesceFrames = 0;
        this.meshQuiesceElapsedNs = 0L;
    }

    private void armTransitionSettle(int changedBits) {
        boolean shaderChanged = BenchInvalidationHooks.shaderBitsChanged(0, changedBits);
        if (shaderChanged) {
            armSettle(shaderSettleFramesPerTransition, shaderSettleDurationPerTransitionNs);
        } else {
            armSettle(settleFramesPerTransition, settleDurationPerTransitionNs);
        }
        if (BenchInvalidationHooks.meshRebuildBitsChanged(0, changedBits)) {
            this.waitingForMeshRebuild = true;
            this.meshRebuildWaitElapsedNs = 0L;
            this.meshQuiesceFrames = 0;
            this.meshQuiesceElapsedNs = 0L;
        }
    }

    private void onMeshRebuildWaitTimedOut() {
        LOGGER.warn(
                "[Borealium Bench] Terrain remesh wait timed out after {} ms (quiesced {}/{} frames, {} ms); "
                        + "hold the camera still in a quiet area without active block updates. "
                        + "Proceeding to settle; results may include residual terrain remeshing.",
                this.meshRebuildWaitElapsedNs / 1_000_000L,
                this.meshQuiesceFrames,
                MESH_QUIESCE_MIN_FRAMES,
                this.meshQuiesceElapsedNs / 1_000_000L
        );
        FeedbackSink sink = this.activeSink;
        if (sink != null) {
            sink.sendError(String.format(
                    Locale.ROOT,
                    "[Borealium Bench] Warning: terrain remesh did not settle within %.1fs (hold camera still in a quiet area); results may be noisy.",
                    MAX_MESH_REBUILD_WAIT_NS / 1_000_000_000.0
            ));
        }
    }

    /**
     * Applies {@code nextConfig} to {@link BorealiumServices} and fires selective
     * {@link BenchInvalidationHooks#onTrackTransition(int, int)}.
     *
     * @return XOR bitmask of changed feature bits ({@code prevBits ^ nextBits})
     */
    private int applyConfigWithTransition(BorealiumConfigView nextConfig) {
        int prevBits = BorealiumServices.featureBits;
        BorealiumServices.setConfig(nextConfig);
        int nextBits = BorealiumServices.featureBits;
        int changed = prevBits ^ nextBits;
        if (changed != 0) {
            BenchInvalidationHooks hooks = this.invalidationHooks;
            if (hooks != null) {
                hooks.onTrackTransition(prevBits, nextBits);
            }
        }
        return changed;
    }

    private BorealiumConfigView baseConfigSnapshot() {
        return (savedBaseConfig != null) ? savedBaseConfig : unwrapConfig(BorealiumServices.config());
    }

    private void restoreBaseConfig() {
        if (savedBaseConfig != null) {
            BorealiumConfigView target = savedBaseConfig;
            savedBaseConfig = null;
            applyConfigWithTransition(target);
        }
    }

    private void finishLegacyBenchmark() {
        phase = Phase.IDLE;
        mode = BenchMode.NONE;
        settleFramesRemaining = 0;
        settleElapsedNs = 0L;
        settleTargetNs = 0L;
        waitingForMeshRebuild = false;
        meshRebuildWaitElapsedNs = 0L;
        phaseElapsedNs = 0L;
        activeLegCount = 0;
        restoreBaseConfig();
        BorealiumTelemetryGate.setBenchmarkActive(false);

        FrametimeStats a1 = computeStats(abbaA1Raw);
        FrametimeStats b1 = computeStats(abbaB1Raw);
        FrametimeStats b2 = computeStats(abbaB2Raw);
        FrametimeStats a2 = computeStats(abbaA2Raw);
        FrametimeStats aCombined = computeStatsCombined(abbaA1Raw, abbaA2Raw);
        FrametimeStats bCombined = computeStatsCombined(abbaB1Raw, abbaB2Raw);

        double avgFpsDeltaPct = pctImprovement(aCombined.meanFps(), bCombined.meanFps());
        double low1DeltaPct = pctImprovement(aCombined.onePercentLowFps(), bCombined.onePercentLowFps());
        double low01DeltaPct = pctImprovement(aCombined.pointOnePercentLowFps(), bCombined.pointOnePercentLowFps());
        double p50DeltaMs = aCombined.p50Ms() - bCombined.p50Ms();
        double p99DeltaMs = aCombined.p99Ms() - bCombined.p99Ms();

        Path csvPath = writeCsvReport(
                benchConfigDir, aCombined, bCombined, a1, b1, b2, a2,
                avgFpsDeltaPct, low1DeltaPct, low01DeltaPct, p50DeltaMs, p99DeltaMs
        );

        BenchmarkResult result = new BenchmarkResult(
                aCombined, bCombined, a1, b1, b2, a2,
                avgFpsDeltaPct, low1DeltaPct, low01DeltaPct, p50DeltaMs, p99DeltaMs, csvPath
        );
        this.lastResult = result;

        FeedbackSink sink = activeSink;
        activeSink = null;
        if (sink != null) {
            for (String line : formatSummaryLines(result)) {
                sink.sendInfo(line);
            }
            if (this.meshRebuildTimedOut) {
                sink.sendError("[Borealium Bench] Note: one or more terrain remesh waits timed out; re-run recommended.");
            }
        }
    }

    private void finishTrackBenchmark() {
        TrackBenchOptions opts = (this.activeTrackOptions != null)
                ? this.activeTrackOptions
                : TrackBenchOptions.defaults(TrackBenchMode.ISOLATED, false);
        List<PairedPlanItem> planSnapshot = this.allPlanItems;

        phase = Phase.IDLE;
        mode = BenchMode.NONE;
        settleFramesRemaining = 0;
        settleElapsedNs = 0L;
        settleTargetNs = 0L;
        waitingForMeshRebuild = false;
        meshRebuildWaitElapsedNs = 0L;
        phaseElapsedNs = 0L;
        activeLegCount = 0;
        restoreBaseConfig();
        BorealiumTelemetryGate.setBenchmarkActive(false);

        // First pass: evaluate every track's paired A1/B1/B2/A2 stats and collect LOSS candidates.
        List<TrackBenchEntry> rawEntries = new ArrayList<>(planSnapshot.size());
        List<Track> lossTracks = new ArrayList<>();
        for (PairedPlanItem item : planSnapshot) {
            TrackBenchEntry entry = evaluatePlanItem(item);
            rawEntries.add(entry);
            if (entry.track() != null && entry.verdict().isAutoDisableCandidate()) {
                lossTracks.add(entry.track());
            }
        }

        // Auto-disable ONLY strictly confirmed LOSS tracks (never NOISY/SKIPPED/RESTART_REQUIRED,
        // and never when a mesh-rebuild wait timed out and may have contaminated the run).
        List<Track> autoDisabled = Collections.emptyList();
        if (opts.autoDisable() && !lossTracks.isEmpty()) {
            if (this.meshRebuildTimedOut) {
                LOGGER.warn("Skipping auto-disable for LOSS tracks {} because a terrain remesh wait timed out",
                        lossTracks);
            } else {
                AutoDisableHandler handler = this.autoDisableHandler;
                if (handler != null) {
                    List<Track> persisted = handler.disableTracksAndSave(Collections.unmodifiableList(lossTracks));
                    autoDisabled = (persisted != null) ? List.copyOf(persisted) : Collections.emptyList();
                } else {
                    LOGGER.warn("auto-disable requested for LOSS tracks {} but no AutoDisableHandler is registered",
                            lossTracks);
                }
            }
        }

        // Second pass: stamp autoDisabled=true onto disabled LOSS rows.
        List<TrackBenchEntry> finalEntries = new ArrayList<>(rawEntries.size());
        for (TrackBenchEntry e : rawEntries) {
            boolean disabled = e.track() != null && autoDisabled.contains(e.track());
            if (disabled) {
                finalEntries.add(new TrackBenchEntry(
                        e.id(), e.label(), e.track(), e.capability(), e.verdict(), true,
                        e.aCombined(), e.bCombined(), e.a1(), e.b1(), e.b2(), e.a2(),
                        e.avgFpsDeltaPct(), e.p50DeltaMs(), e.p50DeltaPct(), e.p99DeltaMs(),
                        e.onePercentLowDeltaPct(), e.pointOnePercentLowDeltaPct(),
                        e.jitterDeltaMs(), e.baseDriftPct(), e.legAgreement()
                ));
            } else {
                finalEntries.add(e);
            }
        }

        String stamp = LocalDateTime.now().format(REPORT_TS_FORMAT);
        Path csvPath = writeTrackBenchCsvReport(benchConfigDir, stamp, opts, autoDisabled, finalEntries);
        Path jsonPath = writeTrackBenchJsonReport(benchConfigDir, stamp, opts, autoDisabled, finalEntries);

        TrackBenchResult result = new TrackBenchResult(
                opts.mode(),
                opts.polydiumActive(),
                opts.autoDisable(),
                autoDisabled,
                List.copyOf(finalEntries),
                csvPath,
                jsonPath
        );
        this.lastTrackBenchResult = result;

        FeedbackSink sink = activeSink;
        activeSink = null;
        if (sink != null) {
            for (String line : formatTrackSummaryLines(result)) {
                sink.sendInfo(line);
            }
            if (this.meshRebuildTimedOut) {
                sink.sendError("[Borealium Bench-Tracks] Note: one or more terrain remesh waits timed out; re-run recommended.");
            }
        }
    }

    // ---- Paired A/B/B/A evaluation & drift classification ----

    public static TrackBenchEntry evaluatePairedLegs(
            String id,
            String label,
            Track track,
            TrackCapability capability,
            long[] a1Raw,
            long[] b1Raw,
            long[] b2Raw,
            long[] a2Raw
    ) {
        FrametimeStats a1 = computeStats(a1Raw);
        FrametimeStats b1 = computeStats(b1Raw);
        FrametimeStats b2 = computeStats(b2Raw);
        FrametimeStats a2 = computeStats(a2Raw);
        FrametimeStats aCombined = computeStatsCombined(a1Raw, a2Raw);
        FrametimeStats bCombined = computeStatsCombined(b1Raw, b2Raw);

        double avgFpsDeltaPct = pctImprovement(aCombined.meanFps(), bCombined.meanFps());
        double p50DeltaMs = aCombined.p50Ms() - bCombined.p50Ms();
        double p50DeltaPct = pctReduction(aCombined.p50Ms(), bCombined.p50Ms());
        double p99DeltaMs = aCombined.p99Ms() - bCombined.p99Ms();
        double low1DeltaPct = pctImprovement(aCombined.onePercentLowFps(), bCombined.onePercentLowFps());
        double low01DeltaPct = pctImprovement(aCombined.pointOnePercentLowFps(), bCombined.pointOnePercentLowFps());
        double jitterDeltaMs = aCombined.jitterStddevMs() - bCombined.jitterStddevMs();

        double baseDriftPct = computeBaseDriftPct(b1.meanFps(), b2.meanFps());
        boolean legAgreement = computeLegAgreement(a1.meanFps(), b1.meanFps(), a2.meanFps(), b2.meanFps());
        TrackVerdict verdict = classifyTrack(avgFpsDeltaPct, p50DeltaPct, low1DeltaPct, baseDriftPct, legAgreement);

        return new TrackBenchEntry(
                id,
                label,
                track,
                capability,
                verdict,
                false,
                aCombined,
                bCombined,
                a1,
                b1,
                b2,
                a2,
                avgFpsDeltaPct,
                p50DeltaMs,
                p50DeltaPct,
                p99DeltaMs,
                low1DeltaPct,
                low01DeltaPct,
                jitterDeltaMs,
                baseDriftPct,
                legAgreement
        );
    }

    private static TrackBenchEntry evaluatePlanItem(PairedPlanItem item) {
        if (!item.isExecutable()) {
            return new TrackBenchEntry(
                    item.id,
                    item.label,
                    item.track,
                    item.capability,
                    item.preclassifiedVerdict,
                    false,
                    FrametimeStats.EMPTY,
                    FrametimeStats.EMPTY,
                    FrametimeStats.EMPTY,
                    FrametimeStats.EMPTY,
                    FrametimeStats.EMPTY,
                    FrametimeStats.EMPTY,
                    0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
                    false
            );
        }
        return evaluatePairedLegs(
                item.id,
                item.label,
                item.track,
                item.capability,
                item.a1Raw,
                item.b1Raw,
                item.b2Raw,
                item.a2Raw
        );
    }

    public static double computeBaseDriftPct(double b1MeanFps, double b2MeanFps) {
        double mid = (b1MeanFps + b2MeanFps) * 0.5;
        if (mid <= 0.0) {
            return 0.0;
        }
        return (Math.abs(b1MeanFps - b2MeanFps) / mid) * 100.0;
    }

    public static boolean computeLegAgreement(
            double a1MeanFps,
            double b1MeanFps,
            double a2MeanFps,
            double b2MeanFps
    ) {
        double d1 = a1MeanFps - b1MeanFps;
        double d2 = a2MeanFps - b2MeanFps;
        return Math.signum(d1) == Math.signum(d2);
    }

    /**
     * Classifies a paired {@code A1/B1/B2/A2} track result into {@link TrackVerdict#WIN},
     * {@link TrackVerdict#NEUTRAL}, {@link TrackVerdict#LOSS}, or {@link TrackVerdict#NOISY}.
     */
    public static TrackVerdict classifyTrack(
            double avgFpsDeltaPct,
            double p50DeltaPct,
            double low1DeltaPct,
            double baseDriftPct,
            boolean legAgreement
    ) {
        // High baseline drift invalidates the measurement (never auto-disable on drift).
        if (baseDriftPct >= DRIFT_NOISY_THRESHOLD_PCT) {
            return TrackVerdict.NOISY;
        }

        // Loss candidate: avg FPS < -0.5%, p50 < -0.5%, or 1% low < -2.0%.
        boolean lossTriggered = avgFpsDeltaPct < -DELTA_THRESHOLD_PCT
                || p50DeltaPct < -DELTA_THRESHOLD_PCT
                || low1DeltaPct < -LOW1_LOSS_THRESHOLD_PCT;
        if (lossTriggered) {
            double dominantLossPct = Math.max(
                    Math.max(-avgFpsDeltaPct, -p50DeltaPct),
                    -low1DeltaPct
            );
            if (legAgreement && baseDriftPct < dominantLossPct) {
                return TrackVerdict.LOSS;
            }
            return TrackVerdict.NOISY;
        }

        // Win candidate: avg FPS > +0.5% or p50 > +0.5%.
        boolean winTriggered = avgFpsDeltaPct > DELTA_THRESHOLD_PCT
                || p50DeltaPct > DELTA_THRESHOLD_PCT;
        if (winTriggered) {
            return legAgreement ? TrackVerdict.WIN : TrackVerdict.NOISY;
        }

        // Deadband: |avgFpsDeltaPct| <= 0.5%, |p50DeltaPct| <= 0.5%, |low1DeltaPct| <= 1.0%.
        if (Math.abs(low1DeltaPct) <= LOW1_NEUTRAL_THRESHOLD_PCT) {
            return TrackVerdict.NEUTRAL;
        }
        if (low1DeltaPct > LOW1_NEUTRAL_THRESHOLD_PCT && legAgreement) {
            return TrackVerdict.WIN;
        }
        return TrackVerdict.NOISY;
    }

    private static List<PairedPlanItem> buildTrackSweepPlan(TrackBenchOptions opts) {
        List<PairedPlanItem> plan = new ArrayList<>();
        if (opts.singleTrack() != null) {
            plan.add(planItemForTrack(opts.singleTrack(), opts));
            return plan;
        }
        for (Track track : Track.values()) {
            plan.add(planItemForTrack(track, opts));
        }
        plan.add(new PairedPlanItem("ALL", "All Borealium ON", null, TrackCapability.FULL, null));
        return plan;
    }

    private static PairedPlanItem planItemForTrack(Track track, TrackBenchOptions opts) {
        if (track.capability() == TrackCapability.RESTART_REQUIRED) {
            return new PairedPlanItem(
                    track.name(), track.description(), track, track.capability(), TrackVerdict.RESTART_REQUIRED
            );
        }
        if (track.isStoodDown(opts.polydiumActive(), opts.p2hizWithPolydium())) {
            return new PairedPlanItem(
                    track.name(), track.description(), track, track.capability(), TrackVerdict.SKIPPED_POLYDIUM
            );
        }
        return new PairedPlanItem(track.name(), track.description(), track, track.capability(), null);
    }

    private static BorealiumConfigView configForPairedLeg(
            PairedPlanItem item,
            int legIdx,
            TrackBenchMode benchMode,
            BorealiumConfigView base
    ) {
        boolean isLegA = (legIdx == LEG_A1 || legIdx == LEG_A2);
        if (item.track == null) {
            // Final "ALL" row always compares ALL ON (A) vs ALL OFF (B).
            return new EnabledOverrideConfigView(base, isLegA);
        }
        if (benchMode == TrackBenchMode.ABLATION) {
            // Ablation: A = ALL ON, B = ALL ON minus Track X.
            return isLegA
                    ? new EnabledOverrideConfigView(base, true)
                    : new TrackAblationConfigView(base, item.track);
        }
        // Isolated: A = Track X ONLY ON, B = ALL OFF.
        return isLegA
                ? new TrackIsolationConfigView(base, item.track)
                : new EnabledOverrideConfigView(base, false);
    }

    private static String legName(int legIdx) {
        return switch (legIdx) {
            case LEG_A1 -> "A1";
            case LEG_B1 -> "B1";
            case LEG_B2 -> "B2";
            case LEG_A2 -> "A2";
            default -> "?";
        };
    }

    // ---- Formatting & Reporting (Chat + CSV + JSON) ----

    public static String[] formatSummaryLines(BenchmarkResult r) {
        FrametimeStats a = r.aCombined();
        FrametimeStats b = r.bCombined();
        String pathStr = (r.csvPath() != null) ? r.csvPath().toString() : "(write failed)";
        return new String[] {
                String.format(
                        Locale.ROOT,
                        "[Borealium Bench] A/B/B/A Complete (%d ON vs %d OFF frames)",
                        a.sampleCount(), b.sampleCount()
                ),
                String.format(
                        Locale.ROOT,
                        "  Borealium ON : %.1f avg FPS | 1%% low %.1f | 0.1%% low %.1f | p50 %.2f ms | p99 %.2f ms",
                        a.meanFps(), a.onePercentLowFps(), a.pointOnePercentLowFps(), a.p50Ms(), a.p99Ms()
                ),
                String.format(
                        Locale.ROOT,
                        "  Baseline OFF : %.1f avg FPS | 1%% low %.1f | 0.1%% low %.1f | p50 %.2f ms | p99 %.2f ms",
                        b.meanFps(), b.onePercentLowFps(), b.pointOnePercentLowFps(), b.p50Ms(), b.p99Ms()
                ),
                String.format(
                        Locale.ROOT,
                        "  Delta        : %+.1f%% avg FPS, %+.1f%% 1%% low, %+.2f ms p99 (jitter %.2f vs %.2f ms)",
                        r.avgFpsDeltaPct(), r.onePercentLowDeltaPct(), r.p99DeltaMs(),
                        a.jitterStddevMs(), b.jitterStddevMs()
                ),
                "  Report saved : " + pathStr
        };
    }

    public static List<String> formatTrackSummaryLines(TrackBenchResult r) {
        List<String> lines = new ArrayList<>(r.tracks().size() + 4);
        lines.add(String.format(
                Locale.ROOT,
                "[Borealium Bench-Tracks] Paired A/B/B/A (mode=%s, Polydium=%s)",
                r.mode().cliName(),
                r.polydiumActive() ? "ON" : "OFF"
        ));
        lines.add("Track    | Avg FPS (Δ%)      | Median p50 ms (Δ)     | p99 ms (Δ)         | 1% Low (Δ%)      | Drift | Verdict");
        for (TrackBenchEntry e : r.tracks()) {
            if (e.verdict() == TrackVerdict.SKIPPED_POLYDIUM || e.verdict() == TrackVerdict.RESTART_REQUIRED) {
                lines.add(String.format(
                        Locale.ROOT,
                        "%-8s | %-17s | %-21s | %-18s | %-16s | %-5s | %s",
                        e.id(), "—", "—", "—", "—", "—", e.verdict().label()
                ));
                continue;
            }
            FrametimeStats a = e.aCombined();
            String avgCol = String.format(Locale.ROOT, "%.1f (%+.1f%%)", a.meanFps(), e.avgFpsDeltaPct());
            String p50Col = String.format(Locale.ROOT, "%.3f (%+.3f ms)", a.p50Ms(), e.p50DeltaMs());
            String p99Col = String.format(Locale.ROOT, "%.2f (%+.2f ms)", a.p99Ms(), e.p99DeltaMs());
            String low1Col = String.format(Locale.ROOT, "%.1f (%+.1f%%)", a.onePercentLowFps(), e.onePercentLowDeltaPct());
            String driftCol = String.format(Locale.ROOT, "%.1f%%", e.baseDriftPct());
            String verdictCol = e.verdict().label() + (e.autoDisabled() ? " [auto-disabled]" : "");
            lines.add(String.format(
                    Locale.ROOT,
                    "%-8s | %-17s | %-21s | %-18s | %-16s | %-5s | %s",
                    e.id(), avgCol, p50Col, p99Col, low1Col, driftCol, verdictCol
            ));
        }
        if (r.autoDisableRequested()) {
            if (r.autoDisabledTracks().isEmpty()) {
                lines.add("  Auto-disable : none (0 confirmed LOSS tracks)");
            } else {
                List<String> names = new ArrayList<>(r.autoDisabledTracks().size());
                for (Track t : r.autoDisabledTracks()) {
                    names.add(t.name());
                }
                lines.add("  Auto-disabled: " + String.join(", ", names));
            }
        }
        String csvStr = (r.csvPath() != null) ? r.csvPath().toString() : "(write failed)";
        String jsonStr = (r.jsonPath() != null) ? r.jsonPath().toString() : "(write failed)";
        lines.add("  Reports saved: " + csvStr + " | " + jsonStr);
        return lines;
    }

    private Path writeCsvReport(
            Path configDir,
            FrametimeStats aCombined,
            FrametimeStats bCombined,
            FrametimeStats a1,
            FrametimeStats b1,
            FrametimeStats b2,
            FrametimeStats a2,
            double avgFpsDeltaPct,
            double low1DeltaPct,
            double low01DeltaPct,
            double p50DeltaMs,
            double p99DeltaMs
    ) {
        try {
            Files.createDirectories(configDir);
            String stamp = LocalDateTime.now().format(REPORT_TS_FORMAT);
            Path out = configDir.resolve("borealium-bench-" + stamp + ".csv");
            UmaDetector.refreshActiveGpuName();
            BorealiumMetrics m = BorealiumMetrics.INSTANCE;
            try (BufferedWriter w = Files.newBufferedWriter(out, StandardCharsets.UTF_8)) {
                w.write(String.format(
                        Locale.ROOT,
                        "# borealium_abba soc=%s gpu=%s p_cores=%d e_cores=%d native=%s iris=%s settle_frames=%d mesh_rebuild_timeout=%s%n",
                        sanitizeCsvMeta(m.activeSocName()),
                        sanitizeCsvMeta(m.activeGpuName()),
                        m.pCoreCount(),
                        m.eCoreCount(),
                        m.nativeLoaded(),
                        m.irisShaderPackActive(),
                        settleFramesPerTransition,
                        this.meshRebuildTimedOut
                ));
                w.write("phase,state,samples,mean_fps,one_pct_low_fps,point_one_pct_low_fps,mean_ms,p50_ms,p95_ms,p99_ms,jitter_stddev_ms\n");
                writeCsvRow(w, "A1", "ON", a1);
                writeCsvRow(w, "B1", "OFF", b1);
                writeCsvRow(w, "B2", "OFF", b2);
                writeCsvRow(w, "A2", "ON", a2);
                writeCsvRow(w, "A_COMBINED", "ON", aCombined);
                writeCsvRow(w, "B_COMBINED", "OFF", bCombined);
                w.write(String.format(
                        Locale.ROOT,
                        "# delta avg_fps_pct=%+.2f one_pct_low_pct=%+.2f point_one_pct_low_pct=%+.2f p50_ms=%+.3f p99_ms=%+.3f%n",
                        avgFpsDeltaPct, low1DeltaPct, low01DeltaPct, p50DeltaMs, p99DeltaMs
                ));
            }
            return out;
        } catch (IOException e) {
            LOGGER.warn("Failed to write Borealium benchmark CSV report", e);
            return null;
        }
    }

    private Path writeTrackBenchCsvReport(
            Path configDir,
            String stamp,
            TrackBenchOptions opts,
            List<Track> autoDisabled,
            List<TrackBenchEntry> entries
    ) {
        try {
            Files.createDirectories(configDir);
            Path out = configDir.resolve("borealium-bench-tracks-" + stamp + ".csv");
            UmaDetector.refreshActiveGpuName();
            BorealiumMetrics m = BorealiumMetrics.INSTANCE;
            try (BufferedWriter w = Files.newBufferedWriter(out, StandardCharsets.UTF_8)) {
                w.write(String.format(
                        Locale.ROOT,
                        "# borealium_bench_tracks_abba mode=%s polydium=%s auto_disable=%s auto_disabled=%s soc=%s gpu=%s p_cores=%d e_cores=%d native=%s iris=%s settle_frames=%d settle_ms=%d leg_ms=%d mesh_rebuild_timeout=%s%n",
                        opts.mode().cliName(),
                        opts.polydiumActive(),
                        opts.autoDisable(),
                        autoDisabled.isEmpty() ? "none" : joinTrackNames(autoDisabled),
                        sanitizeCsvMeta(m.activeSocName()),
                        sanitizeCsvMeta(m.activeGpuName()),
                        m.pCoreCount(),
                        m.eCoreCount(),
                        m.nativeLoaded(),
                        m.irisShaderPackActive(),
                        opts.settleMinFrames(),
                        opts.settleDurationNs() / 1_000_000L,
                        opts.legDurationNs() / 1_000_000L,
                        this.meshRebuildTimedOut
                ));
                w.write("track,capability,verdict,auto_disabled,a_samples,b_samples,a_mean_fps,b_mean_fps,avg_fps_delta_pct,a_p50_ms,b_p50_ms,p50_delta_ms,p50_delta_pct,a_p99_ms,b_p99_ms,p99_delta_ms,a_one_pct_low_fps,b_one_pct_low_fps,one_pct_low_delta_pct,a_point_one_pct_low_fps,b_point_one_pct_low_fps,a_jitter_ms,b_jitter_ms,base_drift_pct,leg_agreement,a1_mean_fps,b1_mean_fps,b2_mean_fps,a2_mean_fps\n");
                for (TrackBenchEntry e : entries) {
                    FrametimeStats a = e.aCombined();
                    FrametimeStats b = e.bCombined();
                    w.write(String.format(
                            Locale.ROOT,
                            "%s,%s,%s,%s,%d,%d,%.3f,%.3f,%+.2f,%.4f,%.4f,%+.4f,%+.2f,%.4f,%.4f,%+.4f,%.3f,%.3f,%+.2f,%.3f,%.3f,%.4f,%.4f,%.3f,%s,%.3f,%.3f,%.3f,%.3f%n",
                            e.id(),
                            e.capability() != null ? e.capability().name() : "FULL",
                            e.verdict().name(),
                            e.autoDisabled(),
                            a.sampleCount(),
                            b.sampleCount(),
                            a.meanFps(),
                            b.meanFps(),
                            e.avgFpsDeltaPct(),
                            a.p50Ms(),
                            b.p50Ms(),
                            e.p50DeltaMs(),
                            e.p50DeltaPct(),
                            a.p99Ms(),
                            b.p99Ms(),
                            e.p99DeltaMs(),
                            a.onePercentLowFps(),
                            b.onePercentLowFps(),
                            e.onePercentLowDeltaPct(),
                            a.pointOnePercentLowFps(),
                            b.pointOnePercentLowFps(),
                            a.jitterStddevMs(),
                            b.jitterStddevMs(),
                            e.baseDriftPct(),
                            e.legAgreement(),
                            e.a1().meanFps(),
                            e.b1().meanFps(),
                            e.b2().meanFps(),
                            e.a2().meanFps()
                    ));
                }
            }
            return out;
        } catch (IOException e) {
            LOGGER.warn("Failed to write Borealium track benchmark CSV report", e);
            return null;
        }
    }

    private Path writeTrackBenchJsonReport(
            Path configDir,
            String stamp,
            TrackBenchOptions opts,
            List<Track> autoDisabled,
            List<TrackBenchEntry> entries
    ) {
        try {
            Files.createDirectories(configDir);
            Path out = configDir.resolve("borealium-bench-tracks-" + stamp + ".json");
            BorealiumMetrics m = BorealiumMetrics.INSTANCE;

            JsonObject root = new JsonObject();
            root.addProperty("schemaVersion", 2);
            root.addProperty("timestamp", stamp);
            root.addProperty("mode", opts.mode().cliName());
            root.addProperty("polydiumActive", opts.polydiumActive());
            root.addProperty("autoDisableRequested", opts.autoDisable());
            root.addProperty("meshRebuildTimedOut", this.meshRebuildTimedOut);

            JsonArray disabledArr = new JsonArray();
            for (Track t : autoDisabled) {
                disabledArr.add(t.name());
            }
            root.add("autoDisabledTracks", disabledArr);

            JsonObject hw = new JsonObject();
            hw.addProperty("soc", m.activeSocName());
            hw.addProperty("gpu", m.activeGpuName());
            hw.addProperty("pCores", m.pCoreCount());
            hw.addProperty("eCores", m.eCoreCount());
            hw.addProperty("nativeLoaded", m.nativeLoaded());
            hw.addProperty("irisShaderPackActive", m.irisShaderPackActive());
            root.add("hardware", hw);

            JsonObject cfg = new JsonObject();
            cfg.addProperty("warmupMinFrames", opts.warmupMinFrames());
            cfg.addProperty("warmupDurationMs", opts.warmupDurationNs() / 1_000_000L);
            cfg.addProperty("settleMinFrames", opts.settleMinFrames());
            cfg.addProperty("settleDurationMs", opts.settleDurationNs() / 1_000_000L);
            cfg.addProperty("shaderSettleMinFrames", opts.shaderSettleMinFrames());
            cfg.addProperty("shaderSettleDurationMs", opts.shaderSettleDurationNs() / 1_000_000L);
            cfg.addProperty("legMinFrames", opts.legMinFrames());
            cfg.addProperty("legDurationMs", opts.legDurationNs() / 1_000_000L);
            root.add("protocol", cfg);

            JsonArray tracksArr = new JsonArray();
            for (TrackBenchEntry e : entries) {
                JsonObject obj = new JsonObject();
                obj.addProperty("id", e.id());
                obj.addProperty("label", e.label());
                obj.addProperty("capability", e.capability() != null ? e.capability().name() : "FULL");
                obj.addProperty("verdict", e.verdict().name());
                obj.addProperty("verdictLabel", e.verdict().label());
                obj.addProperty("autoDisabled", e.autoDisabled());
                obj.addProperty("avgFpsDeltaPct", e.avgFpsDeltaPct());
                obj.addProperty("p50DeltaMs", e.p50DeltaMs());
                obj.addProperty("p50DeltaPct", e.p50DeltaPct());
                obj.addProperty("p99DeltaMs", e.p99DeltaMs());
                obj.addProperty("onePercentLowDeltaPct", e.onePercentLowDeltaPct());
                obj.addProperty("pointOnePercentLowDeltaPct", e.pointOnePercentLowDeltaPct());
                obj.addProperty("jitterDeltaMs", e.jitterDeltaMs());
                obj.addProperty("baseDriftPct", e.baseDriftPct());
                obj.addProperty("legAgreement", e.legAgreement());
                obj.add("aCombined", statsToJson(e.aCombined()));
                obj.add("bCombined", statsToJson(e.bCombined()));

                JsonObject legs = new JsonObject();
                legs.add("a1", statsToJson(e.a1()));
                legs.add("b1", statsToJson(e.b1()));
                legs.add("b2", statsToJson(e.b2()));
                legs.add("a2", statsToJson(e.a2()));
                obj.add("legs", legs);

                tracksArr.add(obj);
            }
            root.add("tracks", tracksArr);

            Files.writeString(out, PRETTY_GSON.toJson(root) + "\n", StandardCharsets.UTF_8);
            return out;
        } catch (IOException e) {
            LOGGER.warn("Failed to write Borealium track benchmark JSON report", e);
            return null;
        }
    }

    private static JsonObject statsToJson(FrametimeStats s) {
        JsonObject o = new JsonObject();
        o.addProperty("sampleCount", s.sampleCount());
        o.addProperty("meanFps", s.meanFps());
        o.addProperty("onePercentLowFps", s.onePercentLowFps());
        o.addProperty("pointOnePercentLowFps", s.pointOnePercentLowFps());
        o.addProperty("meanMs", s.meanMs());
        o.addProperty("p50Ms", s.p50Ms());
        o.addProperty("p95Ms", s.p95Ms());
        o.addProperty("p99Ms", s.p99Ms());
        o.addProperty("jitterStddevMs", s.jitterStddevMs());
        return o;
    }

    private static void writeCsvRow(BufferedWriter w, String phaseName, String state, FrametimeStats s) throws IOException {
        w.write(String.format(
                Locale.ROOT,
                "%s,%s,%d,%.3f,%.3f,%.3f,%.4f,%.4f,%.4f,%.4f,%.4f%n",
                phaseName,
                state,
                s.sampleCount(),
                s.meanFps(),
                s.onePercentLowFps(),
                s.pointOnePercentLowFps(),
                s.meanMs(),
                s.p50Ms(),
                s.p95Ms(),
                s.p99Ms(),
                s.jitterStddevMs()
        ));
    }

    private static String joinTrackNames(List<Track> tracks) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < tracks.size(); i++) {
            if (i > 0) sb.append('+');
            sb.append(tracks.get(i).name());
        }
        return sb.toString();
    }

    private static String sanitizeCsvMeta(String raw) {
        if (raw == null || raw.isBlank()) {
            return "unknown";
        }
        return raw.replace(',', '_').replace('\n', '_').replace('\r', '_');
    }

    private static double pctImprovement(double aVal, double bVal) {
        if (bVal <= 0.0) {
            return 0.0;
        }
        return ((aVal - bVal) / bVal) * 100.0;
    }

    private static double pctReduction(double aMs, double bMs) {
        if (bMs <= 0.0) {
            return 0.0;
        }
        return ((bMs - aMs) / bMs) * 100.0;
    }

    // ---- Frametime statistics computation ----

    public static FrametimeStats computeStats(long[] samplesNs) {
        if (samplesNs == null || samplesNs.length == 0) {
            return FrametimeStats.EMPTY;
        }
        return computeStats(samplesNs, samplesNs.length);
    }

    public static FrametimeStats computeStatsCombined(long[] first, long[] second) {
        int n1 = (first != null) ? first.length : 0;
        int n2 = (second != null) ? second.length : 0;
        if (n1 + n2 == 0) {
            return FrametimeStats.EMPTY;
        }
        long[] merged = new long[n1 + n2];
        int valid = 0;
        for (int i = 0; i < n1; i++) {
            if (first[i] > 0L) merged[valid++] = first[i];
        }
        for (int i = 0; i < n2; i++) {
            if (second[i] > 0L) merged[valid++] = second[i];
        }
        return computeStatsInPlace(merged, valid);
    }

    public static FrametimeStats computeStats(long[] samplesNs, int count) {
        if (samplesNs == null || count <= 0) {
            return FrametimeStats.EMPTY;
        }
        int limit = Math.min(count, samplesNs.length);
        long[] copy = new long[limit];
        int valid = 0;
        for (int i = 0; i < limit; i++) {
            long v = samplesNs[i];
            if (v > 0L) {
                copy[valid++] = v;
            }
        }
        return computeStatsInPlace(copy, valid);
    }

    private static FrametimeStats computeStatsInPlace(long[] buf, int n) {
        if (n <= 0) {
            return FrametimeStats.EMPTY;
        }

        double totalNs = 0.0;
        for (int i = 0; i < n; i++) {
            long v = buf[i];
            if (v <= 0L) {
                v = 1L;
                buf[i] = 1L;
            }
            totalNs += v;
        }

        double meanNs = totalNs / n;
        double meanMs = meanNs / 1_000_000.0;
        double meanFps = (totalNs > 0.0) ? ((n * 1_000_000_000.0) / totalNs) : 0.0;

        double jitterStddevMs = 0.0;
        if (n > 1) {
            double sqSum = 0.0;
            for (int i = 0; i < n; i++) {
                double diffMs = (buf[i] / 1_000_000.0) - meanMs;
                sqSum += diffMs * diffMs;
            }
            jitterStddevMs = Math.sqrt(sqSum / n);
        }

        Arrays.sort(buf, 0, n);
        double p50Ms = percentileMs(buf, n, 0.50);
        double p95Ms = percentileMs(buf, n, 0.95);
        double p99Ms = percentileMs(buf, n, 0.99);
        double onePctLowFps = tailLowFps(buf, n, 0.01);
        double pointOnePctLowFps = tailLowFps(buf, n, 0.001);

        return new FrametimeStats(
                n,
                meanFps,
                onePctLowFps,
                pointOnePctLowFps,
                meanMs,
                p50Ms,
                p95Ms,
                p99Ms,
                jitterStddevMs
        );
    }

    private static double percentileMs(long[] sortedNs, int n, double p) {
        if (n == 1) {
            return sortedNs[0] / 1_000_000.0;
        }
        double pos = p * (n - 1);
        int lo = (int) Math.floor(pos);
        int hi = Math.min(n - 1, lo + 1);
        double frac = pos - lo;
        double ns = sortedNs[lo] * (1.0 - frac) + sortedNs[hi] * frac;
        return ns / 1_000_000.0;
    }

    private static double tailLowFps(long[] sortedNs, int n, double tailFraction) {
        int k = Math.max(1, (int) Math.ceil(n * tailFraction));
        if (k > n) {
            k = n;
        }
        double sumNs = 0.0;
        for (int i = n - k; i < n; i++) {
            sumNs += sortedNs[i];
        }
        return sumNs > 0.0 ? ((k * 1_000_000_000.0) / sumNs) : 0.0;
    }

    private static BorealiumConfigView unwrapConfig(BorealiumConfigView view) {
        BorealiumConfigView cur = (view != null) ? view : BorealiumConfigView.DEFAULT;
        while (true) {
            if (cur instanceof EnabledOverrideConfigView wrapper) {
                cur = wrapper.delegate;
            } else if (cur instanceof TrackIsolationConfigView wrapper) {
                cur = wrapper.delegate;
            } else if (cur instanceof TrackAblationConfigView wrapper) {
                cur = wrapper.delegate;
            } else {
                break;
            }
        }
        return cur;
    }

    // ---- Config views for full-stack, isolated, and ablation legs ----

    private record EnabledOverrideConfigView(BorealiumConfigView delegate, boolean enabledOverride)
            implements BorealiumConfigView {
        @Override public boolean enabled() { return enabledOverride; }
        @Override public boolean tbdrShaderOpt() { return enabledOverride && delegate.tbdrShaderOpt(); }
        @Override public boolean fastNearestSampling() { return enabledOverride && delegate.fastNearestSampling(); }
        @Override public boolean fp16ShaderMath() { return enabledOverride && delegate.fp16ShaderMath(); }
        @Override public boolean earlyFragmentTests() { return enabledOverride && delegate.earlyFragmentTests(); }
        @Override public boolean neonQuadOptimizer() { return enabledOverride && delegate.neonQuadOptimizer(); }
        @Override public boolean greedyQuadMerging() { return enabledOverride && delegate.greedyQuadMerging(); }
        @Override public boolean umaZeroCopyStaging() { return enabledOverride && delegate.umaZeroCopyStaging(); }
        @Override public int stagingRingMiB() { return delegate.stagingRingMiB(); }
        @Override public boolean frontToBackSorting() { return enabledOverride && delegate.frontToBackSorting(); }
        @Override public boolean tightAabbCulling() { return enabledOverride && delegate.tightAabbCulling(); }
        @Override public boolean vulkanHiZCulling() { return enabledOverride && delegate.vulkanHiZCulling(); }
        @Override public boolean indirectBatchConsolidation() { return enabledOverride && delegate.indirectBatchConsolidation(); }
        @Override public boolean pCoreThreadPinning() { return enabledOverride && delegate.pCoreThreadPinning(); }
        @Override public int chunkBuilderThreadsOverride() { return enabledOverride ? delegate.chunkBuilderThreadsOverride() : 0; }
        @Override public boolean entityParticleOpt() { return enabledOverride && delegate.entityParticleOpt(); }
        @Override public boolean f3TelemetryOverlay() { return delegate.f3TelemetryOverlay(); }
        @Override public boolean phase2VulkanOpt() { return enabledOverride && delegate.phase2VulkanOpt(); }
        @Override public boolean phase2UmaOpt() { return enabledOverride && delegate.phase2UmaOpt(); }
        @Override public boolean phase2SchedOpt() { return enabledOverride && delegate.phase2SchedOpt(); }
        @Override public boolean phase2SoftwareHiZ() { return enabledOverride && delegate.phase2SoftwareHiZ(); }
        @Override public boolean phase2ShaderOpt() { return enabledOverride && delegate.phase2ShaderOpt(); }
        @Override public boolean terrainSpirvOpt() { return enabledOverride && delegate.terrainSpirvOpt(); }
        @Override public boolean innerLeafSolidDemotion() { return enabledOverride && delegate.innerLeafSolidDemotion(); }
        @Override public boolean circularRenderDistance() { return enabledOverride && delegate.circularRenderDistance(); }
        @Override public boolean nativeCommandStream() { return enabledOverride && delegate.nativeCommandStream(); }
        @Override public boolean uncappedWaylandPresent() { return enabledOverride && delegate.uncappedWaylandPresent(); }
        @Override public boolean asyncSwapchainPresent() { return enabledOverride && delegate.asyncSwapchainPresent(); }
    }

    private record TrackIsolationConfigView(BorealiumConfigView delegate, Track track)
            implements BorealiumConfigView {
        @Override public boolean enabled() { return true; }
        @Override public boolean tbdrShaderOpt() { return track == Track.T2; }
        @Override public boolean fastNearestSampling() { return track == Track.T2 && delegate.fastNearestSampling(); }
        @Override public boolean fp16ShaderMath() { return track == Track.T2 || (track == Track.P2SHADER && delegate.fp16ShaderMath()); }
        @Override public boolean earlyFragmentTests() { return track == Track.T2; }
        @Override public boolean neonQuadOptimizer() { return track == Track.T3; }
        @Override public boolean greedyQuadMerging() { return track == Track.T3 && delegate.greedyQuadMerging(); }
        @Override public boolean umaZeroCopyStaging() { return track == Track.T4; }
        @Override public int stagingRingMiB() { return delegate.stagingRingMiB(); }
        @Override public boolean frontToBackSorting() { return track == Track.T5; }
        @Override public boolean tightAabbCulling() { return track == Track.T5; }
        @Override public boolean vulkanHiZCulling() { return track == Track.T6; }
        @Override public boolean indirectBatchConsolidation() { return track == Track.T7; }
        @Override public boolean pCoreThreadPinning() { return track == Track.T1; }
        @Override public int chunkBuilderThreadsOverride() { return track == Track.T1 ? delegate.chunkBuilderThreadsOverride() : 0; }
        @Override public boolean entityParticleOpt() { return track == Track.T8; }
        @Override public boolean f3TelemetryOverlay() { return delegate.f3TelemetryOverlay(); }
        @Override public boolean phase2VulkanOpt() { return track == Track.P2VK; }
        @Override public boolean phase2UmaOpt() { return track == Track.P2UMA; }
        @Override public boolean phase2SchedOpt() { return track == Track.P2SCHED; }
        @Override public boolean phase2SoftwareHiZ() { return track == Track.P2HIZ; }
        @Override public boolean phase2ShaderOpt() { return track == Track.P2SHADER; }
        @Override public boolean terrainSpirvOpt() { return track == Track.P2SHADER && delegate.terrainSpirvOpt(); }
        @Override public boolean innerLeafSolidDemotion() { return track == Track.T3 && delegate.innerLeafSolidDemotion(); }
        @Override public boolean circularRenderDistance() { return track == Track.T5 && delegate.circularRenderDistance(); }
        @Override public boolean nativeCommandStream() { return track == Track.P2VK && delegate.nativeCommandStream(); }
        @Override public boolean uncappedWaylandPresent() { return track == Track.P2VK && delegate.uncappedWaylandPresent(); }
        @Override public boolean asyncSwapchainPresent() { return track == Track.P2VK && delegate.asyncSwapchainPresent(); }
    }

    /**
     * Leave-one-out config view for {@link TrackBenchMode#ABLATION}: enables all Borealium tracks
     * from {@code delegate} EXCEPT {@code excludedTrack}.
     */
    private record TrackAblationConfigView(BorealiumConfigView delegate, Track excludedTrack)
            implements BorealiumConfigView {
        @Override public boolean enabled() { return true; }
        @Override public boolean tbdrShaderOpt() { return excludedTrack != Track.T2 && delegate.tbdrShaderOpt(); }
        @Override public boolean fastNearestSampling() { return excludedTrack != Track.T2 && delegate.fastNearestSampling(); }
        @Override public boolean fp16ShaderMath() {
            if (excludedTrack == Track.T2) {
                return delegate.phase2ShaderOpt() && delegate.fp16ShaderMath();
            }
            if (excludedTrack == Track.P2SHADER) {
                return delegate.tbdrShaderOpt() && delegate.fp16ShaderMath();
            }
            return delegate.fp16ShaderMath();
        }
        @Override public boolean earlyFragmentTests() { return excludedTrack != Track.T2 && delegate.earlyFragmentTests(); }
        @Override public boolean neonQuadOptimizer() { return excludedTrack != Track.T3 && delegate.neonQuadOptimizer(); }
        @Override public boolean greedyQuadMerging() { return excludedTrack != Track.T3 && delegate.greedyQuadMerging(); }
        @Override public boolean umaZeroCopyStaging() { return excludedTrack != Track.T4 && delegate.umaZeroCopyStaging(); }
        @Override public int stagingRingMiB() { return delegate.stagingRingMiB(); }
        @Override public boolean frontToBackSorting() { return excludedTrack != Track.T5 && delegate.frontToBackSorting(); }
        @Override public boolean tightAabbCulling() { return excludedTrack != Track.T5 && delegate.tightAabbCulling(); }
        @Override public boolean vulkanHiZCulling() { return excludedTrack != Track.T6 && delegate.vulkanHiZCulling(); }
        @Override public boolean indirectBatchConsolidation() { return excludedTrack != Track.T7 && delegate.indirectBatchConsolidation(); }
        @Override public boolean pCoreThreadPinning() { return excludedTrack != Track.T1 && delegate.pCoreThreadPinning(); }
        @Override public int chunkBuilderThreadsOverride() { return excludedTrack != Track.T1 ? delegate.chunkBuilderThreadsOverride() : 0; }
        @Override public boolean entityParticleOpt() { return excludedTrack != Track.T8 && delegate.entityParticleOpt(); }
        @Override public boolean f3TelemetryOverlay() { return delegate.f3TelemetryOverlay(); }
        @Override public boolean phase2VulkanOpt() { return excludedTrack != Track.P2VK && delegate.phase2VulkanOpt(); }
        @Override public boolean phase2UmaOpt() { return excludedTrack != Track.P2UMA && delegate.phase2UmaOpt(); }
        @Override public boolean phase2SchedOpt() { return excludedTrack != Track.P2SCHED && delegate.phase2SchedOpt(); }
        @Override public boolean phase2SoftwareHiZ() { return excludedTrack != Track.P2HIZ && delegate.phase2SoftwareHiZ(); }
        @Override public boolean phase2ShaderOpt() { return excludedTrack != Track.P2SHADER && delegate.phase2ShaderOpt(); }
        @Override public boolean terrainSpirvOpt() { return excludedTrack != Track.P2SHADER && delegate.terrainSpirvOpt(); }
        @Override public boolean innerLeafSolidDemotion() { return excludedTrack != Track.T3 && delegate.innerLeafSolidDemotion(); }
        @Override public boolean circularRenderDistance() { return excludedTrack != Track.T5 && delegate.circularRenderDistance(); }
        @Override public boolean nativeCommandStream() { return excludedTrack != Track.P2VK && delegate.nativeCommandStream(); }
        @Override public boolean uncappedWaylandPresent() { return excludedTrack != Track.P2VK && delegate.uncappedWaylandPresent(); }
        @Override public boolean asyncSwapchainPresent() { return excludedTrack != Track.P2VK && delegate.asyncSwapchainPresent(); }
    }
}
