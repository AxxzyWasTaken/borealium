package org.aurora.borealium.shader;

import net.caffeinemc.mods.sodium.client.render.chunk.compile.BuilderTaskOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionMeshParts;
import net.caffeinemc.mods.sodium.client.render.chunk.data.SectionRenderDataStorage;
import net.caffeinemc.mods.sodium.client.render.chunk.data.SectionRenderDataUnsafe;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.impl.CompactChunkVertex;
import net.caffeinemc.mods.sodium.client.util.NativeBuffer;
import net.caffeinemc.mods.sodium.client.util.iterator.ByteIterator;
import org.aurora.borealium.renderopt.CutoutMeshScanAccess;
import org.aurora.borealium.renderopt.RenderOptConfig;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collection;

/**
 * Tracks per-section / per-region {@code CUTOUT} vertex-alpha cleanliness so Borealium can bind
 * a slim non-greedy {@code CUTOUT} pipeline ({@code BOREALIUM_VANILLA_ONLY} +
 * {@code BOREALIUM_CUTOUT_RGB_COLOR}, stripping greedy unpack, 2nd texture fetch, derivatives,
 * and {@code v_Color.a}) whenever every visible {@code CUTOUT} section in a region is proven to
 * contain zero greedy-encoded vertices ({@code a_Color.a in [234..251]}) and zero non-opaque
 * vertex alpha ({@code a_Color.a != 255}).
 *
 * <p>Fail-safe contract:
 * <ul>
 *   <li>Untracked regions ({@code state == null || !state.tracked}), uncertain regions, malformed
 *       vertex buffers, unexpected vertex strides, or scan exceptions ALWAYS return {@code false}
 *       from {@link #isRegionClean(int)} and {@link #isRenderListClean(int, ChunkRenderList)},
 *       falling back to the full greedy {@code CUTOUT} pipeline with zero false negatives.</li>
 *   <li>All per-region state mutations and queries run on the render thread with zero per-frame
 *       heap allocation; worker threads only write a thread-confined {@code byte} tag onto their
 *       newly built {@code BuiltSectionMeshParts}.</li>
 * </ul>
 */
public final class CutoutGreedyTracker {
    public static final int SECTIONS_PER_REGION = 256;
    public static final int COMPACT_VERTEX_STRIDE = 20;
    public static final int COLOR_OFFSET_BYTES = 8;
    public static final int ALPHA_OPAQUE = 0xFF;

    /** Classification: all visible CUTOUT sections are proven clean (non-greedy, opaque alpha). */
    public static final int CLASS_ALL_CLEAN = 0;
    /** Classification: all visible CUTOUT sections require the full greedy pipeline (or region is untracked/uncertain). */
    public static final int CLASS_ALL_GREEDY = 1;
    /** Classification: region contains BOTH clean and greedy visible CUTOUT sections (eligible for per-section split). */
    public static final int CLASS_MIXED = 2;

    private static final int INITIAL_REGION_CAPACITY = 128;

    private static final class RegionCutoutState {
        final long[] fullMask = new long[4];
        int fullCount;
        boolean tracked;
        boolean uncertain;
        long regionEpoch;
    }

    private static RegionCutoutState[] regions = new RegionCutoutState[INITIAL_REGION_CAPACITY];
    private static int totalFullSections;
    private static int totalUncertainRegions;
    private static long stateEpoch = 1L;

    private CutoutGreedyTracker() {}

    /**
     * Monotonic epoch bumped whenever any region's tracked/clean/full/uncertain state transitions,
     * allowing {@code PreparedPassDraws} and steady-camera caches to invalidate in O(1).
     */
    public static long epoch() {
        return stateEpoch;
    }

    /**
     * Returns the monotonic per-region epoch for {@code regionId} ({@code 0L} when untracked or
     * out of bounds). Increments only when {@code regionId}'s own state changes, allowing cached
     * split {@code CUTOUT} batches in unaffected regions to stay hot across rebuilds elsewhere.
     */
    public static long regionEpoch(int regionId) {
        if (regionId < 0) {
            return 0L;
        }
        RegionCutoutState[] arr = regions;
        if (regionId >= arr.length) {
            return 0L;
        }
        RegionCutoutState state = arr[regionId];
        return (state != null && state.tracked) ? state.regionEpoch : 0L;
    }

