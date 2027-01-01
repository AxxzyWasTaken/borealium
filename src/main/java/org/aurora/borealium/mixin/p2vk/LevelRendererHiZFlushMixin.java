package org.aurora.borealium.mixin.p2vk;

import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.device.GpuDevice;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.aurora.borealium.gpudriven.GpuDrivenTerrainController;
import org.aurora.borealium.vk.VulkanHiZController;
import org.aurora.borealium.vk2.VulkanCommandEncoderVk2Access;
import org.aurora.borealium.vk2.VulkanEncoderResolver;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Runs at {@code priority = 900} so {@code main.depth} and any pending clears or attachment
 * writes are flushed and visible to {@code STAGE_COMPUTE_SHADER} if legacy T6 Hi-Z or an
 * end-of-frame GPU Hi-Z build has pending work (GPU-driven terrain now builds its opaque-only
 * Hi-Z pyramid synchronously mid-frame, so this is a fast no-op in steady state).
 */
@Mixin(value = LevelRenderer.class, priority = 900, remap = false)
public abstract class LevelRendererHiZFlushMixin {
    @Inject(method = "render", at = @At("TAIL"), require = 0)
    private void borealium$flushDepthBeforeHiZCompute(
            GraphicsResourceAllocator allocator,
            boolean renderBlockOutline,
            CameraRenderState cameraRenderState,
            GpuBufferSlice fogBuffer,
            Vector4f fogColor,
            boolean renderSky,
            boolean renderClouds,
            CallbackInfo ci) {
        if (!VulkanHiZController.hasPendingWork() && !GpuDrivenTerrainController.hasPendingHiZBuild()) {
            return;
        }
        GpuDevice device = RenderSystem.getDevice();
        if (device == null) {
            return;
        }
        VulkanCommandEncoderVk2Access access =
                VulkanEncoderResolver.unwrap(device.createCommandEncoder());
        if (access != null) {
            access.vk2$flushBeforeCompute();
        }
    }
}
