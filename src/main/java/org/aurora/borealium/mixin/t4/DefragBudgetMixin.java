package org.aurora.borealium.mixin.t4;

import net.caffeinemc.mods.sodium.client.gpu.arena.ArenaAggregator;
import org.aurora.borealium.uma.UmaBudgetControl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = ArenaAggregator.DefragBudget.class, remap = false)
public abstract class DefragBudgetMixin implements UmaBudgetControl {
    @Shadow
    public abstract int getUsedCopyCount();

    @Shadow
    public abstract long getUsedCopyBytes();

    @Unique
    private long borealium$deadlineNs = Long.MAX_VALUE;

    @Unique
    private boolean borealium$timedOut = false;

    @Override
    public void borealium$setDeadlineNs(long deadlineNs) {
        this.borealium$deadlineNs = deadlineNs;
        this.borealium$timedOut = false;
    }

    @Override
    public long borealium$getDeadlineNs() {
        return this.borealium$deadlineNs;
    }

    @Override
    public boolean borealium$isTimedOut() {
        if (this.borealium$timedOut) {
            return true;
        }
        if (this.borealium$deadlineNs == Long.MAX_VALUE) {
            return false;
        }
        // Skip System.nanoTime() entirely on idle frames where no defrag copies have run yet.
        if (this.getUsedCopyCount() == 0 && this.getUsedCopyBytes() == 0L) {
            return false;
        }
        if (System.nanoTime() >= this.borealium$deadlineNs) {
            this.borealium$timedOut = true;
            return true;
        }
        return false;
    }

    @Inject(method = "isElementBudgetEmpty", at = @At("HEAD"), cancellable = true)
    private void borealium$abortOnDeadline(CallbackInfoReturnable<Boolean> cir) {
        if (this.borealium$isTimedOut()) {
            cir.setReturnValue(true);
        }
    }

    @Inject(method = "elementCopyExceedsBudget", at = @At("HEAD"), cancellable = true)
    private void borealium$exceedOnDeadline(long elementCount, CallbackInfoReturnable<Boolean> cir) {
        if (this.borealium$isTimedOut()) {
            cir.setReturnValue(true);
        }
    }
}
