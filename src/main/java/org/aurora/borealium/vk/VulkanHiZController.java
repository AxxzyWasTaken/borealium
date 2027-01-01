package org.aurora.borealium.vk;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.mixin.t6.FrontendGpuDeviceAccessor;
import org.aurora.borealium.mixin.t6.VulkanCommandEncoderAccessor;
import org.aurora.borealium.telemetry.BorealiumTelemetryGate;
import org.aurora.borealium.vk2.VulkanCoreDispatch;
import org.joml.Matrix4f;
import org.lwjgl.vulkan.VK;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDevice;

import java.util.Arrays;

/**
 * Track 6 controller for RenderPearl Vulkan compute Hi-Z pyramid & section occlusion culling.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Completely silent no-op on OpenGL or if any RenderPearl/Vulkan handle is unavailable.</li>
 *   <li>Zero GPU stalls: polls per-slot VkFence via vkGetFenceStatus, never calls vkDeviceWaitIdle.</li>
 *   <li>Zero pop-in: conservatively returns {@code true} on uninitialized frames, fast camera snaps,
 *       teleports, camera-inside-AABB, or near-plane straddling.</li>
 *   <li>Near-zero idle overhead: tracks dirty hash slots (clearing only O(registered) entries)
 *       and swaps ring maps by reference (zero multi-MiB {@code Arrays.fill} / {@code arraycopy}).</li>
 * </ul>
 */
public final class VulkanHiZController {
    public static final int MAX_SECTIONS = 65536;
    public static final int RING_SIZE = 3;
    public static final int VIS_WORDS = MAX_SECTIONS / 32;

    private static final float DEFAULT_EXPAND_MARGIN = 0.25f;
    private static final float DEFAULT_DEPTH_BIAS = 1e-4f;
    private static final double FAST_SNAP_DIST_SQ = 64.0;     /* 8 blocks/frame teleport guard */
    private static final float FAST_SNAP_ANGLE_DEG = 22.0f;   /* Fast camera spin guard */

    private static final int MAP_CAPACITY = 131072;           /* Power of 2, > 2 * MAX_SECTIONS */
    private static final int MAP_MASK = MAP_CAPACITY - 1;
    private static final long EMPTY_KEY = Long.MIN_VALUE;

    /* VK_FORMAT_* constants matching VulkanConst.toVk */
    private static final int VK_FORMAT_D16_UNORM = 124;
    private static final int VK_FORMAT_D32_SFLOAT = 126;
    private static final int VK_FORMAT_D24_UNORM_S8_UINT = 129;
    private static final int VK_FORMAT_D32_SFLOAT_S8_UINT = 130;

    private static long nativeCtx = 0L;
    private static VulkanDevice activeDevice = null;
    private static GpuDevice cachedGpuDevice = null;
    private static VulkanDevice cachedVkDevice = null;
    private static boolean initFailed = false;

    /* Pending fence signaling between LevelRenderer.render() and VulkanCommandEncoder.submit() */
    private static int pendingFenceSlot = -1;
    private static int lastSubmittedSlot = -1;
    private static boolean hasInFlightWork = false;

    /* Completed visibility bitset from the newest signaled ring slot */
    private static final int[] visWords = new int[VIS_WORDS];
    private static int testedSectionCount = 0;
    private static boolean hasValidBitset = false;
    private static boolean fastSnapBypass = true;

    /* Camera snapshots per ring slot to detect fast snaps / teleports */
    private static final double[] slotCamX = new double[RING_SIZE];
    private static final double[] slotCamY = new double[RING_SIZE];
    private static final double[] slotCamZ = new double[RING_SIZE];
    private static final float[] slotYaw = new float[RING_SIZE];
    private static final float[] slotPitch = new float[RING_SIZE];

    /* O(1)-swappable section coordinate -> slot maps per ring slot, active bitset, and current frame */
    private static final SectionMap[] slotMaps = new SectionMap[RING_SIZE];
    private static SectionMap activeMap = new SectionMap();
    private static SectionMap frameMap = new SectionMap();

    /* Current frame registration buffer */
    private static final int[] frameCoords = new int[MAX_SECTIONS * 3];
    private static final float[] frameRelAabbs = new float[MAX_SECTIONS * 6];
    private static int frameSectionCount = 0;

    private static final Matrix4f tmpViewProj = new Matrix4f();
    private static final float[] tmpVpArray = new float[16];

