package org.aurora.borealium.chunkload;

import it.unimi.dsi.fastutil.objects.Reference2ReferenceOpenHashMap;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.BuilderTaskOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import org.joml.Vector3dc;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.function.LongSupplier;
import java.util.function.ToIntFunction;

/**
 * Adaptive microsecond-budgeted chunk-upload pacer for Sodium's Render Thread.
 *
 * <p>Eliminates high-FPS frame-time spikes (e.g. 1,800 -&gt; 1,100 FPS / +354 us spikes while
 * flying and streaming chunks) when background chunk builders finish a burst of meshes in a
 * single frame, while strictly upholding four safety invariants:</p>
 * <ol>
 *   <li><b>Zero latency for player edits:</b> {@code ChunkBuildOutput.blockingTask == true}
 *       and chunks within {@link #NEARBY_IMMEDIATE_DIST_SQ} (16 blocks) of the camera are
 *       never deferred and always upload on the exact same frame.</li>
 *   <li><b>Guaranteed forward progress:</b> At least one non-disposed background output (or
 *       same-region micro-batch) is uploaded on every frame that had no urgent upload, even
 *       under a tight budget, so chunk streaming can never stall or starve.</li>
 *   <li><b>Adaptive budget &amp; backlog pressure valve:</b> Steady frames with 0–1 outputs
 *       bypass timing and allocation completely; multi-output frames target {@code ~220 us}
 *       under normal streaming and smoothly ramp up with queue depth and pending native bytes
 *       so {@code NativeBuffer} memory never bloats.</li>
 *   <li><b>Zero leaks &amp; clean toggle drain:</b> Deferred outputs live in a bounded
 *       Render-Thread deque with strict disjoint ownership against Sodium's
 *       {@code buildResults} queue; disabling Borealium mid-flight drains every deferred
 *       output immediately on the next frame, and {@link #destroyAll()} frees all deferred
 *       outputs on world unload.</li>
 * </ol>
 */
public final class ChunkUploadPacer {
    /** Squared radius (16 blocks) matching Sodium's NEARBY_REBUILD_DISTANCE for instant edits. */
    public static final float NEARBY_IMMEDIATE_DIST_SQ = 16.0f * 16.0f;

    /** Target per-frame upload budget under light streaming load (220 us). */
    public static final long BASE_BUDGET_NS = 220_000L;
    /** Mid-backlog upload budget at {@link #BACKLOG_MID_THRESHOLD} pending outputs (500 us). */
    public static final long MID_BUDGET_NS = 500_000L;
    /** High-backlog upload budget at {@link #BACKLOG_HIGH_THRESHOLD} pending outputs (1.6 ms). */
    public static final long HIGH_BUDGET_NS = 1_600_000L;
    /** Pressure-valve upload budget above {@link #BACKLOG_HIGH_THRESHOLD} (3.5 ms). */
    public static final long PRESSURE_BUDGET_NS = 3_500_000L;

    /** Ultra-high-FPS frame-time cutoff below which upload budgets tighten proportionally (1.5 ms = 667 FPS). */
    public static final long ULTRA_HIGH_FPS_FRAME_NS = 1_500_000L;
    public static final long ULTRA_HIGH_FPS_MIN_BASE_BUDGET_NS = 95_000L;
    public static final long ULTRA_HIGH_FPS_MIN_MID_BUDGET_NS = 180_000L;
    public static final long ULTRA_HIGH_FPS_MIN_HIGH_BUDGET_NS = 380_000L;

    public static final int BACKLOG_LOW_THRESHOLD = 16;
    public static final int BACKLOG_MID_THRESHOLD = 64;
    public static final int BACKLOG_HIGH_THRESHOLD = 192;
    public static final int HARD_BACKLOG_CAP = 384;
    public static final int HARD_BACKLOG_TARGET = 256;

    public static final long BYTES_SOFT_PRESSURE = 8L * 1024L * 1024L;   // 8 MiB
    public static final long BYTES_HIGH_PRESSURE = 24L * 1024L * 1024L;  // 24 MiB
    public static final long HARD_MEMORY_CAP_BYTES = 48L * 1024L * 1024L; // 48 MiB
    public static final long HARD_MEMORY_TARGET_BYTES = 32L * 1024L * 1024L; // 32 MiB

