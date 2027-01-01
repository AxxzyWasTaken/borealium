package org.aurora.borealium.renderopt;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.resource.RenderTargetDescriptor;
import com.mojang.blaze3d.resource.ResourceDescriptor;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PolygonMode;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.client.renderer.oit.OitRenderPassProvider;
import net.minecraft.resources.Identifier;
import org.aurora.borealium.mixin.renderopt.OitRenderPassParamsAccessor;
import org.aurora.borealium.shader2.Shader2Caps;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkFormatProperties;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shrinks MC 26.3's OIT {@code depth_bounds_culled} render target from {@link GpuFormat#RGBA32_FLOAT}
 * (16 B/px) to {@link GpuFormat#RG32_FLOAT} (8 B/px, {@code VK_FORMAT_R32G32_SFLOAT = 103}) while
 * keeping {@code depth_bounds} at {@link GpuFormat#RGBA32_FLOAT}.
 *
 * <p>Safety invariants:
 * <ul>
 *   <li>{@code depth_bounds} uses all four channels ({@code .r/.g/.b/.a}) and is never altered.</li>
 *   <li>{@code depth_bounds_culled} is only ever read via {@code oit_depth_sample.glsl} (which
 *       reads only {@code .r} and {@code .g}); all five pipelines rendering into it
 *       ({@code BLIT_DEPTH_BOUNDS}, {@code OIT_DEPTH_BOUNDS_CULL},
 *       {@code BLIT_DEPTH_DURING_DEPTH_BOUNDS}, {@code OIT_CLOUDS.depthBoundsPipeline()}, and
 *       {@code OIT_FLAT_CLOUDS.depthBoundsPipeline()}) switch in lockstep to cached
 *       {@link GpuFormat#RG32_FLOAT} variants derived from the actual bound attachment format.</li>
 *   <li>Requires runtime Vulkan {@code vkGetPhysicalDeviceFormatProperties} confirmation that
 *       {@code VK_FORMAT_R32G32_SFLOAT} supports optimal-tiling color attachment, color attachment
 *       blending (required for {@code BlendFunction.MAX} on OIT clouds), and sampled image reads.</li>
 *   <li>Works identically in Standalone and Polydium stacks and handles live toggles
 *       ({@code /borealium toggle}, {@code /borealium bench}) without mid-frame format mismatches
 *       because draw-time pipeline selection inspects the live bound target texture format.</li>
 * </ul>
 */
public final class OitDepthBoundsFormatOpt {
    private static final Logger LOGGER = LoggerFactory.getLogger("Borealium/OitDepthBoundsFormat");

    /** Kill-switch system property (defaults to {@code true}). */
    public static final String SYSPROP_KEY = "borealium.rg32fDepthBoundsCulled";

    /** FrameGraph internal resource name for the 4-channel pre-cull depth bounds target (kept RGBA32F). */
    public static final String DEPTH_BOUNDS_RESOURCE_NAME = "depth_bounds";

    /** FrameGraph internal resource name for the 2-channel culled depth bounds target (shrunk to RG32F). */
    public static final String DEPTH_BOUNDS_CULLED_RESOURCE_NAME = "depth_bounds_culled";

    /** {@code VK_FORMAT_R32G32_SFLOAT} enum constant (103). */
    public static final int VK_FORMAT_R32G32_SFLOAT = VK10.VK_FORMAT_R32G32_SFLOAT;

    /**
     * Required {@code VkFormatProperties.optimalTilingFeatures} bits for {@code depth_bounds_culled}:
     * color attachment output, blend support ({@code BlendFunction.MAX} for OIT clouds), and
     * sampled-image reads ({@code DepthBoundsSampler} in transmittance/accumulate passes).
     */
    public static final int REQUIRED_FORMAT_FEATURES =
            VK10.VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT
                    | VK10.VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BLEND_BIT
                    | VK10.VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT;

    private static final int WRITE_MASK_RG = ColorTargetState.WRITE_RED | ColorTargetState.WRITE_GREEN;

    private static volatile boolean deviceProbed;
    private static volatile boolean deviceSupported;
    private static volatile int probedOptimalTilingFeatures;
    private static volatile boolean activeFrameUsesRg32f;

    /**
     * Identity-keyed cache mapping each vanilla {@link GpuFormat#RGBA32_FLOAT} pipeline targeting
     * {@code depth_bounds_culled} to its derived {@link GpuFormat#RG32_FLOAT} variant so
     * RenderPearl's {@code PipelineCache} hits the same {@link RenderPipeline} reference every frame.
     */
    private static final ConcurrentHashMap<RenderPipeline, RenderPipeline> RG32F_PIPELINE_CACHE =
            new ConcurrentHashMap<>();

    private OitDepthBoundsFormatOpt() {}

    /**
     * Pure format-feature predicate checking that {@code optimalTilingFeatures} exposes all
     * required {@code VK_FORMAT_FEATURE_*} bits for {@code VK_FORMAT_R32G32_SFLOAT}.
     */
    public static boolean hasRequiredFormatFeatures(int optimalTilingFeatures) {
        return (optimalTilingFeatures & REQUIRED_FORMAT_FEATURES) == REQUIRED_FORMAT_FEATURES;
    }

    /**
     * Queries {@code vkGetPhysicalDeviceFormatProperties} for {@code VK_FORMAT_R32G32_SFLOAT} (103)
     * on the active Vulkan physical device and caches whether it satisfies
     * {@link #REQUIRED_FORMAT_FEATURES}.
     */
    public static boolean probePhysicalDevice(VkPhysicalDevice physicalDevice) {
        if (physicalDevice == null) {
            probedOptimalTilingFeatures = 0;
            deviceSupported = false;
            deviceProbed = true;
            return false;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkFormatProperties props = VkFormatProperties.calloc(stack);
            VK10.vkGetPhysicalDeviceFormatProperties(physicalDevice, VK_FORMAT_R32G32_SFLOAT, props);
            int optimalFeatures = props.optimalTilingFeatures();
            boolean supported = hasRequiredFormatFeatures(optimalFeatures);
            probedOptimalTilingFeatures = optimalFeatures;
            deviceSupported = supported;
            deviceProbed = true;
            LOGGER.info(
                    "Probed depthBoundsCulled RG32_FLOAT (VK_FORMAT_R32G32_SFLOAT={}): optimalTilingFeatures=0x{}, supported={}",
                    VK_FORMAT_R32G32_SFLOAT,
                    Integer.toHexString(optimalFeatures),
                    supported);
            return supported;
        } catch (Throwable t) {
            LOGGER.warn(
                    "Failed to query VK_FORMAT_R32G32_SFLOAT format properties; keeping RGBA32_FLOAT: {}",
                    t.getMessage());
            probedOptimalTilingFeatures = 0;
            deviceSupported = false;
            deviceProbed = true;
            return false;
        }
    }

    /**
     * Resets device probe state when {@code VulkanDevice.close()} executes.
     */
    public static void onDeviceClosed() {
        deviceProbed = false;
        deviceSupported = false;
        probedOptimalTilingFeatures = 0;
        activeFrameUsesRg32f = false;
    }

    public static boolean isDeviceProbed() {
        return deviceProbed;
    }

    public static boolean isDeviceSupported() {
        return deviceSupported;
    }

    public static int probedOptimalTilingFeatures() {
        return probedOptimalTilingFeatures;
    }

    /**
     * Returns {@code true} unless {@code -Dborealium.rg32fDepthBoundsCulled=false} is set.
     */
    public static boolean isSyspropEnabled() {
        return Boolean.parseBoolean(System.getProperty(SYSPROP_KEY, "true"));
    }

    /**
     * Pure gate combining all runtime enable conditions for unit testing and live evaluation.
     */
    public static boolean evaluateEnabled(
            boolean borealiumActive,
            boolean oitOptEnabled,
            boolean irisActive,
            boolean syspropEnabled,
            boolean vulkanDeviceSupported) {
        return borealiumActive
                && oitOptEnabled
                && !irisActive
                && syspropEnabled
                && vulkanDeviceSupported;
    }

    /**
     * Live master gate for shrinking {@code depth_bounds_culled} to {@link GpuFormat#RG32_FLOAT}.
     */
    public static boolean shouldUseRg32f() {
        return evaluateEnabled(
                RenderOptConfig.isEnabled(),
                Shader2Caps.isOitOptimizationEnabled(),
                RenderOptConfig.isIrisShaderActiveSafe(),
                isSyspropEnabled(),
                deviceSupported);
    }

    /**
     * Returns whether the current frame's {@code depth_bounds_culled} target was allocated as
     * {@link GpuFormat#RG32_FLOAT}.
     */
    public static boolean isActiveFrameRg32f() {
        return activeFrameUsesRg32f;
    }

    /**
     * Intercepts {@code FrameGraphBuilder.createInternal(name, descriptor)} in
     * {@code LevelRenderer.render()}. Only rewrites {@code "depth_bounds_culled"} when all runtime
     * gates pass; leaves {@code "depth_bounds"} and every other render target untouched.
     */
    @SuppressWarnings("unchecked")
    public static <T> ResourceDescriptor<T> maybeRewriteInternalTargetDescriptor(
            String resourceName,
            ResourceDescriptor<T> descriptor) {
        if (!DEPTH_BOUNDS_CULLED_RESOURCE_NAME.equals(resourceName)) {
            return descriptor;
        }
        if (!(descriptor instanceof RenderTargetDescriptor rtd)) {
            activeFrameUsesRg32f = false;
            return descriptor;
        }
        RenderTargetDescriptor.TextureProperties color = rtd.color();
        if (color == null) {
            activeFrameUsesRg32f = false;
            return descriptor;
        }
        if (color.format() == GpuFormat.RG32_FLOAT) {
            activeFrameUsesRg32f = true;
            return descriptor;
        }
        if (color.format() != GpuFormat.RGBA32_FLOAT || !shouldUseRg32f()) {
            activeFrameUsesRg32f = false;
            return descriptor;
        }
        RenderTargetDescriptor.TextureProperties rg32fColor =
                new RenderTargetDescriptor.TextureProperties(color.clearColor(), GpuFormat.RG32_FLOAT);
        RenderTargetDescriptor replacement =
                new RenderTargetDescriptor(rtd.width(), rtd.height(), rg32fColor, rtd.depth());
        activeFrameUsesRg32f = true;
        return (ResourceDescriptor<T>) replacement;
    }

    /**
     * Checks the actual color attachment format of a {@link RenderTarget}, falling back to
     * {@link #activeFrameUsesRg32f} only if the target or its texture is unavailable.
     */
    public static boolean isTargetRg32f(RenderTarget target) {
        if (target != null) {
            GpuTexture colorTexture = target.getColorTexture();
            if (colorTexture != null) {
                return colorTexture.getFormat() == GpuFormat.RG32_FLOAT;
            }
        }
        return activeFrameUsesRg32f;
    }

    /**
     * Checks the actual texture format of a {@link GpuTextureView}, falling back to
     * {@link #activeFrameUsesRg32f} only if the view or its underlying texture is unavailable.
     */
    public static boolean isTargetViewRg32f(GpuTextureView view) {
        if (view != null) {
            GpuTexture texture = view.texture();
            if (texture != null) {
                return texture.getFormat() == GpuFormat.RG32_FLOAT;
            }
        }
        return activeFrameUsesRg32f;
    }

    /**
     * Checks the actual {@code depthBoundsTargetView} format on {@link OitRenderPassProvider.Parameters}
     * via {@link OitRenderPassParamsAccessor} so cloud depth-bounds passes always match the bound
     * attachment format even across mid-frame toggles.
     */
    public static boolean isParametersDepthBoundsRg32f(OitRenderPassProvider.Parameters parameters) {
        if ((Object) parameters instanceof OitRenderPassParamsAccessor accessor) {
            return isTargetViewRg32f(accessor.borealium$depthBoundsTargetView());
        }
        return activeFrameUsesRg32f;
    }

    /**
     * Selects either the cached {@link GpuFormat#RG32_FLOAT} variant or the original
     * {@link GpuFormat#RGBA32_FLOAT} pipeline to match the bound {@code depth_bounds_culled} target.
     */
    public static RenderPipeline selectPipelineForDepthBoundsCulled(
            RenderPipeline original,
            boolean targetIsRg32f) {
        if (!targetIsRg32f || original == null) {
            return original;
        }
        return getRg32fVariant(original);
    }

    /**
     * Returns the cached {@link GpuFormat#RG32_FLOAT} variant of a single-color-target
     * {@link GpuFormat#RGBA32_FLOAT} pipeline, or {@code original} unchanged if the pipeline does
     * not have a single {@link GpuFormat#RGBA32_FLOAT} color target at slot 0.
     */
    public static RenderPipeline getRg32fVariant(RenderPipeline original) {
        if (original == null) {
            return null;
        }
        return RG32F_PIPELINE_CACHE.computeIfAbsent(original, OitDepthBoundsFormatOpt::toRg32fPipeline);
    }

    /**
     * Clones {@code base} into an identical {@link RenderPipeline} whose color attachment 0 uses
     * {@link GpuFormat#RG32_FLOAT} and masks its write mask to R|G (preserving {@code WRITE_NONE}
     * on depth-only blits like {@code BLIT_DEPTH_DURING_DEPTH_BOUNDS} and {@code BlendFunction.MAX}
     * on OIT cloud pipelines).
     */
    static RenderPipeline toRg32fPipeline(RenderPipeline base) {
        if (base == null) {
            return null;
        }
        List<ColorTargetState> origTargets = base.getColorTargetStates();
        if (origTargets == null || origTargets.size() != 1) {
            return base;
        }
        ColorTargetState slot0 = origTargets.get(0);
        if (slot0 == null || slot0.format() != GpuFormat.RGBA32_FLOAT) {
            return base;
        }

        int rgWriteMask = slot0.writeMask() & WRITE_MASK_RG;
        ColorTargetState[] newTargets = new ColorTargetState[] {
                new ColorTargetState(slot0.blendFunction(), GpuFormat.RG32_FLOAT, rgWriteMask)
        };
        VertexFormat[] vertexFormats = base.getVertexFormatBindings().toArray(new VertexFormat[0]);
        Identifier origLocation = base.getLocation();
        Identifier rg32fLocation = origLocation != null
                ? Identifier.fromNamespaceAndPath(origLocation.getNamespace(), origLocation.getPath() + "_rg32f")
                : null;

        return new Rg32fRenderPipeline(
                rg32fLocation,
                base.getShaders(),
                base.getShaderDefines(),
                base.getBindGroupLayouts(),
                newTargets,
                base.getDepthStencilState(),
                base.getPolygonMode(),
                base.isCull(),
                vertexFormats,
                base.getPrimitiveTopology(),
                base.pushConstantSize(),
                base.getSortKey());
    }

    // --- Test hooks ---

    public static void recordFormatFeaturesForTesting(int optimalTilingFeatures) {
        probedOptimalTilingFeatures = optimalTilingFeatures;
        deviceSupported = hasRequiredFormatFeatures(optimalTilingFeatures);
        deviceProbed = true;
    }

    public static void resetForTesting() {
        deviceProbed = false;
        deviceSupported = false;
        probedOptimalTilingFeatures = 0;
        activeFrameUsesRg32f = false;
        RG32F_PIPELINE_CACHE.clear();
    }

    /**
     * Subclass used solely to invoke {@link RenderPipeline}'s {@code protected} constructor so all
     * fields (including arbitrary {@link ShaderDefines} maps and sort keys) are preserved losslessly.
     */
    private static final class Rg32fRenderPipeline extends RenderPipeline {
        private Rg32fRenderPipeline(
                Identifier location,
                Map<ShaderType, Identifier> shaders,
                ShaderDefines shaderDefines,
                Collection<BindGroupLayout> bindGroupLayouts,
                ColorTargetState[] colorTargetStates,
                DepthStencilState depthStencilState,
                PolygonMode polygonMode,
                boolean cull,
                VertexFormat[] vertexFormatPerBuffer,
                PrimitiveTopology primitiveTopology,
                int pushConstantSize,
                int sortKey) {
            super(
                    location,
                    shaders,
                    shaderDefines,
                    bindGroupLayouts,
                    colorTargetStates,
                    depthStencilState,
                    polygonMode,
                    cull,
                    vertexFormatPerBuffer,
                    primitiveTopology,
                    pushConstantSize,
                    sortKey);
        }
    }
}
