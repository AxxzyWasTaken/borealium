package org.aurora.borealium.vk2;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import org.aurora.borealium.renderopt.TileLocalOitCaps;
import org.aurora.borealium.renderopt.TileLocalOitMapping;
import org.aurora.borealium.renderopt.TileLocalOitShaderSource;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkGraphicsPipelineCreateInfo;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkPipelineColorBlendAttachmentState;
import org.lwjgl.vulkan.VkPipelineColorBlendStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineDepthStencilStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineDynamicStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineInputAssemblyStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineMultisampleStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineRasterizationStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineRenderingCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPipelineVertexInputStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineViewportStateCreateInfo;
import org.lwjgl.vulkan.VkRenderingAttachmentLocationInfo;
import org.lwjgl.vulkan.VkRenderingInputAttachmentIndexInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.Arrays;

/**
 * Per-{@link VulkanDevice} Vulkan resource manager for Tile-Local In-Pass Wavelet OIT.
 *
 * <p>Owns and manages the lifetime of:
 * <ul>
 *   <li>The non-push {@code VkDescriptorSetLayout}, {@code VkPipelineLayout}, and 2-attachment
 *       {@code oit_composite_local_read} {@code VkPipeline} (bound in Sub-phase 2 with
 *       {@code depthTestEnable = false}, {@code depthWriteEnable = false},
 *       {@code colorAttachmentLocations = [0, UNUSED]}, and
 *       {@code colorAttachmentInputIndices = [UNUSED, 0]}).</li>
 *   <li>The dedicated transient {@code RGBA16_FLOAT} {@code accumulate} {@code VkImage} +
 *       {@code VmaAllocation} + identity-swizzle {@code VkImageView} created strictly with
 *       {@code COLOR_ATTACHMENT | INPUT_ATTACHMENT | TRANSIENT_ATTACHMENT} and
 *       {@code VK_MEMORY_PROPERTY_LAZILY_ALLOCATED_BIT} preferred flags.</li>
 *   <li>A bounded non-push {@code VkDescriptorPool} with a zero-allocation flat cache validated
 *       by live Java object identity ({@link WeakReference}) plus {@code !isClosed()} checks, so
 *       descriptor sets are never mutated in flight and can never silently alias a destroyed and
 *       recreated {@code CrossFrameResourcePool} {@code VkImageView} handle.</li>
 * </ul>
 */
public final class TileLocalOitRuntime {
    private static final Logger LOGGER = LoggerFactory.getLogger("Borealium/TileLocalOit");

    private static final int MAX_DESCRIPTOR_SETS_PER_POOL = 64;
    private static final int MAX_CACHED_SETS = 8;

    /** Reusable zero-allocation output carrier populated by {@link #prepare}. */
    public static final class PreparedPass {
        private long transientImage;
        private long transientImageView;
        private long compositePipeline;
        private long compositePipelineLayout;
        private long compositeDescriptorSet;

        PreparedPass set(
                long transientImage,
                long transientImageView,
                long compositePipeline,
                long compositePipelineLayout,
                long compositeDescriptorSet) {
            this.transientImage = transientImage;
            this.transientImageView = transientImageView;
            this.compositePipeline = compositePipeline;
            this.compositePipelineLayout = compositePipelineLayout;
            this.compositeDescriptorSet = compositeDescriptorSet;
            return this;
        }

        public long transientImage() {
            return transientImage;
        }

        public long transientImageView() {
            return transientImageView;
        }

        public long compositePipeline() {
            return compositePipeline;
        }

        public long compositePipelineLayout() {
            return compositePipelineLayout;
        }

        public long compositeDescriptorSet() {
            return compositeDescriptorSet;
        }
    }

    private final VulkanDevice device;
    private final PreparedPass preparedScratch = new PreparedPass();

    private long descriptorSetLayout = 0L;
    private long pipelineLayout = 0L;
    private long compositePipeline = 0L;
    private boolean pipelineInitAttempted = false;

    private long transientImage = 0L;
    private long transientAllocation = 0L;
    private long transientImageView = 0L;
    private int transientWidth = 0;
    private int transientHeight = 0;

    private long descriptorPool = 0L;
    private int allocatedSetsInPool = 0;

