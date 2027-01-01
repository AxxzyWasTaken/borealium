package org.aurora.borealium.mixin.entities;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.entities.EntityBatchSorter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Stably groups confirmed-opaque entities by {@code EntityType} at the start of
 * {@link LevelRenderer#submitEntities} while keeping all translucent, invisible, glowing,
 * name-tagged, or modded entities pinned at their exact original indices, and short-circuits
 * empty entity / block-entity submit loops to avoid per-frame {@code ArrayList$Itr} allocations.
 */
@Mixin(LevelRenderer.class)
public abstract class LevelRendererEntitySortMixin {
    @Inject(
            method = "submitEntities(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/state/level/LevelRenderState;Lnet/minecraft/client/renderer/SubmitNodeCollector;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void borealium$sortOpaqueEntitiesByType(
            PoseStack poseStack,
            LevelRenderState levelRenderState,
            SubmitNodeCollector collector,
            CallbackInfo ci
    ) {
        if (levelRenderState == null) {
            return;
        }
        if (BorealiumServices.isActive() && levelRenderState.entityRenderStates.isEmpty()) {
            ci.cancel();
            return;
        }
        EntityBatchSorter.sortOpaqueEntitiesInPlace(levelRenderState.entityRenderStates);
    }

    @Inject(
            method = "submitBlockEntities(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/state/level/LevelRenderState;Lnet/minecraft/client/renderer/SubmitNodeCollector;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void borealium$skipEmptyBlockEntitySubmit(
            PoseStack poseStack,
            LevelRenderState levelRenderState,
            SubmitNodeCollector collector,
            CallbackInfo ci
    ) {
        if (BorealiumServices.isActive()
                && levelRenderState != null
                && levelRenderState.blockEntityRenderStates.isEmpty()) {
            ci.cancel();
        }
    }
}
