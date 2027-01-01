package org.aurora.borealium.mixin.p2sched;

import org.aurora.borealium.sched2.ChunkBuilderShutdownGuard;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Ensures Sodium's {@code ChunkJobQueue.shutdown()} always releases enough semaphore permits to
 * wake every parked {@code ChunkBuilder} worker thread, even when {@code Runtime.availableProcessors()}
 * on the calling thread has been narrowed below {@code ChunkBuilder.threads.size()} by per-TID
 * Linux CPU affinity pinning (e.g., {@code aurora-focus}, {@code taskset}), cgroups, or CPU hotplug.
 */
@Mixin(
        targets = "net.caffeinemc.mods.sodium.client.render.chunk.compile.executor.ChunkJobQueue",
        remap = false
)
public abstract class ChunkJobQueueShutdownMixin {
    @Shadow
    @Final
    private Semaphore semaphore;

    @Shadow
    @Final
    private AtomicBoolean isRunning;

    @Inject(method = "shutdown", at = @At("TAIL"), require = 0)
    private void borealium$ensureShutdownPermits(CallbackInfoReturnable<?> cir) {
        ChunkBuilderShutdownGuard.ensureShutdownPermits(
                this.semaphore,
                this.isRunning,
                ChunkBuilderShutdownGuard.MIN_SHUTDOWN_PERMITS
        );
    }
}
