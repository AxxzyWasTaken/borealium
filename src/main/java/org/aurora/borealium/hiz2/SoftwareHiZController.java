package org.aurora.borealium.hiz2;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.caffeinemc.mods.sodium.client.render.chunk.LocalSectionIndex;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderListIterable;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.SortedRenderLists;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.cull.BorealiumCullHooks;
import org.aurora.borealium.cull.SectionVisibilityOracle;
import org.aurora.borealium.gpudriven.GpuDrivenTerrainController;
import org.aurora.borealium.mesh.SectionBoundsRegistry;
import org.aurora.borealium.mixin.t5.ChunkRenderListAccessor;
import org.aurora.borealium.mixin.t5.SortedRenderListsAccessor;
import org.joml.Matrix4f;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Phase 2 Wave 2E controller: Zero-Stall Apple Silicon E-Core NEON {@code 256x144} Reverse-Z
 * Software Hi-Z Occlusion Culler.
 *
 * <p>Key properties:
 * <ul>
 *   <li><b>0.0 us GPU cost</b> at all resolutions (including 3456x2234 native Retina) and works
 *       identically under both Classic Transparency ({@code !useOit}) and OIT modes.</li>
 *   <li><b>4-state Hysteresis FSM</b> ({@code SLEEP / PROBE / ACTIVE / COOLDOWN}): light scenes
 *       ({@code < 800} sections) stay in {@code SLEEP} with {@code 0.0 us} E-core / GPU work,
 *       un-occludable oceans lock cleanly into 120-frame {@code COOLDOWN}, and static cameras
 *       reuse the cached visibility bitset at {@code 0.0 us} E-core cost.</li>
 *   <li><b>Zero JNI array copies:</b> writes camera-relative occluder boxes and Track-3 tight
 *       AABBs directly into native 2-slot ping-pong {@link ByteBuffer}s and reads the resulting
 *       {@code uint32_t} visibility bitset directly from off-heap memory.</li>
 *   <li><b>Zero pop-in on rapid 180-degree flicks:</b> compares current camera pose against the
 *       completed mask's pose; same-frame completions stay 100% active during fast turns, while
 *       any lagged mask exceeding the rotation/teleport threshold conservatively bypasses culling.</li>
 *   <li><b>Zero stale {@code MultiDrawBatch} holes:</b> tracks per-{@link RenderRegion} 256-bit
 *       visibility masks via {@link RegionVisibilityDiffTracker} and invalidates ONLY regions
 *       whose mask actually changed, preserving 100% of Track 7 draw coalescing.</li>
 * </ul>
 */
public final class SoftwareHiZController {
    public static final int MAX_OCCLUDER_SECTIONS = 192;
    public static final float DEFAULT_EXPAND_MARGIN = 0.0625f;
    public static final float DEFAULT_DEPTH_BIAS = 1e-4f;

    /** Rapid camera rotation / teleport guard thresholds (for any lagged mask). */
    public static final double RAPID_MOVE_DIST_SQ = 16.0;    /* 4 blocks */
    public static final float RAPID_ROT_DEG = 15.0f;         /* 15 degrees */

    private static final int MAP_CAPACITY = 131072;          /* Power of 2, > 2 * MAX_SECTIONS */
    private static final int MAP_MASK = MAP_CAPACITY - 1;
    private static final long EMPTY_KEY = Long.MIN_VALUE;

    /**
     * One-line {@link SectionVisibilityOracle} adapter for wiring into {@code BorealiumCullHooks}.
     */
    public static final SectionVisibilityOracle VISIBILITY_ORACLE = new SectionVisibilityOracle() {
        @Override
        public boolean isSectionVisible(int sectionX, int sectionY, int sectionZ) {
            return SoftwareHiZController.isSectionVisibleNoCount(sectionX, sectionY, sectionZ);
        }

        @Override
        public boolean fillVisibilityBitset(
                int count,
                int[] sectionX,
                int[] sectionY,
                int[] sectionZ,
                ByteBuffer outBitset
        ) {
            if (!isCullingMaskActive() || count <= 0) {
                return false;
            }
            int wordCount = (count + 63) >>> 6;
            for (int w = 0; w < wordCount; w++) {
                long bits = 0L;
                int base = w << 6;
                int end = Math.min(base + 64, count);
                for (int i = base; i < end; i++) {
                    if (isSectionVisibleNoCount(sectionX[i], sectionY[i], sectionZ[i])) {
                        bits |= (1L << (i - base));
                    }
                }
                outBitset.putLong(w << 3, bits);
            }
            return true;
        }
    };

    private static final boolean ALLOW_WITH_POLYDIUM =
            Boolean.parseBoolean(System.getProperty("borealium.p2hizWithPolydium", "false"));

    private static volatile boolean enabled = true;
    private static boolean initFailed = false;
    private static long nativeCtx = 0L;

    private static final ByteBuffer[] occBufs = new ByteBuffer[SoftwareHiZNative.SLOT_COUNT];
    private static final ByteBuffer[] aabbBufs = new ByteBuffer[SoftwareHiZNative.SLOT_COUNT];
    private static final ByteBuffer[] visBufs = new ByteBuffer[SoftwareHiZNative.SLOT_COUNT];
    private static final SectionMap[] slotMaps = new SectionMap[] { new SectionMap(), new SectionMap() };

