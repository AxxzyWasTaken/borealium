package org.aurora.borealium.renderopt;

import net.caffeinemc.mods.sodium.client.gpu.device.batch.MultiDrawBatch;

/**
 * Duck interface mixed into Sodium's {@code RenderRegion} to hold a lazily-allocated secondary
 * {@link MultiDrawBatch} for per-section {@code CUTOUT} slim/greedy splitting on mixed regions.
 *
 * <p>Pure-clean ({@code ALL_CLEAN}), pure-greedy ({@code ALL_GREEDY}), {@code SOLID}, and
 * {@code TRANSLUCENT} regions never allocate the secondary batch.</p>
 */
public interface CutoutSplitRegionAccess {
    /** Returns the existing secondary slim CUTOUT batch, or {@code null} if never allocated. */
    MultiDrawBatch renderopt$getSlimCutoutBatch();

    /** Lazily allocates (if needed) and returns the secondary slim CUTOUT batch. */
    MultiDrawBatch renderopt$getOrCreateSlimCutoutBatch();

    /** Returns {@code true} iff the region's cached CUTOUT batches were filled in per-section split mode. */
    boolean renderopt$isCutoutSplitActive();

    /** Records the split mode and {@code CutoutGreedyTracker.regionEpoch(regionId)} used for the current CUTOUT fill. */
    void renderopt$setCutoutSplitState(boolean splitActive, long regionEpoch);

    /** Returns the {@code CutoutGreedyTracker.regionEpoch(regionId)} captured when CUTOUT was last filled. */
    long renderopt$getCutoutSplitEpoch();

    /** Clears the secondary slim CUTOUT batch and resets split state (without freeing native memory). */
    void renderopt$clearSlimCutoutBatch();
}
