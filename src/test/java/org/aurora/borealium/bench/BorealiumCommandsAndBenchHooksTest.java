package org.aurora.borealium.bench;

import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.resources.Identifier;
import org.aurora.borealium.api.BorealiumServices;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link BorealiumCommands} Brigadier ambiguity-free registration/parsing and
 * {@link BenchInvalidationHooks} Mojang {@link PipelineCache} flushing.
 */
final class BorealiumCommandsAndBenchHooksTest {

    @Test
    void borealiumCommandTreeRegistersWithZeroBrigadierAmbiguities() {
        CommandDispatcher<FabricClientCommandSource> dispatcher = new CommandDispatcher<>();
        dispatcher.register(BorealiumCommands.buildRootCommand());

        List<String> ambiguities = new ArrayList<>();
        dispatcher.findAmbiguities((parent, child, sibling, inputs) ->
                ambiguities.add(parent.getName() + ": " + child.getName() + " <-> " + sibling.getName() + " on " + inputs));

        assertTrue(ambiguities.isEmpty(), "Expected zero Brigadier ambiguities, found: " + ambiguities);

        // Verify all existing command forms parse cleanly to an executable command
        String[] validCommands = {
                "borealium bench",
                "borealium bench cancel",
                "borealium bench-tracks",
                "borealium bench-tracks cancel",
                "borealium bench-tracks auto-disable",
                "borealium bench-tracks isolated",
                "borealium bench-tracks isolated auto-disable",
                "borealium bench-tracks ablation",
                "borealium bench-tracks ablation auto-disable",
                "borealium bench-tracks marginal",
                "borealium bench-tracks marginal auto-disable",
                "borealium bench-tracks p2shader",
                "borealium bench-tracks p2shader auto-disable",
                "borealium bench-tracks p2shader isolated",
                "borealium bench-tracks p2shader isolated auto-disable",
                "borealium bench-tracks p2shader ablation",
                "borealium bench-tracks p2shader ablation auto-disable",
                "borealium bench-tracks oit marginal auto-disable",
                "borealium isolate p2shader",
                "borealium isolate reset",
                "borealium status",
                "borealium toggle"
        };
        for (String cmd : validCommands) {
            ParseResults<FabricClientCommandSource> parsed = dispatcher.parse(cmd, null);
            assertTrue(parsed.getExceptions().isEmpty(), "Unexpected parse error for '" + cmd + "': " + parsed.getExceptions());
            assertNotNull(parsed.getContext().getCommand(), "Expected executable command for '" + cmd + "'");
        }
    }

    @Test
    void benchTracksArgumentParserHandlesAllModesTracksAliasesAndErrors() {
        var def = BorealiumCommands.parseBenchTracksArgs(null, null, null);
        assertFalse(def.isError());
        assertFalse(def.cancel());
        assertNull(def.track());
        assertEquals(BorealiumBenchmark.TrackBenchMode.ISOLATED, def.mode());
        assertFalse(def.autoDisable());

        var cancel = BorealiumCommands.parseBenchTracksArgs("cancel", null, null);
        assertFalse(cancel.isError());
        assertTrue(cancel.cancel());

        var autoOnly = BorealiumCommands.parseBenchTracksArgs("auto-disable", null, null);
        assertFalse(autoOnly.isError());
        assertEquals(BorealiumBenchmark.TrackBenchMode.ISOLATED, autoOnly.mode());
        assertTrue(autoOnly.autoDisable());
        assertNull(autoOnly.track());

        var ablAuto = BorealiumCommands.parseBenchTracksArgs("marginal", "auto-disable", null);
        assertFalse(ablAuto.isError());
        assertEquals(BorealiumBenchmark.TrackBenchMode.ABLATION, ablAuto.mode());
        assertTrue(ablAuto.autoDisable());
        assertNull(ablAuto.track());

        var singleTrack = BorealiumCommands.parseBenchTracksArgs("P2SHADER", "ablation", "auto-disable");
        assertFalse(singleTrack.isError());
        assertEquals(BorealiumBenchmark.Track.P2SHADER, singleTrack.track());
        assertEquals(BorealiumBenchmark.TrackBenchMode.ABLATION, singleTrack.mode());
        assertTrue(singleTrack.autoDisable());

        var singleTrackAuto = BorealiumCommands.parseBenchTracksArgs("oit", "auto-disable", null);
        assertFalse(singleTrackAuto.isError());
        assertEquals(BorealiumBenchmark.Track.P2SHADER, singleTrackAuto.track());
        assertEquals(BorealiumBenchmark.TrackBenchMode.ISOLATED, singleTrackAuto.mode());
        assertTrue(singleTrackAuto.autoDisable());

        assertTrue(BorealiumCommands.parseBenchTracksArgs("bogus", null, null).isError());
        assertTrue(BorealiumCommands.parseBenchTracksArgs("cancel", "extra", null).isError());
        assertTrue(BorealiumCommands.parseBenchTracksArgs("isolated", "bogus", null).isError());
        assertTrue(BorealiumCommands.parseBenchTracksArgs("t2", "bogus", null).isError());
        assertTrue(BorealiumCommands.parseBenchTracksArgs("t2", "isolated", "bogus").isError());
    }