    static {
        for (int i = 0; i < RING_SIZE; i++) {
            slotMaps[i] = new SectionMap();
        }
    }

    private VulkanHiZController() {}

    public static boolean isActive() {
        if (!BorealiumServices.areLegacyVulkanHiZMixinsApplied()
                || initFailed
                || !BorealiumServices.isActive()
                || !BorealiumServices.config().vulkanHiZCulling()) {
            return false;
        }
        VulkanDevice vkDev = resolveVulkanDevice();
        return vkDev != null && VulkanCoreDispatch.hasDynamicRendering(vkDev.vkDevice());
    }

    /**
     * Returns {@code true} iff legacy GPU Hi-Z compute has registered sections or in-flight work
     * requiring a pre-compute depth barrier flush at the tail of {@code LevelRenderer.render()}.
     */
    public static boolean hasPendingWork() {
        return (frameSectionCount > 0 || hasInFlightWork) && isActive();
    }

    /**
     * Packs chunk section coordinates (sx, sy, sz) into a collision-free 64-bit key
     * (22 bits X, 22 bits Z, 20 bits Y) avoiding Long.MIN_VALUE sentinel.
     */
    public static long packSectionKey(int sx, int sy, int sz) {
        long k = (((long) (sx & 0x3FFFFF)) << 42)
               | (((long) (sz & 0x3FFFFF)) << 20)
               | ((long) (sy & 0xFFFFF));
        return k == EMPTY_KEY ? 0L : k;
    }

    /**
     * Registers a chunk section for the upcoming frame's Hi-Z compute test.
     * Returns its assigned slot index [0..65535], or -1 if capacity reached.
     */
    public static int registerSection(int sx, int sy, int sz) {
        if (frameSectionCount >= MAX_SECTIONS) {
            return -1;
        }
        long key = packSectionKey(sx, sy, sz);
        int existing = frameMap.get(key);
        if (existing >= 0) {
            return existing;
        }
        int slot = frameSectionCount++;
        frameMap.putNew(key, slot);
        int base = slot * 3;
        frameCoords[base] = sx;
        frameCoords[base + 1] = sy;
        frameCoords[base + 2] = sz;
        return slot;
    }

    /**
     * Direct slot visibility query for external callers and tests.
     * Conservatively returns {@code true} on uninitialized frames, out-of-range slots,
     * or fast camera snaps/teleports.
     */
    public static boolean isSectionVisible(int slotIndex) {
        if (!hasValidBitset || fastSnapBypass || slotIndex < 0 || slotIndex >= testedSectionCount) {
            return true;
        }
        if (!BorealiumServices.isActive() || !BorealiumServices.config().vulkanHiZCulling()) {
            return true;
        }
        int word = visWords[slotIndex >>> 5];
        return ((word >>> (slotIndex & 31)) & 1) != 0;
    }

    /**
     * Section-coordinate visibility query without modifying metrics counters,
     * used when Track 5's {@code SectionVisibilityOracle} accounts for Hi-Z culls.
     */
    public static boolean isSectionVisibleNoCount(int sx, int sy, int sz) {
        if (!hasValidBitset || fastSnapBypass) {
            return true;
        }
        if (!BorealiumServices.isActive() || !BorealiumServices.config().vulkanHiZCulling()) {
            return true;
        }
        int slot = activeMap.get(packSectionKey(sx, sy, sz));
        if (slot < 0) {
            return true;
        }
        return isSectionVisible(slot);
    }

    /**
     * Section-coordinate visibility query used by Sodium terrain rendering.
     * Conservatively returns {@code true} for newly-added sections not yet tested.
     */
    public static boolean isSectionVisible(int sx, int sy, int sz) {
        boolean vis = isSectionVisibleNoCount(sx, sy, sz);
        if (!vis) {
            BorealiumTelemetryGate.addSectionsHiZCulled(1);
        }
        return vis;
    }

