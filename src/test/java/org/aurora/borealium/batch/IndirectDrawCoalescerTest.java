package org.aurora.borealium.batch;

import net.caffeinemc.mods.sodium.client.gpu.device.batch.VKIndirectDrawBatch;
import net.caffeinemc.mods.sodium.client.model.quad.properties.ModelQuadFacing;
import net.caffeinemc.mods.sodium.client.render.chunk.data.SectionRenderDataUnsafe;
import org.aurora.borealium.api.BorealiumMetrics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkDrawIndexedIndirectCommand;

import java.lang.reflect.Field;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

final class IndirectDrawCoalescerTest {

    private record DrawCmd(int slot, int indexCount, int baseVertex, long firstIndex) {
        int quadCount() {
            return indexCount / IndirectDrawCoalescer.INDICES_PER_QUAD;
        }

        int vertexCount() {
            return quadCount() * IndirectDrawCoalescer.VERTICES_PER_QUAD;
        }
    }

    private static final class RecordingSink implements DrawCommandSink {
        final List<DrawCmd> commands = new ArrayList<>();

        @Override
        public void emit(int commandIndex, int indexCount, int baseVertex, long firstIndex) {
            assertEquals(commands.size(), commandIndex, "Command slots must be dense and monotonic");
            commands.add(new DrawCmd(commandIndex, indexCount, baseVertex, firstIndex));
        }

        void clear() {
            commands.clear();
        }
    }

    /**
     * Expands a list of shared-index quad draw commands into the exact sequence of drawn vertex
     * indices to prove zero gaps, zero overlaps, and exact draw order invariance.
     */
    private static List<Integer> expandCoveredQuads(List<DrawCmd> cmds) {
        List<Integer> quadBaseVertices = new ArrayList<>();
        for (DrawCmd cmd : cmds) {
            assertEquals(0L, cmd.firstIndex(), "Expected shared-index command");
            assertEquals(0, cmd.indexCount() % 6, "Index count must be multiple of 6");
            int quads = cmd.quadCount();
            for (int q = 0; q < quads; q++) {
                quadBaseVertices.add(cmd.baseVertex() + q * 4);
            }
        }
        return quadBaseVertices;
    }

    @BeforeEach
    void resetMetrics() {
        BorealiumMetrics.INSTANCE.beginFrame();
    }

    @Test
    void mergesAdjacentContiguousFacingSlicesExactly() {
        IndirectDrawCoalescer coalescer = new IndirectDrawCoalescer();
        RecordingSink sink = new RecordingSink();

        // Three adjacent slices in the same region vertex arena:
        // POS_X: 10 quads @ v=0..39, NEG_Y: 15 quads @ v=40..99, POS_Z: 5 quads @ v=100..119
        coalescer.begin(sink, true);
        coalescer.submitIndexed(10 * 6, 0, 0L);
        coalescer.submitIndexed(15 * 6, 40, 0L);
        coalescer.submitIndexed(5 * 6, 100, 0L);
        int emitted = coalescer.finishAndRecordMetrics();

        assertEquals(1, emitted);
        assertEquals(1, sink.commands.size());
        DrawCmd merged = sink.commands.get(0);
        assertEquals(30 * 6, merged.indexCount());
        assertEquals(0, merged.baseVertex());
        assertEquals(0L, merged.firstIndex());
        assertEquals(3, coalescer.lastInputCount());
        assertEquals(1, coalescer.lastEmittedCount());
        assertEquals(3, BorealiumMetrics.INSTANCE.indirectDrawsBefore.get());
        assertEquals(1, BorealiumMetrics.INSTANCE.indirectDrawsAfter.get());
    }

