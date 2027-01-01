package org.aurora.borealium.mixin.t8;

import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ItemFrame;
import org.aurora.borealium.world.ParticleLodGovernor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Fast-path HEAD hook on {@link EntityRenderer#shouldRender} applying distance and FOV-scaled
 * sub-pixel LOD culling exclusively to distant {@link ItemFrame} entities, preserving compatibility
 * with Sodium's {@code @WrapOperation} and EntityCulling.
 */
@Mixin(EntityRenderer.class)
public abstract class EntityRendererMixin {

    @Inject(method = "shouldRender", at = @At("HEAD"), cancellable = true)
    private void borealium$cullDistantItemFrame(
            Entity entity,
            Frustum frustum,
            double camX,
            double camY,
            double camZ,
            float partialTick,
            CallbackInfoReturnable<Boolean> cir) {
        if (!(entity instanceof ItemFrame frame) || !ParticleLodGovernor.isEnabled()) {
            return;
        }
        if (ParticleLodGovernor.shouldCullItemFrame(
                frame, camX, camY, camZ, ParticleLodGovernor.resolveCameraFov())) {
            cir.setReturnValue(false);
        }
    }
}
