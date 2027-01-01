package org.aurora.borealium.mixin.t1;

import net.caffeinemc.mods.sodium.client.render.chunk.compile.executor.ChunkBuilder;
import org.aurora.borealium.hw.BorealiumTrack1Bootstrap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Sizes Sodium's automatic ChunkBuilder worker pool to {@code max(2, pCores - 2)} on Apple Silicon
 * so 2 P-cores remain reserved for the render thread and Vulkan/Ixeris submission without E-core stragglers.
 */
@Mixin(value = ChunkBuilder.class, remap = false)
public final class ChunkBuilderMixin {
    @Inject(method = "getOptimalThreadCount", at = @At("HEAD"), cancellable = true)
    private static void borealium$selectOptimalPCoreThreadCount(CallbackInfoReturnable<Integer> cir) {
        int threads = BorealiumTrack1Bootstrap.resolveOptimalChunkBuilderThreads();
        if (threads > 0) {
            cir.setReturnValue(threads);
        }
    }
}
