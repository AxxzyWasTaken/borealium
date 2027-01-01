package org.aurora.borealium.mixin.p2vk;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.device.SurfaceException;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanUtils;
import it.unimi.dsi.fastutil.longs.LongList;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.vk2.AdaptiveInFlightPolicy;
import org.aurora.borealium.vk2.AsyncPresentQueue;
import org.aurora.borealium.vk2.DirectSwapchain;
import org.aurora.borealium.vk2.DirectSwapchainPolicy;
import org.aurora.borealium.vk2.DirectSwapchainSurfaceAccess;
import org.aurora.borealium.vk2.ScopedBarrierTracker;
import org.aurora.borealium.vk2.VulkanCommandEncoderVk2Access;
import org.aurora.borealium.vk2.VulkanCoreDispatch;
import org.aurora.borealium.vk2.VulkanEncoderResolver;
import org.aurora.borealium.vk2.VulkanFastPathConfig;
import org.aurora.borealium.vk2.VulkanQueueSync;
import org.aurora.borealium.vk2.WaylandPresentPolicy;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VKCapabilitiesDevice;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSurfaceCapabilitiesKHR;
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.LongBuffer;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Optimizes {@code VulkanGpuSurface.blitFromTexture()} synchronization:
 * <ul>
 *   <li>Flushes any pending deferred clear on the source texture and emits a narrow
 *       {@code ATTACHMENT -> BLIT} barrier in the main CB before the swapchain blit.</li>
 *   <li>Narrows {@code acquireSemaphore} wait and {@code presentSemaphore} signal stages
 *       from {@code ALL_COMMANDS}/{@code TRANSFER} to {@code STAGE_BLIT}.</li>
 *   <li>Aligns swapchain layout transitions to {@code STAGE_BLIT} (pre-blit) and
 *       {@code STAGE_BLIT -> STAGE_BLIT} (post-blit to {@code PRESENT_SRC_KHR}, keeping the
 *       layout transition strictly within the {@code STAGE_BLIT} present semaphore signal scope).</li>
 *   <li>Eliminates the redundant {@code TRANSFER -> ALL_COMMANDS} tail
 *       {@code VkMemoryBarrier2} in standalone mode, or narrows it to a pure execution-only WAR
 *       dependency ({@code srcAccessMask=0, dstAccessMask=0}, keeping {@code TRANSFER -> ALL_COMMANDS})
 *       under Polydium so Frame N blit/copy reads strictly precede Frame N+1 writes with zero
 *       cache flush/invalidate overhead even when {@code VulkanDeferral.persistLayouts()} is false.</li>
 * </ul>
 */
@Mixin(value = VulkanGpuSurface.class, remap = false)
public abstract class VulkanGpuSurfaceVk2Mixin implements DirectSwapchainSurfaceAccess {
    @Shadow
    @Final
    private VulkanDevice device;

    @Shadow
    @Final
    private VkQueue presentQueue;

    @Shadow
    @Final
    private int swapchainImageFormat;

    @Shadow
    private int swapchainWidth;

    @Shadow
    private int swapchainHeight;

    @Shadow
    @Final
    private LongList swapchainImages;

    @Shadow
    @Final
    private long[] acquireSemaphores;

    @Shadow
    private int currentAcquireSemaphore;

    @Shadow
    private long swapchain;

    @Shadow
    private long[] presentSemaphores;

    @Shadow
    private int currentImageIndex;

    @Shadow
    private SurfaceException eatenException;

    @Shadow
    private boolean swapchainSuboptimal;

    @Shadow
    private boolean swapchainOutOfDate;

    // Above the instance fields on purpose, see MixinInitializerMergeTest.
    @Unique
    private static final boolean VK2_POLYDIUM_FORCE_LEGACY =
            Boolean.getBoolean("polydium.vulkan.legacyRenderPasses");

    @Unique
    private GpuSurface.PresentMode vk2$configuringPresentMode = null;

    @Unique
    private GpuSurface.PresentMode vk2$activePresentMode = null;

