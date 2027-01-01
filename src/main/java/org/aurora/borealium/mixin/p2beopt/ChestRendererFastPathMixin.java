package org.aurora.borealium.mixin.p2beopt;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.model.object.chest.ChestModel;
import net.minecraft.client.renderer.MultiblockChestResources;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.blockentity.ChestRenderer;
import net.minecraft.client.renderer.blockentity.state.ChestRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.resources.model.sprite.SpriteGetter;
import org.aurora.borealium.beopt.BlockEntityFastPathConfig;
import org.aurora.borealium.beopt.BlockEntitySubmitCache;
import org.aurora.borealium.beopt.ChestRendererAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Eliminates per-frame {@code Float} boxing on closed chests, cubic easing math when
 * {@code open == 0}, {@code Sheets.chooseSprite} switches, and {@code RenderType}/{@code Sprite}
 * map lookups in {@link ChestRenderer#submit}.
 */
@Mixin(value = ChestRenderer.class, remap = false)
public abstract class ChestRendererFastPathMixin implements ChestRendererAccess {

    @Shadow
    @Final
    private SpriteGetter sprites;

    @Shadow
    @Final
    private MultiblockChestResources<ChestModel> models;

    @Shadow
    @Final
    private boolean xmasTextures;

    @Override
    public boolean borealium$isXmasTextures() {
        return this.xmasTextures;
    }

    @Inject(
            method = "submit(Lnet/minecraft/client/renderer/blockentity/state/ChestRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void borealium$submitChestFast(
            ChestRenderState state,
            PoseStack poseStack,
            SubmitNodeCollector collector,
            CameraRenderState cameraRenderState,
            CallbackInfo ci
    ) {
        if (!BlockEntityFastPathConfig.isEnabled()) {
            return;
        }
        BlockEntitySubmitCache.submitChestFast(this.models, this.sprites, state, poseStack, collector);
        ci.cancel();
    }
}