    /** Maximum items grouped into one micro-batch slice before re-checking elapsed time. */
    public static final int MAX_SLICE_ITEMS = 8;

    private static final long INITIAL_EST_ITEM_NS = 45_000L; // 45 us initial prior per section upload
    private static final long MIN_EST_ITEM_NS = 8_000L;
    private static final long MAX_EST_ITEM_NS = 500_000L;

    private final LongSupplier clockNanos;
    private final ArrayDeque<BuilderTaskOutput> deferredDeque = new ArrayDeque<>(64);
    private final Reference2ReferenceOpenHashMap<RenderSection, BuilderTaskOutput> pendingBuilds =
            new Reference2ReferenceOpenHashMap<>(64);
    private final Reference2ReferenceOpenHashMap<RenderSection, BuilderTaskOutput> pendingSorts =
            new Reference2ReferenceOpenHashMap<>(32);
    private final ArrayList<BuilderTaskOutput> immediateScratch = new ArrayList<>(16);
    private final ArrayList<BuilderTaskOutput> sliceScratch = new ArrayList<>(MAX_SLICE_ITEMS);

    private BuilderTaskOutput wakeHead;
    private long deferredBytes;
    private long currentFrameBudgetNs = BASE_BUDGET_NS;
    private long emaNsPerItem = INITIAL_EST_ITEM_NS;
    private long totalDeferredFrames;
    private long totalSupersededDestroyed;

    public ChunkUploadPacer() {
        this(System::nanoTime);
    }

    public ChunkUploadPacer(LongSupplier clockNanos) {
        this.clockNanos = (clockNanos != null) ? clockNanos : System::nanoTime;
    }

    public long nanoTime() {
        return this.clockNanos.getAsLong();
    }

    public boolean hasPending() {
        return !this.deferredDeque.isEmpty() || this.wakeHead != null;
    }

    public int pendingCount() {
        return this.deferredDeque.size();
    }

    public long pendingBytes() {
        return this.deferredBytes;
    }

    public long currentFrameBudgetNs() {
        return this.currentFrameBudgetNs;
    }

    public long emaNsPerItem() {
        return this.emaNsPerItem;
    }

    public long totalDeferredFrames() {
        return this.totalDeferredFrames;
    }

    public long totalSupersededDestroyed() {
        return this.totalSupersededDestroyed;
    }

    /**
     * Computes the adaptive microsecond upload budget (in nanoseconds) for the current frame
     * based on deferred queue depth and pending native mesh bytes.
     */
    public static long computeAdaptiveBudgetNs(int pendingCount, long pendingBytes) {
        return computeAdaptiveBudgetNs(pendingCount, pendingBytes, 0L);
    }

