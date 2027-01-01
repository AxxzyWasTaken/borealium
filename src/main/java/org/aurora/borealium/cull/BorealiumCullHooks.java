package org.aurora.borealium.cull;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.GpuDevice;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.caffeinemc.mods.sodium.client.SodiumClientMod;
import net.caffeinemc.mods.sodium.client.gui.SodiumOptions;
import net.caffeinemc.mods.sodium.client.render.chunk.LocalSectionIndex;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.SortedRenderLists;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.caffeinemc.mods.sodium.client.render.viewport.Viewport;
import net.caffeinemc.mods.sodium.client.render.viewport.frustum.Frustum;
import net.caffeinemc.mods.sodium.client.render.viewport.frustum.SimpleFrustum;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.minecraft.client.Camera;
import net.minecraft.util.Mth;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.gpudriven.GpuDrivenCaps;
import org.aurora.borealium.gpudriven.GpuDrivenTerrainController;
import org.aurora.borealium.hiz2.SoftwareHiZController;
import org.aurora.borealium.vk.VulkanHiZController;
import org.aurora.borealium.mesh.SectionBoundsRegistry;
import org.aurora.borealium.mixin.t5.ChunkRenderListAccessor;
import org.aurora.borealium.mixin.t5.SimpleFrustumAccessor;
import org.aurora.borealium.mixin.t5.SortedRenderListsAccessor;
import org.aurora.borealium.mixin.t5.ViewportAccessor;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.joml.Vector4f;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.util.Arrays;

/**
 * Integration bridge connecting Track 5's native ARM64 NEON culler and front-to-back radix sorter
 * to Sodium 0.9.2's {@link SortedRenderLists} and {@link ChunkRenderList} pipeline.
 *
 * <p>Ordering contract for Apple Silicon TBDR HSR:
 * <ul>
 *   <li>{@code SortedRenderLists.lists} and each {@code ChunkRenderList.sectionsWithGeometry}
 *       are ordered strictly <b>front-to-back</b> (nearest first).</li>
 *   <li>Sodium's {@code DefaultChunkRenderer} iterates opaque/cutout passes with
 *       {@code iterator(false)} (forward = front-to-back for maximum TBDR HSR) and translucent
 *       passes with {@code iterator(true)} (reverse = back-to-front for exact alpha blending).</li>
 * </ul>
 */
public final class BorealiumCullHooks {
    /** Small conservative margin (1/16 block) added to tight AABBs against clip-plane FP rounding. */
    private static final float TIGHT_BOUNDS_EPSILON = 0.0625f;
    /** Conservative full-section margin matching Sodium's {@link Viewport#CHUNK_SECTION_MARGIN}. */
    private static final float FULL_SECTION_MARGIN = Viewport.CHUNK_SECTION_MARGIN;

    private static volatile TightBoundsProvider tightBoundsProvider = TightBoundsProvider.FULL_SECTION;
    private static volatile boolean useDirectBoundsRegistry = false;
    private static volatile SectionVisibilityOracle visibilityOracle = SectionVisibilityOracle.ALWAYS_VISIBLE;

    private static final int NON_CIRCULAR_CULL_OR_SORT_BITS =
            BorealiumServices.BIT_TIGHT_AABB_CULL
            | BorealiumServices.BIT_FRONT_TO_BACK
            | BorealiumServices.BIT_VULKAN_HIZ;

    private static final MethodHandle JOML_PLANES_GETTER = initJomlPlanesGetter();

    /** Render-thread-confined flag replacing ThreadLocal.get() on every ChunkRenderList.prepareForRender(). */
    private static boolean deferBatchInvalidation = false;

    /** Render-thread-confined reusable scratch workspace (zero per-frame heap allocations). */
    private static final ThreadLocal<FrameWorkspace> WORKSPACE = ThreadLocal.withInitial(FrameWorkspace::new);

    private BorealiumCullHooks() {}

    public static void beginFinalizeRenderLists() {
        beginFinalizeRenderLists(Integer.MAX_VALUE);
    }

    /**
     * Effective Hi-Z occlusion culling backend selected for the current frame.
     */
    public enum ActiveHiZMode {
        NONE,
        GPU_DRIVEN,
        LEGACY_VULKAN,
        SOFTWARE_ECORE
    }

    private static boolean isGpuDrivenReadyForFrame() {
        return GpuDrivenCaps.isGpuDrivenActive() && GpuDrivenTerrainController.isControllerReadyForFrame();
    }