    /**
     * Called at the end of LevelRenderer.render() when the main scene depth buffer is complete
     * and no RenderPass is active. Polls completed ring results, updates camera snap guard,
     * and records the Hi-Z downsample + subgroup-ballot cull compute passes.
     */
    public static void onEndWorldRender(CameraRenderState cameraState) {
        if (!BorealiumServices.isActive() || !BorealiumServices.config().vulkanHiZCulling()) {
            if (!fastSnapBypass) {
                fastSnapBypass = true;
            }
            if (frameSectionCount != 0) {
                resetFrameRegistration();
            }
            return;
        }
        if (cameraState == null || !cameraState.initialized) {
            fastSnapBypass = true;
            if (frameSectionCount != 0) {
                resetFrameRegistration();
            }
            return;
        }

        /* Fast idle path: nothing registered this frame and nothing in flight on the GPU. */
        int count = frameSectionCount;
        if (count == 0 && !hasInFlightWork) {
            BorealiumTelemetryGate.setHiZTimeNs(0L);
            return;
        }

        VulkanDevice vkDev = resolveVulkanDevice();
        if (vkDev == null) {
            if (count != 0) {
                resetFrameRegistration();
            }
            return;
        }

        if (!ensureNativeContext(vkDev)) {
            if (count != 0) {
                resetFrameRegistration();
            }
            return;
        }

        long t0 = BorealiumTelemetryGate.nanoTimeIfActive();

        /* 1. Non-blocking poll for completed ring slot visibility bitset. */
        if (hasInFlightWork) {
            long pollPacked = VulkanHiZNative.nativePollReady(nativeCtx);
            if (pollPacked >= 0L) {
                int readySlot = (int) (pollPacked >>> 32);
                int readyCount = (int) (pollPacked & 0xFFFFFFFFL);
                if (readySlot == lastSubmittedSlot) {
                    hasInFlightWork = false;
                }
                if (readySlot >= 0 && readySlot < RING_SIZE && readyCount > 0 && readyCount <= MAX_SECTIONS) {
                    int wc = (readyCount + 31) >>> 5;
                    if (VulkanHiZNative.nativeReadVisibility(nativeCtx, readySlot, visWords, wc)) {
                        SectionMap prevActive = activeMap;
                        activeMap = slotMaps[readySlot];
                        slotMaps[readySlot] = prevActive;
                        testedSectionCount = readyCount;
                        hasValidBitset = true;

                        double dx = cameraState.pos.x - slotCamX[readySlot];
                        double dy = cameraState.pos.y - slotCamY[readySlot];
                        double dz = cameraState.pos.z - slotCamZ[readySlot];
                        double distSq = dx * dx + dy * dy + dz * dz;
                        float dYaw = wrapDegreesDiff(cameraState.yRot, slotYaw[readySlot]);
                        float dPitch = Math.abs(cameraState.xRot - slotPitch[readySlot]);

                        fastSnapBypass = (distSq > FAST_SNAP_DIST_SQ)
                            || (dYaw > FAST_SNAP_ANGLE_DEG)
                            || (dPitch > FAST_SNAP_ANGLE_DEG);
                    }
                }
            }
        }

        /* Never dispatch 11 depth downsample compute passes when 0 sections need testing. */
        if (count == 0) {
            BorealiumTelemetryGate.recordHiZTimeFrom(t0);
            return;
        }

        /* 2. Acquire depth texture from Minecraft's mainRenderTarget. */
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.gameRenderer == null) {
            resetFrameRegistration();
            return;
        }
        RenderTarget target = mc.gameRenderer.mainRenderTarget();
        if (target == null || !target.hasDepth()) {
            resetFrameRegistration();
            return;
        }
        GpuTexture depthTex = target.getDepthTexture();
        if (!(depthTex instanceof VulkanGpuTexture vkDepthTex) || vkDepthTex.isClosed()) {
            resetFrameRegistration();
            return;
        }

        int vkDepthFmt = toVkDepthFormat(vkDepthTex.getFormat());
        if (vkDepthFmt == 0) {
            resetFrameRegistration();
            return;
        }

        int width = vkDepthTex.getWidth(0);
        int height = vkDepthTex.getHeight(0);
        if (width <= 0 || height <= 0) {
            resetFrameRegistration();
            return;
        }

        /* 3. Verify VulkanCommandEncoder is outside a RenderPass before recording compute. */
        VulkanCommandEncoder encoder = vkDev.createCommandEncoder();
        VulkanCommandEncoderAccessor encAcc = (VulkanCommandEncoderAccessor) (Object) encoder;
        if (encAcc.borealium$getCurrentRenderPass() != null) {
            resetFrameRegistration();
            return;
        }
        VkCommandBuffer cmdBuf = encAcc.borealium$commandBuffer();
        if (cmdBuf == null || cmdBuf.address() == 0L) {
            resetFrameRegistration();
            return;
        }

