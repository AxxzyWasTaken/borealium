package org.aurora.borealium.mixin.p2vk;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.backend.vulkan.Destroyable;
import com.mojang.renderpearl.backend.vulkan.DestructionQueue;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandPool;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanQueue;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import com.mojang.renderpearl.backend.vulkan.VulkanTransientMemory;
import com.mojang.renderpearl.backend.vulkan.VulkanUtils;
import com.mojang.renderpearl.backend.vulkan.checkpoints.CheckpointExtension;
import org.aurora.borealium.gpudriven.GpuDrivenTerrainController;
import org.aurora.borealium.renderopt.TileLocalOitCaps;
import org.aurora.borealium.renderopt.TileLocalOitMapping;
import org.aurora.borealium.telemetry.BenchTelemetry;
import org.aurora.borealium.uma2.RenderPassInvalidationBridge;
import org.aurora.borealium.uma2.RenderPassStateTracker;
import org.aurora.borealium.vk2.AdaptiveInFlightPolicy;
import org.aurora.borealium.vk2.AttachmentLayoutTracker;
import org.aurora.borealium.vk2.CommandBufferStateCache;
import org.aurora.borealium.vk2.DeferredClearTracker;
import org.aurora.borealium.vk2.DirectSwapchain;
import org.aurora.borealium.vk2.DirectSwapchainFlip;
import org.aurora.borealium.vk2.DirectSwapchainFrame;
import org.aurora.borealium.vk2.DirectSwapchainPolicy;
import org.aurora.borealium.vk2.DirectSwapchainScreenshots;
import org.aurora.borealium.vk2.DirectSwapchainSurfaceAccess;
import org.aurora.borealium.vk2.DirectUmaBufferAccess;
import org.aurora.borealium.vk2.DirectUmaSlotRing;
import org.aurora.borealium.vk2.DirectUmaUploads;
import org.aurora.borealium.vk2.EphemeralMainDepth;
import org.aurora.borealium.vk2.NativeCommandStreamEncoder;
import org.aurora.borealium.vk2.PresentOrderCoordinator;
import org.aurora.borealium.vk2.RenderPassCoalescer;
import org.aurora.borealium.vk2.ScopedBarrierTracker;
import org.aurora.borealium.vk2.TextureUploadAligner;
import org.aurora.borealium.vk2.TileLocalOitPassRequest;
import org.aurora.borealium.vk2.TileLocalOitRuntime;
import org.aurora.borealium.vk2.VulkanCommandEncoderVk2Access;
import org.aurora.borealium.vk2.VulkanCoreDispatch;
import org.aurora.borealium.vk2.VulkanDeviceVk2Access;
import org.aurora.borealium.vk2.VulkanFastPathConfig;
import org.aurora.borealium.vk2.VulkanRenderPassTileLocalAccess;
import org.aurora.borealium.vk2.VulkanSubmissionFrontAccess;
import org.joml.Vector4f;
import org.joml.Vector4fc;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkClearAttachment;
import org.lwjgl.vulkan.VkClearRect;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkImageBlit;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkRenderingAttachmentInfo;
import org.lwjgl.vulkan.VkRenderingAttachmentLocationInfo;
import org.lwjgl.vulkan.VkRenderingInfo;
import org.lwjgl.vulkan.VkRenderingInputAttachmentIndexInfo;
import org.lwjgl.vulkan.VkViewport;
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

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Supplier;

/**
 * Core RenderPearl Vulkan TBDR &amp; synchronization fast-path mixin on
 * {@code VulkanCommandEncoder}:
 * <ul>
 *   <li>Dynamic render-pass suspension &amp; continuation ({@link RenderPassCoalescer}) keeping
 *       compatible back-to-back TBDR passes physically open without tile-SRAM flush/reload.</li>
 *   <li>Per-CB optimal attachment layout tracking ({@link AttachmentLayoutTracker}) promoting
 *       full-coverage cleared/discarded targets to {@code COLOR/DEPTH_STENCIL_ATTACHMENT_OPTIMAL}
 *       for Honeykrisp fast deferred clear &amp; pass-merge, and cleanly returning to
 *       {@code VK_IMAGE_LAYOUT_GENERAL} before reads, transfers, compute, blits, or CB end.</li>
 *   <li>Cross-pass per-CB state &amp; push-descriptor cache ({@link CommandBufferStateCache}).</li>
 *   <li>Deferred whole-image clear fusion into {@code VkRenderingAttachmentInfo.loadOp = LOAD_OP_CLEAR}
 *       plus safe ephemeral depth {@code STORE_OP_DONT_CARE} / {@code LOAD_OP_DONT_CARE}.</li>
 *   <li>Scoped producer-to-consumer {@code VkMemoryBarrier2} tracking replacing unconditional
 *       {@code ALL_COMMANDS -> ALL_COMMANDS} stalls, keeping Honeykrisp's {@code hk_copy_pending}
 *       1 MiB copy batcher open and eliding redundant post-blit/submit-tail CB barriers.</li>
 *   <li>16-byte staging alignment and 4-pixel-multiple {@code bufferRowLength} repacking on
 *       {@code RGBA8_UNORM} {@code writeToTexture()} uploads for Honeykrisp vec4 block uploads.</li>
 *   <li>Deferred {@code awaitSubmitCompletion(currentSubmitIndex - 2)} + pool/queue rotation
 *       so {@code windowSurface.present()} fires ahead of the frame-(N-2) wait.</li>
 * </ul>
 */
@Mixin(value = VulkanCommandEncoder.class, priority = 1100, remap = false)
public abstract class VulkanCommandEncoderVk2Mixin implements VulkanCommandEncoderVk2Access {
    @Shadow
    @Final
    private VulkanDevice device;

    @Shadow
    @Final
    private VulkanTransientMemory transientMemory;

    @Shadow
    @Final
    private CheckpointExtension.CheckpointStorage checkpointStorage;

    @Shadow
    @Final
    private DestructionQueue<Destroyable> destroyQueue;

    @Shadow
    @Final
    private VulkanCommandPool[] commandPools;

    @Shadow
    private VkCommandBuffer currentCommandBuffer;

    @Shadow
    private VulkanRenderPass currentRenderPass;

    @Shadow
    private VulkanQueue.Submission submissionBuilder;

    @Shadow
    private long currentSubmitIndex;

    @Shadow
    private long completedSubmitIndex;

    @Shadow
    public abstract void execute(VkCommandBuffer commandBuffer);

    @Shadow
    public abstract void waitSemaphore(long vkSemaphore, long value, long stageMask);

    @Shadow
    public abstract void signalSemaphore(long vkSemaphore, long value, long stageMask);

    @Shadow
    private VkCommandBuffer commandBuffer() {
        throw new AssertionError();
    }

    @Shadow
    private VulkanCommandPool currentCommandPool() {
        throw new AssertionError();
    }

    @Shadow
    private void clearColorTextureUnsynced(MemoryStack stack, GpuTexture texture, Vector4fc color) {
        throw new AssertionError();
    }

    @Shadow
    public void clearDepthTextureUnsynced(MemoryStack stack, GpuTexture texture, double depth) {
        throw new AssertionError();
    }

    @Shadow
    private boolean awaitSubmitCompletion(long submitIndex, long timeoutNs) {
        throw new AssertionError();
    }

    // Core pure-Java state trackers
    @Unique
    private final DeferredClearTracker vk2$deferredClears = new DeferredClearTracker();

    @Unique
    private final ScopedBarrierTracker vk2$barriers = new ScopedBarrierTracker();

    @Unique
    private final RenderPassCoalescer vk2$coalescer = new RenderPassCoalescer();

    @Unique
    private final AttachmentLayoutTracker vk2$layoutTracker = new AttachmentLayoutTracker();

    @Unique
    private final CommandBufferStateCache vk2$stateCache = new CommandBufferStateCache();

    @Unique
    private final RenderPassStateTracker.SingleSlotPool vk2$stateTrackerPool =
            new RenderPassStateTracker.SingleSlotPool();

    // Per-createRenderPass transient fusion, layout-promotion & override payloads
    @Unique
    private boolean[] vk2$pendingColorFuse = new boolean[8];
    @Unique
    private float[] vk2$pendingColorR = new float[8];
    @Unique
    private float[] vk2$pendingColorG = new float[8];
    @Unique
    private float[] vk2$pendingColorB = new float[8];
    @Unique
    private float[] vk2$pendingColorA = new float[8];
    @Unique
    private boolean[] vk2$pendingColorFullCov = new boolean[8];
    @Unique
    private int[] vk2$pendingColorMips = new int[8];
    @Unique
    private int[] vk2$pendingColorLayers = new int[8];
    @Unique
    private boolean[] vk2$pendingColorPriorActivity = new boolean[8];
    @Unique
    private int vk2$pendingColorCount = 0;

    @Unique
    private boolean vk2$pendingDepthFuse = false;
    @Unique
    private double vk2$pendingDepthFuseVal = 0.0;
    @Unique
    private boolean vk2$pendingDepthFullCov = false;
    @Unique
    private int vk2$pendingDepthMips = 1;
    @Unique
    private int vk2$pendingDepthLayers = 1;
    @Unique
    private boolean vk2$pendingDepthHasStencil = false;
    @Unique
    private boolean vk2$pendingDepthPriorActivity = false;
    @Unique
    private int vk2$pendingDepthLoadOverride = -1;
    @Unique
    private int vk2$pendingDepthStoreOverride = -1;

    // Active render-pass attachment snapshot (for submitRenderPass, coalescing & safe mid-pass split)
    @Unique
    private VulkanGpuTextureView[] vk2$activeColorViews = new VulkanGpuTextureView[8];
    @Unique
    private long[] vk2$activeColorViewHandles = new long[8];
    @Unique
    private long[] vk2$activeColorImages = new long[8];
    @Unique
    private long[] vk2$scratchColorViewHandles = new long[8];
    @Unique
    private int vk2$activeColorCount = 0;
    @Unique
    private VulkanGpuTextureView vk2$activeDepthView = null;
    @Unique
    private long vk2$activeDepthImage = 0L;
    @Unique
    private RenderPass.RenderArea vk2$activeRenderArea = null;
    @Unique
    private int vk2$activeOutputWidth = 0;
    @Unique
    private int vk2$activeOutputHeight = 0;
    @Unique
    private boolean vk2$activeDepthStoreDontCare = false;
    @Unique
    private boolean vk2$activeDepthStoreDontCareCoalesceable = false;

    // Context flags for endCommandBuffer barrier elision
    @Unique
    private boolean vk2$inSubmitEndCb = false;
    @Unique
    private boolean vk2$afterSwapchainBlitFlush = false;
    @Unique
    private boolean vk2$checkpointsChecked = false;
    @Unique
    private boolean vk2$checkpointsActive = false;

    // writeToTexture alignment context
    @Unique
    private GpuTexture vk2$wtTexture = null;
    @Unique
    private int vk2$wtWidth = 0;
    @Unique
    private int vk2$wtHeight = 0;
    @Unique
    private int vk2$wtAlignedRowLength = 0;
    @Unique
    private boolean vk2$wtDidRepack = false;

    // writeToBuffer / copyToBuffer / copyBufferToTexture / copyTextureToTexture context
    @Unique
    private int vk2$copyDstUsage = 0;
    @Unique
    private long vk2$cbtSrcOffset = 0L;
    @Unique
    private long vk2$cbtSrcLength = 0L;
    @Unique
    private boolean vk2$sawTrackedCopy = false;

    // Deferred present-before-wait state
    @Unique
    private boolean vk2$deferringPostSubmit = false;
    @Unique
    private long vk2$deferredWaitSubmitIndex = 0L;
    @Unique
    private long vk2$deferredWaitTimeoutNs = 0L;

    // Set while the command buffer is only split to insert the acquire semaphore
    @Unique
    private boolean vk2$keepClearsPending = false;

    // Re-entrancy guard for endCommandBuffer
    @Unique
    private boolean vk2$inEndCommandBufferFlush = false;

    // Tile-local in-pass Wavelet OIT state
    @Unique
    private TileLocalOitPassRequest vk2$pendingTileLocalRequest = null;
    @Unique
    private boolean vk2$tileLocalOitActive = false;
    @Unique
    private boolean vk2$tileLocalOitReadyForComposite = false;
    @Unique
    private boolean vk2$tileLocalOitAborted = false;
    @Unique
    private int vk2$lastTileLocalOitOutcome = 0;
    @Unique
    private long vk2$tileLocalMainColorImage = 0L;
    @Unique
    private long vk2$tileLocalMainDepthImage = 0L;
    @Unique
    private long vk2$tileLocalTransientAccumImage = 0L;
    @Unique
    private long vk2$tileLocalCompositePipeline = 0L;
    @Unique
    private long vk2$tileLocalCompositePipelineLayout = 0L;
    @Unique
    private long vk2$tileLocalCompositeDescriptorSet = 0L;
    @Unique
    private int vk2$tileLocalWidth = 0;
    @Unique
    private int vk2$tileLocalHeight = 0;

    // Persistent off-heap native FFM Vulkan command-stream encoder (lazy-initialized per encoder)
    @Unique
    private NativeCommandStreamEncoder vk2$cmdStream = null;
    @Unique
    private boolean vk2$cmdStreamInitAttempted = false;

    // Pre-bound method references & scratch objects to eliminate per-call hot-path allocations
    @Unique
    private final DeferredClearTracker.ClearFlusher vk2$clearFlusher = this::vk2$flushDeferredClear;

    @Unique
    private final Runnable vk2$postSubmitRunner = this::vk2$executeDeferredPostSubmit;

    @Unique
    private final Vector4f vk2$tmpClearColor = new Vector4f();

    // =========================================================================
    // Helper utilities
    // =========================================================================

    @Unique
    private boolean vk2$meshShaderEnabled() {
        return this.device instanceof VulkanDeviceVk2Access acc && acc.vk2$meshShaderEnabled();
    }

    @Override
    public boolean vk2$hasDynamicRendering() {
        return this.device != null && VulkanCoreDispatch.hasDynamicRendering(this.device.vkDevice());
    }

    @Unique
    private boolean vk2$hasSynchronization2() {
        return this.device != null && VulkanCoreDispatch.hasSynchronization2(this.device.vkDevice());
    }

    @Unique
    private boolean vk2$canUseScopedBarriers() {
        // Scoped barriers require both dynamic rendering (for mid-pass sampled-attachment
        // visibility splitting) and Synchronization2 (for 64-bit stage/access scoping).
        return VulkanFastPathConfig.isScopedBarriersEnabled()
                && vk2$hasDynamicRendering()
                && vk2$hasSynchronization2();
    }

    @Unique
    private boolean vk2$canUseDeferredClears() {
        return VulkanFastPathConfig.isDeferredClearFusionEnabled()
                && this.currentRenderPass == null
                && vk2$hasDynamicRendering()
                && vk2$hasSynchronization2();
    }

    @Unique
    private void vk2$completePendingPostSubmitIfAny() {
        if (PresentOrderCoordinator.INSTANCE.hasPendingPostSubmit()) {
            PresentOrderCoordinator.INSTANCE.completePendingPostSubmit();
        }
    }

    @Unique
    private void vk2$ensureColorCapacity(int count) {
        if (count <= this.vk2$pendingColorFuse.length) {
            return;
        }
        int newCap = Math.max(count, this.vk2$pendingColorFuse.length * 2);
        this.vk2$pendingColorFuse = Arrays.copyOf(this.vk2$pendingColorFuse, newCap);
        this.vk2$pendingColorR = Arrays.copyOf(this.vk2$pendingColorR, newCap);
        this.vk2$pendingColorG = Arrays.copyOf(this.vk2$pendingColorG, newCap);
        this.vk2$pendingColorB = Arrays.copyOf(this.vk2$pendingColorB, newCap);
        this.vk2$pendingColorA = Arrays.copyOf(this.vk2$pendingColorA, newCap);
        this.vk2$pendingColorFullCov = Arrays.copyOf(this.vk2$pendingColorFullCov, newCap);
        this.vk2$pendingColorMips = Arrays.copyOf(this.vk2$pendingColorMips, newCap);
        this.vk2$pendingColorLayers = Arrays.copyOf(this.vk2$pendingColorLayers, newCap);
        this.vk2$pendingColorPriorActivity = Arrays.copyOf(this.vk2$pendingColorPriorActivity, newCap);
        this.vk2$activeColorViews = Arrays.copyOf(this.vk2$activeColorViews, newCap);
        this.vk2$activeColorViewHandles = Arrays.copyOf(this.vk2$activeColorViewHandles, newCap);
        this.vk2$activeColorImages = Arrays.copyOf(this.vk2$activeColorImages, newCap);
        this.vk2$scratchColorViewHandles = Arrays.copyOf(this.vk2$scratchColorViewHandles, newCap);
    }

    @Unique
    private void vk2$resetPendingPassFuse() {
        Arrays.fill(this.vk2$pendingColorFuse, 0, this.vk2$pendingColorCount, false);
        Arrays.fill(this.vk2$pendingColorFullCov, 0, this.vk2$pendingColorCount, false);
        Arrays.fill(this.vk2$pendingColorPriorActivity, 0, this.vk2$pendingColorCount, false);
        this.vk2$pendingColorCount = 0;
        this.vk2$pendingDepthFuse = false;
        this.vk2$pendingDepthFuseVal = 0.0;
        this.vk2$pendingDepthFullCov = false;
        this.vk2$pendingDepthMips = 1;
        this.vk2$pendingDepthLayers = 1;
        this.vk2$pendingDepthHasStencil = false;
        this.vk2$pendingDepthPriorActivity = false;
        this.vk2$pendingDepthLoadOverride = -1;
        this.vk2$pendingDepthStoreOverride = -1;
    }

    @Unique
    private void vk2$clearActivePassState() {
        Arrays.fill(this.vk2$activeColorViews, 0, this.vk2$activeColorCount, null);
        Arrays.fill(this.vk2$activeColorViewHandles, 0, this.vk2$activeColorCount, 0L);
        this.vk2$activeColorCount = 0;
        this.vk2$activeDepthView = null;
        this.vk2$activeDepthImage = 0L;
        this.vk2$activeRenderArea = null;
        this.vk2$activeOutputWidth = 0;
        this.vk2$activeOutputHeight = 0;
        this.vk2$activeDepthStoreDontCare = false;
        this.vk2$activeDepthStoreDontCareCoalesceable = false;
    }

    @Unique
    private boolean vk2$canPromoteOptimalLayouts() {
        // Skip optimal attachment layout promotion while GPU-driven terrain is active on this frame
        // because VulkanCommandEncoderGpuDrivenMixin resumes mid-pass rendering with GENERAL layout.
        return VulkanFastPathConfig.isOptimalAttachmentLayoutsEnabled()
                && vk2$hasDynamicRendering()
                && vk2$hasSynchronization2()
                && !GpuDrivenTerrainController.isFrameActive();
    }

    @Unique
    private boolean vk2$canCoalesceRenderPasses() {
        return VulkanFastPathConfig.isRenderPassCoalescingEnabled()
                && vk2$canUseScopedBarriers();
    }

    @Unique
    private static long vk2$optimalSrcStageForAspect(int aspectMask) {
        return aspectMask == AttachmentLayoutTracker.VK_IMAGE_ASPECT_DEPTH_BIT
                ? (ScopedBarrierTracker.STAGE_EARLY_FRAGMENT_TESTS | ScopedBarrierTracker.STAGE_LATE_FRAGMENT_TESTS)
                : ScopedBarrierTracker.STAGE_COLOR_ATTACHMENT_OUTPUT;
    }

