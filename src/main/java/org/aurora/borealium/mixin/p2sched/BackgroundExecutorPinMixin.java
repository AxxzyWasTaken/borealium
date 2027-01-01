package org.aurora.borealium.mixin.p2sched;

import org.aurora.borealium.sched2.ClusterThreadScheduler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Pins {@code Util.BACKGROUND_EXECUTOR} {@code ForkJoinWorkerThread}s to the E-cluster
 * (or E+P1 with {@code SCHED_BATCH} + {@code nice +12} when C2ME is active), strictly
 * excluding P0 so background worldgen never contends with Render/Server/AsyncCull.
 */
@Mixin(targets = "net.minecraft.util.Util$2")
public abstract class BackgroundExecutorPinMixin {
    @Inject(method = "onStart", at = @At("TAIL"), require = 0)
    private void borealium$pinBackgroundWorker(CallbackInfo ci) {
        ClusterThreadScheduler.pinBackgroundWorker();
    }
}
