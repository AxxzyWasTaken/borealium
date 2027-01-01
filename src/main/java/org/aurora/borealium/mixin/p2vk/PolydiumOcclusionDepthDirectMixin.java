package org.aurora.borealium.mixin.p2vk;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.RenderTarget;
import org.aurora.borealium.sched2.RenderBatchEpoch;
import org.aurora.borealium.vk2.DirectSwapchain;
import org.aurora.borealium.vk2.DirectSwapchainFlip;
import org.aurora.borealium.vk2.DirectSwapchainPolicy;
import org.aurora.borealium.vk2.EphemeralMainDepth;
import org.aurora.borealium.vk2.PolydiumOcclusionDepthProbe;
import org.aurora.borealium.vk2.StaticOcclusionCaptureSkip;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Coordinates Polydium's {@code OcclusionDepth} with Borealium's direct-to-swapchain rendering
 * and ephemeral {@code mainDepth}:
 * <ul>
 *   <li>Mirrors the captured clip-space Y matrix on direct-to-swapchain frames so projected boxes
 *       match the flipped depth attachment.</li>
 *   <li>Skips redundant GPU depth captures when camera pose, world identity, and Sodium mesh
 *       epochs are unchanged and a completed depth pyramid already exists, preserving ephemeral
 *       {@code STORE_OP_DONT_CARE} on static-camera frames.</li>
 * </ul>
 */
@Pseudo
@Mixin(targets = "org.polyfrost.polydium.client.perf.OcclusionDepth", remap = false)
public abstract class PolydiumOcclusionDepthDirectMixin {
    @Unique
    private static boolean borealium$matrixMirrored;

    @Inject(method = "describeFrame", at = @At("HEAD"), require = 0)
    private static void borealium$onDescribeFrame(
            float[] matrix, double x, double y, double z, CallbackInfo ci) {
        StaticOcclusionCaptureSkip.onDescribeFrame(
                matrix,
                x,
                y,
                z,
                RenderBatchEpoch.batchEpoch(),
                RenderBatchEpoch.spriteEpoch(),
                RenderBatchEpoch.cullEpoch(),
                StaticOcclusionCaptureSkip.currentWorldObject(),
                StaticOcclusionCaptureSkip.currentViewportWidth(),
                StaticOcclusionCaptureSkip.currentViewportHeight());
    }

    @WrapOperation(
            method = "describeFrame",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/polyfrost/polydium/client/perf/OcclusionDepth;isCaptureDue()Z"
            ),
            require = 0
    )
    private static boolean borealium$skipStaticOcclusionCapture(Operation<Boolean> original) {
        boolean due = original.call();
        if (!due) {
            return false;
        }
        return StaticOcclusionCaptureSkip.shouldAllowCapture(
                PolydiumOcclusionDepthProbe.latestVersion(),
                PolydiumOcclusionDepthProbe.latestSequence());
    }

    @Inject(method = "requestCapture", at = @At("HEAD"), require = 0)
    private static void borealium$onRequestCapture(CallbackInfo ci) {
        StaticOcclusionCaptureSkip.onCaptureRequested();
    }

    @Inject(method = "reset", at = @At("HEAD"), require = 0)
    private static void borealium$onReset(CallbackInfo ci) {
        StaticOcclusionCaptureSkip.onReset();
    }

    @WrapMethod(method = "capture", require = 0)
    private static void borealium$allowMirroredDepth(RenderTarget target, Operation<Void> original) {
        EphemeralMainDepth.onOcclusionCaptureEntered();
        long preCaptureVersion = PolydiumOcclusionDepthProbe.latestVersion();
        long preCaptureCount = PolydiumOcclusionDepthProbe.captureCount();
        if (!DirectSwapchain.isMainDepthFlipped()) {
            original.call(target);
            long postCaptureCount = PolydiumOcclusionDepthProbe.captureCount();
            if (postCaptureCount > preCaptureCount) {
                StaticOcclusionCaptureSkip.onCaptureDispatched(preCaptureVersion, postCaptureCount);
            }
            return;
        }
        borealium$matrixMirrored = false;
        DirectSwapchain.setFlippedDepthReadAllowed(true);
        try {
            original.call(target);
            long postCaptureCount = PolydiumOcclusionDepthProbe.captureCount();
            if (postCaptureCount > preCaptureCount) {
                StaticOcclusionCaptureSkip.onCaptureDispatched(preCaptureVersion, postCaptureCount);
            }
        } finally {
            DirectSwapchain.setFlippedDepthReadAllowed(false);
        }
        if (!borealium$matrixMirrored) {
            DirectSwapchain.reportUnexpectedAccess(DirectSwapchainPolicy.Fallback.MAIN_DEPTH_READ);
        }
    }

    @WrapOperation(
            method = "capture",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/lang/System;arraycopy(Ljava/lang/Object;ILjava/lang/Object;II)V",
                    ordinal = 0
            ),
            require = 0
    )
    private static void borealium$mirrorCapturedMatrix(
            Object src, int srcPos, Object dest, int destPos, int length, Operation<Void> original) {
        original.call(src, srcPos, dest, destPos, length);
        if (DirectSwapchain.isMainDepthFlipped() && dest instanceof float[] matrix && length == 16) {
            DirectSwapchainFlip.negateClipY(matrix, destPos);
            borealium$matrixMirrored = true;
        }
    }
}
