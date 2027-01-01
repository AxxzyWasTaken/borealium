package org.aurora.borealium.mixin.t1;

import org.aurora.borealium.hw.BorealiumTrack1Bootstrap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Pins each Sodium ChunkBuilder worker thread to the detected Apple Silicon P-core mask once upon entry.
 */
@Mixin(targets = "net.caffeinemc.mods.sodium.client.render.chunk.compile.executor.ChunkBuilder$WorkerRunnable", remap = false)
public final class ChunkBuilderWorkerMixin {
    @Inject(method = "run", at = @At("HEAD"))
    private void borealium$pinWorkerToPCores(CallbackInfo ci) {
        BorealiumTrack1Bootstrap.pinChunkWorkerThreadIfEnabled();
    }
}