    /**
     * Worker-thread pre-scan hook called at {@code ChunkBuilderMeshingTask.execute()} return.
     * Mutates only the thread-confined {@code BuiltSectionMeshParts} scan tag.
     */
    public static void prescanChunkBuildOutput(ChunkBuildOutput output) {
        if (output == null
                || !RenderOptConfig.isEnabled()
                || !RenderOptConfig.isSplitNonGreedyCutoutEnabled()) {
            return;
        }
        BuiltSectionMeshParts cutoutMesh = output.getMesh(DefaultTerrainRenderPasses.CUTOUT);
        if (cutoutMesh != null) {
            scanBuiltMeshParts(cutoutMesh);
        }
    }

    /**
     * Render-thread pre-upload scan hook called at {@code RenderRegionManager.uploadResults} HEAD
     * while each {@link BuiltSectionMeshParts}'s {@link NativeBuffer} is still alive.
     * Normally a single byte-field check when {@link #prescanChunkBuildOutput} already ran on the
     * worker thread.
     */
    public static void prepareUploadScans(Collection<BuilderTaskOutput> results) {
        if (results == null || results.isEmpty() || !RenderOptConfig.isSplitNonGreedyCutoutEnabled()) {
            return;
        }
        for (BuilderTaskOutput output : results) {
            if (output instanceof ChunkBuildOutput buildOutput) {
                BuiltSectionMeshParts cutoutMesh = buildOutput.getMesh(DefaultTerrainRenderPasses.CUTOUT);
                if (cutoutMesh != null) {
                    scanBuiltMeshParts(cutoutMesh);
                }
            }
        }
    }

    /**
     * Render-thread post-upload commit hook called at {@code RenderRegionManager.uploadResults}
     * RETURN after {@code region.getId()} is guaranteed assigned for any uploaded mesh.
     */
    public static void commitUploadedResults(int regionId, Collection<BuilderTaskOutput> results) {
        if (regionId < 0 || results == null || results.isEmpty()) {
            return;
        }
        for (BuilderTaskOutput output : results) {
            if (!(output instanceof ChunkBuildOutput buildOutput) || buildOutput.section == null) {
                continue;
            }
            int sectionIdx = buildOutput.section.getSectionIndex();
            BuiltSectionMeshParts cutoutMesh = buildOutput.getMesh(DefaultTerrainRenderPasses.CUTOUT);
            if (cutoutMesh == null) {
                recordSectionClean(regionId, sectionIdx);
                continue;
            }
            if (cutoutMesh instanceof CutoutMeshScanAccess access
                    && access.borealium$getCutoutScanState() == CutoutMeshScanAccess.STATE_CLEAN) {
                recordSectionClean(regionId, sectionIdx);
            } else {
                // Fail safe: NEEDS_FULL, still UNSCANNED, or missing duck interface -> full pipeline.
                recordSectionNeedsFull(regionId, sectionIdx);
            }
        }
    }

    /**
     * Scans a {@link BuiltSectionMeshParts} buffer and caches the verified scan result on the
     * instance if it implements {@link CutoutMeshScanAccess}.
     */
    public static byte scanBuiltMeshParts(BuiltSectionMeshParts mesh) {
        if (mesh == null) {
            return CutoutMeshScanAccess.STATE_CLEAN;
        }
        CutoutMeshScanAccess access = (mesh instanceof CutoutMeshScanAccess a) ? a : null;
        if (access != null) {
            byte cached = access.borealium$getCutoutScanState();
            if (cached != CutoutMeshScanAccess.STATE_UNSCANNED) {
                return cached;
            }
        }
        byte result;
        try {
            if (CompactChunkVertex.STRIDE != COMPACT_VERTEX_STRIDE) {
                result = CutoutMeshScanAccess.STATE_NEEDS_FULL;
            } else {
                NativeBuffer buffer = mesh.getVertexData();
                if (buffer == null) {
                    result = CutoutMeshScanAccess.STATE_NEEDS_FULL;
                } else {
                    ByteBuffer direct = buffer.getDirectBuffer();
                    if (direct == null) {
                        result = CutoutMeshScanAccess.STATE_NEEDS_FULL;
                    } else {
                        long address = MemoryUtil.memAddress(direct);
                        int byteLen = direct.remaining();
                        result = scanVertexBuffer(address, byteLen, mesh.getVertexSegments());
                    }
                }
            }
        } catch (Throwable ignored) {
            result = CutoutMeshScanAccess.STATE_NEEDS_FULL;
        }
        if (access != null) {
            access.borealium$setCutoutScanState(result);
        }
        return result;
    }