    /**
     * Frame-duration-aware variant of {@link #computeAdaptiveBudgetNs(int, long)}.
     *
     * <p>When {@code averageFrameDurationNs} is in the ultra-high-FPS regime
     * ({@code 0 < averageFrameDurationNs < 1.5 ms}, i.e., &gt; 667 FPS), tightens low/mid/high
     * upload slices proportionally to frame duration so a single chunk-upload frame never creates
     * a 0.9–1.6 ms 1%-low frame spike, while preserving {@link #PRESSURE_BUDGET_NS} under hard
     * native-memory or backlog pressure.</p>
     */
    public static long computeAdaptiveBudgetNs(
            int pendingCount,
            long pendingBytes,
            long averageFrameDurationNs
    ) {
        long baseBudget = BASE_BUDGET_NS;
        long midBudget = MID_BUDGET_NS;
        long highBudget = HIGH_BUDGET_NS;

        if (averageFrameDurationNs > 0L && averageFrameDurationNs < ULTRA_HIGH_FPS_FRAME_NS) {
            baseBudget = clampLong((long) (averageFrameDurationNs * 0.28),
                    ULTRA_HIGH_FPS_MIN_BASE_BUDGET_NS, BASE_BUDGET_NS);
            midBudget = clampLong((long) (averageFrameDurationNs * 0.50),
                    ULTRA_HIGH_FPS_MIN_MID_BUDGET_NS, MID_BUDGET_NS);
            highBudget = clampLong((long) (averageFrameDurationNs * 0.95),
                    ULTRA_HIGH_FPS_MIN_HIGH_BUDGET_NS, HIGH_BUDGET_NS);
        }

        long countBudget;
        if (pendingCount <= BACKLOG_LOW_THRESHOLD) {
            countBudget = baseBudget;
        } else if (pendingCount <= BACKLOG_MID_THRESHOLD) {
            double t = (double) (pendingCount - BACKLOG_LOW_THRESHOLD)
                    / (double) (BACKLOG_MID_THRESHOLD - BACKLOG_LOW_THRESHOLD);
            countBudget = baseBudget + (long) ((midBudget - baseBudget) * t);
        } else if (pendingCount <= BACKLOG_HIGH_THRESHOLD) {
            double t = (double) (pendingCount - BACKLOG_MID_THRESHOLD)
                    / (double) (BACKLOG_HIGH_THRESHOLD - BACKLOG_MID_THRESHOLD);
            countBudget = midBudget + (long) ((highBudget - midBudget) * t);
        } else {
            countBudget = PRESSURE_BUDGET_NS;
        }

        long byteBudget;
        if (pendingBytes <= BYTES_SOFT_PRESSURE) {
            byteBudget = baseBudget;
        } else if (pendingBytes <= BYTES_HIGH_PRESSURE) {
            double t = (double) (pendingBytes - BYTES_SOFT_PRESSURE)
                    / (double) (BYTES_HIGH_PRESSURE - BYTES_SOFT_PRESSURE);
            byteBudget = midBudget + (long) ((highBudget - midBudget) * t);
        } else {
            byteBudget = PRESSURE_BUDGET_NS;
        }

        return Math.max(countBudget, byteBudget);
    }

    private static long clampLong(long value, long min, long max) {
        if (value < min) {
            return min;
        }
        return Math.min(value, max);
    }

    /**
     * Returns {@code true} if {@code output} must upload on the current frame with zero deferral
     * (player block edit / blocking task or within 16 blocks of camera).
     */
    public static boolean isUrgent(BuilderTaskOutput output, Vector3dc cameraPosition) {
        if (output == null) {
            return false;
        }
        if (output instanceof ChunkBuildOutput buildOutput && buildOutput.blockingTask) {
            return true;
        }
        RenderSection section = output.section;
        if (section != null && cameraPosition != null) {
            float distSq = section.getSquaredDistance(
                    (float) cameraPosition.x(),
                    (float) cameraPosition.y(),
                    (float) cameraPosition.z()
            );
            return distSq < NEARBY_IMMEDIATE_DIST_SQ;
        }
        return false;
    }

    /**
     * Immediately drains all deferred outputs into {@code targetResults} (used when Borealium is
     * toggled off mid-flight or during an {@code updateChunksImmediately} frame) and clears
     * internal pacer state. Disposed outputs are destroyed immediately instead of queued.
     */
    public void drainAllInto(ArrayList<BuilderTaskOutput> targetResults) {
        this.wakeHead = null;
        if (this.deferredDeque.isEmpty()) {
            return;
        }
        BuilderTaskOutput item;
        while ((item = this.deferredDeque.pollFirst()) != null) {
            if (isDisposed(item)) {
                safeDestroy(item);
            } else {
                targetResults.add(item);
            }
        }
        this.pendingBuilds.clear();
        this.pendingSorts.clear();
        this.deferredBytes = 0L;
    }

    /**
     * Destroys all deferred outputs held inside the pacer (called from
     * {@code RenderSectionManager#destroy()}). The optional single wake item already placed in
     * Sodium's {@code buildResults} is destroyed by Sodium's own {@code destroy()} drain.
     */
    public void destroyAll() {
        this.wakeHead = null;
        BuilderTaskOutput item;
        while ((item = this.deferredDeque.pollFirst()) != null) {
            safeDestroy(item);
        }
        this.pendingBuilds.clear();
        this.pendingSorts.clear();
        this.deferredBytes = 0L;
    }

    /**
     * Ingests newly collected outputs from {@code incomingResults}, clears {@code incomingResults}
     * (so only outputs actually uploaded this frame are later destroyed by Sodium's caller),
     * partitions urgent vs deferred background outputs, supersedes stale same-section deferred
     * outputs, and returns the frame start timestamp in nanoseconds.
     */
    public long beginPacedFrame(ArrayList<BuilderTaskOutput> incomingResults, Vector3dc cameraPosition) {
        return beginPacedFrame(incomingResults, cameraPosition, 0L);
    }

