package org.aurora.borealium.mesh;

import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionMeshParts;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.util.NativeBuffer;
import net.minecraft.core.SectionPos;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumNative;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.ffm.NativeFfmBridge;
import org.aurora.borealium.gpudriven.GpuDrivenCaps;
import org.aurora.borealium.gpudriven.MeshBoundsAccess;
import org.aurora.borealium.hiz2.SoftwareHiZController;
import org.lwjgl.system.MemoryUtil;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.ref.Reference;
import java.util.Map;

/**
 * Panama FFM + JNI bridge and Sodium chunk-mesh optimization entry point for Borealium Track 3.
 *
 * <p>Operates in-place on Sodium's off-heap {@link NativeBuffer} vertex data on ChunkBuilder worker
 * threads with zero per-chunk heap allocation and zero native {@code malloc}/{@code free} via a
 * per-worker reusable 128-byte-aligned off-heap bump arena. Never mutates translucent render passes.</p>
 */
public final class NeonQuadOptimizer {
    /* Feature flags matching native/include/borealium_mesh.h */
    public static final int OPT_DEDUP_DEGEN     = 1 << 0;
    public static final int OPT_TIGHT_AABB      = 1 << 1;
    public static final int OPT_SPATIAL_ORDER   = 1 << 2;
    public static final int OPT_GREEDY_MERGE    = 1 << 3;
    public static final int OPT_GREEDY_TILEWRAP = 1 << 4;
    public static final int OPT_BOUNDS_ONLY     = 1 << 5;

    public static final int DEFAULT_NON_TRANSLUCENT_FLAGS =
            OPT_DEDUP_DEGEN | OPT_TIGHT_AABB | OPT_SPATIAL_ORDER;

    /* Stats array indices returned by nativeOptimizeMesh / optimizeBuffer */
    public static final int STAT_QUADS_BEFORE = 0;
    public static final int STAT_QUADS_AFTER  = 1;
    public static final int STAT_QUADS_MERGED = 2;
    public static final int STAT_QUADS_CULLED = 3;

    private static final long CACHE_LINE = 128L;
    private static final long INITIAL_SCRATCH_BYTES = 512L * 1024L;
    private static final int CRITICAL_MAX_QUADS = 512;
    private static final int CRITICAL_MAX_BOUNDS_QUADS = 4096;

    private static final int EXPLICIT_BOUNDS_CONSUMER_MASK =
            BorealiumServices.BIT_FRONT_TO_BACK
            | BorealiumServices.BIT_TIGHT_AABB_CULL
            | BorealiumServices.BIT_VULKAN_HIZ;

    private static final int ALL_BOUNDS_CONSUMER_MASK =
            EXPLICIT_BOUNDS_CONSUMER_MASK | BorealiumServices.BIT_P2_HIZ;

    /**
     * Per-worker off-heap slab holding a 256-byte {@code BorealiumMeshJob} header and a
     * reusable 512 KiB+ bump-allocator scratch region (zero {@code malloc}/{@code free} on
     * ChunkBuilder worker threads).
     */
    private static final class WorkerMeshWorkspace {
        final float[] bounds = new float[6];
        final int[] stats = new int[4];

        Arena arena;
        MemorySegment slab;
        MemorySegment jobSeg;
        long jobAddr;
        long scratchAddr;
        long scratchBytes;

        WorkerMeshWorkspace() {
            allocateSlab(INITIAL_SCRATCH_BYTES);
        }

        private void allocateSlab(long reqScratchBytes) {
            long alignedScratch = (reqScratchBytes + (CACHE_LINE - 1L)) & ~(CACHE_LINE - 1L);
            long total = NativeFfmBridge.MESH_JOB_SIZE + alignedScratch;
            Arena nextArena = Arena.ofAuto();
            MemorySegment nextSlab = nextArena.allocate(total, CACHE_LINE);
            this.arena = nextArena;
            this.slab = nextSlab;
            this.jobSeg = nextSlab.asSlice(0L, NativeFfmBridge.MESH_JOB_SIZE);
            this.jobAddr = nextSlab.address();
            this.scratchAddr = this.jobAddr + NativeFfmBridge.MESH_JOB_SIZE;
            this.scratchBytes = alignedScratch;
        }

