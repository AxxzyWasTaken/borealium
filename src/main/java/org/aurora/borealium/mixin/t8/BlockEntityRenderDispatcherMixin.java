package org.aurora.borealium.mixin.t8;

import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.world.ParticleLodGovernor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Non-destructive HEAD hook on {@link BlockEntityRenderDispatcher#tryExtractRenderState} to skip
 * extraction for tiny decorative block entities (signs, skulls, banners, pots, bells, shelves)
 * beyond legible distance/angular size. Complements EntityCulling and ImmediatelyFast cleanly.
 */
@Mixin(BlockEntityRenderDispatcher.class)
public abstract class BlockEntityRenderDispatcherMixin {

    @Shadow
    private Vec3 cameraPos;

    @Inject(
            method = "tryExtractRenderState",
            at = @At("HEAD"),
            cancellable = true)
    private void borealium$cullDistantTinyBlockEntity(
            BlockEntity blockEntity,
            float partialTick,
            ModelFeatureRenderer.CrumblingOverlay crumblingOverlay,
            boolean renderOffScreen,
            CallbackInfoReturnable<BlockEntityRenderState> cir) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENTITY_PARTICLE_OPT) == 0
                || renderOffScreen
                || crumblingOverlay != null) {
            return;
        }
        Vec3 cam = this.cameraPos;
        if (cam == null) {
            return;
        }
        if (ParticleLodGovernor.shouldCullBlockEntityFast(
                blockEntity,
                cam.x,
                cam.y,
                cam.z)) {
            cir.setReturnValue(null);
        }
    }
}