    @Unique
    private int vk2$configuringCapsMin = 0;

    @Unique
    private int vk2$configuringCapsMax = 0;

    @Unique
    private AsyncPresentQueue vk2$asyncPresent = null;

    /** What direct-to-swapchain rendering needs on top of the blit's transfer destination usage. */
    @Unique
    private static final int VK2_DIRECT_USAGE =
            VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT;

    @Unique
    private int vk2$supportedUsage = 0;

    @Unique
    private boolean vk2$directUsage = false;

    /** Attachment views of the swapchain images, {@code null} until the first direct frame needs one. */
    @Unique
    private long[] vk2$swapchainViews;

    /** A direct frame already waited for the acquire semaphore, so the blit must not do it again. */
    @Unique
    private boolean vk2$acquireWaitDone = false;

    @Unique
    private static boolean vk2$polydiumOwnsPresentThread() {
        // Under Polydium additive coexistence, Polydium's lock-free PresentThread and
        // MixinVulkanGpuSurfacePresentThread remain active and own deferred acquire,
        // spare uncapped swapchain image count, and off-thread submit+present handoff.
        return ModCompatMatrix.hasPolydiumSafe();
    }

    @Unique
    private void vk2$applyAsyncPresentResult(int vkResult) {
        if (vkResult == VK10.VK_SUCCESS) {
            return;
        }
        if (vkResult == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR) {
            this.swapchainSuboptimal = true;
            this.swapchainOutOfDate = true;
            if (this.eatenException == null) {
                this.eatenException = new SurfaceException("Failed to present image, swapchain out of date");
            }
        } else if (vkResult == KHRSurface.VK_ERROR_SURFACE_LOST_KHR) {
            this.swapchainSuboptimal = true;
            this.swapchainOutOfDate = true;
            if (this.eatenException == null) {
                this.eatenException = new SurfaceException("Failed to present image, surface lost");
            }
        } else if (vkResult == KHRSwapchain.VK_SUBOPTIMAL_KHR) {
            this.swapchainSuboptimal = true;
        } else if (vkResult < 0) {
            VulkanUtils.crashIfFailure(this.device, vkResult, "Failed to present image");
        }
    }

    @ModifyConstant(method = "<init>", constant = @Constant(intValue = 2), require = 1)
    private static int borealium$widenAcquireSemaphores(int original) {
        return AdaptiveInFlightPolicy.startupAcquireSemaphoreCount();
    }

    @Inject(method = "destroySwapchain", at = @At("HEAD"), require = 1)
    private void borealium$drainAsyncPresentBeforeDestroySwapchain(CallbackInfo ci) {
        AdaptiveInFlightPolicy.clearSurfaceState();
        AsyncPresentQueue queue = this.vk2$asyncPresent;
        if (queue != null) {
            queue.drainAndAdvanceGeneration();
        }
    }

    @Inject(method = "<init>", at = @At("RETURN"), require = 1)
    private void borealium$publishSwapchainFormat(VulkanDevice device, long windowHandle, CallbackInfo ci) {
        DirectSwapchain.publishSwapchainFormat(this.swapchainImageFormat);
    }