    @Test
    void preservesExactCoverageWithGapsAndNoOverlaps() {
        IndirectDrawCoalescer coalescer = new IndirectDrawCoalescer();
        RecordingSink coalescedSink = new RecordingSink();
        RecordingSink baselineSink = new RecordingSink();

        // Contiguous pair, then a culled gap (vertices 60..79 skipped), then another contiguous pair
        int[][] inputs = {
            {60, 0},    // 10 quads -> [0..39]
            {30, 40},   // 5 quads  -> [40..59]  (merges with previous -> 15 quads @ 0)
            {48, 80},   // 8 quads  -> [80..111] (gap of 20 vertices -> new draw)
            {72, 112},  // 12 quads -> [112..159] (merges -> 20 quads @ 80)
            {18, 200}   // 3 quads  -> [200..211] (gap -> new draw)
        };

        coalescer.begin(baselineSink, false);
        for (int[] in : inputs) {
            coalescer.submitIndexed(in[0], in[1], 0L);
        }
        coalescer.finish();

        coalescer.begin(coalescedSink, true);
        for (int[] in : inputs) {
            coalescer.submitIndexed(in[0], in[1], 0L);
        }
        int emitted = coalescer.finish();

        assertEquals(3, emitted);
        assertEquals(expandCoveredQuads(baselineSink.commands), expandCoveredQuads(coalescedSink.commands));

        // Verify zero overlaps via BitSet
        BitSet seen = new BitSet();
        for (int baseV : expandCoveredQuads(coalescedSink.commands)) {
            assertFalse(seen.get(baseV), "Duplicate quad emitted at baseVertex " + baseV);
            seen.set(baseV);
        }
        assertEquals(38, seen.cardinality());
    }

    @Test
    void respectsSharedQuadIndexBufferMaxSplitBoundary() {
        // Configure small cap: 10 quads = 60 indices max per emitted draw
        IndirectDrawCoalescer coalescer = new IndirectDrawCoalescer(10 * 6);
        assertEquals(60, coalescer.maxIndicesPerDraw());
        assertEquals(10, coalescer.maxQuadsPerDraw());

        RecordingSink sink = new RecordingSink();
        RecordingSink baseline = new RecordingSink();

        // Contiguous stream: 4 + 4 + 2 (=10 exact fit) + 3 (overflow -> split) + 7 (=10 exact fit) + 1
        int[] quadCounts = {4, 4, 2, 3, 7, 1};

        int baseV = 0;
        coalescer.begin(baseline, false);
        for (int q : quadCounts) {
            coalescer.submitIndexed(q * 6, baseV, 0L);
            baseV += q * 4;
        }
        coalescer.finish();

        baseV = 0;
        coalescer.begin(sink, true);
        for (int q : quadCounts) {
            coalescer.submitIndexed(q * 6, baseV, 0L);
            baseV += q * 4;
        }
        int emitted = coalescer.finish();

        assertEquals(3, emitted, "Expected splits at exact 10-quad cap: [10, 10, 1]");
        assertEquals(10 * 6, sink.commands.get(0).indexCount());
        assertEquals(0, sink.commands.get(0).baseVertex());
        assertEquals(10 * 6, sink.commands.get(1).indexCount());
        assertEquals(40, sink.commands.get(1).baseVertex());
        assertEquals(1 * 6, sink.commands.get(2).indexCount());
        assertEquals(80, sink.commands.get(2).baseVertex());

        for (DrawCmd cmd : sink.commands) {
            assertTrue(cmd.indexCount() <= coalescer.maxIndicesPerDraw(),
                "Emitted draw exceeded maxIndicesPerDraw: " + cmd.indexCount());
        }
        assertEquals(expandCoveredQuads(baseline.commands), expandCoveredQuads(sink.commands));
    }

    @Test
    void emitsOversizedSingleDrawWithoutSplittingToPreserveBatchBounds() {
        // Max 10 quads per draw; submit 25-quad draw followed by contiguous 4-quad draw.
        // Single oversized slices must NOT split into multiple draws so emittedCount <= inputCount
        // always holds (preventing VKIndirectDrawBatch pCommands overflow).
        IndirectDrawCoalescer coalescer = new IndirectDrawCoalescer(10 * 6);
        RecordingSink sink = new RecordingSink();

        coalescer.begin(sink, true);
        coalescer.submitIndexed(25 * 6, 100, 0L); // emitted raw as 1 draw (25@100)
        coalescer.submitIndexed(4 * 6, 200, 0L);  // emitted as 1 draw (4@200)
        int emitted = coalescer.finish();

        assertEquals(2, emitted);
        assertEquals(new DrawCmd(0, 25 * 6, 100, 0L), sink.commands.get(0));
        assertEquals(new DrawCmd(1, 4 * 6, 200, 0L), sink.commands.get(1));
    }

