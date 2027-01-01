package org.aurora.borealium.mixin.entities;

import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import org.aurora.borealium.entities.FlameRotationCache;
import org.joml.Quaternionf;
import org.joml.Vector3fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Eliminates per-burning-entity {@code new Quaternionf()} and Y-axis quaternion extraction
 * inside {@link EntityRenderDispatcher#submit} by sharing an immutable-after-publish quaternion
 * per distinct camera orientation.
 */
@Mixin(EntityRenderDispatcher.class)
public abstract class EntityRenderDispatcherFlameMixin {
    @Redirect(
            method = "submit(Lnet/minecraft/client/renderer/entity/state/EntityRenderState;Lnet/minecraft/client/renderer/state/level/CameraRenderState;DDDLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;)V",
            at = @At(
                    value = "NEW",
                    target = "()Lorg/joml/Quaternionf;"
            )
    )
    private Quaternionf borealium$reuseFlameDestScratch() {
        return FlameRotationCache.scratchOrNew();
    }

    @Redirect(
            method = "submit(Lnet/minecraft/client/renderer/entity/state/EntityRenderState;Lnet/minecraft/client/renderer/state/level/CameraRenderState;DDDLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/util/Mth;rotationAroundAxis(Lorg/joml/Vector3fc;Lorg/joml/Quaternionf;Lorg/joml/Quaternionf;)Lorg/joml/Quaternionf;"
            )
    )
    private Quaternionf borealium$cachedFlameRotation(
            Vector3fc axis,
            Quaternionf cameraOrientation,
            Quaternionf dest
    ) {
        return FlameRotationCache.rotationAroundAxisCached(axis, cameraOrientation, dest);
    }
}
