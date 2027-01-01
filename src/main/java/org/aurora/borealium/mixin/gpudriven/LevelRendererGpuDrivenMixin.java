package org.aurora.borealium.mixin.gpudriven;

import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.aurora.borealium.gpudriven.GpuDrivenTerrainController;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Runs at {@code priority = 950} (strictly after {@code LevelRendererHiZFlushMixin} at 900) as a
 * frame-end safety net clearing GPU-driven frame state and invalidating Hi-Z history if opaque
 * terrain draw was skipped during this frame (e.g. minimized window or non-world frame).
 */
@Mixin(value = LevelRenderer.class, priority = 950, remap = false)
public abstract class LevelRendererGpuDrivenMixin {
    @Inject(method = "render", at = @At("TAIL"), require = 0)
    private void gpudriven$onEndWorldRender(
            GraphicsResourceAllocator allocator,
            boolean renderBlockOutline,
            CameraRenderState cameraRenderState,
            GpuBufferSlice fogBuffer,
            Vector4f fogColor,
            boolean renderSky,
            boolean renderClouds,
            CallbackInfo ci
    ) {
        GpuDrivenTerrainController.onEndWorldRender(cameraRenderState);
    }
}
