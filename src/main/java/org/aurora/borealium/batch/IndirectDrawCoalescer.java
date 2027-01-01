package org.aurora.borealium.batch;

import net.caffeinemc.mods.sodium.client.gpu.device.batch.MultiDrawBatch;
import net.caffeinemc.mods.sodium.client.model.quad.properties.ModelQuadFacing;
import net.caffeinemc.mods.sodium.client.render.chunk.data.SectionRenderDataUnsafe;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.util.UInt32;
import org.aurora.borealium.api.BorealiumMetrics;

/**
 * Zero-allocation, branch-light contiguous indirect draw coalescer for Sodium's RenderPearl
 * Vulkan indirect and multi-draw terrain batches.
 *
 * <p>Merges adjacent draw commands within a single {@code RenderRegion} whenever:
 * <ul>
 *   <li>Coalescing is enabled (shared-index, non-translucent passes only).</li>
 *   <li>Both draws share {@code firstIndex == 0L} (the global {@code SharedQuadIndexBuffer}).</li>
 *   <li>{@code prevBaseVertex + prevVertexCount == nextBaseVertex} (strictly contiguous in the
 *       region's geometry vertex arena, preserving exact draw order including front-to-back).</li>
 *   <li>The combined quad/index count stays within {@code maxIndicesPerDraw} (capped safely below
 *       {@code SharedQuadIndexBuffer}'s 32-bit byte-size growth limit).</li>
 * </ul>
 *
 * <p>Visual invariance: Sodium's chunk vertex shader ({@code block_layer_opaque.vsh} /
 * {@code chunk_vertex.glsl}) reads {@code _draw_id} per-vertex from {@code a_LightAndData[3]},
 * never from {@code gl_DrawID} or {@code gl_VertexIndex}, and push constants
 * ({@code u_RegionOffset}, {@code u_CurrentTime}, {@code u_RegionID}) are constant across a
 * {@code RenderRegion}. Merging contiguous quad spans with {@code firstIndex == 0} therefore
 * produces bit-for-bit identical vertices, attributes, and triangle winding order.
 */
public final class IndirectDrawCoalescer {
    public static final int INDICES_PER_QUAD = 6;
    public static final int VERTICES_PER_QUAD = 4;

    /**
     * Hard overflow-safe quad cap for Sodium's {@code SharedQuadIndexBuffer}:
     * {@code SharedQuadIndexBuffer.grow(maxPrimitives)} computes {@code maxPrimitives * 24}
     * in signed 32-bit {@code int} and {@code getNextSize} can double {@code maxPrimitives}.
     * Keeping quads &lt;= {@code (Integer.MAX_VALUE / 24) / 2} prevents 32-bit overflow even
     * under 2x growth.
     */
    public static final int SAFE_MAX_SHARED_QUADS = (Integer.MAX_VALUE / 24) / 2;
    public static final int SAFE_MAX_SHARED_INDICES = SAFE_MAX_SHARED_QUADS * INDICES_PER_QUAD;

    /**
     * Default per-command coalescing cap: 65,536 quads = 393,216 indices (~1.5 MiB shared index
     * buffer, compact enough for Apple Silicon SLC while coalescing virtually all contiguous runs
     * in a 256-section region).
     */
    public static final int DEFAULT_MAX_COALESCED_QUADS = 65_536;
    public static final int DEFAULT_MAX_COALESCED_INDICES = DEFAULT_MAX_COALESCED_QUADS * INDICES_PER_QUAD;

    /**
     * Default hard slot capacity matching Sodium's {@code RenderRegion.getCachedBatch(pass)}
     * allocation ({@code ModelQuadFacing.COUNT * RenderRegion.REGION_SIZE + 1 = 1793}).
     */
    public static final int DEFAULT_MAX_BATCH_CAPACITY = ModelQuadFacing.COUNT * RenderRegion.REGION_SIZE + 1;

    private static final ThreadLocal<IndirectDrawCoalescer> THREAD_LOCAL =
        ThreadLocal.withInitial(IndirectDrawCoalescer::new);

