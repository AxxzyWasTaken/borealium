package org.aurora.borealium.bench;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.caffeinemc.mods.sodium.client.model.quad.properties.ModelQuadFacing;
import net.caffeinemc.mods.sodium.client.render.chunk.data.SectionRenderDataUnsafe;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.minecraft.client.renderer.oit.OitPipelineSet;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumNative;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.batch.DrawCommandSink;
import org.aurora.borealium.batch.IndirectDrawCoalescer;
import org.aurora.borealium.cull.SectionCullSorter;
import org.aurora.borealium.shader.BorealiumShaderOptimizer;
import org.aurora.borealium.uma.UmaDefragPacer;
import org.aurora.borealium.vk.VulkanHiZController;
import org.aurora.borealium.world.TranslucentSortGovernor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Deterministic JMH-style microbenchmark covering Borealium's per-frame render-thread hot paths
 * over 10,000 simulated frames (300 sections/frame) plus contrasting worst-case inputs.
 */
final class HotPathMicrobenchmarkTest {

    private static final int WARMUP_FRAMES = 2_000;
    private static final int MEASURE_FRAMES = 10_000;
    private static final int SECTIONS_PER_FRAME = 300;

    @BeforeAll
    static void loadNative() {
        assertTrue(BorealiumNative.ensureLoaded(), "libborealium_native.so must load cleanly");
    }

    @AfterEach
    void restoreDefaults() {
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
    }

    @Test
    void steadyStateHotPathsStayWellUnderTenMicrosecondsPerFrame() {
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);

        // 1. Measure old Track 6 regression baseline (1 MiB Arrays.fill per frame) vs optimized idle fast path
        long[] legacyFrameKeys = new long[131072];
        for (int i = 0; i < 200; i++) {
            Arrays.fill(legacyFrameKeys, Long.MIN_VALUE);
        }
        long legacyT0 = System.nanoTime();
        long legacySink = 0L;
        for (int f = 0; f < 2_000; f++) {
            Arrays.fill(legacyFrameKeys, Long.MIN_VALUE);
            legacySink += legacyFrameKeys[f & 1023];
        }
        double legacyHiZResetUs = (System.nanoTime() - legacyT0) / (2_000.0 * 1_000.0);

        for (int i = 0; i < WARMUP_FRAMES; i++) {
            VulkanHiZController.onEndWorldRender(null);
        }
        long optHiZT0 = System.nanoTime();
        for (int f = 0; f < MEASURE_FRAMES; f++) {
            VulkanHiZController.onEndWorldRender(null);
        }
        double optHiZIdleUs = (System.nanoTime() - optHiZT0) / (MEASURE_FRAMES * 1_000.0);

