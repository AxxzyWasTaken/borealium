package org.aurora.borealium.mixin.p2beopt;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.model.object.bell.BellModel;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.blockentity.BellRenderer;
import net.minecraft.client.renderer.blockentity.state.BellRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.resources.model.sprite.SpriteGetter;
import org.aurora.borealium.beopt.BlockEntityFastPathConfig;
import org.aurora.borealium.beopt.BlockEntitySubmitCache;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Eliminates per-frame {@link BellModel.State} allocations for resting bells and caches
 * {@code BELL_TEXTURE}'s {@code RenderType} and {@code TextureAtlasSprite} in
 * {@link BellRenderer#submit}.
 */
@Mixin(value = BellRenderer.class, remap = false)
public abstract class BellRendererFastPathMixin {

    @Shadow
    @Final
    private SpriteGetter sprites;

    @Shadow
    @Final
    private BellModel model;

    @Inject(
            method = "submit(Lnet/minecraft/client/renderer/blockentity/state/BellRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void borealium$submitBellFast(
            BellRenderState state,
            PoseStack poseStack,
            SubmitNodeCollector collector,
            CameraRenderState cameraRenderState,
            CallbackInfo ci
    ) {
        if (!BlockEntityFastPathConfig.isEnabled()) {
            return;
        }
        BlockEntitySubmitCache.submitBellFast(this.model, this.sprites, state, poseStack, collector);
        ci.cancel();
    }
}
