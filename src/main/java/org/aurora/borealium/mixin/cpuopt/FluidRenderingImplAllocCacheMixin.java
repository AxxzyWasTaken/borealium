package org.aurora.borealium.mixin.cpuopt;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.fabricmc.fabric.api.client.render.fluid.v1.FluidRenderHandler;
import net.fabricmc.fabric.api.client.render.fluid.v1.FluidRendering;
import net.fabricmc.fabric.impl.client.rendering.fluid.FluidRenderingImpl;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.cpuopt.FluidRenderScopedCache;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Eliminates per-fluid-block {@link ScopedValue.Carrier}, capturing {@link Runnable}, and
 * {@code CallbackInfo} allocations in Fabric API's static {@code FluidRenderingImpl.render},
 * {@code renderDefault}, and {@code renderVanillaDefault} using MixinExtras {@code @WrapMethod}.
 *
 * <p>Strictly thread-local for safe concurrent chunk meshing. If an inner {@code render} call
 * falls through to Fabric's original implementation (e.g., master toggle flipped off mid-call
 * or {@code defaultRenderer == null}), any outer thread-local binding is temporarily suspended
 * and restored in {@code finally} so {@code renderDefault} never dispatches to the wrong outer
 * renderer.</p>
 */
@Mixin(value = FluidRenderingImpl.class, remap = false)
public abstract class FluidRenderingImplAllocCacheMixin {

    @WrapMethod(
            method = "render(Lnet/minecraft/client/renderer/block/FluidRenderer;Lnet/fabricmc/fabric/api/client/render/fluid/v1/FluidRenderHandler;Lnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;Lnet/minecraft/client/renderer/block/FluidRenderer$Output;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/material/FluidState;Lnet/fabricmc/fabric/api/client/render/fluid/v1/FluidRendering$DefaultRenderer;)V",
            require = 0
    )
    private static void borealium$renderWithoutScopedCarrierAlloc(
            FluidRenderer renderer,
            FluidRenderHandler handler,
            BlockAndTintGetter view,
            BlockPos pos,
            FluidRenderer.Output output,
            BlockState blockState,
            FluidState fluidState,
            FluidRendering.DefaultRenderer defaultRenderer,
            Operation<Void> original) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENABLED) == 0
                || defaultRenderer == null) {
            FluidRendering.DefaultRenderer suspended = FluidRenderScopedCache.suspendActiveDefault();
            try {
                original.call(renderer, handler, view, pos, output, blockState, fluidState, defaultRenderer);
            } finally {
                FluidRenderScopedCache.restoreActiveDefault(suspended);
            }
            return;
        }
        FluidRenderScopedCache.renderWithDefault(
                renderer, handler, view, pos, output, blockState, fluidState, defaultRenderer);
    }

    @WrapMethod(
            method = "renderDefault(Lnet/minecraft/client/renderer/block/FluidRenderer;Lnet/fabricmc/fabric/api/client/render/fluid/v1/FluidRenderHandler;Lnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;Lnet/minecraft/client/renderer/block/FluidRenderer$Output;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/material/FluidState;)V",
            require = 0
    )
    private static void borealium$renderDefaultFromThreadSlot(
            FluidRenderer renderer,
            FluidRenderHandler handler,
            BlockAndTintGetter view,
            BlockPos pos,
            FluidRenderer.Output output,
            BlockState blockState,
            FluidState fluidState,
            Operation<Void> original) {
        if (!FluidRenderScopedCache.tryRenderActiveDefault(
                renderer, handler, view, pos, output, blockState, fluidState)) {
            original.call(renderer, handler, view, pos, output, blockState, fluidState);
        }
    }

    @WrapMethod(
            method = "renderVanillaDefault(Lnet/minecraft/client/renderer/block/FluidRenderer;Lnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;Lnet/minecraft/client/renderer/block/FluidRenderer$Output;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/material/FluidState;)V",
            require = 0
    )
    private static void borealium$renderVanillaDefaultCached(
            FluidRenderer renderer,
            BlockAndTintGetter view,
            BlockPos pos,
            FluidRenderer.Output output,
            BlockState blockState,
            FluidState fluidState,
            Operation<Void> original) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENABLED) == 0) {
            original.call(renderer, view, pos, output, blockState, fluidState);
            return;
        }
        FluidRenderScopedCache.renderVanillaDefaultCached(
                renderer, view, pos, output, blockState, fluidState);
    }
}