    @Test
    void clampsMaxIndicesSafelyBelowSharedBufferOverflowLimit() {
        IndirectDrawCoalescer coalescer = new IndirectDrawCoalescer(Integer.MAX_VALUE);
        assertTrue(coalescer.maxIndicesPerDraw() <= IndirectDrawCoalescer.SAFE_MAX_SHARED_INDICES);
        assertEquals(0, coalescer.maxIndicesPerDraw() % 6);
        assertTrue((long) coalescer.maxQuadsPerDraw() * 24L * 2L <= Integer.MAX_VALUE,
            "2x SharedQuadIndexBuffer growth must never overflow signed 32-bit byte size");

        assertThrows(IllegalArgumentException.class, () -> new IndirectDrawCoalescer(5));
        assertThrows(IllegalArgumentException.class, () -> new IndirectDrawCoalescer(0));
    }

    @Test
    void neverMergesNonContiguousReversedOrOverlappingBaseVertex() {
        IndirectDrawCoalescer coalescer = new IndirectDrawCoalescer();
        RecordingSink sink = new RecordingSink();

        coalescer.begin(sink, true);
        // 1. Gapped: 10 quads @ 0 (ends at 40), next @ 44
        coalescer.submitIndexed(10 * 6, 0, 0L);
        coalescer.submitIndexed(10 * 6, 44, 0L);
        // 2. Reversed order: 10 quads @ 44 (ends at 84), next @ 4 (would precede 44!)
        coalescer.submitIndexed(10 * 6, 4, 0L);
        // 3. Overlapping: ends at 44, next @ 20
        coalescer.submitIndexed(10 * 6, 20, 0L);
        int emitted = coalescer.finish();

        assertEquals(4, emitted, "Gapped, reversed, and overlapping baseVertex draws must never merge");
        assertEquals(0, sink.commands.get(0).baseVertex());
        assertEquals(44, sink.commands.get(1).baseVertex());
        assertEquals(4, sink.commands.get(2).baseVertex());
        assertEquals(20, sink.commands.get(3).baseVertex());
    }

    @Test
    void neverMergesNonZeroFirstIndexOrLocalTranslucentBuffers() {
        IndirectDrawCoalescer coalescer = new IndirectDrawCoalescer();
        RecordingSink sink = new RecordingSink();

        coalescer.begin(sink, true);
        // Contiguous shared draw
        coalescer.submitIndexed(10 * 6, 0, 0L);
        // Contiguous vertex offset (40), but local translucent index buffer (firstIndex = 120)!
        coalescer.submitIndexed(10 * 6, 40, 120L);
        // Another contiguous vertex offset (80), also non-zero firstIndex (180)
        coalescer.submitIndexed(10 * 6, 80, 180L);
        // Shared draw again @ 120 (must NOT merge with preceding non-zero firstIndex draw)
        coalescer.submitIndexed(5 * 6, 120, 0L);
        // Contiguous shared draw @ 140 (CAN merge with the 5@120 shared draw!)
        coalescer.submitIndexed(5 * 6, 140, 0L);
        int emitted = coalescer.finish();

        assertEquals(4, emitted);
        assertEquals(new DrawCmd(0, 10 * 6, 0, 0L), sink.commands.get(0));
        assertEquals(new DrawCmd(1, 10 * 6, 40, 120L), sink.commands.get(1));
        assertEquals(new DrawCmd(2, 10 * 6, 80, 180L), sink.commands.get(2));
        assertEquals(new DrawCmd(3, 10 * 6, 120, 0L), sink.commands.get(3));
    }