        void ensureScratch(long neededBytes) {
            if (neededBytes <= this.scratchBytes) {
                return;
            }
            long next = Math.max(INITIAL_SCRATCH_BYTES, this.scratchBytes);
            while (next < neededBytes) {
                next <<= 1;
            }
            allocateSlab(next);
        }
    }

    private static final ThreadLocal<WorkerMeshWorkspace> WORKSPACE =
            ThreadLocal.withInitial(WorkerMeshWorkspace::new);

    private NeonQuadOptimizer() {}

    /**
     * Native JNI in-place optimizer (ARM64 NEON on aarch64, bit-exact C11 scalar fallback on x86_64).
     */
    public static native int nativeOptimizeMesh(
            long vertexAddress,
            int vertexByteLength,
            int[] vertexSegments,
            int flags,
            float[] outBounds6,
            int[] outStats4
    );

    /**
     * Returns true if the loaded native library was compiled with ARM64 NEON intrinsics active.
     */
    public static native boolean nativeIsNeonEnabled();

    /**
     * Optimizes an off-heap Sodium vertex buffer via Panama FFM (with per-worker bump arena and
     * ZGC-TTSP-safe {@code critical(false)} dispatch for short passes), falling back to JNI.
     */
    public static int optimizeBuffer(
            long vertexAddress,
            int vertexByteLength,
            int[] vertexSegments,
            int flags,
            float[] outBounds6,
            int[] outStats4
    ) {
        if (!BorealiumNative.isAvailable()) {
            return -1;
        }
        if (NativeFfmBridge.isMeshAvailable()) {
            return optimizeBufferFfm(
                    WORKSPACE.get(), vertexAddress, vertexByteLength, vertexSegments, flags, outBounds6, outStats4
            );
        }
        return nativeOptimizeMesh(vertexAddress, vertexByteLength, vertexSegments, flags, outBounds6, outStats4);
    }

    private static int optimizeBufferFfm(
            WorkerMeshWorkspace ws,
            long vertexAddress,
            int vertexByteLength,
            int[] vertexSegments,
            int flags,
            float[] outBounds6,
            int[] outStats4
    ) {
        if (vertexAddress == 0L || vertexByteLength < 0 || vertexSegments == null) {
            return -1;
        }
        int segLen = vertexSegments.length;
        if (segLen != 7 && segLen != 14) {
            return -2;
        }

        int maxSliceQuads = 0;
        int totalQuads = 0;
        int step = (segLen == 14) ? 2 : 1;
        for (int i = 0; i < segLen; i += step) {
            int verts = vertexSegments[i];
            if (verts > 0) {
                int q = verts >>> 2;
                totalQuads += q;
                if (q > maxSliceQuads) {
                    maxSliceQuads = q;
                }
            }
        }

        // Worst-case bump scratch for dedup + spatial + greedy passes is ~200 B/quad + 16 KiB headroom.
        if ((flags & OPT_BOUNDS_ONLY) == 0 && maxSliceQuads > 0) {
            long estScratch = (long) maxSliceQuads * 256L + 16384L;
            ws.ensureScratch(estScratch);
        }

        long jAddr = ws.jobAddr;
        MemoryUtil.memPutLong(jAddr + NativeFfmBridge.MESH_OFF_VERTEX_PTR, vertexAddress);
        MemoryUtil.memPutLong(jAddr + NativeFfmBridge.MESH_OFF_VERTEX_BYTES, vertexByteLength);
        MemoryUtil.memPutLong(jAddr + NativeFfmBridge.MESH_OFF_SCRATCH_PTR, ws.scratchAddr);
        MemoryUtil.memPutLong(jAddr + NativeFfmBridge.MESH_OFF_SCRATCH_BYTES, ws.scratchBytes);
        MemoryUtil.memPutInt(jAddr + NativeFfmBridge.MESH_OFF_SEG_LEN, segLen);
        MemoryUtil.memPutInt(jAddr + NativeFfmBridge.MESH_OFF_FLAGS, flags);

        long segBase = jAddr + NativeFfmBridge.MESH_OFF_SEGMENTS;
        for (int i = 0; i < segLen; i++) {
            MemoryUtil.memPutInt(segBase + (((long) i) << 2), vertexSegments[i]);
        }

        boolean useCritical = ((flags & OPT_BOUNDS_ONLY) != 0)
                ? (totalQuads <= CRITICAL_MAX_BOUNDS_QUADS)
                : (totalQuads <= CRITICAL_MAX_QUADS
                   && (flags & (OPT_GREEDY_MERGE | OPT_GREEDY_TILEWRAP)) == 0);
        int rc = NativeFfmBridge.optimizeMeshJob(ws.jobSeg, useCritical);
        if (rc == 0) {
            if ((flags & OPT_BOUNDS_ONLY) == 0) {
                for (int i = 0; i < segLen; i++) {
                    vertexSegments[i] = MemoryUtil.memGetInt(segBase + (((long) i) << 2));
                }
            }
            if (outBounds6 != null && outBounds6.length >= 6) {
                long bBase = jAddr + NativeFfmBridge.MESH_OFF_OUT_BOUNDS;
                for (int i = 0; i < 6; i++) {
                    outBounds6[i] = MemoryUtil.memGetFloat(bBase + (((long) i) << 2));
                }
            }
            if (outStats4 != null && outStats4.length >= 4) {
                long sBase = jAddr + NativeFfmBridge.MESH_OFF_OUT_STATS;
                for (int i = 0; i < 4; i++) {
                    outStats4[i] = MemoryUtil.memGetInt(sBase + (((long) i) << 2));
                }
            }
        }
        return rc;
    }