        // 2. Track 7 IndirectDrawCoalescer: 300 sections/frame (both contiguous & worst-case fragmented)
        long contigHeap = SectionRenderDataUnsafe.allocateHeap(SECTIONS_PER_FRAME);
        long fragHeap = SectionRenderDataUnsafe.allocateHeap(SECTIONS_PER_FRAME);
        int[] contigMasks = new int[SECTIONS_PER_FRAME];
        int[] fragMasks = new int[SECTIONS_PER_FRAME];
        try {
            populateRegionHeap(contigHeap, contigMasks, SECTIONS_PER_FRAME, false);
            populateRegionHeap(fragHeap, fragMasks, SECTIONS_PER_FRAME, true);

            CountingSink sink = new CountingSink();
            IndirectDrawCoalescer coalescer = IndirectDrawCoalescer.threadLocal();

            for (int f = 0; f < WARMUP_FRAMES; f++) {
                runCoalescerFrame(coalescer, sink, contigHeap, contigMasks);
            }
            long t7ContigT0 = System.nanoTime();
            long t7Checksum = 0L;
            for (int f = 0; f < MEASURE_FRAMES; f++) {
                t7Checksum += runCoalescerFrame(coalescer, sink, contigHeap, contigMasks);
            }
            double t7ContigUs = (System.nanoTime() - t7ContigT0) / (MEASURE_FRAMES * 1_000.0);

            for (int f = 0; f < WARMUP_FRAMES; f++) {
                runCoalescerFrame(coalescer, sink, fragHeap, fragMasks);
            }
            long t7FragT0 = System.nanoTime();
            for (int f = 0; f < MEASURE_FRAMES; f++) {
                t7Checksum += runCoalescerFrame(coalescer, sink, fragHeap, fragMasks);
            }
            double t7FragUs = (System.nanoTime() - t7FragT0) / (MEASURE_FRAMES * 1_000.0);

            // 3. Track 5 SectionCullSorter: 300 sections/frame tight-AABB frustum + fog + radix sort
            SectionCullSorter sorter = new SectionCullSorter(512);
            setupFrustumAndBounds(sorter, SECTIONS_PER_FRAME);
            for (int f = 0; f < WARMUP_FRAMES; f++) {
                sorter.cullAndSort(SECTIONS_PER_FRAME, true, 0.0f, 0.0f, 0.0f, 256.0f, false);
            }
            long t5T0 = System.nanoTime();
            long t5Checksum = 0L;
            for (int f = 0; f < MEASURE_FRAMES; f++) {
                t5Checksum += sorter.cullAndSort(SECTIONS_PER_FRAME, true, 0.0f, 0.0f, 0.0f, 256.0f, false);
            }
            double t5CullSortUs = (System.nanoTime() - t5T0) / (MEASURE_FRAMES * 1_000.0);

            // 4. Combined standing-still per-frame overhead:
            //    T2 ensureUpToDate (3x/frame) + T4 idle defrag pacer + T6 idle onEndWorldRender
            //    + T7 cached-batch per-frame metric set + T8 idle sort governor
            Map<TerrainRenderPass, RenderPipeline> programs = new HashMap<>();
            Map<TerrainRenderPass, OitPipelineSet> oitPrograms = new HashMap<>();
            BorealiumShaderOptimizer.ensureUpToDate(programs, oitPrograms);
            UmaDefragPacer defragPacer = new UmaDefragPacer(System::nanoTime, true);
            TranslucentSortGovernor sortGovernor = new TranslucentSortGovernor();
            sortGovernor.beginFrame(0.0, 64.0, 0.0);

            for (int f = 0; f < WARMUP_FRAMES; f++) {
                runStandingStillFrame(programs, oitPrograms, defragPacer, sortGovernor);
            }
            long steadyT0 = System.nanoTime();
            for (int f = 0; f < MEASURE_FRAMES; f++) {
                runStandingStillFrame(programs, oitPrograms, defragPacer, sortGovernor);
            }
            double steadyCombinedUs = (System.nanoTime() - steadyT0) / (MEASURE_FRAMES * 1_000.0);

            System.out.printf(
                "[HotPathBench] legacy_hiz_1MiB_fill=%.2f us/frame | opt_hiz_idle=%.3f us/frame | "
                    + "t7_coalesce_300sec=%.2f us/frame (worst_frag=%.2f us) | "
                    + "t5_cull_sort_300sec=%.2f us/frame | steady_combined=%.3f us/frame "
                    + "(checksums=%d,%d,%d)%n",
                legacyHiZResetUs, optHiZIdleUs, t7ContigUs, t7FragUs,
                t5CullSortUs, steadyCombinedUs, legacySink, t7Checksum, t5Checksum
            );

            assertTrue(t7Checksum > 0L);
            assertTrue(t5Checksum > 0L);
            assertTrue(optHiZIdleUs < 2.0,
                "Optimized Track 6 idle path must stay < 2.0 us/frame, got " + optHiZIdleUs + " us");
            assertTrue(t7ContigUs < 10.0,
                "Track 7 coalescer (300 sections) must stay < 10.0 us/frame, got " + t7ContigUs + " us");
            assertTrue(t7FragUs < 15.0,
                "Track 7 worst-case fragmented (300 sections) must stay < 15.0 us/frame, got " + t7FragUs + " us");
            assertTrue(t5CullSortUs < 10.0,
                "Track 5 cull+sort (300 sections) must stay < 10.0 us/frame, got " + t5CullSortUs + " us");
            assertTrue(steadyCombinedUs < 5.0,
                "Combined standing-still per-frame overhead must stay < 5.0 us/frame, got " + steadyCombinedUs + " us");
        } finally {
            SectionRenderDataUnsafe.freeHeap(contigHeap);
            SectionRenderDataUnsafe.freeHeap(fragHeap);
        }
    }

    private static void runStandingStillFrame(
        Map<TerrainRenderPass, RenderPipeline> programs,
        Map<TerrainRenderPass, OitPipelineSet> oitPrograms,
        UmaDefragPacer defragPacer,
        TranslucentSortGovernor sortGovernor
    ) {
        // 3 terrain passes checking shader specialization cache
        BorealiumShaderOptimizer.ensureUpToDate(programs, oitPrograms);
        BorealiumShaderOptimizer.ensureUpToDate(programs, oitPrograms);
        BorealiumShaderOptimizer.ensureUpToDate(programs, oitPrograms);

        // Track 4 idle defrag frame
        defragPacer.beginFrame();
        defragPacer.capCopyCount(8);
        defragPacer.capCopyBytes(4L * 1024L * 1024L);
        defragPacer.endIdleFrame();

        // Track 6 idle end-of-world-render hook
        VulkanHiZController.onEndWorldRender(null);

        // Track 7 cached-batch per-frame metric update
        IndirectDrawCoalescer.setFrameMetrics(820, 312);

        // Track 8 standing-still sort governor
        sortGovernor.beginFrame(0.0, 64.0, 0.0);
        if (sortGovernor.pendingCount() > 0) {
            sortGovernor.flushPending((pos, direct) -> {}, true);
        }
    }

    private static int runCoalescerFrame(
        IndirectDrawCoalescer coalescer,
        CountingSink sink,
        long heap,
        int[] masks
    ) {
        sink.count = 0;
        coalescer.begin(sink, true);
        for (int s = 0; s < masks.length; s++) {
            int mask = masks[s];
            if (mask != 0) {
                coalescer.submitSectionSlices(SectionRenderDataUnsafe.heapPointer(heap, s), mask);
            }
        }
        return coalescer.finish();
    }

    private static void populateRegionHeap(long heap, int[] visibleMasks, int count, boolean allFragmented) {
        Random rng = new Random(0x5EED1234L);
        long cursor = 0L;
        int cameraMask = (1 << ModelQuadFacing.UNASSIGNED.ordinal())
            | (1 << ModelQuadFacing.POS_X.ordinal())
            | (1 << ModelQuadFacing.POS_Y.ordinal())
            | (1 << ModelQuadFacing.POS_Z.ordinal());
        int[] facings = {
            ModelQuadFacing.UNASSIGNED.ordinal(),
            ModelQuadFacing.POS_X.ordinal(),
            ModelQuadFacing.POS_Y.ordinal(),
            ModelQuadFacing.POS_Z.ordinal(),
            ModelQuadFacing.NEG_X.ordinal(),
            ModelQuadFacing.NEG_Y.ordinal(),
            ModelQuadFacing.NEG_Z.ordinal()
        };

        for (int s = 0; s < count; s++) {
            long ptr = SectionRenderDataUnsafe.heapPointer(heap, s);
            if (allFragmented) {
                cursor += 16L; // force gap between every section
            }
            SectionRenderDataUnsafe.setSharedBaseElement(ptr, 0L);
            SectionRenderDataUnsafe.setBaseVertex(ptr, cursor);

            int sliceMask = 0;
            long facingList = 0L;
            for (int i = 0; i < ModelQuadFacing.COUNT; i++) {
                int facing = facings[i];
                facingList |= ((long) facing) << (i * 8);
                long quads = (rng.nextInt(10) < 7) ? (8 + rng.nextInt(40)) : 0;
                long verts = quads * 4L;
                SectionRenderDataUnsafe.setVertexCount(ptr, i, verts);
                if (verts > 0) {
                    sliceMask |= (1 << facing);
                    cursor += verts;
                }
            }
            SectionRenderDataUnsafe.setSliceMask(ptr, sliceMask);
            SectionRenderDataUnsafe.setFacingList(ptr, facingList);
            visibleMasks[s] = sliceMask & cameraMask;
        }
    }

    private static void setupFrustumAndBounds(SectionCullSorter sorter, int count) {
        // Wide perspective-like frustum looking down -Z
        sorter.setFrustumPlane(0, 1.0f, 0.0f, -0.7f, 8.0f);
        sorter.setFrustumPlane(1, -1.0f, 0.0f, -0.7f, 8.0f);
        sorter.setFrustumPlane(2, 0.0f, 1.0f, -0.7f, 8.0f);
        sorter.setFrustumPlane(3, 0.0f, -1.0f, -0.7f, 8.0f);
        sorter.setFrustumPlane(4, 0.0f, 0.0f, -1.0f, 0.0f);
        sorter.setFrustumPlane(5, 0.0f, 0.0f, 1.0f, 256.0f);

        Random rng = new Random(0xC011F00DL);
        for (int i = 0; i < count; i++) {
            float x = (rng.nextFloat() - 0.5f) * 320.0f;
            float y = (rng.nextFloat() - 0.5f) * 160.0f;
            float z = -rng.nextFloat() * 240.0f;
            sorter.setSectionBounds(i, x, y, z, x + 16.0f, y + 16.0f, z + 16.0f);
        }
    }

    private static final class CountingSink implements DrawCommandSink {
        int count;
        long acc;

        @Override
        public void emit(int commandIndex, int indexCount, int baseVertex, long firstIndex) {
            count++;
            acc += indexCount + baseVertex;
        }
    }
}
