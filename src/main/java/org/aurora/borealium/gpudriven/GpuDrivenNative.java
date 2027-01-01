package org.aurora.borealium.gpudriven;

import org.aurora.borealium.api.BorealiumNative;

/**
 * JNI bridge to {@code native/src/vk_gpu_driven.c} driving the zero-CPU-readback two-phase
 * Vulkan compute terrain culler, incremental section metadata SSBO patches, compact per-bucket
 * indirect + count ring buffers, and mid-frame opaque-only Hi-Z pyramid builder.
 */
public final class GpuDrivenNative {
    private GpuDrivenNative() {}

    public static boolean isNativeReady() {
        return BorealiumNative.ensureLoaded();
    }

    public static native long nativeCreate(
            long vkInstance,
            long vkPhysicalDevice,
            long vkDevice,
            long pfnGetInstanceProcAddr,
            long pfnGetDeviceProcAddr
    );

    public static native void nativeDestroy(
            long ctxPtr,
            long vkSubmitSemaphore,
            long lastSubmittedIndex
    );

    public static native int nativeAcquireSlot(
            long ctxPtr,
            long vkSubmitSemaphore,
            long fallbackCompletedIndex
    );

    public static native void nativeTouchSlotSubmitIndex(
            long ctxPtr,
            int slot,
            long currentSubmitIndex
    );

    public static native void nativeOnExtDepthClosed(
            long ctxPtr,
            long vkDepthImage,
            long textureGen,
            long vkSubmitSemaphore,
            boolean destroying
    );

    public static native void nativeInvalidateExtDepth(long ctxPtr);

    public static native long nativeGetPhase1IndirectBuffer(long ctxPtr, int slot);

    public static native long nativeGetPhase1CountBuffer(long ctxPtr, int slot);

    public static native long nativeGetPhase2IndirectBuffer(long ctxPtr, int slot);

    public static native long nativeGetPhase2CountBuffer(long ctxPtr, int slot);

    public static native int nativeGetHiZWidth(long ctxPtr);

    public static native int nativeGetHiZHeight(long ctxPtr);

    public static native int nativeGetHiZMipCount(long ctxPtr);

    public static native boolean nativeIsHiZReady(long ctxPtr);

    public static native boolean nativeRecordPhase1Cull(
            long ctxPtr,
            long vkCmdBuf,
            int slot,
            long currentSubmitIndex,
            int[] cameraUboWords80,
            int[] visibleRegionSlots,
            int visibleRegionCount,
            int[] packedRegionData,
            int[] activeSlotIds,
            int activeSlotCount,
            int maxActiveBucketCount,
            boolean allowMidFrameHiZ,
            int[] patchSlotIds,
            int[] patchWords20,
            int patchCount,
            int sectionHighWater
    );

    public static native boolean nativeRecordMidFrameHiZAndPhase2(
            long ctxPtr,
            long vkCmdBuf,
            int slot,
            long currentSubmitIndex,
            long vkDepthImage,
            long depthTextureGen,
            int depthVkFormat,
            int width,
            int height,
            boolean reverseZ,
            boolean runPhase2Cull,
            int[] phase2CameraUboWords80
    );
}