    private static final double[] slotCamX = new double[SoftwareHiZNative.SLOT_COUNT];
    private static final double[] slotCamY = new double[SoftwareHiZNative.SLOT_COUNT];
    private static final double[] slotCamZ = new double[SoftwareHiZNative.SLOT_COUNT];
    private static final float[] slotYaw = new float[SoftwareHiZNative.SLOT_COUNT];
    private static final float[] slotPitch = new float[SoftwareHiZNative.SLOT_COUNT];
    private static final long[] slotOccluderGen = new long[SoftwareHiZNative.SLOT_COUNT];
    private static final int[] slotSectionCount = new int[SoftwareHiZNative.SLOT_COUNT];

    private static final HiZHysteresisFsm FSM = new HiZHysteresisFsm();
    private static final RegionVisibilityDiffTracker REGION_DIFF_TRACKER = new RegionVisibilityDiffTracker();

    private static long lastConsumedGen = 0L;
    private static int activeReadSlot = -1;
    private static int activeTestedSections = 0;
    private static int activeCulledSections = 0;
    private static boolean hasValidMask = false;
    private static boolean rapidRotationBypass = false;
    private static boolean staticCameraReuseActive = false;
    private static boolean requireFreshSubmissionAfterHandoff = false;

    /* Static-camera ACTIVE O(1) short-circuit state for onPrepareChunkRender */
    private static long lastDiffedGen = -1L;
    private static boolean lastDiffedBypass = true;
    private static ChunkRenderListIterable lastDiffedRenderLists = null;

    /* Latest submitted camera pose for 0-arg consumeReadyMask() / prepare() hook */
    private static double latestCamX = 0.0;
    private static double latestCamY = 0.0;
    private static double latestCamZ = 0.0;
    private static float latestYawDeg = 0.0f;
    private static float latestPitchDeg = 0.0f;
    private static boolean hasLatestPose = false;

    /* Scratch buffers (render-thread confined, zero per-frame heap allocations) */
    private static final float[] tmpVpArray = new float[16];
    private static final int[] tmpBoxes3 = new int[3];
    private static final float[] tmpLocalBounds6 = new float[6];

    private SoftwareHiZController() {}

    public static boolean isEnabled() {
        return enabled && !initFailed
                && (BorealiumServices.featureBits & BorealiumServices.BIT_P2_HIZ) != 0
                && (ALLOW_WITH_POLYDIUM
                        || !ModCompatMatrix.hasPolydiumSafe()
                        || ModCompatMatrix.isPolydiumOcclusionTakeoverActiveSafe())
                && SoftwareHiZNative.isNativeAvailable();
    }

    public static void setEnabled(boolean value) {
        enabled = value;
        if (!value) {
            hasValidMask = false;
            rapidRotationBypass = true;
            activeTestedSections = 0;
            activeCulledSections = 0;
            staticCameraReuseActive = false;
            BorealiumMetrics.INSTANCE.lastHiZTimeNs.set(0L);
        }
    }

    public static boolean isNativeAvailable() {
        return SoftwareHiZNative.isNativeAvailable();
    }

    public static boolean isNeonEnabled() {
        return SoftwareHiZNative.isNeonEnabled();
    }

    public static HiZHysteresisFsm.State getFsmState() {
        return FSM.state();
    }

    public static HiZHysteresisFsm getFsm() {
        return FSM;
    }

    public static RegionVisibilityDiffTracker getRegionDiffTracker() {
        return REGION_DIFF_TRACKER;
    }

    public static int getLastCulledCount() {
        return activeCulledSections;
    }

    public static int getLastTestedCount() {
        return activeTestedSections;
    }

    public static long getLastECoreTimeNs() {
        return (nativeCtx != 0L) ? SoftwareHiZNative.lastElapsedNs(nativeCtx) : 0L;
    }

    public static boolean isAsyncJobBusy() {
        return nativeCtx != 0L && SoftwareHiZNative.isBusy(nativeCtx);
    }

    static long completedGenerationForTest() {
        return (nativeCtx != 0L) ? SoftwareHiZNative.completedGen(nativeCtx) : 0L;
    }

    public static boolean isStaticCameraReuseActive() {
        return staticCameraReuseActive;
    }

    public static boolean isRapidRotationBypassActive() {
        return rapidRotationBypass;
    }

    public static boolean isCullingMaskActive() {
        return enabled && hasValidMask && !rapidRotationBypass
                && !requireFreshSubmissionAfterHandoff
                && activeReadSlot >= 0
                && FSM.shouldExecuteWork()
                && (BorealiumServices.featureBits & BorealiumServices.BIT_P2_HIZ) != 0;
    }

    /**
     * Non-blocking async job submission for the 2-worker E-core Software Hi-Z pool.
     *
     * <p>Zero-overhead fast paths:
     * <ul>
     *   <li>In {@code SLEEP} / {@code COOLDOWN}: returns {@code false} immediately ({@code 0.0 us} E-core).</li>
     *   <li>In {@code ACTIVE} with unchanged camera pose, occluder generation, and section count:
     *       reuses the cached visibility bitset ({@code 0.0 us} E-core).</li>
     *   <li>If workers are still busy on a prior job: never blocks, returns {@code false}.</li>
     * </ul>
     *
     * @param viewProj       camera-relative Reverse-Z ViewProj matrix (near=1.0, far=0.0)
     * @param camX           world camera X
     * @param camY           world camera Y
     * @param camZ           world camera Z
     * @param yawDeg         camera yaw in degrees
     * @param pitchDeg       camera pitch in degrees
     * @param frameTimeMs    recent frame duration in milliseconds (for hysteresis FSM)
     * @param sectionCount   number of frustum-visible sections (ordered front-to-back)
     * @param sectionCoords3 flat {@code [sx, sy, sz, ...]} of length {@code >= sectionCount * 3}
     * @param tightAabbs6    flat camera-relative {@code [minX, minY, minZ, maxX, maxY, maxZ, ...]}
     * @return {@code true} if a new async E-core job was dispatched
     */
    public static boolean submitAsyncJob(
            Matrix4f viewProj,
            double camX, double camY, double camZ,
            float yawDeg, float pitchDeg,
            float frameTimeMs,
            int sectionCount,
            int[] sectionCoords3,
            float[] tightAabbs6
    ) {
        return submitJobInternal(
                viewProj, camX, camY, camZ, yawDeg, pitchDeg, frameTimeMs,
                sectionCount, sectionCoords3, tightAabbs6,
                DEFAULT_EXPAND_MARGIN, DEFAULT_DEPTH_BIAS, false, false);
    }

