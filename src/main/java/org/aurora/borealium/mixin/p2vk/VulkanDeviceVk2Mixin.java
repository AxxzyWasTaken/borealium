package org.aurora.borealium.mixin.p2vk;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanInstance;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.checkpoints.CheckpointExtension;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import org.aurora.borealium.renderopt.TileLocalOitCaps;
import org.aurora.borealium.vk2.DirectUmaBufferAccess;
import org.aurora.borealium.vk2.DirectUmaUploads;
import org.aurora.borealium.vk2.HoneykrispGpuDetector;
import org.aurora.borealium.vk2.TexelBufferViewCache;
import org.aurora.borealium.vk2.TileLocalOitRuntime;
import org.aurora.borealium.vk2.VulkanDeviceVk2Access;
import org.aurora.borealium.vk2.VulkanFastPathConfig;
import org.aurora.borealium.vk2.VulkanQueueSync;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDevice;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.ByteBuffer;
import java.util.function.Supplier;

/**
 * Captures the physical GPU's {@code vendorID} and {@code VK_EXT_mesh_shader} status
 * during {@code VulkanDevice} initialization, owns the per-device
 * {@link TexelBufferViewCache}, and destroys all cached {@code VkBufferView} handles
 * before {@code vkDestroyDevice}.
 */
@Mixin(value = VulkanDevice.class, remap = false)
public abstract class VulkanDeviceVk2Mixin implements VulkanDeviceVk2Access {
    @Shadow
    @Final
    private VkDevice vkDevice;

    @Shadow
    @Final
    private DeviceInfo deviceInfo;

    @Unique
    private int vk2$vendorId;

    @Unique
    private long vk2$minUniformBufferOffsetAlignment = DirectUmaUploads.MIN_SLOT_ALIGNMENT;

    @Unique
    private long vk2$minTexelBufferOffsetAlignment = DirectUmaUploads.MIN_SLOT_ALIGNMENT;

    @Unique
    private boolean vk2$meshShaderEnabled;

    @Unique
    private TexelBufferViewCache vk2$bufferViewCache;

    @Unique
    private TileLocalOitRuntime vk2$tileLocalOitRuntime;

    @Inject(
            method = "<init>",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanPhysicalDevice;close()V"
            ),
            require = 0
    )
    private void borealium$capturePhysicalDeviceProps(
            VulkanInstance instance,
            VulkanPhysicalDevice physicalDevice,
            FeatureSet features,
            VkDevice vkDevice,
            long vma,
            CheckpointExtension checkpointExtension,
            CallbackInfo ci) {
        if (physicalDevice != null && physicalDevice.vkPhysicalDeviceProperties() != null) {
            this.vk2$vendorId = physicalDevice.vkPhysicalDeviceProperties().vendorID();
            long uboAlign = physicalDevice.vkPhysicalDeviceProperties().limits().minUniformBufferOffsetAlignment();
            long texelAlign = physicalDevice.vkPhysicalDeviceProperties().limits().minTexelBufferOffsetAlignment();
            this.vk2$minUniformBufferOffsetAlignment = DirectUmaUploads.computeSlotAlignment(uboAlign);
            this.vk2$minTexelBufferOffsetAlignment = DirectUmaUploads.computeSlotAlignment(texelAlign);
            HoneykrispGpuDetector.recordActiveDeviceVendorId(this.vk2$vendorId);
        }
        if (this.deviceInfo != null) {
            this.vk2$meshShaderEnabled = HoneykrispGpuDetector.hasMeshShaderExtension(
                    this.deviceInfo.underlyingExtensions());
        }
        boolean debugCallbacks = false;
        if (instance != null) {
            if (instance.debug() != null && instance.debug().enabled()) {
                debugCallbacks = true;
            } else if (instance.getEnabledExtensions() != null
                    && (instance.getEnabledExtensions().contains("VK_EXT_debug_utils")
                        || instance.getEnabledExtensions().contains("VK_EXT_debug_report"))) {
                debugCallbacks = true;
            }
        }
        VulkanFastPathConfig.vulkanDebugCallbackActive = debugCallbacks;
        this.vk2$bufferViewCache = new TexelBufferViewCache();
        TileLocalOitCaps.onVulkanDeviceInitialized(vkDevice, physicalDevice, features);
        this.vk2$tileLocalOitRuntime = new TileLocalOitRuntime((VulkanDevice) (Object) this);
    }

    @Inject(method = "close", at = @At("HEAD"), require = 1)
    private void borealium$destroyCachedBufferViews(CallbackInfo ci) {
        // Drain and shut down all async present threads BEFORE encoder/device teardown.
        VulkanQueueSync.shutdownAllAsyncPresents();
        if (this.vk2$bufferViewCache != null && this.vkDevice != null) {
            this.vk2$bufferViewCache.destroyAll(
                    view -> VK10.vkDestroyBufferView(this.vkDevice, view, null));
        }
    }

    @Inject(
            method = "close",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/util/vma/Vma;vmaDestroyAllocator(J)V"
            ),
            require = 0
    )
    private void borealium$destroyTileLocalOitRuntimeBeforeVmaDestroy(CallbackInfo ci) {
        if (this.vk2$tileLocalOitRuntime != null) {
            this.vk2$tileLocalOitRuntime.destroy();
            this.vk2$tileLocalOitRuntime = null;
        }
        TileLocalOitCaps.onDeviceClosed();
    }

    @Override
    public int vk2$vendorId() {
        return this.vk2$vendorId;
    }

    @Override
    public boolean vk2$meshShaderEnabled() {
        return this.vk2$meshShaderEnabled;
    }

    @Override
    public TexelBufferViewCache vk2$bufferViewCache() {
        if (this.vk2$bufferViewCache == null) {
            this.vk2$bufferViewCache = new TexelBufferViewCache();
        }
        return this.vk2$bufferViewCache;
    }

    @Override
    public void vk2$invalidateBufferViews(long vkBuffer) {
        if (this.vk2$bufferViewCache != null && this.vkDevice != null) {
            this.vk2$bufferViewCache.invalidateBuffer(
                    vkBuffer,
                    view -> VK10.vkDestroyBufferView(this.vkDevice, view, null));
        }
    }

    @Override
    public TileLocalOitRuntime vk2$tileLocalOitRuntime() {
        return this.vk2$tileLocalOitRuntime;
    }

    @Inject(
            method = "createBuffer(Ljava/util/function/Supplier;ILjava/nio/ByteBuffer;)Lcom/mojang/renderpearl/api/buffers/GpuBuffer;",
            at = @At("RETURN"),
            require = 0
    )
    private void borealium$markInitialDataBuffer(
            Supplier<String> label,
            int usage,
            ByteBuffer data,
            CallbackInfoReturnable<GpuBuffer> cir) {
        if (cir != null && cir.getReturnValue() instanceof DirectUmaBufferAccess acc) {
            acc.vk2$markBaseBufferInitialized();
        }
    }

    @Override
    public long vk2$minUniformBufferOffsetAlignment() {
        return this.vk2$minUniformBufferOffsetAlignment;
    }

    @Override
    public long vk2$minTexelBufferOffsetAlignment() {
        return this.vk2$minTexelBufferOffsetAlignment;
    }
}