    /**
     * Selects the active Hi-Z occlusion culler for the current frame.
     *
     * <p>Legacy Vulkan Hi-Z ({@code BIT_VULKAN_HIZ}) is only selected when
     * {@link VulkanHiZController#isActive()} is actually true (Track 6 mixins loaded and device
     * active). If GPU-driven terrain is opted in with {@code BIT_VULKAN_HIZ} set and enters a
     * lasting or repeating fallback, arbitration cleanly falls through to E-core Software Hi-Z
     * ({@code BIT_P2_HIZ}) instead of selecting a dead Legacy path.</p>
     */
    public static ActiveHiZMode selectActiveHiZMode(int bits) {
        if ((bits & BorealiumServices.BIT_ENABLED) == 0) {
            return ActiveHiZMode.NONE;
        }
        if (isGpuDrivenReadyForFrame()) {
            return ActiveHiZMode.GPU_DRIVEN;
        }
        if ((bits & BorealiumServices.BIT_VULKAN_HIZ) != 0 && VulkanHiZController.isActive()) {
            return ActiveHiZMode.LEGACY_VULKAN;
        }
        if ((bits & BorealiumServices.BIT_P2_HIZ) != 0 && SoftwareHiZController.isEnabled()) {
            return ActiveHiZMode.SOFTWARE_ECORE;
        }
        return ActiveHiZMode.NONE;
    }

    public static void beginFinalizeRenderLists(int renderDistanceChunks) {
        int bits = BorealiumServices.featureBits;
        boolean circularRdActive = (bits & BorealiumServices.BIT_CIRCULAR_RD_CULL) != 0
                && CircularRenderDistance.isActiveForRenderDistance(renderDistanceChunks);
        ActiveHiZMode hizMode = selectActiveHiZMode(bits);
        // Only defer Sodium's ChunkRenderList.prepareForRender section-set diffing when
        // processRenderLists will actually execute applyResultsToRenderLists. SOFTWARE_ECORE
        // is non-destructive and never prunes ChunkRenderList, so Sodium's native prepareForRender
        // must remain active when only SOFTWARE_ECORE is enabled.
        deferBatchInvalidation = (bits & (BorealiumServices.BIT_TIGHT_AABB_CULL | BorealiumServices.BIT_FRONT_TO_BACK)) != 0
                || circularRdActive
                || hizMode == ActiveHiZMode.LEGACY_VULKAN;
    }

    public static void endFinalizeRenderLists() {
        deferBatchInvalidation = false;
    }

    /**
     * Returns {@code true} while executing inside {@code RenderSectionManager.finalizeRenderLists}
     * with Track 5 tight-AABB/front-to-back, circular render distance, or active legacy Vulkan
     * Hi-Z culling enabled, so {@code ChunkRenderList.prepareForRender} defers section-set batch
     * invalidation until post-cull state is finalized. Zero {@code ThreadLocal.get()} or config
     * dispatch overhead.
     */
    public static boolean shouldDeferBatchInvalidation() {
        return deferBatchInvalidation;
    }

    /**
     * Clears per-world tight bounds and E-core Software Hi-Z registries on world unload.
     */
    public static void onWorldUnload() {
        SectionBoundsRegistry.INSTANCE.clear();
        SoftwareHiZController.onWorldUnload();
    }

    public static void setTightBoundsProvider(TightBoundsProvider provider) {
        tightBoundsProvider = (provider != null) ? provider : TightBoundsProvider.FULL_SECTION;
        useDirectBoundsRegistry = provider != null
                && provider.getClass().getName().startsWith("org.aurora.borealium.BorealiumMod");
    }

    public static TightBoundsProvider getTightBoundsProvider() {
        return tightBoundsProvider;
    }

    public static void setVisibilityOracle(SectionVisibilityOracle oracle) {
        visibilityOracle = (oracle != null) ? oracle : SectionVisibilityOracle.ALWAYS_VISIBLE;
    }

    public static SectionVisibilityOracle getVisibilityOracle() {
        return visibilityOracle;
    }