    /**
     * High-level entry point for wiring at the tail of Track 5 {@code processRenderLists()}
     * (after front-to-back sorting): extracts Track-3 tight AABBs and kicks the async E-core job.
     */
    public static boolean submitFromSortedRenderLists(
            SortedRenderLists renderLists,
            CameraTransform camera,
            Matrix4f viewProj,
            float yawDeg,
            float pitchDeg,
            float frameTimeMs
    ) {
        if (!isEnabled() || renderLists == null || camera == null || viewProj == null) {
            return false;
        }
        ObjectArrayList<ChunkRenderList> lists = ((SortedRenderListsAccessor) (Object) renderLists).borealium$getLists();
        int camIntX = camera.intX;
        int camIntY = camera.intY;
        int camIntZ = camera.intZ;
        float camFracX = camera.fracX;
        float camFracY = camera.fracY;
        float camFracZ = camera.fracZ;
        double camX = (double) camIntX + (double) camFracX;
        double camY = (double) camIntY + (double) camFracY;
        double camZ = (double) camIntZ + (double) camFracZ;

        staticCameraReuseActive = false;
        latestCamX = camX;
        latestCamY = camY;
        latestCamZ = camZ;
        latestYawDeg = yawDeg;
        latestPitchDeg = pitchDeg;
        hasLatestPose = true;

        if (lists == null || lists.isEmpty()) {
            FSM.onFrameStart(0, frameTimeMs);
            clearIdleCullingState();
            return false;
        }

        int regionCount = lists.size();
        int totalSections = 0;
        for (int r = 0; r < regionCount; r++) {
            totalSections += lists.get(r).getSectionsWithGeometryCount();
        }
        if (totalSections == 0) {
            FSM.onFrameStart(0, frameTimeMs);
            clearIdleCullingState();
            return false;
        }

        int capped = Math.min(totalSections, SoftwareHiZNative.MAX_SECTIONS);

        /* Run 4-state hysteresis FSM BEFORE any per-section StampedLock/AABB scan so SLEEP and
         * COOLDOWN frames incur zero O(sections) render-thread work. */
        HiZHysteresisFsm.State state = FSM.onFrameStart(capped, frameTimeMs);
        if (!FSM.shouldExecuteWork()) {
            clearIdleCullingState();
            return false;
        }

        if (!ensureNativeContext()) {
            return false;
        }

        long occluderGen = SectionOccluderRegistry.INSTANCE.getRebuildGeneration();
        if (state == HiZHysteresisFsm.State.ACTIVE && hasValidMask && !rapidRotationBypass && activeReadSlot >= 0) {
            int rs = activeReadSlot;
            if (camX == slotCamX[rs] && camY == slotCamY[rs] && camZ == slotCamZ[rs]
                    && yawDeg == slotYaw[rs] && pitchDeg == slotPitch[rs]
                    && occluderGen == slotOccluderGen[rs]
                    && capped == slotSectionCount[rs]) {
                staticCameraReuseActive = true;
                BorealiumMetrics.INSTANCE.lastHiZTimeNs.set(0L);
                return false;
            }
        }

        if (SoftwareHiZNative.isBusy(nativeCtx)) {
            return false;
        }

        if (requireFreshSubmissionAfterHandoff) {
            long completed = SoftwareHiZNative.completedGen(nativeCtx);
            if (completed > lastConsumedGen) {
                lastConsumedGen = completed;
            }
            requireFreshSubmissionAfterHandoff = false;
        }

        int writeSlot = (activeReadSlot == 0) ? 1 : 0;
        ByteBuffer occBuf = occBufs[writeSlot];
        ByteBuffer aabbBuf = aabbBufs[writeSlot];
        SectionMap map = slotMaps[writeSlot];
        if (occBuf == null || aabbBuf == null) {
            return false;
        }
        map.clear();

        /* Single-pass direct off-heap staging: populates SectionMap, tight AABBs, and up to
         * 192 nearest occluder sections directly into native ping-pong ByteBuffers with zero
         * intermediate scratch array copies. */
        SectionBoundsRegistry boundsReg = SectionBoundsRegistry.INSTANCE;
        boolean hasRegistryBounds = boundsReg.hasEntries();
        SectionOccluderRegistry occReg = SectionOccluderRegistry.INSTANCE;
        float[] tmpBounds = tmpLocalBounds6;
        int[] boxes3 = tmpBoxes3;
        int flat = 0;
        int occSectionsUsed = 0;
        int occBoxCount = 0;
        int occBytePos = 0;
        int aabbBytePos = 0;

        for (int r = 0; r < regionCount && flat < capped; r++) {
            ChunkRenderList list = lists.get(r);
            int geomCount = list.getSectionsWithGeometryCount();
            if (geomCount == 0) continue;

            RenderRegion region = list.getRegion();
            int regChunkX = region.getChunkX();
            int regChunkY = region.getChunkY();
            int regChunkZ = region.getChunkZ();
            byte[] secBytes = ((ChunkRenderListAccessor) list).borealium$getSectionsWithGeometry();

            for (int j = 0; j < geomCount && flat < capped; j++) {
                int localIdx = secBytes[j] & 0xFF;
                int sx = regChunkX + LocalSectionIndex.unpackX(localIdx);
                int sy = regChunkY + LocalSectionIndex.unpackY(localIdx);
                int sz = regChunkZ + LocalSectionIndex.unpackZ(localIdx);

                long key = SectionOccluderRegistry.packSectionKey(sx, sy, sz);
                map.putNew(key, flat);

                float baseX = (float) ((sx << 4) - camIntX) - camFracX;
                float baseY = (float) ((sy << 4) - camIntY) - camFracY;
                float baseZ = (float) ((sz << 4) - camIntZ) - camFracZ;

                if (hasRegistryBounds
                        && boundsReg.getInto(sx, sy, sz, tmpBounds)
                        && tmpBounds[0] <= tmpBounds[3]
                        && tmpBounds[1] <= tmpBounds[4]
                        && tmpBounds[2] <= tmpBounds[5]) {
                    aabbBuf.putFloat(aabbBytePos,      baseX + tmpBounds[0]);
                    aabbBuf.putFloat(aabbBytePos + 4,  baseY + tmpBounds[1]);
                    aabbBuf.putFloat(aabbBytePos + 8,  baseZ + tmpBounds[2]);
                    aabbBuf.putFloat(aabbBytePos + 12, baseX + tmpBounds[3]);
                    aabbBuf.putFloat(aabbBytePos + 16, baseY + tmpBounds[4]);
                    aabbBuf.putFloat(aabbBytePos + 20, baseZ + tmpBounds[5]);
                } else {
                    aabbBuf.putFloat(aabbBytePos,      baseX);
                    aabbBuf.putFloat(aabbBytePos + 4,  baseY);
                    aabbBuf.putFloat(aabbBytePos + 8,  baseZ);
                    aabbBuf.putFloat(aabbBytePos + 12, baseX + 16.0f);
                    aabbBuf.putFloat(aabbBytePos + 16, baseY + 16.0f);
                    aabbBuf.putFloat(aabbBytePos + 20, baseZ + 16.0f);
                }
                aabbBytePos += 24;

                if (occSectionsUsed < MAX_OCCLUDER_SECTIONS
                        && occBoxCount + SoftwareHiZNative.MAX_BOXES_PER_SECTION <= SoftwareHiZNative.MAX_OCCLUDERS) {
                    int bc = occReg.getBoxes(key, boxes3);
                    if (bc > 0) {
                        occSectionsUsed++;
                        for (int b = 0; b < bc; b++) {
                            int packed = boxes3[b];
                            occBuf.putFloat(occBytePos,      baseX + SoftwareHiZNative.unpackMinX(packed));
                            occBuf.putFloat(occBytePos + 4,  baseY + SoftwareHiZNative.unpackMinY(packed));
                            occBuf.putFloat(occBytePos + 8,  baseZ + SoftwareHiZNative.unpackMinZ(packed));
                            occBuf.putFloat(occBytePos + 12, baseX + SoftwareHiZNative.unpackMaxX(packed));
                            occBuf.putFloat(occBytePos + 16, baseY + SoftwareHiZNative.unpackMaxY(packed));
                            occBuf.putFloat(occBytePos + 20, baseZ + SoftwareHiZNative.unpackMaxZ(packed));
                            occBytePos += 24;
                            occBoxCount++;
                        }
                    }
                }
                flat++;
            }
        }

        if (flat == 0) {
            clearIdleCullingState();
            return false;
        }

        slotCamX[writeSlot] = camX;
        slotCamY[writeSlot] = camY;
        slotCamZ[writeSlot] = camZ;
        slotYaw[writeSlot] = yawDeg;
        slotPitch[writeSlot] = pitchDeg;
        slotOccluderGen[writeSlot] = occluderGen;
        slotSectionCount[writeSlot] = flat;

        viewProj.get(tmpVpArray);
        return SoftwareHiZNative.submitAsync(
                nativeCtx, writeSlot, tmpVpArray, occBoxCount, flat,
                DEFAULT_EXPAND_MARGIN, DEFAULT_DEPTH_BIAS);
    }