    // Flat identity-verified descriptor set cache (zero boxing / zero per-frame allocations)
    private final long[] cacheAccumView = new long[MAX_CACHED_SETS];
    private final long[] cacheCoeff0Handle = new long[MAX_CACHED_SETS];
    private final long[] cacheCoeff1Handle = new long[MAX_CACHED_SETS];
    private final long[] cacheSamplerHandle = new long[MAX_CACHED_SETS];
    @SuppressWarnings("unchecked")
    private final WeakReference<VulkanGpuTextureView>[] cacheCoeff0Ref = new WeakReference[MAX_CACHED_SETS];
    @SuppressWarnings("unchecked")
    private final WeakReference<VulkanGpuTextureView>[] cacheCoeff1Ref = new WeakReference[MAX_CACHED_SETS];
    @SuppressWarnings("unchecked")
    private final WeakReference<VulkanGpuSampler>[] cacheSamplerRef = new WeakReference[MAX_CACHED_SETS];
    private final long[] cacheDescriptorSet = new long[MAX_CACHED_SETS];
    private int cacheCount = 0;

    private boolean destroyed = false;

    public TileLocalOitRuntime(VulkanDevice device) {
        this.device = device;
    }

    /**
     * Ensures the composite pipeline, sized transient {@code accumulate} image/view, and
     * immutable non-push {@code VkDescriptorSet} are ready before {@code vkCmdBeginRendering}.
     * Returns {@code null} on any error (latching runtime fallback cleanly).
     */
    public PreparedPass prepare(VulkanCommandEncoder encoder, TileLocalOitPassRequest req) {
        if (this.destroyed || this.device == null || encoder == null || req == null) {
            return null;
        }
        VkDevice vkDevice = this.device.vkDevice();
        if (vkDevice == null || req.width() <= 0 || req.height() <= 0) {
            return null;
        }
        VulkanGpuTextureView coeff0ViewObj = req.coeff0View();
        VulkanGpuTextureView coeff1ViewObj = req.coeff1View();
        VulkanGpuSampler samplerObj = req.nearestClampSampler();
        if (coeff0ViewObj == null || coeff1ViewObj == null || samplerObj == null
                || coeff0ViewObj.isClosed() || coeff1ViewObj.isClosed() || samplerObj.isClosed()) {
            return null;
        }

        if (!ensureCompositePipeline(vkDevice)) {
            return null;
        }
        if (!ensureTransientImage(vkDevice, encoder, req.width(), req.height())) {
            return null;
        }

        if (this.transientImageView == 0L) {
            return null;
        }

        long descriptorSet = acquireDescriptorSet(
                vkDevice, encoder, this.transientImageView, coeff0ViewObj, coeff1ViewObj, samplerObj);
        if (descriptorSet == 0L) {
            return null;
        }

        return this.preparedScratch.set(
                this.transientImage,
                this.transientImageView,
                this.compositePipeline,
                this.pipelineLayout,
                descriptorSet);
    }