    /**
     * Pure testable check: returns {@code true} when Track 3 section optimization should exit
     * immediately without scanning vertex buffers. Specifically avoids wasting FFM
     * {@code OPT_BOUNDS_ONLY} scans when {@code greedy_meshing} is loaded and no tight-AABB
     * consumer ({@code t5}, {@code t6}, or active {@code p2hiz}) is enabled.
     */
    public static boolean shouldSkipSectionOptimization(boolean greedyMeshingLoaded, int featureBits) {
        return shouldSkipSectionOptimization(
                greedyMeshingLoaded,
                featureBits,
                (featureBits & BorealiumServices.BIT_P2_HIZ) != 0
        );
    }

    public static boolean shouldSkipSectionOptimization(
            boolean greedyMeshingLoaded,
            int featureBits,
            boolean softwareHiZActive
    ) {
        if ((featureBits & BorealiumServices.BIT_NEON_QUAD_OPT) == 0) {
            return true;
        }
        if (!greedyMeshingLoaded) {
            return false;
        }
        boolean hasBoundsConsumer = (featureBits & EXPLICIT_BOUNDS_CONSUMER_MASK) != 0
                || (softwareHiZActive && (featureBits & BorealiumServices.BIT_P2_HIZ) != 0);
        return !hasBoundsConsumer;
    }

    /**
     * Optimizes all non-translucent passes of a finished {@link ChunkBuildOutput} in-place and
     * records the exact union tight AABB for the section into {@link SectionBoundsRegistry#INSTANCE}
     * only when a tight-bounds consumer is active.
     *
     * <p>Fast guard stays strictly {@code <= 35 B} so C2 always inlines the disabled check.</p>
     */
    public static void optimizeSectionOutput(ChunkBuildOutput output) {
        if (output == null || (BorealiumServices.featureBits & BorealiumServices.BIT_NEON_QUAD_OPT) == 0) {
            return;
        }
        optimizeSectionOutputSlow(output);
    }