        /* 4. Acquire a non-in-flight UMA ring slot. */
        int writeSlot = VulkanHiZNative.nativeAcquireWriteSlot(nativeCtx);
        if (writeSlot < 0 || writeSlot >= RING_SIZE) {
            resetFrameRegistration();
            return;
        }

        /* 5. Build camera-relative AABBs for precision at large world coordinates. */
        double camX = cameraState.pos.x;
        double camY = cameraState.pos.y;
        double camZ = cameraState.pos.z;
        for (int i = 0; i < count; i++) {
            int cBase = i * 3;
            double wx0 = (double) (frameCoords[cBase] << 4);
            double wy0 = (double) (frameCoords[cBase + 1] << 4);
            double wz0 = (double) (frameCoords[cBase + 2] << 4);
            int aBase = i * 6;
            frameRelAabbs[aBase]     = (float) (wx0 - camX);
            frameRelAabbs[aBase + 1] = (float) (wy0 - camY);
            frameRelAabbs[aBase + 2] = (float) (wz0 - camZ);
            frameRelAabbs[aBase + 3] = (float) (wx0 + 16.0 - camX);
            frameRelAabbs[aBase + 4] = (float) (wy0 + 16.0 - camY);
            frameRelAabbs[aBase + 5] = (float) (wz0 + 16.0 - camZ);
        }
        if (!VulkanHiZNative.nativeUploadAabbs(nativeCtx, writeSlot, frameRelAabbs, count)) {
            resetFrameRegistration();
            return;
        }

        /* 6. Compute camera-relative ViewProj matrix and detect reverse-Z. */
        tmpViewProj.set(cameraState.projectionMatrix).mul(cameraState.viewRotationMatrix);
        tmpViewProj.get(tmpVpArray);
        boolean reverseZ = cameraState.projectionMatrix.m22() > 0.0f
            || cameraState.projectionMatrix.m32() > 0.0f;

        boolean recorded = VulkanHiZNative.nativeRecordCompute(
            nativeCtx,
            cmdBuf.address(),
            vkDepthTex.vkImage(),
            vkDepthFmt,
            width,
            height,
            reverseZ,
            writeSlot,
            tmpVpArray,
            0.0f, 0.0f, 0.0f,
            DEFAULT_EXPAND_MARGIN,
            DEFAULT_DEPTH_BIAS,
            count);

        if (recorded) {
            SectionMap recycled = slotMaps[writeSlot];
            slotMaps[writeSlot] = frameMap;
            frameMap = recycled;
            slotCamX[writeSlot] = camX;
            slotCamY[writeSlot] = camY;
            slotCamZ[writeSlot] = camZ;
            slotYaw[writeSlot] = cameraState.yRot;
            slotPitch[writeSlot] = cameraState.xRot;
            pendingFenceSlot = writeSlot;
        }

