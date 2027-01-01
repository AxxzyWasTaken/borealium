package org.aurora.borealium.telemetry;

import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.bench.BorealiumBenchmark;
import org.aurora.borealium.bench.BorealiumBenchmark.BenchmarkResult;
import org.aurora.borealium.bench.BorealiumBenchmark.FeedbackSink;
import org.aurora.borealium.bench.BorealiumBenchmark.FrametimeStats;
import org.aurora.borealium.bench.BorealiumBenchmark.Phase;
import org.aurora.borealium.bench.BorealiumBenchmark.Track;
import org.aurora.borealium.bench.BorealiumBenchmark.TrackBenchEntry;
import org.aurora.borealium.bench.BorealiumBenchmark.TrackBenchMode;
import org.aurora.borealium.bench.BorealiumBenchmark.TrackBenchOptions;
import org.aurora.borealium.bench.BorealiumBenchmark.TrackBenchResult;
import org.aurora.borealium.bench.BorealiumBenchmark.TrackVerdict;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BorealiumBenchmarkStateMachineTest {

    private BorealiumConfigView originalConfig;

    @BeforeEach
    void setUp() {
        originalConfig = BorealiumServices.config();
        BorealiumTelemetryGate.resetForTests();
        BorealiumBenchmark.INSTANCE.resetForTests();
    }

    @AfterEach
    void tearDown() {
        BorealiumBenchmark.INSTANCE.resetForTests();
        BorealiumTelemetryGate.resetForTests();
        BorealiumServices.setConfig(originalConfig);
    }

    @Test
    void abbaStateMachineTransitionsDeltasAndCsvOutput(@TempDir Path tempDir) throws Exception {
        BorealiumBenchmark bench = new BorealiumBenchmark();
        List<String> infoLogs = new ArrayList<>();
        List<String> errorLogs = new ArrayList<>();
        FeedbackSink sink = new FeedbackSink() {
            @Override public void sendInfo(String message) { infoLogs.add(message); }
            @Override public void sendError(String message) { errorLogs.add(message); }
        };

        long warmupNs = 200_000_000L;
        long phaseNs = 500_000_000L;
        long nowNs = 10_000_000_000L;

        assertTrue(bench.startBenchmark(tempDir, sink, warmupNs, phaseNs, nowNs));
        assertEquals(Phase.WARMUP, bench.currentPhase());
        assertTrue(BorealiumServices.config().enabled());

        // Reject concurrent benchmark start
        assertFalse(bench.startBenchmark(tempDir, sink, warmupNs, phaseNs, nowNs));
        assertFalse(errorLogs.isEmpty());

        // Warmup frames (slow 50 ms) MUST be discarded from A and B stats
        nowNs = feedFrames(bench, nowNs, warmupNs, 50_000_000L);
        assertEquals(Phase.PHASE_A1, bench.currentPhase());
        assertTrue(BorealiumServices.config().enabled(), "A1 must have Borealium ON");

        // Phase A1: 5 ms frames (200 FPS)
        nowNs = feedFrames(bench, nowNs, phaseNs, 5_000_000L);
        assertEquals(Phase.PHASE_B1, bench.currentPhase());
        assertFalse(BorealiumServices.config().enabled(), "B1 must have Borealium OFF");
        assertEquals(BorealiumBenchmark.DEFAULT_SETTLE_FRAMES, bench.settleFramesRemaining());
        assertTrue(BorealiumBenchmark.DEFAULT_SETTLE_FRAMES >= 30 && BorealiumBenchmark.DEFAULT_SETTLE_FRAMES <= 40);

        // Simulate severe 150 ms shader/pipeline recompile spikes during the B1 settle window;
        // every settle frame MUST be discarded and must NOT advance B1's timer or pollute B1 stats.
        nowNs = feedCount(bench, nowNs, BorealiumBenchmark.DEFAULT_SETTLE_FRAMES, 150_000_000L);
        assertEquals(0, bench.settleFramesRemaining());
        assertEquals(Phase.PHASE_B1, bench.currentPhase());

        // Phase B1: 10 ms frames (100 FPS)
        nowNs = feedFrames(bench, nowNs, phaseNs, 10_000_000L);
        assertEquals(Phase.PHASE_B2, bench.currentPhase());
        assertEquals(0, bench.settleFramesRemaining(), "B1 -> B2 has no config switch so needs 0 settle frames");
        assertFalse(BorealiumServices.config().enabled(), "B2 must have Borealium OFF");

        // Phase B2: 10 ms frames (100 FPS)
        nowNs = feedFrames(bench, nowNs, phaseNs, 10_000_000L);
        assertEquals(Phase.PHASE_A2, bench.currentPhase());
        assertTrue(BorealiumServices.config().enabled(), "A2 must have Borealium ON");
        assertEquals(BorealiumBenchmark.DEFAULT_SETTLE_FRAMES, bench.settleFramesRemaining());

        // Simulate 150 ms recompile spikes during A2 settle window -> MUST be excluded from A2 stats!
        nowNs = feedCount(bench, nowNs, BorealiumBenchmark.DEFAULT_SETTLE_FRAMES, 150_000_000L);
        assertEquals(0, bench.settleFramesRemaining());
        assertEquals(Phase.PHASE_A2, bench.currentPhase());

        // Phase A2: 5 ms frames (200 FPS) -> finishes benchmark
        feedFrames(bench, nowNs, phaseNs, 5_000_000L);
        assertEquals(Phase.IDLE, bench.currentPhase());
        assertSame(originalConfig, BorealiumServices.config(), "Original config must be restored");

        BenchmarkResult result = bench.lastResult();
        assertNotNull(result);
        assertEquals(200.0, result.aCombined().meanFps(), 1e-3);
        assertEquals(100.0, result.bCombined().meanFps(), 1e-3);
        assertEquals(5.0, result.a2().p99Ms(), 1e-3, "Settle-window recompile spikes must not pollute A2 p99");
        assertEquals(10.0, result.b1().p99Ms(), 1e-3, "Settle-window recompile spikes must not pollute B1 p99");
        assertEquals(100.0, result.avgFpsDeltaPct(), 1e-3);
        assertEquals(100.0, result.onePercentLowDeltaPct(), 1e-3);
        assertEquals(-5.0, result.p99DeltaMs(), 1e-3);

        assertNotNull(result.csvPath());
        assertTrue(Files.exists(result.csvPath()));
        String csv = Files.readString(result.csvPath());
        assertTrue(csv.contains("settle_frames=" + BorealiumBenchmark.DEFAULT_SETTLE_FRAMES));
        assertTrue(csv.contains("phase,state,samples,mean_fps,one_pct_low_fps,point_one_pct_low_fps,mean_ms,p50_ms,p95_ms,p99_ms,jitter_stddev_ms"));
        assertTrue(csv.contains("A1,ON,"));
        assertTrue(csv.contains("B1,OFF,"));
        assertTrue(csv.contains("B2,OFF,"));
        assertTrue(csv.contains("A2,ON,"));
        assertTrue(csv.contains("A_COMBINED,ON,"));
        assertTrue(csv.contains("B_COMBINED,OFF,"));

        assertTrue(infoLogs.stream().anyMatch(l -> l.contains("+100.0% avg FPS") && l.contains("-5.00 ms p99")));
    }

    @Test
    void idleFastPathRecordsRingSamplesOnlyWhenTelemetryActive() {
        BorealiumBenchmark bench = new BorealiumBenchmark();
        assertEquals(Phase.IDLE, bench.currentPhase());

        // Zero-overhead gate OFF -> skips ring recording completely
        assertFalse(BorealiumTelemetryGate.TELEMETRY_ACTIVE);
        for (int i = 0; i < 64; i++) {
            bench.onFrameDurationNs(8_000_000L);
        }
        assertEquals(0, bench.ringSampleCount());

        // Gate ON -> records lock-free ring samples cleanly
        BorealiumTelemetryGate.setProfilingEnabled(true);
        for (int i = 0; i < 64; i++) {
            bench.onFrameDurationNs(8_000_000L);
        }
        assertEquals(64, bench.ringSampleCount());
        FrametimeStats stats = bench.snapshotLiveStats();
        assertEquals(64, stats.sampleCount());
        assertEquals(125.0, stats.meanFps(), 1e-3);
        assertEquals(8.0, stats.p50Ms(), 1e-3);
    }

    @Test
    void isolateTrackSwitchesSingleTrackAndRestoresCleanly(@TempDir Path tempDir) {
        BorealiumBenchmark bench = new BorealiumBenchmark();
        List<String> info = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        FeedbackSink sink = new FeedbackSink() {
            @Override public void sendInfo(String message) { info.add(message); }
            @Override public void sendError(String message) { errors.add(message); }
        };

        assertTrue(bench.isolateTrack("t2", sink));
        assertEquals(Track.T2, bench.activeIsolatedTrack());
        BorealiumConfigView t2 = BorealiumServices.config();
        assertTrue(t2.enabled());
        assertTrue(t2.tbdrShaderOpt());
        assertFalse(t2.neonQuadOptimizer());
        assertFalse(t2.umaZeroCopyStaging());
        assertFalse(t2.frontToBackSorting());
        assertFalse(t2.tightAabbCulling());
        assertFalse(t2.vulkanHiZCulling());
        assertFalse(t2.indirectBatchConsolidation());
        assertFalse(t2.pCoreThreadPinning());
        assertFalse(t2.entityParticleOpt());

        // Track 6 alias enables Hi-Z only (even though default preset has it OFF)
        assertTrue(bench.isolateTrack("hiz", sink));
        assertEquals(Track.T6, bench.activeIsolatedTrack());
        assertTrue(BorealiumServices.config().vulkanHiZCulling());
        assertFalse(BorealiumServices.config().tbdrShaderOpt());
        assertFalse(BorealiumServices.config().frontToBackSorting());

        // Track 5 enables both frontToBackSorting and tightAabbCulling only
        assertTrue(bench.isolateTrack("t5", sink));
        assertTrue(BorealiumServices.config().frontToBackSorting());
        assertTrue(BorealiumServices.config().tightAabbCulling());
        assertFalse(BorealiumServices.config().vulkanHiZCulling());
        assertFalse(BorealiumServices.config().indirectBatchConsolidation());

        // Track 8 enables entityParticleOpt only
        assertTrue(bench.isolateTrack("t8", sink));
        assertTrue(BorealiumServices.config().entityParticleOpt());
        assertFalse(BorealiumServices.config().tbdrShaderOpt());

        // Baseline OFF
        assertTrue(bench.isolateTrack("off", sink));
        assertNull(bench.activeIsolatedTrack());
        assertFalse(BorealiumServices.config().enabled());

        // Invalid track name
        assertFalse(bench.isolateTrack("t99", sink));
        assertFalse(errors.isEmpty());

        // Reset restores exact original config instance
        assertTrue(bench.isolateTrack("reset", sink));
        assertNull(bench.activeIsolatedTrack());
        assertSame(originalConfig, BorealiumServices.config());

        // Blocked while benchmark active
        assertTrue(bench.startBenchmark(tempDir, sink, 1_000_000_000L, 1_000_000_000L, 1_000L));
        assertFalse(bench.isolateTrack("t2", sink));
        assertTrue(bench.cancelBenchmark(sink));
        assertSame(originalConfig, BorealiumServices.config());
    }

    @Test
    void trackBenchmarkSweepMeasuresEveryTrackPairedAbbaAndWritesCsvAndJson(@TempDir Path tempDir) throws Exception {
        BorealiumBenchmark bench = new BorealiumBenchmark();
        List<String> info = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        FeedbackSink sink = new FeedbackSink() {
            @Override public void sendInfo(String message) { info.add(message); }
            @Override public void sendError(String message) { errors.add(message); }
        };

        TrackBenchOptions opts = new TrackBenchOptions(
                TrackBenchMode.ISOLATED,
                false,
                null,
                2, 50_000_000L,
                4, 0L,
                4, 0L,
                10, 100_000_000L,
                false,
                false
        );

        assertTrue(bench.startTrackBenchmark(tempDir, sink, opts));
        assertEquals(Phase.WARMUP, bench.currentPhase());

        int guard = 0;
        while (bench.currentPhase() != Phase.IDLE && guard++ < 50_000) {
            if (bench.currentPhase() == Phase.WARMUP || bench.settleFramesRemaining() > 0) {
                bench.onFrameDurationNs(20_000_000L);
                continue;
            }
            int bits = BorealiumServices.featureBits;
            long frameNs;
            if ((bits & BorealiumServices.BIT_ENABLED) == 0) {
                frameNs = 10_000_000L; // Baseline OFF: 100 FPS
            } else if ((bits & BorealiumServices.BIT_TBDR_SHADER_OPT) != 0
                    && (bits & BorealiumServices.BIT_INDIRECT_BATCH) != 0) {
                frameNs = 4_000_000L; // ALL ON: 250 FPS (+150%)
            } else if ((bits & BorealiumServices.BIT_FRONT_TO_BACK) != 0) {
                frameNs = 5_000_000L; // T5: 200 FPS (+100%)
            } else if ((bits & BorealiumServices.BIT_UMA_ZERO_COPY) != 0
                    || (bits & BorealiumServices.BIT_VULKAN_HIZ) != 0) {
                frameNs = 10_000_000L; // T4, T6: 100 FPS (0% NEUTRAL)
            } else {
                frameNs = 8_000_000L; // Other tracks: 125 FPS (+25% WIN)
            }
            bench.onFrameDurationNs(frameNs);
        }

        assertEquals(Phase.IDLE, bench.currentPhase());
        assertSame(originalConfig, BorealiumServices.config());
        assertTrue(errors.isEmpty());

        TrackBenchResult result = bench.lastTrackBenchResult();
        assertNotNull(result);
        assertEquals(14, result.tracks().size(), "13 Track enums + ALL row");

        TrackBenchEntry t1 = result.tracks().stream().filter(e -> "T1".equals(e.id())).findFirst().orElseThrow();
        assertEquals(TrackVerdict.RESTART_REQUIRED, t1.verdict());
        TrackBenchEntry t3 = result.tracks().stream().filter(e -> "T3".equals(e.id())).findFirst().orElseThrow();
        assertEquals(TrackVerdict.RESTART_REQUIRED, t3.verdict());

        TrackBenchEntry t5 = result.tracks().stream().filter(e -> "T5".equals(e.id())).findFirst().orElseThrow();
        assertEquals(TrackVerdict.WIN, t5.verdict());
        assertEquals(200.0, t5.stats().meanFps(), 1e-3);
        assertEquals(100.0, t5.avgFpsDeltaPct(), 1e-3);
        assertEquals(-5.0, t5.p99DeltaMs(), 1e-3);

        TrackBenchEntry all = result.tracks().stream().filter(e -> "ALL".equals(e.id())).findFirst().orElseThrow();
        assertEquals(TrackVerdict.WIN, all.verdict());
        assertEquals(250.0, all.stats().meanFps(), 1e-3);
        assertEquals(150.0, all.avgFpsDeltaPct(), 1e-3);

        assertNotNull(result.csvPath());
        assertTrue(Files.exists(result.csvPath()));
        assertNotNull(result.jsonPath());
        assertTrue(Files.exists(result.jsonPath()));
        String csv = Files.readString(result.csvPath());
        assertTrue(csv.contains("borealium_bench_tracks_abba"));
        assertTrue(csv.contains("T2,"));
        assertTrue(csv.contains("T5,"));
        assertTrue(csv.contains("T8,"));
        assertTrue(csv.contains("P2VK,"));
        assertTrue(csv.contains("P2UMA,"));
        assertTrue(csv.contains("P2SCHED,"));
        assertTrue(csv.contains("P2HIZ,"));
        assertTrue(csv.contains("P2SHADER,"));
        assertTrue(csv.contains("ALL,"));
    }

    @Test
    void cancelAndToggleRestoreConfigCleanly(@TempDir Path tempDir) {
        BorealiumBenchmark bench = new BorealiumBenchmark();
        List<String> logs = new ArrayList<>();
        FeedbackSink sink = new FeedbackSink() {
            @Override public void sendInfo(String message) { logs.add(message); }
            @Override public void sendError(String message) { logs.add(message); }
        };

        assertFalse(bench.cancelBenchmark(sink));

        assertTrue(bench.startBenchmark(tempDir, sink, 2_000_000_000L, 5_000_000_000L, 1_000L));
        assertEquals(Phase.WARMUP, bench.currentPhase());

        assertTrue(bench.cancelBenchmark(sink));
        assertEquals(Phase.IDLE, bench.currentPhase());
        assertSame(originalConfig, BorealiumServices.config());

        boolean toggled = bench.toggleEnabled();
        assertEquals(!originalConfig.enabled(), toggled);
        assertEquals(toggled, BorealiumServices.config().enabled());

        boolean toggledBack = bench.toggleEnabled();
        assertEquals(originalConfig.enabled(), toggledBack);
        assertSame(originalConfig, BorealiumServices.config());
    }

    private static long feedFrames(BorealiumBenchmark bench, long startNs, long durationNs, long frameNs) {
        long t = startNs;
        long end = startNs + durationNs;
        while (t < end) {
            t += frameNs;
            bench.onFrameDurationNs(frameNs, t);
        }
        return t;
    }

    private static long feedCount(BorealiumBenchmark bench, long startNs, int count, long frameNs) {
        long t = startNs;
        for (int i = 0; i < count; i++) {
            t += frameNs;
            bench.onFrameDurationNs(frameNs, t);
        }
        return t;
    }
}
