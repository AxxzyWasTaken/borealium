package org.aurora.borealium.mixin.cpuopt;

import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.cpuopt.RendererLookupCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Map;

/**
 * Replaces repeated interface-dispatched {@code Map.get} lookups in
 * {@link BlockEntityRenderDispatcher} with lock-free open-addressed identity lookups,
 * rebuilding automatically on {@link #onResourceManagerReload(ResourceManager)} or map changes.
 *
 * <p>Automatically stands down in {@code BorealiumMixinPlugin} when {@code badoptimizations}
 * or {@code blindspot} is installed.</p>
 */
@Mixin(BlockEntityRenderDispatcher.class)
public abstract class BlockEntityRenderDispatcherCacheMixin {

    @Shadow
    private Map<BlockEntityType<?>, BlockEntityRenderer<?, ?>> renderers;

    @Unique
    private final RendererLookupCache<BlockEntityType<?>, BlockEntityRenderer<?, ?>> borealium$rendererCache =
            new RendererLookupCache<>();

    @SuppressWarnings("unchecked")
    @Inject(
            method = "getRenderer(Lnet/minecraft/world/level/block/entity/BlockEntity;)Lnet/minecraft/client/renderer/blockentity/BlockEntityRenderer;",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private <E extends BlockEntity, S extends BlockEntityRenderState> void borealium$fastGetRendererForBlockEntity(
            E blockEntity,
            CallbackInfoReturnable<BlockEntityRenderer<E, S>> cir) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENABLED) == 0 || blockEntity == null) {
            return;
        }
        cir.setReturnValue((BlockEntityRenderer<E, S>)
                this.borealium$rendererCache.get(this.renderers, blockEntity.getType()));
    }

    @SuppressWarnings("unchecked")
    @Inject(
            method = "getRenderer(Lnet/minecraft/client/renderer/blockentity/state/BlockEntityRenderState;)Lnet/minecraft/client/renderer/blockentity/BlockEntityRenderer;",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private <E extends BlockEntity, S extends BlockEntityRenderState> void borealium$fastGetRendererForState(
            S state,
            CallbackInfoReturnable<BlockEntityRenderer<E, S>> cir) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENABLED) == 0 || state == null) {
            return;
        }
        cir.setReturnValue((BlockEntityRenderer<E, S>)
                this.borealium$rendererCache.get(this.renderers, state.blockEntityType));
    }

    @Inject(
            method = "onResourceManagerReload(Lnet/minecraft/server/packs/resources/ResourceManager;)V",
            at = @At("TAIL"),
            require = 0
    )
    private void borealium$rebuildOnReload(ResourceManager resourceManager, CallbackInfo ci) {
        this.borealium$rendererCache.rebuildFrom(this.renderers);
    }
}