    @Test
    void neverMergesAcrossRegionBoundaries() {
        IndirectDrawCoalescer coalescer = new IndirectDrawCoalescer();
        RecordingSink regionASink = new RecordingSink();
        RecordingSink regionBSink = new RecordingSink();

        // Region A ends at vertex 40
        coalescer.begin(regionASink, true);
        coalescer.submitIndexed(10 * 6, 0, 0L);
        int emittedA = coalescer.finish();

        // Region B happens to start at vertex 40 — separate begin() must NEVER merge with Region A
        coalescer.begin(regionBSink, true);
        coalescer.submitIndexed(10 * 6, 40, 0L);
        int emittedB = coalescer.finish();

        assertEquals(1, emittedA);
        assertEquals(1, emittedB);
        assertEquals(new DrawCmd(0, 10 * 6, 0, 0L), regionASink.commands.get(0));
        assertEquals(new DrawCmd(0, 10 * 6, 40, 0L), regionBSink.commands.get(0));

        // Explicit flushPending() also acts as a region/state barrier on a shared sink
        RecordingSink barrierSink = new RecordingSink();
        coalescer.begin(barrierSink, true);
        coalescer.submitIndexed(10 * 6, 0, 0L);
        coalescer.flushPending();
        coalescer.submitIndexed(10 * 6, 40, 0L);
        int emittedBarrier = coalescer.finish();
        assertEquals(2, emittedBarrier);
    }

    @Test
    void ignoresZeroCountsWithoutBreakingContiguousRunAndPassesThroughNonQuadDraws() {
        IndirectDrawCoalescer coalescer = new IndirectDrawCoalescer();
        RecordingSink sink = new RecordingSink();

        coalescer.begin(sink, true);
        coalescer.submitIndexed(4 * 6, 0, 0L);
        coalescer.submitIndexed(0, 16, 0L);  // empty slice ignored without breaking contiguity
        coalescer.submitIndexed(6 * 6, 16, 0L);
        coalescer.submitIndexed(3, 40, 0L);  // non-quad (3 indices) flushes pending & emits raw
        coalescer.submitIndexed(2 * 6, 44, 0L);
        int emitted = coalescer.finish();

        assertEquals(3, emitted);
        assertEquals(new DrawCmd(0, 10 * 6, 0, 0L), sink.commands.get(0));
        assertEquals(new DrawCmd(1, 3, 40, 0L), sink.commands.get(1));
        assertEquals(new DrawCmd(2, 2 * 6, 44, 0L), sink.commands.get(2));
    }

