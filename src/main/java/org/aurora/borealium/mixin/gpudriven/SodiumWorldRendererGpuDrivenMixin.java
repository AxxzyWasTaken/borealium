package org.aurora.borealium.mixin.gpudriven;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.viewport.Viewport;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.client.renderer.oit.OitStage;
import org.aurora.borealium.gpudriven.GpuDrivenTerrainController;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Captures per-frame camera orientation, exact chunk projection/modelView matrices, world unload
 * transitions, and the exact post-opaque-terrain boundary ({@code ChunkSectionLayerGroup.OPAQUE})
 * where Borealium captures pure opaque-only depth into the Hi-Z pyramid and executes Phase 2
 * indirect compute re-testing + disoccluded draws before entities or translucents render.
 */
@Mixin(value = SodiumWorldRenderer.class, remap = false)
public abstract class SodiumWorldRendererGpuDrivenMixin {
    @Shadow
    private FogParameters lastFogParameters;

    @Shadow
    public abstract void renderLayer(
            ChunkRenderMatrices matrices,
            TerrainRenderPass pass,
            double x,
            double y,
            double z,
            FogParameters fogParameters,
            GpuSampler sampler,
            RenderPass renderPass,
            OitStage oitStage
    );

    @Inject(method = "setupTerrain", at = @At("HEAD"), require = 0)
    private void gpudriven$onSetupTerrain(
            Camera camera,
            Viewport viewport,
            FogParameters fogParameters,
            boolean spectator,
            boolean captureFrustum,
            Matrix4f cullMatrix,
            CallbackInfo ci
    ) {
        GpuDrivenTerrainController.onSetupTerrain(camera, captureFrustum);
    }

    @Inject(method = "prepareChunkRendering", at = @At("HEAD"), require = 0)
    private void gpudriven$onPrepareChunkRendering(
            ChunkRenderMatrices matrices,
            double x,
            double y,
            double z,
            CallbackInfo ci
    ) {
        GpuDrivenTerrainController.onPrepareChunkRendering(matrices, x, y, z);
    }

    @Inject(method = "drawChunkLayer", at = @At("TAIL"), require = 0)
    private void gpudriven$onOpaqueLayerComplete(
            RenderPass renderPass,
            ChunkSectionLayerGroup group,
            ChunkRenderMatrices matrices,
            double x,
            double y,
            double z,
            GpuSampler sampler,
            OitStage oitStage,
            CallbackInfo ci
    ) {
        if (group != ChunkSectionLayerGroup.OPAQUE
                || oitStage != null
                || !GpuDrivenTerrainController.isFrameActive()) {
            return;
        }
        if (GpuDrivenTerrainController.onOpaqueTerrainPhase1Complete()) {
            try {
                this.renderLayer(
                        matrices,
                        DefaultTerrainRenderPasses.SOLID,
                        x, y, z,
                        this.lastFogParameters,
                        sampler,
                        renderPass,
                        oitStage
                );
                this.renderLayer(
                        matrices,
                        DefaultTerrainRenderPasses.CUTOUT,
                        x, y, z,
                        this.lastFogParameters,
                        sampler,
                        renderPass,
                        oitStage
                );
            } finally {
                GpuDrivenTerrainController.onOpaqueTerrainPhase2Complete();
            }
        }
    }

    @Inject(method = "unloadLevel", at = @At("HEAD"), require = 0)
    private void gpudriven$onUnloadLevel(CallbackInfo ci) {
        GpuDrivenTerrainController.onWorldUnload();
    }
}
