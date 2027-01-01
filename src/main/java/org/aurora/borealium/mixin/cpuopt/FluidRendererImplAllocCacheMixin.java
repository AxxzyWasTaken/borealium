package org.aurora.borealium.mixin.cpuopt;

import com.llamalad7.mixinextras.sugar.Local;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildBuffers;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.buffers.ChunkModelBuilder;
import net.caffeinemc.mods.sodium.client.render.chunk.translucent_sorting.TranslucentGeometryCollector;
import net.caffeinemc.mods.sodium.client.world.LevelSlice;
import net.caffeinemc.mods.sodium.fabric.render.FluidRendererImpl;
import net.fabricmc.fabric.api.client.render.fluid.v1.FluidRenderHandler;
import net.fabricmc.fabric.api.client.render.fluid.v1.FluidRendering;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.cpuopt.FluidRendererCompat;
import org.aurora.borealium.cpuopt.ReusableFluidOutput;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Eliminates the per-fluid-block capturing {@link FluidRenderer.Output} lambda allocation in
 * Sodium's {@code FluidRendererImpl.render(...)}.
 *
 * <p>Each chunk-meshing worker owns its own {@code FluidRendererImpl} instance, so the
 * {@link ReusableFluidOutput} field is strictly single-threaded per worker and always restores
 * / clears builder references in {@code finally} alongside {@code defaultContext.clear()}.</p>
 */
@Mixin(value = FluidRendererImpl.class, remap = false)
public abstract class FluidRendererImplAllocCacheMixin {

    @Shadow
    @Final
    private FluidRenderer fluidRenderer;

    @Unique
    private ReusableFluidOutput borealium$reusableOutput;

    @Unique
    private FluidRendering.DefaultRenderer borealium$defaultContext;

    @Inject(
            method = "<init>(Lnet/caffeinemc/mods/sodium/client/model/color/ColorProviderRegistry;Lnet/caffeinemc/mods/sodium/client/model/light/LightPipelineProvider;)V",
            at = @At("RETURN"),
            require = 0
    )
    private void borealium$initFluidOutputCache(CallbackInfo ci) {
        this.borealium$reusableOutput = new ReusableFluidOutput();
        this.borealium$defaultContext = FluidRendererCompat.getDefaultContext((FluidRendererImpl) (Object) this);
    }

    @Inject(
            method = "render(Lnet/caffeinemc/mods/sodium/client/world/LevelSlice;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/material/FluidState;Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/BlockPos;Lnet/caffeinemc/mods/sodium/client/render/chunk/translucent_sorting/TranslucentGeometryCollector;Lnet/caffeinemc/mods/sodium/client/render/chunk/compile/ChunkBuildBuffers;)V",
            at = @At(
                    value = "FIELD",
                    target = "Lnet/caffeinemc/mods/sodium/fabric/render/FluidRendererImpl;fluidRenderer:Lnet/minecraft/client/renderer/block/FluidRenderer;",
                    opcode = Opcodes.GETFIELD
            ),
            cancellable = true,
            require = 0
    )
    private void borealium$renderWithReusableOutput(
            LevelSlice level,
            BlockState blockState,
            FluidState fluidState,
            BlockPos blockPos,
            BlockPos offset,
            TranslucentGeometryCollector collector,
            ChunkBuildBuffers buffers,
            CallbackInfo ci,
            @Local ChunkModelBuilder meshBuilder,
            @Local FluidRenderHandler handler) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENABLED) == 0
                || !FluidRendererCompat.isAvailable()) {
            return;
        }
        FluidRendering.DefaultRenderer defaultCtx = this.borealium$defaultContext;
        if (defaultCtx == null) {
            defaultCtx = FluidRendererCompat.getDefaultContext((FluidRendererImpl) (Object) this);
            this.borealium$defaultContext = defaultCtx;
            if (defaultCtx == null) {
                return;
            }
        }
        ReusableFluidOutput output = this.borealium$reusableOutput;
        if (output == null) {
            output = new ReusableFluidOutput();
            this.borealium$reusableOutput = output;
        }
        ChunkModelBuilder prevBuilder = output.currentMeshBuilder();
        TranslucentGeometryCollector prevCollector = output.currentCollector();
        output.setUp(meshBuilder, collector);
        try {
            FluidRendering.render(
                    this.fluidRenderer,
                    handler,
                    level,
                    blockPos,
                    output,
                    blockState,
                    fluidState,
                    defaultCtx);
        } finally {
            output.restore(prevBuilder, prevCollector);
            FluidRendererCompat.clearDefaultContext(defaultCtx);
        }
        ci.cancel();
    }
}
