package org.aurora.borealium.renderopt;

import net.caffeinemc.mods.sodium.client.gpu.device.batch.MultiDrawBatch;
import net.caffeinemc.mods.sodium.client.gpu.device.batch.VKIndirectDrawBatch;
import net.caffeinemc.mods.sodium.client.gpu.device.batch.VKMultiDrawBatch;
import net.caffeinemc.mods.sodium.client.render.chunk.data.SectionRenderDataStorage;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import org.aurora.borealium.BorealiumMod;
import org.aurora.borealium.batch.CoalescedBatchState;
import org.aurora.borealium.batch.DrawCommandSink;
import org.aurora.borealium.batch.IndirectDrawCoalescer;
import org.aurora.borealium.mixin.renderopt.VKIndirectDrawBatchAccessor;
import org.aurora.borealium.mixin.renderopt.VKMultiDrawBatchAccessor;
import org.aurora.borealium.shader.BorealiumShaderOptimizer;
import org.aurora.borealium.shader.CutoutGreedyTracker;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkDrawIndexedIndirectCommand;
import org.lwjgl.vulkan.VkMultiDrawIndexedInfoEXT;

/**
 * Coordinates single-pass per-section {@code CUTOUT} slim/greedy batch splitting and opt-in
 * benchmark telemetry ({@code -Dborealium.benchTelemetry=true}, default {@code false}).
 *
 * <p>Kept out of mixin classes to obey the zero-inner-class mixin hygiene rule and remain
 * directly unit-testable without launching Minecraft.</p>
 */
public final class CutoutSectionSplitSupport {
    /**
     * Startup-constant opt-in telemetry guard ({@code -Dborealium.benchTelemetry=true}).
     * When {@code false} (default), JIT constant-folds all telemetry branches to zero instructions.
     */
    public static final boolean BENCH_TELEMETRY = Boolean.getBoolean("borealium.benchTelemetry");

    public static final int TELEMETRY_INTERVAL_FRAMES = 300;

    private static final ThreadLocal<IndirectDrawCoalescer> SLIM_COALESCER =
            ThreadLocal.withInitial(IndirectDrawCoalescer::new);

    // Render-thread confined active split state during DefaultChunkRenderer.fillCommandBuffer()
    private static MultiDrawBatch activePrimaryBatch;
    private static MultiDrawBatch activeSlimBatch;
    private static long[] activeDirtyMask;
    private static IndirectDrawCoalescer activeSlimCoalescer;

    private static int telemetryFrameCounter;

    private CutoutSectionSplitSupport() {}

    /**
     * Evaluates whether a {@code CUTOUT} region's {@code fillCommandBuffer} pass should run in
     * per-section split mode ({@code CLASS_MIXED}).
     *
     * <p>For pure-clean ({@code CLASS_ALL_CLEAN}) and pure-greedy ({@code CLASS_ALL_GREEDY})
     * regions, returns {@code false} without allocating any secondary {@link MultiDrawBatch} and
     * records {@code splitActive = false} alongside the region's current epoch.</p>
     */
    public static boolean beginFillForCutout(
            MultiDrawBatch primaryBatch,
            RenderRegion region,
            SectionRenderDataStorage storage,
            ChunkRenderList renderList,
            boolean coalesceEnabled) {
        if (primaryBatch == null || !(region instanceof CutoutSplitRegionAccess splitAccess)) {
            return false;
        }
        if (activePrimaryBatch != null) {
            // Defensive: never nest active split state
            return false;
        }
        if (!RenderOptConfig.isEnabled() || !BorealiumShaderOptimizer.isSplitNonGreedyCutoutActive()) {
            if (splitAccess.renderopt$isCutoutSplitActive()) {
                splitAccess.renderopt$clearSlimCutoutBatch();
            }
            return false;
        }

        int regionId = region.getId();
        long regionEpoch = CutoutGreedyTracker.regionEpoch(regionId);
        int classification = CutoutGreedyTracker.classifyRenderList(regionId, renderList, storage);
        if (classification != CutoutGreedyTracker.CLASS_MIXED) {
            MultiDrawBatch existingSlim = splitAccess.renderopt$getSlimCutoutBatch();
            if (existingSlim != null) {
                existingSlim.clear();
            }
            splitAccess.renderopt$setCutoutSplitState(false, regionEpoch);
            return false;
        }

        long[] dirtyMask = CutoutGreedyTracker.getDirtyMask(regionId);
        if (dirtyMask == null) {
            MultiDrawBatch existingSlim = splitAccess.renderopt$getSlimCutoutBatch();
            if (existingSlim != null) {
                existingSlim.clear();
            }
            splitAccess.renderopt$setCutoutSplitState(false, regionEpoch);
            return false;
        }

        MultiDrawBatch slimBatch = splitAccess.renderopt$getOrCreateSlimCutoutBatch();
        slimBatch.clear();
        slimBatch.isFilled = true;

        IndirectDrawCoalescer slimCoalescer = null;
        if (coalesceEnabled) {
            slimCoalescer = SLIM_COALESCER.get();
            if (slimCoalescer.isBatchActive()) {
                // Defensive: abort split if re-entrant on the same thread
                slimBatch.clear();
                splitAccess.renderopt$setCutoutSplitState(false, regionEpoch);
                return false;
            }
            slimCoalescer.beginBatch(slimBatch, true);
        }

        activePrimaryBatch = primaryBatch;
        activeSlimBatch = slimBatch;
        activeDirtyMask = dirtyMask;
        activeSlimCoalescer = slimCoalescer;
        splitAccess.renderopt$setCutoutSplitState(true, regionEpoch);
        return true;
    }

