package org.aurora.borealium.entities;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.systems.ScissorState;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.oit.OitPipelineSet;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.aurora.borealium.api.BorealiumServices;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

/**
 * Zero-allocation opaque-only {@code RenderType} draw lookup cache and deterministic
 * pipeline/texture batch sorter for {@code RenderTypeFeatureRenderer}.
 *
 * <p>Solves two MC 26.3 bottlenecks without touching translucent draw order or allocating on
 * single-use {@code RenderType}s:</p>
 * <ol>
 *   <li><strong>Zero-Allocation O(1) Draw Reuse Cache:</strong> Vanilla
 *       {@code RenderTypeFeatureRenderer$Group.getOrAddDraw} calls {@code renderType.prepare()}
 *       and scans {@code drawRenderTypes.indexOf(prepared)}. For {@code canReorder == true} groups
 *       (especially unbatched {@code ItemFeatureRenderer} and {@code BlockModelFeatureRenderer}
 *       submits), a single render-thread reusable {@link GroupDrawCache} (keyed by owner group
 *       identity, with a 1-entry inline slot and one shared {@code (ModelViewMatrix, ScissorState)}
 *       snapshot) returns matching draws in O(1) with <strong>zero heap allocations per group or
 *       per {@code RenderType}</strong> even when every {@code RenderType} is seen only once.</li>
 *   <li><strong>Deterministic Pipeline &amp; Texture Batch Sorting:</strong> After {@code buildGroup}
 *       finishes on a {@code canReorder == true} group, stably sorts each contiguous strictly-opaque
 *       span of {@code (draws, drawRenderTypes)} in lockstep by
 *       {@code (pipeline.getSortKey(), firstSeenTextureOrdinal)} — deterministic across JVM
 *       launches (no {@code identityHashCode} ordering jitter) and strictly preserving non-opaque
 *       barriers (blended overlays, glints, eyes, decals, depth masks). Strictly skipped when
 *       {@code canReorder == false} (translucent / strictly ordered groups).</li>
 * </ol>
 */
public final class RenderTypeDrawBatcher {
    private static final ThreadLocal<SortScratch> SORT_SCRATCH = ThreadLocal.withInitial(SortScratch::new);
    private static final ThreadLocal<GroupDrawCache<RenderType, StagedVertexBuffer.Draw>> LIVE_GROUP_CACHE =
            ThreadLocal.withInitial(GroupDrawCache::new);
    private static final Predicate<PreparedRenderType> PREPARED_OPAQUE_PREDICATE =
            p -> p != null && isStrictlyOpaqueReorderable(p.pipeline(), p.oitPipelineSet());

    private RenderTypeDrawBatcher() {}

    public static boolean isEnabled() {
        return (BorealiumServices.featureBits & BorealiumServices.BIT_ENTITY_PARTICLE_OPT) != 0;
    }

    /**
     * Checks whether a {@link RenderPipeline} (and optional OIT set) represents a strictly opaque,
     * depth-writing, color-writing, non-blended, standard depth-tested draw whose order relative to
     * other strictly opaque draws is mathematically invariant.
     */
    public static boolean isStrictlyOpaqueReorderable(RenderPipeline pipeline, OitPipelineSet oitSet) {
        if (pipeline == null || oitSet != null) {
            return false;
        }
        DepthStencilState depth = pipeline.getDepthStencilState();
        if (depth == null || !depth.writeDepth()) {
            return false;
        }
        CompareOp op = depth.depthTest();
        if (op != CompareOp.GREATER_THAN_OR_EQUAL
                && op != CompareOp.GREATER_THAN
                && op != CompareOp.LESS_THAN_OR_EQUAL
                && op != CompareOp.LESS_THAN) {
            return false;
        }
        List<ColorTargetState> targets = pipeline.getColorTargetStates();
        if (targets == null || targets.isEmpty()) {
            return false;
        }
        boolean writesAnyColor = false;
        for (int i = 0; i < targets.size(); i++) {
            ColorTargetState state = targets.get(i);
            if (state == null) {
                continue;
            }
            if (state.blendFunction().isPresent()) {
                return false;
            }
            if (state.writeMask() == ColorTargetState.WRITE_NONE) {
                return false;
            }
            writesAnyColor = true;
        }
        return writesAnyColor;
    }