    private final int maxIndicesPerDraw;
    private final int maxQuadsPerDraw;
    private final int maxVerticesPerDraw;

    // Active output target (exactly one is non-null between begin* and finish*)
    private MultiDrawBatch targetBatch;
    private DrawCommandSink targetSink;
    private int maxBatchCapacity = DEFAULT_MAX_BATCH_CAPACITY;

    private boolean coalescingEnabled;
    private boolean hasPending;
    private long pendingBaseVertex;
    private long pendingVertexCount;
    private long pendingEndVertex;

    private int startEmittedCount;
    private int emittedCount;
    private int inputCount;
    private int lastEmittedCount;
    private int lastInputCount;

    public IndirectDrawCoalescer() {
        this(DEFAULT_MAX_COALESCED_INDICES);
    }

    /**
     * Creates a coalescer with a custom maximum index count per emitted command.
     * The limit is rounded down to a whole number of quads (multiple of 6) and clamped to
     * {@link #SAFE_MAX_SHARED_INDICES}.
     */
    public IndirectDrawCoalescer(int maxIndicesPerDraw) {
        if (maxIndicesPerDraw < INDICES_PER_QUAD) {
            throw new IllegalArgumentException(
                "maxIndicesPerDraw must be at least " + INDICES_PER_QUAD + ", got " + maxIndicesPerDraw);
        }
        int clampedIndices = Math.min(maxIndicesPerDraw, SAFE_MAX_SHARED_INDICES);
        this.maxQuadsPerDraw = clampedIndices / INDICES_PER_QUAD;
        this.maxIndicesPerDraw = this.maxQuadsPerDraw * INDICES_PER_QUAD;
        this.maxVerticesPerDraw = this.maxQuadsPerDraw * VERTICES_PER_QUAD;
    }

    public static IndirectDrawCoalescer threadLocal() {
        return THREAD_LOCAL.get();
    }

    public int maxIndicesPerDraw() {
        return this.maxIndicesPerDraw;
    }

    public int maxQuadsPerDraw() {
        return this.maxQuadsPerDraw;
    }

    public boolean isBatchActive() {
        return this.targetBatch != null;
    }

    public boolean isBatchActiveFor(MultiDrawBatch batch) {
        return batch != null && this.targetBatch == batch;
    }

    /**
     * Begins a coalescing pass targeting a Sodium {@link MultiDrawBatch} directly with zero
     * wrapper/lambda allocation, bounded by {@link #DEFAULT_MAX_BATCH_CAPACITY}.
     */
    public void beginBatch(MultiDrawBatch batch, boolean coalescingEnabled) {
        beginBatch(batch, coalescingEnabled, DEFAULT_MAX_BATCH_CAPACITY);
    }

    /**
     * Begins a coalescing pass targeting a Sodium {@link MultiDrawBatch} directly with an explicit
     * hard slot capacity guard ({@code maxCapacity}).
     */
    public void beginBatch(MultiDrawBatch batch, boolean coalescingEnabled, int maxCapacity) {
        if (maxCapacity <= 0) {
            throw new IllegalArgumentException("maxCapacity must be positive, got " + maxCapacity);
        }
        this.targetBatch = batch;
        this.targetSink = null;
        this.maxBatchCapacity = maxCapacity;
        this.coalescingEnabled = coalescingEnabled;
        this.hasPending = false;
        this.pendingBaseVertex = 0L;
        this.pendingVertexCount = 0L;
        this.pendingEndVertex = 0L;
        this.startEmittedCount = batch.size;
        this.emittedCount = batch.size;
        this.inputCount = 0;
    }

    /**
     * Begins a coalescing pass targeting a generic {@link DrawCommandSink}.
     */
    public void begin(DrawCommandSink sink, boolean coalescingEnabled) {
        this.targetBatch = null;
        this.targetSink = sink;
        this.maxBatchCapacity = DEFAULT_MAX_BATCH_CAPACITY;
        this.coalescingEnabled = coalescingEnabled;
        this.hasPending = false;
        this.pendingBaseVertex = 0L;
        this.pendingVertexCount = 0L;
        this.pendingEndVertex = 0L;
        this.startEmittedCount = 0;
        this.emittedCount = 0;
        this.inputCount = 0;
    }