    /**
     * Fast single-reference check on the {@code fillCommandBuffer} hot path.
     */
    public static boolean isSplitActiveFor(MultiDrawBatch batch) {
        return activePrimaryBatch != null && activePrimaryBatch == batch;
    }

    /**
     * Returns {@code true} iff {@code sectionIndex} in the currently active mixed region is clean
     * (eligible for the slim non-greedy CUTOUT batch).
     */
    public static boolean isActiveSectionClean(int sectionIndex) {
        return CutoutGreedyTracker.isSectionCleanInMask(activeDirtyMask, sectionIndex);
    }

    /**
     * If indirect coalescing is active for the current split fill, submits the clean section's
     * slices to the secondary slim coalescer and returns {@code true}. Returns {@code false} when
     * coalescing is disabled so the caller can forward directly to vanilla
     * {@code addSharedIndexedDrawCommands(activeSlimBatch(), pMeshData, slices)}.
     */
    public static boolean submitSlimIfCoalescing(long pMeshData, int slices) {
        IndirectDrawCoalescer coalescer = activeSlimCoalescer;
        if (coalescer != null) {
            coalescer.submitSectionSlices(pMeshData, slices);
            return true;
        }
        return false;
    }

    /**
     * Returns the active secondary slim {@link MultiDrawBatch} during an active split fill.
     */
    public static MultiDrawBatch activeSlimBatch() {
        return activeSlimBatch;
    }

    /**
     * Finishes the active split fill, flushing the secondary slim coalescer (if active) and
     * clearing thread-confined split state.
     */
    public static void endFillForCutout() {
        IndirectDrawCoalescer coalescer = activeSlimCoalescer;
        MultiDrawBatch slimBatch = activeSlimBatch;
        activePrimaryBatch = null;
        activeSlimBatch = null;
        activeDirtyMask = null;
        activeSlimCoalescer = null;

        if (coalescer != null) {
            coalescer.finishBatch();
            if (slimBatch instanceof CoalescedBatchState state) {
                state.borealium$setUncoalescedDrawCount(coalescer.lastInputCount());
            }
        }
    }

    /**
     * Validates a cached {@code CUTOUT} region before {@code DefaultChunkRenderer.prepare()} tests
     * {@code !batch.isFilled}. Clears both primary and slim batches whenever the region's
     * {@link CutoutGreedyTracker#regionEpoch(int)} changed or when split mode toggled off while
     * the region held split batches (preventing any dropped sections on disable).
     */
    public static void validateCachedCutoutBatchBeforeFill(RenderRegion region, MultiDrawBatch batch) {
        if (batch == null || !batch.isFilled || !(region instanceof CutoutSplitRegionAccess splitAccess)) {
            return;
        }
        boolean wantSplit = RenderOptConfig.isEnabled() && BorealiumShaderOptimizer.isSplitNonGreedyCutoutActive();
        if (!wantSplit) {
            if (splitAccess.renderopt$isCutoutSplitActive()) {
                batch.clear();
                splitAccess.renderopt$clearSlimCutoutBatch();
            }
            return;
        }
        long regionEpoch = CutoutGreedyTracker.regionEpoch(region.getId());
        if (splitAccess.renderopt$getCutoutSplitEpoch() != regionEpoch) {
            batch.clear();
            splitAccess.renderopt$clearSlimCutoutBatch();
        }
    }