    @Unique
    private static long vk2$optimalSrcAccess(int oldLayout, int aspectMask) {
        if (oldLayout == AttachmentLayoutTracker.VK_IMAGE_LAYOUT_UNDEFINED) {
            return ScopedBarrierTracker.ACCESS_NONE;
        }
        return aspectMask == AttachmentLayoutTracker.VK_IMAGE_ASPECT_DEPTH_BIT
                ? ScopedBarrierTracker.ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE
                : ScopedBarrierTracker.ACCESS_COLOR_ATTACHMENT_WRITE;
    }

    @Unique
    private static long vk2$elidableDiscardedMainDepthImage(boolean elideDiscardedMainDepth) {
        if (!elideDiscardedMainDepth || !VulkanFastPathConfig.isElideEndOfCbBarriersEnabled()) {
            return 0L;
        }
        if (EphemeralMainDepth.isFallbackLatched() || !EphemeralMainDepth.wasMainDepthDiscardedThisFrame()) {
            return 0L;
        }
        return EphemeralMainDepth.mainDepthImage();
    }

    @Unique
    private void vk2$releaseImageToGeneral(
            VkCommandBuffer cb,
            long vkImage,
            long dstStageMask,
            long dstAccessMask) {
        if (vkImage == 0L || cb == null || !this.vk2$layoutTracker.releaseToGeneral(vkImage)) {
            return;
        }
        int oldLayout = this.vk2$layoutTracker.lastOldLayout();
        int aspect = this.vk2$layoutTracker.lastAspectMask();
        int mips = this.vk2$layoutTracker.lastMipLevels();
        int layers = this.vk2$layoutTracker.lastLayerCount();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageMemoryBarrier2.Buffer imgBarrier = VkImageMemoryBarrier2.calloc(1, stack);
            imgBarrier.get(0)
                    .sType$Default()
                    .srcStageMask(vk2$optimalSrcStageForAspect(aspect))
                    .srcAccessMask(vk2$optimalSrcAccess(oldLayout, aspect))
                    .dstStageMask(dstStageMask)
                    .dstAccessMask(dstAccessMask)
                    .oldLayout(oldLayout)
                    .newLayout(AttachmentLayoutTracker.VK_IMAGE_LAYOUT_GENERAL)
                    .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .image(vkImage);
            imgBarrier.get(0).subresourceRange()
                    .aspectMask(aspect)
                    .baseMipLevel(0)
                    .levelCount(mips)
                    .baseArrayLayer(0)
                    .layerCount(layers);
            VkDependencyInfo depInfo = VkDependencyInfo.calloc(stack)
                    .sType$Default()
                    .pImageMemoryBarriers(imgBarrier);
            VulkanCoreDispatch.cmdPipelineBarrier2(cb, depInfo);
        }
    }

    @Unique
    private void vk2$releaseAllOptimalImagesToGeneral(
            VkCommandBuffer cb,
            long dstStageMask,
            long dstAccessMask) {
        vk2$releaseAllOptimalImagesToGeneral(cb, dstStageMask, dstAccessMask, false);
    }

    @Unique
    private void vk2$releaseAllOptimalImagesToGeneral(
            VkCommandBuffer cb,
            long dstStageMask,
            long dstAccessMask,
            boolean elideDiscardedMainDepth) {
        int n = this.vk2$layoutTracker.trackedCount();
        if (n == 0) {
            return;
        }
        boolean elide = elideDiscardedMainDepth && VulkanFastPathConfig.isElideEndOfCbBarriersEnabled();
        long discardedDepth = vk2$elidableDiscardedMainDepthImage(elide);
        if (cb == null) {
            this.vk2$layoutTracker.finishEndOfCbRelease(discardedDepth, elide);
            return;
        }
        int emitCount = 0;
        for (int i = 0; i < n; i++) {
            if (!this.vk2$layoutTracker.shouldElideOnEndCb(i, discardedDepth, elide)) {
                emitCount++;
            }
        }
        if (emitCount > 0) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkImageMemoryBarrier2.Buffer imgBarriers = VkImageMemoryBarrier2.calloc(emitCount, stack);
                int out = 0;
                for (int i = 0; i < n; i++) {
                    if (this.vk2$layoutTracker.shouldElideOnEndCb(i, discardedDepth, elide)) {
                        continue;
                    }
                    int aspect = this.vk2$layoutTracker.aspectMaskAt(i);
                    int oldLayout = this.vk2$layoutTracker.isDiscardedAcrossCb(i)
                            ? AttachmentLayoutTracker.VK_IMAGE_LAYOUT_UNDEFINED
                            : this.vk2$layoutTracker.layoutAt(i);
                    imgBarriers.get(out)
                            .sType$Default()
                            .srcStageMask(vk2$optimalSrcStageForAspect(aspect))
                            .srcAccessMask(vk2$optimalSrcAccess(oldLayout, aspect))
                            .dstStageMask(dstStageMask)
                            .dstAccessMask(dstAccessMask)
                            .oldLayout(oldLayout)
                            .newLayout(AttachmentLayoutTracker.VK_IMAGE_LAYOUT_GENERAL)
                            .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                            .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                            .image(this.vk2$layoutTracker.imageAt(i));
                    imgBarriers.get(out).subresourceRange()
                            .aspectMask(aspect)
                            .baseMipLevel(0)
                            .levelCount(this.vk2$layoutTracker.mipLevelsAt(i))
                            .baseArrayLayer(0)
                            .layerCount(this.vk2$layoutTracker.layerCountAt(i));
                    out++;
                }
                this.vk2$layoutTracker.finishEndOfCbRelease(discardedDepth, elide);
                VkDependencyInfo depInfo = VkDependencyInfo.calloc(stack)
                        .sType$Default()
                        .pImageMemoryBarriers(imgBarriers);
                VulkanCoreDispatch.cmdPipelineBarrier2(cb, depInfo);
            }
        } else {
            this.vk2$layoutTracker.finishEndOfCbRelease(discardedDepth, elide);
        }
    }

    @Unique
    private void vk2$releaseNonAttachedOptimalImagesToGeneral(VkCommandBuffer cb) {
        if (cb == null || this.vk2$layoutTracker.isEmpty()) {
            return;
        }
        long sampleDstStages = ScopedBarrierTracker.STAGE_VERTEX_SHADER
                | ScopedBarrierTracker.STAGE_FRAGMENT_SHADER
                | (vk2$meshShaderEnabled() ? ScopedBarrierTracker.STAGE_MESH_SHADER_EXT : 0L);
        for (int i = this.vk2$layoutTracker.trackedCount() - 1; i >= 0; i--) {
            if (this.vk2$layoutTracker.isDiscardedAcrossCb(i)
                    || this.vk2$layoutTracker.isPendingUndefinedAt(i)) {
                continue;
            }
            long img = this.vk2$layoutTracker.imageAt(i);
            if (!vk2$isActivePassAttachment(img)) {
                vk2$releaseImageToGeneral(
                        cb,
                        img,
                        sampleDstStages,
                        ScopedBarrierTracker.ACCESS_SHADER_SAMPLED_READ);
            }
        }
    }

    @SuppressWarnings("unchecked")
    @Override
    public void vk2$endSuspendedRenderPass() {
        if (!this.vk2$coalescer.beginEndingSuspended()) {
            return;
        }
        boolean depthDiscarded = this.vk2$coalescer.depthStoreDontCare();
        long depthImg = this.vk2$coalescer.depthImage();
        try {
            vk2$flushCommandStream();
            VkCommandBuffer cb = this.currentCommandBuffer;
            if (cb != null && cb.address() == this.vk2$coalescer.cbAddr()) {
                VulkanCoreDispatch.cmdEndRendering(cb);
                this.device.instance().debug().endDebugGroup(cb);
                Object labelObj = this.vk2$coalescer.suspendedLabel();
                if (labelObj instanceof Supplier<?>) {
                    this.checkpointStorage.recordCheckpoint(
                            cb,
                            CheckpointExtension.CheckpointType.END_RENDER_PASS,
                            (Supplier<String>) labelObj);
                }
            }
            if (vk2$canUseScopedBarriers()) {
                this.vk2$barriers.afterRenderPass(
                        this.vk2$coalescer.colorImages(),
                        this.vk2$coalescer.colorCount(),
                        depthDiscarded ? 0L : depthImg);
            }
            if (depthDiscarded) {
                EphemeralMainDepth.onMainDepthPassEndedDiscarded(depthImg);
            } else {
                EphemeralMainDepth.onMainDepthPassEndedStored(depthImg);
            }
        } finally {
            this.vk2$coalescer.finishEndingSuspended();
            vk2$clearActivePassState();
        }
    }

    @Override
    public boolean vk2$canMergeWithSuspendedPass(GpuTextureView colorView, GpuTextureView depthView) {
        if (this.currentRenderPass != null
                || !this.vk2$coalescer.hasSuspendedPass()
                || !vk2$canCoalesceRenderPasses()
                || !(colorView instanceof VulkanGpuTextureView vkColorView)
                || !(depthView instanceof VulkanGpuTextureView vkDepthView)) {
            return false;
        }
        VkCommandBuffer cb = this.currentCommandBuffer;
        if (cb == null || cb.address() != this.vk2$coalescer.cbAddr()) {
            return false;
        }
        if (this.vk2$barriers.hasPendingTransfers()) {
            return false;
        }
        return this.vk2$coalescer.matchesSuspendedSingleColorWithDepth(
                DirectSwapchain.attachmentView(vkColorView.vkImageView(), vkColorView.texture().vkImage()),
                vkDepthView.vkImageView());
    }

    @Override
    public CommandBufferStateCache vk2$stateCache() {
        return this.vk2$stateCache;
    }

    @Override
    public void vk2$invalidateCommandBufferState() {
        this.vk2$stateCache.invalidateAll();
    }

    @Unique
    private boolean vk2$isActivePassAttachment(long vkImage) {
        if (vkImage == 0L) {
            return false;
        }
        if (this.vk2$activeDepthImage == vkImage) {
            return true;
        }
        for (int i = 0; i < this.vk2$activeColorCount; i++) {
            if (this.vk2$activeColorImages[i] == vkImage) {
                return true;
            }
        }
        return false;
    }

    @Unique
    private void vk2$emitTrackedBarrier(VkCommandBuffer cb) {
        if (cb == null) {
            return;
        }
        long srcStage = this.vk2$barriers.lastSrcStageMask();
        long dstStage = this.vk2$barriers.lastDstStageMask();
        if (srcStage == 0L && dstStage == 0L) {
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack).sType$Default();
            barrier.srcStageMask(srcStage);
            barrier.srcAccessMask(this.vk2$barriers.lastSrcAccessMask());
            barrier.dstStageMask(dstStage);
            barrier.dstAccessMask(this.vk2$barriers.lastDstAccessMask());

            VkDependencyInfo depInfo = VkDependencyInfo.calloc(stack).sType$Default();
            int depFlags = this.vk2$barriers.lastDependencyFlags();
            if (depFlags != 0) {
                depInfo.dependencyFlags(depFlags);
            }
            depInfo.pMemoryBarriers(barrier);
            VulkanCoreDispatch.cmdPipelineBarrier2(cb, depInfo);
        }
    }

    @Unique
    private void vk2$flushDeferredClear(
            long vkImage,
            Object textureObj,
            boolean isDepth,
            float r,
            float g,
            float b,
            float a,
            double depth) {
        if (!(textureObj instanceof GpuTexture texture)) {
            return;
        }
        vk2$endSuspendedRenderPass();
        VkCommandBuffer cb = this.commandBuffer();
        vk2$releaseImageToGeneral(
                cb,
                vkImage,
                ScopedBarrierTracker.STAGE_CLEAR,
                ScopedBarrierTracker.ACCESS_TRANSFER_WRITE);
        if (this.vk2$barriers.computeBeforeStandaloneClear(vkImage, vk2$meshShaderEnabled())) {
            vk2$emitTrackedBarrier(cb);
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (isDepth) {
                this.clearDepthTextureUnsynced(stack, texture, depth);
            } else {
                this.clearColorTextureUnsynced(stack, texture, this.vk2$tmpClearColor.set(r, g, b, a));
            }
        }
        this.vk2$barriers.afterStandaloneClear(vkImage);
    }

    @Unique
    private void vk2$resumeActiveRendering(VkCommandBuffer cb) {
        if (cb == null || this.vk2$activeRenderArea == null) {
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkRect2D renderArea = VkRect2D.calloc(stack);
            renderArea.offset().set(this.vk2$activeRenderArea.x(), this.vk2$activeRenderArea.y());
            renderArea.extent().set(this.vk2$activeRenderArea.width(), this.vk2$activeRenderArea.height());
            vk2$mirrorRectInDirectPass(renderArea);

            VkRenderingAttachmentInfo.Buffer colorAtts =
                    VkRenderingAttachmentInfo.calloc(this.vk2$activeColorCount, stack);
            for (int i = 0; i < this.vk2$activeColorCount; i++) {
                colorAtts.position(i).sType$Default();
                VulkanGpuTextureView view = this.vk2$activeColorViews[i];
                if (view != null) {
                    long img = this.vk2$activeColorImages[i];
                    colorAtts.imageView(this.vk2$activeColorViewHandles[i]);
                    colorAtts.imageLayout(this.vk2$layoutTracker.currentLayout(img));
                    colorAtts.loadOp(VK12.VK_ATTACHMENT_LOAD_OP_LOAD);
                    colorAtts.storeOp(VK12.VK_ATTACHMENT_STORE_OP_STORE);
                } else {
                    colorAtts.imageView(0L);
                    colorAtts.imageLayout(VK12.VK_IMAGE_LAYOUT_UNDEFINED);
                    colorAtts.loadOp(VK12.VK_ATTACHMENT_LOAD_OP_DONT_CARE);
                    colorAtts.storeOp(VK12.VK_ATTACHMENT_STORE_OP_DONT_CARE);
                }
            }
            colorAtts.position(0);

            VkRenderingInfo info = VkRenderingInfo.calloc(stack).sType$Default();
            info.renderArea(renderArea);
            info.layerCount(1);
            info.viewMask(0);
            info.pColorAttachments(colorAtts);

            if (this.vk2$activeDepthView != null) {
                VkRenderingAttachmentInfo depthAtt = VkRenderingAttachmentInfo.calloc(stack).sType$Default();
                depthAtt.imageView(this.vk2$activeDepthView.vkImageView());
                depthAtt.imageLayout(this.vk2$layoutTracker.currentLayout(this.vk2$activeDepthImage));
                depthAtt.loadOp(VK12.VK_ATTACHMENT_LOAD_OP_LOAD);
                depthAtt.storeOp(this.vk2$activeDepthStoreDontCare
                        ? VK12.VK_ATTACHMENT_STORE_OP_DONT_CARE
                        : VK12.VK_ATTACHMENT_STORE_OP_STORE);
                info.pDepthAttachment(depthAtt);
            }

            VulkanCoreDispatch.cmdBeginRendering(cb, info);
        }
    }

    @Unique
    private void vk2$executeDeferredPostSubmit() {
        if (!this.awaitSubmitCompletion(this.vk2$deferredWaitSubmitIndex, this.vk2$deferredWaitTimeoutNs)) {
            List<CheckpointExtension.QueueCheckpoints> checkpoints =
                    this.device.checkpointExtension().retrieveCheckpoints(false);
            throw new IllegalStateException(
                    "GPU submission timed out:\n" + VulkanUtils.formatCheckpoints(checkpoints));
        }
        this.currentCommandPool().reset();
        this.destroyQueue.rotate();
        this.checkpointStorage.rotate();
        this.transientMemory.beginSubmit();
    }

    @Unique
    private void vk2$resetTileLocalOitActiveState() {
        this.vk2$tileLocalOitActive = false;
        this.vk2$tileLocalOitReadyForComposite = false;
        this.vk2$tileLocalOitAborted = false;
        this.vk2$tileLocalMainColorImage = 0L;
        this.vk2$tileLocalMainDepthImage = 0L;
        this.vk2$tileLocalTransientAccumImage = 0L;
        this.vk2$tileLocalCompositePipeline = 0L;
        this.vk2$tileLocalCompositePipelineLayout = 0L;
        this.vk2$tileLocalCompositeDescriptorSet = 0L;
        this.vk2$tileLocalWidth = 0;
        this.vk2$tileLocalHeight = 0;
    }

    @Unique
    private static void vk2$emitSubphaseMapping(
            VkCommandBuffer cb,
            MemoryStack stack,
            TileLocalOitMapping.SubphaseMapping mapping) {
        VkRenderingAttachmentLocationInfo locInfo = VkRenderingAttachmentLocationInfo.calloc(stack)
                .sType$Default()
                .pColorAttachmentLocations(stack.ints(mapping.locationAt(0), mapping.locationAt(1)));
        VulkanCoreDispatch.cmdSetRenderingAttachmentLocations(cb, locInfo);

        VkRenderingInputAttachmentIndexInfo idxInfo = VkRenderingInputAttachmentIndexInfo.calloc(stack)
                .sType$Default()
                .pColorAttachmentInputIndices(stack.ints(mapping.inputIndexAt(0), mapping.inputIndexAt(1)))
                .pDepthInputAttachmentIndex(stack.ints(mapping.depthInputAttachmentIndex()))
                .pStencilInputAttachmentIndex(stack.ints(mapping.stencilInputAttachmentIndex()));
        VulkanCoreDispatch.cmdSetRenderingInputAttachmentIndices(cb, idxInfo);
    }

    @Unique
    private VulkanRenderPass vk2$tryBeginTileLocalOitPass(
            RenderPassDescriptor descriptor,
            TileLocalOitPassRequest req) {
        if (this.currentRenderPass != null
                || this.device == null
                || req == null
                || !(this.device instanceof VulkanDeviceVk2Access devAccess)) {
            return null;
        }
        TileLocalOitRuntime runtime = devAccess.vk2$tileLocalOitRuntime();
        if (runtime == null
                || !VulkanCoreDispatch.hasDynamicRenderingLocalRead(this.device.vkDevice())
                || !VulkanCoreDispatch.hasSynchronization2(this.device.vkDevice())) {
            return null;
        }
        TileLocalOitRuntime.PreparedPass prepared =
                runtime.prepare((VulkanCommandEncoder) (Object) this, req);
        if (prepared == null) {
            return null;
        }

        vk2$endSuspendedRenderPass();

        VkCommandBuffer cb = this.commandBuffer();
        long mainColorImage = req.mainColorView().texture().vkImage();
        long mainDepthImage = req.mainDepthView().texture().vkImage();
        long coeff0Image = req.coeff0View().texture().vkImage();
        long coeff1Image = req.coeff1View().texture().vkImage();
        long depthBoundsCulledImage = req.depthBoundsCulledImage();
        int width = req.width();
        int height = req.height();

        // Release sampled OIT inputs to GENERAL if they were previously in an optimal layout.
        long oitSampleStages = ScopedBarrierTracker.STAGE_FRAGMENT_SHADER;
        vk2$releaseImageToGeneral(cb, coeff0Image, oitSampleStages, ScopedBarrierTracker.ACCESS_SHADER_SAMPLED_READ);
        vk2$releaseImageToGeneral(cb, coeff1Image, oitSampleStages, ScopedBarrierTracker.ACCESS_SHADER_SAMPLED_READ);
        if (depthBoundsCulledImage != 0L) {
            vk2$releaseImageToGeneral(
                    cb, depthBoundsCulledImage, oitSampleStages, ScopedBarrierTracker.ACCESS_SHADER_SAMPLED_READ);
        }

        // Flush ONLY pending deferred clears for images attached or sampled by this merged pass,
        // preserving LOAD_OP_CLEAR folding for unrelated targets (e.g. entityOutline).
        if (!this.vk2$deferredClears.isEmpty()) {
            this.vk2$deferredClears.flushImage(mainColorImage, this.vk2$clearFlusher);
            this.vk2$deferredClears.flushImage(mainDepthImage, this.vk2$clearFlusher);
            this.vk2$deferredClears.flushImage(coeff0Image, this.vk2$clearFlusher);
            this.vk2$deferredClears.flushImage(coeff1Image, this.vk2$clearFlusher);
            if (depthBoundsCulledImage != 0L) {
                this.vk2$deferredClears.flushImage(depthBoundsCulledImage, this.vk2$clearFlusher);
            }
        }

        if (vk2$canUseScopedBarriers()) {
            boolean mesh = vk2$meshShaderEnabled();
            vk2$ensureColorCapacity(TileLocalOitMapping.COLOR_ATTACHMENT_COUNT);
            this.vk2$activeColorImages[0] = mainColorImage;
            if (this.vk2$barriers.computeBeforeRenderPass(this.vk2$activeColorImages, 1, mainDepthImage, mesh)) {
                vk2$emitTrackedBarrier(cb);
            }
            if (this.vk2$barriers.hasDirtyAttachments()
                    && this.vk2$barriers.computeFlushDirtyAttachmentForSampledRead(mesh)) {
                vk2$emitTrackedBarrier(cb);
            }
        }

        boolean debugGroupOpened = false;
        boolean renderingOpened = false;
        try {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                // Transition dedicated transient accumulate image: UNDEFINED -> RENDERING_LOCAL_READ_KHR
                TileLocalOitMapping.BarrierSpec pre = TileLocalOitMapping.PRE_PASS_TRANSIENT_BARRIER;
                VkImageMemoryBarrier2.Buffer imgBarrier = VkImageMemoryBarrier2.calloc(1, stack);
                imgBarrier.get(0)
                        .sType$Default()
                        .srcStageMask(pre.srcStageMask())
                        .srcAccessMask(pre.srcAccessMask())
                        .dstStageMask(pre.dstStageMask())
                        .dstAccessMask(pre.dstAccessMask())
                        .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
                        .newLayout(TileLocalOitMapping.LAYOUT_RENDERING_LOCAL_READ)
                        .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                        .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                        .image(prepared.transientImage());
                imgBarrier.get(0).subresourceRange()
                        .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                        .baseMipLevel(0)
                        .levelCount(1)
                        .baseArrayLayer(0)
                        .layerCount(1);

                VkDependencyInfo depInfo = VkDependencyInfo.calloc(stack)
                        .sType$Default()
                        .pImageMemoryBarriers(imgBarrier);
                VulkanCoreDispatch.cmdPipelineBarrier2(cb, depInfo);

                // Pair debug group and checkpoint with submitRenderPass()
                this.device.instance().debug().beginDebugGroup(cb, descriptor.label());
                debugGroupOpened = true;
                this.checkpointStorage.recordCheckpoint(
                        cb, CheckpointExtension.CheckpointType.BEGIN_RENDER_PASS, descriptor.label());

                // Begin single 2-attachment + depth dynamic render pass
                VkRect2D renderArea = VkRect2D.calloc(stack);
                renderArea.offset().set(0, 0);
                renderArea.extent().set(width, height);

                VkRenderingAttachmentInfo.Buffer colorAtts =
                        VkRenderingAttachmentInfo.calloc(TileLocalOitMapping.COLOR_ATTACHMENT_COUNT, stack);
                colorAtts.get(TileLocalOitMapping.ATTACHMENT_INDEX_MAIN_COLOR)
                        .sType$Default()
                        .imageView(req.mainColorView().vkImageView())
                        .imageLayout(this.vk2$layoutTracker.currentLayout(mainColorImage))
                        .loadOp(VK12.VK_ATTACHMENT_LOAD_OP_LOAD)
                        .storeOp(VK12.VK_ATTACHMENT_STORE_OP_STORE);
                colorAtts.get(TileLocalOitMapping.ATTACHMENT_INDEX_TRANSIENT_ACCUMULATE)
                        .sType$Default()
                        .imageView(prepared.transientImageView())
                        .imageLayout(TileLocalOitMapping.LAYOUT_RENDERING_LOCAL_READ)
                        .loadOp(VK12.VK_ATTACHMENT_LOAD_OP_CLEAR)
                        .storeOp(VK12.VK_ATTACHMENT_STORE_OP_DONT_CARE);
                colorAtts.get(TileLocalOitMapping.ATTACHMENT_INDEX_TRANSIENT_ACCUMULATE)
                        .clearValue().color()
                        .float32(0, 0.0f)
                        .float32(1, 0.0f)
                        .float32(2, 0.0f)
                        .float32(3, 0.0f);

                VkRenderingAttachmentInfo depthAtt = VkRenderingAttachmentInfo.calloc(stack)
                        .sType$Default()
                        .imageView(req.mainDepthView().vkImageView())
                        .imageLayout(this.vk2$layoutTracker.currentLayout(mainDepthImage))
                        .loadOp(VK12.VK_ATTACHMENT_LOAD_OP_LOAD)
                        .storeOp(VK12.VK_ATTACHMENT_STORE_OP_STORE);

                VkRenderingInfo renderingInfo = VkRenderingInfo.calloc(stack)
                        .sType$Default()
                        .renderArea(renderArea)
                        .layerCount(1)
                        .viewMask(0)
                        .pColorAttachments(colorAtts)
                        .pDepthAttachment(depthAtt);
                VulkanCoreDispatch.cmdBeginRendering(cb, renderingInfo);
                renderingOpened = true;

                // Sub-phase 1 (ACCUMULATE): location(0) -> att[1] (transientAccumulate)
                vk2$emitSubphaseMapping(cb, stack, TileLocalOitMapping.ACCUMULATE_MAPPING);
            }

            RenderPass.RenderArea area = new RenderPass.RenderArea(0, 0, width, height);
            VulkanRenderPass pass = new VulkanRenderPass(
                    this.device,
                    (VulkanCommandEncoder) (Object) this,
                    cb,
                    this.checkpointStorage,
                    area,
                    width,
                    height,
                    true,
                    descriptor.label());
            if ((Object) pass instanceof VulkanRenderPassTileLocalAccess tilePass) {
                tilePass.vk2$enterTileLocalOitMode(mainColorImage, prepared.transientImage());
            }

            // Pass is fully open: safe to discard the unused FrameGraph accumulate clear now.
            this.vk2$deferredClears.discardImage(req.unusedAccumulateImage());

            vk2$ensureColorCapacity(TileLocalOitMapping.COLOR_ATTACHMENT_COUNT);
            this.vk2$activeColorViews[0] = req.mainColorView();
            this.vk2$activeColorViewHandles[0] = req.mainColorView().vkImageView();
            this.vk2$activeColorImages[0] = mainColorImage;
            this.vk2$activeColorCount = 1;
            this.vk2$activeDepthView = req.mainDepthView();
            this.vk2$activeDepthImage = mainDepthImage;
            this.vk2$activeRenderArea = area;
            this.vk2$activeOutputWidth = width;
            this.vk2$activeOutputHeight = height;
            this.vk2$activeDepthStoreDontCare = false;

            this.vk2$tileLocalOitActive = true;
            this.vk2$tileLocalOitReadyForComposite = false;
            this.vk2$tileLocalOitAborted = false;
            this.vk2$lastTileLocalOitOutcome = 0;
            this.vk2$tileLocalMainColorImage = mainColorImage;
            this.vk2$tileLocalMainDepthImage = mainDepthImage;
            this.vk2$tileLocalTransientAccumImage = prepared.transientImage();
            this.vk2$tileLocalCompositePipeline = prepared.compositePipeline();
            this.vk2$tileLocalCompositePipelineLayout = prepared.compositePipelineLayout();
            this.vk2$tileLocalCompositeDescriptorSet = prepared.compositeDescriptorSet();
            this.vk2$tileLocalWidth = width;
            this.vk2$tileLocalHeight = height;

            this.currentRenderPass = pass;
            return pass;
        } catch (Throwable t) {
            vk2$flushCommandStream();
            if (renderingOpened) {
                VulkanCoreDispatch.cmdEndRendering(cb);
            }
            if (debugGroupOpened) {
                this.device.instance().debug().endDebugGroup(cb);
                this.checkpointStorage.recordCheckpoint(
                        cb, CheckpointExtension.CheckpointType.END_RENDER_PASS, descriptor.label());
            }
            vk2$resetTileLocalOitActiveState();
            vk2$clearActivePassState();
            TileLocalOitCaps.tripRuntimeFallback("exception starting tile-local OIT pass: " + t.getMessage());
            return null;
        }
    }

    @Override
    public void vk2$armNextPassTileLocalOit(TileLocalOitPassRequest request) {
        this.vk2$pendingTileLocalRequest = request;
        this.vk2$lastTileLocalOitOutcome = 0;
    }

    @Override
    public void vk2$clearPendingTileLocalOitArm() {
        this.vk2$pendingTileLocalRequest = null;
    }

    @Override
    public boolean vk2$isTileLocalOitPassActive() {
        return this.vk2$tileLocalOitActive;
    }

    @Override
    public void vk2$markTileLocalOitReadyForComposite() {
        if (this.vk2$tileLocalOitActive && !this.vk2$tileLocalOitAborted) {
            this.vk2$tileLocalOitReadyForComposite = true;
        }
    }

    @Override
    public void vk2$abortTileLocalOitPass(String reason) {
        if (this.vk2$tileLocalOitActive) {
            this.vk2$tileLocalOitAborted = true;
            this.vk2$tileLocalOitReadyForComposite = false;
        }
    }

    @Override
    public int vk2$consumeLastPassTileLocalOitOutcome() {
        int out = this.vk2$lastTileLocalOitOutcome;
        this.vk2$lastTileLocalOitOutcome = 0;
        return out;
    }

    // =========================================================================
    // VulkanCommandEncoderVk2Access implementation
    // =========================================================================

    @Override
    public void vk2$hintNextPassDepthLoadDontCare() {
        this.vk2$deferredClears.hintNextPassDepthLoadDontCare();
    }

    @Override
    public void vk2$hintNextPassDepthStoreDontCare() {
        this.vk2$deferredClears.hintNextPassDepthStoreDontCare();
    }

    @Override
    public void vk2$clearDepthOpOverrides() {
        this.vk2$deferredClears.clearOverrides();
    }

    @Override
    public NativeCommandStreamEncoder vk2$commandStream() {
        NativeCommandStreamEncoder stream = this.vk2$cmdStream;
        if (stream != null) {
            return stream;
        }
        if (this.vk2$cmdStreamInitAttempted
                || !VulkanFastPathConfig.isNativeCommandStreamEnabled()
                || this.device == null
                || this.device.vkDevice() == null) {
            return null;
        }
        this.vk2$cmdStreamInitAttempted = true;
        stream = NativeCommandStreamEncoder.createForDevice(this.device.vkDevice().getCapabilities());
        this.vk2$cmdStream = stream;
        return stream;
    }

    @Override
    public void vk2$flushCommandStream() {
        NativeCommandStreamEncoder stream = this.vk2$cmdStream;
        if (stream != null && stream.hasPending()) {
            stream.flush();
        }
    }

    @Override
    public void vk2$resetFastPathTrackers() {
        vk2$flushCommandStream();
        if (this.currentRenderPass != null) {
            return;
        }
        vk2$endSuspendedRenderPass();
        vk2$completePendingPostSubmitIfAny();
        if (!this.vk2$deferredClears.isEmpty()) {
            this.vk2$deferredClears.flushAll(this.vk2$clearFlusher);
        }
        if (!this.vk2$layoutTracker.isEmpty()) {
            vk2$releaseAllOptimalImagesToGeneral(
                    this.currentCommandBuffer,
                    ScopedBarrierTracker.STAGE_ALL_COMMANDS,
                    ScopedBarrierTracker.ACCESS_MEMORY_READ | ScopedBarrierTracker.ACCESS_MEMORY_WRITE);
        }
        this.vk2$deferredClears.clearOverrides();
        this.vk2$barriers.reset();
        this.vk2$stateCache.invalidateAll();
        this.vk2$stateTrackerPool.forceReset();
        this.vk2$afterSwapchainBlitFlush = false;
    }

    @Override
    public RenderPassStateTracker vk2$borrowStateTracker() {
        return this.vk2$stateTrackerPool.borrow();
    }

    @Override
    public void vk2$releaseStateTracker(RenderPassStateTracker tracker) {
        this.vk2$stateTrackerPool.release(tracker);
    }

    @Override
    public void vk2$flushPendingClearForImage(long vkImage) {
        if (vkImage != 0L && this.currentRenderPass == null) {
            this.vk2$deferredClears.flushImage(vkImage, this.vk2$clearFlusher);
        }
    }

    @Override
    public void vk2$flushBeforeCompute() {
        vk2$flushCommandStream();
        if (this.currentRenderPass != null) {
            return;
        }
        vk2$endSuspendedRenderPass();
        vk2$completePendingPostSubmitIfAny();
        if (!this.vk2$deferredClears.isEmpty()) {
            this.vk2$deferredClears.flushAll(this.vk2$clearFlusher);
        }
        if (!this.vk2$layoutTracker.isEmpty()) {
            vk2$releaseAllOptimalImagesToGeneral(
                    this.commandBuffer(),
                    ScopedBarrierTracker.STAGE_COMPUTE_SHADER,
                    ScopedBarrierTracker.ACCESS_SHADER_READ
                            | ScopedBarrierTracker.ACCESS_SHADER_SAMPLED_READ
                            | ScopedBarrierTracker.ACCESS_SHADER_STORAGE_READ);
        }
        if (!vk2$canUseScopedBarriers()) {
            return;
        }
        if (this.vk2$barriers.computeBeforeCompute(vk2$meshShaderEnabled())) {
            vk2$emitTrackedBarrier(this.commandBuffer());
        }
    }

    @Override
    public void vk2$flushBeforeSwapchainBlit(long srcImage) {
        vk2$flushCommandStream();
        if (this.currentRenderPass != null) {
            return;
        }
        vk2$endSuspendedRenderPass();
        vk2$completePendingPostSubmitIfAny();
        if (srcImage != 0L) {
            this.vk2$deferredClears.flushImage(srcImage, this.vk2$clearFlusher);
        }
        VkCommandBuffer cb = this.currentCommandBuffer;
        boolean hasMemBarrier = vk2$canUseScopedBarriers()
                && this.vk2$barriers.computeBeforeSwapchainBlit()
                && cb != null;
        int optCount = this.vk2$layoutTracker.trackedCount();
        boolean elide = VulkanFastPathConfig.isElideEndOfCbBarriersEnabled();
        long discardedDepth = vk2$elidableDiscardedMainDepthImage(elide);
        if (discardedDepth == srcImage) {
            discardedDepth = 0L;
        }
        int emitCount = 0;
        for (int i = 0; i < optCount; i++) {
            long img = this.vk2$layoutTracker.imageAt(i);
            if (img == srcImage || !this.vk2$layoutTracker.shouldElideOnEndCb(i, discardedDepth, elide)) {
                emitCount++;
            }
        }
        if (emitCount > 0 && cb != null) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkImageMemoryBarrier2.Buffer imgBarriers = VkImageMemoryBarrier2.calloc(emitCount, stack);
                int out = 0;
                for (int i = 0; i < optCount; i++) {
                    long img = this.vk2$layoutTracker.imageAt(i);
                    boolean isBlitSrc = (img == srcImage);
                    if (!isBlitSrc && this.vk2$layoutTracker.shouldElideOnEndCb(i, discardedDepth, elide)) {
                        continue;
                    }
                    int aspect = this.vk2$layoutTracker.aspectMaskAt(i);
                    int oldLayout = this.vk2$layoutTracker.isDiscardedAcrossCb(i)
                            ? AttachmentLayoutTracker.VK_IMAGE_LAYOUT_UNDEFINED
                            : this.vk2$layoutTracker.layoutAt(i);
                    imgBarriers.get(out)
                            .sType$Default()
                            .srcStageMask(vk2$optimalSrcStageForAspect(aspect))
                            .srcAccessMask(vk2$optimalSrcAccess(oldLayout, aspect))
                            .dstStageMask(isBlitSrc
                                    ? ScopedBarrierTracker.STAGE_BLIT
                                    : (ScopedBarrierTracker.ATTACHMENT_STAGES
                                            | ScopedBarrierTracker.STAGE_FRAGMENT_SHADER
                                            | ScopedBarrierTracker.STAGE_TRANSFER))
                            .dstAccessMask(isBlitSrc
                                    ? ScopedBarrierTracker.ACCESS_TRANSFER_READ
                                    : (ScopedBarrierTracker.ATTACHMENT_RW_ACCESS
                                            | ScopedBarrierTracker.ACCESS_SHADER_SAMPLED_READ
                                            | ScopedBarrierTracker.ACCESS_TRANSFER_READ
                                            | ScopedBarrierTracker.ACCESS_TRANSFER_WRITE))
                            .oldLayout(oldLayout)
                            .newLayout(AttachmentLayoutTracker.VK_IMAGE_LAYOUT_GENERAL)
                            .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                            .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                            .image(img);
                    imgBarriers.get(out).subresourceRange()
                            .aspectMask(aspect)
                            .baseMipLevel(0)
                            .levelCount(this.vk2$layoutTracker.mipLevelsAt(i))
                            .baseArrayLayer(0)
                            .layerCount(this.vk2$layoutTracker.layerCountAt(i));
                    out++;
                }
                this.vk2$layoutTracker.finishEndOfCbRelease(discardedDepth, elide);

                VkDependencyInfo depInfo = VkDependencyInfo.calloc(stack)
                        .sType$Default()
                        .pImageMemoryBarriers(imgBarriers);
                if (hasMemBarrier) {
                    VkMemoryBarrier2.Buffer memBarrier = VkMemoryBarrier2.calloc(1, stack).sType$Default();
                    memBarrier.srcStageMask(this.vk2$barriers.lastSrcStageMask());
                    memBarrier.srcAccessMask(this.vk2$barriers.lastSrcAccessMask());
                    memBarrier.dstStageMask(this.vk2$barriers.lastDstStageMask());
                    memBarrier.dstAccessMask(this.vk2$barriers.lastDstAccessMask());
                    depInfo.pMemoryBarriers(memBarrier);
                }
                VulkanCoreDispatch.cmdPipelineBarrier2(cb, depInfo);
            }
        } else {
            if (optCount > 0) {
                this.vk2$layoutTracker.finishEndOfCbRelease(discardedDepth, elide);
            }
            if (hasMemBarrier) {
                vk2$emitTrackedBarrier(cb);
            }
        }
        this.vk2$afterSwapchainBlitFlush = true;
    }

    @Override
    public void vk2$recordBufferRead(long vkBuffer) {
        if (vk2$canUseScopedBarriers()) {
            this.vk2$barriers.recordBufferRead(vkBuffer);
        }
    }

    @Override
    public void vk2$recordImageSampled(long vkImage) {
        if (vk2$canUseScopedBarriers()) {
            this.vk2$barriers.recordImageSampled(vkImage);
        }
    }

    @Override
    public void vk2$ensureSampledImageReadyInsidePass(long vkImage) {
        if (vkImage == 0L || this.currentRenderPass == null || this.currentCommandBuffer == null) {
            return;
        }
        if (vk2$serveMainSampledInDirectFrame(vkImage)) {
            return;
        }
        boolean hasClear = this.vk2$deferredClears.hasPendingClear(vkImage);
        boolean isDirty = vk2$canUseScopedBarriers()
                && this.vk2$barriers.isAttachmentDirtyForShaderRead(vkImage);
        boolean isOptimal = this.vk2$layoutTracker.needsGeneralRelease(vkImage);
        boolean isAttached = vk2$isActivePassAttachment(vkImage);
        boolean continuedSelfSample = isAttached && (isOptimal || this.vk2$coalescer.isOpenPassContinued());
        if (!hasClear && !isDirty && !isOptimal && !continuedSelfSample) {
            return;
        }
        if (isAttached && !continuedSelfSample) {
            // Never split on a same-pass self-attachment feedback reference already in GENERAL
            return;
        }
        if (this.vk2$tileLocalOitActive) {
            // Never split a tile-local OIT pass (STORE_OP_DONT_CARE would discard tile SRAM);
            // all sampled OIT targets were already flushed before cmdBeginRendering.
            TileLocalOitCaps.tripRuntimeFallback("unexpected dirty sampled image mid tile-local OIT pass");
            vk2$abortTileLocalOitPass("unexpected dirty sampled image mid tile-local OIT pass");
            return;
        }
        VkCommandBuffer cb = this.currentCommandBuffer;
        if (!VulkanCoreDispatch.hasDynamicRendering(cb)) {
            // Cannot split dynamic rendering when neither VK13 nor VK_KHR_dynamic_rendering is available
            return;
        }

        // Safely split dynamic rendering so clear/layout-release/barrier execute outside
        // vkCmdBeginRendering. Flush any buffered render-pass commands first so prior draws
        // execute before cmdEndRendering.
        if (this.vk2$activeDepthStoreDontCare && EphemeralMainDepth.isMainDepth(this.vk2$activeDepthImage)) {
            EphemeralMainDepth.onMidPassSplitDuringEphemeralPass(this.vk2$activeDepthImage);
            this.vk2$activeDepthStoreDontCare = false;
            this.vk2$activeDepthStoreDontCareCoalesceable = false;
        }
        vk2$flushCommandStream();
        VulkanCoreDispatch.cmdEndRendering(cb);
        if (hasClear) {
            this.vk2$deferredClears.flushImage(vkImage, this.vk2$clearFlusher);
        }
        long sampleDstStages = ScopedBarrierTracker.STAGE_VERTEX_SHADER
                | ScopedBarrierTracker.STAGE_FRAGMENT_SHADER
                | (vk2$meshShaderEnabled() ? ScopedBarrierTracker.STAGE_MESH_SHADER_EXT : 0L);
        if (isOptimal) {
            vk2$releaseImageToGeneral(
                    cb,
                    vkImage,
                    sampleDstStages | (isAttached ? ScopedBarrierTracker.ATTACHMENT_STAGES : 0L),
                    ScopedBarrierTracker.ACCESS_SHADER_SAMPLED_READ
                            | (isAttached ? ScopedBarrierTracker.ATTACHMENT_RW_ACCESS : 0L));
        }
        if (isDirty || continuedSelfSample) {
            if (this.vk2$barriers.computeFlushDirtyAttachmentForSampledRead(vk2$meshShaderEnabled())) {
                vk2$emitTrackedBarrier(cb);
            }
        }
        this.vk2$coalescer.clearOpenPassContinued();
        vk2$resumeActiveRendering(cb);
    }

    // =========================================================================
    // Direct-to-swapchain frames (see DirectSwapchain)
    // =========================================================================

    @Override
    public boolean vk2$canRenderDirect() {
        return VulkanFastPathConfig.isDeferredClearFusionEnabled() && vk2$canUseScopedBarriers();
    }

    @Override
    public boolean vk2$canUseEphemeralMainDepth() {
        return vk2$hasDynamicRendering()
                && VulkanFastPathConfig.isDeferredClearFusionEnabled()
                && vk2$canUseScopedBarriers();
    }

    @Unique
    private static void vk2$mirrorRectInDirectPass(VkRect2D rect) {
        if (!DirectSwapchain.passFlipped()) {
            return;
        }
        int fbHeight = DirectSwapchain.framebufferHeight();
        int y = rect.offset().y();
        int height = rect.extent().height();
        rect.offset().y(DirectSwapchainFlip.rectY(fbHeight, y, height));
        rect.extent().height(DirectSwapchainFlip.rectHeight(fbHeight, y, height));
    }

    /** Runs first in every createRenderPass(): starts the direct frame and mirrors its main passes. */
    @Unique
    private void vk2$prepareDirectPass(RenderPassDescriptor descriptor, boolean tileLocalOit) {
        DirectSwapchain.setPassFlipped(false);
        if (DirectSwapchain.phase() == DirectSwapchain.Phase.IDLE || this.currentRenderPass != null) {
            return;
        }
        List<RenderPassDescriptor.Attachment<Optional<Vector4fc>>> colors = descriptor.colorAttachments();
        VulkanGpuTexture mainColor = null;
        for (int i = 0; i < colors.size(); i++) {
            RenderPassDescriptor.Attachment<Optional<Vector4fc>> att = colors.get(i);
            if (att != null
                    && att.textureView() instanceof VulkanGpuTextureView view
                    && DirectSwapchain.isMainColor(view.texture().vkImage())) {
                mainColor = view.texture();
            }
        }
        RenderPassDescriptor.Attachment<OptionalDouble> depth = descriptor.depthAttachment();
        boolean mainDepth = depth != null
                && depth.textureView() instanceof VulkanGpuTextureView depthView
                && DirectSwapchain.isMainDepth(depthView.texture().vkImage());
        if (mainColor == null && !mainDepth && !tileLocalOit) {
            return;
        }
        if (mainColor == null || colors.size() != 1 || tileLocalOit) {
            if (DirectSwapchain.isArmed()) {
                DirectSwapchain.disarm(DirectSwapchainPolicy.Fallback.UNSUPPORTED_PASS);
            } else {
                // Too late for this frame. A pass with the swapchain image among several attachments
                // stays valid, but skips its draws: there are no pipelines for that combination.
                DirectSwapchain.reportUnexpectedAccess(DirectSwapchainPolicy.Fallback.UNSUPPORTED_PASS);
                DirectSwapchain.setPassFlipped(mainColor != null);
            }
            return;
        }
        if (DirectSwapchain.isActive() || vk2$activateDirectFrame(mainColor)) {
            DirectSwapchain.setPassFlipped(true);
        }
    }

    /** ARMED -> ACTIVE: waits for the acquired image and moves main color's pending clear to it. */
    @Unique
    private boolean vk2$activateDirectFrame(VulkanGpuTexture mainColor) {
        if (!vk2$canRenderDirect() || GpuDrivenTerrainController.isFrameActive()) {
            DirectSwapchain.disarm(DirectSwapchainPolicy.Fallback.FAST_PATHS_OFF);
            return false;
        }
        if (!this.vk2$deferredClears.hasPendingClear(mainColor.vkImage())) {
            // Something already drew into, copied from or cleared the real image this frame.
            DirectSwapchain.disarm(DirectSwapchainPolicy.Fallback.MAIN_TOUCHED_EARLY);
            return false;
        }
        DirectSwapchainSurfaceAccess surface = DirectSwapchainFrame.acquire();
        if (surface == null) {
            return false;
        }
        long swapImage = surface.vk2$acquiredImage();
        this.vk2$keepClearsPending = true;
        try {
            this.waitSemaphore(
                    surface.vk2$acquiredWaitSemaphore(), 0L, ScopedBarrierTracker.STAGE_COLOR_ATTACHMENT_OUTPUT);
        } finally {
            this.vk2$keepClearsPending = false;
        }
        this.vk2$deferredClears.rekeyImage(mainColor.vkImage(), swapImage);
        if (VulkanFastPathConfig.isElideSwapAcquireBarrierEnabled()
                && vk2$hasDynamicRendering()
                && vk2$hasSynchronization2()) {
            // Defer UNDEFINED -> COLOR_ATTACHMENT_OPTIMAL (or GENERAL on fallback) so the first
            // render pass fuses it into its pass-start barrier batch instead of emitting an extra
            // UNDEFINED -> GENERAL transition right before UNDEFINED -> COLOR_ATTACHMENT_OPTIMAL.
            this.vk2$layoutTracker.markAcquiredUndefined(swapImage);
            if (VulkanFastPathConfig.statsEnabled) {
                VulkanFastPathConfig.STAT_SWAP_ACQUIRE_BARRIERS_ELIDED.incrementAndGet();
            }
        } else {
            // The source stage matches the semaphore wait, so the layout change happens after the acquire.
            vk2$transitionSwapImage(
                    this.commandBuffer(),
                    swapImage,
                    ScopedBarrierTracker.STAGE_COLOR_ATTACHMENT_OUTPUT,
                    ScopedBarrierTracker.ACCESS_NONE,
                    ScopedBarrierTracker.STAGE_COLOR_ATTACHMENT_OUTPUT
                            | ScopedBarrierTracker.STAGE_CLEAR
                            | ScopedBarrierTracker.STAGE_TRANSFER,
                    ScopedBarrierTracker.ACCESS_COLOR_ATTACHMENT_READ
                            | ScopedBarrierTracker.ACCESS_COLOR_ATTACHMENT_WRITE
                            | ScopedBarrierTracker.ACCESS_TRANSFER_WRITE,
                    AttachmentLayoutTracker.VK_IMAGE_LAYOUT_UNDEFINED,
                    AttachmentLayoutTracker.VK_IMAGE_LAYOUT_GENERAL);
        }
        DirectSwapchain.activate(
                swapImage, surface.vk2$acquiredImageView(), mainColor.getWidth(0), mainColor.getHeight(0));
        return true;
    }

    @Override
    public void vk2$finishDirectFrame(long presentSemaphore) {
        vk2$flushCommandStream();
        vk2$endSuspendedRenderPass();
        vk2$completePendingPostSubmitIfAny();
        long swapImage = DirectSwapchain.swapImage();
        this.vk2$deferredClears.flushImage(swapImage, this.vk2$clearFlusher);
        boolean present = presentSemaphore != 0L;
        int swapLayout = this.vk2$layoutTracker.currentLayout(swapImage);
        boolean fromUndefined = swapLayout == AttachmentLayoutTracker.VK_IMAGE_LAYOUT_UNDEFINED;
        vk2$transitionSwapImage(
                this.commandBuffer(),
                swapImage,
                fromUndefined
                        ? ScopedBarrierTracker.STAGE_COLOR_ATTACHMENT_OUTPUT
                        : (ScopedBarrierTracker.STAGE_COLOR_ATTACHMENT_OUTPUT
                                | ScopedBarrierTracker.STAGE_CLEAR
                                | ScopedBarrierTracker.STAGE_TRANSFER),
                fromUndefined
                        ? ScopedBarrierTracker.ACCESS_NONE
                        : (ScopedBarrierTracker.ACCESS_COLOR_ATTACHMENT_WRITE
                                | ScopedBarrierTracker.ACCESS_TRANSFER_WRITE),
                present
                        ? ScopedBarrierTracker.STAGE_COLOR_ATTACHMENT_OUTPUT
                        : ScopedBarrierTracker.STAGE_BLIT | ScopedBarrierTracker.STAGE_TRANSFER,
                present ? ScopedBarrierTracker.ACCESS_NONE : ScopedBarrierTracker.ACCESS_TRANSFER_WRITE,
                swapLayout,
                present
                        ? KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR
                        : AttachmentLayoutTracker.VK_IMAGE_LAYOUT_GENERAL);
        this.vk2$layoutTracker.discardImage(swapImage);
        if (present && VulkanFastPathConfig.isElideEndOfCbBarriersEnabled() && vk2$canUseScopedBarriers()) {
            this.vk2$barriers.clearPresentedImage(swapImage);
        }
        DirectSwapchain.finishFrame();
        if (present) {
            this.signalSemaphore(presentSemaphore, 0L, ScopedBarrierTracker.STAGE_COLOR_ATTACHMENT_OUTPUT);
        }
    }

    @Unique
    private static void vk2$transitionSwapImage(
            VkCommandBuffer cb,
            long image,
            long srcStage,
            long srcAccess,
            long dstStage,
            long dstAccess,
            int oldLayout,
            int newLayout) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageMemoryBarrier2.Buffer barrier = VkImageMemoryBarrier2.calloc(1, stack);
            barrier.get(0)
                    .sType$Default()
                    .srcStageMask(srcStage)
                    .srcAccessMask(srcAccess)
                    .dstStageMask(dstStage)
                    .dstAccessMask(dstAccess)
                    .oldLayout(oldLayout)
                    .newLayout(newLayout)
                    .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .image(image);
            barrier.get(0).subresourceRange()
                    .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .baseMipLevel(0)
                    .levelCount(1)
                    .baseArrayLayer(0)
                    .layerCount(1);
            VulkanCoreDispatch.cmdPipelineBarrier2(
                    cb, VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(barrier));
        }
    }

    /** Rebuilds the real main color, with its usual orientation, for a reader the policy missed. */
    @Unique
    private void vk2$copyDirectImageToMain(VkCommandBuffer cb) {
        long swapImage = DirectSwapchain.swapImage();
        long mainImage = DirectSwapchain.mainColorImage();
        this.vk2$deferredClears.flushImage(swapImage, this.vk2$clearFlusher);
        long allAccess = ScopedBarrierTracker.ACCESS_MEMORY_READ | ScopedBarrierTracker.ACCESS_MEMORY_WRITE;
        vk2$releaseImageToGeneral(cb, swapImage, ScopedBarrierTracker.STAGE_ALL_COMMANDS, allAccess);
        vk2$releaseImageToGeneral(cb, mainImage, ScopedBarrierTracker.STAGE_ALL_COMMANDS, allAccess);
        int width = DirectSwapchain.framebufferWidth();
        int height = DirectSwapchain.framebufferHeight();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack).sType$Default();
            barrier.srcStageMask(ScopedBarrierTracker.STAGE_ALL_COMMANDS)
                    .srcAccessMask(ScopedBarrierTracker.ACCESS_MEMORY_WRITE)
                    .dstStageMask(ScopedBarrierTracker.STAGE_ALL_COMMANDS)
                    .dstAccessMask(allAccess);
            VkDependencyInfo dependency = VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(barrier);
            VulkanCoreDispatch.cmdPipelineBarrier2(cb, dependency);

            VkImageBlit.Buffer region = VkImageBlit.calloc(1, stack);
            region.srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            region.srcOffsets(1).set(width, height, 1);
            region.dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            region.dstOffsets(0).set(0, height, 0);
            region.dstOffsets(1).set(width, 0, 1);
            VK10.vkCmdBlitImage(
                    cb,
                    swapImage,
                    AttachmentLayoutTracker.VK_IMAGE_LAYOUT_GENERAL,
                    mainImage,
                    AttachmentLayoutTracker.VK_IMAGE_LAYOUT_GENERAL,
                    region,
                    VK10.VK_FILTER_NEAREST);

            VulkanCoreDispatch.cmdPipelineBarrier2(cb, dependency);
        }
    }

    @Unique
    private void vk2$logMainSampledCallerIfBenchTelemetry(String triggerKind) {
        if (!BenchTelemetry.ENABLED || DirectSwapchain.hasLoggedMainSampledCaller()) {
            return;
        }
        String passLabel = null;
        String pipelineName = null;
        VulkanRenderPass pass = this.currentRenderPass;
        if ((Object) pass instanceof VulkanRenderPassTileLocalAccess access) {
            passLabel = access.vk2$debugPassLabel();
            pipelineName = access.vk2$debugPipelineName();
        }
        String caller = BenchTelemetry.firstExternalStackFrame(Thread.currentThread().getStackTrace());
        DirectSwapchain.reportMainSampledCallerOnce(triggerKind, passLabel, pipelineName, caller);
    }

    /** Returns {@code true} if {@code vkImage} was main color and is now ready to be sampled. */
    @Unique
    private boolean vk2$serveMainSampledInDirectFrame(long vkImage) {
        EphemeralMainDepth.checkDepthRead(vkImage, "shader sampled mainDepth");
        DirectSwapchain.observeMainColorRead(vkImage);
        if (DirectSwapchain.isUnexpectedDepthRead(vkImage)) {
            DirectSwapchain.reportUnexpectedAccess(DirectSwapchainPolicy.Fallback.MAIN_DEPTH_READ);
            return false;
        }
        if (!DirectSwapchain.isMainColor(vkImage)) {
            if (DirectSwapchain.isStaleMainColor(vkImage)) {
                vk2$logMainSampledCallerIfBenchTelemetry("shader-sample-stale");
                DirectSwapchain.reportUnexpectedAccess(DirectSwapchainPolicy.Fallback.MAIN_SAMPLED);
            }
            return false;
        }
        vk2$logMainSampledCallerIfBenchTelemetry("shader-sample");
        DirectSwapchain.reportUnexpectedAccess(DirectSwapchainPolicy.Fallback.MAIN_SAMPLED);
        if (DirectSwapchain.isArmed()) {
            DirectSwapchain.disarm(DirectSwapchainPolicy.Fallback.MAIN_SAMPLED);
            return false;
        }
        if (this.vk2$activeDepthStoreDontCare && EphemeralMainDepth.isMainDepth(this.vk2$activeDepthImage)) {
            EphemeralMainDepth.onMidPassSplitDuringEphemeralPass(this.vk2$activeDepthImage);
            this.vk2$activeDepthStoreDontCare = false;
            this.vk2$activeDepthStoreDontCareCoalesceable = false;
        }
        VkCommandBuffer cb = this.currentCommandBuffer;
        vk2$flushCommandStream();
        VulkanCoreDispatch.cmdEndRendering(cb);
        vk2$copyDirectImageToMain(cb);
        this.vk2$coalescer.clearOpenPassContinued();
        vk2$resumeActiveRendering(cb);
        return true;
    }

    @Unique
    private void vk2$checkMainTransferRead(VkCommandBuffer cb, long srcImage, String triggerKind) {
        EphemeralMainDepth.checkDepthRead(srcImage, "transfer read of mainDepth");
        if (!DirectSwapchainScreenshots.isReplaying()) {
            DirectSwapchain.observeMainColorRead(srcImage);
        }
        if (DirectSwapchain.isUnexpectedDepthRead(srcImage)) {
            DirectSwapchain.reportUnexpectedAccess(DirectSwapchainPolicy.Fallback.MAIN_DEPTH_READ);
        } else if (DirectSwapchain.isActive() && DirectSwapchain.isMainColor(srcImage)) {
            vk2$logMainSampledCallerIfBenchTelemetry(triggerKind);
            DirectSwapchain.reportUnexpectedAccess(DirectSwapchainPolicy.Fallback.MAIN_SAMPLED);
            vk2$copyDirectImageToMain(cb);
        } else if (DirectSwapchain.isStaleMainColor(srcImage)) {
            vk2$logMainSampledCallerIfBenchTelemetry(triggerKind + "-stale");
            DirectSwapchain.reportUnexpectedAccess(DirectSwapchainPolicy.Fallback.MAIN_SAMPLED);
            DirectSwapchain.disarm(DirectSwapchainPolicy.Fallback.MAIN_SAMPLED);
        }
    }

    @Unique
    private void vk2$checkMainTransferWrite(long dstImage) {
        if (!DirectSwapchain.isMainColor(dstImage)) {
            return;
        }
        if (DirectSwapchain.isArmed()) {
            DirectSwapchain.disarm(DirectSwapchainPolicy.Fallback.MAIN_WRITTEN);
        } else {
            DirectSwapchain.reportUnexpectedAccess(DirectSwapchainPolicy.Fallback.MAIN_WRITTEN);
        }
    }

    // =========================================================================
    // Present-before-wait guards on command-pool / encoder entry points
    // =========================================================================

    @Inject(method = "allocateAndBeginTransientCommandBuffer", at = @At("HEAD"), require = 0)
    private void borealium$completeDeferredPostSubmitBeforeAlloc(CallbackInfoReturnable<VkCommandBuffer> cir) {
        vk2$completePendingPostSubmitIfAny();
    }

    @Inject(method = "commandBuffer", at = @At("HEAD"), require = 0)
    private void borealium$completeDeferredPostSubmitBeforeCb(CallbackInfoReturnable<VkCommandBuffer> cir) {
        this.vk2$afterSwapchainBlitFlush = false;
        if (this.currentRenderPass == null
                && this.vk2$coalescer.hasSuspendedPass()
                && !this.vk2$coalescer.isEndingSuspendedPass()) {
            vk2$endSuspendedRenderPass();
        }
        vk2$completePendingPostSubmitIfAny();
    }

    @Inject(method = "objectInitCommandBuffer", at = @At("HEAD"), require = 0)
    private void borealium$completeDeferredPostSubmitBeforeInitCb(CallbackInfoReturnable<VkCommandBuffer> cir) {
        vk2$completePendingPostSubmitIfAny();
    }

    @Inject(method = "destroy", at = @At("HEAD"), require = 1)
    private void borealium$cleanupBeforeDestroy(CallbackInfo ci) {
        vk2$completePendingPostSubmitIfAny();
        this.vk2$pendingTileLocalRequest = null;
        vk2$resetTileLocalOitActiveState();
        this.vk2$lastTileLocalOitOutcome = 0;
        NativeCommandStreamEncoder stream = this.vk2$cmdStream;
        if (stream != null) {
            this.vk2$cmdStream = null;
            stream.close();
        }
        this.vk2$coalescer.reset();
        this.vk2$layoutTracker.clear();
        this.vk2$stateCache.invalidateAll();
        this.vk2$afterSwapchainBlitFlush = false;
        this.vk2$inSubmitEndCb = false;
        this.vk2$deferredClears.clearAllWithoutFlush();
        this.vk2$barriers.reset();
        vk2$clearActivePassState();
    }

    // =========================================================================
    // Deferred whole-image clears -> LOAD_OP_CLEAR fusion
    // =========================================================================

    @Inject(method = "clearColorTexture", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$deferClearColorTexture(GpuTexture texture, Vector4fc color, CallbackInfo ci) {
        if (!(texture instanceof VulkanGpuTexture vkTex) || color == null) {
            return;
        }
        long image = DirectSwapchain.attachmentImage(vkTex.vkImage());
        if (vk2$canUseDeferredClears()) {
            this.vk2$deferredClears.recordColorClear(
                    image, texture, color.x(), color.y(), color.z(), color.w());
            ci.cancel();
            return;
        }
        this.vk2$deferredClears.discardImage(image);
        vk2$endSuspendedRenderPass();
        VkCommandBuffer cb = this.commandBuffer();
        vk2$releaseImageToGeneral(
                cb,
                image,
                ScopedBarrierTracker.STAGE_CLEAR,
                ScopedBarrierTracker.ACCESS_TRANSFER_WRITE);
        if (vk2$canUseScopedBarriers()
                && this.vk2$barriers.computeBeforeStandaloneClear(image, vk2$meshShaderEnabled())) {
            vk2$emitTrackedBarrier(cb);
        }
    }

    @Inject(method = "clearDepthTexture", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$deferClearDepthTexture(GpuTexture texture, double depth, CallbackInfo ci) {
        if (!(texture instanceof VulkanGpuTexture vkTex)) {
            return;
        }
        if (vk2$canUseDeferredClears()) {
            this.vk2$deferredClears.recordDepthClear(vkTex.vkImage(), texture, depth);
            ci.cancel();
            return;
        }
        this.vk2$deferredClears.discardImage(vkTex.vkImage());
        vk2$endSuspendedRenderPass();
        VkCommandBuffer cb = this.commandBuffer();
        vk2$releaseImageToGeneral(
                cb,
                vkTex.vkImage(),
                ScopedBarrierTracker.STAGE_CLEAR,
                ScopedBarrierTracker.ACCESS_TRANSFER_WRITE);
        if (vk2$canUseScopedBarriers()
                && this.vk2$barriers.computeBeforeStandaloneClear(vkTex.vkImage(), vk2$meshShaderEnabled())) {
            vk2$emitTrackedBarrier(cb);
        }
    }

    @Inject(
            method = "clearColorAndDepthTextures(Lcom/mojang/renderpearl/api/textures/GpuTexture;Lorg/joml/Vector4fc;Lcom/mojang/renderpearl/api/textures/GpuTexture;D)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void borealium$deferClearColorAndDepthTextures(
            GpuTexture colorTexture,
            Vector4fc color,
            GpuTexture depthTexture,
            double depth,
            CallbackInfo ci) {
        if (!(colorTexture instanceof VulkanGpuTexture vkColor)
                || !(depthTexture instanceof VulkanGpuTexture vkDepth)
                || color == null) {
            return;
        }
        long colorImage = DirectSwapchain.attachmentImage(vkColor.vkImage());
        if (vk2$canUseDeferredClears()) {
            this.vk2$deferredClears.recordColorClear(
                    colorImage, colorTexture, color.x(), color.y(), color.z(), color.w());
            this.vk2$deferredClears.recordDepthClear(
                    vkDepth.vkImage(), depthTexture, depth);
            ci.cancel();
            return;
        }
        this.vk2$deferredClears.discardImage(colorImage);
        this.vk2$deferredClears.discardImage(vkDepth.vkImage());
        vk2$endSuspendedRenderPass();
        VkCommandBuffer cb = this.commandBuffer();
        vk2$releaseImageToGeneral(
                cb,
                colorImage,
                ScopedBarrierTracker.STAGE_CLEAR,
                ScopedBarrierTracker.ACCESS_TRANSFER_WRITE);
        vk2$releaseImageToGeneral(
                cb,
                vkDepth.vkImage(),
                ScopedBarrierTracker.STAGE_CLEAR,
                ScopedBarrierTracker.ACCESS_TRANSFER_WRITE);
        if (vk2$canUseScopedBarriers()) {
            boolean mesh = vk2$meshShaderEnabled();
            if (this.vk2$barriers.computeBeforeStandaloneClear(colorImage, mesh)) {
                vk2$emitTrackedBarrier(cb);
            }
            if (this.vk2$barriers.computeBeforeStandaloneClear(vkDepth.vkImage(), mesh)) {
                vk2$emitTrackedBarrier(cb);
            }
        }
    }

    @Inject(
            method = "clearColorAndDepthTextures(Lcom/mojang/renderpearl/api/textures/GpuTexture;Lorg/joml/Vector4fc;Lcom/mojang/renderpearl/api/textures/GpuTexture;DIIIII)V",
            at = @At("HEAD"),
            require = 0
    )
    private void borealium$flushBeforeScissoredClear(
            GpuTexture colorTexture,
            Vector4fc color,
            GpuTexture depthTexture,
            double depth,
            int scissorX,
            int scissorY,
            int scissorWidth,
            int scissorHeight,
            int mipLevel,
            CallbackInfo ci) {
        if (colorTexture instanceof VulkanGpuTexture vkColor) {
            this.vk2$deferredClears.flushImage(
                    DirectSwapchain.attachmentImage(vkColor.vkImage()), this.vk2$clearFlusher);
        }
        if (depthTexture instanceof VulkanGpuTexture vkDepth) {
            this.vk2$deferredClears.flushImage(vkDepth.vkImage(), this.vk2$clearFlusher);
        }
    }

    @WrapOperation(
            method = "clearColorAndDepthTextures(Lcom/mojang/renderpearl/api/textures/GpuTexture;Lorg/joml/Vector4fc;Lcom/mojang/renderpearl/api/textures/GpuTexture;DIIIII)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK12;vkCmdClearAttachments(Lorg/lwjgl/vulkan/VkCommandBuffer;Lorg/lwjgl/vulkan/VkClearAttachment$Buffer;Lorg/lwjgl/vulkan/VkClearRect$Buffer;)V"
            ),
            require = 0
    )
    private void borealium$flushStreamBeforeClearAttachments(
            VkCommandBuffer cb,
            VkClearAttachment.Buffer attachments,
            VkClearRect.Buffer rects,
            Operation<Void> original) {
        vk2$flushCommandStream();
        for (int i = rects.position(); i < rects.limit(); i++) {
            vk2$mirrorRectInDirectPass(rects.get(i).rect());
        }
        original.call(cb, attachments, rects);
    }

    /** A clear of main color lands on the image that stands in for it. */
    @WrapOperation(
            method = "clearColorTextureUnsynced",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanGpuTexture;vkImage()J"
            ),
            require = 1
    )
    private long borealium$clearDirectColorImage(VulkanGpuTexture texture, Operation<Long> original) {
        return DirectSwapchain.attachmentImage(original.call(texture));
    }

    @WrapOperation(
            method = {
                    "clearColorTexture",
                    "clearDepthTexture",
                    "clearColorAndDepthTextures(Lcom/mojang/renderpearl/api/textures/GpuTexture;Lorg/joml/Vector4fc;Lcom/mojang/renderpearl/api/textures/GpuTexture;D)V"
            },
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder;memoryBarrier(Lorg/lwjgl/system/MemoryStack;)V"
            ),
            require = 0
    )
    private void borealium$replaceStandaloneClearBarrier(
            VulkanCommandEncoder instance,
            MemoryStack stack,
            Operation<Void> original) {
        if (vk2$canUseScopedBarriers()) {
            this.vk2$barriers.afterStandaloneClear();
            if (VulkanFastPathConfig.statsEnabled) {
                VulkanFastPathConfig.STAT_GLOBAL_BARRIERS_ELIMINATED.incrementAndGet();
            }
            return;
        }
        original.call(instance, stack);
    }

    // =========================================================================
    // Render pass clear fusion, ephemeral depth ops, and scoped pass barriers
    // =========================================================================

    @Unique
    private boolean vk2$hasActiveCheckpoints() {
        if (!this.vk2$checkpointsChecked) {
            this.vk2$checkpointsActive = this.checkpointStorage != null
                    && !this.checkpointStorage.getClass().getName().endsWith("NoopCheckpointStorage");
            this.vk2$checkpointsChecked = true;
        }
        return this.vk2$checkpointsActive;
    }

    @SuppressWarnings("unchecked")
    @Inject(method = "createRenderPass", at = @At("HEAD"), cancellable = true, require = 1)
    private void borealium$prepareRenderPassClearsAndBarriers(
            RenderPassDescriptor descriptor,
            CallbackInfoReturnable<RenderPassBackend> cir) {
        if (PresentOrderCoordinator.INSTANCE.hasPendingPostSubmit()) {
            vk2$flushCommandStream();
            vk2$completePendingPostSubmitIfAny();
        }
        vk2$resetPendingPassFuse();

        TileLocalOitPassRequest tileLocalReq = this.vk2$pendingTileLocalRequest;
        this.vk2$pendingTileLocalRequest = null;
        if (DirectSwapchain.isArmed()) {
            // Activating a direct frame waits on the acquire semaphore and transitions the swap image.
            vk2$flushCommandStream();
        }
        vk2$prepareDirectPass(descriptor, tileLocalReq != null);
        // The merged OIT pass attaches the real main target, so a direct frame takes the normal path.
        if (tileLocalReq != null && !DirectSwapchain.isActive()) {
            vk2$flushCommandStream();
            vk2$clearActivePassState();
            VulkanRenderPass tilePass = vk2$tryBeginTileLocalOitPass(descriptor, tileLocalReq);
            if (tilePass != null) {
                cir.setReturnValue(tilePass);
                return;
            }
        }

        int depthLoadOverride = this.vk2$deferredClears.consumeNextPassDepthLoadOpOverride();
        int depthStoreOverride = this.vk2$deferredClears.consumeNextPassDepthStoreOpOverride();

        List<RenderPassDescriptor.Attachment<Optional<Vector4fc>>> colorList = descriptor.colorAttachments();
        int colorCount = colorList.size();
        vk2$ensureColorCapacity(colorCount);
        RenderPass.RenderArea area = descriptor.renderArea();
        RenderPassDescriptor.Attachment<OptionalDouble> depthAtt = descriptor.depthAttachment();

        // Compute outputWidth / outputHeight identically to RenderPearl's createRenderPass()
        int outWidth = 0;
        int outHeight = 0;
        if (!colorList.isEmpty()) {
            for (int i = 0; i < colorCount; i++) {
                RenderPassDescriptor.Attachment<Optional<Vector4fc>> att = colorList.get(i);
                if (att != null && att.textureView() != null) {
                    outWidth = att.textureView().getWidth(0);
                    outHeight = att.textureView().getHeight(0);
                }
            }
        } else if (depthAtt != null && depthAtt.textureView() != null) {
            outWidth = depthAtt.textureView().getWidth(0);
            outHeight = depthAtt.textureView().getHeight(0);
        }

        // Fast path: attempt to continue an already-open suspended dynamic render pass
        // without issuing vkCmdEndRendering / vkCmdBeginRendering (zero TBDR tile flush/reload!).
        if (this.vk2$coalescer.hasSuspendedPass()
                && this.currentRenderPass == null
                && vk2$canCoalesceRenderPasses()) {
            boolean anyColorClearOrDeferred = false;
            for (int i = 0; i < colorCount; i++) {
                RenderPassDescriptor.Attachment<Optional<Vector4fc>> att = colorList.get(i);
                if (att != null && att.textureView() instanceof VulkanGpuTextureView vkView) {
                    long texImage = vkView.texture().vkImage();
                    this.vk2$scratchColorViewHandles[i] =
                            DirectSwapchain.attachmentView(vkView.vkImageView(), texImage);
                    long img = DirectSwapchain.attachmentImage(texImage);
                    if ((att.clearValue() != null && att.clearValue().isPresent())
                            || this.vk2$deferredClears.hasPendingClear(img)) {
                        anyColorClearOrDeferred = true;
                    }
                } else {
                    this.vk2$scratchColorViewHandles[i] = 0L;
                }
            }

            long depthViewHandle = 0L;
            long depthImgForCont = 0L;
            boolean explicitDepthClear = false;
            double clearDepthVal = 0.0;
            boolean deferredDepthClear = false;
            boolean depthClearDisallowed = (depthLoadOverride >= 0 || depthStoreOverride >= 0);
            if (depthAtt != null && depthAtt.textureView() instanceof VulkanGpuTextureView vkDepthView) {
                depthViewHandle = vkDepthView.vkImageView();
                VulkanGpuTexture vkDepthTex = vkDepthView.texture();
                depthImgForCont = vkDepthTex.vkImage();
                if (depthAtt.clearValue() != null && depthAtt.clearValue().isPresent()) {
                    explicitDepthClear = true;
                    clearDepthVal = depthAtt.clearValue().getAsDouble();
                } else if (this.vk2$deferredClears.hasPendingClear(depthImgForCont)) {
                    boolean fullCov = DeferredClearTracker.isFullImageCoverage(
                            vkDepthView.baseMipLevel(),
                            vkDepthView.mipLevels(),
                            vkDepthTex.getMipLevels(),
                            vkDepthTex.getDepthOrLayers(),
                            area.x(),
                            area.y(),
                            area.width(),
                            area.height(),
                            vkDepthTex.getWidth(0),
                            vkDepthTex.getHeight(0));
                    if (fullCov) {
                        deferredDepthClear = true;
                    } else {
                        depthClearDisallowed = true;
                    }
                }
            }

            VkCommandBuffer cb = this.currentCommandBuffer;
            long cbAddr = cb != null ? cb.address() : 0L;
            if (this.vk2$coalescer.canContinue(
                    cbAddr,
                    this.vk2$scratchColorViewHandles,
                    colorCount,
                    anyColorClearOrDeferred,
                    depthViewHandle,
                    area.x(),
                    area.y(),
                    area.width(),
                    area.height(),
                    outWidth,
                    outHeight,
                    this.vk2$barriers.hasPendingTransfers(),
                    depthClearDisallowed)) {
                if (deferredDepthClear) {
                    DeferredClearTracker.ClearAction act =
                            this.vk2$deferredClears.consumeDepthClearAction(depthImgForCont, true, false);
                    if (act == DeferredClearTracker.ClearAction.FUSE_LOAD_OP_CLEAR) {
                        explicitDepthClear = true;
                        clearDepthVal = this.vk2$deferredClears.lastConsumedDepth();
                    }
                } else if (explicitDepthClear && depthImgForCont != 0L) {
                    this.vk2$deferredClears.discardImage(depthImgForCont);
                }

                boolean debugEnabled = this.device.instance().debug().enabled();
                boolean checkpointsActive = vk2$hasActiveCheckpoints();
                if (RenderPassCoalescer.needsFlushOnContinuation(
                        explicitDepthClear, debugEnabled, checkpointsActive)) {
                    vk2$flushCommandStream();
                }

                boolean contDepthStoreDontCare = this.vk2$coalescer.depthStoreDontCare();
                boolean contDepthStoreDontCareCoalesceable =
                        this.vk2$coalescer.depthStoreDontCareCoalesceable();
                Object prevLabel = this.vk2$coalescer.consumeContinuation();
                if (debugEnabled) {
                    this.device.instance().debug().endDebugGroup(cb);
                }
                if (checkpointsActive && prevLabel instanceof Supplier<?>) {
                    this.checkpointStorage.recordCheckpoint(
                            cb,
                            CheckpointExtension.CheckpointType.END_RENDER_PASS,
                            (Supplier<String>) prevLabel);
                }
                if (debugEnabled) {
                    this.device.instance().debug().beginDebugGroup(cb, descriptor.label());
                }
                if (checkpointsActive) {
                    this.checkpointStorage.recordCheckpoint(
                            cb,
                            CheckpointExtension.CheckpointType.BEGIN_RENDER_PASS,
                            descriptor.label());
                }

                if (explicitDepthClear) {
                    try (MemoryStack stack = MemoryStack.stackPush()) {
                        VkClearAttachment.Buffer clearAtt = VkClearAttachment.calloc(1, stack);
                        clearAtt.aspectMask(VK10.VK_IMAGE_ASPECT_DEPTH_BIT);
                        clearAtt.clearValue().depthStencil().depth((float) clearDepthVal).stencil(0);

                        VkClearRect.Buffer clearRect = VkClearRect.calloc(1, stack);
                        clearRect.baseArrayLayer(0);
                        clearRect.layerCount(1);
                        clearRect.rect().offset().set(area.x(), area.y());
                        clearRect.rect().extent().set(area.width(), area.height());
                        vk2$mirrorRectInDirectPass(clearRect.rect());

                        VK12.vkCmdClearAttachments(cb, clearAtt, clearRect);
                    }
                }

                this.vk2$activeColorCount = colorCount;
                for (int i = 0; i < colorCount; i++) {
                    RenderPassDescriptor.Attachment<Optional<Vector4fc>> att = colorList.get(i);
                    if (att != null && att.textureView() instanceof VulkanGpuTextureView vkView) {
                        long texImage = vkView.texture().vkImage();
                        this.vk2$activeColorViews[i] = vkView;
                        this.vk2$activeColorViewHandles[i] =
                                DirectSwapchain.attachmentView(vkView.vkImageView(), texImage);
                        this.vk2$activeColorImages[i] = DirectSwapchain.attachmentImage(texImage);
                    } else {
                        this.vk2$activeColorViews[i] = null;
                        this.vk2$activeColorViewHandles[i] = 0L;
                        this.vk2$activeColorImages[i] = 0L;
                    }
                }
                if (depthAtt != null && depthAtt.textureView() instanceof VulkanGpuTextureView vkDepthView) {
                    this.vk2$activeDepthView = vkDepthView;
                    this.vk2$activeDepthImage = vkDepthView.texture().vkImage();
                } else {
                    this.vk2$activeDepthView = null;
                    this.vk2$activeDepthImage = 0L;
                }
                this.vk2$activeRenderArea = area;
                this.vk2$activeOutputWidth = outWidth;
                this.vk2$activeOutputHeight = outHeight;
                this.vk2$activeDepthStoreDontCare = contDepthStoreDontCare;
                this.vk2$activeDepthStoreDontCareCoalesceable = contDepthStoreDontCareCoalesceable;

                VulkanRenderPass pass = new VulkanRenderPass(
                        this.device,
                        (VulkanCommandEncoder) (Object) this,
                        cb,
                        this.checkpointStorage,
                        area,
                        outWidth,
                        outHeight,
                        depthAtt != null,
                        descriptor.label());
                this.currentRenderPass = pass;
                cir.setReturnValue(pass);
                return;
            }

            // Incompatible next pass: close the suspended pass cleanly before starting a new one.
            vk2$endSuspendedRenderPass();
        }

        // Opening a new physical render pass (or falling through to vanilla): drain any remaining
        // buffered commands before barriers / vkCmdBeginRendering run.
        vk2$flushCommandStream();
        vk2$clearActivePassState();

        boolean hasDyn = vk2$hasDynamicRendering();
        boolean useScoped = vk2$canUseScopedBarriers();
        boolean hasPendingClears = !this.vk2$deferredClears.isEmpty();
        boolean canOptimal = vk2$canPromoteOptimalLayouts();
        if (!hasDyn && !useScoped && !hasPendingClears && !canOptimal) {
            return;
        }

        this.vk2$pendingColorCount = colorCount;
        this.vk2$activeColorCount = colorCount;
        this.vk2$activeRenderArea = area;
        this.vk2$activeOutputWidth = outWidth;
        this.vk2$activeOutputHeight = outHeight;

        for (int i = 0; i < colorCount; i++) {
            RenderPassDescriptor.Attachment<Optional<Vector4fc>> att = colorList.get(i);
            if (att != null && att.textureView() instanceof VulkanGpuTextureView vkView) {
                VulkanGpuTexture vkTex = vkView.texture();
                long img = DirectSwapchain.attachmentImage(vkTex.vkImage());
                this.vk2$activeColorViews[i] = vkView;
                this.vk2$activeColorViewHandles[i] =
                        DirectSwapchain.attachmentView(vkView.vkImageView(), vkTex.vkImage());
                this.vk2$activeColorImages[i] = img;

                boolean fullCoverage = DeferredClearTracker.isFullImageCoverage(
                        vkView.baseMipLevel(),
                        vkView.mipLevels(),
                        vkTex.getMipLevels(),
                        vkTex.getDepthOrLayers(),
                        area.x(),
                        area.y(),
                        area.width(),
                        area.height(),
                        vkTex.getWidth(0),
                        vkTex.getHeight(0));
                this.vk2$pendingColorFullCov[i] = fullCoverage;
                this.vk2$pendingColorMips[i] = vkTex.getMipLevels();
                this.vk2$pendingColorLayers[i] = vkTex.getDepthOrLayers();
                this.vk2$pendingColorPriorActivity[i] = this.vk2$barriers.hasPriorImageActivity(img);

                if (hasPendingClears) {
                    boolean hasExplicit = att.clearValue() != null && att.clearValue().isPresent();
                    DeferredClearTracker.ClearAction action =
                            this.vk2$deferredClears.consumeColorClearAction(img, fullCoverage, hasExplicit);
                    if (action == DeferredClearTracker.ClearAction.FUSE_LOAD_OP_CLEAR && hasDyn) {
                        this.vk2$pendingColorFuse[i] = true;
                        this.vk2$pendingColorR[i] = this.vk2$deferredClears.lastConsumedR();
                        this.vk2$pendingColorG[i] = this.vk2$deferredClears.lastConsumedG();
                        this.vk2$pendingColorB[i] = this.vk2$deferredClears.lastConsumedB();
                        this.vk2$pendingColorA[i] = this.vk2$deferredClears.lastConsumedA();
                    } else if (action == DeferredClearTracker.ClearAction.FLUSH_IMMEDIATELY
                            || (action == DeferredClearTracker.ClearAction.FUSE_LOAD_OP_CLEAR && !hasDyn)) {
                        vk2$flushDeferredClear(
                                img,
                                this.vk2$deferredClears.lastConsumedTexture(),
                                false,
                                this.vk2$deferredClears.lastConsumedR(),
                                this.vk2$deferredClears.lastConsumedG(),
                                this.vk2$deferredClears.lastConsumedB(),
                                this.vk2$deferredClears.lastConsumedA(),
                                0.0);
                        this.vk2$pendingColorPriorActivity[i] = true;
                    }
                }
            } else {
                this.vk2$activeColorViews[i] = null;
                this.vk2$activeColorViewHandles[i] = 0L;
                this.vk2$activeColorImages[i] = 0L;
                this.vk2$pendingColorFullCov[i] = false;
                this.vk2$pendingColorMips[i] = 1;
                this.vk2$pendingColorLayers[i] = 1;
                this.vk2$pendingColorPriorActivity[i] = false;
            }
        }

        if (depthAtt != null && depthAtt.textureView() instanceof VulkanGpuTextureView vkDepthView) {
            VulkanGpuTexture vkDepthTex = vkDepthView.texture();
            long depthImg = vkDepthTex.vkImage();
            this.vk2$activeDepthView = vkDepthView;
            this.vk2$activeDepthImage = depthImg;

            boolean fullCoverage = DeferredClearTracker.isFullImageCoverage(
                    vkDepthView.baseMipLevel(),
                    vkDepthView.mipLevels(),
                    vkDepthTex.getMipLevels(),
                    vkDepthTex.getDepthOrLayers(),
                    area.x(),
                    area.y(),
                    area.width(),
                    area.height(),
                    vkDepthTex.getWidth(0),
                    vkDepthTex.getHeight(0));
            this.vk2$pendingDepthFullCov = fullCoverage;
            this.vk2$pendingDepthMips = vkDepthTex.getMipLevels();
            this.vk2$pendingDepthLayers = vkDepthTex.getDepthOrLayers();
            this.vk2$pendingDepthHasStencil = vkDepthTex.getFormat() != GpuFormat.D32_FLOAT;
            this.vk2$pendingDepthPriorActivity = this.vk2$barriers.hasPriorImageActivity(depthImg);

            boolean hasExplicit = depthAtt.clearValue() != null && depthAtt.clearValue().isPresent();
            if (hasPendingClears) {
                DeferredClearTracker.ClearAction action =
                        this.vk2$deferredClears.consumeDepthClearAction(depthImg, fullCoverage, hasExplicit);
                if (action == DeferredClearTracker.ClearAction.FUSE_LOAD_OP_CLEAR && hasDyn) {
                    this.vk2$pendingDepthFuse = true;
                    this.vk2$pendingDepthFuseVal = this.vk2$deferredClears.lastConsumedDepth();
                } else if (action == DeferredClearTracker.ClearAction.FLUSH_IMMEDIATELY
                        || (action == DeferredClearTracker.ClearAction.FUSE_LOAD_OP_CLEAR && !hasDyn)) {
                    vk2$flushDeferredClear(
                            depthImg,
                            this.vk2$deferredClears.lastConsumedTexture(),
                            true,
                            0f,
                            0f,
                            0f,
                            0f,
                            this.vk2$deferredClears.lastConsumedDepth());
                    this.vk2$pendingDepthPriorActivity = true;
                }
            }

            if (hasDyn) {
                boolean depthClearingOrDiscarding = this.vk2$pendingDepthFuse
                        || hasExplicit
                        || depthLoadOverride == DeferredClearTracker.VK_ATTACHMENT_LOAD_OP_DONT_CARE;
                if (!depthClearingOrDiscarding && EphemeralMainDepth.canPromoteSkySplitLoadToClear(depthImg)) {
                    // Sky pass (all depthWrite=false) closed early due to a pre-main buffer upload;
                    // promote main's LOAD_OP_LOAD to LOAD_OP_CLEAR(skyClearVal) to keep depth exact.
                    this.vk2$pendingDepthFuse = true;
                    this.vk2$pendingDepthFuseVal = EphemeralMainDepth.skyClearDepthValue();
                    depthClearingOrDiscarding = true;
                } else if (!depthClearingOrDiscarding) {
                    EphemeralMainDepth.checkResumedDepthLoad(depthImg);
                }

                boolean ephemeralMainDepthPass = false;
                if (depthStoreOverride < 0
                        && EphemeralMainDepth.shouldDiscardDepthOnPassStart(
                                depthImg, fullCoverage, depthClearingOrDiscarding)) {
                    depthStoreOverride = DeferredClearTracker.VK_ATTACHMENT_STORE_OP_DONT_CARE;
                    ephemeralMainDepthPass = true;
                }

                this.vk2$pendingDepthLoadOverride = depthLoadOverride;
                this.vk2$pendingDepthStoreOverride = depthStoreOverride;
                this.vk2$activeDepthStoreDontCare =
                        depthStoreOverride == DeferredClearTracker.VK_ATTACHMENT_STORE_OP_DONT_CARE;
                this.vk2$activeDepthStoreDontCareCoalesceable = ephemeralMainDepthPass;

                // If discarding depth at pass end, flush any remaining unrelated pending clears,
                // dirty attachments, AND non-attached optimal layouts now so this pass never needs
                // a mid-pass split that would drop ephemeral depth contents.
                if (this.vk2$activeDepthStoreDontCare) {
                    if (!this.vk2$deferredClears.isEmpty()) {
                        this.vk2$deferredClears.flushAll(this.vk2$clearFlusher);
                    }
                    if (useScoped && this.vk2$barriers.hasDirtyAttachments()
                            && this.vk2$barriers.computeFlushDirtyAttachmentForSampledRead(vk2$meshShaderEnabled())) {
                        vk2$emitTrackedBarrier(this.commandBuffer());
                    }
                    if (!this.vk2$layoutTracker.isEmpty()) {
                        vk2$releaseNonAttachedOptimalImagesToGeneral(this.commandBuffer());
                    }
                }
                if (ephemeralMainDepthPass) {
                    boolean wasClear = this.vk2$pendingDepthFuse || hasExplicit;
                    double clearVal = this.vk2$pendingDepthFuse
                            ? this.vk2$pendingDepthFuseVal
                            : (hasExplicit ? depthAtt.clearValue().getAsDouble() : 0.0);
                    EphemeralMainDepth.onEphemeralPassStarted(depthImg, wasClear, clearVal);
                }
            }
        }

        if (!this.vk2$deferredClears.isEmpty() && !hasDyn) {
            this.vk2$deferredClears.flushAll(this.vk2$clearFlusher);
        }

        if (useScoped && this.vk2$barriers.computeBeforeRenderPass(
                this.vk2$activeColorImages,
                this.vk2$activeColorCount,
                this.vk2$activeDepthImage,
                vk2$meshShaderEnabled())) {
            vk2$emitTrackedBarrier(this.commandBuffer());
        }
    }

    @Inject(method = "createRenderPass", at = @At("RETURN"), require = 0)
    private void borealium$resetPendingPassFuseOnReturn(
            RenderPassDescriptor descriptor,
            CallbackInfoReturnable<RenderPassBackend> cir) {
        vk2$resetPendingPassFuse();
    }

    @Unique
    private void vk2$applyPendingPassPatchAndBegin(
            VkCommandBuffer cb,
            VkRenderingInfo renderingInfo,
            Operation<Void> original) {
        try {
            boolean promoteLayouts = vk2$canPromoteOptimalLayouts();
            VkRenderingAttachmentInfo.Buffer colorAtts = renderingInfo.pColorAttachments();
            VkRenderingAttachmentInfo depthAtt = renderingInfo.pDepthAttachment();
            int colorLimit = colorAtts != null ? Math.min(colorAtts.remaining(), this.vk2$pendingColorCount) : 0;

            if (DirectSwapchain.isActive()) {
                vk2$mirrorRectInDirectPass(renderingInfo.renderArea());
                for (int i = 0; i < colorLimit; i++) {
                    if (this.vk2$activeColorImages[i] == DirectSwapchain.swapImage()) {
                        colorAtts.get(colorAtts.position() + i).imageView(this.vk2$activeColorViewHandles[i]);
                    }
                }
            }

            // Phase 1: apply deferred clear fusion and ephemeral load/store overrides
            if (colorAtts != null) {
                int basePos = colorAtts.position();
                for (int i = 0; i < colorLimit; i++) {
                    if (this.vk2$pendingColorFuse[i]) {
                        VkRenderingAttachmentInfo att = colorAtts.get(basePos + i);
                        att.loadOp(VK12.VK_ATTACHMENT_LOAD_OP_CLEAR);
                        att.clearValue().color()
                                .float32(0, this.vk2$pendingColorR[i])
                                .float32(1, this.vk2$pendingColorG[i])
                                .float32(2, this.vk2$pendingColorB[i])
                                .float32(3, this.vk2$pendingColorA[i]);
                    }
                }
            }

            if (depthAtt != null) {
                if (this.vk2$pendingDepthFuse) {
                    depthAtt.loadOp(VK12.VK_ATTACHMENT_LOAD_OP_CLEAR);
                    depthAtt.clearValue().depthStencil()
                            .depth((float) this.vk2$pendingDepthFuseVal)
                            .stencil(0);
                } else if (this.vk2$pendingDepthLoadOverride == DeferredClearTracker.VK_ATTACHMENT_LOAD_OP_DONT_CARE
                        && depthAtt.loadOp() == VK12.VK_ATTACHMENT_LOAD_OP_LOAD) {
                    depthAtt.loadOp(VK12.VK_ATTACHMENT_LOAD_OP_DONT_CARE);
                }
                if (this.vk2$pendingDepthStoreOverride == DeferredClearTracker.VK_ATTACHMENT_STORE_OP_DONT_CARE) {
                    depthAtt.storeOp(VK12.VK_ATTACHMENT_STORE_OP_DONT_CARE);
                }
            }

            // Phase 2: promote full-coverage cleared/discarded single-mip single-layer attachments
            // to COLOR_ATTACHMENT_OPTIMAL / DEPTH_STENCIL_ATTACHMENT_OPTIMAL (or reuse already
            // tracked optimal layout) and batch any UNDEFINED -> OPTIMAL transitions into ONE barrier.
            if (promoteLayouts || !this.vk2$layoutTracker.isEmpty()) {
                int maxBarriers = colorLimit + (depthAtt != null ? 1 : 0);
                if (maxBarriers > 0) {
                    try (MemoryStack stack = MemoryStack.stackPush()) {
                        VkImageMemoryBarrier2.Buffer pendingBarriers = null;
                        int barrierCount = 0;

                        if (colorAtts != null) {
                            int basePos = colorAtts.position();
                            for (int i = 0; i < colorLimit; i++) {
                                long img = this.vk2$activeColorImages[i];
                                if (img == 0L) {
                                    continue;
                                }
                                VkRenderingAttachmentInfo att = colorAtts.get(basePos + i);
                                int loadOp = att.loadOp();
                                boolean clearOrDiscard = promoteLayouts
                                        && (loadOp == VK12.VK_ATTACHMENT_LOAD_OP_CLEAR
                                                || loadOp == VK12.VK_ATTACHMENT_LOAD_OP_DONT_CARE);
                                int layout = this.vk2$layoutTracker.decideLayoutForAttachment(
                                        img,
                                        false,
                                        clearOrDiscard,
                                        this.vk2$pendingColorFullCov[i],
                                        this.vk2$pendingColorMips[i],
                                        this.vk2$pendingColorLayers[i],
                                        false);
                                att.imageLayout(layout);
                                if (this.vk2$layoutTracker.lastNeedsTransition()) {
                                    if (pendingBarriers == null) {
                                        pendingBarriers = VkImageMemoryBarrier2.calloc(maxBarriers, stack);
                                    }
                                    int oldLayout = this.vk2$layoutTracker.lastOldLayout();
                                    long srcStage = this.vk2$layoutTracker.lastFromAcquiredUndefined()
                                            ? ScopedBarrierTracker.STAGE_COLOR_ATTACHMENT_OUTPUT
                                            : ScopedBarrierTracker.STAGE_ALL_COMMANDS;
                                    long srcAccess = oldLayout == AttachmentLayoutTracker.VK_IMAGE_LAYOUT_UNDEFINED
                                            ? ScopedBarrierTracker.ACCESS_NONE
                                            : ScopedBarrierTracker.ACCESS_COLOR_ATTACHMENT_WRITE;
                                    VkImageMemoryBarrier2 b = pendingBarriers.get(barrierCount++);
                                    b.sType$Default()
                                            .srcStageMask(srcStage)
                                            .srcAccessMask(srcAccess)
                                            .dstStageMask(ScopedBarrierTracker.STAGE_COLOR_ATTACHMENT_OUTPUT)
                                            .dstAccessMask(ScopedBarrierTracker.ACCESS_COLOR_ATTACHMENT_WRITE
                                                    | ScopedBarrierTracker.ACCESS_COLOR_ATTACHMENT_READ)
                                            .oldLayout(oldLayout)
                                            .newLayout(layout)
                                            .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                                            .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                                            .image(img);
                                    b.subresourceRange()
                                            .aspectMask(AttachmentLayoutTracker.VK_IMAGE_ASPECT_COLOR_BIT)
                                            .baseMipLevel(0)
                                            .levelCount(1)
                                            .baseArrayLayer(0)
                                            .layerCount(1);
                                }
                            }
                        }

                        if (depthAtt != null && this.vk2$activeDepthImage != 0L) {
                            long depthImg = this.vk2$activeDepthImage;
                            int loadOp = depthAtt.loadOp();
                            boolean clearOrDiscard = promoteLayouts
                                    && (loadOp == VK12.VK_ATTACHMENT_LOAD_OP_CLEAR
                                            || loadOp == VK12.VK_ATTACHMENT_LOAD_OP_DONT_CARE);
                            int layout = this.vk2$layoutTracker.decideLayoutForAttachment(
                                    depthImg,
                                    true,
                                    clearOrDiscard,
                                    this.vk2$pendingDepthFullCov,
                                    this.vk2$pendingDepthMips,
                                    this.vk2$pendingDepthLayers,
                                    this.vk2$pendingDepthHasStencil);
                            depthAtt.imageLayout(layout);
                            if (this.vk2$layoutTracker.lastNeedsTransition()) {
                                if (pendingBarriers == null) {
                                    pendingBarriers = VkImageMemoryBarrier2.calloc(maxBarriers, stack);
                                }
                                int oldLayout = this.vk2$layoutTracker.lastOldLayout();
                                long srcAccess = oldLayout == AttachmentLayoutTracker.VK_IMAGE_LAYOUT_UNDEFINED
                                        ? ScopedBarrierTracker.ACCESS_NONE
                                        : ScopedBarrierTracker.ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE;
                                VkImageMemoryBarrier2 b = pendingBarriers.get(barrierCount++);
                                b.sType$Default()
                                        .srcStageMask(ScopedBarrierTracker.STAGE_ALL_COMMANDS)
                                        .srcAccessMask(srcAccess)
                                        .dstStageMask(ScopedBarrierTracker.STAGE_EARLY_FRAGMENT_TESTS
                                                | ScopedBarrierTracker.STAGE_LATE_FRAGMENT_TESTS)
                                        .dstAccessMask(ScopedBarrierTracker.ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE
                                                | ScopedBarrierTracker.ACCESS_DEPTH_STENCIL_ATTACHMENT_READ)
                                        .oldLayout(oldLayout)
                                        .newLayout(layout)
                                        .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                                        .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                                        .image(depthImg);
                                b.subresourceRange()
                                        .aspectMask(AttachmentLayoutTracker.VK_IMAGE_ASPECT_DEPTH_BIT)
                                        .baseMipLevel(0)
                                        .levelCount(1)
                                        .baseArrayLayer(0)
                                        .layerCount(1);
                            }
                        }

                        if (barrierCount > 0 && pendingBarriers != null) {
                            pendingBarriers.limit(barrierCount);
                            VkDependencyInfo depInfo = VkDependencyInfo.calloc(stack)
                                    .sType$Default()
                                    .pImageMemoryBarriers(pendingBarriers);
                            VulkanCoreDispatch.cmdPipelineBarrier2(cb, depInfo);
                        }
                    }
                }
            }
        } finally {
            vk2$resetPendingPassFuse();
        }
        original.call(cb, renderingInfo);
    }

    @WrapOperation(
            method = "createRenderPass",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK13;vkCmdBeginRendering(Lorg/lwjgl/vulkan/VkCommandBuffer;Lorg/lwjgl/vulkan/VkRenderingInfo;)V"
            ),
            require = 0
    )
    private void borealium$patchRenderingInfoForClearFusionAndEphemeralOpsCore(
            VkCommandBuffer cb,
            VkRenderingInfo renderingInfo,
            Operation<Void> original) {
        vk2$applyPendingPassPatchAndBegin(cb, renderingInfo, original);
    }

    @WrapOperation(
            method = "createRenderPass",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/KHRDynamicRendering;vkCmdBeginRenderingKHR(Lorg/lwjgl/vulkan/VkCommandBuffer;Lorg/lwjgl/vulkan/VkRenderingInfo;)V"
            ),
            require = 0
    )
    private void borealium$patchRenderingInfoForClearFusionAndEphemeralOps(
            VkCommandBuffer cb,
            VkRenderingInfo renderingInfo,
            Operation<Void> original) {
        vk2$applyPendingPassPatchAndBegin(cb, renderingInfo, original);
    }

    @Inject(method = "submitRenderPass", at = @At("HEAD"), cancellable = true, require = 1)
    private void borealium$flushCommandStreamAndTileLocalOitCompositeBeforeEndRendering(CallbackInfo ci) {
        VulkanRenderPass closingPass = this.currentRenderPass;
        if (!this.vk2$tileLocalOitActive) {
            if (closingPass != null) {
                if ((Object) closingPass instanceof VulkanRenderPassTileLocalAccess access) {
                    access.vk2$recycleUniformList();
                }
                if ((Object) closingPass instanceof RenderPassInvalidationBridge bridge) {
                    bridge.borealium$releaseStateTracker();
                }
                // Suspend eligible dynamic rendering passes instead of ending them so the next
                // compatible pass continues in the same on-chip TBDR tile without flush/reload.
                // Defer flushing the FFM command stream until either pass continuation fails
                // (vk2$endSuspendedRenderPass), a raw VK command runs (vkCmdClearAttachments /
                // debug group / checkpoint), or the stream buffer reaches capacity.
                if (vk2$canCoalesceRenderPasses()
                        && (!this.vk2$activeDepthStoreDontCare || this.vk2$activeDepthStoreDontCareCoalesceable)
                        && this.vk2$activeRenderArea != null
                        && this.currentCommandBuffer != null) {
                    long depthViewHandle = this.vk2$activeDepthView != null
                            ? this.vk2$activeDepthView.vkImageView()
                            : 0L;
                    this.vk2$coalescer.suspend(
                            this.currentCommandBuffer.address(),
                            this.vk2$activeColorViewHandles,
                            this.vk2$activeColorImages,
                            this.vk2$activeColorCount,
                            depthViewHandle,
                            this.vk2$activeDepthImage,
                            this.vk2$activeDepthStoreDontCare,
                            this.vk2$activeDepthStoreDontCareCoalesceable,
                            this.vk2$activeRenderArea.x(),
                            this.vk2$activeRenderArea.y(),
                            this.vk2$activeRenderArea.width(),
                            this.vk2$activeRenderArea.height(),
                            this.vk2$activeOutputWidth,
                            this.vk2$activeOutputHeight,
                            closingPass.getLabel());
                    this.currentRenderPass = null;
                    ci.cancel();
                    return;
                }
                this.vk2$coalescer.clearOpenPassContinued();
            }
            // Non-suspended pass ending: drain buffered FFM commands before RenderPearl's vkCmdEndRendering.
            vk2$flushCommandStream();
            return;
        }
        // Tile-local OIT pass ending: drain buffered FFM commands before in-pass barrier & composite draw.
        vk2$flushCommandStream();
        if (closingPass != null) {
            if ((Object) closingPass instanceof VulkanRenderPassTileLocalAccess access) {
                access.vk2$recycleUniformList();
            }
            if ((Object) closingPass instanceof RenderPassInvalidationBridge bridge) {
                bridge.borealium$releaseStateTracker();
            }
        }
        this.vk2$coalescer.clearOpenPassContinued();
        boolean doComposite = this.vk2$tileLocalOitReadyForComposite && !this.vk2$tileLocalOitAborted;
        long mainColorImage = this.vk2$tileLocalMainColorImage;
        long mainDepthImage = this.vk2$tileLocalMainDepthImage;
        long compPipe = this.vk2$tileLocalCompositePipeline;
        long compLayout = this.vk2$tileLocalCompositePipelineLayout;
        long compSet = this.vk2$tileLocalCompositeDescriptorSet;
        int width = this.vk2$tileLocalWidth;
        int height = this.vk2$tileLocalHeight;

        try {
            if (doComposite && this.currentRenderPass != null && compPipe != 0L && compLayout != 0L && compSet != 0L) {
                VkCommandBuffer cb = this.commandBuffer();
                // Composite draw directly emits raw vkCmdSetViewport/Scissor/BindPipeline/DescriptorSets
                this.vk2$stateCache.invalidateAll();
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    // 1. In-pass BY_REGION_BIT barrier keeping transient accumulate 100% on-chip
                    TileLocalOitMapping.BarrierSpec localBarrier = TileLocalOitMapping.IN_PASS_LOCAL_READ_BARRIER;
                    VkMemoryBarrier2.Buffer memBarrier = VkMemoryBarrier2.calloc(1, stack);
                    memBarrier.get(0)
                            .sType$Default()
                            .srcStageMask(localBarrier.srcStageMask())
                            .srcAccessMask(localBarrier.srcAccessMask())
                            .dstStageMask(localBarrier.dstStageMask())
                            .dstAccessMask(localBarrier.dstAccessMask());

                    VkDependencyInfo depInfo = VkDependencyInfo.calloc(stack)
                            .sType$Default()
                            .dependencyFlags(localBarrier.dependencyFlags())
                            .pMemoryBarriers(memBarrier);
                    VulkanCoreDispatch.cmdPipelineBarrier2(cb, depInfo);

                    // 2. Sub-phase 2 (OIT_COMPOSITE): location(0) -> att[0] (mainColor),
                    //    input_attachment_index(0) -> att[1] (transientAccumulate)
                    vk2$emitSubphaseMapping(cb, stack, TileLocalOitMapping.COMPOSITE_MAPPING);

                    // 3. Reset full viewport & scissor in case any ACCUMULATE draw narrowed scissor
                    VkViewport.Buffer viewport = VkViewport.calloc(1, stack);
                    viewport.get(0)
                            .x(0.0f)
                            .y(0.0f)
                            .width((float) width)
                            .height((float) height)
                            .minDepth(0.0f)
                            .maxDepth(1.0f);
                    VK10.vkCmdSetViewport(cb, 0, viewport);

                    VkRect2D.Buffer scissor = VkRect2D.calloc(1, stack);
                    scissor.get(0).offset().set(0, 0);
                    scissor.get(0).extent().set(width, height);
                    VK10.vkCmdSetScissor(cb, 0, scissor);

                    // 4. Bind non-push descriptor set + local-read composite pipeline + fullscreen triangle
                    VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, compPipe);
                    VK10.vkCmdBindDescriptorSets(
                            cb,
                            VK10.VK_PIPELINE_BIND_POINT_GRAPHICS,
                            compLayout,
                            0,
                            stack.longs(compSet),
                            null);
                    VK10.vkCmdDraw(cb, 3, 1, 0, 0);
                }
                this.vk2$lastTileLocalOitOutcome = 1;
                if (VulkanFastPathConfig.statsEnabled) {
                    VulkanFastPathConfig.STAT_TILE_LOCAL_OIT_MERGED_PASSES.incrementAndGet();
                }
            } else {
                this.vk2$lastTileLocalOitOutcome = 2;
            }
        } finally {
            vk2$resetTileLocalOitActiveState();
            // Post-pass dirty tracking: mainColor was written & stored, and mainDepth used
            // STORE_OP_STORE (which is a DEPTH_STENCIL_ATTACHMENT_WRITE at LATE_FRAGMENT_TESTS
            // in Vulkan even when no draw writes depth). Transient accumulate used STORE_OP_DONT_CARE.
            this.vk2$activeColorImages[0] = mainColorImage;
            this.vk2$activeColorCount = mainColorImage != 0L ? 1 : 0;
            this.vk2$activeDepthImage = mainDepthImage;
            this.vk2$activeDepthStoreDontCare = false;
        }
    }

    @WrapOperation(
            method = "submitRenderPass",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder;memoryBarrier(Lorg/lwjgl/system/MemoryStack;)V"
            ),
            require = 0
    )
    private void borealium$replacePostRenderPassBarrier(
            VulkanCommandEncoder instance,
            MemoryStack stack,
            Operation<Void> original) {
        if (this.vk2$activeDepthStoreDontCare) {
            EphemeralMainDepth.onMainDepthPassEndedDiscarded(this.vk2$activeDepthImage);
        } else {
            EphemeralMainDepth.onMainDepthPassEndedStored(this.vk2$activeDepthImage);
        }
        if (vk2$canUseScopedBarriers()) {
            long depthForDirty = this.vk2$activeDepthStoreDontCare ? 0L : this.vk2$activeDepthImage;
            this.vk2$barriers.afterRenderPass(
                    this.vk2$activeColorImages,
                    this.vk2$activeColorCount,
                    depthForDirty);
            vk2$clearActivePassState();
            return;
        }
        vk2$clearActivePassState();
        original.call(instance, stack);
    }

    // =========================================================================
    // Scoped buffer-transfer barriers + Honeykrisp hk_copy_pending batching
    // =========================================================================

    @Unique
    private void vk2$syncDirectRingToBaseBuffer(VulkanGpuBuffer.Direct direct, DirectUmaSlotRing ring) {
        if (direct == null || ring == null || !ring.isActive()) {
            return;
        }
        long srcBuf = ring.vkBuffer();
        long srcOff = ring.activeOffset();
        long dstBuf = direct.vkBuffer();
        long size = direct.size();
        int dstUsage = direct.usage();
        if (srcBuf != 0L && dstBuf != 0L && size > 0L) {
            VkCommandBuffer cb = this.commandBuffer();
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkBufferCopy.Buffer copy = VkBufferCopy.calloc(1, stack);
                copy.srcOffset(srcOff).dstOffset(0L).size(size);
                if (vk2$canUseScopedBarriers()) {
                    if (this.vk2$barriers.computeBeforeBufferTransfer(
                            srcBuf, srcOff, dstBuf, 0L, size, dstUsage, vk2$meshShaderEnabled())) {
                        vk2$emitTrackedBarrier(cb);
                    }
                    VK12.vkCmdCopyBuffer(cb, srcBuf, dstBuf, copy);
                    this.vk2$barriers.afterBufferTransfer(srcBuf, srcOff, dstBuf, 0L, size, dstUsage);
                } else {
                    VK12.vkCmdCopyBuffer(cb, srcBuf, dstBuf, copy);
                    VulkanCommandEncoder.memoryBarrier(cb, stack);
                }
            }
        }
        ring.markBound(this.currentSubmitIndex);
        ring.deactivate();
    }

    @Inject(method = "writeToBuffer", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$captureWriteToBufferUsage(GpuBufferSlice slice, ByteBuffer data, CallbackInfo ci) {
        this.vk2$copyDstUsage = (slice != null && slice.buffer() != null) ? slice.buffer().usage() : 0;
        this.vk2$sawTrackedCopy = false;

        if (slice == null || data == null || !(slice.buffer() instanceof VulkanGpuBuffer.Direct direct)) {
            return;
        }
        if (!((Object) direct instanceof DirectUmaBufferAccess umaAcc)) {
            return;
        }
        int len = data.remaining();
        long offset = slice.offset();
        long bufSize = direct.size();
        if (len <= 0 || offset < 0L || offset + len > bufSize || direct.isClosed()) {
            return;
        }

        boolean fullWrite = (offset == 0L && len == bufSize);
        boolean prefixWrite = (offset == 0L && len < bufSize);
        DirectUmaSlotRing ring = umaAcc.vk2$directUmaRing();

        if (!DirectUmaUploads.isActive()) {
            if (ring != null && ring.isActive()) {
                if (fullWrite) {
                    ring.deactivate();
                } else {
                    vk2$syncDirectRingToBaseBuffer(direct, ring);
                }
            }
            umaAcc.vk2$markBaseBufferInitialized();
            return;
        }

        if (!DirectUmaUploads.isEligibleBuffer(direct.usage(), bufSize)) {
            umaAcc.vk2$markBaseBufferInitialized();
            return;
        }

        boolean canStartWithoutBase = fullWrite || (prefixWrite && !umaAcc.vk2$isBaseBufferInitialized());

        if (ring == null) {
            if (!canStartWithoutBase || umaAcc.vk2$directUmaAllocFailed()) {
                umaAcc.vk2$markBaseBufferInitialized();
                return;
            }
            long vma = this.device != null ? this.device.vma() : 0L;
            long uboAlign = this.device instanceof VulkanDeviceVk2Access devAcc
                    ? devAcc.vk2$minUniformBufferOffsetAlignment()
                    : DirectUmaUploads.MIN_SLOT_ALIGNMENT;
            long texelAlign = this.device instanceof VulkanDeviceVk2Access devAcc
                    ? devAcc.vk2$minTexelBufferOffsetAlignment()
                    : DirectUmaUploads.MIN_SLOT_ALIGNMENT;
            ring = DirectUmaSlotRing.createVmaRing(vma, direct.usage(), bufSize, uboAlign, texelAlign);
            if (ring == null) {
                umaAcc.vk2$markDirectUmaAllocFailed();
                umaAcc.vk2$markBaseBufferInitialized();
                DirectUmaUploads.recordFallback();
                return;
            }
            umaAcc.vk2$setDirectUmaRing(ring);
        }

        boolean usePrefix = prefixWrite && !ring.hasSubRangeWrites();
        if (!ring.isActive() && !fullWrite && !(usePrefix && !umaAcc.vk2$isBaseBufferInitialized())) {
            umaAcc.vk2$markBaseBufferInitialized();
            return;
        }

        boolean uploaded = vk2$writeToDirectUmaRing(ring, fullWrite, usePrefix, offset, data);
        if (!uploaded && PresentOrderCoordinator.INSTANCE.hasPendingPostSubmit()) {
            vk2$completePendingPostSubmitIfAny();
            uploaded = vk2$writeToDirectUmaRing(ring, fullWrite, usePrefix, offset, data);
        }
        if (uploaded) {
            DirectUmaUploads.recordDirectUpload();
            ci.cancel();
            return;
        }

        DirectUmaUploads.recordRingExhaustion();
        if (ring.isActive()) {
            if (fullWrite || (usePrefix && !umaAcc.vk2$isBaseBufferInitialized())) {
                ring.deactivate();
            } else {
                vk2$syncDirectRingToBaseBuffer(direct, ring);
                umaAcc.vk2$markBaseBufferInitialized();
            }
        } else if (!fullWrite && !usePrefix) {
            umaAcc.vk2$markBaseBufferInitialized();
        }
    }

    @Unique
    private boolean vk2$writeToDirectUmaRing(
            DirectUmaSlotRing ring,
            boolean fullWrite,
            boolean usePrefix,
            long offset,
            ByteBuffer data) {
        if (fullWrite) {
            return ring.writeFull(data, this.currentSubmitIndex, this.completedSubmitIndex);
        }
        if (usePrefix) {
            return ring.writePrefix(data, this.currentSubmitIndex, this.completedSubmitIndex);
        }
        return ring.writePartial(offset, data, this.currentSubmitIndex, this.completedSubmitIndex);
    }

    @Inject(method = "copyToBuffer", at = @At("HEAD"), require = 0)
    private void borealium$captureCopyToBufferUsage(GpuBufferSlice src, GpuBufferSlice dst, CallbackInfo ci) {
        this.vk2$copyDstUsage = (dst != null && dst.buffer() != null) ? dst.buffer().usage() : 0;
        this.vk2$sawTrackedCopy = false;

        if (dst != null
                && dst.buffer() instanceof VulkanGpuBuffer.Direct direct
                && (Object) direct instanceof DirectUmaBufferAccess umaAcc) {
            DirectUmaSlotRing ring = umaAcc.vk2$directUmaRing();
            if (ring != null && ring.isActive()) {
                boolean fullCopy = (dst.offset() == 0L && dst.length() == direct.size());
                if (fullCopy) {
                    ring.deactivate();
                } else {
                    vk2$syncDirectRingToBaseBuffer(direct, ring);
                }
            }
            umaAcc.vk2$markBaseBufferInitialized();
        }
    }

    @Inject(method = {"writeToBuffer", "copyToBuffer"}, at = @At("RETURN"), require = 0)
    private void borealium$clearBufferCopyTrackedFlag(CallbackInfo ci) {
        this.vk2$sawTrackedCopy = false;
    }

    @WrapOperation(
            method = {"writeToBuffer", "copyToBuffer"},
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK12;vkCmdCopyBuffer(Lorg/lwjgl/vulkan/VkCommandBuffer;JJLorg/lwjgl/vulkan/VkBufferCopy$Buffer;)V"
            ),
            require = 0
    )
    private void borealium$trackScopedBufferCopy(
            VkCommandBuffer cb,
            long srcBuffer,
            long dstBuffer,
            VkBufferCopy.Buffer regions,
            Operation<Void> original) {
        if (!vk2$canUseScopedBarriers()) {
            original.call(cb, srcBuffer, dstBuffer, regions);
            return;
        }
        long srcOffset = regions.srcOffset();
        long dstOffset = regions.dstOffset();
        long size = regions.size();
        int dstUsage = this.vk2$copyDstUsage;

        if (this.vk2$barriers.computeBeforeBufferTransfer(
                srcBuffer, srcOffset, dstBuffer, dstOffset, size, dstUsage, vk2$meshShaderEnabled())) {
            vk2$emitTrackedBarrier(cb);
        }
        original.call(cb, srcBuffer, dstBuffer, regions);
        this.vk2$barriers.afterBufferTransfer(srcBuffer, srcOffset, dstBuffer, dstOffset, size, dstUsage);
        this.vk2$sawTrackedCopy = true;
    }

    @WrapOperation(
            method = {"writeToBuffer", "copyToBuffer"},
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder;memoryBarrier(Lorg/lwjgl/system/MemoryStack;)V"
            ),
            require = 0
    )
    private void borealium$skipPostBufferCopyGlobalBarrier(
            VulkanCommandEncoder instance,
            MemoryStack stack,
            Operation<Void> original) {
        if (vk2$canUseScopedBarriers() && this.vk2$sawTrackedCopy) {
            this.vk2$sawTrackedCopy = false;
            return;
        }
        this.vk2$sawTrackedCopy = false;
        original.call(instance, stack);
    }

    // =========================================================================
    // Texture uploads (16-byte vec4 alignment + scoped barriers) & copies
    // =========================================================================

    @Inject(method = "writeToTexture", at = @At("HEAD"), require = 0)
    private void borealium$captureWriteToTextureContext(
            GpuTexture texture,
            ByteBuffer data,
            int mipLevel,
            int layer,
            int x,
            int y,
            int width,
            int height,
            CallbackInfo ci) {
        this.vk2$wtTexture = texture;
        this.vk2$wtWidth = width;
        this.vk2$wtHeight = height;
        this.vk2$wtAlignedRowLength = width;
        this.vk2$wtDidRepack = false;
        this.vk2$sawTrackedCopy = false;
    }

    @Inject(method = "writeToTexture", at = @At("RETURN"), require = 0)
    private void borealium$clearWriteToTextureContext(
            GpuTexture texture,
            ByteBuffer data,
            int mipLevel,
            int layer,
            int x,
            int y,
            int width,
            int height,
            CallbackInfo ci) {
        this.vk2$wtTexture = null;
        this.vk2$wtAlignedRowLength = 0;
        this.vk2$wtDidRepack = false;
        this.vk2$sawTrackedCopy = false;
    }

    @WrapOperation(
            method = "writeToTexture",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanTransientMemory;uploadStaging(Ljava/nio/ByteBuffer;JI)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;"
            ),
            require = 0
    )
    private GpuBufferSlice borealium$alignWriteToTextureStaging(
            VulkanTransientMemory instance,
            ByteBuffer data,
            long alignment,
            int usage,
            Operation<GpuBufferSlice> original) {
        this.vk2$wtDidRepack = false;
        if (!VulkanFastPathConfig.isVec4TextureUploadAlignEnabled()) {
            return original.call(instance, data, alignment, usage);
        }
        boolean isRgba8 = this.vk2$wtTexture != null
                && this.vk2$wtTexture.getFormat() == GpuFormat.RGBA8_UNORM;
        int alignedRowLen = TextureUploadAligner.computeAlignedRowLength(isRgba8, this.vk2$wtWidth);
        ByteBuffer prepared = TextureUploadAligner.prepareUploadBuffer(
                data, this.vk2$wtWidth, this.vk2$wtHeight, alignedRowLen);
        boolean repacked = prepared != data;
        this.vk2$wtDidRepack = repacked;
        this.vk2$wtAlignedRowLength = repacked ? alignedRowLen : this.vk2$wtWidth;
        long alignedOffset = Math.max(alignment, TextureUploadAligner.computeStagingAlignment());
        return original.call(instance, prepared, alignedOffset, usage);
    }

    @WrapOperation(
            method = "writeToTexture",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VkBufferImageCopy$Buffer;bufferRowLength(I)Lorg/lwjgl/vulkan/VkBufferImageCopy$Buffer;"
            ),
            require = 0
    )
    private VkBufferImageCopy.Buffer borealium$applyAlignedBufferRowLength(
            VkBufferImageCopy.Buffer instance,
            int rowLength,
            Operation<VkBufferImageCopy.Buffer> original) {
        int effective = (this.vk2$wtDidRepack && this.vk2$wtAlignedRowLength > 0)
                ? this.vk2$wtAlignedRowLength
                : rowLength;
        this.vk2$wtDidRepack = false;
        return original.call(instance, effective);
    }

    @WrapOperation(
            method = "writeToTexture",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK12;vkCmdCopyBufferToImage(Lorg/lwjgl/vulkan/VkCommandBuffer;JJILorg/lwjgl/vulkan/VkBufferImageCopy$Buffer;)V"
            ),
            require = 0
    )
    private void borealium$trackScopedWriteToTexture(
            VkCommandBuffer cb,
            long srcBuffer,
            long dstImage,
            int dstImageLayout,
            VkBufferImageCopy.Buffer regions,
            Operation<Void> original) {
        vk2$checkMainTransferWrite(dstImage);
        this.vk2$deferredClears.flushImage(dstImage, this.vk2$clearFlusher);
        vk2$releaseImageToGeneral(
                cb,
                dstImage,
                ScopedBarrierTracker.STAGE_COPY,
                ScopedBarrierTracker.ACCESS_TRANSFER_WRITE);
        if (!vk2$canUseScopedBarriers()) {
            original.call(cb, srcBuffer, dstImage, dstImageLayout, regions);
            return;
        }
        if (this.vk2$barriers.computeBeforeTextureUpload(
                0L, 0L, 0L, dstImage, vk2$meshShaderEnabled())) {
            vk2$emitTrackedBarrier(cb);
        }
        original.call(cb, srcBuffer, dstImage, dstImageLayout, regions);
        this.vk2$barriers.afterTextureUpload(dstImage);
        this.vk2$sawTrackedCopy = true;
    }

    @Inject(method = "copyBufferToTexture", at = @At("HEAD"), require = 0)
    private void borealium$captureCopyBufferToTextureContext(
            GpuBufferSlice src,
            int srcOffsetX,
            int srcOffsetY,
            int srcRowLength,
            int srcImageHeight,
            GpuTexture dstTexture,
            int dstX,
            int dstY,
            int width,
            int height,
            int mipLevel,
            int layer,
            CallbackInfo ci) {
        this.vk2$cbtSrcOffset = src != null ? src.offset() : 0L;
        this.vk2$cbtSrcLength = src != null ? src.length() : 0L;
        this.vk2$sawTrackedCopy = false;
    }

    @Inject(method = "copyTextureToTexture", at = @At("HEAD"), require = 0)
    private void borealium$resetTrackedFlagOnCopyTextureToTexture(CallbackInfo ci) {
        this.vk2$sawTrackedCopy = false;
    }

    @Inject(method = {"copyBufferToTexture", "copyTextureToTexture"}, at = @At("RETURN"), require = 0)
    private void borealium$clearTexCopyTrackedFlag(CallbackInfo ci) {
        this.vk2$sawTrackedCopy = false;
    }

    @WrapOperation(
            method = "copyBufferToTexture",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK12;vkCmdCopyBufferToImage(Lorg/lwjgl/vulkan/VkCommandBuffer;JJILorg/lwjgl/vulkan/VkBufferImageCopy$Buffer;)V"
            ),
            require = 0
    )
    private void borealium$trackScopedCopyBufferToTexture(
            VkCommandBuffer cb,
            long srcBuffer,
            long dstImage,
            int dstImageLayout,
            VkBufferImageCopy.Buffer regions,
            Operation<Void> original) {
        vk2$checkMainTransferWrite(dstImage);
        this.vk2$deferredClears.flushImage(dstImage, this.vk2$clearFlusher);
        vk2$releaseImageToGeneral(
                cb,
                dstImage,
                ScopedBarrierTracker.STAGE_COPY,
                ScopedBarrierTracker.ACCESS_TRANSFER_WRITE);
        if (!vk2$canUseScopedBarriers()) {
            original.call(cb, srcBuffer, dstImage, dstImageLayout, regions);
            return;
        }
        if (this.vk2$barriers.computeBeforeTextureUpload(
                srcBuffer, this.vk2$cbtSrcOffset, this.vk2$cbtSrcLength, dstImage, vk2$meshShaderEnabled())) {
            vk2$emitTrackedBarrier(cb);
        }
        original.call(cb, srcBuffer, dstImage, dstImageLayout, regions);
        this.vk2$barriers.afterTextureUpload(dstImage);
        this.vk2$sawTrackedCopy = true;
    }

    @WrapOperation(
            method = {"writeToTexture", "copyBufferToTexture", "copyTextureToTexture"},
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder;memoryBarrier(Lorg/lwjgl/system/MemoryStack;)V"
            ),
            require = 0
    )
    private void borealium$skipPostTextureTransferGlobalBarrier(
            VulkanCommandEncoder instance,
            MemoryStack stack,
            Operation<Void> original) {
        if (vk2$canUseScopedBarriers() && this.vk2$sawTrackedCopy) {
            this.vk2$sawTrackedCopy = false;
            return;
        }
        this.vk2$sawTrackedCopy = false;
        original.call(instance, stack);
    }

    @WrapOperation(
            method = "copyTextureToBuffer(Lcom/mojang/renderpearl/api/textures/GpuTexture;Lcom/mojang/renderpearl/api/buffers/GpuBuffer;JLjava/lang/Runnable;IIIII)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK12;vkCmdCopyImageToBuffer(Lorg/lwjgl/vulkan/VkCommandBuffer;JIJLorg/lwjgl/vulkan/VkBufferImageCopy$Buffer;)V"
            ),
            require = 0
    )
    private void borealium$trackScopedCopyTextureToBuffer(
            VkCommandBuffer cb,
            long srcImage,
            int srcImageLayout,
            long dstBuffer,
            VkBufferImageCopy.Buffer regions,
            Operation<Void> original) {
        vk2$checkMainTransferRead(cb, srcImage, "copyTextureToBuffer");
        this.vk2$deferredClears.flushImage(srcImage, this.vk2$clearFlusher);
        // Not only COPY: after a screenshot the present blit may read the image next.
        vk2$releaseImageToGeneral(
                cb,
                srcImage,
                ScopedBarrierTracker.STAGE_TRANSFER,
                ScopedBarrierTracker.ACCESS_TRANSFER_READ);
        if (!vk2$canUseScopedBarriers()) {
            original.call(cb, srcImage, srcImageLayout, dstBuffer, regions);
            return;
        }
        if (this.vk2$barriers.computeBeforeTextureToBufferReadback(srcImage)) {
            vk2$emitTrackedBarrier(cb);
        }
        original.call(cb, srcImage, srcImageLayout, dstBuffer, regions);
    }

    @WrapOperation(
            method = "copyTextureToBuffer(Lcom/mojang/renderpearl/api/textures/GpuTexture;Lcom/mojang/renderpearl/api/buffers/GpuBuffer;JLjava/lang/Runnable;IIIII)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder;memoryBarrier(Lorg/lwjgl/system/MemoryStack;)V"
            ),
            require = 0
    )
    private void borealium$replacePostReadbackBarrier(
            VulkanCommandEncoder instance,
            MemoryStack stack,
            Operation<Void> original) {
        if (vk2$canUseScopedBarriers()) {
            if (this.vk2$barriers.computeAfterTextureToBufferReadback()) {
                vk2$emitTrackedBarrier(this.commandBuffer());
            }
            if (VulkanFastPathConfig.statsEnabled) {
                VulkanFastPathConfig.STAT_GLOBAL_BARRIERS_ELIMINATED.incrementAndGet();
            }
            return;
        }
        original.call(instance, stack);
    }

    @WrapOperation(
            method = "copyTextureToTexture",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK12;vkCmdCopyImage(Lorg/lwjgl/vulkan/VkCommandBuffer;JIJILorg/lwjgl/vulkan/VkImageCopy$Buffer;)V"
            ),
            require = 0
    )
    private void borealium$trackScopedCopyTextureToTexture(
            VkCommandBuffer cb,
            long srcImage,
            int srcImageLayout,
            long dstImage,
            int dstImageLayout,
            VkImageCopy.Buffer regions,
            Operation<Void> original) {
        vk2$checkMainTransferRead(cb, srcImage, "copyTextureToTexture");
        vk2$checkMainTransferWrite(dstImage);
        this.vk2$deferredClears.flushImage(srcImage, this.vk2$clearFlusher);
        this.vk2$deferredClears.flushImage(dstImage, this.vk2$clearFlusher);
        vk2$releaseImageToGeneral(
                cb,
                srcImage,
                ScopedBarrierTracker.STAGE_COPY,
                ScopedBarrierTracker.ACCESS_TRANSFER_READ);
        vk2$releaseImageToGeneral(
                cb,
                dstImage,
                ScopedBarrierTracker.STAGE_COPY,
                ScopedBarrierTracker.ACCESS_TRANSFER_WRITE);
        if (!vk2$canUseScopedBarriers()) {
            original.call(cb, srcImage, srcImageLayout, dstImage, dstImageLayout, regions);
            return;
        }
        if (this.vk2$barriers.computeBeforeTextureCopy(srcImage, dstImage, vk2$meshShaderEnabled())) {
            vk2$emitTrackedBarrier(cb);
        }
        original.call(cb, srcImage, srcImageLayout, dstImage, dstImageLayout, regions);
        this.vk2$barriers.afterTextureCopy(dstImage);
        this.vk2$sawTrackedCopy = true;
    }

    // =========================================================================
    // Command buffer end: close suspended pass, release optimal layouts,
    // flush remaining deferred clears & context-aware final scoped barrier
    // =========================================================================

    @Inject(method = "endCommandBuffer", at = @At("HEAD"), require = 1)
    private void borealium$flushDeferredClearsAndBarriersBeforeEndCb(CallbackInfo ci) {
        vk2$flushCommandStream();
        if (this.currentRenderPass != null || this.vk2$inEndCommandBufferFlush) {
            return;
        }
        this.vk2$inEndCommandBufferFlush = true;
        boolean postBlit = this.vk2$afterSwapchainBlitFlush;
        this.vk2$afterSwapchainBlitFlush = false;
        try {
            vk2$endSuspendedRenderPass();
            if (!this.vk2$deferredClears.isEmpty() && !this.vk2$keepClearsPending) {
                // While a direct frame is armed, the clears of the main target wait for its first pass.
                int flushed = DirectSwapchain.isArmed() && !this.vk2$inSubmitEndCb
                        ? this.vk2$deferredClears.flushAllExcept(
                                DirectSwapchain.mainColorImage(),
                                DirectSwapchain.mainDepthImage(),
                                this.vk2$clearFlusher)
                        : this.vk2$deferredClears.flushAll(this.vk2$clearFlusher);
                if (flushed > 0) {
                    postBlit = false;
                }
            }
            VkCommandBuffer cb = this.currentCommandBuffer;
            if (!this.vk2$layoutTracker.isEmpty()) {
                if (cb != null) {
                    long dstStages = ScopedBarrierTracker.STAGE_VERTEX_SHADER
                            | ScopedBarrierTracker.STAGE_FRAGMENT_SHADER
                            | ScopedBarrierTracker.STAGE_COMPUTE_SHADER
                            | ScopedBarrierTracker.STAGE_TRANSFER
                            | ScopedBarrierTracker.ATTACHMENT_STAGES
                            | (vk2$meshShaderEnabled() ? ScopedBarrierTracker.STAGE_MESH_SHADER_EXT : 0L);
                    long dstAccess = ScopedBarrierTracker.ACCESS_SHADER_READ
                            | ScopedBarrierTracker.ACCESS_SHADER_SAMPLED_READ
                            | ScopedBarrierTracker.ACCESS_TRANSFER_READ
                            | ScopedBarrierTracker.ACCESS_TRANSFER_WRITE
                            | ScopedBarrierTracker.ATTACHMENT_RW_ACCESS;
                    vk2$releaseAllOptimalImagesToGeneral(cb, dstStages, dstAccess, true);
                } else {
                    boolean elide = VulkanFastPathConfig.isElideEndOfCbBarriersEnabled();
                    this.vk2$layoutTracker.finishEndOfCbRelease(
                            vk2$elidableDiscardedMainDepthImage(elide), elide);
                }
            }
            if (vk2$canUseScopedBarriers() && cb != null) {
                if (this.vk2$barriers.computeBeforeEndCommandBuffer(
                        vk2$meshShaderEnabled(), this.vk2$inSubmitEndCb, postBlit)) {
                    vk2$emitTrackedBarrier(cb);
                }
            } else {
                this.vk2$barriers.reset();
            }
            this.vk2$stateCache.invalidateAll();
        } finally {
            this.vk2$inEndCommandBufferFlush = false;
        }
    }

    // =========================================================================
    // Adaptive K = 3 in-flight pipeline depth (Wave 11B, TLA+-verified)
    // =========================================================================

    @ModifyConstant(method = "<init>", constant = @Constant(intValue = 2), require = 4)
    private static int borealium$widenInFlightRingDepth(int original) {
        return AdaptiveInFlightPolicy.startupEncoderRingDepth();
    }

    @ModifyConstant(method = "currentCommandPool", constant = @Constant(longValue = 2L), require = 1)
    private long borealium$useActualCommandPoolCount(long original) {
        return this.commandPools != null && this.commandPools.length > 0
                ? this.commandPools.length
                : original;
    }

    @ModifyConstant(method = "destroy", constant = @Constant(intValue = 2), require = 1)
    private int borealium$destroyAllCommandPools(int original) {
        return this.commandPools != null && this.commandPools.length > 0
                ? this.commandPools.length
                : original;
    }

    @ModifyConstant(method = "submit", constant = @Constant(longValue = 2L), require = 1)
    private long borealium$adaptiveSubmitLag(long original) {
        int allocatedDepth = this.commandPools != null ? this.commandPools.length : (int) original;
        return AdaptiveInFlightPolicy.selectInFlightLag(allocatedDepth);
    }

    // =========================================================================
    // Submit: tag endCommandBuffer() as submit-boundary and defer
    // awaitSubmitCompletion(N - 2) + pool/queue rotation until after
    // windowSurface.present() when armed by MinecraftPresentOrderMixin
    // =========================================================================

    @WrapOperation(
            method = "submit",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder;endCommandBuffer()V"
            ),
            require = 0
    )
    private void borealium$markSubmitBoundaryEndCb(
            VulkanCommandEncoder instance,
            Operation<Void> original) {
        this.vk2$inSubmitEndCb = true;
        try {
            original.call(instance);
        } finally {
            this.vk2$inSubmitEndCb = false;
        }
    }

    @Inject(method = "submit", at = @At("HEAD"), require = 0)
    private void borealium$completePriorDeferredPostSubmit(CallbackInfo ci) {
        this.vk2$deferringPostSubmit = false;
        vk2$completePendingPostSubmitIfAny();
    }

    @WrapOperation(
            method = "submit",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder;awaitSubmitCompletion(JJ)Z"
            ),
            require = 0
    )
    private boolean borealium$deferWaitForPresentOrder(
            VulkanCommandEncoder instance,
            long submitIndex,
            long timeoutNs,
            Operation<Boolean> original) {
        if (PresentOrderCoordinator.INSTANCE.consumeDeferRequest()) {
            this.vk2$deferredWaitSubmitIndex = submitIndex;
            this.vk2$deferredWaitTimeoutNs = timeoutNs;
            this.vk2$deferringPostSubmit = true;
            PresentOrderCoordinator.INSTANCE.registerPendingPostSubmit(this.vk2$postSubmitRunner);
            return true;
        }
        this.vk2$deferringPostSubmit = false;
        return original.call(instance, submitIndex, timeoutNs);
    }

    @WrapOperation(
            method = "submit",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanCommandPool;reset()V"
            ),
            require = 0
    )
    private void borealium$deferCommandPoolReset(
            VulkanCommandPool pool,
            Operation<Void> original) {
        if (this.vk2$deferringPostSubmit) {
            return;
        }
        original.call(pool);
    }

    @WrapOperation(
            method = "submit",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/DestructionQueue;rotate()Z"
            ),
            require = 0
    )
    private boolean borealium$deferDestroyQueueRotate(
            DestructionQueue<?> queue,
            Operation<Boolean> original) {
        if (this.vk2$deferringPostSubmit) {
            return false;
        }
        return original.call(queue);
    }

    @WrapOperation(
            method = "submit",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/checkpoints/CheckpointExtension$CheckpointStorage;rotate()V"
            ),
            require = 0
    )
    private void borealium$deferCheckpointRotate(
            CheckpointExtension.CheckpointStorage storage,
            Operation<Void> original) {
        if (this.vk2$deferringPostSubmit) {
            return;
        }
        original.call(storage);
    }

    @WrapOperation(
            method = "submit",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanTransientMemory;beginSubmit()V"
            ),
            require = 0
    )
    private void borealium$deferTransientBeginSubmit(
            VulkanTransientMemory memory,
            Operation<Void> original) {
        if (this.vk2$deferringPostSubmit) {
            return;
        }
        original.call(memory);
    }

    @Inject(method = "submit", at = @At("RETURN"), require = 0)
    private void borealium$clearDeferFlagAtSubmitTail(CallbackInfo ci) {
        this.vk2$deferringPostSubmit = false;
    }

    @Override
    public void vk2$executeTransientFirst(VkCommandBuffer cb) {
        if (cb == null) {
            return;
        }
        if ((Object) this.submissionBuilder instanceof VulkanSubmissionFrontAccess front
                && front.vk2$executeFirst(cb)) {
            return;
        }
        this.execute(cb);
    }

    @Override
    public long vk2$currentSubmitIndex() {
        return this.currentSubmitIndex;
    }

    @Override
    public long vk2$completedSubmitIndex() {
        return this.completedSubmitIndex;
    }

    @Override
    public void vk2$pruneDiscardedMainDepth(long liveMainDepthImage) {
        this.vk2$layoutTracker.pruneDiscardedNotMatching(liveMainDepthImage);
    }
}