    private static MethodHandle initJomlPlanesGetter() {
        try {
            Field f = FrustumIntersection.class.getDeclaredField("planes");
            f.setAccessible(true);
            return MethodHandles.lookup().unreflectGetter(f);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean extractFrustumPlanes(Viewport viewport, SectionCullSorter sorter) {
        if (viewport == null || JOML_PLANES_GETTER == null) {
            return false;
        }
        Frustum frustum = ((ViewportAccessor) (Object) viewport).borealium$getFrustum();
        if (!(frustum instanceof SimpleFrustum simpleFrustum)) {
            return false;
        }
        FrustumIntersection fi = ((SimpleFrustumAccessor) (Object) simpleFrustum).borealium$getFrustumIntersection();
        if (fi == null) {
            return false;
        }
        try {
            Vector4f[] planes = (Vector4f[]) JOML_PLANES_GETTER.invokeExact(fi);
            if (planes == null || planes.length < 6) {
                return false;
            }
            for (int p = 0; p < 6; p++) {
                Vector4f v = planes[p];
                sorter.setFrustumPlane(p, v.x, v.y, v.z, v.w);
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static float computeFogCutoff(FogParameters fogParameters, int renderDistanceChunks) {
        if (fogParameters == null) {
            return 0.0f;
        }
        SodiumOptions opts = SodiumClientMod.options();
        if (opts == null || opts.performance == null || !opts.performance.useFogOcclusion) {
            return 0.0f;
        }
        if (!Mth.equal(fogParameters.alpha(), 1.0f)) {
            return 0.0f;
        }
        float cullDist = fogParameters.cullDistance();
        if (!Float.isFinite(cullDist) || cullDist <= 0.0f) {
            return 0.0f;
        }
        float maxRenderBlocks = renderDistanceChunks * 16.0f;
        return Math.min(maxRenderBlocks, cullDist + 0.5f);
    }

    /**
     * Replays cached section cull counts to {@link BorealiumMetrics#INSTANCE} on static-camera
     * frames where Sodium reuses the previous frame's {@link SortedRenderLists}.
     */
    public static void replayLastFrameMetrics() {
        int bits = BorealiumServices.featureBits;
        boolean anyNonCircular = (bits & NON_CIRCULAR_CULL_OR_SORT_BITS) != 0;
        boolean circularEnabled = (bits & BorealiumServices.BIT_CIRCULAR_RD_CULL) != 0;
        if ((bits & BorealiumServices.BIT_F3_TELEMETRY) == 0 || (!anyNonCircular && !circularEnabled)) {
            return;
        }
        FrameWorkspace ws = WORKSPACE.get();
        if (!ws.hasCachedMetrics || (!anyNonCircular && !ws.lastCircularRdActive)) {
            return;
        }
        BorealiumMetrics m = BorealiumMetrics.INSTANCE;
        if (m.sectionsSubmitted.get() == ws.lastSubmitted
                && m.sectionsDrawn.get() == ws.lastDrawn
                && m.sectionsFrustumCulled.get() == ws.lastFrustumCulled
                && m.sectionsHiZCulled.get() == ws.lastHiZCulled) {
            return;
        }
        m.sectionsSubmitted.set(ws.lastSubmitted);
        m.sectionsFrustumCulled.set(ws.lastFrustumCulled);
        m.sectionsHiZCulled.set(ws.lastHiZCulled);
        m.sectionsDrawn.set(ws.lastDrawn);
    }

    /**
     * Runs Track 5's tight-AABB frustum + cylindrical fog + Hi-Z culling and front-to-back
     * TBDR sorting pass over Sodium's freshly constructed {@link SortedRenderLists}.
     */
    public static void processRenderLists(
            SortedRenderLists renderLists,
            Viewport viewport,
            FogParameters fogParameters,
            int renderDistanceChunks
    ) {
        processRenderLists(renderLists, null, viewport, fogParameters, renderDistanceChunks);
    }

    /**
     * Runs Track 5's tight-AABB frustum + cylindrical fog + Hi-Z culling and front-to-back
     * TBDR sorting pass over Sodium's freshly constructed {@link SortedRenderLists}, and submits
     * the non-blocking E-core Software Hi-Z job when legacy GPU Hi-Z is off.
     */
    public static void processRenderLists(
            SortedRenderLists renderLists,
            Camera camera,
            Viewport viewport,
            FogParameters fogParameters,
            int renderDistanceChunks
    ) {
        int bits = BorealiumServices.featureBits;
        if ((bits & BorealiumServices.BIT_ENABLED) == 0 || renderLists == null || viewport == null) {
            return;
        }
        ActiveHiZMode hizMode = selectActiveHiZMode(bits);
        boolean doTightCull = (bits & BorealiumServices.BIT_TIGHT_AABB_CULL) != 0;
        boolean doFrontToBack = (bits & BorealiumServices.BIT_FRONT_TO_BACK) != 0;
        boolean doLegacyHiZ = (hizMode == ActiveHiZMode.LEGACY_VULKAN);
        boolean doCircularRd = (bits & BorealiumServices.BIT_CIRCULAR_RD_CULL) != 0
                && CircularRenderDistance.isActiveForRenderDistance(renderDistanceChunks);
        boolean doSoftwareHiZ = (hizMode == ActiveHiZMode.SOFTWARE_ECORE);

        if (!doTightCull && !doFrontToBack && !doLegacyHiZ && !doCircularRd) {
            FrameWorkspace wsIdle = WORKSPACE.get();
            wsIdle.lastCircularRdActive = false;
            wsIdle.hasCachedMetrics = false;
            if (doSoftwareHiZ && camera != null) {
                submitSoftwareHiZInternal(wsIdle, renderLists, camera, viewport.getTransform());
            }
            return;
        }

        ObjectArrayList<ChunkRenderList> lists = ((SortedRenderListsAccessor) (Object) renderLists).borealium$getLists();
        int regionCount = (lists != null) ? lists.size() : 0;
        FrameWorkspace ws = WORKSPACE.get();
        ws.lastCircularRdActive = doCircularRd;
        boolean recordMetrics = (bits & BorealiumServices.BIT_F3_TELEMETRY) != 0;
        if (regionCount == 0) {
            if (recordMetrics) {
                ws.recordMetrics(0, 0, 0, 0, 0L);
            }
            return;
        }

        long startNs = recordMetrics ? System.nanoTime() : 0L;

        TightBoundsProvider boundsProvider = tightBoundsProvider;
        boolean directRegistry = doTightCull && useDirectBoundsRegistry && SectionBoundsRegistry.INSTANCE.hasEntries();
        boolean hasTightBounds = doTightCull && !directRegistry
                && !useDirectBoundsRegistry
                && (boundsProvider != TightBoundsProvider.FULL_SECTION);
        /* E-core Software Hi-Z is intentionally non-destructive: culling is applied at batch-fill time
         * (DefaultChunkRendererP2HiZMixin) so occluded sections remain in SortedRenderLists for
         * visibility re-testing on subsequent frames without permanent pop-out holes. */
        SectionVisibilityOracle oracle = doLegacyHiZ
                ? visibilityOracle
                : SectionVisibilityOracle.ALWAYS_VISIBLE;
        boolean hasHiZOracle = (oracle != SectionVisibilityOracle.ALWAYS_VISIBLE);

        // Count total sections with geometry across all regions
        int totalSections = 0;
        for (int r = 0; r < regionCount; r++) {
            totalSections += lists.get(r).getSectionsWithGeometryCount();
        }
        if (totalSections == 0) {
            // Sync any region whose geometry dropped from non-zero to zero since last frame
            for (int r = 0; r < regionCount; r++) {
                ChunkRenderList list = lists.get(r);
                ChunkRenderListAccessor acc = (ChunkRenderListAccessor) list;
                int prevCount = acc.borealium$getPrevSectionsWithGeometryCount();
                ChunkRenderListOrderTracker tracker = (list instanceof ChunkRenderListOrderTracker t) ? t : null;
                boolean clearedInPrepare = tracker != null && tracker.borealium$wasClearedInPrepare();
                if (tracker != null) {
                    tracker.borealium$setClearedInPrepare(false);
                }
                if (prevCount != 0) {
                    long emptySig = 0xCBF29CE484222325L;
                    if (tracker != null) {
                        tracker.borealium$setLastOrderSig(emptySig);
                    }
                    acc.borealium$setPrevSectionsWithGeometryCount(0);
                    Arrays.fill(acc.borealium$getPrevSectionsWithGeometryMap(), 0L);
                    if (!clearedInPrepare) {
                        list.getRegion().clearAllCachedBatches();
                    }
                }
            }
            if (recordMetrics) {
                ws.recordMetrics(0, 0, 0, 0, System.nanoTime() - startNs);
            }
            return;
        }

        ws.ensureCapacity(totalSections, regionCount);
        SectionCullSorter sorter = ws.sorter;

        CameraTransform transform = viewport.getTransform();
        int camIntX = transform.intX;
        int camIntY = transform.intY;
        int camIntZ = transform.intZ;
        float camFracX = transform.fracX;
        float camFracY = transform.fracY;
        float camFracZ = transform.fracZ;

        boolean useFrustum = doTightCull && extractFrustumPlanes(viewport, sorter);
        float fogCutoff = doTightCull ? computeFogCutoff(fogParameters, renderDistanceChunks) : 0.0f;
        float circularRdCutoff = doCircularRd ? CircularRenderDistance.computeCutoffBlocks(renderDistanceChunks) : 0.0f;
        if (fogCutoff > 0.0f && circularRdCutoff > 0.0f && fogCutoff <= circularRdCutoff) {
            // Cylindrical fog already enforces horiz_dist <= fogCutoff <= circularRdCutoff.
            circularRdCutoff = 0.0f;
        }

        int[] flatRegionIdx = ws.flatRegionIdx;
        byte[] flatLocalIdx = ws.flatLocalIdx;
        int[] flatSx = ws.flatSx;
        int[] flatSy = ws.flatSy;
        int[] flatSz = ws.flatSz;
        float[] tmpBounds = ws.tmpLocalBounds;
        SectionBoundsRegistry boundsReg = directRegistry ? SectionBoundsRegistry.INSTANCE : null;

        int flat = 0;
        for (int r = 0; r < regionCount; r++) {
            ChunkRenderList list = lists.get(r);
            ws.originalRegions[r] = list;
            int geomCount = list.getSectionsWithGeometryCount();
            if (geomCount == 0) {
                continue;
            }
            RenderRegion region = list.getRegion();
            int regChunkX = region.getChunkX();
            int regChunkY = region.getChunkY();
            int regChunkZ = region.getChunkZ();
            byte[] secBytes = ((ChunkRenderListAccessor) list).borealium$getSectionsWithGeometry();

            for (int j = 0; j < geomCount; j++) {
                int localIdx = secBytes[j] & 0xFF;
                int sx = regChunkX + LocalSectionIndex.unpackX(localIdx);
                int sy = regChunkY + LocalSectionIndex.unpackY(localIdx);
                int sz = regChunkZ + LocalSectionIndex.unpackZ(localIdx);

                float baseX = (float) ((sx << 4) - camIntX) - camFracX;
                float baseY = (float) ((sy << 4) - camIntY) - camFracY;
                float baseZ = (float) ((sz << 4) - camIntZ) - camFracZ;

                boolean wroteBounds = false;
                if (directRegistry) {
                    wroteBounds = boundsReg.fillCullSorter(
                            SectionBoundsRegistry.packSectionPos(sx, sy, sz),
                            sorter, flat, baseX, baseY, baseZ, TIGHT_BOUNDS_EPSILON
                    );
                } else if (hasTightBounds && boundsProvider.getLocalBounds(sx, sy, sz, tmpBounds)) {
                    if (tmpBounds[0] <= tmpBounds[3] && tmpBounds[1] <= tmpBounds[4] && tmpBounds[2] <= tmpBounds[5]) {
                        sorter.setSectionBounds(
                                flat,
                                baseX + tmpBounds[0] - TIGHT_BOUNDS_EPSILON,
                                baseY + tmpBounds[1] - TIGHT_BOUNDS_EPSILON,
                                baseZ + tmpBounds[2] - TIGHT_BOUNDS_EPSILON,
                                baseX + tmpBounds[3] + TIGHT_BOUNDS_EPSILON,
                                baseY + tmpBounds[4] + TIGHT_BOUNDS_EPSILON,
                                baseZ + tmpBounds[5] + TIGHT_BOUNDS_EPSILON
                        );
                    } else {
                        // Explicit empty-section sentinel (min > max)
                        sorter.setSectionBounds(
                                flat,
                                baseX + tmpBounds[0], baseY + tmpBounds[1], baseZ + tmpBounds[2],
                                baseX + tmpBounds[3], baseY + tmpBounds[4], baseZ + tmpBounds[5]
                        );
                    }
                    wroteBounds = true;
                }

                if (!wroteBounds) {
                    sorter.setSectionBounds(
                            flat,
                            baseX - FULL_SECTION_MARGIN,
                            baseY - FULL_SECTION_MARGIN,
                            baseZ - FULL_SECTION_MARGIN,
                            baseX + 16.0f + FULL_SECTION_MARGIN,
                            baseY + 16.0f + FULL_SECTION_MARGIN,
                            baseZ + 16.0f + FULL_SECTION_MARGIN
                    );
                }
                flatRegionIdx[flat] = r;
                flatLocalIdx[flat] = (byte) localIdx;
                if (hasHiZOracle) {
                    flatSx[flat] = sx;
                    flatSy[flat] = sy;
                    flatSz[flat] = sz;
                }
                flat++;
            }
        }

        boolean useHizBitset = hasHiZOracle
                && oracle.fillVisibilityBitset(totalSections, flatSx, flatSy, flatSz, sorter.hizBitsetBuffer());

        // Camera position in camera-relative coordinates is (0, 0, 0).
        int visibleCount = sorter.cullAndSort(
                totalSections,
                useFrustum,
                0.0f, 0.0f, 0.0f,
                fogCutoff,
                useHizBitset,
                circularRdCutoff
        );

        applyResultsToRenderLists(ws, lists, regionCount, totalSections, visibleCount, doFrontToBack);

        if (doSoftwareHiZ && camera != null) {
            submitSoftwareHiZInternal(ws, renderLists, camera, transform);
        }

        if (recordMetrics) {
            long elapsedNs = System.nanoTime() - startNs;
            CullStats stats = sorter.lastStats();
            ws.recordMetrics(
                    stats.submitted,
                    stats.totalGeometricCulled(),
                    stats.hizCulled,
                    stats.visible,
                    elapsedNs
            );
        }
    }

    private static void applyResultsToRenderLists(
            FrameWorkspace ws,
            ObjectArrayList<ChunkRenderList> lists,
            int regionCount,
            int totalSections,
            int visibleCount,
            boolean doFrontToBack
    ) {
        SectionCullSorter sorter = ws.sorter;
        int[] flatRegionIdx = ws.flatRegionIdx;
        byte[] flatLocalIdx = ws.flatLocalIdx;
        int[] regionNewCount = ws.regionNewCount;
        int[] regionFirstOrder = ws.regionOrder;
        int[] regionStamp = ws.regionVisitedStamp;
        byte[] regionSectionBuf = ws.regionSectionScratch;
        ChunkRenderList[] origRegions = ws.originalRegions;

        Arrays.fill(regionNewCount, 0, regionCount, 0);
        int stamp = ws.nextStamp();
        int orderedRegionCount = 0;

        if (doFrontToBack) {
            // Single O(V) pass over strictly front-to-back sorted section indices:
            // - Each region's sections are collected in strict front-to-back order.
            // - Regions themselves are ordered by their nearest visible section!
            for (int k = 0; k < visibleCount; k++) {
                int flatIdx = sorter.getSortedIndex(k);
                int r = flatRegionIdx[flatIdx];
                if (regionStamp[r] != stamp) {
                    regionStamp[r] = stamp;
                    regionFirstOrder[orderedRegionCount++] = r;
                }
                int pos = regionNewCount[r]++;
                regionSectionBuf[(r << 8) + pos] = flatLocalIdx[flatIdx];
            }
        } else {
            // Culling only (preserve Sodium's original region & section ordering)
            int surviveStamp = ws.nextSurviveStamp();
            int[] surviveMarks = ws.survivingMarks;
            for (int k = 0; k < visibleCount; k++) {
                surviveMarks[sorter.getSortedIndex(k)] = surviveStamp;
            }
            for (int flatIdx = 0; flatIdx < totalSections; flatIdx++) {
                if (surviveMarks[flatIdx] != surviveStamp) {
                    continue;
                }
                int r = flatRegionIdx[flatIdx];
                if (regionStamp[r] != stamp) {
                    regionStamp[r] = stamp;
                    regionFirstOrder[orderedRegionCount++] = r;
                }
                int pos = regionNewCount[r]++;
                regionSectionBuf[(r << 8) + pos] = flatLocalIdx[flatIdx];
            }
        }

        // Write updated post-cull section lists, sync Sodium's prevSectionsWithGeometry* state,
        // and invalidate cached MultiDrawBatches ONLY when the post-cull set or order actually changed.
        for (int r = 0; r < regionCount; r++) {
            ChunkRenderList list = origRegions[r];
            ChunkRenderListAccessor acc = (ChunkRenderListAccessor) list;
            int oldCount = list.getSectionsWithGeometryCount();
            int newCount = regionNewCount[r];
            int prevCount = acc.borealium$getPrevSectionsWithGeometryCount();
            ChunkRenderListOrderTracker tracker = (list instanceof ChunkRenderListOrderTracker t) ? t : null;
            boolean clearedInPrepare = tracker != null && tracker.borealium$wasClearedInPrepare();

            if (oldCount == 0 && newCount == 0 && prevCount == 0) {
                if (tracker != null) {
                    tracker.borealium$setClearedInPrepare(false);
                }
                continue;
            }

            byte[] dstSections = acc.borealium$getSectionsWithGeometry();
            long[] dstMap = acc.borealium$getSectionsWithGeometryMap();
            long[] prevMap = acc.borealium$getPrevSectionsWithGeometryMap();
            long prevSig = (tracker != null) ? tracker.borealium$getLastOrderSig() : Long.MIN_VALUE;

            long nextSig = syncPostCullSectionState(
                    regionSectionBuf, r << 8,
                    oldCount, newCount, prevCount,
                    dstSections, dstMap, prevMap
            );
            boolean setChanged = (newCount != prevCount) || !Arrays.equals(dstMap, prevMap);
            boolean orderChanged = (tracker == null) || (prevSig != nextSig);

            if (newCount != oldCount) {
                acc.borealium$setSectionsWithGeometryCount(newCount);
            }
            acc.borealium$setPrevSectionsWithGeometryCount(newCount);
            System.arraycopy(dstMap, 0, prevMap, 0, dstMap.length);

            if (tracker != null) {
                tracker.borealium$setLastOrderSig(nextSig);
                tracker.borealium$setClearedInPrepare(false);
            }
            if ((setChanged || orderChanged) && !clearedInPrepare) {
                list.getRegion().clearAllCachedBatches();
            }
        }

        // Rebuild SortedRenderLists.lists in front-to-back region order.
        // Keep any regions with 0 remaining geometry that still hold sprites or block entities.
        lists.clear();
        for (int i = 0; i < orderedRegionCount; i++) {
            lists.add(origRegions[regionFirstOrder[i]]);
        }
        for (int r = 0; r < regionCount; r++) {
            if (regionStamp[r] != stamp) {
                ChunkRenderList list = origRegions[r];
                if (list.getSectionsWithSpritesCount() > 0 || list.getSectionsWithEntitiesCount() > 0) {
                    lists.add(list);
                }
            }
        }
    }

    /**
     * Copies post-cull sections into {@code dstSections}, rebuilds {@code dstMap} when sections were
     * culled, and computes an order-sensitive 64-bit FNV-1a signature. Pure helper exposed
     * package-private for unit tests.
     */
    static long syncPostCullSectionState(
            byte[] srcSections,
            int srcOff,
            int oldCount,
            int newCount,
            int prevCount,
            byte[] dstSections,
            long[] dstMap,
            long[] prevMap
    ) {
        long sig = 0xCBF29CE484222325L ^ newCount;
        if (newCount != oldCount) {
            Arrays.fill(dstMap, 0L);
        }
        for (int j = 0; j < newCount; j++) {
            byte b = srcSections[srcOff + j];
            dstSections[j] = b;
            int localIdx = b & 0xFF;
            if (newCount != oldCount) {
                dstMap[localIdx >>> 6] |= (1L << (localIdx & 63));
            }
            sig = (sig ^ localIdx) * 0x100000001B3L;
        }
        return sig;
    }

    /**
     * Pure post-cull invalidation + prev-state synchronization step mirroring
     * {@link #applyResultsToRenderLists} for deterministic unit testing.
     *
     * @return {@code true} if {@code clearAllCachedBatches()} must be called
     */
    static boolean shouldInvalidateAndSyncPrevState(
            byte[] srcSections,
            int srcOff,
            int oldCount,
            int newCount,
            int[] prevCountHolder,
            byte[] dstSections,
            long[] dstMap,
            long[] prevMap,
            long[] lastSigHolder,
            boolean clearedInPrepare
    ) {
        int prevCount = prevCountHolder[0];
        if (oldCount == 0 && newCount == 0 && prevCount == 0) {
            return false;
        }
        long nextSig = syncPostCullSectionState(
                srcSections, srcOff, oldCount, newCount, prevCount, dstSections, dstMap, prevMap
        );
        boolean setChanged = (newCount != prevCount) || !Arrays.equals(dstMap, prevMap);
        boolean orderChanged = (lastSigHolder[0] != nextSig);

        prevCountHolder[0] = newCount;
        System.arraycopy(dstMap, 0, prevMap, 0, dstMap.length);
        lastSigHolder[0] = nextSig;

        return (setChanged || orderChanged) && !clearedInPrepare;
    }

    /**
     * Submits a non-blocking E-core Software Hi-Z job from already-sorted render lists.
     * Safe to invoke on static frames during PROBE convergence; zero-overhead no-op in SLEEP/COOLDOWN.
     */
    public static void submitSoftwareHiZ(SortedRenderLists renderLists, Camera camera, Viewport viewport) {
        int bits = BorealiumServices.featureBits;
        if (renderLists == null || camera == null || viewport == null
                || selectActiveHiZMode(bits) != ActiveHiZMode.SOFTWARE_ECORE) {
            return;
        }
        submitSoftwareHiZInternal(WORKSPACE.get(), renderLists, camera, viewport.getTransform());
    }

    private static void submitSoftwareHiZInternal(
            FrameWorkspace ws,
            SortedRenderLists renderLists,
            Camera camera,
            CameraTransform transform
    ) {
        if (transform == null) {
            return;
        }
        Matrix4f vp = camera.getViewRotationProjectionMatrix(ws.tmpViewProj);
        if (vp == null) {
            return;
        }
        if (!isDeviceZZeroToOne()) {
            // Convert [-1..1] reversed NDC Z to [0..1] Reverse-Z: z' = 0.5*z + 0.5*w
            vp.m02(0.5f * (vp.m02() + vp.m03()));
            vp.m12(0.5f * (vp.m12() + vp.m13()));
            vp.m22(0.5f * (vp.m22() + vp.m23()));
            vp.m32(0.5f * (vp.m32() + vp.m33()));
        }
        long nowNs = System.nanoTime();
        long prevNs = ws.lastHiZSubmitNs;
        ws.lastHiZSubmitNs = nowNs;
        float frameTimeMs = (prevNs > 0L && nowNs > prevNs)
                ? Math.min(100.0f, (nowNs - prevNs) * 1.0e-6f)
                : 1.0f;
        SoftwareHiZController.submitFromSortedRenderLists(
                renderLists, transform, vp, camera.yRot(), camera.xRot(), frameTimeMs);
    }

    private static boolean isDeviceZZeroToOne() {
        try {
            GpuDevice dev = RenderSystem.tryGetDevice();
            return dev == null || dev.getDeviceInfo() == null || dev.getDeviceInfo().isZZeroToOne();
        } catch (Throwable ignored) {
            return true;
        }
    }

    /**
     * Thread-confined reusable arrays to keep per-frame GC allocation strictly at zero.
     */
    private static final class FrameWorkspace {
        boolean inFinalizeRenderLists = false;
        final SectionCullSorter sorter = new SectionCullSorter(4096);
        final float[] tmpLocalBounds = new float[6];
        final Matrix4f tmpViewProj = new Matrix4f();
        long lastHiZSubmitNs = 0L;

        int[] flatRegionIdx = new int[4096];
        byte[] flatLocalIdx = new byte[4096];
        int[] flatSx = new int[4096];
        int[] flatSy = new int[4096];
        int[] flatSz = new int[4096];
        int[] survivingMarks = new int[4096];

        ChunkRenderList[] originalRegions = new ChunkRenderList[128];
        int[] regionNewCount = new int[128];
        int[] regionOrder = new int[128];
        int[] regionVisitedStamp = new int[128];
        byte[] regionSectionScratch = new byte[128 << 8];

        private int regionStampCounter = 1;
        private int surviveStampCounter = 1;

        boolean hasCachedMetrics = false;
        boolean lastCircularRdActive = false;
        int lastSubmitted;
        int lastFrustumCulled;
        int lastHiZCulled;
        int lastDrawn;

        void ensureCapacity(int sections, int regions) {
            sorter.ensureCapacity(sections);
            if (sections > flatRegionIdx.length) {
                int cap = flatRegionIdx.length;
                while (cap < sections) cap <<= 1;
                flatRegionIdx = new int[cap];
                flatLocalIdx = new byte[cap];
                flatSx = new int[cap];
                flatSy = new int[cap];
                flatSz = new int[cap];
                survivingMarks = new int[cap];
            }
            if (regions > originalRegions.length) {
                int cap = originalRegions.length;
                while (cap < regions) cap <<= 1;
                originalRegions = new ChunkRenderList[cap];
                regionNewCount = new int[cap];
                regionOrder = new int[cap];
                regionVisitedStamp = new int[cap];
                regionSectionScratch = new byte[cap << 8];
            }
        }

        int nextStamp() {
            int s = ++regionStampCounter;
            if (s == 0) {
                Arrays.fill(regionVisitedStamp, 0);
                s = ++regionStampCounter;
            }
            return s;
        }

        int nextSurviveStamp() {
            int s = ++surviveStampCounter;
            if (s == 0) {
                Arrays.fill(survivingMarks, 0);
                s = ++surviveStampCounter;
            }
            return s;
        }

        void recordMetrics(int submitted, int frustumAndFogCulled, int hizCulled, int drawn, long elapsedNs) {
            this.hasCachedMetrics = true;
            this.lastSubmitted = submitted;
            this.lastFrustumCulled = frustumAndFogCulled;
            this.lastHiZCulled = hizCulled;
            this.lastDrawn = drawn;

            BorealiumMetrics m = BorealiumMetrics.INSTANCE;
            m.sectionsSubmitted.set(submitted);
            m.sectionsFrustumCulled.set(frustumAndFogCulled);
            m.sectionsHiZCulled.set(hizCulled);
            m.sectionsDrawn.set(drawn);
            m.lastCullTimeNs.set(elapsedNs);
        }
    }
}