    /**
     * Checks whether a {@link RenderType} is eligible for O(1) draw consolidation caching inside
     * a {@code RenderTypeFeatureRenderer$Group}.
     */
    public static boolean canCacheRenderType(boolean canReorder, RenderType renderType) {
        if (!canReorder || renderType == null || !isEnabled()) {
            return false;
        }
        if (!renderType.canConsolidateConsecutiveGeometry() || renderType.sortOnUpload() || renderType.hasBlending()) {
            return false;
        }
        return isStrictlyOpaqueReorderable(renderType.pipeline(), null);
    }

    /**
     * Assigns a deterministic per-run sort key {@code (pipeline.getSortKey(), firstSeenTextureOrdinal)}
     * so identical primary texture views group cleanly with zero cross-launch hash randomization.
     */
    static long computeDeterministicPreparedSortKey(
            PreparedRenderType prepared,
            Reference2IntOpenHashMap<Object> textureOrdinals
    ) {
        if (prepared == null) {
            return Long.MAX_VALUE;
        }
        int pipelineKey = prepared.pipeline() != null ? prepared.pipeline().getSortKey() : Integer.MAX_VALUE;
        int texOrdinal = 0;
        List<PreparedRenderType.Texture> textures = prepared.textures();
        if (textures != null && !textures.isEmpty()) {
            PreparedRenderType.Texture primary = textures.get(0);
            Object view = primary != null ? primary.textureView() : null;
            if (view != null) {
                texOrdinal = textureOrdinals.getInt(view);
                if (texOrdinal < 0) {
                    texOrdinal = textureOrdinals.size() + 1;
                    textureOrdinals.put(view, texOrdinal);
                }
            }
        }
        return ((long) pipelineKey << 32) | (texOrdinal & 0xFFFFFFFFL);
    }

    /**
     * Live RenderPearl entry point for sorting a {@code RenderTypeFeatureRenderer$Group}'s parallel
     * {@code draws} and {@code drawRenderTypes} lists in lockstep when {@code canReorder == true}.
     * Strictly a no-op when {@code canReorder == false}. Any non-opaque/blended/glint/mask draw
     * acts as an immovable barrier so nothing ever crosses it.
     */
    public static boolean sortPreparedGroupDraws(
            List<StagedVertexBuffer.Draw> draws,
            List<PreparedRenderType> drawRenderTypes,
            boolean canReorder
    ) {
        if (!canReorder || !isEnabled()) {
            return false;
        }
        SortScratch scratch = SORT_SCRATCH.get();
        Reference2IntOpenHashMap<Object> textureOrdinals = scratch.textureOrdinals;
        textureOrdinals.clear();
        try {
            return sortGroupDrawsInLockstep(
                    draws,
                    drawRenderTypes,
                    scratch,
                    PREPARED_OPAQUE_PREDICATE,
                    true
            );
        } finally {
            textureOrdinals.clear();
        }
    }

    /**
     * Generic, pure, stable lockstep sorter for parallel {@code (draws, preparedTypes)} lists
     * assuming all entries are opaque-safe when {@code canReorder == true}.
     */
    public static <D, P> boolean sortGroupDrawsInLockstep(
            List<D> draws,
            List<P> preparedTypes,
            ToLongFunction<P> sortKeyFn,
            boolean canReorder
    ) {
        return sortGroupDrawsInLockstep(draws, preparedTypes, sortKeyFn, p -> true, canReorder);
    }