    /**
     * Scans an off-heap {@code CompactChunkVertex} buffer (20 bytes/vertex; {@code a_Color} RGBA8
     * at offset {@code +8}, alpha in high byte {@code +11}) and returns
     * {@link CutoutMeshScanAccess#STATE_CLEAN} iff the buffer layout is verified and EVERY vertex
     * has {@code a_Color.a == 255} ({@code 0xFF}).
     *
     * <p>Any greedy vertex ({@code alpha in [234..251]}), any non-opaque custom vertex alpha
     * ({@code alpha != 255}), or any buffer/segment size mismatch immediately returns
     * {@link CutoutMeshScanAccess#STATE_NEEDS_FULL}.</p>
     */
    public static byte scanVertexBuffer(long address, int byteLen, int[] vertexSegments) {
        if (byteLen == 0) {
            return CutoutMeshScanAccess.STATE_CLEAN;
        }
        if (address == 0L || byteLen < 0 || (byteLen % COMPACT_VERTEX_STRIDE) != 0) {
            return CutoutMeshScanAccess.STATE_NEEDS_FULL;
        }
        if (!verifyVertexSegmentsMatchByteLen(vertexSegments, byteLen)) {
            return CutoutMeshScanAccess.STATE_NEEDS_FULL;
        }
        for (int off = COLOR_OFFSET_BYTES; off < byteLen; off += COMPACT_VERTEX_STRIDE) {
            int color = MemoryUtil.memGetInt(address + off);
            if ((color >>> 24) != ALPHA_OPAQUE) {
                return CutoutMeshScanAccess.STATE_NEEDS_FULL;
            }
        }
        return CutoutMeshScanAccess.STATE_CLEAN;
    }

    /**
     * Pure-Java byte-array counterpart of {@link #scanVertexBuffer(long, int, int[])} (little-endian
     * {@code a_Color} at byte offset {@code +8..+11}, alpha at byte {@code +11}) for unit testing.
     */
    public static byte scanVertexBytes(byte[] data, int[] vertexSegments) {
        if (data == null) {
            return CutoutMeshScanAccess.STATE_NEEDS_FULL;
        }
        int byteLen = data.length;
        if (byteLen == 0) {
            return CutoutMeshScanAccess.STATE_CLEAN;
        }
        if ((byteLen % COMPACT_VERTEX_STRIDE) != 0) {
            return CutoutMeshScanAccess.STATE_NEEDS_FULL;
        }
        if (!verifyVertexSegmentsMatchByteLen(vertexSegments, byteLen)) {
            return CutoutMeshScanAccess.STATE_NEEDS_FULL;
        }
        for (int off = COLOR_OFFSET_BYTES + 3; off < byteLen; off += COMPACT_VERTEX_STRIDE) {
            if ((data[off] & 0xFF) != ALPHA_OPAQUE) {
                return CutoutMeshScanAccess.STATE_NEEDS_FULL;
            }
        }
        return CutoutMeshScanAccess.STATE_CLEAN;
    }