    /**
     * Non-blocking visibility mask consumption using the latest submitted camera pose.
     *
     * @return {@code true} if an active, non-bypassed visibility mask is ready for culling
     */
    public static boolean consumeReadyMask() {
        return consumeReadyMask(latestCamX, latestCamY, latestCamZ, latestYawDeg, latestPitchDeg);
    }

    /**
     * Non-blocking visibility mask consumption with explicit current camera pose for the
     * rapid-rotation / teleport zero-pop-in guard.
     *
     * @return {@code true} if an active, non-bypassed visibility mask is ready for culling
     */
    public static boolean consumeReadyMask(
            double camX, double camY, double camZ,
            float yawDeg, float pitchDeg
    ) {
        if (!isEnabled() || requireFreshSubmissionAfterHandoff || !FSM.shouldExecuteWork()) {
            clearIdleCullingState();
            return false;
        }
        if (nativeCtx == 0L) {
            return false;
        }

        long gen = SoftwareHiZNative.completedGen(nativeCtx);
        if (gen > lastConsumedGen) {
            int readySlot = SoftwareHiZNative.completedSlot(nativeCtx);
            int readySections = SoftwareHiZNative.completedSections(nativeCtx);
            int readyCulled = SoftwareHiZNative.completedCulled(nativeCtx);
            long elapsedNs = SoftwareHiZNative.lastElapsedNs(nativeCtx);
            lastConsumedGen = gen;

            if (readySlot >= 0 && readySlot < SoftwareHiZNative.SLOT_COUNT && readySections > 0) {
                activeReadSlot = readySlot;
                activeTestedSections = readySections;
                activeCulledSections = readyCulled;
                hasValidMask = true;
                BorealiumMetrics.INSTANCE.lastHiZTimeNs.set(elapsedNs);
                FSM.onJobResult(readySections, readyCulled);
            }
        }

        if (!FSM.shouldExecuteWork() || !hasValidMask || activeReadSlot < 0) {
            clearIdleCullingState();
            return false;
        }

        /* Evaluate rapid camera rotation / teleport guard against the active mask's pose. */
        int s = activeReadSlot;
        double dx = camX - slotCamX[s];
        double dy = camY - slotCamY[s];
        double dz = camZ - slotCamZ[s];
        double distSq = dx * dx + dy * dy + dz * dz;
        float dYaw = wrapDegreesDiff(yawDeg, slotYaw[s]);
        float dPitch = Math.abs(pitchDeg - slotPitch[s]);

        rapidRotationBypass = (distSq > RAPID_MOVE_DIST_SQ)
                || (dYaw > RAPID_ROT_DEG)
                || (dPitch > RAPID_ROT_DEG);

        return !rapidRotationBypass;
    }

