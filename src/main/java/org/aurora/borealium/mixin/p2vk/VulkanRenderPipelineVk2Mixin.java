package org.aurora.borealium.mixin.p2vk;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import org.aurora.borealium.renderopt.TileLocalOitCaps;
import org.aurora.borealium.renderopt.TileLocalOitMapping;
import org.aurora.borealium.telemetry.BenchTelemetry;
import org.aurora.borealium.vk2.CommandBufferStateCache;
import org.aurora.borealium.vk2.DirectSwapchain;
import org.aurora.borealium.vk2.DirectSwapchainFlip;
import org.aurora.borealium.vk2.HoneykrispGpuDetector;
import org.aurora.borealium.vk2.SpirvScreenSpaceScanner;
import org.aurora.borealium.vk2.VulkanDeviceVk2Access;
import org.aurora.borealium.vk2.VulkanRenderPipelineVk2Access;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRDynamicRendering;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkGraphicsPipelineCreateInfo;
import org.lwjgl.vulkan.VkPipelineColorBlendAttachmentState;
import org.lwjgl.vulkan.VkPipelineColorBlendStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineRasterizationStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineRenderingCreateInfo;
import org.lwjgl.vulkan.VkPipelineRenderingCreateInfoKHR;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkRenderingAttachmentLocationInfo;
import org.lwjgl.vulkan.VkRenderingInputAttachmentIndexInfo;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.LongBuffer;
import java.util.List;

/**
 * Enhances {@code VulkanRenderPipeline}:
 * <ul>
 *   <li>Narrows {@code VkPushConstantRange.stageFlags} in {@code VulkanRenderPipeline.compile()}
 *       from {@code VK_SHADER_STAGE_ALL (0x7FFFFFFF)} to {@code VERTEX_BIT | FRAGMENT_BIT (0x11)}
 *       (or {@code | TASK_BIT_EXT | MESH_BIT_EXT (0xD1)} when {@code VK_EXT_mesh_shader} is enabled).</li>
 *   <li>When {@code VK_KHR_dynamic_rendering_local_read} is enabled on the device, compiles a
 *       2-attachment ({@code [RGBA8_UNORM, RGBA16_SFLOAT]} + {@code D32_SFLOAT}) variant for every
 *       single-target {@code RGBA16_FLOAT} pipeline with {@code colorAttachmentLocations = [UNUSED, 0]}
 *       and {@code colorAttachmentInputIndices = [UNUSED, UNUSED]} so OIT {@code ACCUMULATE} draws
 *       execute inside the merged tile-local dynamic render pass with full Vulkan VUID conformance.</li>
 *   <li>Compiles a swapchain-format, inverted-{@code frontFace} variant of every single-target
 *       {@code RGBA8_UNORM} pipeline when direct-to-swapchain rendering is configured.</li>
 * </ul>
 */
@Mixin(value = VulkanRenderPipeline.class, priority = 900, remap = false)
public abstract class VulkanRenderPipelineVk2Mixin implements VulkanRenderPipelineVk2Access {
    @Shadow
    @Final
    private VulkanDevice device;

    @Unique
    private static final ThreadLocal<Integer> VK2_COMPILE_STAGE_MASK = new ThreadLocal<>();

    @Unique
    private static final ThreadLocal<Boolean> VK2_COMPILE_TILE_LOCAL_ELIGIBLE = new ThreadLocal<>();

    @Unique
    private static final ThreadLocal<Long> VK2_COMPILE_TILE_LOCAL_PIPELINE = new ThreadLocal<>();

    /** Non-null while an eligible pipeline compiles: variant handles {with depth, without depth}. */
    @Unique
    private static final ThreadLocal<long[]> VK2_COMPILE_DIRECT = new ThreadLocal<>();

    @Unique
    private long vk2$directWithDepth = 0L;

    @Unique
    private long vk2$directWithoutDepth = 0L;