    /**
     * Verifies that Sodium's {@code vertexSegments} total vertex count matches {@code byteLen / 20}.
     * Supports both Sodium 0.9.4's paired {@code [count, facing, ...]} layout (length 14, or even
     * count) and 7-entry {@code [count, ...]} layout; any mismatch fails safe to {@code false}.
     */
    static boolean verifyVertexSegmentsMatchByteLen(int[] vertexSegments, int byteLen) {
        if (vertexSegments == null) {
            return true;
        }
        int expectedVerts = byteLen / COMPACT_VERTEX_STRIDE;
        if (vertexSegments.length == 0) {
            return expectedVerts == 0;
        }
        // Sodium 0.9.4 encodes pairs [vertexCount, facingIndex, ...]; check even-index sum first.
        if ((vertexSegments.length & 1) == 0) {
            long pairSum = 0L;
            boolean validPairs = true;
            for (int i = 0; i < vertexSegments.length; i += 2) {
                int count = vertexSegments[i];
                if (count < 0) {
                    validPairs = false;
                    break;
                }
                pairSum += count;
            }
            if (validPairs && pairSum == expectedVerts) {
                return true;
            }
        }
        // Fallback for 7-int [count0, count1, ...] layout.
        if (vertexSegments.length == 7) {
            long sum = 0L;
            for (int count : vertexSegments) {
                if (count < 0) {
                    return false;
                }
                sum += count;
            }
            return sum == expectedVerts;
        }
        return false;
    }

    /**
     * Records that {@code sectionIndex} in {@code regionId} has clean {@code CUTOUT} geometry
     * (either empty or 100% opaque non-greedy vertex alpha).
     */
    public static void recordSectionClean(int regionId, int sectionIndex) {
        if (regionId < 0 || sectionIndex < 0 || sectionIndex >= SECTIONS_PER_REGION) {
            return;
        }
        RegionCutoutState state = getOrCreateRegion(regionId);
        boolean changed = false;
        if (!state.tracked) {
            state.tracked = true;
            changed = true;
        }
        int word = sectionIndex >>> 6;
        long bit = 1L << (sectionIndex & 63);
        if ((state.fullMask[word] & bit) != 0L) {
            state.fullMask[word] &= ~bit;
            state.fullCount = Math.max(0, state.fullCount - 1);
            totalFullSections = Math.max(0, totalFullSections - 1);
            changed = true;
        }
        if (changed) {
            state.regionEpoch = ++stateEpoch;
        }
    }

    /**
     * Records that {@code sectionIndex} in {@code regionId} requires the full greedy/vec4
     * {@code CUTOUT} pipeline.
     */
    public static void recordSectionNeedsFull(int regionId, int sectionIndex) {
        if (regionId < 0 || sectionIndex < 0 || sectionIndex >= SECTIONS_PER_REGION) {
            return;
        }
        RegionCutoutState state = getOrCreateRegion(regionId);
        boolean changed = false;
        if (!state.tracked) {
            state.tracked = true;
            changed = true;
        }
        int word = sectionIndex >>> 6;
        long bit = 1L << (sectionIndex & 63);
        if ((state.fullMask[word] & bit) == 0L) {
            state.fullMask[word] |= bit;
            state.fullCount++;
            totalFullSections++;
            changed = true;
        }
        if (changed) {
            state.regionEpoch = ++stateEpoch;
        }
    }

    /**
     * Clears a removed/unloaded section's greedy bit without promoting an untracked region to
     * tracked (preserving fail-safe fallback if uploads were never observed for that region).
     */
    public static void recordSectionRemoved(int regionId, int sectionIndex) {
        if (regionId < 0 || sectionIndex < 0 || sectionIndex >= SECTIONS_PER_REGION) {
            return;
        }
        RegionCutoutState[] arr = regions;
        if (regionId >= arr.length) {
            return;
        }
        RegionCutoutState state = arr[regionId];
        if (state == null || !state.tracked) {
            return;
        }
        int word = sectionIndex >>> 6;
        long bit = 1L << (sectionIndex & 63);
        if ((state.fullMask[word] & bit) != 0L) {
            state.fullMask[word] &= ~bit;
            state.fullCount = Math.max(0, state.fullCount - 1);
            totalFullSections = Math.max(0, totalFullSections - 1);
            state.regionEpoch = ++stateEpoch;
        }
    }

