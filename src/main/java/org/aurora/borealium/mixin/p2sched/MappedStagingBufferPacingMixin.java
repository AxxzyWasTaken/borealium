package org.aurora.borealium.mixin.p2sched;

import net.caffeinemc.mods.sodium.client.gpu.arena.staging.MappedStagingBuffer;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.sched2.UploadPacingBudget;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Decouples per-frame chunk upload byte limits from the staging ring capacity so 64–96 MiB UMA
 * rings do not produce multi-frame upload bursts while small rings stay safely clamped.
 */
@Mixin(value = MappedStagingBuffer.class, remap = false)
public abstract class MappedStagingBufferPacingMixin {

    @Shadow
    @Final
    private int capacity;

    @Inject(method = "getUploadSizeLimit", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$decoupleUploadSizeLimit(long frameDuration, CallbackInfoReturnable<Long> cir) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_P2_SCHED) == 0) {
            return;
        }
        cir.setReturnValue(UploadPacingBudget.computeUploadByteLimit(frameDuration, this.capacity));
    }
}
