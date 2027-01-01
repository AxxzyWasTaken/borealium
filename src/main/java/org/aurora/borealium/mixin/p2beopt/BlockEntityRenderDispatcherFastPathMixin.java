package org.aurora.borealium.mixin.p2beopt;

import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;
import org.aurora.borealium.beopt.BlockEntityFastPathConfig;
import org.aurora.borealium.beopt.BlockEntityStateCacheHelper;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Reuses cached static render states for closed chests, closed shulker boxes, and resting bells
 * in {@link BlockEntityRenderDispatcher#tryExtractRenderState}, avoiding per-frame
 * {@code Vec3}/{@code BlockEntityRenderState}/{@code DoubleBlockCombiner}/{@code BrightnessCombiner}
 * allocations and neighbor chunk lookups.
 *
 * <p>Priority {@code 1100} ensures culling hooks (such as {@code entityculling} or Borealium's
 * {@code t8.BlockEntityRenderDispatcherMixin}) run first. Automatically stands down in
 * {@code BorealiumMixinPlugin} when {@code obe}, {@code betterblockentities}, {@code bbe},
 * {@code enhancedblockentities}, {@code ebe}, {@code ebe-reloaded}, or {@code fastchest} is
 * loaded.</p>
 */
@Mixin(value = BlockEntityRenderDispatcher.class, priority = 1100, remap = false)
public abstract class BlockEntityRenderDispatcherFastPathMixin {

    @Shadow
    private Vec3 cameraPos;

    @Shadow
    public abstract <E extends BlockEntity, S extends BlockEntityRenderState> BlockEntityRenderer<E, S> getRenderer(
            E blockEntity
    );

    @Inject(
            method = "tryExtractRenderState(Lnet/minecraft/world/level/block/entity/BlockEntity;FLnet/minecraft/client/renderer/feature/ModelFeatureRenderer$CrumblingOverlay;Z)Lnet/minecraft/client/renderer/blockentity/state/BlockEntityRenderState;",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private <E extends BlockEntity, S extends BlockEntityRenderState> void borealium$fastExtractStaticBlockEntity(
            E blockEntity,
            float partialTick,
            ModelFeatureRenderer.CrumblingOverlay crumblingOverlay,
            boolean renderOffScreen,
            CallbackInfoReturnable<S> cir
    ) {
        if (!BlockEntityFastPathConfig.isEnabled()
                || renderOffScreen
                || crumblingOverlay != null
                || blockEntity == null) {
            return;
        }
        Vec3 cam = this.cameraPos;
        if (cam == null) {
            return;
        }
        BlockEntityRenderer<E, S> renderer = this.getRenderer(blockEntity);
        if (renderer == null) {
            return;
        }
        if (!blockEntity.hasLevel() || !blockEntity.getType().isValid(blockEntity.getBlockState())) {
            return;
        }
        Object result = BlockEntityStateCacheHelper.tryExtractFast(renderer, blockEntity, cam);
        if (result == BlockEntityStateCacheHelper.FALLTHROUGH_SENTINEL) {
            return;
        }
        if (result == BlockEntityStateCacheHelper.CULLED_SENTINEL) {
            cir.setReturnValue(null);
            return;
        }
        @SuppressWarnings("unchecked")
        S typed = (S) result;
        cir.setReturnValue(typed);
    }

    @Inject(
            method = "onResourceManagerReload(Lnet/minecraft/server/packs/resources/ResourceManager;)V",
            at = @At("TAIL"),
            require = 0
    )
    private void borealium$invalidateBeCacheOnReload(ResourceManager resourceManager, CallbackInfo ci) {
        BlockEntityFastPathConfig.invalidateAll();
    }
}