    public long beginPacedFrame(
            ArrayList<BuilderTaskOutput> incomingResults,
            Vector3dc cameraPosition,
            long averageFrameDurationNs
    ) {
        this.immediateScratch.clear();
        BuilderTaskOutput prevWake = this.wakeHead;
        this.wakeHead = null;

        int n = incomingResults.size();
        for (int i = 0; i < n; i++) {
            BuilderTaskOutput output = incomingResults.get(i);
            if (output == null) {
                continue;
            }
            if (isDisposed(output)) {
                safeDestroy(output);
                continue;
            }
            if (isUrgent(output, cameraPosition)) {
                supersedeDeferredIfOlder(output);
                this.immediateScratch.add(output);
            } else {
                boolean isPreviousWakeHead = (output == prevWake);
                enqueueDeferred(output, isPreviousWakeHead);
            }
        }
        incomingResults.clear();

        this.currentFrameBudgetNs = computeAdaptiveBudgetNs(
                this.deferredDeque.size(), this.deferredBytes, averageFrameDurationNs);
        return this.clockNanos.getAsLong();
    }

    /**
     * Returns the urgent/immediate batch for this frame, or {@code null} if none.
     * The returned list is owned by the pacer and cleared on the next {@link #beginPacedFrame}.
     */
    public ArrayList<BuilderTaskOutput> takeImmediateBatch() {
        return this.immediateScratch.isEmpty() ? null : this.immediateScratch;
    }

    /**
     * Polls the next micro-batch slice of deferred background outputs that fits within the
     * remaining frame microsecond budget, guaranteeing at least one slice whenever
     * {@code uploadedSoFar == 0} (Rule 2: forward progress).
     *
     * <p>Returns {@code null} when either the deferred queue is empty or the budget is spent.</p>
     */
    public ArrayList<BuilderTaskOutput> pollNextBudgetedSlice(long frameStartNs, int uploadedSoFar) {
        BuilderTaskOutput first = pollNextValidDeferred();
        if (first == null) {
            return null;
        }

        boolean hardPressure = isHardPressure();
        long elapsedNs = Math.max(0L, this.clockNanos.getAsLong() - frameStartNs);
        long remainingNs = this.currentFrameBudgetNs - elapsedNs;

        if (!hardPressure && uploadedSoFar > 0) {
            if (remainingNs <= 0L) {
                pushBackFront(first);
                return null;
            }
            // Avoid overshooting the budget when remaining time is less than half an estimated upload.
            if (elapsedNs > 0L && remainingNs < (this.emaNsPerItem >>> 1)) {
                pushBackFront(first);
                return null;
            }
        }

        this.sliceScratch.clear();
        this.sliceScratch.add(first);

        RenderRegion firstRegion = getRegionSafe(first);
        long predictedSliceNs = this.emaNsPerItem;

        // Opportunistically batch consecutive same-region items while comfortably within remaining
        // budget (same-region uploads share one RegionAllocatorHandle pass), capped at
        // MAX_SLICE_ITEMS. Different regions yield back to re-check elapsed time (~20 ns) so a
        // single unexpectedly heavy chunk never causes a multi-region budget overshoot.
        while (this.sliceScratch.size() < MAX_SLICE_ITEMS) {
            BuilderTaskOutput next = peekNextValidDeferred();
            if (next == null) {
                break;
            }
            if (!hardPressure) {
                if (remainingNs <= 0L) {
                    break;
                }
                boolean sameRegion = (firstRegion != null && firstRegion == getRegionSafe(next));
                if (!sameRegion) {
                    break;
                }
                long nextPredictedNs = predictedSliceNs + this.emaNsPerItem;
                if (nextPredictedNs > remainingNs) {
                    break;
                }
                predictedSliceNs = nextPredictedNs;
            } else {
                // Under hard pressure, batch up to MAX_SLICE_ITEMS quickly until back below target watermark.
                if (this.deferredDeque.size() <= HARD_BACKLOG_TARGET
                        && this.deferredBytes <= HARD_MEMORY_TARGET_BYTES) {
                    break;
                }
            }

            BuilderTaskOutput popped = pollNextValidDeferred();
            if (popped == null) {
                break;
            }
            this.sliceScratch.add(popped);
        }

        return this.sliceScratch;
    }

