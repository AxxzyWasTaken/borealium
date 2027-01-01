package org.aurora.borealium.mixin.t7;

import net.caffeinemc.mods.sodium.client.gpu.device.batch.MultiDrawBatch;
import org.aurora.borealium.batch.CoalescedBatchState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Stores the pre-coalescing logical draw count alongside each cached {@link MultiDrawBatch}
 * so per-frame telemetry stays accurate even on frames where cached batches are reused.
 */
@Mixin(value = MultiDrawBatch.class, remap = false)
public abstract class MultiDrawBatchMixin implements CoalescedBatchState {
    @Unique
    private int borealium$uncoalescedDrawCount;

    @Override
    public int borealium$getUncoalescedDrawCount() {
        return this.borealium$uncoalescedDrawCount;
    }

    @Override
    public void borealium$setUncoalescedDrawCount(int count) {
        this.borealium$uncoalescedDrawCount = count;
    }

    @Inject(method = "clear", at = @At("TAIL"))
    private void borealium$resetUncoalescedCount(CallbackInfo ci) {
        this.borealium$uncoalescedDrawCount = 0;
    }
}