    /**
     * Marks an entire region as uncertain (forces fallback to the full greedy {@code CUTOUT}
     * pipeline until the region is cleared/deleted).
     */
    public static void recordRegionUncertain(int regionId) {
        if (regionId < 0) {
            return;
        }
        RegionCutoutState state = getOrCreateRegion(regionId);
        if (!state.uncertain) {
            state.uncertain = true;
            totalUncertainRegions++;
            state.regionEpoch = ++stateEpoch;
        }
    }

    /**
     * Clears tracking state for a deleted region so its recycled region ID starts fresh.
     */
    public static void recordRegionClear(int regionId) {
        if (regionId < 0) {
            return;
        }
        RegionCutoutState[] arr = regions;
        if (regionId >= arr.length) {
            return;
        }
        RegionCutoutState state = arr[regionId];
        if (state == null) {
            return;
        }
        if (state.fullCount > 0) {
            totalFullSections = Math.max(0, totalFullSections - state.fullCount);
        }
        if (state.uncertain) {
            totalUncertainRegions = Math.max(0, totalUncertainRegions - 1);
        }
        arr[regionId] = null;
        stateEpoch++;
    }

    /**
     * Clears all tracked region state (e.g. world unload or {@code RenderRegionManager.delete()}).
     */
    public static void clearAll() {
        Arrays.fill(regions, null);
        totalFullSections = 0;
        totalUncertainRegions = 0;
        stateEpoch++;
    }

    /**
     * Returns {@code true} iff {@code regionId} is explicitly tracked, not uncertain, and has
     * ZERO sections requiring the full greedy {@code CUTOUT} pipeline.
     *
     * <p>Fail-safe: returns {@code false} for any negative, untracked, or uncertain region.</p>
     */
    public static boolean isRegionClean(int regionId) {
        if (regionId < 0) {
            return false;
        }
        RegionCutoutState[] arr = regions;
        if (regionId >= arr.length) {
            return false;
        }
        RegionCutoutState state = arr[regionId];
        return state != null && state.tracked && !state.uncertain && state.fullCount == 0;
    }

    /**
     * O(1) per-section cleanliness check.
     *
     * <p>Fail-safe: returns {@code false} whenever {@code regionId} or {@code sectionIndex} is
     * out of range, or the region is untracked or marked uncertain.</p>
     */
    public static boolean isSectionClean(int regionId, int sectionIndex) {
        if (regionId < 0 || sectionIndex < 0 || sectionIndex >= SECTIONS_PER_REGION) {
            return false;
        }
        RegionCutoutState[] arr = regions;
        if (regionId >= arr.length) {
            return false;
        }
        RegionCutoutState state = arr[regionId];
        if (state == null || !state.tracked || state.uncertain) {
            return false;
        }
        if (state.fullCount == 0) {
            return true;
        }
        return (state.fullMask[sectionIndex >>> 6] & (1L << (sectionIndex & 63))) == 0L;
    }

    /**
     * Returns the internal read-only 256-bit dirty mask ({@code long[4]}, bit = 1 means section
     * requires greedy/vec4 CUTOUT) for a tracked, certain region, or {@code null} (fail-safe:
     * treat all sections as greedy) if the region is untracked or uncertain.
     */
    public static long[] getDirtyMask(int regionId) {
        if (regionId < 0) {
            return null;
        }
        RegionCutoutState[] arr = regions;
        if (regionId >= arr.length) {
            return null;
        }
        RegionCutoutState state = arr[regionId];
        if (state == null || !state.tracked || state.uncertain) {
            return null;
        }
        return state.fullMask;
    }

    /**
     * O(1) bit check against a mask obtained from {@link #getDirtyMask(int)}.
     * Fail-safe: returns {@code false} if {@code dirtyMask == null} or {@code sectionIndex} is
     * out of range.
     */
    public static boolean isSectionCleanInMask(long[] dirtyMask, int sectionIndex) {
        if (dirtyMask == null || sectionIndex < 0 || sectionIndex >= SECTIONS_PER_REGION) {
            return false;
        }
        return (dirtyMask[sectionIndex >>> 6] & (1L << (sectionIndex & 63))) == 0L;
    }