    private boolean ensureCompositePipeline(VkDevice vkDevice) {
        if (this.compositePipeline != 0L) {
            return true;
        }
        if (this.pipelineInitAttempted) {
            return false;
        }
        this.pipelineInitAttempted = true;

        long vsModule = 0L;
        long fsModule = 0L;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            // 1. Non-push VkDescriptorSetLayout (flags = 0; required by Honeykrisp local_read)
            VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(3, stack);
            bindings.get(0)
                    .binding(0)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT)
                    .descriptorCount(1)
                    .stageFlags(VK10.VK_SHADER_STAGE_FRAGMENT_BIT);
            bindings.get(1)
                    .binding(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1)
                    .stageFlags(VK10.VK_SHADER_STAGE_FRAGMENT_BIT);
            bindings.get(2)
                    .binding(2)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1)
                    .stageFlags(VK10.VK_SHADER_STAGE_FRAGMENT_BIT);

            VkDescriptorSetLayoutCreateInfo dslInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType$Default()
                    .flags(0)
                    .pBindings(bindings);
            LongBuffer pDsl = stack.mallocLong(1);
            int res = VK10.vkCreateDescriptorSetLayout(vkDevice, dslInfo, null, pDsl);
            if (res != VK10.VK_SUCCESS) {
                failPipelineInit(vkDevice, "vkCreateDescriptorSetLayout failed (" + res + ")");
                return false;
            }
            this.descriptorSetLayout = pDsl.get(0);

            // 2. VkPipelineLayout (set 0 only, zero push constants)
            VkPipelineLayoutCreateInfo plInfo = VkPipelineLayoutCreateInfo.calloc(stack)
                    .sType$Default()
                    .pSetLayouts(stack.longs(this.descriptorSetLayout));
            LongBuffer pPl = stack.mallocLong(1);
            res = VK10.vkCreatePipelineLayout(vkDevice, plInfo, null, pPl);
            if (res != VK10.VK_SUCCESS) {
                failPipelineInit(vkDevice, "vkCreatePipelineLayout failed (" + res + ")");
                return false;
            }
            this.pipelineLayout = pPl.get(0);

            // 3. Compile GLSL 450 shaders -> SPIR-V -> temporary VkShaderModules
            byte[] vsSpirv = TileLocalOitShaderSource.compileGlslToSpirv(
                    TileLocalOitShaderSource.VERTEX_GLSL_450,
                    Shaderc.shaderc_glsl_vertex_shader,
                    "borealium_oit_composite_local_read.vert");
            byte[] fsSpirv = TileLocalOitShaderSource.compileGlslToSpirv(
                    TileLocalOitShaderSource.FRAGMENT_GLSL_450,
                    Shaderc.shaderc_glsl_fragment_shader,
                    "borealium_oit_composite_local_read.frag");

            vsModule = createShaderModule(vkDevice, vsSpirv);
            fsModule = createShaderModule(vkDevice, fsSpirv);
            if (vsModule == 0L || fsModule == 0L) {
                failPipelineInit(vkDevice, "vkCreateShaderModule failed for tile-local OIT composite");
                return false;
            }

            // 4. Graphics pipeline matching 2-att merged pass + Sub-phase 2 local_read mappings
            ByteBuffer mainName = stack.UTF8("main");
            VkPipelineShaderStageCreateInfo.Buffer stages = VkPipelineShaderStageCreateInfo.calloc(2, stack);
            stages.get(0)
                    .sType$Default()
                    .stage(VK10.VK_SHADER_STAGE_VERTEX_BIT)
                    .module(vsModule)
                    .pName(mainName);
            stages.get(1)
                    .sType$Default()
                    .stage(VK10.VK_SHADER_STAGE_FRAGMENT_BIT)
                    .module(fsModule)
                    .pName(mainName);

            VkPipelineVertexInputStateCreateInfo vertexInput =
                    VkPipelineVertexInputStateCreateInfo.calloc(stack).sType$Default();

            VkPipelineInputAssemblyStateCreateInfo inputAssembly =
                    VkPipelineInputAssemblyStateCreateInfo.calloc(stack)
                            .sType$Default()
                            .topology(VK10.VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST)
                            .primitiveRestartEnable(false);

            VkPipelineViewportStateCreateInfo viewportState =
                    VkPipelineViewportStateCreateInfo.calloc(stack)
                            .sType$Default()
                            .viewportCount(1)
                            .scissorCount(1);

            VkPipelineRasterizationStateCreateInfo rasterizer =
                    VkPipelineRasterizationStateCreateInfo.calloc(stack)
                            .sType$Default()
                            .depthClampEnable(false)
                            .rasterizerDiscardEnable(false)
                            .polygonMode(VK10.VK_POLYGON_MODE_FILL)
                            .cullMode(VK10.VK_CULL_MODE_NONE)
                            .frontFace(VK10.VK_FRONT_FACE_COUNTER_CLOCKWISE)
                            .depthBiasEnable(false)
                            .lineWidth(1.0f);

            VkPipelineMultisampleStateCreateInfo multisample =
                    VkPipelineMultisampleStateCreateInfo.calloc(stack)
                            .sType$Default()
                            .rasterizationSamples(VK10.VK_SAMPLE_COUNT_1_BIT)
                            .sampleShadingEnable(false);

            // Depth test & write MUST be disabled for Honeykrisp on-chip local_read eligibility
            VkPipelineDepthStencilStateCreateInfo depthStencil =
                    VkPipelineDepthStencilStateCreateInfo.calloc(stack)
                            .sType$Default()
                            .depthTestEnable(false)
                            .depthWriteEnable(false)
                            .depthCompareOp(VK10.VK_COMPARE_OP_ALWAYS)
                            .depthBoundsTestEnable(false)
                            .stencilTestEnable(false);

            // Blend state: identical TRANSLUCENT_PREMULTIPLIED_ALPHA (ONE, ONE_MINUS_SRC_ALPHA) on
            // both slots to satisfy VUID-VkPipelineColorBlendStateCreateInfo-pAttachments-00605
            // even without independentBlend; att[1] is mapped to VK_ATTACHMENT_UNUSED in Sub-phase 2.
            VkPipelineColorBlendAttachmentState.Buffer blendAtts =
                    VkPipelineColorBlendAttachmentState.calloc(TileLocalOitMapping.COLOR_ATTACHMENT_COUNT, stack);
            int allRgba = VK10.VK_COLOR_COMPONENT_R_BIT
                    | VK10.VK_COLOR_COMPONENT_G_BIT
                    | VK10.VK_COLOR_COMPONENT_B_BIT
                    | VK10.VK_COLOR_COMPONENT_A_BIT;
            blendAtts.get(TileLocalOitMapping.ATTACHMENT_INDEX_MAIN_COLOR)
                    .blendEnable(true)
                    .srcColorBlendFactor(VK10.VK_BLEND_FACTOR_ONE)
                    .dstColorBlendFactor(VK10.VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
                    .colorBlendOp(VK10.VK_BLEND_OP_ADD)
                    .srcAlphaBlendFactor(VK10.VK_BLEND_FACTOR_ONE)
                    .dstAlphaBlendFactor(VK10.VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
                    .alphaBlendOp(VK10.VK_BLEND_OP_ADD)
                    .colorWriteMask(allRgba);
            blendAtts.get(TileLocalOitMapping.ATTACHMENT_INDEX_TRANSIENT_ACCUMULATE)
                    .set(blendAtts.get(TileLocalOitMapping.ATTACHMENT_INDEX_MAIN_COLOR));

            VkPipelineColorBlendStateCreateInfo colorBlend =
                    VkPipelineColorBlendStateCreateInfo.calloc(stack)
                            .sType$Default()
                            .logicOpEnable(false)
                            .pAttachments(blendAtts);

            VkPipelineDynamicStateCreateInfo dynamicState =
                    VkPipelineDynamicStateCreateInfo.calloc(stack)
                            .sType$Default()
                            .pDynamicStates(stack.ints(
                                    VK10.VK_DYNAMIC_STATE_VIEWPORT,
                                    VK10.VK_DYNAMIC_STATE_SCISSOR));

            // Chain VkRenderingInputAttachmentIndexInfo + VkRenderingAttachmentLocationInfo +
            // VkPipelineRenderingCreateInfo matching Sub-phase 2 command-buffer state bit-for-bit
            TileLocalOitMapping.SubphaseMapping comp = TileLocalOitMapping.COMPOSITE_MAPPING;
            VkRenderingInputAttachmentIndexInfo inputIdxInfo =
                    VkRenderingInputAttachmentIndexInfo.calloc(stack)
                            .sType$Default()
                            .pColorAttachmentInputIndices(stack.ints(comp.inputIndexAt(0), comp.inputIndexAt(1)))
                            .pDepthInputAttachmentIndex(stack.ints(comp.depthInputAttachmentIndex()))
                            .pStencilInputAttachmentIndex(stack.ints(comp.stencilInputAttachmentIndex()));

            VkRenderingAttachmentLocationInfo locInfo =
                    VkRenderingAttachmentLocationInfo.calloc(stack)
                            .sType$Default()
                            .pNext(inputIdxInfo.address())
                            .pColorAttachmentLocations(stack.ints(comp.locationAt(0), comp.locationAt(1)));

            VkPipelineRenderingCreateInfo renderingInfo =
                    VkPipelineRenderingCreateInfo.calloc(stack)
                            .sType$Default()
                            .pNext(locInfo.address())
                            .viewMask(0)
                            .pColorAttachmentFormats(stack.ints(
                                    VK10.VK_FORMAT_R8G8B8A8_UNORM,
                                    VK10.VK_FORMAT_R16G16B16A16_SFLOAT))
                            .depthAttachmentFormat(VK10.VK_FORMAT_D32_SFLOAT)
                            .stencilAttachmentFormat(VK10.VK_FORMAT_UNDEFINED);

            VkGraphicsPipelineCreateInfo.Buffer gpci = VkGraphicsPipelineCreateInfo.calloc(1, stack);
            gpci.get(0)
                    .sType$Default()
                    .pNext(renderingInfo.address())
                    .pStages(stages)
                    .pVertexInputState(vertexInput)
                    .pInputAssemblyState(inputAssembly)
                    .pViewportState(viewportState)
                    .pRasterizationState(rasterizer)
                    .pMultisampleState(multisample)
                    .pDepthStencilState(depthStencil)
                    .pColorBlendState(colorBlend)
                    .pDynamicState(dynamicState)
                    .layout(this.pipelineLayout);

            LongBuffer pPipeline = stack.callocLong(1);
            res = VK10.vkCreateGraphicsPipelines(vkDevice, 0L, gpci, null, pPipeline);
            if (res != VK10.VK_SUCCESS || pPipeline.get(0) == 0L) {
                failPipelineInit(vkDevice, "vkCreateGraphicsPipelines failed (" + res + ")");
                return false;
            }
            this.compositePipeline = pPipeline.get(0);
            LOGGER.info("Compiled Tile-Local OIT local-read composite pipeline cleanly");
            return true;
        } catch (Throwable t) {
            failPipelineInit(vkDevice, "exception building composite pipeline: " + t.getMessage());
            return false;
        } finally {
            if (fsModule != 0L) {
                VK10.vkDestroyShaderModule(vkDevice, fsModule, null);
            }
            if (vsModule != 0L) {
                VK10.vkDestroyShaderModule(vkDevice, vsModule, null);
            }
        }
    }

    private void failPipelineInit(VkDevice vkDevice, String reason) {
        if (this.compositePipeline != 0L) {
            VK10.vkDestroyPipeline(vkDevice, this.compositePipeline, null);
            this.compositePipeline = 0L;
        }
        if (this.pipelineLayout != 0L) {
            VK10.vkDestroyPipelineLayout(vkDevice, this.pipelineLayout, null);
            this.pipelineLayout = 0L;
        }
        if (this.descriptorSetLayout != 0L) {
            VK10.vkDestroyDescriptorSetLayout(vkDevice, this.descriptorSetLayout, null);
            this.descriptorSetLayout = 0L;
        }
        TileLocalOitCaps.tripRuntimeFallback(reason);
    }

    private static long createShaderModule(VkDevice vkDevice, byte[] spirv) {
        if (spirv == null || spirv.length == 0 || (spirv.length & 3) != 0) {
            return 0L;
        }
        ByteBuffer nativeCode = MemoryUtil.memAlloc(spirv.length);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            nativeCode.put(spirv).flip();
            VkShaderModuleCreateInfo info = VkShaderModuleCreateInfo.calloc(stack)
                    .sType$Default()
                    .pCode(nativeCode);
            LongBuffer pModule = stack.mallocLong(1);
            int res = VK10.vkCreateShaderModule(vkDevice, info, null, pModule);
            return res == VK10.VK_SUCCESS ? pModule.get(0) : 0L;
        } finally {
            MemoryUtil.memFree(nativeCode);
        }
    }

    private boolean ensureTransientImage(
            VkDevice vkDevice,
            VulkanCommandEncoder encoder,
            int width,
            int height) {
        if (this.transientImage != 0L
                && this.transientImageView != 0L
                && this.transientWidth == width
                && this.transientHeight == height) {
            return true;
        }

        // Retire previous transient image/view/allocation and descriptor pool safely after GPU finishes
        retireTransientImageAsync(vkDevice, encoder);
        retireDescriptorPoolAsync(vkDevice, encoder);

        long vma = this.device.vma();
        if (vma == 0L) {
            TileLocalOitCaps.tripRuntimeFallback("VMA allocator handle is 0");
            return false;
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageCreateInfo imgInfo = VkImageCreateInfo.calloc(stack)
                    .sType$Default()
                    .imageType(VK10.VK_IMAGE_TYPE_2D)
                    .format(VK10.VK_FORMAT_R16G16B16A16_SFLOAT)
                    .mipLevels(1)
                    .arrayLayers(1)
                    .samples(VK10.VK_SAMPLE_COUNT_1_BIT)
                    .tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
                    .usage(TileLocalOitMapping.TRANSIENT_IMAGE_USAGE)
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
                    .initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
            imgInfo.extent().set(width, height, 1);

            VmaAllocationCreateInfo allocInfo = VmaAllocationCreateInfo.calloc(stack)
                    .usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE)
                    .preferredFlags(VK10.VK_MEMORY_PROPERTY_LAZILY_ALLOCATED_BIT);

            LongBuffer pImage = stack.callocLong(1);
            PointerBuffer pAlloc = stack.callocPointer(1);
            int res = Vma.vmaCreateImage(vma, imgInfo, allocInfo, pImage, pAlloc, null);
            if (res != VK10.VK_SUCCESS || pImage.get(0) == 0L || pAlloc.get(0) == 0L) {
                TileLocalOitCaps.tripRuntimeFallback(
                        "vmaCreateImage failed for transient OIT accumulate (" + res + ")");
                return false;
            }
            long newImage = pImage.get(0);
            long newAlloc = pAlloc.get(0);

            VkImageViewCreateInfo viewInfo = VkImageViewCreateInfo.calloc(stack)
                    .sType$Default()
                    .image(newImage)
                    .viewType(VK10.VK_IMAGE_VIEW_TYPE_2D)
                    .format(VK10.VK_FORMAT_R16G16B16A16_SFLOAT);
            viewInfo.components().set(
                    VK10.VK_COMPONENT_SWIZZLE_IDENTITY,
                    VK10.VK_COMPONENT_SWIZZLE_IDENTITY,
                    VK10.VK_COMPONENT_SWIZZLE_IDENTITY,
                    VK10.VK_COMPONENT_SWIZZLE_IDENTITY);
            viewInfo.subresourceRange()
                    .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .baseMipLevel(0)
                    .levelCount(1)
                    .baseArrayLayer(0)
                    .layerCount(1);

            LongBuffer pView = stack.callocLong(1);
            res = VK10.vkCreateImageView(vkDevice, viewInfo, null, pView);
            if (res != VK10.VK_SUCCESS || pView.get(0) == 0L) {
                Vma.vmaDestroyImage(vma, newImage, newAlloc);
                TileLocalOitCaps.tripRuntimeFallback(
                        "vkCreateImageView failed for transient OIT accumulate (" + res + ")");
                return false;
            }

            this.transientImage = newImage;
            this.transientAllocation = newAlloc;
            this.transientImageView = pView.get(0);
            this.transientWidth = width;
            this.transientHeight = height;
            return true;
        } catch (Throwable t) {
            TileLocalOitCaps.tripRuntimeFallback("exception creating transient OIT image: " + t.getMessage());
            return false;
        }
    }

    private long acquireDescriptorSet(
            VkDevice vkDevice,
            VulkanCommandEncoder encoder,
            long accumView,
            VulkanGpuTextureView coeff0ViewObj,
            VulkanGpuTextureView coeff1ViewObj,
            VulkanGpuSampler samplerObj) {
        long coeff0Handle = coeff0ViewObj.vkImageView();
        long coeff1Handle = coeff1ViewObj.vkImageView();
        long samplerHandle = samplerObj.vkSampler();
        if (coeff0Handle == 0L || coeff1Handle == 0L || samplerHandle == 0L) {
            return 0L;
        }

        // Fast zero-allocation lookup verified by exact live Java object identity (immune to
        // CrossFrameResourcePool freed-handle reuse because VulkanGpuTextureView.vkImageView and
        // VulkanGpuSampler.vkSampler are immutable for the object's lifetime and !isClosed() was checked).
        for (int i = 0; i < this.cacheCount; i++) {
            if (this.cacheAccumView[i] == accumView
                    && this.cacheCoeff0Handle[i] == coeff0Handle
                    && this.cacheCoeff1Handle[i] == coeff1Handle
                    && this.cacheSamplerHandle[i] == samplerHandle
                    && this.cacheCoeff0Ref[i].get() == coeff0ViewObj
                    && this.cacheCoeff1Ref[i].get() == coeff1ViewObj
                    && this.cacheSamplerRef[i].get() == samplerObj) {
                return this.cacheDescriptorSet[i];
            }
        }

        // Compact away entries whose backing Java view/sampler has been closed or GC'd (their
        // Vulkan descriptor sets stay untouched in the pool until the pool rotates after GPU idle).
        compactDeadCacheEntries();

        if (this.descriptorPool == 0L
                || this.allocatedSetsInPool >= MAX_DESCRIPTOR_SETS_PER_POOL
                || this.cacheCount >= MAX_CACHED_SETS) {
            retireDescriptorPoolAsync(vkDevice, encoder);
            if (!createDescriptorPool(vkDevice)) {
                return 0L;
            }
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorSetAllocateInfo allocInfo = VkDescriptorSetAllocateInfo.calloc(stack)
                    .sType$Default()
                    .descriptorPool(this.descriptorPool)
                    .pSetLayouts(stack.longs(this.descriptorSetLayout));
            LongBuffer pSet = stack.callocLong(1);
            int res = VK10.vkAllocateDescriptorSets(vkDevice, allocInfo, pSet);
            if (res != VK10.VK_SUCCESS || pSet.get(0) == 0L) {
                TileLocalOitCaps.tripRuntimeFallback("vkAllocateDescriptorSets failed (" + res + ")");
                return 0L;
            }
            long set = pSet.get(0);
            this.allocatedSetsInPool++;

            VkDescriptorImageInfo.Buffer accumInfo = VkDescriptorImageInfo.calloc(1, stack);
            accumInfo.get(0)
                    .sampler(0L)
                    .imageView(accumView)
                    .imageLayout(TileLocalOitMapping.LAYOUT_RENDERING_LOCAL_READ);

            VkDescriptorImageInfo.Buffer coeff0Info = VkDescriptorImageInfo.calloc(1, stack);
            coeff0Info.get(0)
                    .sampler(samplerHandle)
                    .imageView(coeff0Handle)
                    .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);

            VkDescriptorImageInfo.Buffer coeff1Info = VkDescriptorImageInfo.calloc(1, stack);
            coeff1Info.get(0)
                    .sampler(samplerHandle)
                    .imageView(coeff1Handle)
                    .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);

            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(3, stack);
            writes.get(0)
                    .sType$Default()
                    .dstSet(set)
                    .dstBinding(0)
                    .dstArrayElement(0)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT)
                    .descriptorCount(1)
                    .pImageInfo(accumInfo);
            writes.get(1)
                    .sType$Default()
                    .dstSet(set)
                    .dstBinding(1)
                    .dstArrayElement(0)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1)
                    .pImageInfo(coeff0Info);
            writes.get(2)
                    .sType$Default()
                    .dstSet(set)
                    .dstBinding(2)
                    .dstArrayElement(0)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1)
                    .pImageInfo(coeff1Info);

            VK10.vkUpdateDescriptorSets(vkDevice, writes, null);

            int slot = this.cacheCount++;
            this.cacheAccumView[slot] = accumView;
            this.cacheCoeff0Handle[slot] = coeff0Handle;
            this.cacheCoeff1Handle[slot] = coeff1Handle;
            this.cacheSamplerHandle[slot] = samplerHandle;
            this.cacheCoeff0Ref[slot] = new WeakReference<>(coeff0ViewObj);
            this.cacheCoeff1Ref[slot] = new WeakReference<>(coeff1ViewObj);
            this.cacheSamplerRef[slot] = new WeakReference<>(samplerObj);
            this.cacheDescriptorSet[slot] = set;
            return set;
        } catch (Throwable t) {
            TileLocalOitCaps.tripRuntimeFallback("exception updating descriptor set: " + t.getMessage());
            return 0L;
        }
    }

    private void compactDeadCacheEntries() {
        int write = 0;
        for (int read = 0; read < this.cacheCount; read++) {
            VulkanGpuTextureView c0 = this.cacheCoeff0Ref[read] != null ? this.cacheCoeff0Ref[read].get() : null;
            VulkanGpuTextureView c1 = this.cacheCoeff1Ref[read] != null ? this.cacheCoeff1Ref[read].get() : null;
            VulkanGpuSampler smp = this.cacheSamplerRef[read] != null ? this.cacheSamplerRef[read].get() : null;
            if (c0 != null && !c0.isClosed()
                    && c1 != null && !c1.isClosed()
                    && smp != null && !smp.isClosed()) {
                if (write != read) {
                    this.cacheAccumView[write] = this.cacheAccumView[read];
                    this.cacheCoeff0Handle[write] = this.cacheCoeff0Handle[read];
                    this.cacheCoeff1Handle[write] = this.cacheCoeff1Handle[read];
                    this.cacheSamplerHandle[write] = this.cacheSamplerHandle[read];
                    this.cacheCoeff0Ref[write] = this.cacheCoeff0Ref[read];
                    this.cacheCoeff1Ref[write] = this.cacheCoeff1Ref[read];
                    this.cacheSamplerRef[write] = this.cacheSamplerRef[read];
                    this.cacheDescriptorSet[write] = this.cacheDescriptorSet[read];
                }
                write++;
            }
        }
        for (int i = write; i < this.cacheCount; i++) {
            this.cacheCoeff0Ref[i] = null;
            this.cacheCoeff1Ref[i] = null;
            this.cacheSamplerRef[i] = null;
            this.cacheDescriptorSet[i] = 0L;
        }
        this.cacheCount = write;
    }

    private void clearDescriptorCache() {
        Arrays.fill(this.cacheCoeff0Ref, 0, this.cacheCount, null);
        Arrays.fill(this.cacheCoeff1Ref, 0, this.cacheCount, null);
        Arrays.fill(this.cacheSamplerRef, 0, this.cacheCount, null);
        Arrays.fill(this.cacheDescriptorSet, 0, this.cacheCount, 0L);
        this.cacheCount = 0;
    }

    private boolean createDescriptorPool(VkDevice vkDevice) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(2, stack);
            poolSizes.get(0)
                    .type(VK10.VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT)
                    .descriptorCount(MAX_DESCRIPTOR_SETS_PER_POOL);
            poolSizes.get(1)
                    .type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(MAX_DESCRIPTOR_SETS_PER_POOL * 2);

            VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack)
                    .sType$Default()
                    .flags(0)
                    .maxSets(MAX_DESCRIPTOR_SETS_PER_POOL)
                    .pPoolSizes(poolSizes);

            LongBuffer pPool = stack.callocLong(1);
            int res = VK10.vkCreateDescriptorPool(vkDevice, poolInfo, null, pPool);
            if (res != VK10.VK_SUCCESS || pPool.get(0) == 0L) {
                TileLocalOitCaps.tripRuntimeFallback("vkCreateDescriptorPool failed (" + res + ")");
                return false;
            }
            this.descriptorPool = pPool.get(0);
            this.allocatedSetsInPool = 0;
            clearDescriptorCache();
            return true;
        }
    }

    private void retireTransientImageAsync(VkDevice vkDevice, VulkanCommandEncoder encoder) {
        long oldView = this.transientImageView;
        long oldImage = this.transientImage;
        long oldAlloc = this.transientAllocation;
        this.transientImageView = 0L;
        this.transientImage = 0L;
        this.transientAllocation = 0L;
        this.transientWidth = 0;
        this.transientHeight = 0;

        if (oldView == 0L && oldImage == 0L) {
            return;
        }
        long vma = this.device.vma();
        encoder.queueForDestroy(() -> {
            if (oldView != 0L) {
                VK10.vkDestroyImageView(vkDevice, oldView, null);
            }
            if (oldImage != 0L && oldAlloc != 0L && vma != 0L) {
                Vma.vmaDestroyImage(vma, oldImage, oldAlloc);
            }
        });
    }

    private void retireDescriptorPoolAsync(VkDevice vkDevice, VulkanCommandEncoder encoder) {
        long oldPool = this.descriptorPool;
        this.descriptorPool = 0L;
        this.allocatedSetsInPool = 0;
        clearDescriptorCache();
        if (oldPool != 0L) {
            encoder.queueForDestroy(() -> VK10.vkDestroyDescriptorPool(vkDevice, oldPool, null));
        }
    }

    /**
     * Destroys all owned Vulkan &amp; VMA handles synchronously during {@code VulkanDevice.close()}
     * after {@code commandEncoder.destroy()} has waited for GPU idle and before
     * {@code vmaDestroyAllocator} / {@code vkDestroyDevice}.
     */
    public void destroy() {
        if (this.destroyed) {
            return;
        }
        this.destroyed = true;
        clearDescriptorCache();

        if (this.device == null) {
            return;
        }
        VkDevice vkDevice = this.device.vkDevice();
        long vma = this.device.vma();
        if (vkDevice == null) {
            return;
        }

        if (this.transientImageView != 0L) {
            VK10.vkDestroyImageView(vkDevice, this.transientImageView, null);
            this.transientImageView = 0L;
        }
        if (this.transientImage != 0L && this.transientAllocation != 0L && vma != 0L) {
            Vma.vmaDestroyImage(vma, this.transientImage, this.transientAllocation);
            this.transientImage = 0L;
            this.transientAllocation = 0L;
        }
        if (this.descriptorPool != 0L) {
            VK10.vkDestroyDescriptorPool(vkDevice, this.descriptorPool, null);
            this.descriptorPool = 0L;
        }
        if (this.compositePipeline != 0L) {
            VK10.vkDestroyPipeline(vkDevice, this.compositePipeline, null);
            this.compositePipeline = 0L;
        }
        if (this.pipelineLayout != 0L) {
            VK10.vkDestroyPipelineLayout(vkDevice, this.pipelineLayout, null);
            this.pipelineLayout = 0L;
        }
        if (this.descriptorSetLayout != 0L) {
            VK10.vkDestroyDescriptorSetLayout(vkDevice, this.descriptorSetLayout, null);
            this.descriptorSetLayout = 0L;
        }
    }
}
