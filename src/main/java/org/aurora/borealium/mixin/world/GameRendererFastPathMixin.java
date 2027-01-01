package org.aurora.borealium.mixin.world;

import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.PostChain;
import net.minecraft.resources.Identifier;
import org.aurora.borealium.api.BorealiumServices;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * Eliminates per-frame {@code new HashSet<>(this.appliedPostEffects)} + iterator allocations in
 * {@link GameRenderer#preparePostEffects} and {@code ArrayList$Itr} allocation in
 * {@link GameRenderer#applyPostEffects} when no post-processing chains are requested or active.
 */
@Mixin(GameRenderer.class)
public abstract class GameRendererFastPathMixin {

    @Shadow
    @Final
    private List<PostChain> appliedPostEffects;

    @Shadow
    private volatile boolean shouldResetFailedPostEffects;

    @Inject(
            method = "preparePostEffects(Ljava/util/List;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void borealium$skipEmptyPreparePostEffects(List<Identifier> requested, CallbackInfo ci) {
        if (BorealiumServices.isActive()
                && !this.shouldResetFailedPostEffects
                && this.appliedPostEffects.isEmpty()
                && (requested == null || requested.isEmpty())) {
            ci.cancel();
        }
    }

    @Inject(
            method = "applyPostEffects()V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void borealium$skipEmptyApplyPostEffects(CallbackInfo ci) {
        if (BorealiumServices.isActive() && this.appliedPostEffects.isEmpty()) {
            ci.cancel();
        }
    }
}