    /**
     * Returns {@code true} when E-core Software Hi-Z owns occlusion culling for
     * {@code DefaultChunkRenderer.prepare()}, delegating to {@link BorealiumCullHooks#selectActiveHiZMode}
     * so ownership cannot drift across call sites.
     */
    public static boolean isActiveForPrepare() {
        return !GpuDrivenTerrainController.isFrameActive()
                && BorealiumCullHooks.selectActiveHiZMode(BorealiumServices.featureBits)
                        == BorealiumCullHooks.ActiveHiZMode.SOFTWARE_ECORE;
    }

    /**
     * Clears all software visibility state, resets the hysteresis FSM, and requires a fresh
     * post-resume submission before any mask can activate again after yielding ownership.
     */
    private static void deactivateForOwnershipHandoff() {
        clearIdleCullingState();
        activeReadSlot = -1;
        FSM.reset();
        staticCameraReuseActive = false;
        hasLatestPose = false;
        requireFreshSubmissionAfterHandoff = true;
        if (nativeCtx != 0L) {
            long completed = SoftwareHiZNative.completedGen(nativeCtx);
            if (completed > lastConsumedGen) {
                lastConsumedGen = completed;
            }
        }
    }

    /**
     * Hook invoked at {@code DefaultChunkRenderer.prepare()} HEAD: consumes any newly ready
     * E-core visibility mask non-blockingly and invalidates ONLY {@link RenderRegion} cached
     * batches whose 256-bit visibility mask actually changed. When another Hi-Z backend (such as
     * GPU-driven terrain) owns occlusion culling, immediately clears any stale software mask and
     * heals all previously culled passes (including {@code TRANSLUCENT}).
     */
    public static int onPrepareChunkRender(ChunkRenderListIterable renderLists, CameraTransform camera) {
        boolean softwareActive = isActiveForPrepare();
        if (!softwareActive) {
            if (hasValidMask || activeReadSlot >= 0 || FSM.state() != HiZHysteresisFsm.State.SLEEP
                    || !requireFreshSubmissionAfterHandoff) {
                deactivateForOwnershipHandoff();
            }
            if (renderLists == null || REGION_DIFF_TRACKER.trackedRegionCount() == 0) {
                return 0;
            }
            return REGION_DIFF_TRACKER.healAllVisibleRegions(renderLists, DefaultTerrainRenderPasses.ALL);
        }

        double camX = (camera != null) ? ((double) camera.intX + (double) camera.fracX) : latestCamX;
        double camY = (camera != null) ? ((double) camera.intY + (double) camera.fracY) : latestCamY;
        double camZ = (camera != null) ? ((double) camera.intZ + (double) camera.fracZ) : latestCamZ;
        if (hasLatestPose) {
            consumeReadyMask(camX, camY, camZ, latestYawDeg, latestPitchDeg);
        } else {
            consumeReadyMask();
        }
        if (renderLists == null) {
            return 0;
        }
        if (!isCullingMaskActive()) {
            lastDiffedGen = -1L;
            lastDiffedBypass = true;
            lastDiffedRenderLists = null;
            if (REGION_DIFF_TRACKER.trackedRegionCount() == 0) {
                return 0;
            }
            return REGION_DIFF_TRACKER.healAllVisibleRegions(renderLists, DefaultTerrainRenderPasses.ALL);
        }
        /* Static-camera ACTIVE O(1) short-circuit: if the visibility generation, bypass flag,
         * and Sodium SortedRenderLists reference are unchanged, zero region masks can differ. */
        if (lastConsumedGen == lastDiffedGen
                && rapidRotationBypass == lastDiffedBypass
                && renderLists == lastDiffedRenderLists) {
            return 0;
        }
        int invalidated = REGION_DIFF_TRACKER.invalidateChangedRegions(
                renderLists,
                DefaultTerrainRenderPasses.ALL,
                SoftwareHiZController::isSectionVisibleNoCount);
        lastDiffedGen = lastConsumedGen;
        lastDiffedBypass = rapidRotationBypass;
        lastDiffedRenderLists = renderLists;
        return invalidated;
    }