    /**
     * Submits all visible non-empty facing slices from a single Sodium section's unsafe render data.
     * Contiguous slices both within this section and across consecutive sections in the same
     * {@code RenderRegion} are coalesced in a single pass.
     */
    public void submitSectionSlices(long pMeshData, int sliceMask) {
        long baseElement = SectionRenderDataUnsafe.getBaseElement(pMeshData);
        long facingList = SectionRenderDataUnsafe.getFacingList(pMeshData);
        long baseVertex = SectionRenderDataUnsafe.getBaseVertex(pMeshData);

        for (int i = 0; i < ModelQuadFacing.COUNT; i++) {
            long vertexCount = SectionRenderDataUnsafe.getVertexCount(pMeshData, i);
            if (vertexCount == 0L) {
                continue;
            }
            int facing = (int) ((facingList >>> (i << 3)) & 0xFFL);
            if (((sliceMask >>> facing) & 1) != 0) {
                submitVertexRange(vertexCount, baseVertex, baseElement);
            }
            baseVertex += vertexCount;
        }
    }

    /**
     * Submits a quad draw command specified by vertex count (must be a multiple of 4 for quad
     * geometry). Used directly on the hot path from {@code DefaultChunkRenderer.fillCommandBuffer}
     * to avoid redundant divide-by-6 operations.
     */
    public void submitVertexRange(long vertexCount, long baseVertex, long firstIndex) {
        if (vertexCount <= 0L) {
            return;
        }

        this.inputCount++;

        // Only coalesce shared-index (firstIndex == 0) non-translucent quad draws
        if (!this.coalescingEnabled || firstIndex != 0L || (vertexCount & 3L) != 0L) {
            flushPending();
            int indexCount = UInt32.uncheckedDowncast((vertexCount >>> 2) * 6L);
            emitRaw(indexCount, UInt32.uncheckedDowncast(baseVertex), firstIndex);
            return;
        }

        submitCoalescableVertices(vertexCount, baseVertex);
    }

    /**
     * Convenience overload taking signed {@code int} vertex count and base vertex.
     */
    public void submitVertices(int vertexCount, int baseVertex, long firstIndex) {
        if (vertexCount <= 0) {
            return;
        }
        submitVertexRange(vertexCount, Integer.toUnsignedLong(baseVertex), firstIndex);
    }

    /**
     * Submits an indexed draw command specified by {@code (indexCount, baseVertex, firstIndex)}.
     * Non-zero {@code firstIndex}, non-quad index counts, or disabled coalescing pass straight
     * through after flushing any pending run to preserve exact draw order.
     */
    public void submitIndexed(int indexCount, int baseVertex, long firstIndex) {
        if (indexCount <= 0) {
            return;
        }

        this.inputCount++;

        if (!this.coalescingEnabled || firstIndex != 0L || (indexCount % INDICES_PER_QUAD) != 0) {
            flushPending();
            emitRaw(indexCount, baseVertex, firstIndex);
            return;
        }

        long vertexCount = (indexCount / INDICES_PER_QUAD) * (long) VERTICES_PER_QUAD;
        submitCoalescableVertices(vertexCount, Integer.toUnsignedLong(baseVertex));
    }

    private void submitCoalescableVertices(long vertexCount, long baseVertex) {
        // Never split a single oversized input slice into multiple draws: vanilla Sodium emits 1
        // draw per facing slice without a 65,536-quad split, so emitting 1 draw preserves the
        // invariant emittedCount <= inputCount <= 1,792 < 1,793 and prevents pCommands OOB writes.
        if (vertexCount > this.maxVerticesPerDraw) {
            flushPending();
            emitRaw(
                UInt32.uncheckedDowncast((vertexCount >>> 2) * 6L),
                UInt32.uncheckedDowncast(baseVertex),
                0L
            );
            return;
        }

        if (this.hasPending) {
            long combinedVertices = this.pendingVertexCount + vertexCount;
            if (this.pendingEndVertex == baseVertex
                && combinedVertices <= this.maxVerticesPerDraw
                && this.pendingBaseVertex + combinedVertices <= 0xFFFF_FFFFL) {
                this.pendingVertexCount = combinedVertices;
                this.pendingEndVertex = baseVertex + vertexCount;
                return;
            }
            flushPending();
        }

        this.hasPending = true;
        this.pendingBaseVertex = baseVertex;
        this.pendingVertexCount = vertexCount;
        this.pendingEndVertex = baseVertex + vertexCount;
    }