    /**
     * Updates the exponential moving average of per-item upload cost from an observed slice.
     */
    public void recordObservedSlice(ArrayList<BuilderTaskOutput> slice, long observedDurationNs) {
        if (slice == null || slice.isEmpty() || observedDurationNs < 0L) {
            return;
        }
        long perItemNs = observedDurationNs / slice.size();
        if (perItemNs < MIN_EST_ITEM_NS) {
            perItemNs = MIN_EST_ITEM_NS;
        } else if (perItemNs > MAX_EST_ITEM_NS) {
            perItemNs = MAX_EST_ITEM_NS;
        }
        // Fast-adapting EMA: 75% prior + 25% new observation.
        this.emaNsPerItem = ((this.emaNsPerItem * 3L) + perItemNs) >>> 2;
    }

    /**
     * Finalizes a paced frame. If deferred background outputs remain, removes and returns the
     * next head item so the caller can push {@code ChunkJobResult.successfully(head)} back to
     * Sodium's {@code buildResults} deque, ensuring {@code processChunkBuilds} wakes up on the
     * next frame even when no new worker jobs complete.
     */
    public BuilderTaskOutput finishPacedFrame() {
        this.immediateScratch.clear();
        this.sliceScratch.clear();

        BuilderTaskOutput nextWake = pollNextValidDeferred();
        if (nextWake != null) {
            this.wakeHead = nextWake;
            this.totalDeferredFrames++;
        }
        return nextWake;
    }

    /**
     * End-to-end helper that runs one full paced frame (identical to {@code ChunkUploadPacerMixin})
     * for clean, deterministic unit testing.
     */
    public int runPacedFrame(
            ArrayList<BuilderTaskOutput> results,
            ConcurrentLinkedDeque<BuilderTaskOutput> wakeSink,
            Vector3dc cameraPosition,
            boolean active,
            boolean immediateFrame,
            ToIntFunction<ArrayList<BuilderTaskOutput>> uploader
    ) {
        return runPacedFrame(results, wakeSink, cameraPosition, 0L, active, immediateFrame, uploader);
    }

    public int runPacedFrame(
            ArrayList<BuilderTaskOutput> results,
            ConcurrentLinkedDeque<BuilderTaskOutput> wakeSink,
            Vector3dc cameraPosition,
            long averageFrameDurationNs,
            boolean active,
            boolean immediateFrame,
            ToIntFunction<ArrayList<BuilderTaskOutput>> uploader
    ) {
        if (!active || immediateFrame) {
            drainAllInto(results);
            return uploader.applyAsInt(results);
        }
        if (results.size() <= 1 && !hasPending()) {
            return uploader.applyAsInt(results);
        }

        int combinedFlags = 0;
        long frameStartNs = beginPacedFrame(results, cameraPosition, averageFrameDurationNs);
        int uploaded = 0;
        try {
            ArrayList<BuilderTaskOutput> immediateBatch = takeImmediateBatch();
            if (immediateBatch != null) {
                try {
                    combinedFlags |= uploader.applyAsInt(immediateBatch);
                    uploaded += immediateBatch.size();
                } finally {
                    results.addAll(immediateBatch);
                }
            }
            while (true) {
                ArrayList<BuilderTaskOutput> slice = pollNextBudgetedSlice(frameStartNs, uploaded);
                if (slice == null) {
                    break;
                }
                long sliceStartNs = nanoTime();
                try {
                    combinedFlags |= uploader.applyAsInt(slice);
                    uploaded += slice.size();
                } finally {
                    long sliceDurNs = nanoTime() - sliceStartNs;
                    recordObservedSlice(slice, sliceDurNs);
                    results.addAll(slice);
                }
            }
        } finally {
            BuilderTaskOutput nextWake = finishPacedFrame();
            if (nextWake != null && wakeSink != null) {
                wakeSink.addFirst(nextWake);
            }
        }
        return combinedFlags;
    }

