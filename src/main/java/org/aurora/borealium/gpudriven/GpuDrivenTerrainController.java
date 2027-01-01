package org.aurora.borealium.gpudriven;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.frontend.FrontendCommandEncoder;
import net.caffeinemc.mods.sodium.client.SodiumClientMod;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.chunk.LocalSectionIndex;
import net.caffeinemc.mods.sodium.client.render.chunk.SharedQuadIndexBuffer;
import net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionMeshParts;
import net.caffeinemc.mods.sodium.client.render.chunk.data.SectionRenderDataStorage;
import net.caffeinemc.mods.sodium.client.render.chunk.data.SectionRenderDataUnsafe;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderListIterable;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.SortedRenderLists;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.aurora.borealium.renderopt.PushConstantScratch;
import org.aurora.borealium.shader.BorealiumShaderOptimizer;
import org.aurora.borealium.shader.CutoutGreedyTracker;
import org.aurora.borealium.shader.TerrainFadeTracker;
import org.aurora.borealium.vk2.VulkanCommandEncoderVk2Access;
import org.aurora.borealium.vk2.VulkanCoreDispatch;
import org.aurora.borealium.vk2.VulkanEncoderResolver;
import org.lwjgl.vulkan.VK;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Iterator;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Render-thread orchestrator for Borealium's zero-CPU-readback two-phase GPU-driven compute
 * terrain culling and {@code vkCmdDrawIndexedIndirectCount} pipeline.
 *
 * <p>Lifecycle per frame:
 * <ol>
 *   <li>Incremental section metadata mutations ({@code setVertexData}, {@code removeData},
 *       {@code onBufferResized}, {@code onVertexSegmentChanged}, {@code delete}) carry verified
 *       shared non-translucent union tight AABBs directly from {@code BuiltSectionMeshParts} and keep
 *       {@link SectionMetadataAllocator} updated in O(1) with zero per-frame full-world rebuild.</li>
 *   <li>{@link #beginFramePrepare}: pre-validates all draw preconditions, copies Sodium's 256-bit
 *       per-region BFS/fog visibility bitmasks and tight prefix-summed bucket budgets into a 48 KiB
 *       UMA buffer (region loop only — zero per-section CPU loop!), flushes incremental dirty
 *       patches + 320 B camera UBO, resets GPU draw counters and the Phase 2 indirect dispatch
 *       header, dispatches Phase 1 compute ({@code local_size_x = 32}), and emits ONE narrow
 *       {@code COMPUTE -> DRAW_INDIRECT | COMPUTE} barrier.</li>
 *   <li>Phase 1 {@link #renderPass}: draws {@code SOLID} and {@code CUTOUT} via
 *       {@code vkCmdDrawIndexedIndirectCount} per visible {@link RenderRegion} with exact tight
 *       {@code bucketMaxDraws[b]} and front-to-back ordering (preserving Track 2 {@code NO_FADE}).</li>
 *   <li>{@link #onOpaqueTerrainPhase1Complete}: runs at {@code SodiumWorldRenderer.drawChunkLayer}
 *       TAIL for {@code ChunkSectionLayerGroup.OPAQUE} (strictly BEFORE solid entities and BEFORE
 *       water/ice/stained glass!). Suspends dynamic rendering, builds the fresh current-frame
 *       opaque-only Hi-Z pyramid (with immediate post-mip-0 WAR barrier on {@code main.depth} +
 *       {@code vk2$recordImageSampled}), dispatches Phase 2 {@code vkCmdDispatchIndirect} against
 *       the fresh opaque Hi-Z using {@code currViewProj} (zero parallax error, zero 1-frame holes),
 *       resumes dynamic rendering with {@code LOAD_OP_LOAD}, and triggers Phase 2 opaque draws.</li>
 *   <li>{@link #onEndWorldRender}: cleans up frame state safely if opaque draw was skipped.</li>
 * </ol>
 */
public final class GpuDrivenTerrainController {
    public static final int MAX_REGION_SLOTS = SectionMetadataAllocator.MAX_REGION_SLOTS;
    public static final int MAX_BUCKETS = SectionMetadataAllocator.MAX_BUCKETS;
    public static final int MAX_DRAWS_PER_BUCKET = GpuDrivenCullMath.MAX_DRAWS_PER_BUCKET;
    public static final int MAX_TOTAL_DRAWS = GpuDrivenCullMath.MAX_TOTAL_DRAWS;
    public static final int INDIRECT_CMD_STRIDE = 20;

    /**
     * Minimum visible opaque/cutout section count required to engage GPU-driven compute culling
     * instead of zero-compute CPU/NEON occlusion + indirect draw coalescing. On Apple Silicon
     * (G16C), even a small CDM compute kick + CDM-&gt;GFX dependency barrier incurs fixed hardware
     * latency (~40-100 us), so scenes below {@value #DEFAULT_MIN_SECTIONS_FOR_GPU_DRIVEN} sections
     * stay strictly faster with 0.0 ms/s {@code drm-engine-compute} on CPU/NEON culling.
     */
    public static final int DEFAULT_MIN_SECTIONS_FOR_GPU_DRIVEN = 1536;

    /**
     * Minimum visible opaque/cutout section count required to engage the mid-frame TBDR render-pass
     * split + capped-resolution Hi-Z pyramid + Phase 2 indirect re-cull.
     */
    public static final int DEFAULT_MIN_SECTIONS_FOR_HIZ = 2048;

    private static final int MIN_SECTIONS_FOR_GPU_DRIVEN = Math.max(
            0, Integer.getInteger("borealium.gpuDrivenMinSections", DEFAULT_MIN_SECTIONS_FOR_GPU_DRIVEN));
    private static final int MIN_SECTIONS_FOR_HIZ = Math.max(
            0, Integer.getInteger("borealium.gpuDrivenHiZMinSections", DEFAULT_MIN_SECTIONS_FOR_HIZ));

    private static final Logger LOGGER = LoggerFactory.getLogger("Borealium/GpuDriven");

    private static final int VK_FORMAT_D16_UNORM = 124;
    private static final int VK_FORMAT_D32_SFLOAT = 126;
    private static final int VK_FORMAT_D24_UNORM_S8_UINT = 129;
    private static final int VK_FORMAT_D32_SFLOAT_S8_UINT = 130;

    private static final GpuDrivenCameraState cameraState = new GpuDrivenCameraState();
    private static final AtomicLong TEXTURE_GEN_COUNTER = new AtomicLong(1L);

    /**
     * Lazily allocated backing tables (~14 MB total). Never instantiated when the user did not
     * opt in via {@code -Dborealium.gpuDrivenTerrain=true}, keeping opted-out memory overhead zero.
     */
    private static final class Tables {
        final SectionMetadataAllocator allocator = new SectionMetadataAllocator();

        // Dense region slot table + per-region cached GpuBufferSlice
        final RenderRegion[] slotToRegion = new RenderRegion[MAX_REGION_SLOTS];
        final GpuBuffer[] slotCachedGeomBuf = new GpuBuffer[MAX_REGION_SLOTS];
        final GpuBufferSlice[] slotCachedGeomSlice = new GpuBufferSlice[MAX_REGION_SLOTS];

        // Reusable per-frame scratch buffers (zero heap allocations on hot path)
        final int[] uboWords = new int[GpuDrivenCullMath.CAMERA_UBO_WORDS];
        final int[] packedRegionData = new int[MAX_REGION_SLOTS * 12];
        final int[] frameActiveSlotIds = new int[SectionMetadataAllocator.MAX_SECTIONS];
        final ChunkRenderListGpuDrivenAccess[] tempVisAccess = new ChunkRenderListGpuDrivenAccess[MAX_REGION_SLOTS];
        final int[] tempVisGeomCounts = new int[MAX_REGION_SLOTS];
        final int[] frameBucketBase = new int[MAX_BUCKETS];
        final int[] frameBucketMax = new int[MAX_BUCKETS];
        final int[] frameVisibleRegionSlots = new int[MAX_REGION_SLOTS];
        final int[] patchSlotIds = new int[SectionMetadataAllocator.MAX_SECTIONS];
        final int[] patchWords20 = new int[SectionMetadataAllocator.MAX_SECTIONS * SectionMetadataAllocator.WORDS_PER_SECTION];

        // Per-pass front-to-back sorted region lists
        final int[] settledRegionSlots = new int[MAX_REGION_SLOTS];
        final float[] settledRegionDist = new float[MAX_REGION_SLOTS];
        final int[] fadingRegionSlots = new int[MAX_REGION_SLOTS];
        final float[] fadingRegionDist = new float[MAX_REGION_SLOTS];
    }

    private static Tables tables;

    // Render-thread handoff from RenderRegionManager.uploadResults -> SectionRenderDataStorage.setVertexData
    private static BuiltSectionMeshParts pendingUploadMesh;

    private static final int CONSECUTIVE_FALLBACK_THRESHOLD = 2;

    // Native Vulkan context state
    private static final Object NATIVE_CTX_LOCK = new Object();
    private static volatile long nativeCtx;
    private static VulkanDevice activeDevice;
    private static boolean nativeInitFailed;
    private static boolean nativeInitFailedLogged;
    private static boolean incompatibleRenderPassDetected;
    private static boolean bypassedByWorkloadGate;
    private static int consecutiveFrameFallbacks;
    private static boolean overflowLogged;
    private static boolean activationLogged;
    private static boolean missingMixinsWarnLogged;

    private static Tables ensureTables() {
        Tables t = tables;
        if (t == null) {
            t = new Tables();
            tables = t;
        }
        return t;
    }

    // Active frame state
    private static boolean frameActive;
    private static boolean wasActivePrevFrame;
    private static boolean wasHiZActivePrevFrame;
    private static boolean frameAllowMidFrameHiZ;
    private static boolean frameShouldDrawSolid;
    private static boolean frameShouldDrawCutout;
    private static boolean phase1UsedHiZ;
    private static boolean opaquePhase1Completed;
    private static int currentDrawPhase; // 0 = Phase 1, 1 = Phase 2
    private static int frameVisibleRegionCount;
    private static int lastRecordedDepthW;
    private static int lastRecordedDepthH;
    private static int activeRingSlot = -1;
    private static long activePhase1IndirectBuf;
    private static long activePhase1CountBuf;
    private static long activePhase2IndirectBuf;
    private static long activePhase2CountBuf;

    private GpuDrivenTerrainController() {}

    public static boolean isFrameActive() {
        return frameActive;
    }

    /**
     * Returns {@code true} when the GPU-driven controller has not entered any lasting, workload-gate,
     * or repeating fallback state (native context failure, incompatible render pass, workload-gate
     * bypass on sub-threshold scenes, metadata table overflow, or consecutive per-frame fallbacks).
     * Used by {@link org.aurora.borealium.cull.BorealiumCullHooks} and
     * {@link org.aurora.borealium.hiz2.SoftwareHiZController} so zero-compute E-core Software Hi-Z
     * culling resumes seamlessly whenever GPU-driven compute stands down.
     */
    public static boolean isControllerReadyForFrame() {
        if (nativeInitFailed
                || incompatibleRenderPassDetected
                || bypassedByWorkloadGate
                || consecutiveFrameFallbacks >= CONSECUTIVE_FALLBACK_THRESHOLD) {
            return false;
        }
        Tables t = tables;
        return t == null || !t.allocator.isOverflowed();
    }

    public static boolean shouldDrawSolid() {
        return frameShouldDrawSolid;
    }

    public static boolean shouldDrawCutout() {
        return frameShouldDrawCutout;
    }

    /**
     * Kept for {@code LevelRendererHiZFlushMixin}: mid-frame Hi-Z now executes synchronously at
     * opaque terrain completion, so no end-of-frame Hi-Z flush is needed.
     */
    public static boolean hasPendingHiZBuild() {
        return false;
    }

    // =========================================================================
    // External Depth Texture Lifetime Hooks (zero VkImageView handle aliasing)
    // =========================================================================

    public static long nextTextureGen() {
        return TEXTURE_GEN_COUNTER.getAndIncrement();
    }

    public static void onVulkanTextureClosed(long vkImage, long textureGen) {
        notifyExtDepthLifecycle(vkImage, textureGen, false);
    }

    public static void onVulkanTextureDestroyed(long vkImage, long textureGen) {
        notifyExtDepthLifecycle(vkImage, textureGen, true);
    }

    private static void notifyExtDepthLifecycle(long vkImage, long textureGen, boolean destroying) {
        if (vkImage == 0L || nativeCtx == 0L) {
            return;
        }
        long sem = 0L;
        VulkanCommandEncoderGpuDrivenAccess enc = resolveEncoderAccess();
        if (enc != null) {
            sem = enc.gpudriven$submitSemaphore();
        }
        synchronized (NATIVE_CTX_LOCK) {
            long ctx = nativeCtx;
            if (ctx != 0L) {
                GpuDrivenNative.nativeOnExtDepthClosed(ctx, vkImage, textureGen, sem, destroying);
            }
        }
    }

    // =========================================================================
    // Incremental Section & Region Lifecycle Hooks (zero per-frame world scan)
    // =========================================================================

    public static void setPendingUploadMesh(BuiltSectionMeshParts meshParts) {
        pendingUploadMesh = meshParts;
    }

    public static void clearPendingUploadMesh() {
        pendingUploadMesh = null;
    }

    public static void onSectionVertexDataSet(SectionRenderDataStorage storage, int localIdx) {
        BuiltSectionMeshParts uploadMesh = pendingUploadMesh;
        pendingUploadMesh = null;

        if (!GpuDrivenCaps.shouldTrackSectionMetadata() || storage == null) {
            return;
        }
        SectionStorageOwnerAccess owner = (SectionStorageOwnerAccess) (Object) storage;
        RenderRegion region = owner.gpudriven$region();
        int passIndex = owner.gpudriven$passIndex();
        if (region == null || (passIndex & ~1) != 0) {
            return;
        }
        Tables t = ensureTables();
        int regionSlot = getOrAllocateRegionSlot(t, region);
        if (regionSlot < 0) {
            return;
        }

        long ptr = storage.getDataPointer(localIdx);
        int sliceMask = SectionRenderDataUnsafe.getSliceMask(ptr);
        int vc0 = (int) SectionRenderDataUnsafe.getVertexCount(ptr, 0);
        int vc1 = (int) SectionRenderDataUnsafe.getVertexCount(ptr, 1);
        int vc2 = (int) SectionRenderDataUnsafe.getVertexCount(ptr, 2);
        int vc3 = (int) SectionRenderDataUnsafe.getVertexCount(ptr, 3);
        int vc4 = (int) SectionRenderDataUnsafe.getVertexCount(ptr, 4);
        int vc5 = (int) SectionRenderDataUnsafe.getVertexCount(ptr, 5);
        int vc6 = (int) SectionRenderDataUnsafe.getVertexCount(ptr, 6);

        if (sliceMask == 0 || (vc0 + vc1 + vc2 + vc3 + vc4 + vc5 + vc6) <= 0) {
            t.allocator.removeSection(regionSlot, passIndex, localIdx);
            return;
        }

        int baseVertex = (int) SectionRenderDataUnsafe.getBaseVertex(ptr);
        int firstIndex = (int) SectionRenderDataUnsafe.getBaseElement(ptr);
        long facingList = SectionRenderDataUnsafe.getFacingList(ptr);

        int sx = region.getChunkX() + LocalSectionIndex.unpackX(localIdx);
        int sy = region.getChunkY() + LocalSectionIndex.unpackY(localIdx);
        int sz = region.getChunkZ() + LocalSectionIndex.unpackZ(localIdx);

        boolean boundsValid = false;
        float minX = GpuDrivenCullMath.QUANT_MIN;
        float minY = GpuDrivenCullMath.QUANT_MIN;
        float minZ = GpuDrivenCullMath.QUANT_MIN;
        float maxX = GpuDrivenCullMath.QUANT_MAX;
        float maxY = GpuDrivenCullMath.QUANT_MAX;
        float maxZ = GpuDrivenCullMath.QUANT_MAX;

        if ((Object) uploadMesh instanceof MeshBoundsAccess mba && mba.gpudriven$hasBounds()) {
            float bx0 = mba.gpudriven$minX();
            float by0 = mba.gpudriven$minY();
            float bz0 = mba.gpudriven$minZ();
            float bx1 = mba.gpudriven$maxX();
            float by1 = mba.gpudriven$maxY();
            float bz1 = mba.gpudriven$maxZ();
            if (Float.isFinite(bx0) && Float.isFinite(by0) && Float.isFinite(bz0)
                    && Float.isFinite(bx1) && Float.isFinite(by1) && Float.isFinite(bz1)
                    && bx0 <= bx1 && by0 <= by1 && bz0 <= bz1) {
                minX = bx0;
                minY = by0;
                minZ = bz0;
                maxX = bx1;
                maxY = by1;
                maxZ = bz1;
                boundsValid = true;
            }
        }

        t.allocator.upsertSection(
                regionSlot, passIndex, localIdx,
                sx, sy, sz,
                baseVertex, firstIndex, facingList, sliceMask,
                vc0, vc1, vc2, vc3, vc4, vc5, vc6,
                boundsValid,
                minX, minY, minZ, maxX, maxY, maxZ
        );
    }

    public static void onSectionRemoved(SectionRenderDataStorage storage, int localIdx) {
        Tables t = tables;
        if (!GpuDrivenCaps.shouldTrackSectionMetadata() || storage == null || t == null) {
            return;
        }
        SectionStorageOwnerAccess owner = (SectionStorageOwnerAccess) (Object) storage;
        RenderRegion region = owner.gpudriven$region();
        int passIndex = owner.gpudriven$passIndex();
        if (region == null || (passIndex & ~1) != 0) {
            return;
        }
        int regionSlot = ((RegionSlotAccess) (Object) region).gpudriven$getSlot();
        if (regionSlot < 0) {
            return;
        }
        t.allocator.removeSection(regionSlot, passIndex, localIdx);
    }

    public static void onStorageBufferResized(SectionRenderDataStorage storage) {
        Tables t = tables;
        if (!GpuDrivenCaps.shouldTrackSectionMetadata() || storage == null || t == null) {
            return;
        }
        SectionStorageOwnerAccess owner = (SectionStorageOwnerAccess) (Object) storage;
        RenderRegion region = owner.gpudriven$region();
        int passIndex = owner.gpudriven$passIndex();
        if (region == null || (passIndex & ~1) != 0) {
            return;
        }
        int regionSlot = ((RegionSlotAccess) (Object) region).gpudriven$getSlot();
        if (regionSlot < 0 || t.allocator.bucketActiveCount(regionSlot, passIndex) == 0) {
            return;
        }
        for (int localIdx = 0; localIdx < SectionMetadataAllocator.SECTIONS_PER_REGION; localIdx++) {
            if (t.allocator.lookupGlobalSlot(regionSlot, passIndex, localIdx) >= 0) {
                long ptr = storage.getDataPointer(localIdx);
                int baseVertex = (int) SectionRenderDataUnsafe.getBaseVertex(ptr);
                t.allocator.updateSectionBaseVertex(regionSlot, passIndex, localIdx, baseVertex);
            }
        }
    }

    public static void onStorageVertexSegmentChanged(SectionRenderDataStorage storage, int localIdx) {
        Tables t = tables;
        if (!GpuDrivenCaps.shouldTrackSectionMetadata() || storage == null || t == null) {
            return;
        }
        SectionStorageOwnerAccess owner = (SectionStorageOwnerAccess) (Object) storage;
        RenderRegion region = owner.gpudriven$region();
        int passIndex = owner.gpudriven$passIndex();
        if (region == null || (passIndex & ~1) != 0) {
            return;
        }
        int regionSlot = ((RegionSlotAccess) (Object) region).gpudriven$getSlot();
        if (regionSlot < 0 || t.allocator.lookupGlobalSlot(regionSlot, passIndex, localIdx) < 0) {
            return;
        }
        long ptr = storage.getDataPointer(localIdx);
        int baseVertex = (int) SectionRenderDataUnsafe.getBaseVertex(ptr);
        t.allocator.updateSectionBaseVertex(regionSlot, passIndex, localIdx, baseVertex);
    }

    public static void onStorageDeleted(SectionRenderDataStorage storage) {
        if (storage == null) {
            return;
        }
        SectionStorageOwnerAccess owner = (SectionStorageOwnerAccess) (Object) storage;
        RenderRegion region = owner.gpudriven$region();
        int passIndex = owner.gpudriven$passIndex();
        Tables t = tables;
        if (t != null && region != null && (passIndex & ~1) == 0) {
            int regionSlot = ((RegionSlotAccess) (Object) region).gpudriven$getSlot();
            if (regionSlot >= 0) {
                t.allocator.removePassStorage(regionSlot, passIndex);
            }
        }
        owner.gpudriven$setOwner(null, -1);
    }

    public static void onRegionDeleted(RenderRegion region) {
        if (region == null) {
            return;
        }
        RegionSlotAccess slotAccess = (RegionSlotAccess) (Object) region;
        int regionSlot = slotAccess.gpudriven$getSlot();
        if (regionSlot >= 0 && regionSlot < MAX_REGION_SLOTS) {
            Tables t = tables;
            if (t != null) {
                t.allocator.releaseRegionSlot(regionSlot);
                t.slotToRegion[regionSlot] = null;
                t.slotCachedGeomBuf[regionSlot] = null;
                t.slotCachedGeomSlice[regionSlot] = null;
            }
            slotAccess.gpudriven$setSlot(-1);
        }
    }

    public static void onWorldUnload() {
        clearFrameState();
        pendingUploadMesh = null;
        wasActivePrevFrame = false;
        wasHiZActivePrevFrame = false;
        bypassedByWorkloadGate = false;
        lastRecordedDepthW = 0;
        lastRecordedDepthH = 0;
        cameraState.invalidateHistory();
        cameraState.invalidateCurrentFrame();
        if (nativeCtx != 0L) {
            GpuDrivenNative.nativeInvalidateExtDepth(nativeCtx);
        }
        Tables t = tables;
        if (t != null) {
            for (int i = 0; i < MAX_REGION_SLOTS; i++) {
                RenderRegion r = t.slotToRegion[i];
                if (r != null) {
                    ((RegionSlotAccess) (Object) r).gpudriven$setSlot(-1);
                    t.slotToRegion[i] = null;
                }
                t.slotCachedGeomBuf[i] = null;
                t.slotCachedGeomSlice[i] = null;
                t.tempVisAccess[i] = null;
            }
            t.allocator.clearAll();
        }
        overflowLogged = false;
    }

    // =========================================================================
    // Camera & Two-Phase Frame Dispatch Hooks
    // =========================================================================

    public static void onSetupTerrain(Camera camera, boolean captureFrustum) {
        if (!GpuDrivenCaps.shouldTrackSectionMetadata() && !frameActive) {
            return;
        }
        if (camera == null) {
            cameraState.invalidateCurrentFrame();
            return;
        }
        cameraState.onSetupTerrain(camera.yRot(), camera.xRot(), captureFrustum);
    }

    public static void onPrepareChunkRendering(ChunkRenderMatrices matrices, double x, double y, double z) {
        if (!GpuDrivenCaps.shouldTrackSectionMetadata() && !frameActive) {
            return;
        }
        if (matrices == null) {
            cameraState.invalidateCurrentFrame();
            return;
        }
        cameraState.onPrepareChunkRendering(matrices.projection(), matrices.modelView(), x, y, z);
    }

    /**
     * Runs at {@code DefaultChunkRenderer.prepare} HEAD. Pre-validates ALL render preconditions,
     * uploads Sodium's 256-bit per-region BFS/fog visibility bitmasks and tight prefix-summed
     * bucket bounds, dispatches Phase 1 compute culling, and returns {@code true} iff active.
     * On any failure, returns {@code false} BEFORE skipping CPU prepare so fallback is 100% lossless.
     */
    public static boolean beginFramePrepare(
            ChunkRenderListIterable renderLists,
            CameraTransform camera,
            SharedQuadIndexBuffer sharedIndexBuffer,
            boolean[] shouldDraw
    ) {
        boolean prevWasActive = wasActivePrevFrame;
        clearFrameState();

        if (!GpuDrivenCaps.isGpuDrivenActive()) {
            if (!missingMixinsWarnLogged
                    && GpuDrivenCaps.isStartupOptInEnabled()
                    && GpuDrivenCaps.hasDrawIndirectCount()
                    && GpuDrivenCaps.isConfigEnabled()
                    && !GpuDrivenCaps.areRequiredMixinsApplied()
                    && renderLists != null
                    && renderLists != SortedRenderLists.empty()) {
                java.util.List<String> failedLoaded = GpuDrivenCaps.failedLoadedRequiredMixins();
                if (!failedLoaded.isEmpty()) {
                    missingMixinsWarnLogged = true;
                    LOGGER.warn(
                            "GPU-driven terrain remained INACTIVE because required mixins failed postApply verification: {}",
                            failedLoaded
                    );
                }
            }
            onFallbackFromActive(prevWasActive, false);
            return false;
        }

        Tables t = tables;
        if (t != null && t.allocator.isOverflowed()) {
            if (!overflowLogged) {
                overflowLogged = true;
                LOGGER.warn(
                        "GPU-driven terrain metadata capacity exceeded (maxRegions={}, maxSections={}); falling back to CPU indirect path until world reload",
                        MAX_REGION_SLOTS,
                        SectionMetadataAllocator.MAX_SECTIONS
                );
            }
            onFallbackFromActive(prevWasActive);
            return false;
        }

        if (incompatibleRenderPassDetected) {
            onFallbackFromActive(prevWasActive);
            return false;
        }

        if (renderLists == null || renderLists == SortedRenderLists.empty()) {
            onFallbackFromActive(prevWasActive, false);
            return false;
        }

        if (camera == null
                || sharedIndexBuffer == null
                || !cameraState.isCurrentFrameReady()
                || !cameraState.matchesCameraTransform(
                        camera.intX, camera.intY, camera.intZ,
                        camera.fracX, camera.fracY, camera.fracZ)) {
            onFallbackFromActive(prevWasActive);
            return false;
        }

        VulkanCommandEncoderGpuDrivenAccess encAccess = resolveEncoderAccess();
        if (encAccess == null || encAccess.gpudriven$isInRenderPass()) {
            onFallbackFromActive(prevWasActive);
            return false;
        }

        if (t == null) {
            if (MIN_SECTIONS_FOR_GPU_DRIVEN > 0) {
                // O(1) zero-allocation workload gate: zero loaded sections cannot meet threshold.
                bypassedByWorkloadGate = true;
                onFallbackFromActive(prevWasActive, false);
                return false;
            }
            t = ensureTables();
        } else if (!shouldEngageGpuDriven(
                t.allocator.activeSectionCount(), prevWasActive, MIN_SECTIONS_FOR_GPU_DRIVEN)) {
            // O(1) pre-gate (~3 ns): total loaded opaque sections < threshold -> skip renderLists
            // scan, skip native Vulkan context init, zero GPU compute, hand off to Software Hi-Z!
            bypassedByWorkloadGate = true;
            onFallbackFromActive(prevWasActive, false);
            return false;
        }

        // Pass 1 (lightweight region pre-count, zero 48 KiB clear, zero bitmask/slot copying):
        // collect visible active regions and verify workload threshold BEFORE touching native state.
        int visCount = 0;
        int visibleOpaqueSections = 0;
        int visibleSectionHighWater = 0;

        Iterator<ChunkRenderList> it = renderLists.iterator(false);
        while (it.hasNext()) {
            ChunkRenderList list = it.next();
            int geomCount = list.getSectionsWithGeometryCount();
            if (geomCount <= 0) {
                continue;
            }
            if (!((Object) list instanceof ChunkRenderListGpuDrivenAccess visAccess)) {
                onFallbackFromActive(prevWasActive);
                return false;
            }
            RenderRegion region = list.getRegion();
            if (region == null) {
                continue;
            }
            int regionSlot = ((RegionSlotAccess) (Object) region).gpudriven$getSlot();
            if (regionSlot < 0 || regionSlot >= MAX_REGION_SLOTS) {
                if (region.getStorage(DefaultTerrainRenderPasses.SOLID) != null
                        || region.getStorage(DefaultTerrainRenderPasses.CUTOUT) != null) {
                    // Untracked opaque/cutout region -> fall back cleanly BEFORE skipping CPU prepare.
                    onFallbackFromActive(prevWasActive);
                    return false;
                }
                continue;
            }

            int solidActive = t.allocator.bucketActiveCount(regionSlot, 0);
            int cutoutActive = t.allocator.bucketActiveCount(regionSlot, 1);
            if (solidActive == 0 && cutoutActive == 0) {
                continue;
            }
            visibleOpaqueSections += Math.min(geomCount, solidActive + cutoutActive);

            if (visCount < MAX_REGION_SLOTS) {
                t.frameVisibleRegionSlots[visCount] = regionSlot;
                t.tempVisAccess[visCount] = visAccess;
                t.tempVisGeomCounts[visCount] = geomCount;
                visCount++;
            }
            int regionHw = t.allocator.regionSectionHighWater(regionSlot);
            if (regionHw > visibleSectionHighWater) {
                visibleSectionHighWater = regionHw;
            }
        }

        // Workload gate (with hysteresis): bypass GPU-driven compute on sub-threshold scenes so
        // drm-engine-compute stays at 0.0 ms/s and Software Hi-Z owns occlusion culling cleanly.
        if (!shouldEngageGpuDriven(visibleOpaqueSections, prevWasActive, MIN_SECTIONS_FOR_GPU_DRIVEN)) {
            Arrays.fill(t.tempVisAccess, 0, visCount, null);
            bypassedByWorkloadGate = true;
            onFallbackFromActive(prevWasActive, false);
            return false;
        }

        VulkanDevice vkDev = encAccess.gpudriven$device();
        if (vkDev == null || !ensureNativeContext(vkDev)) {
            Arrays.fill(t.tempVisAccess, 0, visCount, null);
            onFallbackFromActive(prevWasActive);
            return false;
        }

        // Pass 2 (only when GPU-driven compute is engaged): pack sparse visible-region bitmasks,
        // tight prefix-summed bucket budgets, and bucket-coherent compact activeSlots[]!
        frameVisibleRegionCount = visCount;
        int prefixOffset = 0;
        int activeSlotCount = 0;
        int maxActiveBucketCount = 0;
        boolean hasSolidVisible = false;
        boolean hasCutoutVisible = false;

        for (int i = 0; i < visCount; i++) {
            int regionSlot = t.frameVisibleRegionSlots[i];
            int geomCount = t.tempVisGeomCounts[i];
            ChunkRenderListGpuDrivenAccess visAcc = t.tempVisAccess[i];
            t.tempVisAccess[i] = null;
            long[] visMap = visAcc.gpudriven$sectionsWithGeometryMap();
            if (visMap == null || visMap.length < 4) {
                Arrays.fill(t.tempVisAccess, i + 1, visCount, null);
                onFallbackFromActive(prevWasActive);
                return false;
            }
            int packOff = i * 12;
            for (int w = 0; w < 4; w++) {
                long bits64 = visMap[w];
                t.packedRegionData[packOff + (w << 1)] = (int) bits64;
                t.packedRegionData[packOff + (w << 1) + 1] = (int) (bits64 >>> 32);
            }

            int solidActive = t.allocator.bucketActiveCount(regionSlot, 0);
            int cutoutActive = t.allocator.bucketActiveCount(regionSlot, 1);

            int solidBucket = regionSlot << 1;
            int solidBase = 0;
            int solidMax = 0;
            if (solidActive > 0) {
                solidMax = Math.min(MAX_DRAWS_PER_BUCKET, Math.min(solidActive, geomCount) * 4);
                if (prefixOffset + solidMax > MAX_TOTAL_DRAWS) {
                    Arrays.fill(t.tempVisAccess, i + 1, visCount, null);
                    onFallbackFromActive(prevWasActive);
                    return false;
                }
                solidBase = prefixOffset;
                prefixOffset += solidMax;
                hasSolidVisible = true;
                activeSlotCount += t.allocator.copyBucketActiveSlots(
                        regionSlot, 0, t.frameActiveSlotIds, activeSlotCount);
                if (solidBucket + 1 > maxActiveBucketCount) {
                    maxActiveBucketCount = solidBucket + 1;
                }
            }
            t.frameBucketBase[solidBucket] = solidBase;
            t.frameBucketMax[solidBucket] = solidMax;
            t.packedRegionData[packOff + 8] = solidBase;
            t.packedRegionData[packOff + 9] = solidMax;

            int cutoutBucket = solidBucket | 1;
            int cutoutBase = 0;
            int cutoutMax = 0;
            if (cutoutActive > 0) {
                cutoutMax = Math.min(MAX_DRAWS_PER_BUCKET, Math.min(cutoutActive, geomCount) * 4);
                if (prefixOffset + cutoutMax > MAX_TOTAL_DRAWS) {
                    Arrays.fill(t.tempVisAccess, i + 1, visCount, null);
                    onFallbackFromActive(prevWasActive);
                    return false;
                }
                cutoutBase = prefixOffset;
                prefixOffset += cutoutMax;
                hasCutoutVisible = true;
                activeSlotCount += t.allocator.copyBucketActiveSlots(
                        regionSlot, 1, t.frameActiveSlotIds, activeSlotCount);
                if (cutoutBucket + 1 > maxActiveBucketCount) {
                    maxActiveBucketCount = cutoutBucket + 1;
                }
            }
            t.frameBucketBase[cutoutBucket] = cutoutBase;
            t.frameBucketMax[cutoutBucket] = cutoutMax;
            t.packedRegionData[packOff + 10] = cutoutBase;
            t.packedRegionData[packOff + 11] = cutoutMax;
        }

        boolean allowMidFrameHiZ = shouldEngageMidFrameHiZ(
                visibleOpaqueSections, wasHiZActivePrevFrame, MIN_SECTIONS_FOR_HIZ);

        // Ensure Sodium's SharedQuadIndexBuffer capacity & non-null backing buffer BEFORE committing.
        int maxSectionVerts = t.allocator.maxSectionVertices();
        if (maxSectionVerts > 0) {
            long reqIndices = ((long) (maxSectionVerts >>> 2)) * 6L;
            if (reqIndices > Integer.MAX_VALUE) {
                onFallbackFromActive(prevWasActive);
                return false;
            }
            sharedIndexBuffer.ensureCapacity((int) reqIndices);
        }
        if ((hasSolidVisible || hasCutoutVisible) && sharedIndexBuffer.getBufferObject() == null) {
            onFallbackFromActive(prevWasActive);
            return false;
        }

        flushVk2BeforeCompute();

        int slot = GpuDrivenNative.nativeAcquireSlot(
                nativeCtx,
                encAccess.gpudriven$submitSemaphore(),
                encAccess.gpudriven$completedSubmitIndex()
        );
        if (slot < 0) {
            onFallbackFromActive(prevWasActive);
            return false;
        }

        VkCommandBuffer cmdBuf = encAccess.gpudriven$commandBuffer();
        if (cmdBuf == null || cmdBuf.address() == 0L) {
            onFallbackFromActive(prevWasActive);
            return false;
        }

        boolean useBlockFaceCulling = SodiumClientMod.options().performance.useBlockFaceCulling;
        boolean nativeHiZReady = allowMidFrameHiZ && GpuDrivenNative.nativeIsHiZReady(nativeCtx);
        int hizW = nativeHiZReady ? GpuDrivenNative.nativeGetHiZWidth(nativeCtx) : 0;
        int hizH = nativeHiZReady ? GpuDrivenNative.nativeGetHiZHeight(nativeCtx) : 0;
        int hizMips = nativeHiZReady ? GpuDrivenNative.nativeGetHiZMipCount(nativeCtx) : 0;
        // Pre-validate main depth target & dynamic rendering BEFORE enabling Phase 1 Hi-Z so
        // Phase 1 never Hi-Z-culls sections if Phase 2 cannot capture opaque depth or resume.
        boolean hizReady = nativeHiZReady && isMainDepthTargetReadyForPhase2(cmdBuf, hizW, hizH);
        int highWater = Math.min(visibleSectionHighWater, t.allocator.sectionHighWater());

        if (!cameraState.fillCameraUbo(
                t.uboWords,
                useBlockFaceCulling,
                hizReady,
                hizW,
                hizH,
                hizMips,
                activeSlotCount,
                MAX_TOTAL_DRAWS)) {
            onFallbackFromActive(prevWasActive);
            return false;
        }

        int patchCount = t.allocator.exportDirtyPatches(t.patchSlotIds, t.patchWords20);
        long submitIdx = encAccess.gpudriven$currentSubmitIndex();

        boolean recorded = GpuDrivenNative.nativeRecordPhase1Cull(
                nativeCtx,
                cmdBuf.address(),
                slot,
                submitIdx,
                t.uboWords,
                t.frameVisibleRegionSlots,
                frameVisibleRegionCount,
                t.packedRegionData,
                t.frameActiveSlotIds,
                activeSlotCount,
                maxActiveBucketCount,
                allowMidFrameHiZ,
                t.patchSlotIds,
                t.patchWords20,
                patchCount,
                highWater
        );
        if (!recorded) {
            onFallbackFromActive(prevWasActive);
            return false;
        }

        t.allocator.acknowledgeDirtyPatches(patchCount, t.patchSlotIds);

        long p1Ind = GpuDrivenNative.nativeGetPhase1IndirectBuffer(nativeCtx, slot);
        long p1Cnt = GpuDrivenNative.nativeGetPhase1CountBuffer(nativeCtx, slot);
        long p2Ind = GpuDrivenNative.nativeGetPhase2IndirectBuffer(nativeCtx, slot);
        long p2Cnt = GpuDrivenNative.nativeGetPhase2CountBuffer(nativeCtx, slot);
        if (p1Ind == 0L || p1Cnt == 0L || p2Ind == 0L || p2Cnt == 0L) {
            onFallbackFromActive(prevWasActive);
            return false;
        }

        bypassedByWorkloadGate = false;
        activeRingSlot = slot;
        activePhase1IndirectBuf = p1Ind;
        activePhase1CountBuf = p1Cnt;
        activePhase2IndirectBuf = p2Ind;
        activePhase2CountBuf = p2Cnt;
        frameAllowMidFrameHiZ = allowMidFrameHiZ;
        phase1UsedHiZ = allowMidFrameHiZ && cameraState.wasLastHiZValid();
        opaquePhase1Completed = false;
        currentDrawPhase = 0;
        frameShouldDrawSolid = hasSolidVisible;
        frameShouldDrawCutout = hasCutoutVisible;
        frameActive = true;
        wasActivePrevFrame = true;
        wasHiZActivePrevFrame = allowMidFrameHiZ;
        consecutiveFrameFallbacks = 0;

        if (!activationLogged) {
            activationLogged = true;
            LOGGER.info(
                    "GPU-driven terrain ACTIVE: {} compute culling + vkCmdDrawIndexedIndirectCount engaged (visibleRegions={}, visibleSections={}, maxRegions={}, maxSections={})",
                    allowMidFrameHiZ ? "two-phase Hi-Z" : "single-phase",
                    frameVisibleRegionCount,
                    visibleOpaqueSections,
                    MAX_REGION_SLOTS,
                    SectionMetadataAllocator.MAX_SECTIONS
            );
        }

        if (shouldDraw != null) {
            int solidIdx = DefaultTerrainRenderPasses.getPassIndex(DefaultTerrainRenderPasses.SOLID);
            int cutoutIdx = DefaultTerrainRenderPasses.getPassIndex(DefaultTerrainRenderPasses.CUTOUT);
            if (solidIdx >= 0 && solidIdx < shouldDraw.length) {
                shouldDraw[solidIdx] = frameShouldDrawSolid;
            }
            if (cutoutIdx >= 0 && cutoutIdx < shouldDraw.length) {
                shouldDraw[cutoutIdx] = frameShouldDrawCutout;
            }
        }
        return true;
    }

    /**
     * Renders {@code SOLID} or {@code CUTOUT} for either Phase 1 (prev-frame Hi-Z visible) or
     * Phase 2 (newly disoccluded against current-frame opaque Hi-Z) via
     * {@code vkCmdDrawIndexedIndirectCount} with tight per-bucket {@code bucketMaxDraws[b]}.
     */
    public static boolean renderPass(
            TerrainRenderPass pass,
            CameraTransform camera,
            RenderPass renderPass,
            GpuSampler blockAtlasSampler,
            GpuBufferSlice globalsUniform,
            GpuBuffer sectionTimeInfo,
            RenderPipeline activeProgram,
            SharedQuadIndexBuffer sharedIndexBuffer,
            PushConstantScratch pushScratch
    ) {
        Tables t = tables;
        if (!frameActive || t == null || pass == null || pass.isTranslucent() || camera == null
                || renderPass == null || activeProgram == null || sharedIndexBuffer == null) {
            return false;
        }
        if (!(renderPass instanceof GpuDrivenRenderPassAccess indirectPass)) {
            incompatibleRenderPassDetected = true;
            return false;
        }
        int passIndex = DefaultTerrainRenderPasses.getPassIndex(pass);
        if ((passIndex & ~1) != 0) {
            return false;
        }
        if (passIndex == 0 && !frameShouldDrawSolid) {
            return true;
        }
        if (passIndex == 1 && !frameShouldDrawCutout) {
            return true;
        }
        GpuBuffer sharedIdx = sharedIndexBuffer.getBufferObject();
        if (sharedIdx == null) {
            return false;
        }

        // Extend active ring slot submit index in case a mid-frame submit occurred between prepare and render.
        VulkanCommandEncoderGpuDrivenAccess encAccess = resolveEncoderAccess();
        if (encAccess != null && nativeCtx != 0L && activeRingSlot >= 0) {
            GpuDrivenNative.nativeTouchSlotSubmitIndex(
                    nativeCtx, activeRingSlot, encAccess.gpudriven$currentSubmitIndex());
        }

        long nowMs = System.currentTimeMillis();
        boolean isCutoutPass = pass.supportsFragmentDiscard() && !pass.isTranslucent();
        boolean splitCutout = isCutoutPass && BorealiumShaderOptimizer.isSplitNonGreedyCutoutActive();
        boolean noFadeSplit = !pass.supportsFragmentDiscard()
                && BorealiumShaderOptimizer.isNoFadeSplitActive();
        boolean allRegionsSettled = TerrainFadeTracker.areAllRegionsSettled();
        float fadePeriodInv = (noFadeSplit && !allRegionsSettled)
                ? TerrainFadeTracker.getFadePeriodInv()
                : 0.0f;

        int settledCount = 0;
        int fadingCount = 0;

        int visRegions = frameVisibleRegionCount;
        for (int i = 0; i < visRegions; i++) {
            int regionSlot = t.frameVisibleRegionSlots[i];
            int bucket = (regionSlot << 1) | passIndex;
            if (t.frameBucketMax[bucket] <= 0) {
                continue;
            }
            RenderRegion region = t.slotToRegion[regionSlot];
            if (region == null || region.getStorage(pass) == null) {
                continue;
            }
            RenderRegion.DeviceResources res = region.getResources();
            if (res == null || res.getGeometryBuffer() == null) {
                continue;
            }
            int ox = region.getOriginX();
            int oy = region.getOriginY();
            int oz = region.getOriginZ();
            if (!cameraState.isRegionPotentiallyVisible(ox, oy, oz)) {
                continue;
            }

            float distSq = cameraState.regionCenterDistSq(ox, oy, oz);
            boolean fastBucket;
            if (splitCutout) {
                fastBucket = CutoutGreedyTracker.isRegionClean(region.getId());
            } else {
                fastBucket = !noFadeSplit
                        || allRegionsSettled
                        || TerrainFadeTracker.isRegionSettled(
                                region.getId(),
                                (int) (nowMs - region.getCreationTime()),
                                fadePeriodInv);
            }

            if (fastBucket) {
                insertSortedFrontToBack(t.settledRegionSlots, t.settledRegionDist, settledCount++, regionSlot, distSq);
            } else {
                insertSortedFrontToBack(t.fadingRegionSlots, t.fadingRegionDist, fadingCount++, regionSlot, distSq);
            }
        }

        if (settledCount == 0 && fadingCount == 0) {
            return true;
        }

        RenderPipeline fastPipeline = null;
        if (splitCutout && settledCount > 0) {
            boolean stripFade = allRegionsSettled
                    && (BorealiumShaderOptimizer.isNoFadeSplitActive()
                            || BorealiumShaderOptimizer.isStockNoFadeRoutingActive()
                            || BorealiumShaderOptimizer.isNoFadePipeline(activeProgram));
            fastPipeline = BorealiumShaderOptimizer.getOrCreateSlimCutoutPipeline(activeProgram, stripFade);
        } else if (noFadeSplit && settledCount > 0) {
            fastPipeline = BorealiumShaderOptimizer.getOrCreateNoFadePipeline(activeProgram);
        }
        RenderPipeline initialPipeline = (fastPipeline != null) ? fastPipeline : activeProgram;

        renderPass.setPipeline(RenderSystem.getCompiledPipeline(initialPipeline));
        renderPass.setIndexBuffer(sharedIdx, IndexType.INT);
        renderPass.setUniform("u_Globals", globalsUniform);
        renderPass.setUniform("u_SectionTimeInfo", sectionTimeInfo);
        renderPass.setUniform(
                "u_LightTex",
                Minecraft.getInstance().gameRenderer.lightmap(),
                RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR)
        );
        renderPass.setUniform("u_BlockTex", pass.getAtlas(), blockAtlasSampler);

        long indirectBuf = (currentDrawPhase == 0) ? activePhase1IndirectBuf : activePhase2IndirectBuf;
        long countBuf = (currentDrawPhase == 0) ? activePhase1CountBuf : activePhase2CountBuf;

        if (settledCount > 0) {
            emitRegionBatch(
                    t, t.settledRegionSlots, settledCount,
                    passIndex, indirectBuf, countBuf, camera, nowMs, renderPass, indirectPass, pushScratch
            );
        }

        if (fadingCount > 0) {
            if (fastPipeline != null && initialPipeline != activeProgram) {
                renderPass.setPipeline(RenderSystem.getCompiledPipeline(activeProgram));
            }
            emitRegionBatch(
                    t, t.fadingRegionSlots, fadingCount,
                    passIndex, indirectBuf, countBuf, camera, nowMs, renderPass, indirectPass, pushScratch
            );
        }
        return true;
    }

    /**
     * Runs at {@code SodiumWorldRenderer.drawChunkLayer} TAIL for {@code ChunkSectionLayerGroup.OPAQUE}
     * (strictly AFTER Phase 1 SOLID + CUTOUT draws and strictly BEFORE solid entities & translucents).
     *
     * <p>Suspends dynamic rendering, builds the fresh current-frame opaque-only Hi-Z pyramid from
     * {@code main.depth} (with immediate post-mip-0 WAR barrier + {@code vk2$recordImageSampled}),
     * dispatches Phase 2 {@code vkCmdDispatchIndirect} if Phase 1 used prev-frame Hi-Z, resumes
     * dynamic rendering with {@code LOAD_OP_LOAD}, and returns {@code true} iff Phase 2 draws
     * should immediately execute.</p>
     */
    public static boolean onOpaqueTerrainPhase1Complete() {
        Tables t = tables;
        if (!frameActive || opaquePhase1Completed || nativeCtx == 0L || activeRingSlot < 0 || t == null) {
            return false;
        }
        opaquePhase1Completed = true;

        if (!frameAllowMidFrameHiZ) {
            // Single-phase mode (below Hi-Z section threshold): skip mid-frame TBDR render-pass
            // split and Hi-Z pyramid compute completely so Apple Silicon keeps attachments in tile SRAM.
            lastRecordedDepthW = 0;
            lastRecordedDepthH = 0;
            cameraState.invalidateHistory();
            return false;
        }

        boolean recordedHiZ = false;
        boolean runPhase2 = phase1UsedHiZ && (frameShouldDrawSolid || frameShouldDrawCutout);
        int hizW = 0;
        int hizH = 0;

        try {
            Minecraft mc = Minecraft.getInstance();
            RenderTarget target = (mc != null && mc.gameRenderer != null)
                    ? mc.gameRenderer.mainRenderTarget()
                    : null;
            GpuTexture mainDepthTex = (target != null && target.hasDepth())
                    ? target.getDepthTexture()
                    : null;

            VulkanCommandEncoderGpuDrivenAccess encAccess = resolveEncoderAccess();
            if (encAccess == null
                    || !encAccess.gpudriven$isInRenderPass()
                    || !(mainDepthTex instanceof VulkanGpuTexture vkDepthTex)
                    || vkDepthTex.isClosed()
                    || encAccess.gpudriven$activeDepthTexture() != vkDepthTex) {
                cameraState.invalidateHistory();
                return false;
            }

            int vkFmt = toVkDepthFormat(vkDepthTex.getFormat());
            int w = vkDepthTex.getWidth(0);
            int h = vkDepthTex.getHeight(0);
            if (vkFmt == 0 || w <= 0 || h <= 0) {
                cameraState.invalidateHistory();
                return false;
            }

            long texGen = ((Object) vkDepthTex instanceof VulkanTextureGenAccess genAcc)
                    ? genAcc.gpudriven$textureGen()
                    : 0L;

            long curSubmit = encAccess.gpudriven$currentSubmitIndex();
            GpuDrivenNative.nativeTouchSlotSubmitIndex(nativeCtx, activeRingSlot, curSubmit);

            if (!encAccess.gpudriven$suspendDynamicRendering()) {
                cameraState.invalidateHistory();
                return false;
            }
            try {
                VkCommandBuffer cmdBuf = encAccess.gpudriven$commandBuffer();
                if (cmdBuf != null && cmdBuf.address() != 0L) {
                    recordedHiZ = GpuDrivenNative.nativeRecordMidFrameHiZAndPhase2(
                            nativeCtx,
                            cmdBuf.address(),
                            activeRingSlot,
                            curSubmit,
                            vkDepthTex.vkImage(),
                            texGen,
                            vkFmt,
                            w,
                            h,
                            cameraState.isCurrentReverseZ(),
                            runPhase2,
                            runPhase2 ? t.uboWords : null
                    );
                    if (recordedHiZ) {
                        hizW = GpuDrivenNative.nativeGetHiZWidth(nativeCtx);
                        hizH = GpuDrivenNative.nativeGetHiZHeight(nativeCtx);
                        lastRecordedDepthW = w;
                        lastRecordedDepthH = h;
                        recordImageSampledVk2(vkDepthTex.vkImage());
                    }
                }
            } finally {
                encAccess.gpudriven$resumeDynamicRendering();
            }
        } catch (Throwable ignored) {
            recordedHiZ = false;
        }

        if (recordedHiZ) {
            cameraState.commitFrameAsPrevious(hizW, hizH);
            if (runPhase2) {
                currentDrawPhase = 1;
                return true;
            }
            return false;
        } else {
            cameraState.invalidateHistory();
            return false;
        }
    }

    public static void onOpaqueTerrainPhase2Complete() {
        currentDrawPhase = 0;
        VulkanCommandEncoderGpuDrivenAccess encAccess = resolveEncoderAccess();
        if (encAccess != null && nativeCtx != 0L && activeRingSlot >= 0) {
            GpuDrivenNative.nativeTouchSlotSubmitIndex(
                    nativeCtx, activeRingSlot, encAccess.gpudriven$currentSubmitIndex());
        }
    }

    /**
     * Safety cleanup at {@code LevelRenderer.render} TAIL in case opaque terrain draw did not run
     * during this frame (e.g. minimized/skipped pass).
     */
    public static void onEndWorldRender(CameraRenderState cameraRenderState) {
        if (!frameActive) {
            return;
        }
        if (!opaquePhase1Completed) {
            cameraState.invalidateHistory();
        }
        clearFrameState();
    }

    public static void onDeviceClose(VulkanDevice device) {
        if (device != null && device == activeDevice) {
            shutdown(device);
        }
    }

    public static void shutdown(VulkanDevice device) {
        clearFrameState();
        pendingUploadMesh = null;
        wasActivePrevFrame = false;
        wasHiZActivePrevFrame = false;
        lastRecordedDepthW = 0;
        lastRecordedDepthH = 0;
        cameraState.invalidateHistory();
        cameraState.invalidateCurrentFrame();
        if (nativeCtx != 0L) {
            long sem = 0L;
            long lastSub = 0L;
            if (device != null) {
                CommandEncoderBackend enc = device.createCommandEncoder();
                if (enc instanceof VulkanCommandEncoderGpuDrivenAccess acc) {
                    sem = acc.gpudriven$submitSemaphore();
                    lastSub = acc.gpudriven$lastSubmittedIndex();
                }
            }
            synchronized (NATIVE_CTX_LOCK) {
                long ctxToDestroy = nativeCtx;
                if (ctxToDestroy != 0L) {
                    nativeCtx = 0L;
                    GpuDrivenNative.nativeDestroy(ctxToDestroy, sem, lastSub);
                }
            }
        }
        activeDevice = null;
        nativeInitFailed = false;
        nativeInitFailedLogged = false;
        incompatibleRenderPassDetected = false;
        bypassedByWorkloadGate = false;
        consecutiveFrameFallbacks = 0;
        overflowLogged = false;
        activationLogged = false;
        missingMixinsWarnLogged = false;
    }

    // =========================================================================
    // Internal Helpers
    // =========================================================================

    private static void emitRegionBatch(
            Tables t,
            int[] regionSlots,
            int count,
            int passIndex,
            long indirectBuf,
            long countBuf,
            CameraTransform camera,
            long nowMs,
            RenderPass renderPass,
            GpuDrivenRenderPassAccess indirectPass,
            PushConstantScratch pushScratch
    ) {
        int camIntX = camera.intX;
        int camIntY = camera.intY;
        int camIntZ = camera.intZ;
        GpuBuffer lastBoundVb = null;

        for (int i = 0; i < count; i++) {
            int regionSlot = regionSlots[i];
            int bucket = (regionSlot << 1) | passIndex;
            int maxDrawCount = t.frameBucketMax[bucket];
            if (maxDrawCount <= 0) {
                continue;
            }
            RenderRegion region = t.slotToRegion[regionSlot];
            if (region == null) {
                continue;
            }
            RenderRegion.DeviceResources res = region.getResources();
            if (res == null) {
                continue;
            }
            GpuBuffer geomBuf = res.getGeometryBuffer();
            if (geomBuf == null) {
                continue;
            }
            GpuBufferSlice geomSlice = resolveRegionGeomSlice(t, regionSlot, geomBuf);
            if (geomSlice == null) {
                continue;
            }
            if (geomBuf != lastBoundVb) {
                renderPass.setVertexBuffer(0, geomSlice);
                lastBoundVb = geomBuf;
            }

            float ox = (float) (region.getOriginX() - camIntX);
            float oy = (float) (region.getOriginY() - camIntY);
            float oz = (float) (region.getOriginZ() - camIntZ);
            int elapsedMs = (int) (nowMs - region.getCreationTime());
            ByteBuffer pc = pushScratch.writeRegionConstants(ox, oy, oz, elapsedMs, region.getId());
            renderPass.pushConstants(pc);

            long indirectOffset = (long) t.frameBucketBase[bucket] * (long) INDIRECT_CMD_STRIDE;
            long countOffset = (long) bucket * 4L;
            indirectPass.borealium$drawIndexedIndirectCount(
                    indirectBuf,
                    indirectOffset,
                    countBuf,
                    countOffset,
                    maxDrawCount,
                    INDIRECT_CMD_STRIDE
            );
        }
    }

    private static GpuBufferSlice resolveRegionGeomSlice(Tables t, int regionSlot, GpuBuffer geomBuf) {
        GpuBufferSlice slice = t.slotCachedGeomSlice[regionSlot];
        if (geomBuf != t.slotCachedGeomBuf[regionSlot] || slice == null) {
            t.slotCachedGeomBuf[regionSlot] = geomBuf;
            slice = geomBuf.slice();
            t.slotCachedGeomSlice[regionSlot] = slice;
        }
        return slice;
    }

    private static void insertSortedFrontToBack(
            int[] slots,
            float[] dists,
            int currentCount,
            int regionSlot,
            float distSq
    ) {
        int j = currentCount;
        while (j > 0 && dists[j - 1] > distSq) {
            slots[j] = slots[j - 1];
            dists[j] = dists[j - 1];
            j--;
        }
        slots[j] = regionSlot;
        dists[j] = distSq;
    }

    private static int getOrAllocateRegionSlot(Tables t, RenderRegion region) {
        RegionSlotAccess acc = (RegionSlotAccess) (Object) region;
        int slot = acc.gpudriven$getSlot();
        if (slot >= 0) {
            return slot;
        }
        slot = t.allocator.allocateRegionSlot();
        if (slot < 0) {
            return -1;
        }
        acc.gpudriven$setSlot(slot);
        t.slotToRegion[slot] = region;
        t.slotCachedGeomBuf[slot] = null;
        t.slotCachedGeomSlice[slot] = null;
        return slot;
    }

    private static void onFallbackFromActive(boolean prevWasActive) {
        onFallbackFromActive(prevWasActive, true);
    }

    private static void onFallbackFromActive(boolean prevWasActive, boolean countAsFailure) {
        wasActivePrevFrame = false;
        wasHiZActivePrevFrame = false;
        frameVisibleRegionCount = 0;
        lastRecordedDepthW = 0;
        lastRecordedDepthH = 0;
        if (countAsFailure && consecutiveFrameFallbacks < CONSECUTIVE_FALLBACK_THRESHOLD) {
            consecutiveFrameFallbacks++;
        }
        cameraState.invalidateHistory();
        Tables t = tables;
        if (prevWasActive && t != null) {
            int activeCount = t.allocator.activeRegionCount();
            for (int i = 0; i < activeCount; i++) {
                int slot = t.allocator.activeRegionSlotAt(i);
                RenderRegion region = t.slotToRegion[slot];
                if (region != null) {
                    region.clearCachedBatchFor(DefaultTerrainRenderPasses.SOLID);
                    region.clearCachedBatchFor(DefaultTerrainRenderPasses.CUTOUT);
                }
            }
        }
    }

    private static void clearFrameState() {
        frameActive = false;
        frameAllowMidFrameHiZ = false;
        frameShouldDrawSolid = false;
        frameShouldDrawCutout = false;
        phase1UsedHiZ = false;
        opaquePhase1Completed = false;
        currentDrawPhase = 0;
        frameVisibleRegionCount = 0;
        activeRingSlot = -1;
        activePhase1IndirectBuf = 0L;
        activePhase1CountBuf = 0L;
        activePhase2IndirectBuf = 0L;
        activePhase2CountBuf = 0L;
    }

    /**
     * Pure workload hysteresis gate deciding whether GPU-driven terrain compute should engage for
     * the current frame ({@code visibleOpaqueSections >= minEnterSections} to enter,
     * {@code >= 75% * minEnterSections} to stay active without oscillation).
     */
    static boolean shouldEngageGpuDriven(int visibleOpaqueSections, boolean wasActivePrev, int minEnterSections) {
        if (minEnterSections <= 0) {
            return true;
        }
        int exitThreshold = Math.max(1, (minEnterSections * 3) / 4);
        return wasActivePrev ? (visibleOpaqueSections >= exitThreshold) : (visibleOpaqueSections >= minEnterSections);
    }

    /**
     * Pure workload hysteresis gate deciding whether the mid-frame TBDR render-pass split +
     * capped-resolution Hi-Z pyramid + Phase 2 indirect re-cull should run for the current frame.
     */
    static boolean shouldEngageMidFrameHiZ(int visibleOpaqueSections, boolean wasHiZPrev, int minEnterSections) {
        if (minEnterSections <= 0) {
            return true;
        }
        int exitThreshold = Math.max(1, (minEnterSections * 3) / 4);
        return wasHiZPrev ? (visibleOpaqueSections >= exitThreshold) : (visibleOpaqueSections >= minEnterSections);
    }

    private static VulkanCommandEncoderGpuDrivenAccess resolveEncoderAccess() {
        try {
            GpuDevice dev = RenderSystem.tryGetDevice();
            if (dev == null) {
                return null;
            }
            CommandEncoder encoder = dev.createCommandEncoder();
            if (encoder instanceof VulkanCommandEncoderGpuDrivenAccess direct) {
                return direct;
            }
            if (encoder instanceof FrontendCommandEncoder frontend) {
                CommandEncoderBackend backend = frontend.backend();
                if (backend instanceof VulkanCommandEncoderGpuDrivenAccess vkBackend) {
                    return vkBackend;
                }
            }
        } catch (Throwable ignored) {
            // Headless / early boot safety
        }
        return null;
    }

    private static void flushVk2BeforeCompute() {
        try {
            GpuDevice dev = RenderSystem.tryGetDevice();
            if (dev == null) {
                return;
            }
            VulkanCommandEncoderVk2Access vk2 = VulkanEncoderResolver.unwrap(dev.createCommandEncoder());
            if (vk2 != null) {
                vk2.vk2$flushBeforeCompute();
            }
        } catch (Throwable ignored) {
            // Optional when p2vk is disabled
        }
    }

    private static void recordImageSampledVk2(long vkImage) {
        if (vkImage == 0L) {
            return;
        }
        try {
            GpuDevice dev = RenderSystem.tryGetDevice();
            if (dev == null) {
                return;
            }
            VulkanCommandEncoderVk2Access vk2 = VulkanEncoderResolver.unwrap(dev.createCommandEncoder());
            if (vk2 != null) {
                vk2.vk2$recordImageSampled(vkImage);
            }
        } catch (Throwable ignored) {
            // Optional when p2vk is disabled
        }
    }

    private static void markNativeInitFailed(String reason, Throwable cause) {
        nativeInitFailed = true;
        if (!nativeInitFailedLogged) {
            nativeInitFailedLogged = true;
            if (cause != null) {
                LOGGER.warn("Borealium GPU-driven terrain native init failed ({}); falling back to CPU/Software Hi-Z terrain culling.", reason, cause);
            } else {
                LOGGER.warn("Borealium GPU-driven terrain native init failed ({}); falling back to CPU/Software Hi-Z terrain culling.", reason);
            }
        }
    }

    private static boolean ensureNativeContext(VulkanDevice vkDev) {
        if (nativeCtx != 0L && activeDevice == vkDev) {
            return true;
        }
        if (nativeCtx != 0L && activeDevice != vkDev) {
            shutdown(activeDevice);
        }
        if (nativeInitFailed) {
            return false;
        }
        if (!GpuDrivenNative.isNativeReady()) {
            markNativeInitFailed("native library symbols unavailable", null);
            return false;
        }
        try {
            VkDevice ldev = vkDev.vkDevice();
            VkPhysicalDevice pdev = ldev.getPhysicalDevice();
            long instHandle = vkDev.instance().vkInstance().address();
            long pfnGetInst = VK.getFunctionProvider().getFunctionAddress("vkGetInstanceProcAddr");
            long pfnGetDev = ldev.getCapabilities().vkGetDeviceProcAddr;

            long ctx = GpuDrivenNative.nativeCreate(
                    instHandle, pdev.address(), ldev.address(), pfnGetInst, pfnGetDev
            );
            if (ctx == 0L) {
                markNativeInitFailed("borealium_gpu_driven_create returned null", null);
                return false;
            }
            synchronized (NATIVE_CTX_LOCK) {
                nativeCtx = ctx;
            }
            activeDevice = vkDev;
            Tables t = tables;
            if (t != null) {
                t.allocator.markAllOccupiedDirty();
            }
            return true;
        } catch (Throwable t) {
            markNativeInitFailed(t.getClass().getSimpleName() + ": " + t.getMessage(), t);
            return false;
        }
    }

    private static boolean isMainDepthTargetReadyForPhase2(VkCommandBuffer cmdBuf, int expectedHiZW, int expectedHiZH) {
        if (cmdBuf == null || expectedHiZW <= 0 || expectedHiZH <= 0 || !VulkanCoreDispatch.hasDynamicRendering(cmdBuf)) {
            return false;
        }
        try {
            Minecraft mc = Minecraft.getInstance();
            RenderTarget target = (mc != null && mc.gameRenderer != null)
                    ? mc.gameRenderer.mainRenderTarget()
                    : null;
            if (target == null || !target.hasDepth()) {
                return false;
            }
            GpuTexture mainDepthTex = target.getDepthTexture();
            if (!(mainDepthTex instanceof VulkanGpuTexture vkDepthTex) || vkDepthTex.isClosed()) {
                return false;
            }
            int vkFmt = toVkDepthFormat(vkDepthTex.getFormat());
            int w = vkDepthTex.getWidth(0);
            int h = vkDepthTex.getHeight(0);
            if (vkFmt == 0 || w <= 0 || h <= 0) {
                return false;
            }
            if (lastRecordedDepthW != w || lastRecordedDepthH != h) {
                return false;
            }
            return GpuDrivenCullMath.computeHiZWidth(w, h) == expectedHiZW
                    && GpuDrivenCullMath.computeHiZHeight(w, h) == expectedHiZH;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static int toVkDepthFormat(GpuFormat fmt) {
        if (fmt == null) return 0;
        return switch (fmt) {
            case D32_FLOAT -> VK_FORMAT_D32_SFLOAT;
            case D32_FLOAT_S8_UINT -> VK_FORMAT_D32_SFLOAT_S8_UINT;
            case D24_UNORM_S8_UINT -> VK_FORMAT_D24_UNORM_S8_UINT;
            case D16_UNORM -> VK_FORMAT_D16_UNORM;
            default -> 0;
        };
    }

    // --- Test hooks ---

    static SectionMetadataAllocator allocatorForTesting() {
        return ensureTables().allocator;
    }

    static boolean areTablesAllocatedForTesting() {
        return tables != null;
    }

    static GpuDrivenCameraState cameraStateForTesting() {
        return cameraState;
    }

    public static void setNativeInitFailedForTesting(boolean failed) {
        nativeInitFailed = failed;
    }

    public static void setIncompatibleRenderPassForTesting(boolean detected) {
        incompatibleRenderPassDetected = detected;
    }

    public static void setBypassedByWorkloadGateForTesting(boolean bypassed) {
        bypassedByWorkloadGate = bypassed;
    }

    public static void recordFrameFallbackForTesting() {
        onFallbackFromActive(false, true);
    }

    public static void setFrameActiveForTesting(boolean active) {
        frameActive = active;
        if (active) {
            bypassedByWorkloadGate = false;
            consecutiveFrameFallbacks = 0;
        }
    }

    public static void resetForTesting() {
        clearFrameState();
        pendingUploadMesh = null;
        wasActivePrevFrame = false;
        wasHiZActivePrevFrame = false;
        bypassedByWorkloadGate = false;
        lastRecordedDepthW = 0;
        lastRecordedDepthH = 0;
        cameraState.invalidateHistory();
        cameraState.invalidateCurrentFrame();
        tables = null;
        synchronized (NATIVE_CTX_LOCK) {
            nativeCtx = 0L;
        }
        activeDevice = null;
        nativeInitFailed = false;
        nativeInitFailedLogged = false;
        incompatibleRenderPassDetected = false;
        bypassedByWorkloadGate = false;
        consecutiveFrameFallbacks = 0;
        overflowLogged = false;
        activationLogged = false;
        missingMixinsWarnLogged = false;
    }
}