    private static void optimizeSectionOutputSlow(ChunkBuildOutput output) {
        int bits = BorealiumServices.featureBits;
        boolean deferGreedy = ModCompatMatrix.shouldDeferGreedyMergeSafe();
        boolean needBounds = (bits & EXPLICIT_BOUNDS_CONSUMER_MASK) != 0
                || ((bits & BorealiumServices.BIT_P2_HIZ) != 0 && SoftwareHiZController.isEnabled())
                || GpuDrivenCaps.shouldTrackSectionMetadata();
        if (deferGreedy && !needBounds) {
            return;
        }
        if (!BorealiumNative.isAvailable()) {
            return;
        }

        RenderSection section = output.section;
        if (section == null) {
            return;
        }

        long sectionKey = SectionPos.asLong(section.getChunkX(), section.getChunkY(), section.getChunkZ());
        Map<TerrainRenderPass, BuiltSectionMeshParts> meshes = output.meshes;
        if (meshes == null || meshes.isEmpty()) {
            if (needBounds || SectionBoundsRegistry.INSTANCE.hasEntries()) {
                SectionBoundsRegistry.INSTANCE.remove(sectionKey);
            }
            return;
        }

        WorkerMeshWorkspace ws = WORKSPACE.get();
        float[] bounds = ws.bounds;
        int[] stats = ws.stats;
        boolean useFfm = NativeFfmBridge.isMeshAvailable();

        float minX = Float.POSITIVE_INFINITY;
        float minY = Float.POSITIVE_INFINITY;
        float minZ = Float.POSITIVE_INFINITY;
        float maxX = Float.NEGATIVE_INFINITY;
        float maxY = Float.NEGATIVE_INFINITY;
        float maxZ = Float.NEGATIVE_INFINITY;
        boolean hasBounds = false;
        boolean anyPassFailed = false;

        // Shared union bounds across all non-translucent passes (SOLID + CUTOUT) so both passes
        // of a section always produce identical Phase 1 / Phase 2 Hi-Z decisions and preserve
        // SOLID-before-CUTOUT draw order on coplanar overlays.
        float opaqueMinX = Float.POSITIVE_INFINITY;
        float opaqueMinY = Float.POSITIVE_INFINITY;
        float opaqueMinZ = Float.POSITIVE_INFINITY;
        float opaqueMaxX = Float.NEGATIVE_INFINITY;
        float opaqueMaxY = Float.NEGATIVE_INFINITY;
        float opaqueMaxZ = Float.NEGATIVE_INFINITY;
        boolean hasOpaqueBounds = false;
        boolean anyOpaquePassFailed = false;

        boolean greedyEnabled = !deferGreedy
                && (bits & BorealiumServices.BIT_GREEDY_QUAD_MERGE) != 0;
        boolean recordMetrics = (bits & BorealiumServices.BIT_F3_TELEMETRY) != 0;
        long sectionBefore = 0L;
        long sectionAfter = 0L;
        long sectionMerged = 0L;
        long sectionCulled = 0L;

        for (Map.Entry<TerrainRenderPass, BuiltSectionMeshParts> entry : meshes.entrySet()) {
            TerrainRenderPass pass = entry.getKey();
            BuiltSectionMeshParts parts = entry.getValue();
            if (pass == null || parts == null) {
                continue;
            }

            NativeBuffer vertexBuf = parts.getVertexData();
            int[] segments = parts.getVertexSegments();
            if (vertexBuf == null || segments == null || vertexBuf.getLength() <= 0) {
                continue;
            }

            long address = MemoryUtil.memAddress(vertexBuf.getDirectBuffer());
            int byteLen = vertexBuf.getLength();

            if (pass.isTranslucent()) {
                if (!needBounds) {
                    continue;
                }
                /* NEVER touch translucent vertices or segments; compute read-only bounds only. */
                int rc = useFfm
                        ? optimizeBufferFfm(ws, address, byteLen, segments, OPT_BOUNDS_ONLY, bounds, stats)
                        : nativeOptimizeMesh(address, byteLen, segments, OPT_BOUNDS_ONLY, bounds, stats);
                Reference.reachabilityFence(vertexBuf);
                if (rc == 0 && stats[STAT_QUADS_AFTER] > 0) {
                    if (Float.isFinite(bounds[0]) && Float.isFinite(bounds[1]) && Float.isFinite(bounds[2])
                            && Float.isFinite(bounds[3]) && Float.isFinite(bounds[4]) && Float.isFinite(bounds[5])
                            && bounds[0] <= bounds[3] && bounds[1] <= bounds[4] && bounds[2] <= bounds[5]) {
                        if (bounds[0] < minX) minX = bounds[0];
                        if (bounds[1] < minY) minY = bounds[1];
                        if (bounds[2] < minZ) minZ = bounds[2];
                        if (bounds[3] > maxX) maxX = bounds[3];
                        if (bounds[4] > maxY) maxY = bounds[4];
                        if (bounds[5] > maxZ) maxZ = bounds[5];
                        hasBounds = true;
                    } else {
                        anyPassFailed = true;
                    }
                } else if (rc != 0) {
                    anyPassFailed = true;
                }
                continue;
            }

            int flags;
            if (deferGreedy) {
                /* Companion greedy_meshing mod already merges/optimizes geometry; extract bounds only. */
                flags = OPT_BOUNDS_ONLY;
            } else {
                flags = needBounds
                        ? DEFAULT_NON_TRANSLUCENT_FLAGS
                        : (OPT_DEDUP_DEGEN | OPT_SPATIAL_ORDER);
                /* Greedy merging only on opaque/solid passes (never cutout/discard or translucent). */
                if (greedyEnabled && !pass.supportsFragmentDiscard()) {
                    flags |= OPT_GREEDY_MERGE;
                }
            }

            int rc = useFfm
                    ? optimizeBufferFfm(ws, address, byteLen, segments, flags, bounds, stats)
                    : nativeOptimizeMesh(address, byteLen, segments, flags, bounds, stats);
            Reference.reachabilityFence(vertexBuf);
            if (rc == 0) {
                if (recordMetrics) {
                    sectionBefore += stats[STAT_QUADS_BEFORE];
                    sectionAfter += stats[STAT_QUADS_AFTER];
                    sectionMerged += stats[STAT_QUADS_MERGED];
                    sectionCulled += stats[STAT_QUADS_CULLED];
                }

                if (needBounds && stats[STAT_QUADS_AFTER] > 0) {
                    if (Float.isFinite(bounds[0]) && Float.isFinite(bounds[1]) && Float.isFinite(bounds[2])
                            && Float.isFinite(bounds[3]) && Float.isFinite(bounds[4]) && Float.isFinite(bounds[5])
                            && bounds[0] <= bounds[3] && bounds[1] <= bounds[4] && bounds[2] <= bounds[5]) {
                        if (bounds[0] < opaqueMinX) opaqueMinX = bounds[0];
                        if (bounds[1] < opaqueMinY) opaqueMinY = bounds[1];
                        if (bounds[2] < opaqueMinZ) opaqueMinZ = bounds[2];
                        if (bounds[3] > opaqueMaxX) opaqueMaxX = bounds[3];
                        if (bounds[4] > opaqueMaxY) opaqueMaxY = bounds[4];
                        if (bounds[5] > opaqueMaxZ) opaqueMaxZ = bounds[5];
                        hasOpaqueBounds = true;

                        if (bounds[0] < minX) minX = bounds[0];
                        if (bounds[1] < minY) minY = bounds[1];
                        if (bounds[2] < minZ) minZ = bounds[2];
                        if (bounds[3] > maxX) maxX = bounds[3];
                        if (bounds[4] > maxY) maxY = bounds[4];
                        if (bounds[5] > maxZ) maxZ = bounds[5];
                        hasBounds = true;
                    } else {
                        anyPassFailed = true;
                        anyOpaquePassFailed = true;
                    }
                }
            } else if (needBounds) {
                anyPassFailed = true;
                anyOpaquePassFailed = true;
            }
        }

        if (needBounds && hasOpaqueBounds && !anyOpaquePassFailed) {
            for (Map.Entry<TerrainRenderPass, BuiltSectionMeshParts> entry : meshes.entrySet()) {
                TerrainRenderPass pass = entry.getKey();
                BuiltSectionMeshParts parts = entry.getValue();
                if (pass != null && !pass.isTranslucent() && (Object) parts instanceof MeshBoundsAccess mba) {
                    mba.gpudriven$setBounds(
                            opaqueMinX, opaqueMinY, opaqueMinZ,
                            opaqueMaxX, opaqueMaxY, opaqueMaxZ
                    );
                }
            }
        }

        if (recordMetrics && sectionBefore > 0L) {
            BorealiumMetrics metrics = BorealiumMetrics.INSTANCE;
            metrics.quadsBefore.addAndGet(sectionBefore);
            metrics.quadsAfter.addAndGet(sectionAfter);
            if (sectionMerged > 0L) {
                metrics.quadsMerged.addAndGet(sectionMerged);
            }
            if (sectionCulled > 0L) {
                metrics.quadsDegenerateCulled.addAndGet(sectionCulled);
            }
        }

        if (needBounds) {
            if (hasBounds && !anyPassFailed) {
                SectionBoundsRegistry.INSTANCE.put(sectionKey, minX, minY, minZ, maxX, maxY, maxZ);
            } else {
                SectionBoundsRegistry.INSTANCE.remove(sectionKey);
            }
        }
    }
}