    private boolean isHardPressure() {
        return this.deferredDeque.size() > HARD_BACKLOG_CAP
                || this.deferredBytes > HARD_MEMORY_CAP_BYTES;
    }

    private void enqueueDeferred(BuilderTaskOutput output, boolean toFront) {
        RenderSection section = output.section;
        Reference2ReferenceOpenHashMap<RenderSection, BuilderTaskOutput> index = indexFor(output);
        if (section != null) {
            BuilderTaskOutput existing = index.get(section);
            if (existing != null) {
                if (existing == output) {
                    return;
                }
                if (output.submitTime >= existing.submitTime) {
                    // Newer build supersedes older deferred build: free older NativeBuffer immediately.
                    removeFromDequeAndAccount(existing);
                    safeDestroy(existing);
                    this.totalSupersededDestroyed++;
                } else {
                    // Incoming output is strictly older than an already-queued output: discard incoming.
                    safeDestroy(output);
                    this.totalSupersededDestroyed++;
                    return;
                }
            }
            index.put(section, output);
        }
        if (toFront) {
            this.deferredDeque.addFirst(output);
        } else {
            this.deferredDeque.addLast(output);
        }
        this.deferredBytes += safeResultSize(output);
    }

    private void supersedeDeferredIfOlder(BuilderTaskOutput urgentOutput) {
        RenderSection section = urgentOutput.section;
        if (section == null) {
            return;
        }
        Reference2ReferenceOpenHashMap<RenderSection, BuilderTaskOutput> index = indexFor(urgentOutput);
        BuilderTaskOutput existing = index.get(section);
        if (existing != null && urgentOutput.submitTime >= existing.submitTime) {
            index.remove(section);
            removeFromDequeAndAccount(existing);
            safeDestroy(existing);
            this.totalSupersededDestroyed++;
        }
    }

    private BuilderTaskOutput pollNextValidDeferred() {
        BuilderTaskOutput item;
        while ((item = this.deferredDeque.pollFirst()) != null) {
            untrackAfterRemove(item);
            if (isDisposed(item)) {
                safeDestroy(item);
                continue;
            }
            return item;
        }
        return null;
    }

    private BuilderTaskOutput peekNextValidDeferred() {
        while (!this.deferredDeque.isEmpty()) {
            BuilderTaskOutput head = this.deferredDeque.peekFirst();
            if (head == null) {
                return null;
            }
            if (isDisposed(head)) {
                this.deferredDeque.pollFirst();
                untrackAfterRemove(head);
                safeDestroy(head);
                continue;
            }
            return head;
        }
        return null;
    }

    private void pushBackFront(BuilderTaskOutput item) {
        this.deferredDeque.addFirst(item);
        this.deferredBytes += safeResultSize(item);
        if (item.section != null) {
            indexFor(item).put(item.section, item);
        }
    }

    private void removeFromDequeAndAccount(BuilderTaskOutput target) {
        if (this.deferredDeque.removeFirstOccurrence(target)) {
            this.deferredBytes = Math.max(0L, this.deferredBytes - safeResultSize(target));
        }
    }

    private void untrackAfterRemove(BuilderTaskOutput item) {
        this.deferredBytes = Math.max(0L, this.deferredBytes - safeResultSize(item));
        RenderSection section = item.section;
        if (section != null) {
            Reference2ReferenceOpenHashMap<RenderSection, BuilderTaskOutput> index = indexFor(item);
            if (index.get(section) == item) {
                index.remove(section);
            }
        }
    }

    private Reference2ReferenceOpenHashMap<RenderSection, BuilderTaskOutput> indexFor(BuilderTaskOutput output) {
        return (output instanceof ChunkBuildOutput) ? this.pendingBuilds : this.pendingSorts;
    }

    private static boolean isDisposed(BuilderTaskOutput output) {
        return output.section == null || output.section.isDisposed();
    }

    private static RenderRegion getRegionSafe(BuilderTaskOutput output) {
        return (output != null && output.section != null) ? output.section.getRegion() : null;
    }

    private static long safeResultSize(BuilderTaskOutput output) {
        try {
            long sz = output.getResultSize();
            return Math.max(0L, sz);
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static void safeDestroy(BuilderTaskOutput output) {
        if (output != null) {
            output.destroy();
        }
    }
}