    @Test
    void flushPipelineCachesClearsBothCachesDeduplicatesAndClosesCompiledPipelines() {
        PipelineCache current = new PipelineCache(null, null);
        PipelineCache fallback = new PipelineCache(null, null);

        RenderPipeline p1 = dummyPipeline("minecraft:test_oit_composite");
        RenderPipeline p2 = dummyPipeline("minecraft:test_entity");
        RenderPipeline p3 = dummyPipeline("minecraft:test_fallback_gui");

        AtomicInteger closedCount = new AtomicInteger();
        StubCompiledPipeline c1 = new StubCompiledPipeline(closedCount);
        StubCompiledPipeline c2 = new StubCompiledPipeline(closedCount);
        StubCompiledPipeline c3 = new StubCompiledPipeline(closedCount);

        current.insert(p1, c1);
        current.insert(p2, c2);
        fallback.insert(p3, c3);

        // Flushing two distinct caches clears both and closes every compiled pipeline once
        assertEquals(2, BenchInvalidationHooks.flushPipelineCaches(current, fallback));
        assertEquals(3, closedCount.get());
        assertTrue(c1.isClosed());
        assertTrue(c2.isClosed());
        assertTrue(c3.isClosed());

        // Deduplicating when current == fallback clears only once
        StubCompiledPipeline c4 = new StubCompiledPipeline(closedCount);
        current.insert(p1, c4);
        assertEquals(1, BenchInvalidationHooks.flushPipelineCaches(current, current));
        assertEquals(4, closedCount.get());
        assertTrue(c4.isClosed());

        // Null caches are tolerated safely
        assertEquals(0, BenchInvalidationHooks.flushPipelineCaches(null, null));
        assertEquals(1, BenchInvalidationHooks.flushPipelineCaches(current, null));

        // DEFAULT hook handles shader bit flips cleanly even in headless test JVM
        assertDoesNotThrow(() -> BenchInvalidationHooks.DEFAULT.onTrackTransition(
                BorealiumServices.BIT_ENABLED,
                BorealiumServices.BIT_ENABLED | BorealiumServices.BIT_P2_SHADER
        ));
    }