    /**
     * O(1) section visibility query without modifying telemetry counters.
     * Conservatively returns {@code true} when asleep, cooling down, uninitialized, bypassed
     * on rapid camera flicks, or for unknown sections.
     */
    public static boolean isSectionVisibleNoCount(int sx, int sy, int sz) {
        if (!isCullingMaskActive()) {
            return true;
        }
        int s = activeReadSlot;
        int idx = slotMaps[s].get(SectionOccluderRegistry.packSectionKey(sx, sy, sz));
        if (idx < 0 || idx >= activeTestedSections) {
            return true;
        }
        return isSlotVisible(s, idx);
    }

    /**
     * O(1) section visibility query that increments {@link BorealiumMetrics#sectionsHiZCulled}
     * on culled sections.
     */
    public static boolean isSectionVisible(int sx, int sy, int sz) {
        boolean vis = isSectionVisibleNoCount(sx, sy, sz);
        if (!vis && (BorealiumServices.featureBits & BorealiumServices.BIT_F3_TELEMETRY) != 0) {
            BorealiumMetrics.INSTANCE.sectionsHiZCulled.incrementAndGet();
        }
        return vis;
    }

    /** Direct slot-index visibility query against the active visibility bitset. */
    public static boolean isSlotVisible(int slotIndex) {
        if (!isCullingMaskActive() || slotIndex < 0 || slotIndex >= activeTestedSections) {
            return true;
        }
        return isSlotVisible(activeReadSlot, slotIndex);
    }

    private static boolean isSlotVisible(int bufSlot, int sectionSlot) {
        ByteBuffer vis = visBufs[bufSlot];
        if (vis == null) {
            return true;
        }
        int word = vis.getInt((sectionSlot >>> 5) << 2);
        return ((word >>> (sectionSlot & 31)) & 1) != 0;
    }

    /** Gracefully shuts down the 2-worker native E-core pool and releases off-heap memory. */
    public static void shutdown() {
        if (nativeCtx != 0L) {
            SoftwareHiZNative.destroyContext(nativeCtx);
            nativeCtx = 0L;
        }
        for (int i = 0; i < SoftwareHiZNative.SLOT_COUNT; i++) {
            occBufs[i] = null;
            aabbBufs[i] = null;
            visBufs[i] = null;
            slotMaps[i].clear();
        }
        resetStateOnly();
    }

    /**
     * Clears per-world occluder/visibility state on world unload without tearing down the
     * persistent E-core worker pool so re-entering a world has zero thread-creation overhead.
     */
    public static void onWorldUnload() {
        SectionOccluderRegistry.INSTANCE.clear();
        if (nativeCtx != 0L) {
            SoftwareHiZNative.waitIdle(nativeCtx, 50);
            lastConsumedGen = SoftwareHiZNative.completedGen(nativeCtx);
        } else {
            lastConsumedGen = 0L;
        }
        for (int i = 0; i < SoftwareHiZNative.SLOT_COUNT; i++) {
            slotMaps[i].clear();
        }
        FSM.reset();
        REGION_DIFF_TRACKER.reset();
        activeReadSlot = -1;
        activeTestedSections = 0;
        activeCulledSections = 0;
        hasValidMask = false;
        rapidRotationBypass = false;
        staticCameraReuseActive = false;
        requireFreshSubmissionAfterHandoff = false;
        lastDiffedGen = -1L;
        lastDiffedBypass = true;
        lastDiffedRenderLists = null;
        hasLatestPose = false;
        BorealiumMetrics.INSTANCE.lastHiZTimeNs.set(0L);
    }

    /**
     * Resets Software Hi-Z FSM, region diff tracker, and cached mask state across benchmark leg
     * transitions without clearing the persistent {@link SectionOccluderRegistry} or worker pool.
     */
    public static void resetForTrackTransition() {
        if (nativeCtx != 0L) {
            SoftwareHiZNative.waitIdle(nativeCtx, 50);
            lastConsumedGen = SoftwareHiZNative.completedGen(nativeCtx);
        } else {
            lastConsumedGen = 0L;
        }
        for (int i = 0; i < SoftwareHiZNative.SLOT_COUNT; i++) {
            slotMaps[i].clear();
        }
        FSM.reset();
        REGION_DIFF_TRACKER.reset();
        activeReadSlot = -1;
        activeTestedSections = 0;
        activeCulledSections = 0;
        hasValidMask = false;
        rapidRotationBypass = false;
        staticCameraReuseActive = false;
        requireFreshSubmissionAfterHandoff = false;
        lastDiffedGen = -1L;
        lastDiffedBypass = true;
        lastDiffedRenderLists = null;
        BorealiumMetrics.INSTANCE.lastHiZTimeNs.set(0L);
    }

    /** Resets FSM, diff tracker, and mask state (keeps native worker pool alive for fast tests). */
    public static void resetForTesting() {
        if (nativeCtx != 0L) {
            SoftwareHiZNative.waitIdle(nativeCtx, 500);
            lastConsumedGen = SoftwareHiZNative.completedGen(nativeCtx);
        } else {
            lastConsumedGen = 0L;
        }
        for (int i = 0; i < SoftwareHiZNative.SLOT_COUNT; i++) {
            slotMaps[i].clear();
        }
        resetStateOnly();
    }

    /** Deterministic synchronous submit helper for unit tests. */
    public static boolean submitSyncForTest(
            Matrix4f viewProj,
            double camX, double camY, double camZ,
            float yawDeg, float pitchDeg,
            float frameTimeMs,
            int sectionCount,
            int[] sectionCoords3,
            float[] tightAabbs6
    ) {
        return submitJobInternal(
                viewProj, camX, camY, camZ, yawDeg, pitchDeg, frameTimeMs,
                sectionCount, sectionCoords3, tightAabbs6,
                DEFAULT_EXPAND_MARGIN, DEFAULT_DEPTH_BIAS, true, false);
    }