    /**
     * Generic, pure, stable lockstep sorter for parallel {@code (draws, preparedTypes)} lists
     * with barrier preservation.
     *
     * <p><strong>Strict Translucent &amp; Barrier Guard:</strong> When {@code canReorder == false},
     * returns {@code false} immediately without inspecting or modifying either list. When
     * {@code canReorder == true}, every entry failing {@code isOpaqueReorderable} acts as an
     * immovable barrier: only contiguous spans of strictly-opaque entries are stably sorted in
     * lockstep, so blended overlays, glints, eyes, decals, and depth masks are never reordered or
     * crossed.</p>
     */
    @SuppressWarnings("unchecked")
    public static <D, P> boolean sortGroupDrawsInLockstep(
            List<D> draws,
            List<P> preparedTypes,
            ToLongFunction<P> sortKeyFn,
            Predicate<P> isOpaqueReorderable,
            boolean canReorder
    ) {
        if (!canReorder || draws == null || preparedTypes == null) {
            return false;
        }
        int n = draws.size();
        if (n <= 1 || n != preparedTypes.size()) {
            return false;
        }

        SortScratch s = SORT_SCRATCH.get();
        s.ensureCapacity(n);

        boolean anyReordered = false;
        int i = 0;
        while (i < n) {
            if (!isOpaqueReorderable.test(preparedTypes.get(i))) {
                i++;
                continue;
            }
            int runStart = i;
            while (i < n && isOpaqueReorderable.test(preparedTypes.get(i))) {
                i++;
            }
            int runLen = i - runStart;
            if (runLen <= 1) {
                continue;
            }

            boolean alreadySorted = true;
            long prevKey = Long.MIN_VALUE;
            for (int k = 0; k < runLen; k++) {
                long key = sortKeyFn.applyAsLong(preparedTypes.get(runStart + k));
                s.keys[k] = key;
                s.indices[k] = k;
                if (k > 0 && key < prevKey) {
                    alreadySorted = false;
                }
                prevKey = key;
            }
            if (alreadySorted) {
                continue;
            }

            if (runLen <= 32) {
                stableInsertionSort(s.indices, s.keys, 0, runLen);
            } else {
                stableMergeSort(s.indices, s.auxIndices, s.keys, 0, runLen);
            }

            for (int k = 0; k < runLen; k++) {
                s.tmpDraws[k] = draws.get(runStart + k);
                s.tmpPrepared[k] = preparedTypes.get(runStart + k);
            }
            for (int k = 0; k < runLen; k++) {
                int srcIdx = s.indices[k];
                draws.set(runStart + k, (D) s.tmpDraws[srcIdx]);
                preparedTypes.set(runStart + k, (P) s.tmpPrepared[srcIdx]);
            }
            Arrays.fill(s.tmpDraws, 0, runLen, null);
            Arrays.fill(s.tmpPrepared, 0, runLen, null);
            anyReordered = true;
        }
        return anyReordered;
    }

    private static void stableInsertionSort(int[] indices, long[] keys, int from, int to) {
        for (int i = from + 1; i < to; i++) {
            int curIdx = indices[i];
            long curKey = keys[curIdx];
            int j = i - 1;
            while (j >= from && keys[indices[j]] > curKey) {
                indices[j + 1] = indices[j];
                j--;
            }
            indices[j + 1] = curIdx;
        }
    }

    private static void stableMergeSort(int[] indices, int[] aux, long[] keys, int from, int to) {
        int len = to - from;
        if (len <= 16) {
            stableInsertionSort(indices, keys, from, to);
            return;
        }
        int mid = (from + to) >>> 1;
        stableMergeSort(indices, aux, keys, from, mid);
        stableMergeSort(indices, aux, keys, mid, to);
        // Fast skip if already ordered across the split
        if (keys[indices[mid - 1]] <= keys[indices[mid]]) {
            return;
        }
        System.arraycopy(indices, from, aux, from, len);
        int left = from;
        int right = mid;
        int out = from;
        while (left < mid && right < to) {
            // `<=` preserves stability for equal keys
            if (keys[aux[left]] <= keys[aux[right]]) {
                indices[out++] = aux[left++];
            } else {
                indices[out++] = aux[right++];
            }
        }
        while (left < mid) {
            indices[out++] = aux[left++];
        }
        while (right < to) {
            indices[out++] = aux[right++];
        }
    }

