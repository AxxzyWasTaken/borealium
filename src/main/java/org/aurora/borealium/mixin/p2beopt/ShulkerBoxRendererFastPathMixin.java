package org.aurora.borealium.mixin.p2beopt;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.blockentity.ShulkerBoxRenderer;
import net.minecraft.client.resources.model.sprite.SpriteGetter;
import net.minecraft.client.resources.model.sprite.SpriteId;
import org.aurora.borealium.beopt.BlockEntityFastPathConfig;
import org.aurora.borealium.beopt.BlockEntitySubmitCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Eliminates redundant premature {@code setupAnim}, per-frame {@code Float.valueOf(0f)} boxing,
 * and repeated {@code RenderType}/{@code Sprite} lookups in {@link ShulkerBoxRenderer#submit}.
 */
@Mixin(value = ShulkerBoxRenderer.class, remap = false)
public abstract class ShulkerBoxRendererFastPathMixin {

    @WrapOperation(
            method = "submit(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;IIFLnet/minecraft/client/renderer/feature/ModelFeatureRenderer$CrumblingOverlay;Lnet/minecraft/client/resources/model/sprite/SpriteId;I)V",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/lang/Float;valueOf(F)Ljava/lang/Float;"
            ),
            require = 0
    )
    private Float borealium$avoidZeroFloatBoxing(float value, Operation<Float> original) {
        if (BlockEntityFastPathConfig.isEnabled() && value == 0.0f) {
            return BlockEntitySubmitCache.ZERO_FLOAT;
        }
        return original.call(value);
    }

    @WrapOperation(
            method = "submit(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;IIFLnet/minecraft/client/renderer/feature/ModelFeatureRenderer$CrumblingOverlay;Lnet/minecraft/client/resources/model/sprite/SpriteId;I)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/blockentity/ShulkerBoxRenderer$ShulkerBoxModel;setupAnim(Ljava/lang/Float;)V"
            ),
            require = 0
    )
    private void borealium$skipRedundantPreSubmitSetupAnim(
            Object modelInstance,
            Float progress,
            Operation<Void> original
    ) {
        if (BlockEntityFastPathConfig.isEnabled()) {
            // ModelFeatureRenderer.prepareModel invokes model.setupAnim(state) right before drawing.
            return;
        }
        original.call(modelInstance, progress);
    }

    @WrapOperation(
            method = "submit(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;IIFLnet/minecraft/client/renderer/feature/ModelFeatureRenderer$CrumblingOverlay;Lnet/minecraft/client/resources/model/sprite/SpriteId;I)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/SubmitNodeCollector;submitModel(Lnet/minecraft/client/model/Model;Ljava/lang/Object;Lcom/mojang/blaze3d/vertex/PoseStack;IIILnet/minecraft/client/resources/model/sprite/SpriteId;Lnet/minecraft/client/resources/model/sprite/SpriteGetter;I)V"
            ),
            require = 0
    )
    private <S> void borealium$submitShulkerCachedBinding(
            SubmitNodeCollector collector,
            Model<S> model,
            S animState,
            PoseStack poseStack,
            int lightCoords,
            int overlayCoords,
            int tintedColor,
            SpriteId spriteId,
            SpriteGetter sprites,
            int outlineColor,
            Operation<Void> original
    ) {
        if (!BlockEntityFastPathConfig.isEnabled()) {
            original.call(collector, model, animState, poseStack, lightCoords, overlayCoords, tintedColor, spriteId, sprites, outlineColor);
            return;
        }
        BlockEntitySubmitCache.submitShulkerModelFast(
                collector, model, animState, poseStack, lightCoords, overlayCoords, tintedColor, spriteId, sprites, outlineColor);
    }
}
