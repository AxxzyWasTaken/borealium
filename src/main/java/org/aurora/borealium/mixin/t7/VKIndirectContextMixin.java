package org.aurora.borealium.mixin.t7;

import net.caffeinemc.mods.sodium.client.gpu.device.context.VKIndirectContext;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.batch.IndirectRingSizing;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Pre-sizes Sodium's {@link VKIndirectContext} indirect command ring buffer to a generous
 * 16 KiB-aligned Apple Silicon UMA allocation, upgrades reactive growth to smooth
 * headroom-aware expansion directly at {@code recreateRingBuffer(int)}, and elides no-op
 * {@code rotate()} calls when zero indirect bytes were written during the frame.
 */
@Mixin(value = VKIndirectContext.class, remap = false)
public abstract class VKIndirectContextMixin {
    @Shadow
    private int currentSize;

    @Shadow
    private int currentOffset;

    @ModifyVariable(method = "recreateRingBuffer", at = @At("HEAD"), argsOnly = true)
    private int borealium$smoothSizeRingBuffer(int requestedSize) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_INDIRECT_BATCH) == 0) {
            return requestedSize;
        }
        if (this.currentSize <= 0) {
            return IndirectRingSizing.initialRingBytes();
        }
        return IndirectRingSizing.computeGrowthBytes(requestedSize, this.currentSize);
    }

    @Inject(method = "rotate", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$skipRotateWhenUnused(CallbackInfo ci) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_INDIRECT_BATCH) != 0
                && this.currentOffset == 0) {
            ci.cancel();
        }
    }
}