    /**
     * Reusable zero-allocation O(1) lookup cache mapping {@code RenderType} (by reference identity)
     * to its prepared draw within a single owner group, strictly guarded by exact value equality
     * of a single shared {@code (ModelViewMatrix, ScissorState)} snapshot.
     *
     * <p>Zero per-group and zero per-{@code RenderType} allocations: single-draw groups use an
     * inline 1-entry slot without touching the backing {@link IdentityHashMap}, and changing
     * owner, {@code ModelViewMatrix}, {@code ScissorState}, or crossing a non-opaque barrier
     * invalidates all prior entries cleanly in place.</p>
     */
    public static final class GroupDrawCache<R, D> {
        private Object activeOwner;
        private final Matrix4f snapshotModelView = new Matrix4f();
        private boolean snapshotScissorEnabled;
        private int snapshotScissorX;
        private int snapshotScissorY;
        private int snapshotScissorW;
        private int snapshotScissorH;
        private boolean hasSnapshot;

        private R firstKey;
        private D firstDraw;
        private final IdentityHashMap<R, D> map = new IdentityHashMap<>(32);

        public D lookup(
                R renderType,
                Matrix4fc currentModelView,
                boolean scissorEnabled,
                int scissorX,
                int scissorY,
                int scissorW,
                int scissorH
        ) {
            return lookupOwned(this, renderType, currentModelView, scissorEnabled, scissorX, scissorY, scissorW, scissorH);
        }

        public D lookupOwned(
                Object owner,
                R renderType,
                Matrix4fc currentModelView,
                boolean scissorEnabled,
                int scissorX,
                int scissorY,
                int scissorW,
                int scissorH
        ) {
            if (!hasSnapshot || activeOwner != owner || renderType == null || currentModelView == null) {
                return null;
            }
            if (!matchesSnapshot(currentModelView, scissorEnabled, scissorX, scissorY, scissorW, scissorH)) {
                return null;
            }
            if (firstKey == renderType) {
                return firstDraw;
            }
            if (!map.isEmpty()) {
                return map.get(renderType);
            }
            return null;
        }

        public void put(
                R renderType,
                D draw,
                Matrix4fc currentModelView,
                boolean scissorEnabled,
                int scissorX,
                int scissorY,
                int scissorW,
                int scissorH
        ) {
            putOwned(this, renderType, draw, currentModelView, scissorEnabled, scissorX, scissorY, scissorW, scissorH);
        }

        public void putOwned(
                Object owner,
                R renderType,
                D draw,
                Matrix4fc currentModelView,
                boolean scissorEnabled,
                int scissorX,
                int scissorY,
                int scissorW,
                int scissorH
        ) {
            if (owner == null || renderType == null || draw == null || currentModelView == null) {
                return;
            }
            if (!hasSnapshot
                    || activeOwner != owner
                    || !matchesSnapshot(currentModelView, scissorEnabled, scissorX, scissorY, scissorW, scissorH)) {
                resetSnapshot(owner, currentModelView, scissorEnabled, scissorX, scissorY, scissorW, scissorH);
                firstKey = renderType;
                firstDraw = draw;
                return;
            }
            if (firstKey == null || firstKey == renderType) {
                firstKey = renderType;
                firstDraw = draw;
                if (!map.isEmpty()) {
                    map.put(renderType, draw);
                }
                return;
            }
            if (map.isEmpty()) {
                map.put(firstKey, firstDraw);
            }
            map.put(renderType, draw);
        }

        public void invalidateIfOwner(Object owner) {
            if (activeOwner == owner) {
                clear();
            }
        }

