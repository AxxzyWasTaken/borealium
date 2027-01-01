package org.aurora.borealium.mixin.t4;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import org.aurora.borealium.uma.UmaMappedBufferAccess;
import org.aurora.borealium.uma.UmaDetector;
import org.aurora.borealium.uma.UmaNative;
import org.aurora.borealium.api.BorealiumServices;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.ByteBuffer;

@Mixin(
        targets = "net.caffeinemc.mods.sodium.client.gpu.arena.staging.MappedStagingBuffer$MappedBuffer",
        remap = false
)
public abstract class MappedBufferMixin implements UmaMappedBufferAccess {
    @Shadow
    @Final
    private GpuBuffer buffer;

    @Shadow
    @Final
    private long mapAddr;

    @Override
    public GpuBuffer borealium$buffer() {
        return this.buffer;
    }

    @Override
    public long borealium$mapAddr() {
        return this.mapAddr;
    }

    @Inject(method = "write", at = @At("HEAD"), cancellable = true)
    private void borealium$neonStreamWrite(ByteBuffer data, int offset, CallbackInfo ci) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_UMA_ZERO_COPY) == 0
                || !UmaDetector.isCurrentDeviceUma()
                || !UmaNative.isNativeAvailable()) {
            return;
        }
        int remaining = data.remaining();
        if (remaining >= 256 && UmaNative.streamCopy(data, this.mapAddr + (long) offset)) {
            ci.cancel();
        }
    }
}