    /**
     * Pure partitioning helper (mirroring {@code fillCommandBuffer}'s single-pass routing) used to
     * verify exact per-section routing, draw counts, vertex offsets, and coalescing in unit tests.
     *
     * <p>Each section {@code i} has {@code sectionIndices[i]}, {@code baseVertices[i]}, and
     * {@code vertexCounts[i]} (quad-aligned). Sections whose bit in {@code dirtyMask} is {@code 0}
     * route to {@code slimSink}; dirty sections (or any section when {@code dirtyMask == null})
     * route to {@code greedySink}, preserving exact input order within each bucket.</p>
     */
    public static void partitionSections(
            int[] sectionIndices,
            int[] baseVertices,
            int[] vertexCounts,
            long[] dirtyMask,
            boolean coalesce,
            DrawCommandSink slimSink,
            DrawCommandSink greedySink) {
        IndirectDrawCoalescer slim = new IndirectDrawCoalescer();
        IndirectDrawCoalescer greedy = new IndirectDrawCoalescer();
        slim.begin(slimSink, coalesce);
        greedy.begin(greedySink, coalesce);
        try {
            for (int i = 0; i < sectionIndices.length; i++) {
                int vCount = vertexCounts[i];
                if (vCount <= 0) {
                    continue;
                }
                if (CutoutGreedyTracker.isSectionCleanInMask(dirtyMask, sectionIndices[i])) {
                    slim.submitVertices(vCount, baseVertices[i], 0L);
                } else {
                    greedy.submitVertices(vCount, baseVertices[i], 0L);
                }
            }
        } finally {
            slim.finish();
            greedy.finish();
        }
    }

    /**
     * Opt-in periodic telemetry logger gated behind {@link #BENCH_TELEMETRY}.
     * Logs a single clean INFO line once every {@link #TELEMETRY_INTERVAL_FRAMES} CUTOUT frames.
     */
    public static void maybeLogTelemetry(PreparedPassDraws flat) {
        if (!BENCH_TELEMETRY || flat == null) {
            return;
        }
        int frame = ++telemetryFrameCounter;
        if ((frame % TELEMETRY_INTERVAL_FRAMES) != 0) {
            return;
        }
        int drawEntries = flat.count();
        int slimDraws = 0;
        int greedyDraws = 0;
        long slimPrims = 0L;
        long greedyPrims = 0L;
        for (int i = 0; i < drawEntries; i++) {
            MultiDrawBatch batch = flat.batchAt(i);
            if (batch == null || batch.size <= 0) {
                continue;
            }
            long prims = countBatchPrimitives(batch);
            if (flat.isCleanCutoutAt(i)) {
                slimDraws += batch.size;
                slimPrims += prims;
            } else {
                greedyDraws += batch.size;
                greedyPrims += prims;
            }
        }
        BorealiumMod.LOGGER.info(formatTelemetryLine(
                flat.slimRegionCount(),
                flat.mixedRegionCount(),
                flat.greedyRegionCount(),
                slimDraws,
                greedyDraws,
                slimPrims,
                greedyPrims));
    }

    /**
     * Formats the exact 1-line benchmark telemetry payload.
     */
    public static String formatTelemetryLine(
            int slimRegions,
            int mixedRegions,
            int greedyRegions,
            int slimDraws,
            int greedyDraws,
            long slimPrims,
            long greedyPrims) {
        return "[borealium-telemetry] cutout: slimRegions=" + slimRegions
                + " mixedRegions=" + mixedRegions
                + " greedyRegions=" + greedyRegions
                + " slimDraws=" + slimDraws
                + " greedyDraws=" + greedyDraws
                + " slimPrims=" + slimPrims
                + " greedyPrims=" + greedyPrims;
    }

    /**
     * Counts total triangle primitives ({@code sum(indexCount) / 3}) in a Vulkan Sodium
     * {@link MultiDrawBatch}. Only invoked once every {@link #TELEMETRY_INTERVAL_FRAMES} frames
     * when {@code -Dborealium.benchTelemetry=true}.
     */
    public static long countBatchPrimitives(MultiDrawBatch batch) {
        if (batch == null || batch.size <= 0) {
            return 0L;
        }
        long ptr = 0L;
        long stride = 0L;
        if (batch instanceof VKIndirectDrawBatch) {
            ptr = ((VKIndirectDrawBatchAccessor) batch).renderopt$getCommandsPtr();
            stride = VkDrawIndexedIndirectCommand.SIZEOF;
        } else if (batch instanceof VKMultiDrawBatch) {
            ptr = ((VKMultiDrawBatchAccessor) batch).renderopt$getCommandsPtr();
            stride = VkMultiDrawIndexedInfoEXT.SIZEOF;
        }
        if (ptr == 0L || stride <= 0L) {
            return 0L;
        }
        long totalIndices = 0L;
        int n = batch.size;
        for (int i = 0; i < n; i++) {
            totalIndices += Integer.toUnsignedLong(MemoryUtil.memGetInt(ptr + i * stride));
        }
        return totalIndices / 3L;
    }
}