    /** RenderPearl has just waited for the queue to go idle, so no submission uses the views. */
    @Inject(
            method = "destroySwapchain",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/KHRSwapchain;vkDestroySwapchainKHR(Lorg/lwjgl/vulkan/VkDevice;JLorg/lwjgl/vulkan/VkAllocationCallbacks;)V"
            ),
            require = 1
    )
    private void borealium$destroySwapchainViews(CallbackInfo ci) {
        long[] views = this.vk2$swapchainViews;
        this.vk2$swapchainViews = null;
        if (views != null) {
            for (long view : views) {
                if (view != 0L) {
                    VK10.vkDestroyImageView(this.device.vkDevice(), view, null);
                }
            }
        }
        this.vk2$directUsage = false;
    }

    @WrapOperation(
            method = "configure",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;imageUsage(I)Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;"
            ),
            require = 0
    )
    private VkSwapchainCreateInfoKHR borealium$addDirectRenderingUsage(
            VkSwapchainCreateInfoKHR createInfo,
            int usage,
            Operation<VkSwapchainCreateInfoKHR> original) {
        this.vk2$directUsage = DirectSwapchain.isConfigured()
                && (this.vk2$supportedUsage & VK2_DIRECT_USAGE) == VK2_DIRECT_USAGE;
        return original.call(createInfo, this.vk2$directUsage ? usage | VK2_DIRECT_USAGE : usage);
    }

    @Override
    public boolean vk2$directUsageSupported() {
        return this.vk2$directUsage;
    }

    @Override
    public int vk2$swapchainWidth() {
        return this.swapchainWidth;
    }

    @Override
    public int vk2$swapchainHeight() {
        return this.swapchainHeight;
    }

    @Override
    public long vk2$acquiredImage() {
        int index = this.currentImageIndex;
        return index >= 0 && index < this.swapchainImages.size() ? this.swapchainImages.getLong(index) : 0L;
    }

    @Override
    public long vk2$acquiredWaitSemaphore() {
        return this.acquireSemaphores[this.currentAcquireSemaphore];
    }

    @Override
    public long vk2$acquiredImageView() {
        long image = vk2$acquiredImage();
        if (image == 0L || !this.vk2$directUsage) {
            return 0L;
        }
        long[] views = this.vk2$swapchainViews;
        if (views == null) {
            views = new long[this.swapchainImages.size()];
            this.vk2$swapchainViews = views;
        }
        int index = this.currentImageIndex;
        long view = views[index];
        if (view != 0L) {
            return view;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageViewCreateInfo info = VkImageViewCreateInfo.calloc(stack)
                    .sType$Default()
                    .image(image)
                    .viewType(VK10.VK_IMAGE_VIEW_TYPE_2D)
                    .format(this.swapchainImageFormat);
            info.subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
            LongBuffer pView = stack.callocLong(1);
            if (VK10.vkCreateImageView(this.device.vkDevice(), info, null, pView) == VK10.VK_SUCCESS) {
                view = pView.get(0);
                views[index] = view;
            }
        }
        return view;
    }

    @Inject(method = "close", at = @At("HEAD"), require = 1)
    private void borealium$shutdownAsyncPresentOnClose(CallbackInfo ci) {
        this.vk2$activePresentMode = null;
        AdaptiveInFlightPolicy.clearSurfaceState();
        AsyncPresentQueue queue = this.vk2$asyncPresent;
        if (queue != null) {
            this.vk2$asyncPresent = null;
            queue.shutdown();
        }
    }

    @Inject(method = "configure", at = @At("HEAD"), require = 1)
    private void borealium$captureConfigurePresentMode(GpuSurface.Configuration configuration, CallbackInfo ci) {
        AsyncPresentQueue queue = this.vk2$asyncPresent;
        if (queue != null) {
            queue.drainAndAdvanceGeneration();
        }
        GpuSurface.PresentMode mode = configuration != null ? configuration.presentMode() : null;
        this.vk2$configuringPresentMode = mode;
        this.vk2$activePresentMode = mode;
        this.vk2$configuringCapsMin = 0;
        this.vk2$configuringCapsMax = 0;
        if (queue != null && !WaylandPresentPolicy.isUncappedMode(mode)) {
            this.vk2$asyncPresent = null;
            queue.shutdown();
        }
    }

    @Inject(method = "configure", at = @At("RETURN"), require = 1)
    private void borealium$clearConfigurePresentMode(GpuSurface.Configuration configuration, CallbackInfo ci) {
        this.vk2$configuringPresentMode = null;
        this.vk2$configuringCapsMin = 0;
        this.vk2$configuringCapsMax = 0;
        int imgCount = this.swapchainImages != null ? this.swapchainImages.size() : 0;
        int semCount = this.acquireSemaphores != null ? this.acquireSemaphores.length : 0;
        AdaptiveInFlightPolicy.updateSurfaceState(this.vk2$activePresentMode, imgCount, semCount);
    }

    @WrapOperation(
            method = "configure",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/KHRSurface;vkGetPhysicalDeviceSurfaceCapabilitiesKHR(Lorg/lwjgl/vulkan/VkPhysicalDevice;JLorg/lwjgl/vulkan/VkSurfaceCapabilitiesKHR;)I"
            ),
            require = 1
    )
    private int borealium$captureSurfaceCapabilities(
            VkPhysicalDevice physicalDevice,
            long surface,
            VkSurfaceCapabilitiesKHR caps,
            Operation<Integer> original) {
        int rc = original.call(physicalDevice, surface, caps);
        this.vk2$supportedUsage = rc >= 0 && caps != null ? caps.supportedUsageFlags() : 0;
        if (vk2$polydiumOwnsPresentThread()) {
            return rc;
        }
        if (rc >= 0 && caps != null) {
            this.vk2$configuringCapsMin = caps.minImageCount();
            this.vk2$configuringCapsMax = caps.maxImageCount();
        }
        return rc;
    }

    @WrapOperation(
            method = "configure",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;minImageCount(I)Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;"
            ),
            require = 1
    )
    private VkSwapchainCreateInfoKHR borealium$selectUncappedSwapchainImageCount(
            VkSwapchainCreateInfoKHR createInfo,
            int vanillaMinImageCount,
            Operation<VkSwapchainCreateInfoKHR> original) {
        if (vk2$polydiumOwnsPresentThread()) {
            // Let Polydium's MixinVulkanGpuSurfacePresentThread.polydium$spareUncappedImage manage
            // spare swapchain images without double-bumping minImageCount.
            return original.call(createInfo, vanillaMinImageCount);
        }
        boolean uncappedEnabled = VulkanFastPathConfig.isUncappedWaylandPresentEnabled();
        if (!uncappedEnabled
                || this.vk2$configuringCapsMin <= 0
                || !WaylandPresentPolicy.isUncappedMode(this.vk2$configuringPresentMode)) {
            // Preserve vanilla image count verbatim when disabled or in FIFO/VSync modes.
            return original.call(createInfo, vanillaMinImageCount);
        }
        int chosen = WaylandPresentPolicy.selectMinImageCount(
                this.vk2$configuringPresentMode,
                this.vk2$configuringCapsMin,
                this.vk2$configuringCapsMax,
                true);
        if (VulkanFastPathConfig.statsEnabled) {
            VulkanFastPathConfig.STAT_SWAPCHAIN_UNCAPPED_CONFIGS.incrementAndGet();
        }
        return original.call(createInfo, chosen);
    }

    @Inject(method = "isSuboptimal", at = @At("RETURN"), cancellable = true, require = 1)
    private void borealium$reflectAsyncSuboptimalStatus(CallbackInfoReturnable<Boolean> cir) {
        if (!cir.getReturnValueZ()) {
            AsyncPresentQueue queue = this.vk2$asyncPresent;
            if (queue != null && queue.isCurrentGenerationSuboptimalOrOutOfDate()) {
                cir.setReturnValue(true);
            }
        }
    }

    @Inject(method = "acquireNextTexture", at = @At("HEAD"), require = 1)
    private void borealium$drainAsyncPresentBeforeAcquire(CallbackInfo ci) {
        AsyncPresentQueue queue = this.vk2$asyncPresent;
        if (queue != null) {
            // Drain guarantees strict Vulkan external synchronization on VkSwapchainKHR between
            // vkQueuePresentKHR and vkAcquireNextImageKHR, and surfaces any async error cleanly.
            int rc = queue.drainAndConsumeStatus();
            if (rc != VK10.VK_SUCCESS) {
                vk2$applyAsyncPresentResult(rc);
            }
        }
    }

    @Inject(method = "present", at = @At("HEAD"), cancellable = true, require = 1)
    private void borealium$offloadPresentToAsyncThread(CallbackInfo ci) {
        if (vk2$polydiumOwnsPresentThread()) {
            // Polydium's lock-free PresentThread executes both vkQueueSubmit2 and vkQueuePresentKHR
            // off-thread with zero ReentrantLock contention; never double-offload.
            return;
        }
        if (this.swapchainOutOfDate || this.swapchain == 0L || this.presentQueue == null) {
            return;
        }
        int imgIdx = this.currentImageIndex;
        long[] sems = this.presentSemaphores;
        if (imgIdx < 0 || sems == null || imgIdx >= sems.length) {
            return;
        }

        // Only offload uncapped modes (IMMEDIATE / MAILBOX) so blocking FIFO compositor waits
        // never hold the per-VkQueue external-sync lock against render-thread submissions.
        boolean allowAsync = VulkanFastPathConfig.isAsyncSwapchainPresentEnabled()
                && WaylandPresentPolicy.isUncappedMode(this.vk2$activePresentMode);
        if (!allowAsync) {
            AsyncPresentQueue existing = this.vk2$asyncPresent;
            if (existing != null) {
                int prevRc = existing.drainAndConsumeStatus();
                this.vk2$asyncPresent = null;
                existing.shutdown();
                if (prevRc == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR
                        || prevRc == KHRSurface.VK_ERROR_SURFACE_LOST_KHR
                        || prevRc < 0) {
                    this.currentImageIndex = -1;
                    vk2$applyAsyncPresentResult(prevRc);
                    ci.cancel();
                    return;
                }
                if (prevRc == KHRSwapchain.VK_SUBOPTIMAL_KHR) {
                    this.swapchainSuboptimal = true;
                }
            }
            return;
        }

        AsyncPresentQueue queue = this.vk2$asyncPresent;
        if (queue == null || queue.isShutdown()) {
            queue = AsyncPresentQueue.createForVkQueue(this.presentQueue);
            this.vk2$asyncPresent = queue;
        }

        long sc = this.swapchain;
        long waitSem = sems[imgIdx];
        this.currentImageIndex = -1;
        int rc = queue.submitPresent(sc, waitSem, imgIdx);
        if (rc == VK10.VK_SUCCESS) {
            ci.cancel();
            return;
        }
        if (rc == AsyncPresentQueue.RESULT_QUEUE_SHUTDOWN) {
            // Queue shut down concurrently; fall back cleanly to synchronous present.
            this.currentImageIndex = imgIdx;
            return;
        }
        vk2$applyAsyncPresentResult(rc);
        ci.cancel();
    }

    @WrapOperation(
            method = "present",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/KHRSwapchain;vkQueuePresentKHR(Lorg/lwjgl/vulkan/VkQueue;Lorg/lwjgl/vulkan/VkPresentInfoKHR;)I"
            ),
            require = 1
    )
    private int borealium$syncSynchronousQueuePresent(
            VkQueue queue,
            VkPresentInfoKHR presentInfo,
            Operation<Integer> original) {
        if (queue == null
                || vk2$polydiumOwnsPresentThread()
                || !VulkanQueueSync.requiresQueueExternalSync()) {
            return original.call(queue, presentInfo);
        }
        ReentrantLock lock = VulkanQueueSync.lockForQueue(queue.address());
        lock.lock();
        try {
            return original.call(queue, presentInfo);
        } finally {
            lock.unlock();
        }
    }

    @Unique
    private boolean vk2$canUseSync2ScopedBarriers() {
        // Never inject 64-bit Sync2 stage bits (e.g. STAGE_BLIT = 1L << 34) or drop
        // post-blit memory barriers on Vulkan 1.2 legacy devices lacking Synchronization2
        // or dynamic rendering, or when Polydium forces legacy render passes/barriers
        // (-Dpolydium.vulkan.legacyRenderPasses=true), where legacy translators truncate
        // 64-bit stage masks to 32-bit int.
        if (!VulkanFastPathConfig.isScopedBarriersEnabled() || this.device == null) {
            return false;
        }
        if (vk2$polydiumOwnsPresentThread()) {
            if (VK2_POLYDIUM_FORCE_LEGACY) {
                return false;
            }
            // Polydium's MixinVulkanLegacyDevice enables VulkanSync.sync2 and dynamicRendering
            // strictly when VK_KHR_synchronization2 and VK_KHR_dynamic_rendering are enabled on
            // the logical VkDevice, which populates the KHR dispatch pointers in LWJGL caps.
            VKCapabilitiesDevice caps = this.device.vkDevice() != null
                    ? this.device.vkDevice().getCapabilities()
                    : null;
            return caps != null
                    && caps.vkCmdPipelineBarrier2KHR != 0L
                    && caps.vkCmdBeginRenderingKHR != 0L;
        }
        return VulkanCoreDispatch.hasSynchronization2(this.device.vkDevice())
                && VulkanCoreDispatch.hasDynamicRendering(this.device.vkDevice());
    }

    @Inject(method = "blitFromTexture", at = @At("HEAD"), cancellable = true, require = 1)
    private void borealium$flushSourceBeforeBlit(
            CommandEncoderBackend encoder,
            GpuTextureView view,
            CallbackInfo ci) {
        this.vk2$acquireWaitDone = false;
        VulkanCommandEncoderVk2Access access = VulkanEncoderResolver.unwrapBackend(encoder);
        long srcImage = 0L;
        if (view != null && view.texture() instanceof VulkanGpuTexture vkTex) {
            srcImage = vkTex.vkImage();
        }
        if (access != null && DirectSwapchain.isActive()) {
            if (DirectSwapchain.isMainColor(srcImage)) {
                // The frame already is in the swapchain image: no blit, only the hand-over.
                access.vk2$finishDirectFrame(this.presentSemaphores[this.currentImageIndex]);
                ci.cancel();
                return;
            }
            DirectSwapchain.reportUnexpectedAccess(DirectSwapchainPolicy.Fallback.PRESENT_SOURCE);
            access.vk2$finishDirectFrame(0L);
            this.vk2$acquireWaitDone = true;
        }
        if (this.swapchainOutOfDate || access == null) {
            return;
        }
        access.vk2$flushBeforeSwapchainBlit(srcImage);
    }

    @WrapOperation(
            method = "blitFromTexture",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VkImageMemoryBarrier2$Buffer;srcStageMask(J)Lorg/lwjgl/vulkan/VkImageMemoryBarrier2$Buffer;",
                    ordinal = 0
            ),
            require = 0
    )
    private VkImageMemoryBarrier2.Buffer borealium$narrowPreBlitSrcStage(
            VkImageMemoryBarrier2.Buffer instance,
            long stageMask,
            Operation<VkImageMemoryBarrier2.Buffer> original) {
        if (vk2$canUseSync2ScopedBarriers()) {
            // Match acquireSemaphore wait stage (STAGE_BLIT) for Sync2 ordering
            return original.call(instance, ScopedBarrierTracker.STAGE_BLIT);
        }
        return original.call(instance, stageMask);
    }

    @WrapOperation(
            method = "blitFromTexture",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VkImageMemoryBarrier2$Buffer;dstStageMask(J)Lorg/lwjgl/vulkan/VkImageMemoryBarrier2$Buffer;",
                    ordinal = 0
            ),
            require = 0
    )
    private VkImageMemoryBarrier2.Buffer borealium$narrowPreBlitDstStage(
            VkImageMemoryBarrier2.Buffer instance,
            long stageMask,
            Operation<VkImageMemoryBarrier2.Buffer> original) {
        if (vk2$canUseSync2ScopedBarriers()) {
            return original.call(instance, ScopedBarrierTracker.STAGE_BLIT);
        }
        return original.call(instance, stageMask);
    }

    @WrapOperation(
            method = "blitFromTexture",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VkImageMemoryBarrier2$Buffer;srcStageMask(J)Lorg/lwjgl/vulkan/VkImageMemoryBarrier2$Buffer;",
                    ordinal = 1
            ),
            require = 0
    )
    private VkImageMemoryBarrier2.Buffer borealium$narrowPostBlitSrcStage(
            VkImageMemoryBarrier2.Buffer instance,
            long stageMask,
            Operation<VkImageMemoryBarrier2.Buffer> original) {
        if (vk2$canUseSync2ScopedBarriers()) {
            return original.call(instance, ScopedBarrierTracker.STAGE_BLIT);
        }
        return original.call(instance, stageMask);
    }

    @WrapOperation(
            method = "blitFromTexture",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VkImageMemoryBarrier2$Buffer;dstStageMask(J)Lorg/lwjgl/vulkan/VkImageMemoryBarrier2$Buffer;",
                    ordinal = 1
            ),
            require = 0
    )
    private VkImageMemoryBarrier2.Buffer borealium$narrowPostBlitDstStage(
            VkImageMemoryBarrier2.Buffer instance,
            long stageMask,
            Operation<VkImageMemoryBarrier2.Buffer> original) {
        if (vk2$canUseSync2ScopedBarriers()) {
            // Keep dstStageMask=STAGE_BLIT (dstAccessMask stays 0) so the TRANSFER_DST ->
            // PRESENT_SRC layout transition's second sync scope is strictly covered by the
            // STAGE_BLIT presentSemaphore signal scope per Vulkan Synchronization2 spec.
            return original.call(instance, ScopedBarrierTracker.STAGE_BLIT);
        }
        return original.call(instance, stageMask);
    }

    @WrapOperation(
            method = "blitFromTexture",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VkDependencyInfo;pMemoryBarriers(Lorg/lwjgl/vulkan/VkMemoryBarrier2$Buffer;)Lorg/lwjgl/vulkan/VkDependencyInfo;"
            ),
            require = 0
    )
    private VkDependencyInfo borealium$dropRedundantPostBlitMemoryBarrier(
            VkDependencyInfo instance,
            VkMemoryBarrier2.Buffer barriers,
            Operation<VkDependencyInfo> original) {
        if (vk2$canUseSync2ScopedBarriers()) {
            // Preserve the post-blit memory barrier as a pure Sync2 WAR execution dependency
            // in BOTH standalone and Polydium modes (keeping TRANSFER -> ALL_COMMANDS so
            // vkCmdBlitImage and any earlier transfer reads finish before the next frame's
            // submits overwrite the main render target on non-serialized queues like M4
            // Honeykrisp, while zeroing srcAccessMask and dstAccessMask for zero cache
            // flush/invalidate overhead and zero WAR hazard).
            if (barriers != null && barriers.hasRemaining()) {
                VkMemoryBarrier2 mb = barriers.get(barriers.position());
                mb.srcAccessMask(0L)
                        .dstAccessMask(0L);
            }
            return original.call(instance, barriers);
        }
        return original.call(instance, barriers);
    }

    @WrapOperation(
            method = "blitFromTexture",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder;waitSemaphore(JJJ)V"
            ),
            require = 0
    )
    private void borealium$narrowAcquireWaitStage(
            VulkanCommandEncoder encoder,
            long semaphore,
            long value,
            long stageMask,
            Operation<Void> original) {
        if (this.vk2$acquireWaitDone) {
            this.vk2$acquireWaitDone = false;
            return;
        }
        if (vk2$canUseSync2ScopedBarriers()) {
            original.call(encoder, semaphore, value, ScopedBarrierTracker.STAGE_BLIT);
            return;
        }
        original.call(encoder, semaphore, value, stageMask);
    }

    @WrapOperation(
            method = "blitFromTexture",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder;signalSemaphore(JJJ)V"
            ),
            require = 0
    )
    private void borealium$narrowPresentSignalStage(
            VulkanCommandEncoder encoder,
            long semaphore,
            long value,
            long stageMask,
            Operation<Void> original) {
        if (vk2$canUseSync2ScopedBarriers()) {
            original.call(encoder, semaphore, value, ScopedBarrierTracker.STAGE_BLIT);
            return;
        }
        original.call(encoder, semaphore, value, stageMask);
    }
}