    @Test
    void benchmarkHoldsSettlingUntilTerrainCompleteAfterMeshRebuildTransition() {
        BorealiumBenchmark bench = new BorealiumBenchmark();
        bench.resetForTests();
        bench.setInvalidationHooks(BenchInvalidationHooks.NOOP);

        List<String> errors = new ArrayList<>();
        BorealiumBenchmark.FeedbackSink sink = new BorealiumBenchmark.FeedbackSink() {
            @Override public void sendInfo(String message) {}
            @Override public void sendError(String message) { errors.add(message); }
        };

        var state = new java.util.concurrent.atomic.AtomicReference<>(BorealiumBenchmark.MeshRebuildState.IDLE);
        bench.setMeshRebuildStateSupplier(state::get);

        // Start ON/OFF A/B/B/A benchmark with default config (BIT_INNER_LEAF_SOLID enabled -> flips at A1->B1)
        BorealiumServices.setConfig(org.aurora.borealium.api.BorealiumConfigView.DEFAULT);
        try {
            assertTrue(bench.startBenchmark(
                    java.nio.file.Path.of("/tmp"), sink,
                    10_000_000L, 20_000_000L, 3, 0L));
            // Warmup also waits for initial mesh rebuild if enabled; feed NO_RENDERER first or satisfy quiescence
            state.set(BorealiumBenchmark.MeshRebuildState.NO_RENDERER);
            bench.onFrameDurationNs(15_000_000L); // exits WARMUP -> A1
            assertEquals(BorealiumBenchmark.Phase.PHASE_A1, bench.currentPhase());

            // Now simulate real Sodium renderer active across A1 -> B1 transition
            state.set(BorealiumBenchmark.MeshRebuildState.IDLE);
            bench.onFrameDurationNs(25_000_000L); // exits A1 -> B1 (flips BIT_INNER_LEAF_SOLID!)
            assertEquals(BorealiumBenchmark.Phase.PHASE_B1, bench.currentPhase());
            assertTrue(bench.isWaitingForMeshRebuild(),
                    "Flipping BIT_INNER_LEAF_SOLID must hold settling until terrain rebuild quiesces");
            assertEquals(3, bench.settleFramesRemaining());

            // 1. Frame 1..5 right after reload: probe transiently reports IDLE (before jobs submit).
            //    5 frames / 50 ms < MESH_QUIESCE_MIN_FRAMES (30) & MESH_QUIESCE_MIN_NS (500 ms) -> MUST stay waiting!
            for (int i = 0; i < 5; i++) {
                bench.onFrameDurationNs(10_000_000L);
            }
            assertTrue(bench.isWaitingForMeshRebuild(), "Transient pre-submission IDLE must not clear wait");
            assertEquals(3, bench.settleFramesRemaining());

            // 2. Frame 6..10: Sodium submits rebuild jobs -> BUSY resets quiescence counter to 0
            state.set(BorealiumBenchmark.MeshRebuildState.BUSY);
            for (int i = 0; i < 5; i++) {
                bench.onFrameDurationNs(10_000_000L);
            }
            assertTrue(bench.isWaitingForMeshRebuild());
            assertEquals(3, bench.settleFramesRemaining());

            // 3. Frame 11..15: mid-rebuild throttled queue briefly flickers IDLE for 5 frames / 50 ms -> MUST stay waiting
            state.set(BorealiumBenchmark.MeshRebuildState.IDLE);
            for (int i = 0; i < 5; i++) {
                bench.onFrameDurationNs(10_000_000L);
            }
            assertTrue(bench.isWaitingForMeshRebuild(), "Brief mid-rebuild IDLE flicker must not clear wait");

            // 4. Frame 16..20: deferred tasks submitted -> BUSY resets quiescence counter again!
            state.set(BorealiumBenchmark.MeshRebuildState.BUSY);
            for (int i = 0; i < 5; i++) {
                bench.onFrameDurationNs(10_000_000L);
            }
            assertTrue(bench.isWaitingForMeshRebuild());

            // 5. Continuous IDLE with 30 fast 5 ms frames (150 ms < 500 ms) -> MUST stay waiting until 500 ms!
            state.set(BorealiumBenchmark.MeshRebuildState.IDLE);
            for (int i = 0; i < BorealiumBenchmark.MESH_QUIESCE_MIN_FRAMES; i++) {
                bench.onFrameDurationNs(5_000_000L);
            }
            assertTrue(bench.isWaitingForMeshRebuild(),
                    "30 frames totaling 150 ms must still wait for 500 ms continuous quiescence");

            // 6. Remaining 350 ms of continuous IDLE (7 x 50 ms) reaches both 30 frames AND 500 ms -> releases wait!
            for (int i = 0; i < 7; i++) {
                bench.onFrameDurationNs(50_000_000L);
            }
            assertFalse(bench.isWaitingForMeshRebuild(),
                    "Continuous IDLE >= 30 frames AND >= 500 ms must release mesh rebuild wait");
            assertFalse(bench.didMeshRebuildTimeOut());
            assertEquals(3, bench.settleFramesRemaining(),
                    "Final quiescence frame must not prematurely consume a settle frame");
            assertEquals(0, bench.activeLegSampleCount());

            // Normal 3 settle frames count down cleanly
            bench.onFrameDurationNs(10_000_000L);
            bench.onFrameDurationNs(10_000_000L);
            bench.onFrameDurationNs(10_000_000L);
            assertEquals(0, bench.settleFramesRemaining());
            assertEquals(0, bench.activeLegSampleCount());

            // Next frame records cleanly into B1
            bench.onFrameDurationNs(5_000_000L);
            assertEquals(1, bench.activeLegSampleCount());

            // 7. Safety timeout: if renderer stays BUSY past MAX_MESH_REBUILD_WAIT_NS, release wait AND flag + warn!
            bench.onFrameDurationNs(20_000_000L); // B1 -> B2
            bench.onFrameDurationNs(25_000_000L); // B2 -> A2 (flips BIT_INNER_LEAF_SOLID back ON!)
            assertEquals(BorealiumBenchmark.Phase.PHASE_A2, bench.currentPhase());
            state.set(BorealiumBenchmark.MeshRebuildState.BUSY);
            assertTrue(bench.isWaitingForMeshRebuild());
            bench.onFrameDurationNs(BorealiumBenchmark.MAX_MESH_REBUILD_WAIT_NS);
            assertFalse(bench.isWaitingForMeshRebuild(),
                    "Safety timeout must release mesh rebuild wait so benchmark can never hang");
            assertTrue(bench.didMeshRebuildTimeOut(),
                    "Timeout must set contamination flag so timeout is never silent");
            assertFalse(errors.isEmpty(),
                    "Timeout must emit a warning to FeedbackSink");
        } finally {
            bench.resetForTests();
        }
    }

    private static RenderPipeline dummyPipeline(String id) {
        Identifier loc = Identifier.parse(id);
        return RenderPipeline.builder()
                .withLocation(loc)
                .withVertexShader(loc)
                .withFragmentShader(loc)
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                .withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR)
                .build();
    }

    private static final class StubCompiledPipeline implements CompiledRenderPipeline {
        private final AtomicInteger closeCounter;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        StubCompiledPipeline(AtomicInteger closeCounter) {
            this.closeCounter = closeCounter;
        }

        @Override
        public boolean isClosed() {
            return closed.get();
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                closeCounter.incrementAndGet();
            }
        }
    }
}