    private static void clearIdleCullingState() {
        hasValidMask = false;
        rapidRotationBypass = true;
        activeTestedSections = 0;
        activeCulledSections = 0;
        lastDiffedGen = -1L;
        lastDiffedBypass = true;
        lastDiffedRenderLists = null;
        BorealiumMetrics.INSTANCE.lastHiZTimeNs.set(0L);
    }

    private static void resetStateOnly() {
        enabled = true;
        initFailed = false;
        FSM.reset();
        REGION_DIFF_TRACKER.reset();
        activeReadSlot = -1;
        activeTestedSections = 0;
        activeCulledSections = 0;
        hasValidMask = false;
        rapidRotationBypass = false;
        staticCameraReuseActive = false;
        requireFreshSubmissionAfterHandoff = false;
        lastDiffedGen = -1L;
        lastDiffedBypass = true;
        lastDiffedRenderLists = null;
        hasLatestPose = false;
        BorealiumMetrics.INSTANCE.lastHiZTimeNs.set(0L);
    }

    private static boolean submitJobInternal(
            Matrix4f viewProj,
            double camX, double camY, double camZ,
            float yawDeg, float pitchDeg,
            float frameTimeMs,
            int sectionCount,
            int[] sectionCoords3,
            float[] tightAabbs6,
            float expandMargin,
            float depthBias,
            boolean syncForTest,
            boolean fsmAlreadyUpdated
    ) {
        staticCameraReuseActive = false;
        latestCamX = camX;
        latestCamY = camY;
        latestCamZ = camZ;
        latestYawDeg = yawDeg;
        latestPitchDeg = pitchDeg;
        hasLatestPose = true;

        if (!isEnabled() || viewProj == null || sectionCount <= 0
                || sectionCoords3 == null || tightAabbs6 == null) {
            if (!fsmAlreadyUpdated && sectionCount <= 0) {
                FSM.onFrameStart(0, frameTimeMs);
            }
            clearIdleCullingState();
            return false;
        }

        int count = Math.min(sectionCount, SoftwareHiZNative.MAX_SECTIONS);
        if (sectionCoords3.length < count * 3 || tightAabbs6.length < count * 6) {
            return false;
        }

        /* 1. Update 4-state adaptive hysteresis FSM. */
        HiZHysteresisFsm.State state = fsmAlreadyUpdated
                ? FSM.state()
                : FSM.onFrameStart(count, frameTimeMs);
        if (!FSM.shouldExecuteWork()) {
            clearIdleCullingState();
            return false;
        }

        if (!ensureNativeContext()) {
            return false;
        }

        long occluderGen = SectionOccluderRegistry.INSTANCE.getRebuildGeneration();

        /* 2. Static-camera zero-cost bitset reuse in ACTIVE state (0.0 us E-core, 0.0 us GPU). */
        if (state == HiZHysteresisFsm.State.ACTIVE && hasValidMask && !rapidRotationBypass && activeReadSlot >= 0) {
            int rs = activeReadSlot;
            if (camX == slotCamX[rs] && camY == slotCamY[rs] && camZ == slotCamZ[rs]
                    && yawDeg == slotYaw[rs] && pitchDeg == slotPitch[rs]
                    && occluderGen == slotOccluderGen[rs]
                    && count == slotSectionCount[rs]) {
                staticCameraReuseActive = true;
                BorealiumMetrics.INSTANCE.lastHiZTimeNs.set(0L);
                return false;
            }
        }

        /* 3. Never stall if workers are still running a prior frame's job. */
        if (SoftwareHiZNative.isBusy(nativeCtx)) {
            return false;
        }

        if (requireFreshSubmissionAfterHandoff) {
            // Workers are idle, so any pre-handoff job has finished; advance lastConsumedGen
            // past it so only this freshly submitted job (or later) can activate a culling mask.
            long completed = SoftwareHiZNative.completedGen(nativeCtx);
            if (completed > lastConsumedGen) {
                lastConsumedGen = completed;
            }
            requireFreshSubmissionAfterHandoff = false;
        }

        /* 4. Acquire ping-pong write slot opposite activeReadSlot (zero race with readers). */
        int writeSlot = (activeReadSlot == 0) ? 1 : 0;
        ByteBuffer occBuf = occBufs[writeSlot];
        ByteBuffer aabbBuf = aabbBufs[writeSlot];
        SectionMap map = slotMaps[writeSlot];
        if (occBuf == null || aabbBuf == null) {
            return false;
        }
        map.clear();

        /* 5. Direct-buffer stage: <= 192 nearest occluder sections + N tight AABBs (zero JNI array copy). */
        SectionOccluderRegistry occReg = SectionOccluderRegistry.INSTANCE;
        int occSectionsUsed = 0;
        int occBoxCount = 0;
        int occBytePos = 0;
        int aabbBytePos = 0;

        for (int i = 0; i < count; i++) {
            int cBase = i * 3;
            int sx = sectionCoords3[cBase];
            int sy = sectionCoords3[cBase + 1];
            int sz = sectionCoords3[cBase + 2];
            long key = SectionOccluderRegistry.packSectionKey(sx, sy, sz);
            map.putNew(key, i);

            int aBase = i * 6;
            aabbBuf.putFloat(aabbBytePos,      tightAabbs6[aBase]);
            aabbBuf.putFloat(aabbBytePos + 4,  tightAabbs6[aBase + 1]);
            aabbBuf.putFloat(aabbBytePos + 8,  tightAabbs6[aBase + 2]);
            aabbBuf.putFloat(aabbBytePos + 12, tightAabbs6[aBase + 3]);
            aabbBuf.putFloat(aabbBytePos + 16, tightAabbs6[aBase + 4]);
            aabbBuf.putFloat(aabbBytePos + 20, tightAabbs6[aBase + 5]);
            aabbBytePos += 24;

            if (occSectionsUsed < MAX_OCCLUDER_SECTIONS
                    && occBoxCount + SoftwareHiZNative.MAX_BOXES_PER_SECTION <= SoftwareHiZNative.MAX_OCCLUDERS) {
                int bc = occReg.getBoxes(key, tmpBoxes3);
                if (bc > 0) {
                    occSectionsUsed++;
                    double wx0 = (double) (sx << 4) - camX;
                    double wy0 = (double) (sy << 4) - camY;
                    double wz0 = (double) (sz << 4) - camZ;
                    for (int b = 0; b < bc; b++) {
                        int packed = tmpBoxes3[b];
                        occBuf.putFloat(occBytePos,      (float) (wx0 + SoftwareHiZNative.unpackMinX(packed)));
                        occBuf.putFloat(occBytePos + 4,  (float) (wy0 + SoftwareHiZNative.unpackMinY(packed)));
                        occBuf.putFloat(occBytePos + 8,  (float) (wz0 + SoftwareHiZNative.unpackMinZ(packed)));
                        occBuf.putFloat(occBytePos + 12, (float) (wx0 + SoftwareHiZNative.unpackMaxX(packed)));
                        occBuf.putFloat(occBytePos + 16, (float) (wy0 + SoftwareHiZNative.unpackMaxY(packed)));
                        occBuf.putFloat(occBytePos + 20, (float) (wz0 + SoftwareHiZNative.unpackMaxZ(packed)));
                        occBytePos += 24;
                        occBoxCount++;
                    }
                }
            }
        }

        slotCamX[writeSlot] = camX;
        slotCamY[writeSlot] = camY;
        slotCamZ[writeSlot] = camZ;
        slotYaw[writeSlot] = yawDeg;
        slotPitch[writeSlot] = pitchDeg;
        slotOccluderGen[writeSlot] = occluderGen;
        slotSectionCount[writeSlot] = count;

        viewProj.get(tmpVpArray);
        if (syncForTest) {
            SoftwareHiZNative.runSync(
                    nativeCtx, writeSlot, tmpVpArray, occBoxCount, count, expandMargin, depthBias);
            return true;
        }
        return SoftwareHiZNative.submitAsync(
                nativeCtx, writeSlot, tmpVpArray, occBoxCount, count, expandMargin, depthBias);
    }