        public void clear() {
            activeOwner = null;
            hasSnapshot = false;
            firstKey = null;
            firstDraw = null;
            if (!map.isEmpty()) {
                map.clear();
            }
        }

        public int size() {
            if (!hasSnapshot || firstKey == null) {
                return 0;
            }
            return map.isEmpty() ? 1 : map.size();
        }

        private void resetSnapshot(
                Object owner,
                Matrix4fc mv,
                boolean enabled,
                int sx,
                int sy,
                int sw,
                int sh
        ) {
            activeOwner = owner;
            snapshotModelView.set(mv);
            snapshotScissorEnabled = enabled;
            snapshotScissorX = sx;
            snapshotScissorY = sy;
            snapshotScissorW = sw;
            snapshotScissorH = sh;
            hasSnapshot = true;
            firstKey = null;
            firstDraw = null;
            if (!map.isEmpty()) {
                map.clear();
            }
        }

        private boolean matchesSnapshot(
                Matrix4fc mv,
                boolean enabled,
                int sx,
                int sy,
                int sw,
                int sh
        ) {
            if (snapshotScissorEnabled != enabled) {
                return false;
            }
            if (enabled && (snapshotScissorX != sx || snapshotScissorY != sy
                    || snapshotScissorW != sw || snapshotScissorH != sh)) {
                return false;
            }
            return snapshotModelView.equals(mv);
        }
    }

    /**
     * Live RenderPearl zero-allocation lookup bound to the render thread's reusable cache.
     */
    public static StagedVertexBuffer.Draw lookupLive(Object groupOwner, RenderType renderType) {
        GroupDrawCache<RenderType, StagedVertexBuffer.Draw> cache = LIVE_GROUP_CACHE.get();
        if (cache.activeOwner != groupOwner) {
            return null;
        }
        ScissorState scissor = RenderSystem.getScissorStateForRenderTypeDraws();
        return cache.lookupOwned(
                groupOwner,
                renderType,
                RenderSystem.getModelViewStack(),
                scissor.enabled(),
                scissor.x(),
                scissor.y(),
                scissor.width(),
                scissor.height()
        );
    }

    public static void storeLive(Object groupOwner, RenderType renderType, StagedVertexBuffer.Draw draw) {
        ScissorState scissor = RenderSystem.getScissorStateForRenderTypeDraws();
        LIVE_GROUP_CACHE.get().putOwned(
                groupOwner,
                renderType,
                draw,
                RenderSystem.getModelViewStack(),
                scissor.enabled(),
                scissor.x(),
                scissor.y(),
                scissor.width(),
                scissor.height()
        );
    }

    public static void invalidateLive(Object groupOwner) {
        LIVE_GROUP_CACHE.get().invalidateIfOwner(groupOwner);
    }

    public static void releaseLiveCache(Object groupOwner) {
        LIVE_GROUP_CACHE.get().invalidateIfOwner(groupOwner);
    }

    private static final class SortScratch implements ToLongFunction<PreparedRenderType> {
        long[] keys = new long[64];
        int[] indices = new int[64];
        int[] auxIndices = new int[64];
        Object[] tmpDraws = new Object[64];
        Object[] tmpPrepared = new Object[64];
        final Reference2IntOpenHashMap<Object> textureOrdinals = new Reference2IntOpenHashMap<>(32);

        SortScratch() {
            textureOrdinals.defaultReturnValue(-1);
        }

        @Override
        public long applyAsLong(PreparedRenderType prepared) {
            return computeDeterministicPreparedSortKey(prepared, textureOrdinals);
        }

        void ensureCapacity(int needed) {
            if (keys.length >= needed) {
                return;
            }
            int cap = Math.max(needed, keys.length * 2);
            keys = new long[cap];
            indices = new int[cap];
            auxIndices = new int[cap];
            tmpDraws = new Object[cap];
            tmpPrepared = new Object[cap];
        }
    }
}
