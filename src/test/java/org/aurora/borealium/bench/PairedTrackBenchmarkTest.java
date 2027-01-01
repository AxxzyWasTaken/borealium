package org.aurora.borealium.bench;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.bench.BorealiumBenchmark.FeedbackSink;
import org.aurora.borealium.bench.BorealiumBenchmark.Phase;
import org.aurora.borealium.bench.BorealiumBenchmark.Track;
import org.aurora.borealium.bench.BorealiumBenchmark.TrackBenchEntry;
import org.aurora.borealium.bench.BorealiumBenchmark.TrackBenchMode;
import org.aurora.borealium.bench.BorealiumBenchmark.TrackBenchOptions;
import org.aurora.borealium.bench.BorealiumBenchmark.TrackBenchResult;
import org.aurora.borealium.bench.BorealiumBenchmark.TrackVerdict;
import org.aurora.borealium.telemetry.BorealiumTelemetryGate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class PairedTrackBenchmarkTest {

    private BorealiumConfigView originalConfig;

    @BeforeEach
    void setUp() {
        originalConfig = BorealiumServices.config();
        BorealiumTelemetryGate.resetForTests();
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumBenchmark.INSTANCE.resetForTests();
    }

    @AfterEach
    void tearDown() {
        BorealiumBenchmark.INSTANCE.resetForTests();
        BorealiumTelemetryGate.resetForTests();
        BorealiumServices.setConfig(originalConfig);
    }

    @Test
    void pairedAbbaMathAndDriftVerdictClassification() {
        // 1. Clean WIN: A = 1.0 ms (1000 FPS), B = 1.1 ms (~909.1 FPS) -> +10% FPS, 0% drift, legs agree
        long[] aWin = filled(200, 1_000_000L);
        long[] bWin = filled(200, 1_100_000L);
        TrackBenchEntry win = BorealiumBenchmark.evaluatePairedLegs(
                "T2", "TBDR Shaders", Track.T2, Track.T2.capability(),
                aWin, bWin, bWin, aWin
        );
        assertEquals(TrackVerdict.WIN, win.verdict());
        assertFalse(win.verdict().isAutoDisableCandidate());
        assertTrue(win.legAgreement());
        assertEquals(0.0, win.baseDriftPct(), 1e-6);
        assertEquals(10.0, win.avgFpsDeltaPct(), 1e-3);
        assertEquals(-0.1, win.p50DeltaMs(), 1e-6);
        assertTrue(win.p50DeltaPct() > 9.0);
        assertEquals(1000.0, win.aCombined().meanFps(), 1e-3);
        assertEquals(1000.0, win.aCombined().onePercentLowFps(), 1e-3);
        assertEquals(1000.0, win.aCombined().pointOnePercentLowFps(), 1e-3);
        assertEquals(0.0, win.aCombined().jitterStddevMs(), 1e-6);

        // 2. Clean NEUTRAL: identical 1.0 ms across all legs
        long[] same = filled(200, 1_000_000L);
        TrackBenchEntry neutral = BorealiumBenchmark.evaluatePairedLegs(
                "T4", "UMA", Track.T4, Track.T4.capability(),
                same, same, same, same
        );
        assertEquals(TrackVerdict.NEUTRAL, neutral.verdict());
        assertFalse(neutral.verdict().isAutoDisableCandidate());
        assertEquals(0.0, neutral.avgFpsDeltaPct(), 1e-6);
        assertEquals(0.0, neutral.baseDriftPct(), 1e-6);

        // 3. Clean LOSS: A = 1.1 ms (909.1 FPS), B = 1.0 ms (1000 FPS) -> -9.09% FPS, 0% drift, legs agree
        TrackBenchEntry loss = BorealiumBenchmark.evaluatePairedLegs(
                "T5", "Cull", Track.T5, Track.T5.capability(),
                bWin, aWin, aWin, bWin
        );
        assertEquals(TrackVerdict.LOSS, loss.verdict());
        assertTrue(loss.verdict().isAutoDisableCandidate());
        assertTrue(loss.legAgreement());
        assertTrue(loss.avgFpsDeltaPct() < -9.0);
        assertEquals(0.1, loss.p50DeltaMs(), 1e-6);

        // 4. NOISY due to high baseline drift (B1=1000 FPS, B2=950 FPS -> ~5.1% drift >= 1.5%)
        long[] b2Drifted = filled(200, 1_052_632L); // ~950 FPS
        TrackBenchEntry driftedLoss = BorealiumBenchmark.evaluatePairedLegs(
                "T5", "Cull", Track.T5, Track.T5.capability(),
                bWin, aWin, b2Drifted, bWin
        );
        assertEquals(TrackVerdict.NOISY, driftedLoss.verdict());
        assertFalse(driftedLoss.verdict().isAutoDisableCandidate(), "NEVER auto-disable on NOISY drift!");
        assertTrue(driftedLoss.baseDriftPct() >= BorealiumBenchmark.DRIFT_NOISY_THRESHOLD_PCT);

        // 5. NOISY due to disagreeing legs (A1 faster than B1, A2 slower than B2)
        long[] a1Fast = filled(200, 950_000L);   // 1052.6 FPS > 1000
        long[] a2Slow = filled(200, 1_200_000L); // 833.3 FPS < 1000 -> pooled mean looks like a LOSS!
        TrackBenchEntry disagree = BorealiumBenchmark.evaluatePairedLegs(
                "T7", "Batch", Track.T7, Track.T7.capability(),
                a1Fast, aWin, aWin, a2Slow
        );
        assertFalse(disagree.legAgreement());
        assertEquals(TrackVerdict.NOISY, disagree.verdict());
        assertFalse(disagree.verdict().isAutoDisableCandidate(), "NEVER auto-disable when legs disagree!");

        // 6. NOISY when drift (1.2%) exceeds regression magnitude (-1.0%) even though drift < 1.5%
        assertEquals(
                TrackVerdict.NOISY,
                BorealiumBenchmark.classifyTrack(-1.0, -1.0, -1.0, 1.2, true)
        );
        // LOSS when drift (0.4%) < regression magnitude (-1.0%) and legs agree
        assertEquals(
                TrackVerdict.LOSS,
                BorealiumBenchmark.classifyTrack(-1.0, -1.0, -1.0, 0.4, true)
        );
    }

    @Test
    void isolatedModeUnderPolydiumSkipsStoodDownTracksRunsSilentHudInvalidatesSelectivelyAndAutoDisablesLossOnly(
            @TempDir Path tempDir
    ) throws Exception {
        BorealiumBenchmark bench = new BorealiumBenchmark();
        AtomicInteger terrainResets = new AtomicInteger();
        AtomicInteger shaderInvalidations = new AtomicInteger();
        AtomicInteger vulkanResets = new AtomicInteger();
        List<String> shaderInvalidatedTransitions = new ArrayList<>();
        List<String> vulkanResetTransitions = new ArrayList<>();

        bench.setInvalidationHooks(new BenchInvalidationHooks() {
            @Override
            public void resetTerrainAndBatchCaches(int prevBits, int nextBits) {
                terrainResets.incrementAndGet();
            }

            @Override
            public void invalidateShaderPipelines(int prevBits, int nextBits) {
                shaderInvalidations.incrementAndGet();
                shaderInvalidatedTransitions.add(prevBits + "->" + nextBits);
            }

            @Override
            public void resetVulkanFastPathState(int prevBits, int nextBits) {
                vulkanResets.incrementAndGet();
                vulkanResetTransitions.add(prevBits + "->" + nextBits);
            }
        });

        List<Track> disabledByCallback = new ArrayList<>();
        bench.setAutoDisableHandler(lossTracks -> {
            disabledByCallback.addAll(lossTracks);
            return List.copyOf(lossTracks);
        });

        List<String> chatInfo = new ArrayList<>();
        List<String> chatErrors = new ArrayList<>();
        FeedbackSink sink = new FeedbackSink() {
            @Override public void sendInfo(String message) { chatInfo.add(message); }
            @Override public void sendError(String message) { chatErrors.add(message); }
        };

        // Polydium=ON, auto-disable=true, short hybrid settle/leg windows for fast test execution
        TrackBenchOptions opts = new TrackBenchOptions(
                TrackBenchMode.ISOLATED,
                true,
                null,
                4, 4_000_000L,   // warmup: >=4f & >=4ms
                3, 3_000_000L,   // settle: >=3f & >=3ms
                5, 5_000_000L,   // shader settle: >=5f & >=5ms
                10, 10_000_000L, // leg: >=10f & >=10ms
                true,            // polydiumActive = ON
                false            // p2hizWithPolydium = false
        );

        assertTrue(bench.startTrackBenchmark(tempDir, sink, opts));
        assertEquals(Phase.WARMUP, bench.currentPhase());
        assertTrue(BorealiumTelemetryGate.TELEMETRY_ACTIVE, "Telemetry gate must activate during bench");
        assertEquals(1, chatInfo.size(), "Only the initial start message may be sent before completion");

        // Synthetic per-track frame durations (in ns):
        // Baseline B = 2_000_000 ns (500 FPS)
        // T2 = WIN (1_600_000 ns = 625 FPS, +25%)
        // T4 = NEUTRAL (2_000_000 ns = 500 FPS, 0%)
        // T5 = LOSS (2_500_000 ns = 400 FPS, -20%) -> MUST be auto-disabled!
        // T7 = NOISY (A1 fast 1_500_000 ns, A2 slow 3_000_000 ns -> legs disagree) -> MUST NOT be auto-disabled!
        // T8 = WIN (1_800_000 ns)
        // P2SCHED = LOSS (2_400_000 ns) -> MUST be auto-disabled!
        // P2SHADER = WIN (1_700_000 ns)
        // ALL = WIN (1_400_000 ns)
        Map<String, Integer> seenTrackAVisits = new HashMap<>();

        int guard = 0;
        while (bench.currentPhase() != Phase.IDLE && guard++ < 50_000) {
            // Silent HUD guarantee: NO chat messages during warmup or TRACK_SWEEP!
            assertEquals(1, chatInfo.size(), "Chat HUD must stay completely silent during measurement");

            long frameNs = pickIsolatedSyntheticFrameNs(bench, seenTrackAVisits);
            bench.onFrameDurationNs(frameNs);
        }

        assertEquals(Phase.IDLE, bench.currentPhase(), "Sweep must finish cleanly");
        assertFalse(BorealiumTelemetryGate.TELEMETRY_ACTIVE, "Telemetry gate must deactivate on completion");
        assertSame(originalConfig, BorealiumServices.config(), "Original config must be restored");
        assertTrue(chatErrors.isEmpty());
        assertTrue(chatInfo.size() > 5, "Final summary table must be emitted once at completion");

        TrackBenchResult result = bench.lastTrackBenchResult();
        assertNotNull(result);
        assertEquals(TrackBenchMode.ISOLATED, result.mode());
        assertTrue(result.polydiumActive());
        assertTrue(result.autoDisableRequested());

        // Check verdicts for every single track row
        assertEquals(TrackVerdict.RESTART_REQUIRED, findEntry(result, "T1").verdict());
        assertEquals(TrackVerdict.RESTART_REQUIRED, findEntry(result, "T3").verdict());
        assertEquals(TrackVerdict.SKIPPED_POLYDIUM, findEntry(result, "T6").verdict());
        assertEquals(TrackVerdict.SKIPPED_POLYDIUM, findEntry(result, "P2VK").verdict());
        assertEquals(TrackVerdict.SKIPPED_POLYDIUM, findEntry(result, "P2UMA").verdict());
        assertEquals(TrackVerdict.SKIPPED_POLYDIUM, findEntry(result, "P2HIZ").verdict());

        TrackBenchEntry t2 = findEntry(result, "T2");
        assertEquals(TrackVerdict.WIN, t2.verdict());
        assertEquals(25.0, t2.avgFpsDeltaPct(), 1e-2);
        assertFalse(t2.autoDisabled());

        TrackBenchEntry t4 = findEntry(result, "T4");
        assertEquals(TrackVerdict.NEUTRAL, t4.verdict());
        assertFalse(t4.autoDisabled());

        TrackBenchEntry t5 = findEntry(result, "T5");
        assertEquals(TrackVerdict.LOSS, t5.verdict());
        assertTrue(t5.autoDisabled());

        TrackBenchEntry t7 = findEntry(result, "T7");
        assertEquals(TrackVerdict.NOISY, t7.verdict());
        assertFalse(t7.autoDisabled(), "NOISY track must NEVER be auto-disabled");

        TrackBenchEntry p2sched = findEntry(result, "P2SCHED");
        assertEquals(TrackVerdict.LOSS, p2sched.verdict());
        assertTrue(p2sched.autoDisabled());

        TrackBenchEntry p2shader = findEntry(result, "P2SHADER");
        assertEquals(TrackVerdict.WIN, p2shader.verdict());

        TrackBenchEntry all = findEntry(result, "ALL");
        assertEquals(TrackVerdict.WIN, all.verdict());

        // Auto-disable callback must receive ONLY strictly confirmed LOSS tracks (T5 and P2SCHED)
        assertEquals(List.of(Track.T5, Track.P2SCHED), disabledByCallback);
        assertEquals(List.of(Track.T5, Track.P2SCHED), result.autoDisabledTracks());

        // Selective invalidation verification:
        // P2VK was skipped under Polydium; BIT_P2_VULKAN only flips on initial DEFAULT->T2 and ALL row (4 transitions)
        assertEquals(4, vulkanResets.get(), "P2VK skipped; Vulkan reset only on initial exit and ALL row");
        for (String transition : vulkanResetTransitions) {
            String[] parts = transition.split("->");
            int prev = Integer.parseInt(parts[0]);
            int next = Integer.parseInt(parts[1]);
            assertTrue(((prev ^ next) & BenchInvalidationHooks.VULKAN_STATE_MASK) != 0,
                    "Vulkan reset fired without BIT_P2_VULKAN flip: " + transition);
        }
        assertTrue(terrainResets.get() > 0, "Terrain/batch tracks must trigger terrain cache resets");
        // Shader invalidations ONLY when shader bits actually flip (initial T2, T2 A1->B1, B2->A2, A2->T4,
        // P2SCHED->P2SHADER, P2SHADER A1->B1, B2->A2, A2->ALL, ALL A1->B1, B2->A2, finish restore)
        for (String transition : shaderInvalidatedTransitions) {
            String[] parts = transition.split("->");
            int prev = Integer.parseInt(parts[0]);
            int next = Integer.parseInt(parts[1]);
            assertTrue(BenchInvalidationHooks.shaderBitsChanged(prev, next),
                    "Shader invalidation fired without shader bit flip: " + transition);
        }

        // Verify CSV report exists and has paired columns + verdicts
        assertNotNull(result.csvPath());
        assertTrue(Files.exists(result.csvPath()));
        assertTrue(result.csvPath().getFileName().toString().startsWith("borealium-bench-tracks-"));
        assertTrue(result.csvPath().getFileName().toString().endsWith(".csv"));
        String csv = Files.readString(result.csvPath());
        assertTrue(csv.contains("borealium_bench_tracks_abba"));
        assertTrue(csv.contains("mode=isolated"));
        assertTrue(csv.contains("polydium=true"));
        assertTrue(csv.contains("auto_disabled=T5+P2SCHED"));
        assertTrue(csv.contains("T5,FULL,LOSS,true,"));
        assertTrue(csv.contains("T7,FULL,NOISY,false,"));
        assertTrue(csv.contains("P2VK,PARTIAL,SKIPPED_POLYDIUM,false,"));
        assertTrue(csv.contains("T1,RESTART_REQUIRED,RESTART_REQUIRED,false,"));

        // Verify JSON report exists, parses cleanly, and includes raw per-leg A1/B1/B2/A2 stats
        assertNotNull(result.jsonPath());
        assertTrue(Files.exists(result.jsonPath()));
        assertTrue(result.jsonPath().getFileName().toString().endsWith(".json"));
        JsonObject root = JsonParser.parseString(Files.readString(result.jsonPath())).getAsJsonObject();
        assertEquals(2, root.get("schemaVersion").getAsInt());
        assertEquals("isolated", root.get("mode").getAsString());
        assertTrue(root.get("polydiumActive").getAsBoolean());
        assertTrue(root.get("autoDisableRequested").getAsBoolean());
        JsonArray disabledJson = root.getAsJsonArray("autoDisabledTracks");
        assertEquals(2, disabledJson.size());
        assertEquals("T5", disabledJson.get(0).getAsString());
        assertEquals("P2SCHED", disabledJson.get(1).getAsString());

        JsonObject t2Json = findJsonTrack(root.getAsJsonArray("tracks"), "T2");
        assertEquals("WIN", t2Json.get("verdict").getAsString());
        assertTrue(t2Json.get("legAgreement").getAsBoolean());
        JsonObject t2Legs = t2Json.getAsJsonObject("legs");
        assertTrue(t2Legs.has("a1") && t2Legs.has("b1") && t2Legs.has("b2") && t2Legs.has("a2"));
        assertEquals(625.0, t2Legs.getAsJsonObject("a1").get("meanFps").getAsDouble(), 1e-2);
        assertEquals(500.0, t2Legs.getAsJsonObject("b1").get("meanFps").getAsDouble(), 1e-2);
        assertEquals(500.0, t2Legs.getAsJsonObject("b2").get("meanFps").getAsDouble(), 1e-2);
        assertEquals(625.0, t2Legs.getAsJsonObject("a2").get("meanFps").getAsDouble(), 1e-2);

        // Verify summary table formatting contains p50, p99, drift, [auto-disabled], SKIPPED, RESTART_REQUIRED
        String joinedSummary = String.join("\n", chatInfo);
        assertTrue(joinedSummary.contains("Median p50 ms"));
        assertTrue(joinedSummary.contains("LOSS [auto-disabled]"));
        assertTrue(joinedSummary.contains("NOISY (retry)"));
        assertTrue(joinedSummary.contains("SKIPPED (Polydium)"));
        assertTrue(joinedSummary.contains("RESTART_REQUIRED"));
    }

    @Test
    void ablationModeMeasuresLeaveOneOutDeltasWithZeroShaderInvalidationForNonShaderTrack(@TempDir Path tempDir) {
        BorealiumBenchmark bench = new BorealiumBenchmark();
        AtomicInteger shaderInvalidations = new AtomicInteger();
        AtomicInteger terrainResets = new AtomicInteger();

        bench.setInvalidationHooks(new BenchInvalidationHooks() {
            @Override
            public void resetTerrainAndBatchCaches(int prevBits, int nextBits) {
                terrainResets.incrementAndGet();
            }

            @Override
            public void invalidateShaderPipelines(int prevBits, int nextBits) {
                shaderInvalidations.incrementAndGet();
            }
        });

        // Single-track ABLATION for T7: A = ALL ON (with T7), B = ALL ON minus T7
        TrackBenchOptions opts = new TrackBenchOptions(
                TrackBenchMode.ABLATION,
                false,
                Track.T7,
                2, 2_000_000L,
                2, 2_000_000L,
                4, 4_000_000L,
                10, 10_000_000L,
                true,
                false
        );

        assertTrue(bench.startTrackBenchmark(tempDir, null, opts));
        boolean sawLegAWithAllOn = false;
        boolean sawLegBWithoutT7Only = false;

        int guard = 0;
        while (bench.currentPhase() != Phase.IDLE && guard++ < 5_000) {
            BorealiumConfigView cfg = BorealiumServices.config();
            assertTrue(cfg.enabled(), "In ablation mode, master enabled stays ON for both A and B");
            assertTrue(cfg.tbdrShaderOpt(), "T2 stays ON throughout T7 ablation");
            assertTrue(cfg.frontToBackSorting(), "T5 stays ON throughout T7 ablation");

            long frameNs;
            if (cfg.indirectBatchConsolidation()) {
                sawLegAWithAllOn = true;
                frameNs = 1_500_000L; // ALL ON = 666.7 FPS
            } else {
                sawLegBWithoutT7Only = true;
                frameNs = 2_000_000L; // ALL minus T7 = 500 FPS
            }
            bench.onFrameDurationNs(frameNs);
        }

        assertTrue(sawLegAWithAllOn);
        assertTrue(sawLegBWithoutT7Only);
        assertEquals(0, shaderInvalidations.get(),
                "Ablating non-shader track T7 must NEVER invalidate shader pipelines");
        assertTrue(terrainResets.get() >= 2, "T7 flip must trigger terrain/batch cache resets");

        TrackBenchResult result = bench.lastTrackBenchResult();
        assertNotNull(result);
        assertEquals(TrackBenchMode.ABLATION, result.mode());
        assertEquals(1, result.tracks().size());
        TrackBenchEntry t7 = result.tracks().get(0);
        assertEquals("T7", t7.id());
        assertEquals(TrackVerdict.WIN, t7.verdict());
        assertEquals(33.333, t7.avgFpsDeltaPct(), 0.05);
    }

    @Test
    void lockFreeLegBufferCapsCleanlyAt65536SamplesWithoutOverflow(@TempDir Path tempDir) {
        BorealiumBenchmark bench = new BorealiumBenchmark();
        bench.setInvalidationHooks(BenchInvalidationHooks.NOOP);

        // Configure a very long leg duration (120 s) so the 65,536 sample buffer hard cap triggers transition
        TrackBenchOptions opts = new TrackBenchOptions(
                TrackBenchMode.ISOLATED,
                false,
                Track.T7,
                0, 1L,
                0, 0L,
                0, 0L,
                1, 120_000_000_000L,
                true,
                false
        );

        assertTrue(bench.startTrackBenchmark(tempDir, null, opts));
        // 1 frame completes warmup
        bench.onFrameDurationNs(1_000_000L);
        assertEquals(Phase.TRACK_SWEEP, bench.currentPhase());

        // Feed 4 legs * 65,536 frames (1 ms each = 65.536 s < 120 s -> cap ends each leg cleanly!)
        for (int leg = 0; leg < 4; leg++) {
            for (int f = 0; f < BorealiumBenchmark.LEG_BUFFER_CAPACITY; f++) {
                bench.onFrameDurationNs(1_000_000L);
            }
        }

        assertEquals(Phase.IDLE, bench.currentPhase());
        TrackBenchResult result = bench.lastTrackBenchResult();
        assertNotNull(result);
        TrackBenchEntry t7 = result.tracks().get(0);
        assertEquals(BorealiumBenchmark.LEG_BUFFER_CAPACITY, t7.a1().sampleCount());
        assertEquals(BorealiumBenchmark.LEG_BUFFER_CAPACITY, t7.b1().sampleCount());
        assertEquals(BorealiumBenchmark.LEG_BUFFER_CAPACITY, t7.b2().sampleCount());
        assertEquals(BorealiumBenchmark.LEG_BUFFER_CAPACITY, t7.a2().sampleCount());
        assertEquals(BorealiumBenchmark.LEG_BUFFER_CAPACITY * 2, t7.aCombined().sampleCount());
    }

    @Test
    void standaloneEnvironmentExecutesPolydiumConflictingTracksAndReportsImmediateRestartRequired(@TempDir Path tempDir) {
        BorealiumBenchmark bench = new BorealiumBenchmark();
        bench.setInvalidationHooks(BenchInvalidationHooks.NOOP);

        // Single-track RESTART_REQUIRED finishes immediately without hanging in TRACK_SWEEP
        TrackBenchOptions t1Opts = new TrackBenchOptions(
                TrackBenchMode.ISOLATED, false, Track.T1,
                1, 1L, 0, 0L, 0, 0L, 1, 1L, false, false
        );
        assertTrue(bench.startTrackBenchmark(tempDir, null, t1Opts));
        assertEquals(Phase.IDLE, bench.currentPhase());
        assertEquals(TrackVerdict.RESTART_REQUIRED, bench.lastTrackBenchResult().tracks().get(0).verdict());

        // Single-track P2VK with polydiumActive=false actually runs paired A/B/B/A
        AtomicInteger vkResets = new AtomicInteger();
        bench.setInvalidationHooks(new BenchInvalidationHooks() {
            @Override
            public void resetVulkanFastPathState(int prevBits, int nextBits) {
                vkResets.incrementAndGet();
            }
        });
        TrackBenchOptions p2vkOpts = new TrackBenchOptions(
                TrackBenchMode.ISOLATED, false, Track.P2VK,
                1, 1_000_000L, 1, 1_000_000L, 1, 1_000_000L, 5, 5_000_000L, false, false
        );
        assertTrue(bench.startTrackBenchmark(tempDir, null, p2vkOpts));
        int guard = 0;
        while (bench.currentPhase() != Phase.IDLE && guard++ < 5_000) {
            long ns = BorealiumServices.hasFeature(BorealiumServices.BIT_P2_VULKAN) ? 1_000_000L : 1_200_000L;
            bench.onFrameDurationNs(ns);
        }
        assertEquals(Phase.IDLE, bench.currentPhase());
        assertEquals(TrackVerdict.WIN, bench.lastTrackBenchResult().tracks().get(0).verdict());
        assertTrue(vkResets.get() >= 2, "P2VK flips must invoke resetVulkanFastPathState");
    }

    private static long pickIsolatedSyntheticFrameNs(
            BorealiumBenchmark bench,
            Map<String, Integer> seenTrackAVisits
    ) {
        if (bench.currentPhase() == Phase.WARMUP || bench.settleFramesRemaining() > 0) {
            // Throw huge 50 ms recompile spikes during warmup/settle to prove they are discarded!
            return 50_000_000L;
        }
        int bits = BorealiumServices.featureBits;
        if ((bits & BorealiumServices.BIT_ENABLED) == 0) {
            return 2_000_000L; // Baseline B: 500 FPS
        }
        // ALL ON has multiple track bits set simultaneously
        if ((bits & BorealiumServices.BIT_TBDR_SHADER_OPT) != 0
                && (bits & BorealiumServices.BIT_INDIRECT_BATCH) != 0) {
            return 1_400_000L; // ALL: WIN
        }
        if ((bits & BorealiumServices.BIT_TBDR_SHADER_OPT) != 0) {
            return 1_600_000L; // T2: WIN (+25%)
        }
        if ((bits & BorealiumServices.BIT_UMA_ZERO_COPY) != 0) {
            return 2_000_000L; // T4: NEUTRAL (0%)
        }
        if ((bits & BorealiumServices.BIT_FRONT_TO_BACK) != 0) {
            return 2_500_000L; // T5: LOSS (-20%)
        }
        if ((bits & BorealiumServices.BIT_INDIRECT_BATCH) != 0) {
            // T7: A1 fast (1.5 ms), A2 slow (3.0 ms) -> disagreeing legs = NOISY!
            // Count transitions into T7 A legs using activeLegSampleCount == 0
            if (bench.activeLegSampleCount() == 0) {
                seenTrackAVisits.merge("T7", 1, Integer::sum);
            }
            return seenTrackAVisits.getOrDefault("T7", 1) == 1 ? 1_500_000L : 3_000_000L;
        }
        if ((bits & BorealiumServices.BIT_ENTITY_PARTICLE_OPT) != 0) {
            return 1_800_000L; // T8: WIN
        }
        if ((bits & BorealiumServices.BIT_P2_SCHED) != 0) {
            return 2_400_000L; // P2SCHED: LOSS
        }
        if ((bits & BorealiumServices.BIT_P2_SHADER) != 0) {
            return 1_700_000L; // P2SHADER: WIN
        }
        return 2_000_000L;
    }

    private static TrackBenchEntry findEntry(TrackBenchResult result, String id) {
        return result.tracks().stream()
                .filter(e -> id.equals(e.id()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing track entry: " + id));
    }

    private static JsonObject findJsonTrack(JsonArray arr, String id) {
        for (JsonElement el : arr) {
            JsonObject obj = el.getAsJsonObject();
            if (id.equals(obj.get("id").getAsString())) {
                return obj;
            }
        }
        throw new AssertionError("Missing JSON track: " + id);
    }

    private static long[] filled(int count, long valueNs) {
        long[] arr = new long[count];
        Arrays.fill(arr, valueNs);
        return arr;
    }
}
