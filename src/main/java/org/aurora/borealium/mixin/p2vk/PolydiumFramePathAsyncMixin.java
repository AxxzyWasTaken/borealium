package org.aurora.borealium.mixin.p2vk;

import org.aurora.borealium.vk2.PolydiumPresentAsyncPolicy;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Keeps Polydium's {@code PresentThread} active on eligible (non-FIFO/non-VSync, uncapped)
 * frames instead of dropping back to inline submit+present when GPU wait + acquire exceeds
 * Polydium's {@code FramePath.BLOCKED_LIMIT = 0.2} heuristic.
 *
 * <p>All of Polydium's {@code PresentThread} lifecycle, {@code drain()}, resize reconfiguration,
 * and {@code canDeferAcquire()} / {@code VulkanHooks.allowPresentThread()} eligibility checks
 * remain completely intact. Setting {@code -Dborealium.keepPolydiumPresentAsync=false} restores
 * Polydium's unmodified {@code FramePath} behavior.</p>
 */
@Pseudo
@Mixin(targets = "org.polyfrost.polydium.client.perf.FramePath", remap = false)
public abstract class PolydiumFramePathAsyncMixin {
    @Shadow
    private static boolean worker;

    @Shadow
    private static boolean frameUsesWorker;

    @Shadow
    private static boolean frameEligible;

    @Inject(method = "beginFrame(Z)Z", at = @At("HEAD"), cancellable = true, require = 0)
    private static void borealium$keepPresentAsyncBeginFrame(
            boolean eligible, CallbackInfoReturnable<Boolean> cir) {
        boolean keepAsync = PolydiumPresentAsyncPolicy.isEnabled();
        if (PolydiumPresentAsyncPolicy.shouldPauseAsyncPresentForBeginFrame()) {
            frameEligible = eligible;
            frameUsesWorker = false;
            cir.setReturnValue(false);
            return;
        }
        if (keepAsync) {
            worker = eligible;
            frameEligible = eligible;
            frameUsesWorker = eligible;
            cir.setReturnValue(eligible);
        }
    }

    @Inject(method = "nextFrameAcquiresEarly(Z)Z", at = @At("HEAD"), cancellable = true, require = 0)
    private static void borealium$keepPresentAsyncNextFrameAcquiresEarly(
            boolean eligible, CallbackInfoReturnable<Boolean> cir) {
        if (PolydiumPresentAsyncPolicy.isEnabled()
                || PolydiumPresentAsyncPolicy.isAsyncPresentPaused()) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "frameSubmitted()V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void borealium$skipBlockedLimitAccounting(CallbackInfo ci) {
        if (PolydiumPresentAsyncPolicy.isEnabled()) {
            ci.cancel();
        }
    }

    @Inject(
            method = "frameSubmitted$org_polyfrost_polydium(J)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0)
    private static void borealium$skipBlockedLimitAccountingInternal(long now, CallbackInfo ci) {
        if (PolydiumPresentAsyncPolicy.isEnabled()) {
            ci.cancel();
        }
    }
}
