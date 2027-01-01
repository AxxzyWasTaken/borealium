package org.aurora.borealium.mixin.t4;

import net.caffeinemc.mods.sodium.client.gpu.arena.ArenaAggregator;
import net.caffeinemc.mods.sodium.client.gpu.arena.DefragmentingBufferArena;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = DefragmentingBufferArena.class, remap = false)
public abstract class DefragmentingBufferArenaMixin {
    @Inject(method = "defragmentIncremental", at = @At("HEAD"), cancellable = true)
    private void borealium$skipWhenBudgetExhausted(ArenaAggregator.DefragBudget budget, CallbackInfo ci) {
        if (budget != null && budget.isElementBudgetEmpty()) {
            ci.cancel();
        }
    }
}