    @Unique
    private int vk2$directFormat = 0;

    @Unique
    private int vk2$directShaderFlags = 0;

    @Unique
    private int vk2$pushConstantStageFlags = HoneykrispGpuDetector.VK_SHADER_STAGE_ALL;

    @Unique
    private long vk2$tileLocalOitWithDepthPipeline = 0L;

    @Unique
    private String vk2$debugName;

    @Unique
    private long vk2$set0LayoutCompatKey = 0L;

    @Unique
    private static boolean vk2$isTileLocalAccumulateCandidate(BackendRenderPipeline.CreateInfo createInfo) {
        // Gate only on static device support + boot sysprop (NOT the live P2VK toggle):
        // toggling P2VK off/on at runtime does not recompile existing pipelines, so skipping
        // 2-attachment variants while P2VK is temporarily off would permanently trip
        // markIncompatiblePipeline() once P2VK is re-enabled.
        if (!TileLocalOitCaps.isDeviceSupported()
                || !TileLocalOitCaps.isSyspropEnabled()
                || createInfo == null) {
            return false;
        }
        List<ColorTargetState> targets = createInfo.colorTargetStates();
        if (targets == null || targets.size() != 1) {
            return false;
        }
        ColorTargetState slot0 = targets.get(0);
        return slot0 != null && slot0.format() == GpuFormat.RGBA16_FLOAT;
    }

    @Unique
    private static boolean vk2$isDirectCandidate(BackendRenderPipeline.CreateInfo createInfo) {
        if (!DirectSwapchain.isConfigured() || createInfo == null) {
            return false;
        }
        List<ColorTargetState> targets = createInfo.colorTargetStates();
        return targets != null
                && targets.size() == 1
                && targets.get(0) != null
                && targets.get(0).format() == GpuFormat.RGBA8_UNORM;
    }

    @Unique
    private static int vk2$scanFragmentShaders(BackendRenderPipeline.CreateInfo createInfo) {
        int flags = 0;
        for (BackendRenderPipeline.CreateInfo.Shader shader : createInfo.shaders()) {
            if (shader.module().type() == ShaderType.FRAGMENT) {
                flags |= SpirvScreenSpaceScanner.scan(shader.module().spv());
            }
        }
        return flags;
    }

    @Unique
    private static void vk2$destroyPipelines(VulkanDevice device, long first, long second) {
        if (device == null || device.vkDevice() == null) {
            return;
        }
        if (first != 0L) {
            VK12.vkDestroyPipeline(device.vkDevice(), first, null);
        }
        if (second != 0L) {
            VK12.vkDestroyPipeline(device.vkDevice(), second, null);
        }
    }

    /** Compiles the swapchain variants next to the pipeline that they belong to. */
    @WrapMethod(method = "compile", require = 1)
    private static VulkanRenderPipeline borealium$attachDirectVariants(
            VulkanDevice device,
            BackendRenderPipeline.CreateInfo createInfo,
            Operation<VulkanRenderPipeline> original) {
        if (!vk2$isDirectCandidate(createInfo)) {
            VulkanRenderPipeline compiled = original.call(device, createInfo);
            if (BenchTelemetry.ENABLED && createInfo != null
                    && (Object) compiled instanceof VulkanRenderPipelineVk2Access access) {
                access.vk2$setDebugName(createInfo.name());
            }
            return compiled;
        }
        int format = DirectSwapchain.swapchainFormat();
        long[] handles = new long[2];
        long[] outer = VK2_COMPILE_DIRECT.get();
        VK2_COMPILE_DIRECT.set(handles);
        boolean attached = false;
        try {
            VulkanRenderPipeline compiled = original.call(device, createInfo);
            if ((Object) compiled instanceof VulkanRenderPipelineVk2Access access) {
                access.vk2$setDirectPipelines(handles[0], handles[1], format, vk2$scanFragmentShaders(createInfo));
                if (BenchTelemetry.ENABLED && createInfo != null) {
                    access.vk2$setDebugName(createInfo.name());
                }
                attached = true;
            }
            return compiled;
        } finally {
            if (!attached) {
                vk2$destroyPipelines(device, handles[0], handles[1]);
            }
            if (outer != null) {
                VK2_COMPILE_DIRECT.set(outer);
            } else {
                VK2_COMPILE_DIRECT.remove();
            }
        }
    }

