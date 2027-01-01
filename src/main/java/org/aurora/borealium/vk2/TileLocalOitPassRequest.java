package org.aurora.borealium.vk2;

import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;

/**
 * Reusable zero-allocation request carrier handed from {@code LevelRendererOitOptMixin} to
 * {@code VulkanCommandEncoderVk2Mixin} immediately before
 * {@code OitRenderPassProvider.createRenderPass(OitStage.ACCUMULATE, ...)}.
 */
public final class TileLocalOitPassRequest {
    private VulkanGpuTextureView mainColorView;
    private VulkanGpuTextureView mainDepthView;
    private VulkanGpuTextureView coeff0View;
    private VulkanGpuTextureView coeff1View;
    private VulkanGpuSampler nearestClampSampler;
    private long unusedAccumulateImage;
    private long depthBoundsCulledImage;
    private int width;
    private int height;

    public TileLocalOitPassRequest() {}

    public TileLocalOitPassRequest(
            VulkanGpuTextureView mainColorView,
            VulkanGpuTextureView mainDepthView,
            VulkanGpuTextureView coeff0View,
            VulkanGpuTextureView coeff1View,
            VulkanGpuSampler nearestClampSampler,
            long unusedAccumulateImage,
            long depthBoundsCulledImage,
            int width,
            int height) {
        set(mainColorView, mainDepthView, coeff0View, coeff1View, nearestClampSampler,
                unusedAccumulateImage, depthBoundsCulledImage, width, height);
    }

    public TileLocalOitPassRequest set(
            VulkanGpuTextureView mainColorView,
            VulkanGpuTextureView mainDepthView,
            VulkanGpuTextureView coeff0View,
            VulkanGpuTextureView coeff1View,
            VulkanGpuSampler nearestClampSampler,
            long unusedAccumulateImage,
            long depthBoundsCulledImage,
            int width,
            int height) {
        this.mainColorView = mainColorView;
        this.mainDepthView = mainDepthView;
        this.coeff0View = coeff0View;
        this.coeff1View = coeff1View;
        this.nearestClampSampler = nearestClampSampler;
        this.unusedAccumulateImage = unusedAccumulateImage;
        this.depthBoundsCulledImage = depthBoundsCulledImage;
        this.width = width;
        this.height = height;
        return this;
    }

    public void clear() {
        this.mainColorView = null;
        this.mainDepthView = null;
        this.coeff0View = null;
        this.coeff1View = null;
        this.nearestClampSampler = null;
        this.unusedAccumulateImage = 0L;
        this.depthBoundsCulledImage = 0L;
        this.width = 0;
        this.height = 0;
    }

    public VulkanGpuTextureView mainColorView() {
        return mainColorView;
    }

    public VulkanGpuTextureView mainDepthView() {
        return mainDepthView;
    }

    public VulkanGpuTextureView coeff0View() {
        return coeff0View;
    }

    public VulkanGpuTextureView coeff1View() {
        return coeff1View;
    }

    public VulkanGpuSampler nearestClampSampler() {
        return nearestClampSampler;
    }

    public long unusedAccumulateImage() {
        return unusedAccumulateImage;
    }

    public long depthBoundsCulledImage() {
        return depthBoundsCulledImage;
    }

    public int width() {
        return width;
    }

    public int height() {
        return height;
    }
}
