package org.aurora.borealium.mixin.p2signopt;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.blockentity.AbstractSignRenderer;
import net.minecraft.client.renderer.blockentity.state.SignRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.phys.Vec3;
import org.aurora.borealium.signopt.SignFastPathConfig;
import org.aurora.borealium.signopt.SignFastPathHelper;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Applies exact per-face back-face culling, empty-sign/empty-line skipping, distance culling,
 * and cached {@link net.minecraft.util.FormattedCharSequence} line layouts to
 * {@link AbstractSignRenderer} (covering standing, wall, ceiling hanging, and wall hanging signs).
 *
 * <p>Automatically yields in {@code BorealiumMixinPlugin} when {@code sf-plus} or
 * {@code signs-faster} is loaded; stays active alongside {@code moreculling} and {@code obe}/
 * {@code betterblockentities}.</p>
 */
@Mixin(value = AbstractSignRenderer.class, remap = false)
public abstract class AbstractSignRendererFastPathMixin<S extends SignRenderState> {

    @Shadow
    @Final
    private Font font;

    @Inject(
            method = "extractRenderState(Lnet/minecraft/world/level/block/entity/SignBlockEntity;Lnet/minecraft/client/renderer/blockentity/state/SignRenderState;FLnet/minecraft/world/phys/Vec3;Lnet/minecraft/client/renderer/feature/ModelFeatureRenderer$CrumblingOverlay;)V",
            at = @At("TAIL"),
            require = 0
    )
    private void borealium$pruneEmptyAndDistantSignText(
            SignBlockEntity sign,
            S state,
            float partialTick,
            Vec3 cameraPos,
            ModelFeatureRenderer.CrumblingOverlay breakProgress,
            CallbackInfo ci
    ) {
        if (!SignFastPathConfig.isEnabled()) {
            return;
        }
        SignFastPathHelper.pruneExtractedSignState(state, cameraPos);
    }

    @Inject(
            method = "submit(Lnet/minecraft/client/renderer/blockentity/state/SignRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void borealium$submitSignTextFast(
            S state,
            PoseStack poseStack,
            SubmitNodeCollector collector,
            CameraRenderState cameraRenderState,
            CallbackInfo ci
    ) {
        if (!SignFastPathConfig.isEnabled()) {
            return;
        }
        SignFastPathHelper.submitSignOptimized(this.font, state, poseStack, collector, cameraRenderState);
        ci.cancel();
    }
}
