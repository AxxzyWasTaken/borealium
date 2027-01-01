package org.aurora.borealium.shader;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.caffeinemc.mods.sodium.client.gpu.device.batch.MultiDrawBatch;
import net.caffeinemc.mods.sodium.client.gpu.device.context.DrawContext;
import net.caffeinemc.mods.sodium.client.render.chunk.data.SectionRenderDataStorage;
import net.caffeinemc.mods.sodium.client.render.chunk.data.SectionRenderDataUnsafe;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import net.minecraft.resources.Identifier;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.batch.DrawCommandSink;
import org.aurora.borealium.renderopt.CutoutSectionSplitSupport;
import org.aurora.borealium.renderopt.PreparedPassDraws;
import org.aurora.borealium.renderopt.RenderOptConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for Wave 9C-1 per-section {@code CUTOUT} slim/greedy splitting:
 * <ul>
 *   <li>3-state classification ({@code ALL_CLEAN}, {@code ALL_GREEDY}, {@code MIXED}) and O(1)
 *       per-section bit checks with fail-safe fallback on untracked/uncertain regions.</li>
 *   <li>Exact per-section partitioning for mixed regions (1 dirty {@code GRASS_BLOCK} section +
 *       30 clean leaf sections), verifying draw counts, index counts, vertex offsets, coalescing,
 *       order preservation, zero double-drawing, and zero dropped sections.</li>
 *   <li>{@link PreparedPassDraws} split entries, region counters, and invalidation via
 *       {@link CutoutGreedyTracker#epoch()} and per-region {@link CutoutGreedyTracker#regionEpoch(int)}.</li>
 *   <li>Kill-switch OFF fallback and {@code NO_FADE} settled vs fading pipeline interaction.</li>
 *   <li>Opt-in benchmark telemetry guard and exact INFO line format.</li>
 * </ul>
 */
final class Wave9cCutoutPerSectionSplitTest {

    @BeforeEach
    void setUp() {
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
        RenderOptConfig.setSplitNonGreedyCutoutForTesting(null);
        BorealiumShaderOptimizer.resetForTesting();
        CutoutGreedyTracker.clearAll();
        TerrainFadeTracker.clearAll();
    }

    @AfterEach
    void tearDown() {
        RenderOptConfig.setSplitNonGreedyCutoutForTesting(null);
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
        BorealiumShaderOptimizer.resetForTesting();
        CutoutGreedyTracker.clearAll();
        TerrainFadeTracker.clearAll();
    }

    @Test
    void perSectionAndThreeStateClassificationHandlesPureMixedUncertainAndStorageFilter() throws Exception {
        // 1. Untracked region MUST fail safe to ALL_GREEDY / false
        assertFalse(CutoutGreedyTracker.isSectionClean(1, 0));
        assertFalse(CutoutGreedyTracker.isSectionClean(-1, 0));
        assertFalse(CutoutGreedyTracker.isSectionClean(1, -1));
        assertFalse(CutoutGreedyTracker.isSectionClean(1, CutoutGreedyTracker.SECTIONS_PER_REGION));
        assertNull(CutoutGreedyTracker.getDirtyMask(1));
        assertEquals(0L, CutoutGreedyTracker.regionEpoch(1));

        ChunkRenderList thirtyCleanPlusOneDirty = makeRenderList(range(0, 31));
        assertEquals(CutoutGreedyTracker.CLASS_ALL_GREEDY,
                CutoutGreedyTracker.classifyRenderList(1, thirtyCleanPlusOneDirty));
        assertTrue(CutoutGreedyTracker.isRenderListAllGreedy(1, thirtyCleanPlusOneDirty));
        assertFalse(CutoutGreedyTracker.isRenderListClean(1, thirtyCleanPlusOneDirty));

        // 2. Pure-clean region (30 clean canopy sections) -> CLASS_ALL_CLEAN (0 extra split work)
        for (int s = 0; s < 30; s++) {
            CutoutGreedyTracker.recordSectionClean(10, s);
        }
        ChunkRenderList pureCleanList = makeRenderList(range(0, 30));
        assertEquals(CutoutGreedyTracker.CLASS_ALL_CLEAN,
                CutoutGreedyTracker.classifyRenderList(10, pureCleanList));
        assertTrue(CutoutGreedyTracker.isRenderListClean(10, pureCleanList));
        assertFalse(CutoutGreedyTracker.isRenderListAllGreedy(10, pureCleanList));
        for (int s = 0; s < 30; s++) {
            assertTrue(CutoutGreedyTracker.isSectionClean(10, s));
        }

        // 3. Pure-greedy region (all visible sections dirty) -> CLASS_ALL_GREEDY
        CutoutGreedyTracker.recordSectionNeedsFull(20, 3);
        CutoutGreedyTracker.recordSectionNeedsFull(20, 7);
        ChunkRenderList pureGreedyList = makeRenderList(new int[] { 3, 7 });
        assertEquals(CutoutGreedyTracker.CLASS_ALL_GREEDY,
                CutoutGreedyTracker.classifyRenderList(20, pureGreedyList));
        assertTrue(CutoutGreedyTracker.isRenderListAllGreedy(20, pureGreedyList));
        assertFalse(CutoutGreedyTracker.isRenderListClean(20, pureGreedyList));
        assertFalse(CutoutGreedyTracker.isSectionClean(20, 3));
        assertFalse(CutoutGreedyTracker.isSectionClean(20, 7));

        // 4. Mixed forest region: 1 dirty GRASS_BLOCK section (14) + 30 clean leaf sections -> CLASS_MIXED
        for (int s = 0; s < 31; s++) {
            if (s == 14) {
                CutoutGreedyTracker.recordSectionNeedsFull(30, s);
            } else {
                CutoutGreedyTracker.recordSectionClean(30, s);
            }
        }
        assertEquals(CutoutGreedyTracker.CLASS_MIXED,
                CutoutGreedyTracker.classifyRenderList(30, thirtyCleanPlusOneDirty));
        assertFalse(CutoutGreedyTracker.isRenderListClean(30, thirtyCleanPlusOneDirty));
        assertFalse(CutoutGreedyTracker.isRenderListAllGreedy(30, thirtyCleanPlusOneDirty));
        assertFalse(CutoutGreedyTracker.isSectionClean(30, 14));
        for (int s = 0; s < 31; s++) {
            assertEquals(s != 14, CutoutGreedyTracker.isSectionClean(30, s),
                    "Unexpected cleanliness for section " + s);
        }

        // 5. If the 1 dirty section (14) is frustum-culled (not in ChunkRenderList), region is CLASS_ALL_CLEAN!
        int[] onlyCleanVisible = new int[30];
        int k = 0;
        for (int s = 0; s < 31; s++) {
            if (s != 14) {
                onlyCleanVisible[k++] = s;
            }
        }
        ChunkRenderList culledDirtyList = makeRenderList(onlyCleanVisible);
        assertEquals(CutoutGreedyTracker.CLASS_ALL_CLEAN,
                CutoutGreedyTracker.classifyRenderList(30, culledDirtyList));

        // 6. Storage-aware classification ignores sections with empty CUTOUT sliceMask == 0 (e.g. SOLID-only sections)
        SectionRenderDataStorage storage = new SectionRenderDataStorage(false);
        try {
            // Only dirty section 14 actually has CUTOUT geometry; sections 0..13 & 15..30 have sliceMask == 0
            SectionRenderDataUnsafe.setSliceMask(storage.getDataPointer(14), 0x1);
            assertEquals(CutoutGreedyTracker.CLASS_ALL_GREEDY,
                    CutoutGreedyTracker.classifyRenderList(30, thirtyCleanPlusOneDirty, storage),
                    "SOLID-only sections with sliceMask==0 must not trigger a pointless MIXED split");

            // Give clean canopy section 22 real CUTOUT geometry -> now genuinely CLASS_MIXED!
            SectionRenderDataUnsafe.setSliceMask(storage.getDataPointer(22), 0x4);
            assertEquals(CutoutGreedyTracker.CLASS_MIXED,
                    CutoutGreedyTracker.classifyRenderList(30, thirtyCleanPlusOneDirty, storage));
        } finally {
            storage.delete();
        }

        // 7. Uncertain region MUST fail safe to CLASS_ALL_GREEDY and null mask
        CutoutGreedyTracker.recordRegionUncertain(30);
        assertEquals(CutoutGreedyTracker.CLASS_ALL_GREEDY,
                CutoutGreedyTracker.classifyRenderList(30, thirtyCleanPlusOneDirty));
        assertNull(CutoutGreedyTracker.getDirtyMask(30));
        assertFalse(CutoutGreedyTracker.isSectionClean(30, 0));
    }

    @Test
    void mixedRegionPartitionRoutes30CleanToSlimAnd1DirtyToGreedyWithExactOffsetsZeroOverlapZeroDrops() {
        int regionId = 42;
        int dirtySection = 14;
        int totalSections = 31; // 30 clean canopy sections + 1 dirty GRASS_BLOCK section

        int[] sectionIndices = new int[totalSections];
        int[] baseVertices = new int[totalSections];
        int[] vertexCounts = new int[totalSections];

        int cursorVertex = 1000;
        for (int i = 0; i < totalSections; i++) {
            sectionIndices[i] = i;
            baseVertices[i] = cursorVertex;
            // Distinct quad-aligned vertex counts per section (40..160 verts)
            int verts = 40 + (i % 7) * 16;
            vertexCounts[i] = verts;
            cursorVertex += verts;
            if (i == dirtySection) {
                CutoutGreedyTracker.recordSectionNeedsFull(regionId, i);
            } else {
                CutoutGreedyTracker.recordSectionClean(regionId, i);
            }
        }
        int totalInputVertices = cursorVertex - 1000;

        long[] dirtyMask = CutoutGreedyTracker.getDirtyMask(regionId);
        assertNotNull(dirtyMask);

        // Pass A: Uncoalesced split — verifies 1-to-1 draw count, exact order, and exact offsets
        List<DrawCmd> slimUncoalesced = new ArrayList<>();
        List<DrawCmd> greedyUncoalesced = new ArrayList<>();
        CutoutSectionSplitSupport.partitionSections(
                sectionIndices, baseVertices, vertexCounts, dirtyMask, false,
                recordingSink(slimUncoalesced), recordingSink(greedyUncoalesced));

        assertEquals(30, slimUncoalesced.size(), "All 30 clean leaf sections must route to slim");
        assertEquals(1, greedyUncoalesced.size(), "Exactly 1 dirty GRASS_BLOCK section must route to greedy");

        // Verify greedy draw matches section 14 exactly
        DrawCmd greedyCmd = greedyUncoalesced.get(0);
        assertEquals((vertexCounts[dirtySection] / 4) * 6, greedyCmd.indexCount);
        assertEquals(baseVertices[dirtySection], greedyCmd.baseVertex);
        assertEquals(0L, greedyCmd.firstIndex);

        // Verify slim draws preserve exact front-to-back order and vertex offsets for all 30 clean sections
        int slimIdx = 0;
        for (int i = 0; i < totalSections; i++) {
            if (i == dirtySection) {
                continue;
            }
            DrawCmd cmd = slimUncoalesced.get(slimIdx++);
            assertEquals((vertexCounts[i] / 4) * 6, cmd.indexCount, "indexCount mismatch at section " + i);
            assertEquals(baseVertices[i], cmd.baseVertex, "baseVertex mismatch at section " + i);
            assertEquals(0L, cmd.firstIndex);
        }

        // Pass B: Coalesced split — verifies contiguous clean runs coalesce cleanly without touching dirty section
        List<DrawCmd> slimCoalesced = new ArrayList<>();
        List<DrawCmd> greedyCoalesced = new ArrayList<>();
        CutoutSectionSplitSupport.partitionSections(
                sectionIndices, baseVertices, vertexCounts, dirtyMask, true,
                recordingSink(slimCoalesced), recordingSink(greedyCoalesced));

        // Sections 0..13 are contiguous -> 1 coalesced draw; sections 15..30 are contiguous -> 1 coalesced draw!
        assertEquals(2, slimCoalesced.size(),
                "30 contiguous clean sections split around 1 dirty section should coalesce to 2 slim draws");
        assertEquals(1, greedyCoalesced.size(), "1 dirty section -> 1 greedy draw");
        assertEquals(greedyCmd, greedyCoalesced.get(0));

        // Prove bit-exact vertex coverage: every vertex in [1000, cursorVertex) is drawn ONCE and ONLY ONCE!
        BitSet covered = new BitSet(totalInputVertices);
        for (DrawCmd cmd : slimCoalesced) {
            markCoveredAndAssertNoOverlap(covered, cmd, 1000);
        }
        for (DrawCmd cmd : greedyCoalesced) {
            markCoveredAndAssertNoOverlap(covered, cmd, 1000);
        }
        assertEquals(totalInputVertices, covered.cardinality(),
                "Every single vertex must be drawn once (zero drops, zero double-drawing)");
    }

    @Test
    void preparedPassDrawsHandlesPureCleanPureGreedyMixedAndInvalidatesOnDirtyFlips() {
        PreparedPassDraws draws = new PreparedPassDraws();
        GpuBuffer sharedBuf = stubGpuBuffer();
        GpuBufferSlice sharedSlice = sharedBuf.slice();
        Object token = new Object();

        // Region 1: pure-clean (30 clean sections -> 1 slim batch)
        CutoutGreedyTracker.recordSectionClean(1, 0);
        // Region 2: pure-greedy (1 dirty section -> 1 greedy batch)
        CutoutGreedyTracker.recordSectionNeedsFull(2, 0);
        // Region 3: mixed (30 clean + 1 dirty -> 2 split batches)
        for (int s = 0; s < 30; s++) {
            CutoutGreedyTracker.recordSectionClean(3, s);
        }
        CutoutGreedyTracker.recordSectionNeedsFull(3, 30);

        long r1EpochBefore = CutoutGreedyTracker.regionEpoch(1);
        long r3EpochBefore = CutoutGreedyTracker.regionEpoch(3);
        long globalEpoch1 = CutoutGreedyTracker.epoch();

        RecordingMultiDrawBatch r1Batch = new RecordingMultiDrawBatch();
        r1Batch.put(0, 600, 0, 0L);
        r1Batch.size = 1;

        RecordingMultiDrawBatch r2Batch = new RecordingMultiDrawBatch();
        r2Batch.put(0, 60, 0, 0L);
        r2Batch.size = 1;

        RecordingMultiDrawBatch r3SlimBatch = new RecordingMultiDrawBatch();
        r3SlimBatch.put(0, 900, 0, 0L);
        r3SlimBatch.put(1, 900, 600, 0L);
        r3SlimBatch.size = 2;

        RecordingMultiDrawBatch r3GreedyBatch = new RecordingMultiDrawBatch();
        r3GreedyBatch.put(0, 36, 1200, 0L);
        r3GreedyBatch.size = 1;

        draws.beginRebuild();
        // Pure-clean region 1
        draws.appendSplitRegion(null, sharedBuf, sharedSlice, r1Batch, null, 0, 64, 0, 500L, 1, true);
        // Pure-greedy region 2
        draws.appendSplitRegion(null, sharedBuf, sharedSlice, null, r2Batch, 128, 64, 0, 500L, 2, true);
        // Mixed region 3
        draws.appendSplitRegion(null, sharedBuf, sharedSlice, r3SlimBatch, r3GreedyBatch, 256, 64, 0, 500L, 3, true);
        draws.finishRebuild(token, 1L, 1L, globalEpoch1, false);

        assertEquals(4, draws.count(), "1 pure-clean + 1 pure-greedy + 2 mixed slices = 4 draw entries");
        assertEquals(2, draws.cleanCutoutCount(), "2 slim entries (region 1 + region 3 slim slice)");
        assertEquals(1, draws.slimRegionCount());
        assertEquals(1, draws.mixedRegionCount());
        assertEquals(1, draws.greedyRegionCount());
        assertTrue(draws.isValidFor(token, 1L, 1L, globalEpoch1, false));

        // Verify mixed region 3 slim & greedy entries share identical buffer/slice/origin/time/id
        assertSame(r3SlimBatch, draws.batchAt(2));
        assertTrue(draws.isCleanCutoutAt(2));
        assertSame(r3GreedyBatch, draws.batchAt(3));
        assertFalse(draws.isCleanCutoutAt(3));
        assertSame(draws.cachedGeomBufAt(2), draws.cachedGeomBufAt(3));
        assertSame(draws.cachedGeomSliceAt(2), draws.cachedGeomSliceAt(3));
        assertEquals(draws.regionIdAt(2), draws.regionIdAt(3));
        assertEquals(draws.creationTimeAt(2), draws.creationTimeAt(3));
        assertEquals(draws.originXAt(2), draws.originXAt(3));

        // Rebuild dirty -> clean on region 3 section 30 invalidates PreparedPassDraws and region 3's epoch
        // while keeping untouched region 1's per-region epoch completely stable!
        CutoutGreedyTracker.recordSectionClean(3, 30);
        long globalEpoch2 = CutoutGreedyTracker.epoch();
        assertTrue(globalEpoch2 > globalEpoch1, "dirty -> clean flip must advance CutoutGreedyTracker.epoch()");
        assertTrue(CutoutGreedyTracker.regionEpoch(3) > r3EpochBefore,
                "Region 3's per-region epoch must advance");
        assertEquals(r1EpochBefore, CutoutGreedyTracker.regionEpoch(1),
                "Untouched region 1's per-region epoch must stay unchanged");
        assertFalse(draws.isValidFor(token, 1L, 1L, globalEpoch2, false),
                "PreparedPassDraws must invalidate on dirty -> clean transition");
        assertTrue(CutoutGreedyTracker.isRegionClean(3));

        // Rebuild clean -> dirty on region 1 section 0 invalidates again
        CutoutGreedyTracker.recordSectionNeedsFull(1, 0);
        long globalEpoch3 = CutoutGreedyTracker.epoch();
        assertTrue(globalEpoch3 > globalEpoch2, "clean -> dirty flip must advance CutoutGreedyTracker.epoch()");
        assertTrue(CutoutGreedyTracker.regionEpoch(1) > r1EpochBefore);
        assertFalse(CutoutGreedyTracker.isRegionClean(1));
    }

    @Test
    void killSwitchOffRoutesEverythingToGreedyWithoutDroppingSections() {
        RenderOptConfig.setSplitNonGreedyCutoutForTesting(false);
        assertFalse(RenderOptConfig.isSplitNonGreedyCutoutEnabled());
        assertFalse(BorealiumShaderOptimizer.isSplitNonGreedyCutoutActive());

        // Even if a region had both slim and greedy batches populated prior to disable,
        // routing with routeSlimToSlimPipeline=false emits BOTH onto the greedy pipeline (zero drops).
        PreparedPassDraws draws = new PreparedPassDraws();
        RecordingMultiDrawBatch slimBatch = new RecordingMultiDrawBatch();
        slimBatch.size = 5;
        RecordingMultiDrawBatch greedyBatch = new RecordingMultiDrawBatch();
        greedyBatch.size = 1;

        draws.beginRebuild();
        draws.appendSplitRegion(null, null, null, slimBatch, greedyBatch, 0, 0, 0, 100L, 7, false);
        draws.finishRebuild("tok", 1L, 1L, 0L, false);

        assertEquals(2, draws.count(), "Both batches must still be emitted (zero dropped sections)");
        assertEquals(0, draws.cleanCutoutCount(), "Kill-switch OFF must route 100% to greedy");
        assertTrue(draws.noneCleanCutout());
        assertEquals(0, draws.slimRegionCount());
        assertEquals(0, draws.mixedRegionCount());
        assertEquals(1, draws.greedyRegionCount());
    }

    @Test
    void splitCutoutComposesWithNoFadeSettledAndFadingPipelines() {
        BorealiumShaderOptimizer.setSgVulkaniteForTesting(true);
        BorealiumShaderOptimizer.setSgVulkaniteFadeActiveForTesting(true);
        BorealiumShaderOptimizer.setGreedyMeshingForTesting(true);

        Identifier terrainId = Identifier.parse(BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER);
        RenderPipeline baseCutout = RenderPipeline.builder()
                .withLocation(Identifier.fromNamespaceAndPath("sodium", "terrain_cutout_mixed_test"))
                .withVertexShader(terrainId)
                .withFragmentShader(terrainId)
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                .withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP)
                .withShaderDefine("ALPHA_CUTOUT", 0.5f)
                .withShaderDefine(BorealiumShaderOptimizer.DEFINE_V3)
                .withShaderDefine(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED)
                .withShaderDefine(BorealiumShaderOptimizer.DEFINE_FADE_BAYER)
                .withShaderDefine(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
                .build();

        RenderPipeline greedySettled = BorealiumShaderOptimizer.getOrCreateNoFadePipeline(baseCutout);
        RenderPipeline slimFading = BorealiumShaderOptimizer.getOrCreateSlimCutoutPipeline(baseCutout, false);
        RenderPipeline slimSettled = BorealiumShaderOptimizer.getOrCreateSlimCutoutPipeline(baseCutout, true);

        assertNotNull(greedySettled);
        assertNotNull(slimFading);
        assertNotNull(slimSettled);

        // Verify all 4 effective bucket pipelines are distinct and properly tagged for NO_FADE elapsedMs=0
        assertTrue(BorealiumShaderOptimizer.isNoFadePipeline(greedySettled));
        assertFalse(BorealiumShaderOptimizer.isSlimCutoutPipeline(greedySettled));
        assertFalse(BorealiumShaderOptimizer.isNoFadePipeline(slimFading));
        assertTrue(BorealiumShaderOptimizer.isSlimCutoutPipeline(slimFading));
        assertTrue(BorealiumShaderOptimizer.isNoFadePipeline(slimSettled));
        assertTrue(BorealiumShaderOptimizer.isSlimCutoutPipeline(slimSettled));

        // Verify settled vs fading decision agrees across both split entries of a mixed region
        TerrainFadeTracker.setFadePeriodInv(1.0f / 1000.0f);
        float fadePeriodInv = TerrainFadeTracker.getFadePeriodInv();
        TerrainFadeTracker.recordWrite(5, 0, 100);
        assertFalse(TerrainFadeTracker.isRegionSettled(5, 500, fadePeriodInv),
                "Freshly uploaded mixed region must be fading for both slim and greedy buckets");
        assertTrue(TerrainFadeTracker.isRegionSettled(5, 5_000, fadePeriodInv),
                "Settled mixed region must use NO_FADE (elapsedMs=0) for both slim and greedy buckets");
    }

    @Test
    void benchTelemetryDefaultsOffAndFormatsExactLine() {
        assertFalse(CutoutSectionSplitSupport.BENCH_TELEMETRY,
                "-Dborealium.benchTelemetry must default to false (zero overhead)");
        String line = CutoutSectionSplitSupport.formatTelemetryLine(12, 38, 2, 145, 44, 987654L, 12345L);
        assertEquals(
                "[borealium-telemetry] cutout: slimRegions=12 mixedRegions=38 greedyRegions=2 "
                        + "slimDraws=145 greedyDraws=44 slimPrims=987654 greedyPrims=12345",
                line);
    }

    private record DrawCmd(int indexCount, int baseVertex, long firstIndex) {}

    private static DrawCommandSink recordingSink(List<DrawCmd> out) {
        return (slot, indexCount, baseVertex, firstIndex) -> out.add(new DrawCmd(indexCount, baseVertex, firstIndex));
    }

    private static void markCoveredAndAssertNoOverlap(BitSet covered, DrawCmd cmd, int baseOffset) {
        assertEquals(0, cmd.indexCount % 6, "indexCount must be quad-aligned");
        int vertCount = (cmd.indexCount / 6) * 4;
        int start = cmd.baseVertex - baseOffset;
        assertTrue(start >= 0, "baseVertex out of range: " + cmd.baseVertex);
        for (int v = start; v < start + vertCount; v++) {
            assertFalse(covered.get(v), "Vertex " + (v + baseOffset) + " was drawn twice!");
            covered.set(v);
        }
    }

    private static int[] range(int startInclusive, int endExclusive) {
        int[] out = new int[endExclusive - startInclusive];
        for (int i = 0; i < out.length; i++) {
            out[i] = startInclusive + i;
        }
        return out;
    }

    private static ChunkRenderList makeRenderList(int[] sectionIndices) throws Exception {
        ChunkRenderList list = new ChunkRenderList(null);
        Field arrField = ChunkRenderList.class.getDeclaredField("sectionsWithGeometry");
        arrField.setAccessible(true);
        byte[] arr = (byte[]) arrField.get(list);
        for (int i = 0; i < sectionIndices.length; i++) {
            arr[i] = (byte) sectionIndices[i];
        }
        Field countField = ChunkRenderList.class.getDeclaredField("sectionsWithGeometryCount");
        countField.setAccessible(true);
        countField.setInt(list, sectionIndices.length);
        return list;
    }

    private static GpuBuffer stubGpuBuffer() {
        return (GpuBuffer) Proxy.newProxyInstance(
                GpuBuffer.class.getClassLoader(),
                new Class<?>[] { GpuBuffer.class },
                (proxy, method, args) -> {
                    if ("slice".equals(method.getName())) {
                        return new GpuBufferSlice((GpuBuffer) proxy, 0L, 64L);
                    }
                    if ("size".equals(method.getName())) {
                        return 64L;
                    }
                    if ("usage".equals(method.getName())) {
                        return 0;
                    }
                    if ("isClosed".equals(method.getName())) {
                        return false;
                    }
                    if ("equals".equals(method.getName())) {
                        return proxy == args[0];
                    }
                    if ("hashCode".equals(method.getName())) {
                        return System.identityHashCode(proxy);
                    }
                    return null;
                });
    }

    private static final class RecordingMultiDrawBatch extends MultiDrawBatch {
        @Override
        public void put(int slot, int count, int baseVertex, long firstIndex) {
            updateMaxElementCount(count);
        }

        @Override
        public void draw(DrawContext context) {}

        @Override
        public void delete() {}
    }
}