    /**
     * Dynamic rendering requires the pipeline's color format to equal the attachment's, and RenderPearl
     * bakes {@code frontFace}. So every RGBA8 pipeline gets a twin that differs in exactly these two.
     */
    @WrapOperation(
            method = "compile",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK12;vkCreateGraphicsPipelines(Lorg/lwjgl/vulkan/VkDevice;JLorg/lwjgl/vulkan/VkGraphicsPipelineCreateInfo$Buffer;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Ljava/nio/LongBuffer;)I"
            ),
            require = 1
    )
    private static int borealium$compileDirectVariant(
            VkDevice vkDevice,
            long pipelineCache,
            VkGraphicsPipelineCreateInfo.Buffer createInfos,
            VkAllocationCallbacks allocator,
            LongBuffer pPipelines,
            Operation<Integer> original) {
        int result = original.call(vkDevice, pipelineCache, createInfos, allocator, pPipelines);
        long[] handles = VK2_COMPILE_DIRECT.get();
        if (handles == null || result != VK10.VK_SUCCESS || createInfos.remaining() != 1) {
            return result;
        }
        VkGraphicsPipelineCreateInfo source = createInfos.get(createInfos.position());
        VkPipelineRasterizationStateCreateInfo raster = source.pRasterizationState();
        if (source.pNext() == 0L || raster == null) {
            return result;
        }
        VkPipelineRenderingCreateInfoKHR rendering = VkPipelineRenderingCreateInfoKHR.create(source.pNext());
        if (rendering.sType() != KHRDynamicRendering.VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO_KHR
                || rendering.colorAttachmentCount() != 1) {
            return result;
        }
        int slot = rendering.depthAttachmentFormat() != VK10.VK_FORMAT_UNDEFINED ? 0 : 1;
        if (handles[slot] != 0L) {
            return result;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPipelineRenderingCreateInfoKHR directRendering = VkPipelineRenderingCreateInfoKHR.calloc(stack)
                    .set(rendering)
                    .pColorAttachmentFormats(stack.ints(DirectSwapchain.swapchainFormat()));
            VkPipelineRasterizationStateCreateInfo directRaster =
                    VkPipelineRasterizationStateCreateInfo.calloc(stack)
                            .set(raster)
                            .frontFace(DirectSwapchainFlip.invertFrontFace(raster.frontFace()));
            VkGraphicsPipelineCreateInfo.Buffer direct = VkGraphicsPipelineCreateInfo.calloc(1, stack);
            direct.get(0)
                    .set(source)
                    .pNext(directRendering.address())
                    .pRasterizationState(directRaster);
            LongBuffer pDirect = stack.callocLong(1);
            int rc = original.call(vkDevice, pipelineCache, direct, allocator, pDirect);
            if (rc == VK10.VK_SUCCESS) {
                handles[slot] = pDirect.get(0);
            } else {
                DirectSwapchain.markIncompatible(null, "swapchain pipeline variant failed to compile (" + rc + ")");
            }
        }
        return result;
    }

    @WrapMethod(method = "compile", require = 0)
    private static VulkanRenderPipeline borealium$scopePushConstantStageMask(
            VulkanDevice device,
            BackendRenderPipeline.CreateInfo createInfo,
            Operation<VulkanRenderPipeline> original) {
        boolean meshEnabled = device instanceof VulkanDeviceVk2Access acc && acc.vk2$meshShaderEnabled();
        int mask = HoneykrispGpuDetector.computePushConstantStageMask(meshEnabled);
        boolean tileLocalCandidate = vk2$isTileLocalAccumulateCandidate(createInfo);

        Integer prevMask = VK2_COMPILE_STAGE_MASK.get();
        Boolean prevEligible = VK2_COMPILE_TILE_LOCAL_ELIGIBLE.get();
        Long prevLocalPipe = VK2_COMPILE_TILE_LOCAL_PIPELINE.get();

        VK2_COMPILE_STAGE_MASK.set(mask);
        VK2_COMPILE_TILE_LOCAL_ELIGIBLE.set(tileLocalCandidate);
        VK2_COMPILE_TILE_LOCAL_PIPELINE.set(null);

        boolean attached = false;
        try {
            VulkanRenderPipeline compiled = original.call(device, createInfo);
            Long localPipe = VK2_COMPILE_TILE_LOCAL_PIPELINE.get();
            if ((Object) compiled instanceof VulkanRenderPipelineVk2Access acc) {
                acc.vk2$setPushConstantStageFlags(mask);
                if (createInfo != null) {
                    acc.vk2$setSet0LayoutCompatKey(CommandBufferStateCache.computeSet0CompatKey(
                            createInfo.uniforms(),
                            createInfo.pushConstantsSize(),
                            mask));
                }
                if (localPipe != null && localPipe != 0L) {
                    acc.vk2$setTileLocalOitWithDepthPipeline(localPipe);
                    attached = true;
                }
            }
            return compiled;
        } finally {
            if (!attached) {
                Long orphan = VK2_COMPILE_TILE_LOCAL_PIPELINE.get();
                if (orphan != null && orphan != 0L && device != null && device.vkDevice() != null) {
                    VK12.vkDestroyPipeline(device.vkDevice(), orphan, null);
                }
            }
            if (prevMask != null) {
                VK2_COMPILE_STAGE_MASK.set(prevMask);
            } else {
                VK2_COMPILE_STAGE_MASK.remove();
            }
            if (prevEligible != null) {
                VK2_COMPILE_TILE_LOCAL_ELIGIBLE.set(prevEligible);
            } else {
                VK2_COMPILE_TILE_LOCAL_ELIGIBLE.remove();
            }
            if (prevLocalPipe != null) {
                VK2_COMPILE_TILE_LOCAL_PIPELINE.set(prevLocalPipe);
            } else {
                VK2_COMPILE_TILE_LOCAL_PIPELINE.remove();
            }
        }
    }

    @WrapOperation(
            method = "compile",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK12;vkCreateGraphicsPipelines(Lorg/lwjgl/vulkan/VkDevice;JLorg/lwjgl/vulkan/VkGraphicsPipelineCreateInfo$Buffer;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Ljava/nio/LongBuffer;)I"
            ),
            require = 0
    )
    private static int borealium$compileTileLocalOitVariant(
            VkDevice vkDevice,
            long pipelineCache,
            VkGraphicsPipelineCreateInfo.Buffer createInfos,
            VkAllocationCallbacks allocator,
            LongBuffer pPipelines,
            Operation<Integer> original) {
        int result = original.call(vkDevice, pipelineCache, createInfos, allocator, pPipelines);
        if (result != VK10.VK_SUCCESS
                || !Boolean.TRUE.equals(VK2_COMPILE_TILE_LOCAL_ELIGIBLE.get())
                || VK2_COMPILE_TILE_LOCAL_PIPELINE.get() != null
                || createInfos == null
                || createInfos.remaining() != 1) {
            return result;
        }

        VkGraphicsPipelineCreateInfo orig = createInfos.get(createInfos.position());
        long origNextAddr = orig.pNext();
        if (origNextAddr == 0L) {
            return result;
        }
        VkPipelineRenderingCreateInfoKHR origRendering = VkPipelineRenderingCreateInfoKHR.create(origNextAddr);
        if (origRendering.sType() != KHRDynamicRendering.VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO_KHR
                || origRendering.colorAttachmentCount() != 1
                || origRendering.depthAttachmentFormat() != VK10.VK_FORMAT_D32_SFLOAT) {
            return result;
        }
        VkPipelineColorBlendStateCreateInfo origBlend = orig.pColorBlendState();
        VkPipelineColorBlendAttachmentState.Buffer origBlendAtts =
                origBlend != null ? origBlend.pAttachments() : null;
        if (origBlendAtts == null || origBlendAtts.remaining() != 1) {
            return result;
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPipelineColorBlendAttachmentState.Buffer blendAtts2 =
                    VkPipelineColorBlendAttachmentState.calloc(TileLocalOitMapping.COLOR_ATTACHMENT_COUNT, stack);
            // Set identical blend state on both slots to satisfy
            // VUID-VkPipelineColorBlendStateCreateInfo-pAttachments-00605 even without
            // independentBlend; att[0] is mapped to VK_ATTACHMENT_UNUSED during ACCUMULATE.
            VkPipelineColorBlendAttachmentState origSlot0 = origBlendAtts.get(origBlendAtts.position());
            blendAtts2.get(TileLocalOitMapping.ATTACHMENT_INDEX_MAIN_COLOR).set(origSlot0);
            blendAtts2.get(TileLocalOitMapping.ATTACHMENT_INDEX_TRANSIENT_ACCUMULATE).set(origSlot0);

            VkPipelineColorBlendStateCreateInfo blend2 =
                    VkPipelineColorBlendStateCreateInfo.calloc(stack)
                            .set(origBlend)
                            .pAttachments(blendAtts2);

            TileLocalOitMapping.SubphaseMapping accMap = TileLocalOitMapping.ACCUMULATE_MAPPING;
            VkRenderingInputAttachmentIndexInfo inputIdxInfo =
                    VkRenderingInputAttachmentIndexInfo.calloc(stack)
                            .sType$Default()
                            .pNext(origRendering.pNext())
                            .pColorAttachmentInputIndices(stack.ints(accMap.inputIndexAt(0), accMap.inputIndexAt(1)))
                            .pDepthInputAttachmentIndex(stack.ints(accMap.depthInputAttachmentIndex()))
                            .pStencilInputAttachmentIndex(stack.ints(accMap.stencilInputAttachmentIndex()));

            VkRenderingAttachmentLocationInfo locInfo =
                    VkRenderingAttachmentLocationInfo.calloc(stack)
                            .sType$Default()
                            .pNext(inputIdxInfo.address())
                            .pColorAttachmentLocations(stack.ints(accMap.locationAt(0), accMap.locationAt(1)));

            VkPipelineRenderingCreateInfo rendering2 =
                    VkPipelineRenderingCreateInfo.calloc(stack)
                            .sType$Default()
                            .pNext(locInfo.address())
                            .viewMask(origRendering.viewMask())
                            .pColorAttachmentFormats(stack.ints(
                                    VK10.VK_FORMAT_R8G8B8A8_UNORM,
                                    VK10.VK_FORMAT_R16G16B16A16_SFLOAT))
                            .depthAttachmentFormat(origRendering.depthAttachmentFormat())
                            .stencilAttachmentFormat(origRendering.stencilAttachmentFormat());

            VkGraphicsPipelineCreateInfo.Buffer gpci2 = VkGraphicsPipelineCreateInfo.calloc(1, stack);
            gpci2.get(0)
                    .set(orig)
                    .pNext(rendering2.address())
                    .pColorBlendState(blend2);

            LongBuffer pLocal = stack.callocLong(1);
            int localRes = VK12.vkCreateGraphicsPipelines(vkDevice, pipelineCache, gpci2, allocator, pLocal);
            if (localRes == VK10.VK_SUCCESS && pLocal.get(0) != 0L) {
                VK2_COMPILE_TILE_LOCAL_PIPELINE.set(pLocal.get(0));
            } else {
                VK2_COMPILE_TILE_LOCAL_PIPELINE.set(0L);
                TileLocalOitCaps.markIncompatiblePipeline(
                        "2-attachment tile-local accumulate pipeline creation failed (" + localRes + ")");
            }
        } catch (Throwable t) {
            VK2_COMPILE_TILE_LOCAL_PIPELINE.set(0L);
            TileLocalOitCaps.markIncompatiblePipeline(
                    "exception compiling 2-attachment tile-local pipeline: " + t.getMessage());
        }
        return result;
    }

    @WrapOperation(
            method = "compile",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VkPushConstantRange$Buffer;stageFlags(I)Lorg/lwjgl/vulkan/VkPushConstantRange$Buffer;"
            ),
            require = 0
    )
    private static VkPushConstantRange.Buffer borealium$narrowPushConstantRangeStages(
            VkPushConstantRange.Buffer instance,
            int originalStageFlags,
            Operation<VkPushConstantRange.Buffer> original) {
        Integer mask = VK2_COMPILE_STAGE_MASK.get();
        int effective = mask != null ? mask : originalStageFlags;
        return original.call(instance, effective);
    }

    @Inject(method = "destroy", at = @At("HEAD"), require = 0)
    private void borealium$destroyTileLocalOitPipeline(CallbackInfo ci) {
        long handle = this.vk2$tileLocalOitWithDepthPipeline;
        if (handle != 0L) {
            this.vk2$tileLocalOitWithDepthPipeline = 0L;
            if (this.device != null && this.device.vkDevice() != null) {
                VK12.vkDestroyPipeline(this.device.vkDevice(), handle, null);
            }
        }
        vk2$destroyPipelines(this.device, this.vk2$directWithDepth, this.vk2$directWithoutDepth);
        this.vk2$directWithDepth = 0L;
        this.vk2$directWithoutDepth = 0L;
        DirectSwapchain.onPipelineDestroyed(this);
    }

    @Override
    public long vk2$directPipeline(boolean hasDepth) {
        if (this.vk2$directFormat != DirectSwapchain.swapchainFormat()) {
            return 0L;
        }
        return hasDepth ? this.vk2$directWithDepth : this.vk2$directWithoutDepth;
    }

    @Override
    public int vk2$directShaderFlags() {
        return this.vk2$directShaderFlags;
    }

    @Override
    public void vk2$setDirectPipelines(long withDepth, long withoutDepth, int format, int shaderFlags) {
        this.vk2$directWithDepth = withDepth;
        this.vk2$directWithoutDepth = withoutDepth;
        this.vk2$directFormat = format;
        this.vk2$directShaderFlags = shaderFlags;
    }

    @Override
    public int vk2$pushConstantStageFlags() {
        return this.vk2$pushConstantStageFlags;
    }

    @Override
    public void vk2$setPushConstantStageFlags(int stageFlags) {
        this.vk2$pushConstantStageFlags = stageFlags;
    }

    @Override
    public long vk2$tileLocalOitWithDepthPipeline() {
        return this.vk2$tileLocalOitWithDepthPipeline;
    }

    @Override
    public void vk2$setTileLocalOitWithDepthPipeline(long pipeline) {
        this.vk2$tileLocalOitWithDepthPipeline = pipeline;
    }

    @Override
    public String vk2$debugName() {
        return this.vk2$debugName;
    }

    @Override
    public void vk2$setDebugName(String name) {
        this.vk2$debugName = name;
    }

    @Override
    public long vk2$set0LayoutCompatKey() {
        return this.vk2$set0LayoutCompatKey;
    }

    @Override
    public void vk2$setSet0LayoutCompatKey(long compatKey) {
        this.vk2$set0LayoutCompatKey = compatKey;
    }
}
