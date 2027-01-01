package org.aurora.borealium.mixin.cpuopt;

import net.caffeinemc.mods.sodium.client.render.chunk.compile.pipeline.BlockRenderer;
import net.caffeinemc.mods.sodium.client.render.model.AbstractBlockRenderContext;
import net.caffeinemc.mods.sodium.client.services.PlatformModelEmitter;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import org.aurora.borealium.api.BorealiumServices;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Predicate;

/**
 * Eliminates the two per-block capturing method-reference allocations ({@code this::isFaceCulled}
 * and {@code this::bufferDefaultModel}) in Sodium's {@code BlockRenderer.renderModel(...)}.
 *
 * <p>Each chunk-meshing worker owns its own {@code BlockRenderer} instance, so caching both
 * bound callbacks as {@code @Unique} instance fields is 100% thread-local and race-free across
 * parallel chunk-meshing workers. Verified identical against Sodium 0.9.2 and 0.9.4.</p>
 */
@Mixin(value = BlockRenderer.class, remap = false)
public abstract class BlockRendererAllocCacheMixin extends AbstractBlockRenderContext {

    @Unique
    private Predicate<Direction> borealium$cullPredicate;

    @Unique
    private PlatformModelEmitter.Bufferer borealium$bufferer;

    @Inject(
            method = "<init>(Lnet/caffeinemc/mods/sodium/client/model/color/ColorProviderRegistry;Lnet/caffeinemc/mods/sodium/client/model/light/LightPipelineProvider;)V",
            at = @At("RETURN"),
            require = 0
    )
    private void borealium$initCachedCallbacks(CallbackInfo ci) {
        this.borealium$cullPredicate = this::isFaceCulled;
        this.borealium$bufferer = this::bufferDefaultModel;
    }

    @Inject(
            method = "renderModel(Lnet/minecraft/client/renderer/block/dispatch/BlockStateModel;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/BlockPos;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/caffeinemc/mods/sodium/client/services/PlatformModelEmitter;getInstance()Lnet/caffeinemc/mods/sodium/client/services/PlatformModelEmitter;"
            ),
            cancellable = true,
            require = 0
    )
    private void borealium$emitModelWithCachedCallbacks(
            BlockStateModel model,
            BlockState state,
            BlockPos pos,
            BlockPos origin,
            CallbackInfo ci) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENABLED) == 0) {
            return;
        }
        Predicate<Direction> cull = this.borealium$cullPredicate;
        if (cull == null) {
            cull = this::isFaceCulled;
            this.borealium$cullPredicate = cull;
        }
        PlatformModelEmitter.Bufferer bufferer = this.borealium$bufferer;
        if (bufferer == null) {
            bufferer = this::bufferDefaultModel;
            this.borealium$bufferer = bufferer;
        }
        try {
            PlatformModelEmitter.getInstance().emitModel(
                    model,
                    cull,
                    this.getForEmitting(),
                    this.random,
                    this.level,
                    pos,
                    state,
                    bufferer);
        } finally {
            this.forceOpaque = false;
        }
        ci.cancel();
    }
}
