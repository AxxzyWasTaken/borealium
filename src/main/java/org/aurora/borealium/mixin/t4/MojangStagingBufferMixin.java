package org.aurora.borealium.mixin.t4;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import net.caffeinemc.mods.sodium.client.gpu.arena.staging.MappedStagingBuffer;
import net.caffeinemc.mods.sodium.client.gpu.arena.staging.MojangStagingBuffer;
import org.aurora.borealium.uma.UmaDirectUploader;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.ByteBuffer;

@Mixin(value = MojangStagingBuffer.class, remap = false)
public abstract class MojangStagingBufferMixin {
    @Shadow
    @Final
    private MappedStagingBuffer staging;

    @Inject(method = "enqueueCopy", at = @At("HEAD"), cancellable = true)
    private void borealium$directFallbackUpload(ByteBuffer data, GpuBuffer target, long offset, CallbackInfo ci) {
        if (this.staging == null && UmaDirectUploader.tryDirectUpload(data, target, offset, false)) {
            ci.cancel();
        }
    }
}
