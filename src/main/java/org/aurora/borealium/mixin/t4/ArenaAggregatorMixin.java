package org.aurora.borealium.mixin.t4;

import net.caffeinemc.mods.sodium.client.gpu.arena.ArenaAggregator;
import org.aurora.borealium.uma.UmaBudgetControl;
import org.aurora.borealium.uma.UmaDefragPacer;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = ArenaAggregator.class, remap = false)
public abstract class ArenaAggregatorMixin {
    @Shadow
    private ArenaAggregator.DefragBudget lastDefragBudget;

    @Unique
    private final UmaDefragPacer borealium$defragPacer = new UmaDefragPacer();

    @Unique
    private long borealium$frameStartNs;

    @Unique
    private boolean borealium$pacingActive;

    @Inject(method = "update", at = @At("HEAD"))
    private void borealium$beginDefragFrame(CallbackInfo ci) {
        boolean active = this.borealium$defragPacer.isPacingActive();
        this.borealium$pacingActive = active;
        this.borealium$frameStartNs = active ? this.borealium$defragPacer.beginFrame() : 0L;
    }

    @ModifyArg(
            method = "update",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/caffeinemc/mods/sodium/client/gpu/arena/ArenaAggregator$DefragBudget;<init>(IJ)V"
            ),
            index = 0
    )
    private int borealium$paceDefragCopyCount(int sodiumCopies) {
        return this.borealium$pacingActive
                ? this.borealium$defragPacer.capCopyCount(sodiumCopies)
                : sodiumCopies;
    }

    @ModifyArg(
            method = "update",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/caffeinemc/mods/sodium/client/gpu/arena/ArenaAggregator$DefragBudget;<init>(IJ)V"
            ),
            index = 1
    )
    private long borealium$paceDefragCopyBytes(long sodiumBytes) {
        return this.borealium$pacingActive
                ? this.borealium$defragPacer.capCopyBytes(sodiumBytes)
                : sodiumBytes;
    }

    @Inject(
            method = "update",
            at = @At(
                    value = "FIELD",
                    target = "Lnet/caffeinemc/mods/sodium/client/gpu/arena/ArenaAggregator;lastDefragBudget:Lnet/caffeinemc/mods/sodium/client/gpu/arena/ArenaAggregator$DefragBudget;",
                    opcode = Opcodes.PUTFIELD,
                    shift = At.Shift.AFTER
            )
    )
    private void borealium$armDefragDeadline(CallbackInfo ci) {
        if (this.borealium$pacingActive && this.lastDefragBudget instanceof UmaBudgetControl control) {
            control.borealium$setDeadlineNs(this.borealium$frameStartNs + UmaDefragPacer.HARD_DEADLINE_NS);
        }
    }

    @Inject(method = "update", at = @At("RETURN"))
    private void borealium$endDefragFrame(CallbackInfo ci) {
        if (!this.borealium$pacingActive) {
            return;
        }
        int usedCopies = this.lastDefragBudget != null ? this.lastDefragBudget.getUsedCopyCount() : 0;
        long usedBytes = this.lastDefragBudget != null ? this.lastDefragBudget.getUsedCopyBytes() : 0L;
        if (usedCopies == 0 && usedBytes == 0L) {
            this.borealium$defragPacer.endIdleFrame();
            return;
        }
        this.borealium$defragPacer.endFrame(this.borealium$frameStartNs, usedCopies, usedBytes);
    }
}
