package org.aurora.borealium.renderopt;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.resource.RenderTargetDescriptor;
import com.mojang.blaze3d.resource.ResourceDescriptor;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import net.minecraft.client.renderer.RenderPipelines;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.compat.BorealiumMixinPlugin;
import org.aurora.borealium.shader2.Shader2Caps;
import org.joml.Vector4f;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link OitDepthBoundsFormatOpt}: verifies {@code depth_bounds} stays
 * {@link GpuFormat#RGBA32_FLOAT}, {@code depth_bounds_culled} shrinks to
 * {@link GpuFormat#RG32_FLOAT} ({@code VK_FORMAT_R32G32_SFLOAT = 103}) when enabled and
 * supported, falls back cleanly when gated off or unsupported, and keeps all five targeting
 * pipelines format-consistent in both modes.
 */
class OitDepthBoundsFormatOptTest {

    private static final int FULL_RG32F_FEATURES =
            VK10.VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT
                    | VK10.VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BLEND_BIT
                    | VK10.VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT;

    private BorealiumConfigView savedConfig;
    private String savedSysprop;

    @BeforeEach
    void setUp() {
        this.savedConfig = BorealiumServices.config();
        this.savedSysprop = System.getProperty(OitDepthBoundsFormatOpt.SYSPROP_KEY);
        System.clearProperty(OitDepthBoundsFormatOpt.SYSPROP_KEY);
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        Shader2Caps.resetForTesting();
        OitDepthBoundsFormatOpt.resetForTesting();
    }

    @AfterEach
    void tearDown() {
        if (this.savedSysprop == null) {
            System.clearProperty(OitDepthBoundsFormatOpt.SYSPROP_KEY);
        } else {
            System.setProperty(OitDepthBoundsFormatOpt.SYSPROP_KEY, this.savedSysprop);
        }
        BorealiumServices.setConfig(this.savedConfig);
        Shader2Caps.resetForTesting();
        OitDepthBoundsFormatOpt.resetForTesting();
    }

    @Test
    void vulkanFormatMappingMatchesVkFormatR32G32Sfloat103() {
        assertEquals(103, OitDepthBoundsFormatOpt.VK_FORMAT_R32G32_SFLOAT);
        assertEquals(103, VK10.VK_FORMAT_R32G32_SFLOAT);
        assertEquals(103, VulkanConst.toVk(GpuFormat.RG32_FLOAT));
        assertEquals(109, VulkanConst.toVk(GpuFormat.RGBA32_FLOAT));
    }

    @Test
    void formatFeatureCheckRequiresColorAttachmentBlendAndSampledImage() {
        assertTrue(OitDepthBoundsFormatOpt.hasRequiredFormatFeatures(FULL_RG32F_FEATURES));
        assertTrue(OitDepthBoundsFormatOpt.hasRequiredFormatFeatures(
                FULL_RG32F_FEATURES
                        | VK11.VK_FORMAT_FEATURE_TRANSFER_SRC_BIT
                        | VK11.VK_FORMAT_FEATURE_TRANSFER_DST_BIT));

        // Missing COLOR_ATTACHMENT_BLEND_BIT (required by BlendFunction.MAX on OIT clouds)
        assertFalse(OitDepthBoundsFormatOpt.hasRequiredFormatFeatures(
                VK10.VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT
                        | VK10.VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT));

        // Missing COLOR_ATTACHMENT_BIT
        assertFalse(OitDepthBoundsFormatOpt.hasRequiredFormatFeatures(
                VK10.VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BLEND_BIT
                        | VK10.VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT));

        // Missing SAMPLED_IMAGE_BIT
        assertFalse(OitDepthBoundsFormatOpt.hasRequiredFormatFeatures(
                VK10.VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT
                        | VK10.VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BLEND_BIT));

        assertFalse(OitDepthBoundsFormatOpt.hasRequiredFormatFeatures(0));
    }

    @Test
    void depthBoundsAlwaysStaysRgba32FloatWhileDepthBoundsCulledSwitchesToRg32Float() {
        OitDepthBoundsFormatOpt.recordFormatFeaturesForTesting(FULL_RG32F_FEATURES);
        assertTrue(OitDepthBoundsFormatOpt.shouldUseRg32f());

        Vector4f depthBoundsClear = new Vector4f(-Float.MAX_VALUE, 0.0f, 0.0f, 0.0f);
        RenderTargetDescriptor depthBoundsDesc = new RenderTargetDescriptor(
                3456,
                2234,
                new RenderTargetDescriptor.TextureProperties(depthBoundsClear, GpuFormat.RGBA32_FLOAT),
                null);
        RenderTargetDescriptor depthBoundsCulledDesc = new RenderTargetDescriptor(
                3456,
                2234,
                new RenderTargetDescriptor.TextureProperties(null, GpuFormat.RGBA32_FLOAT),
                null);

        // depth_bounds MUST remain untouched RGBA32_FLOAT (all 4 channels .r/.g/.b/.a are used)
        ResourceDescriptor<RenderTarget> resolvedDepthBounds =
                OitDepthBoundsFormatOpt.maybeRewriteInternalTargetDescriptor(
                        OitDepthBoundsFormatOpt.DEPTH_BOUNDS_RESOURCE_NAME, depthBoundsDesc);
        assertSame(depthBoundsDesc, resolvedDepthBounds);
        assertEquals(GpuFormat.RGBA32_FLOAT, ((RenderTargetDescriptor) resolvedDepthBounds).color().format());

        // depth_bounds_culled MUST switch to RG32_FLOAT preserving dimensions, null clearColor, and null depth
        ResourceDescriptor<RenderTarget> resolvedCulled =
                OitDepthBoundsFormatOpt.maybeRewriteInternalTargetDescriptor(
                        OitDepthBoundsFormatOpt.DEPTH_BOUNDS_CULLED_RESOURCE_NAME, depthBoundsCulledDesc);
        assertInstanceOf(RenderTargetDescriptor.class, resolvedCulled);
        RenderTargetDescriptor culledRtd = (RenderTargetDescriptor) resolvedCulled;
        assertEquals(3456, culledRtd.width());
        assertEquals(2234, culledRtd.height());
        assertNotNull(culledRtd.color());
        assertNull(culledRtd.color().clearColor());
        assertEquals(GpuFormat.RG32_FLOAT, culledRtd.color().format());
        assertNull(culledRtd.depth());
        assertTrue(OitDepthBoundsFormatOpt.isActiveFrameRg32f());

        // FrameGraph physical resource pool must never alias RG32_FLOAT and RGBA32_FLOAT targets
        assertFalse(culledRtd.canUsePhysicalResource(depthBoundsCulledDesc));
        assertFalse(depthBoundsCulledDesc.canUsePhysicalResource(culledRtd));
    }

    @Test
    void cleanFallbackToRgba32FloatWhenUnsupportedOrDisabled() {
        RenderTargetDescriptor culledDesc = new RenderTargetDescriptor(
                1920,
                1080,
                new RenderTargetDescriptor.TextureProperties(null, GpuFormat.RGBA32_FLOAT),
                null);

        // 1. Before any Vulkan device is probed (e.g. OpenGL backend)
        assertFalse(OitDepthBoundsFormatOpt.shouldUseRg32f());
        assertSame(
                culledDesc,
                OitDepthBoundsFormatOpt.maybeRewriteInternalTargetDescriptor("depth_bounds_culled", culledDesc));
        assertFalse(OitDepthBoundsFormatOpt.isActiveFrameRg32f());

        // 2. Device supports COLOR_ATTACHMENT + SAMPLED_IMAGE but lacks COLOR_ATTACHMENT_BLEND_BIT
        OitDepthBoundsFormatOpt.recordFormatFeaturesForTesting(
                VK10.VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT | VK10.VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT);
        assertFalse(OitDepthBoundsFormatOpt.isDeviceSupported());
        assertFalse(OitDepthBoundsFormatOpt.shouldUseRg32f());
        assertSame(
                culledDesc,
                OitDepthBoundsFormatOpt.maybeRewriteInternalTargetDescriptor("depth_bounds_culled", culledDesc));

        // 3. Full device support, but kill-switch sysprop set to false
        OitDepthBoundsFormatOpt.recordFormatFeaturesForTesting(FULL_RG32F_FEATURES);
        System.setProperty(OitDepthBoundsFormatOpt.SYSPROP_KEY, "false");
        assertFalse(OitDepthBoundsFormatOpt.isSyspropEnabled());
        assertFalse(OitDepthBoundsFormatOpt.shouldUseRg32f());
        assertSame(
                culledDesc,
                OitDepthBoundsFormatOpt.maybeRewriteInternalTargetDescriptor("depth_bounds_culled", culledDesc));
        System.clearProperty(OitDepthBoundsFormatOpt.SYSPROP_KEY);
        assertTrue(OitDepthBoundsFormatOpt.shouldUseRg32f());

        // 4. Borealium master disabled
        BorealiumServices.setConfig(configWith(false, true));
        assertFalse(OitDepthBoundsFormatOpt.shouldUseRg32f());
        assertSame(
                culledDesc,
                OitDepthBoundsFormatOpt.maybeRewriteInternalTargetDescriptor("depth_bounds_culled", culledDesc));
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);

        // 5. Phase 2 shader / OIT optimization disabled via config or Shader2Caps
        BorealiumServices.setConfig(configWith(true, false));
        assertFalse(OitDepthBoundsFormatOpt.shouldUseRg32f());
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        Shader2Caps.setOitOptForTesting(false);
        assertFalse(OitDepthBoundsFormatOpt.shouldUseRg32f());
        Shader2Caps.setOitOptForTesting(null);

        // 6. Iris active gate via pure evaluator
        assertFalse(OitDepthBoundsFormatOpt.evaluateEnabled(true, true, true, true, true));
        assertTrue(OitDepthBoundsFormatOpt.evaluateEnabled(true, true, false, true, true));

        // 7. Device close resets support cleanly
        OitDepthBoundsFormatOpt.onDeviceClosed();
        assertFalse(OitDepthBoundsFormatOpt.isDeviceProbed());
        assertFalse(OitDepthBoundsFormatOpt.isDeviceSupported());
        assertFalse(OitDepthBoundsFormatOpt.shouldUseRg32f());
    }

    @Test
    void allFiveDepthBoundsCulledPipelinesStayConsistentInBothRg32fAndFallbackModes() {
        List<RenderPipeline> targetingPipelines = List.of(
                RenderPipelines.BLIT_DEPTH_BOUNDS,
                RenderPipelines.OIT_DEPTH_BOUNDS_CULL,
                RenderPipelines.BLIT_DEPTH_DURING_DEPTH_BOUNDS,
                RenderPipelines.OIT_CLOUDS.depthBoundsPipeline(),
                RenderPipelines.OIT_FLAT_CLOUDS.depthBoundsPipeline());

        // Mode A: Fallback (RGBA32_FLOAT) -> original pipelines returned verbatim
        for (RenderPipeline base : targetingPipelines) {
            assertEquals(1, base.getColorTargetStates().size(), "Expected single color target for " + base.getLocation());
            assertEquals(GpuFormat.RGBA32_FLOAT, base.getColorTargetStates().get(0).format());
            assertSame(base, OitDepthBoundsFormatOpt.selectPipelineForDepthBoundsCulled(base, false));
        }

        // Mode B: RG32_FLOAT enabled -> cached RG32_FLOAT variants match target format and preserve state
        for (RenderPipeline base : targetingPipelines) {
            RenderPipeline variant = OitDepthBoundsFormatOpt.selectPipelineForDepthBoundsCulled(base, true);
            assertNotNull(variant);
            assertNotSame(base, variant);
            // Stable object identity for RenderPearl's Reference2ReferenceOpenHashMap PipelineCache
            assertSame(variant, OitDepthBoundsFormatOpt.selectPipelineForDepthBoundsCulled(base, true));

            assertEquals(1, variant.getColorTargetStates().size());
            ColorTargetState baseTarget = base.getColorTargetStates().get(0);
            ColorTargetState variantTarget = variant.getColorTargetStates().get(0);

            assertEquals(GpuFormat.RG32_FLOAT, variantTarget.format());
            assertEquals(baseTarget.blendFunction(), variantTarget.blendFunction());

            if (base == RenderPipelines.BLIT_DEPTH_DURING_DEPTH_BOUNDS) {
                assertEquals(ColorTargetState.WRITE_NONE, baseTarget.writeMask());
                assertEquals(ColorTargetState.WRITE_NONE, variantTarget.writeMask());
                assertEquals(0, VulkanConst.toVk(variantTarget));
            } else {
                int expectedMask = ColorTargetState.WRITE_RED | ColorTargetState.WRITE_GREEN;
                assertEquals(expectedMask, variantTarget.writeMask());
                assertEquals(
                        VK10.VK_COLOR_COMPONENT_R_BIT | VK10.VK_COLOR_COMPONENT_G_BIT,
                        VulkanConst.toVk(variantTarget));
            }

            if (base == RenderPipelines.OIT_CLOUDS.depthBoundsPipeline()
                    || base == RenderPipelines.OIT_FLAT_CLOUDS.depthBoundsPipeline()) {
                assertEquals(Optional.of(BlendFunction.MAX), variantTarget.blendFunction());
            } else {
                assertEquals(Optional.empty(), variantTarget.blendFunction());
            }

            // All non-format pipeline state must be preserved verbatim
            assertEquals(base.getLocation().getNamespace(), variant.getLocation().getNamespace());
            assertEquals(base.getLocation().getPath() + "_rg32f", variant.getLocation().getPath());
            assertEquals(base.getShaders(), variant.getShaders());
            assertEquals(base.getShaderDefines(), variant.getShaderDefines());
            assertEquals(base.getBindGroupLayouts(), variant.getBindGroupLayouts());
            assertEquals(base.getDepthStencilState(), variant.getDepthStencilState());
            assertEquals(base.getPolygonMode(), variant.getPolygonMode());
            assertEquals(base.isCull(), variant.isCull());
            assertEquals(base.getVertexFormatBindings(), variant.getVertexFormatBindings());
            assertEquals(base.getPrimitiveTopology(), variant.getPrimitiveTopology());
            assertEquals(base.pushConstantSize(), variant.pushConstantSize());
            assertEquals(base.getSortKey(), variant.getSortKey());
        }

        // Non-RGBA32_FLOAT cloud stages (transmittance / accumulate) must never be rewritten
        for (RenderPipeline otherStage : List.of(
                RenderPipelines.OIT_CLOUDS.transmittancePipeline(),
                RenderPipelines.OIT_CLOUDS.accumulatePipeline(),
                RenderPipelines.OIT_FLAT_CLOUDS.transmittancePipeline(),
                RenderPipelines.OIT_FLAT_CLOUDS.accumulatePipeline(),
                RenderPipelines.OIT_COMPOSITE)) {
            assertSame(
                    otherStage,
                    OitDepthBoundsFormatOpt.selectPipelineForDepthBoundsCulled(otherStage, true),
                    "Non-RGBA32_FLOAT OIT pipeline must remain untouched: " + otherStage.getLocation());
        }
    }

    @Test
    void midFrameToggleMaintainsFormatConsistencyViaLiveTextureFormatAndFrameSnapshot() {
        OitDepthBoundsFormatOpt.recordFormatFeaturesForTesting(FULL_RG32F_FEATURES);

        RenderTargetDescriptor culledDesc = new RenderTargetDescriptor(
                1280,
                720,
                new RenderTargetDescriptor.TextureProperties(null, GpuFormat.RGBA32_FLOAT),
                null);
        RenderTargetDescriptor rewritten = (RenderTargetDescriptor)
                OitDepthBoundsFormatOpt.maybeRewriteInternalTargetDescriptor("depth_bounds_culled", culledDesc);
        assertEquals(GpuFormat.RG32_FLOAT, rewritten.color().format());

        // Simulate /borealium toggle turning Borealium OFF mid-frame before executeDepthBoundsCull/clouds run
        BorealiumServices.setConfig(configWith(false, true));
        assertFalse(OitDepthBoundsFormatOpt.shouldUseRg32f());

        // Frame snapshot AND live texture inspection must still report RG32_FLOAT for this frame's target
        assertTrue(OitDepthBoundsFormatOpt.isActiveFrameRg32f());
        GpuTextureView rg32fView = stubTextureView(GpuFormat.RG32_FLOAT);
        GpuTextureView rgba32fView = stubTextureView(GpuFormat.RGBA32_FLOAT);
        assertTrue(OitDepthBoundsFormatOpt.isTargetViewRg32f(rg32fView));
        assertFalse(OitDepthBoundsFormatOpt.isTargetViewRg32f(rgba32fView));

        RenderPipeline blitVariant = OitDepthBoundsFormatOpt.selectPipelineForDepthBoundsCulled(
                RenderPipelines.BLIT_DEPTH_BOUNDS,
                OitDepthBoundsFormatOpt.isTargetViewRg32f(rg32fView));
        assertEquals(GpuFormat.RG32_FLOAT, blitVariant.getColorTargetStates().get(0).format());

        // On the next frame, LevelRenderer.render() allocates RGBA32_FLOAT and clears activeFrameUsesRg32f
        RenderTargetDescriptor nextFrame = (RenderTargetDescriptor)
                OitDepthBoundsFormatOpt.maybeRewriteInternalTargetDescriptor("depth_bounds_culled", culledDesc);
        assertEquals(GpuFormat.RGBA32_FLOAT, nextFrame.color().format());
        assertFalse(OitDepthBoundsFormatOpt.isActiveFrameRg32f());
        RenderPipeline nextBlit = OitDepthBoundsFormatOpt.selectPipelineForDepthBoundsCulled(
                RenderPipelines.BLIT_DEPTH_BOUNDS,
                OitDepthBoundsFormatOpt.isTargetViewRg32f(rgba32fView));
        assertSame(RenderPipelines.BLIT_DEPTH_BOUNDS, nextBlit);
    }

    @Test
    void newDepthBoundsFormatMixinsApplyInVanillaStandaloneAndPolydiumStacks() {
        List<String> newMixins = List.of(
                "org.aurora.borealium.mixin.renderopt.CloudRendererDepthBoundsFormatMixin",
                "org.aurora.borealium.mixin.renderopt.LevelRendererDepthBoundsFormatMixin",
                "org.aurora.borealium.mixin.renderopt.OitRenderPassParamsAccessor",
                "org.aurora.borealium.mixin.renderopt.VulkanDeviceDepthBoundsFormatMixin");
        Set<String> sodiumOnly = Set.of("sodium");
        Set<String> polydiumAndSodium = Set.of("polydium", "sodium");

        for (String mixin : newMixins) {
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, id -> false),
                    "Must apply in Vanilla: " + mixin);
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, sodiumOnly::contains),
                    "Must apply in Standalone Sodium: " + mixin);
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, polydiumAndSodium::contains),
                    "Must apply in Polydium + Sodium: " + mixin);
        }
    }

    private static BorealiumConfigView configWith(boolean enabled, boolean phase2ShaderOpt) {
        return new BorealiumConfigView() {
            @Override public boolean enabled() { return enabled; }
            @Override public boolean tbdrShaderOpt() { return true; }
            @Override public boolean fastNearestSampling() { return true; }
            @Override public boolean fp16ShaderMath() { return true; }
            @Override public boolean earlyFragmentTests() { return true; }
            @Override public boolean neonQuadOptimizer() { return true; }
            @Override public boolean greedyQuadMerging() { return true; }
            @Override public boolean umaZeroCopyStaging() { return true; }
            @Override public int stagingRingMiB() { return 64; }
            @Override public boolean frontToBackSorting() { return true; }
            @Override public boolean tightAabbCulling() { return true; }
            @Override public boolean vulkanHiZCulling() { return true; }
            @Override public boolean indirectBatchConsolidation() { return true; }
            @Override public boolean pCoreThreadPinning() { return true; }
            @Override public int chunkBuilderThreadsOverride() { return 0; }
            @Override public boolean entityParticleOpt() { return true; }
            @Override public boolean f3TelemetryOverlay() { return false; }
            @Override public boolean phase2VulkanOpt() { return true; }
            @Override public boolean phase2UmaOpt() { return true; }
            @Override public boolean phase2SchedOpt() { return true; }
            @Override public boolean phase2SoftwareHiZ() { return true; }
            @Override public boolean phase2ShaderOpt() { return phase2ShaderOpt; }
        };
    }

    private static GpuTextureView stubTextureView(GpuFormat format) {
        GpuTexture texture = new GpuTexture() {
            @Override public int getWidth(int mipLevel) { return 1280; }
            @Override public int getHeight(int mipLevel) { return 720; }
            @Override public int getDepthOrLayers() { return 1; }
            @Override public int getMipLevels() { return 1; }
            @Override public GpuFormat getFormat() { return format; }
            @Override public int usage() { return USAGE_RENDER_ATTACHMENT | USAGE_TEXTURE_BINDING; }
            @Override public String getLabel() { return "depth_bounds_culled"; }
            @Override public boolean isClosed() { return false; }
            @Override public void close() {}
        };
        return new GpuTextureView() {
            @Override public boolean isClosed() { return false; }
            @Override public GpuTexture texture() { return texture; }
            @Override public int baseMipLevel() { return 0; }
            @Override public int mipLevels() { return 1; }
            @Override public int getWidth(int mipLevel) { return 1280; }
            @Override public int getHeight(int mipLevel) { return 720; }
            @Override public void close() {}
        };
    }
}