    @Test
    void matchesSodiumSectionRenderDataUnsafeAndAchievesSignificantReductionOn256SectionRegion() {
        final int sectionCount = 256;
        long heap = SectionRenderDataUnsafe.allocateHeap(sectionCount);
        try {
            Random rng = new Random(0xB0EA11C7L);
            long arenaCursor = 0L;
            int[] visibleMasks = new int[sectionCount];

            // Build a realistic 256-section RenderRegion:
            // ~80% of sections contain geometry allocated sequentially in the region vertex arena,
            // each with 3-6 non-empty ModelQuadFacing slices and realistic camera-side face culling
            // (UNASSIGNED + 3 camera-facing directions = 4 of 7 facings visible).
            int cameraFacingMask = (1 << ModelQuadFacing.UNASSIGNED.ordinal())
                | (1 << ModelQuadFacing.POS_X.ordinal())
                | (1 << ModelQuadFacing.POS_Y.ordinal())
                | (1 << ModelQuadFacing.POS_Z.ordinal());

            for (int s = 0; s < sectionCount; s++) {
                long ptr = SectionRenderDataUnsafe.heapPointer(heap, s);
                if (rng.nextInt(10) < 2) {
                    // Empty air/solid-buried section
                    visibleMasks[s] = 0;
                    continue;
                }

                // Occasional small arena fragmentation gap (~15% of sections)
                if (rng.nextInt(100) < 15) {
                    arenaCursor += (1 + rng.nextInt(8)) * 4L;
                }

                SectionRenderDataUnsafe.setSharedBaseElement(ptr, 0L);
                SectionRenderDataUnsafe.setBaseVertex(ptr, arenaCursor);

                // Realistic facing ordering: UNASSIGNED, POS_X, POS_Y, POS_Z, NEG_X, NEG_Y, NEG_Z
                // (camera-facing slices frequently appear adjacently within and across sections)
                int sliceMask = 0;
                long facingList = 0L;
                int[] facings = {
                    ModelQuadFacing.UNASSIGNED.ordinal(),
                    ModelQuadFacing.POS_X.ordinal(),
                    ModelQuadFacing.POS_Y.ordinal(),
                    ModelQuadFacing.POS_Z.ordinal(),
                    ModelQuadFacing.NEG_X.ordinal(),
                    ModelQuadFacing.NEG_Y.ordinal(),
                    ModelQuadFacing.NEG_Z.ordinal()
                };

                for (int i = 0; i < ModelQuadFacing.COUNT; i++) {
                    int facing = facings[i];
                    facingList |= ((long) facing) << (i * 8);
                    // Some slices empty (e.g. flat terrain often has no NEG_Y or sparse side faces)
                    long quads = (rng.nextInt(10) < 7) ? (4 + rng.nextInt(60)) : 0;
                    long vertices = quads * 4L;
                    SectionRenderDataUnsafe.setVertexCount(ptr, i, vertices);
                    if (vertices > 0) {
                        sliceMask |= (1 << facing);
                        arenaCursor += vertices;
                    }
                }

                SectionRenderDataUnsafe.setSliceMask(ptr, sliceMask);
                SectionRenderDataUnsafe.setFacingList(ptr, facingList);
                visibleMasks[s] = sliceMask & cameraFacingMask;
            }

            // Reference uncoalesced slice-by-slice emission
            RecordingSink rawSlices = new RecordingSink();
            IndirectDrawCoalescer rawCoalescer = new IndirectDrawCoalescer();
            rawCoalescer.begin(rawSlices, false);
            for (int s = 0; s < sectionCount; s++) {
                if (visibleMasks[s] != 0) {
                    rawCoalescer.submitSectionSlices(
                        SectionRenderDataUnsafe.heapPointer(heap, s), visibleMasks[s]);
                }
            }
            int uncoalescedCount = rawCoalescer.finish();

            // Coalesced emission
            RecordingSink coalesced = new RecordingSink();
            IndirectDrawCoalescer coalescer = new IndirectDrawCoalescer();
            coalescer.begin(coalesced, true);
            for (int s = 0; s < sectionCount; s++) {
                if (visibleMasks[s] != 0) {
                    coalescer.submitSectionSlices(
                        SectionRenderDataUnsafe.heapPointer(heap, s), visibleMasks[s]);
                }
            }
            int coalescedCount = coalescer.finishAndRecordMetrics();

            // 1. Exact bit-for-bit quad coverage & order invariance
            assertEquals(
                expandCoveredQuads(rawSlices.commands),
                expandCoveredQuads(coalesced.commands),
                "Coalesced draws must cover the exact same quads in the exact same order"
            );

            // 2. Significant draw-count reduction (typically 50-75%+ on realistic 256-section regions)
            double reductionPct = 100.0 * (uncoalescedCount - coalescedCount) / (double) uncoalescedCount;
            assertTrue(reductionPct >= 30.0,
                String.format("Expected >= 30%% draw reduction on 256-section region, got %.1f%% (%d -> %d)",
                    reductionPct, uncoalescedCount, coalescedCount));

            // 3. Exact BorealiumMetrics accounting
            assertEquals(uncoalescedCount, BorealiumMetrics.INSTANCE.indirectDrawsBefore.get());
            assertEquals(coalescedCount, BorealiumMetrics.INSTANCE.indirectDrawsAfter.get());
        } finally {
            SectionRenderDataUnsafe.freeHeap(heap);
        }
    }

