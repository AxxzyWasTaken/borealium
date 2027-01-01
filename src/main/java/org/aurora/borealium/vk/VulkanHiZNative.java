package org.aurora.borealium.vk;

import org.aurora.borealium.api.BorealiumNative;

/**
 * JNI bindings to native Vulkan Hi-Z pyramid generator, subgroup-ballot culler,
 * and deterministic CPU reference evaluator in libborealium_native.so.
 */
public final class VulkanHiZNative {
    private VulkanHiZNative() {}

    public static boolean isNativeReady() {
        return BorealiumNative.ensureLoaded();
    }

    public static native long nativeCreate(
        long vkInstance,
        long vkPhysicalDevice,
        long vkDevice,
        long pfnGetInstanceProcAddr,
        long pfnGetDeviceProcAddr);

    public static native void nativeDestroy(long ctxPtr);

    /**
     * Non-blocking fence poll. Returns -1L if no slot completed since last poll,
     * otherwise packs ((long) slotIndex << 32) | (sectionCount & 0xFFFFFFFFL).
     */
    public static native long nativePollReady(long ctxPtr);

    /** Returns an idle ring slot index (0..2), or -1 if all slots are still in-flight. */
    public static native int nativeAcquireWriteSlot(long ctxPtr);

    public static native boolean nativeUploadAabbs(long ctxPtr, int slot, float[] aabbs6, int sectionCount);

    public static native boolean nativeReadVisibility(long ctxPtr, int slot, int[] outWords, int wordCount);

    public static native boolean nativeRecordCompute(
        long ctxPtr,
        long vkCmdBuf,
        long vkDepthImage,
        int depthVkFormat,
        int width,
        int height,
        boolean reverseZ,
        int slot,
        float[] viewProj16,
        float camX,
        float camY,
        float camZ,
        float expandMargin,
        float depthBias,
        int sectionCount);

    public static native boolean nativeSignalSlotFence(long ctxPtr, long vkQueue, int slot);

    public static native void nativeDownsampleCpu(
        float[] src, int srcW, int srcH,
        float[] dst, int dstW, int dstH,
        boolean reverseZ);

    public static native void nativeEvalCpu(
        float[] depthMip0, int width, int height,
        float[] viewProj16, float[] camPos3,
        float expandMargin, float depthBias, boolean reverseZ,
        float[] aabbs6, int sectionCount,
        int[] outVisWords);
}
