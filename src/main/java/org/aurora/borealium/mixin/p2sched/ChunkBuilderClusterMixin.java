package org.aurora.borealium.mixin.p2sched;

import net.caffeinemc.mods.sodium.client.render.chunk.compile.executor.ChunkBuilder;
import org.aurora.borealium.sched2.ClusterThreadScheduler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Applies an explicit user {@code chunkBuilderThreadsOverride} when configured, while
 * never capping automatic {@code ChunkBuilder} worker counts below Sodium's default.
 * Runs at priority 900 before Track 1's flat P-core count mixin.
 */
@Mixin(value = ChunkBuilder.class, remap = false, priority = 900)
public final class ChunkBuilderClusterMixin {
    @Inject(method = "getOptimalThreadCount", at = @At("HEAD"), cancellable = true, require = 0)
    private static void borealium$selectClusterOptimalThreadCount(CallbackInfoReturnable<Integer> cir) {
        int threads = ClusterThreadScheduler.resolveClusterOptimalChunkBuilderThreads();
        if (threads > 0) {
            cir.setReturnValue(threads);
        }
    }
}
