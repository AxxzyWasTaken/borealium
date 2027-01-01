package org.aurora.borealium.mixin.p2sched;

import net.caffeinemc.mods.sodium.client.render.chunk.compile.executor.ChunkBuilder;
import org.aurora.borealium.sched2.ChunkBuilderShutdownGuard;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * Defensive Layer 2 guard for Sodium's {@code ChunkBuilder.shutdownThreads()}: joins all worker
 * threads with a bounded graceful window and interrupts any straggler still parked inside
 * {@code ChunkJobQueue.waitForNextJob()} so Quit-to-Title can never deadlock in {@code Thread.join()}.
 */
@Mixin(value = ChunkBuilder.class, remap = false)
public abstract class ChunkBuilderShutdownMixin {
    @Shadow
    @Final
    private List<Thread> threads;

    @Inject(method = "shutdownThreads", at = @At("HEAD"), require = 0)
    private void borealium$joinWorkersWithoutDeadlock(CallbackInfo ci) {
        ChunkBuilderShutdownGuard.joinWorkersSafely(this.threads);
    }
}