    @Test
    void adversarialWorstCaseAllFragmentedDrawsDoesNotRegressOrCorrupt() {
        // Contrasting worst-case workload: 512 draws where every single draw is separated by a gap
        // (0% mergeable). Must emit exact 1:1 output with zero corruption and accurate metrics.
        IndirectDrawCoalescer coalescer = new IndirectDrawCoalescer();
        RecordingSink sink = new RecordingSink();

        coalescer.begin(sink, true);
        for (int i = 0; i < 512; i++) {
            int baseV = i * 40; // 8 quads = 32 vertices, leaving an 8-vertex gap before next draw
            coalescer.submitIndexed(8 * 6, baseV, 0L);
        }
        int emitted = coalescer.finishAndRecordMetrics();

        assertEquals(512, emitted);
        assertEquals(512, BorealiumMetrics.INSTANCE.indirectDrawsBefore.get());
        assertEquals(512, BorealiumMetrics.INSTANCE.indirectDrawsAfter.get());
        for (int i = 0; i < 512; i++) {
            DrawCmd cmd = sink.commands.get(i);
            assertEquals(8 * 6, cmd.indexCount());
            assertEquals(i * 40, cmd.baseVertex());
            assertEquals(0L, cmd.firstIndex());
        }
    }

    @Test
    void writesExactVkDrawIndexedIndirectCommandsIntoSodiumVKIndirectDrawBatch() throws Exception {
        VKIndirectDrawBatch batch = new VKIndirectDrawBatch(32);
        try {
            IndirectDrawCoalescer coalescer = IndirectDrawCoalescer.threadLocal();
            coalescer.beginBatch(batch, true);
            // Contiguous run A: 12 quads @ 0 + 8 quads @ 48 = 20 quads @ 0 (120 indices)
            coalescer.submitVertices(12 * 4, 0, 0L);
            coalescer.submitVertices(8 * 4, 48, 0L);
            // Gap -> Run B: 30 quads @ 200 (180 indices)
            coalescer.submitVertices(30 * 4, 200, 0L);
            int finalSize = coalescer.finishBatch();

            assertEquals(2, finalSize);
            assertEquals(2, batch.size);
            assertEquals(3, coalescer.lastInputCount());
            assertEquals(2, coalescer.lastEmittedCount());
            assertEquals(30 * 6, batch.getMaxElementCount());

            // Verify raw off-heap VkDrawIndexedIndirectCommand structs written into VKIndirectDrawBatch
            Field pCommandsField = VKIndirectDrawBatch.class.getDeclaredField("pCommands");
            pCommandsField.setAccessible(true);
            long pCommands = pCommandsField.getLong(batch);

            // Command 0: indexCount=120, instanceCount=1, firstIndex=0, vertexOffset=0, firstInstance=0
            assertEquals(20 * 6, MemoryUtil.memGetInt(pCommands + VkDrawIndexedIndirectCommand.INDEXCOUNT));
            assertEquals(1, MemoryUtil.memGetInt(pCommands + VkDrawIndexedIndirectCommand.INSTANCECOUNT));
            assertEquals(0, MemoryUtil.memGetInt(pCommands + VkDrawIndexedIndirectCommand.FIRSTINDEX));
            assertEquals(0, MemoryUtil.memGetInt(pCommands + VkDrawIndexedIndirectCommand.VERTEXOFFSET));
            assertEquals(0, MemoryUtil.memGetInt(pCommands + VkDrawIndexedIndirectCommand.FIRSTINSTANCE));

            // Command 1: indexCount=180, instanceCount=1, firstIndex=0, vertexOffset=200, firstInstance=0
            long cmd1 = pCommands + VkDrawIndexedIndirectCommand.SIZEOF;
            assertEquals(30 * 6, MemoryUtil.memGetInt(cmd1 + VkDrawIndexedIndirectCommand.INDEXCOUNT));
            assertEquals(1, MemoryUtil.memGetInt(cmd1 + VkDrawIndexedIndirectCommand.INSTANCECOUNT));
            assertEquals(0, MemoryUtil.memGetInt(cmd1 + VkDrawIndexedIndirectCommand.FIRSTINDEX));
            assertEquals(200, MemoryUtil.memGetInt(cmd1 + VkDrawIndexedIndirectCommand.VERTEXOFFSET));
            assertEquals(0, MemoryUtil.memGetInt(cmd1 + VkDrawIndexedIndirectCommand.FIRSTINSTANCE));
        } finally {
            batch.delete();
        }
    }
}