    /**
     * Flushes any pending coalesced command without closing the active sink/batch.
     * Useful as a region or state barrier when reusing a sink across independent segments.
     */
    public void flushPending() {
        if (!this.hasPending) {
            return;
        }
        int indexCount = UInt32.uncheckedDowncast((this.pendingVertexCount >>> 2) * 6L);
        int baseVertex = UInt32.uncheckedDowncast(this.pendingBaseVertex);
        emitRaw(indexCount, baseVertex, 0L);
        this.hasPending = false;
        this.pendingVertexCount = 0L;
    }

    /**
     * Finishes a {@link MultiDrawBatch} pass, flushing the tail command and updating
     * {@code batch.size}. Returns the final command count in the batch.
     */
    public int finishBatch() {
        try {
            flushPending();
        } finally {
            int finalSize = this.emittedCount;
            if (this.targetBatch != null) {
                this.targetBatch.size = finalSize;
                this.targetBatch = null;
            }
            this.hasPending = false;
            this.pendingVertexCount = 0L;
            this.lastEmittedCount = finalSize - this.startEmittedCount;
            this.lastInputCount = this.inputCount;
        }
        return this.emittedCount;
    }

    /**
     * Finishes a {@link DrawCommandSink} pass and returns the number of emitted commands.
     */
    public int finish() {
        try {
            flushPending();
        } finally {
            int finalSize = this.emittedCount;
            this.targetSink = null;
            this.targetBatch = null;
            this.hasPending = false;
            this.pendingVertexCount = 0L;
            this.lastEmittedCount = finalSize - this.startEmittedCount;
            this.lastInputCount = this.inputCount;
        }
        return this.emittedCount;
    }

    /**
     * Finishes a {@link DrawCommandSink} pass and records the before/after draw counts into
     * {@link BorealiumMetrics#INSTANCE}.
     */
    public int finishAndRecordMetrics() {
        int emitted = finish();
        recordFrameMetrics(this.lastInputCount, emitted);
        return emitted;
    }

    public int lastInputCount() {
        return this.lastInputCount;
    }

    public int lastEmittedCount() {
        return this.lastEmittedCount;
    }

    public static void recordFrameMetrics(int drawsBefore, int drawsAfter) {
        if (drawsBefore > 0) {
            BorealiumMetrics.INSTANCE.indirectDrawsBefore.addAndGet(drawsBefore);
        }
        if (drawsAfter > 0) {
            BorealiumMetrics.INSTANCE.indirectDrawsAfter.addAndGet(drawsAfter);
        }
    }

    /**
     * Records the exact per-frame draw totals (non-cumulative) for F3 / {@code /borealium status}.
     */
    public static void setFrameMetrics(int drawsBefore, int drawsAfter) {
        BorealiumMetrics.INSTANCE.indirectDrawsBefore.set(Math.max(0, drawsBefore));
        BorealiumMetrics.INSTANCE.indirectDrawsAfter.set(Math.max(0, drawsAfter));
    }

    private void emitRaw(int indexCount, int baseVertex, long firstIndex) {
        if (this.targetBatch != null && this.emittedCount >= this.maxBatchCapacity) {
            throw new IllegalStateException(
                "MultiDrawBatch capacity overflow: " + this.emittedCount + " >= " + this.maxBatchCapacity);
        }
        int slot = this.emittedCount++;
        if (this.targetBatch != null) {
            this.targetBatch.put(slot, indexCount, baseVertex, firstIndex);
        } else if (this.targetSink != null) {
            this.targetSink.emit(slot, indexCount, baseVertex, firstIndex);
        }
    }
}