    /**
     * Visible-section-aware 3-state classification returning {@link #CLASS_ALL_CLEAN},
     * {@link #CLASS_ALL_GREEDY}, or {@link #CLASS_MIXED}.
     *
     * <p>Fast path: returns {@link #CLASS_ALL_CLEAN} in O(1) with zero iteration when
     * {@code fullCount == 0}, and {@link #CLASS_ALL_GREEDY} in O(1) when untracked/uncertain.</p>
     */
    public static int classifyRenderList(int regionId, ChunkRenderList renderList) {
        return classifyRenderList(regionId, renderList, null);
    }

    /**
     * Visible-section-aware 3-state classification optionally filtered by {@code cutoutStorage} so
     * sections with zero {@code CUTOUT} geometry (e.g. pure {@code SOLID} sections) do not trigger
     * unnecessary {@link #CLASS_MIXED} splits.
     */
    public static int classifyRenderList(
            int regionId,
            ChunkRenderList renderList,
            SectionRenderDataStorage cutoutStorage) {
        if (regionId < 0) {
            return CLASS_ALL_GREEDY;
        }
        RegionCutoutState[] arr = regions;
        if (regionId >= arr.length) {
            return CLASS_ALL_GREEDY;
        }
        RegionCutoutState state = arr[regionId];
        if (state == null || !state.tracked || state.uncertain) {
            return CLASS_ALL_GREEDY;
        }
        if (state.fullCount == 0) {
            return CLASS_ALL_CLEAN;
        }
        if (renderList == null) {
            return CLASS_ALL_GREEDY;
        }
        ByteIterator it = renderList.sectionsWithGeometryIterator(false);
        if (it == null) {
            return CLASS_ALL_CLEAN;
        }
        long[] mask = state.fullMask;
        boolean anyClean = false;
        boolean anyGreedy = false;
        while (it.hasNext()) {
            int sectionIdx = it.nextByteAsInt();
            if (cutoutStorage != null
                    && SectionRenderDataUnsafe.getSliceMask(cutoutStorage.getDataPointer(sectionIdx)) == 0) {
                continue;
            }
            if ((mask[sectionIdx >>> 6] & (1L << (sectionIdx & 63))) != 0L) {
                anyGreedy = true;
            } else {
                anyClean = true;
            }
            if (anyClean && anyGreedy) {
                return CLASS_MIXED;
            }
        }
        return anyGreedy ? CLASS_ALL_GREEDY : CLASS_ALL_CLEAN;
    }

    /**
     * Visible-section-aware check: returns {@code true} iff {@code regionId} is explicitly
     * tracked, not uncertain, AND none of the currently visible sections in {@code renderList}
     * require the full greedy {@code CUTOUT} pipeline.
     *
     * <p>Fail-safe: returns {@code false} if untracked, uncertain, or if {@code renderList == null}
     * when {@code fullCount > 0}.</p>
     */
    public static boolean isRenderListClean(int regionId, ChunkRenderList renderList) {
        return classifyRenderList(regionId, renderList, null) == CLASS_ALL_CLEAN;
    }

    /**
     * Visible-section-aware check returning {@code true} iff every visible section in
     * {@code renderList} requires the full greedy {@code CUTOUT} pipeline (or the region is
     * untracked/uncertain).
     */
    public static boolean isRenderListAllGreedy(int regionId, ChunkRenderList renderList) {
        return classifyRenderList(regionId, renderList, null) == CLASS_ALL_GREEDY;
    }

    /**
     * Diagnostic/test accessor returning the current count of tracked full-CUTOUT sections across
     * all loaded regions.
     */
    public static int totalFullSections() {
        return totalFullSections;
    }

    /**
     * Diagnostic/test accessor returning the current count of regions marked uncertain.
     */
    public static int totalUncertainRegions() {
        return totalUncertainRegions;
    }

    private static RegionCutoutState getOrCreateRegion(int regionId) {
        RegionCutoutState[] arr = regions;
        if (regionId >= arr.length) {
            int newLen = Math.max(regionId + 1, arr.length << 1);
            arr = Arrays.copyOf(arr, newLen);
            regions = arr;
        }
        RegionCutoutState state = arr[regionId];
        if (state == null) {
            state = new RegionCutoutState();
            arr[regionId] = state;
        }
        return state;
    }
}