        resetFrameRegistration();
        BorealiumTelemetryGate.recordHiZTimeFrom(t0);
    }

    /**
     * Called right after VulkanCommandEncoder.submit() flushes to graphicsQueue.
     * Signals the pending ring slot fence on the same queue (zero GPU stall).
     */
    public static void onQueueSubmitted(VulkanCommandEncoder encoder) {
        if (pendingFenceSlot < 0 || nativeCtx == 0L || activeDevice == null) {
            return;
        }
        int slot = pendingFenceSlot;
        pendingFenceSlot = -1;
        if (encoder != activeDevice.createCommandEncoder()) {
            return;
        }
        long queueHandle = activeDevice.graphicsQueue().vkQueue().address();
        if (VulkanHiZNative.nativeSignalSlotFence(nativeCtx, queueHandle, slot)) {
            lastSubmittedSlot = slot;
            hasInFlightWork = true;
        }
    }

    /**
     * Gracefully tears down all native Vulkan Hi-Z resources before VkDevice destruction.
     */
    public static void onDeviceClose(VulkanDevice device) {
        if (device == activeDevice || device == cachedVkDevice) {
            shutdown();
        }
    }

    public static void shutdown() {
        if (nativeCtx != 0L) {
            VulkanHiZNative.nativeDestroy(nativeCtx);
            nativeCtx = 0L;
        }
        activeDevice = null;
        cachedGpuDevice = null;
        cachedVkDevice = null;
        initFailed = false;
        pendingFenceSlot = -1;
        lastSubmittedSlot = -1;
        hasInFlightWork = false;
        hasValidBitset = false;
        testedSectionCount = 0;
        fastSnapBypass = true;
        activeMap.clear();
        for (int i = 0; i < RING_SIZE; i++) {
            slotMaps[i].clear();
        }
        resetFrameRegistration();
    }

    private static VulkanDevice resolveVulkanDevice() {
        try {
            GpuDevice dev = RenderSystem.tryGetDevice();
            if (dev == null) {
                return null;
            }
            if (dev == cachedGpuDevice) {
                return cachedVkDevice;
            }
            VulkanDevice resolved = null;
            if (dev instanceof FrontendGpuDeviceAccessor acc) {
                GpuDeviceBackend backend = acc.borealium$getBackend();
                if (backend instanceof VulkanDevice vkDev) {
                    resolved = vkDev;
                }
            }
            cachedGpuDevice = dev;
            cachedVkDevice = resolved;
            return resolved;
        } catch (Throwable ignored) {
            /* Headless / OpenGL / early boot safety */
        }
        return null;
    }

    private static boolean ensureNativeContext(VulkanDevice vkDev) {
        if (nativeCtx != 0L && activeDevice == vkDev) {
            return true;
        }
        if (nativeCtx != 0L && activeDevice != vkDev) {
            shutdown();
        }
        if (initFailed || !VulkanHiZNative.isNativeReady()) {
            initFailed = true;
            return false;
        }
        try {
            VkDevice ldev = vkDev.vkDevice();
            VkPhysicalDevice pdev = ldev.getPhysicalDevice();
            long instHandle = vkDev.instance().vkInstance().address();
            long pfnGetInst = VK.getFunctionProvider().getFunctionAddress("vkGetInstanceProcAddr");
            long pfnGetDev = ldev.getCapabilities().vkGetDeviceProcAddr;

            long ctx = VulkanHiZNative.nativeCreate(
                instHandle, pdev.address(), ldev.address(), pfnGetInst, pfnGetDev);
            if (ctx == 0L) {
                initFailed = true;
                return false;
            }
            nativeCtx = ctx;
            activeDevice = vkDev;
            return true;
        } catch (Throwable t) {
            initFailed = true;
            return false;
        }
    }

    static void resetFrameRegistration() {
        frameSectionCount = 0;
        frameMap.clear();
    }

    private static float wrapDegreesDiff(float a, float b) {
        float d = (a - b) % 360.0f;
        if (d > 180.0f) d -= 360.0f;
        if (d < -180.0f) d += 360.0f;
        return Math.abs(d);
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

    /** Test-only helper to inject a synthetic visibility bitset for unit testing controller guards. */
    static void setTestVisibilityState(int[] words, int count, boolean valid, boolean snapBypass) {
        Arrays.fill(visWords, 0);
        if (words != null) {
            System.arraycopy(words, 0, visWords, 0, Math.min(words.length, visWords.length));
        }
        testedSectionCount = count;
        hasValidBitset = valid;
        fastSnapBypass = snapBypass;
    }

    /**
     * Open-addressed section-coordinate map with O(usedCount) dirty-slot clearing so idle frames
     * touch zero bytes instead of memsetting 1 MiB per frame.
     */
    private static final class SectionMap {
        final long[] keys = new long[MAP_CAPACITY];
        final int[] vals = new int[MAP_CAPACITY];
        final int[] usedIndices = new int[MAX_SECTIONS];
        int usedCount = 0;

        SectionMap() {
            Arrays.fill(keys, EMPTY_KEY);
        }

        int get(long key) {
            if (usedCount == 0) {
                return -1;
            }
            int idx = ((int) (key ^ (key >>> 32))) & MAP_MASK;
            while (true) {
                long k = keys[idx];
                if (k == key) {
                    return vals[idx];
                }
                if (k == EMPTY_KEY) {
                    return -1;
                }
                idx = (idx + 1) & MAP_MASK;
            }
        }

        void putNew(long key, int val) {
            int idx = ((int) (key ^ (key >>> 32))) & MAP_MASK;
            while (keys[idx] != EMPTY_KEY) {
                idx = (idx + 1) & MAP_MASK;
            }
            keys[idx] = key;
            vals[idx] = val;
            usedIndices[usedCount++] = idx;
        }

        void clear() {
            int n = usedCount;
            if (n == 0) {
                return;
            }
            for (int i = 0; i < n; i++) {
                keys[usedIndices[i]] = EMPTY_KEY;
            }
            usedCount = 0;
        }
    }
}
