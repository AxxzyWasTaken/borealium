package org.aurora.borealium.mixin.p2sched;

import org.aurora.borealium.sched2.ClusterThreadScheduler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Pins each Sodium {@code ChunkBuilder} worker thread to the dedicated P1 cluster
 * ({@code cpu9-13} on M4 Max J616C) with {@code SCHED_BATCH} + {@code nice +6}.
 * Runs at priority 1100 (after Track 1's flat P-mask mixin) so multi-cluster isolation
 * cleanly supersedes flat P-core pinning without modifying Track 1.
 */
@Mixin(
        targets = "net.caffeinemc.mods.sodium.client.render.chunk.compile.executor.ChunkBuilder$WorkerRunnable",
        remap = false,
        priority = 1100
)
public final class ChunkBuilderWorkerClusterMixin {
    @Inject(method = "run", at = @At("HEAD"), require = 0)
    private void borealium$pinChunkBuilderToP1Batch(CallbackInfo ci) {
        ClusterThreadScheduler.pinChunkBuilderWorker();
    }
}