    private static boolean ensureNativeContext() {
        if (nativeCtx != 0L) {
            return true;
        }
        if (initFailed || !SoftwareHiZNative.isNativeAvailable()) {
            initFailed = true;
            return false;
        }
        long ctx = SoftwareHiZNative.createContext();
        if (ctx == 0L) {
            initFailed = true;
            return false;
        }
        for (int s = 0; s < SoftwareHiZNative.SLOT_COUNT; s++) {
            occBufs[s] = SoftwareHiZNative.getOccluderBuffer(ctx, s);
            aabbBufs[s] = SoftwareHiZNative.getAabbBuffer(ctx, s);
            visBufs[s] = SoftwareHiZNative.getVisBuffer(ctx, s);
            if (occBufs[s] == null || aabbBufs[s] == null || visBufs[s] == null) {
                SoftwareHiZNative.destroyContext(ctx);
                initFailed = true;
                return false;
            }
        }
        nativeCtx = ctx;
        lastConsumedGen = SoftwareHiZNative.completedGen(ctx);
        return true;
    }

    private static float wrapDegreesDiff(float a, float b) {
        float d = (a - b) % 360.0f;
        if (d > 180.0f) d -= 360.0f;
        if (d < -180.0f) d += 360.0f;
        return Math.abs(d);
    }

    /**
     * Open-addressed section-key -> slot map with O(usedCount) dirty-slot clearing.
     */
    private static final class SectionMap {
        final long[] keys = new long[MAP_CAPACITY];
        final int[] vals = new int[MAP_CAPACITY];
        final int[] usedIndices = new int[SoftwareHiZNative.MAX_SECTIONS];
        int usedCount = 0;

        SectionMap() {
            Arrays.fill(keys, EMPTY_KEY);
        }

        int get(long key) {
            if (usedCount == 0) return -1;
            long safe = (key == EMPTY_KEY) ? 0L : key;
            int idx = ((int) (safe ^ (safe >>> 32))) & MAP_MASK;
            while (true) {
                long k = keys[idx];
                if (k == safe) return vals[idx];
                if (k == EMPTY_KEY) return -1;
                idx = (idx + 1) & MAP_MASK;
            }
        }

        void putNew(long key, int val) {
            long safe = (key == EMPTY_KEY) ? 0L : key;
            int idx = ((int) (safe ^ (safe >>> 32))) & MAP_MASK;
            while (keys[idx] != EMPTY_KEY) {
                if (keys[idx] == safe) {
                    vals[idx] = val;
                    return;
                }
                idx = (idx + 1) & MAP_MASK;
            }
            keys[idx] = safe;
            vals[idx] = val;
            usedIndices[usedCount++] = idx;
        }

        void clear() {
            int n = usedCount;
            if (n == 0) return;
            for (int i = 0; i < n; i++) {
                keys[usedIndices[i]] = EMPTY_KEY;
            }
            usedCount = 0;
        }
    }
}
