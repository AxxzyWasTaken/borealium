package org.aurora.borealium.mixin.renderopt;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.framegraph.FrameGraphBuilder;
import com.mojang.blaze3d.framegraph.FramePass;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.resource.ResourceHandle;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.renderer.CloudRenderer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LevelTargetBundle;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.client.renderer.WorldBorderRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.oit.OitRenderPassProvider;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import net.minecraft.client.renderer.state.level.WorldBorderRenderState;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.util.ARGB;
import org.aurora.borealium.renderopt.CloudRendererOitAccess;
import org.aurora.borealium.renderopt.GameRendererPostEffectAccess;
import org.aurora.borealium.renderopt.OitCloudFastPath;
import org.aurora.borealium.renderopt.OitFramePlan;
import org.aurora.borealium.renderopt.PreparedFrameOitAccess;
import org.aurora.borealium.renderopt.RenderOptConfig;
import org.aurora.borealium.renderopt.SodiumChunkSectionOitAccess;
import org.aurora.borealium.renderopt.TileLocalOitCaps;
import org.aurora.borealium.renderopt.TileLocalOitPlanner;
import org.aurora.borealium.vk2.EphemeralMainDepth;
import org.aurora.borealium.vk2.PolydiumOcclusionDepthProbe;
import org.aurora.borealium.vk2.TileLocalOitPassRequest;
import org.aurora.borealium.vk2.VulkanCommandEncoderVk2Access;
import org.aurora.borealium.vk2.VulkanEncoderResolver;
import org.aurora.borealium.vk2.VulkanFastPathConfig;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;

/**
 * Win #1 mixin on {@link LevelRenderer} for MC 26.3 Wavelet OIT:
 * <ul>
 *   <li><b>1A (Empty-Producer &amp; Whole-OIT Elision):</b> Computes {@link OitFramePlan} in
 *       {@code addMainPass()}. When no translucent terrain, translucent features, or clouds need
 *       OIT, skips registering OIT {@link ResourceHandle}s on {@link FramePass#readsAndWrites}
 *       (eliding all 10 full-screen FrameGraph target clears) and skips {@code executeOit()}
 *       completely.</li>
 *   <li><b>1B (Terrain + Features RenderPass Merge):</b> When both Sodium translucent terrain and
 *       translucent features are active and no water mask separates their depth attachment, merges
 *       both into a single {@link RenderPass} per {@link OitStage}.</li>
 *   <li><b>1C (Cloud Fast Paths A &amp; B):</b>
 *       <ul>
 *         <li><b>Fast Path A ({@link CloudStatus#FANCY} clouds-only):</b> When neither translucent
 *             terrain nor translucent features exist and no active post-effect reads
 *             {@code mainDepth}, renders fancy clouds directly inside the already-open
 *             {@code mainPass} as 2 in-tile draws (depth pre-pass + {@code EQUAL} color pass) and
 *             skips all 10 OIT targets, {@code oitCloudDepth},
 *             {@code BLIT_DEPTH_DURING_DEPTH_BOUNDS}, all 3 OIT stages, and
 *             {@code OIT_COMPOSITE}.</li>
 *         <li><b>Fast Path B ({@link CloudStatus#FAST} alongside translucent terrain/features):</b>
 *             Since {@code OIT_FLAT_CLOUDS} has {@code writeDepth=false} on all 3 stages, elides
 *             {@code oitCloudDepth} and {@code BLIT_DEPTH_DURING_DEPTH_BOUNDS} and renders flat
 *             clouds directly against {@code mainDepth}.</li>
 *       </ul>
 *   </li>
 * </ul>
 */
@Mixin(value = LevelRenderer.class, remap = false)
public abstract class LevelRendererOitOptMixin {

    @Shadow
    @Final
    public static int OIT_TRANSMITTANCE_TARGET_COUNT;

    @Shadow
    @Final
    private GameRenderer gameRenderer;

    @Shadow
    @Final
    private TextureManager textureManager;

    @Shadow
    @Final
    private LevelRenderState levelRenderState;

    @Shadow
    @Final
    private OptionsRenderState optionsRenderState;

    @Shadow
    @Final
    private CloudRenderer cloudRenderer;

    @Shadow
    @Final
    private WorldBorderRenderer worldBorderRenderer;

    @Shadow
    @Final
    private WeatherEffectRenderer weatherEffectRenderer;

    @Shadow
    @Final
    private LevelTargetBundle targets;

    @Shadow
    private GpuSampler chunkLayerSampler;

    @Shadow
    private void executeDepthBoundsCull() {
        throw new AssertionError();
    }

    @Shadow
    private void executeOitWaterMask(
            FeatureRenderDispatcher.PreparedFrame preparedFrame,
            RenderTarget mainTarget) {
        throw new AssertionError();
    }

    // Above the instance fields on purpose, see MixinInitializerMergeTest.
    @Unique
    private static final Vector4f RENDEROPT_ZERO_CLEAR = new Vector4f(0.0f, 0.0f, 0.0f, 0.0f);

    @Unique
    private OitFramePlan renderopt$oitPlan = OitFramePlan.VANILLA;

    @Unique
    private boolean renderopt$anyPostEffectReadsMainDepth = true;

    @Unique
    private boolean renderopt$sodiumChunks = false;

    @Unique
    private final TileLocalOitPassRequest renderopt$tileLocalRequest = new TileLocalOitPassRequest();

    @Inject(method = "addMainPass", at = @At("HEAD"), require = 0)
    private void renderopt$computeOitPlan(
            FrameGraphBuilder frameGraphBuilder,
            FeatureRenderDispatcher.PreparedFrame preparedFrame,
            GpuBufferSlice fogBuffer,
            ChunkSectionsToRender chunks,
            boolean hasAlwaysOnTop,
            CallbackInfo ci) {
        boolean anyPostEffectReadsMainDepth = !(this.gameRenderer instanceof GameRendererPostEffectAccess postAccess)
                || postAccess.renderopt$anyPostEffectReadsMainDepth();
        this.renderopt$anyPostEffectReadsMainDepth = anyPostEffectReadsMainDepth;

        boolean enabled = RenderOptConfig.isEnabled();
        boolean useOit = this.gameRenderer != null && this.gameRenderer.useImprovedTransparency();
        if (!enabled || !useOit) {
            this.renderopt$oitPlan = OitFramePlan.VANILLA;
            boolean oitTargetsNeeded = useOit;
            EphemeralMainDepth.armForLevelFrame(
                    oitTargetsNeeded,
                    anyPostEffectReadsMainDepth,
                    hasAlwaysOnTop,
                    PolydiumOcclusionDepthProbe.isCaptureDue());
            return;
        }

        boolean sodiumChunks = chunks instanceof SodiumChunkSectionOitAccess;
        boolean hasTranslucentTerrain = sodiumChunks
                ? ((SodiumChunkSectionOitAccess) chunks).renderopt$hasTranslucentTerrain()
                : true;

        boolean hasTranslucentFeatures = renderopt$hasAnyTranslucentFeatures(preparedFrame);
        CloudStatus cloudStatus = this.optionsRenderState.cloudStatus;
        boolean cloudsEnabled = cloudStatus != CloudStatus.OFF
                && ARGB.alpha(this.levelRenderState.cloudColor) > 0;
        boolean hasWaterMask = preparedFrame != null && preparedFrame.hasAnyWaterMask();

        this.renderopt$sodiumChunks = sodiumChunks;
        boolean directCloudDrawReady = this.cloudRenderer instanceof CloudRendererOitAccess
                && !RenderOptConfig.isIrisShaderActiveSafe();
        boolean fancyCloudsInMainEnabled = directCloudDrawReady
                && RenderOptConfig.isOitFancyCloudsInMainEnabled();
        boolean fastCloudsMainDepthEnabled = directCloudDrawReady
                && RenderOptConfig.isOitFastCloudsMainDepthEnabled()
                && OitCloudFastPath.isFlatCloudsDepthReadOnly();

        OitFramePlan plan = OitFramePlan.plan(
                true,
                true,
                hasTranslucentTerrain,
                hasTranslucentFeatures,
                cloudsEnabled,
                cloudStatus,
                hasWaterMask,
                sodiumChunks,
                anyPostEffectReadsMainDepth,
                fancyCloudsInMainEnabled,
                fastCloudsMainDepthEnabled);
        this.renderopt$oitPlan = plan;
        EphemeralMainDepth.armForLevelFrame(
                plan.needsOitTargets() || !plan.shouldSkipOitExecution(),
                anyPostEffectReadsMainDepth,
                hasAlwaysOnTop,
                PolydiumOcclusionDepthProbe.isCaptureDue());
    }

    @Inject(method = "executeSolid", at = @At("HEAD"), require = 0)
    private void renderopt$markMainWorldDepthWritten(CallbackInfo ci) {
        EphemeralMainDepth.markMainWorldDepthWritten();
    }

    @WrapOperation(
            method = "addMainPass",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/framegraph/FramePass;readsAndWrites(Lcom/mojang/blaze3d/resource/ResourceHandle;)Lcom/mojang/blaze3d/resource/ResourceHandle;"),
            require = 0)
    private ResourceHandle<RenderTarget> renderopt$elideUnusedOitTargets(
            FramePass pass,
            ResourceHandle<RenderTarget> handle,
            Operation<ResourceHandle<RenderTarget>> original) {
        OitFramePlan plan = this.renderopt$oitPlan;
        if (plan.mode() == OitFramePlan.OitMode.VANILLA_PASSTHROUGH || handle == null) {
            return original.call(pass, handle);
        }

        // Never elide main, alwaysOnTopDepth, or entityOutline handles.
        if (handle == this.targets.main
                || handle == this.targets.alwaysOnTopDepth
                || handle == this.targets.entityOutline) {
            return original.call(pass, handle);
        }

        if (handle == this.targets.oitCloudDepth) {
            return plan.needsCloudDepthTarget() ? original.call(pass, handle) : handle;
        }
        if (handle == this.targets.oitTerrainWithWaterPatchDepth) {
            return plan.needsWaterMaskTarget() ? original.call(pass, handle) : handle;
        }
        if (renderopt$isCoreOitHandle(handle)) {
            return plan.needsOitTargets() ? original.call(pass, handle) : handle;
        }
        return original.call(pass, handle);
    }

    @Inject(method = "executeSolid", at = @At("TAIL"), require = 0)
    private void renderopt$renderCloudsInMainPass(
            ChunkSectionsToRender chunks,
            FeatureRenderDispatcher.PreparedFrame preparedFrame,
            RenderPass mainPass,
            CallbackInfo ci) {
        OitFramePlan plan = this.renderopt$oitPlan;
        if (this.cloudRenderer == null) {
            return;
        }
        if (plan.renderFancyCloudsInMainPass()) {
            OitCloudFastPath.renderFancyCloudsInMainPass(this.cloudRenderer, mainPass);
        } else if (plan.renderFastCloudsInMainPass()) {
            if (!(this.cloudRenderer instanceof CloudRendererOitAccess access)
                    || access.renderopt$hasRenderableClouds()) {
                this.cloudRenderer.render(CloudStatus.FAST, mainPass);
            }
        }
    }

    @Inject(method = "executeOit", at = @At("HEAD"), cancellable = true, require = 0)
    private void renderopt$executeOptimizedOit(
            ChunkSectionsToRender chunks,
            FeatureRenderDispatcher.PreparedFrame preparedFrame,
            CallbackInfo ci) {
        OitFramePlan plan = this.renderopt$oitPlan;
        boolean anyPostEffectReadsMainDepth = this.renderopt$anyPostEffectReadsMainDepth;
        boolean sodiumChunks = this.renderopt$sodiumChunks;
        this.renderopt$oitPlan = OitFramePlan.VANILLA;
        this.renderopt$anyPostEffectReadsMainDepth = true;
        this.renderopt$sodiumChunks = false;
        if (plan.mode() == OitFramePlan.OitMode.VANILLA_PASSTHROUGH) {
            return;
        }

        boolean hasRenderableClouds = !(this.cloudRenderer instanceof CloudRendererOitAccess access)
                || access.renderopt$hasRenderableClouds();
        plan = plan.refineWithRenderableClouds(hasRenderableClouds);

        if (plan.shouldSkipOitExecution()) {
            ci.cancel();
            return;
        }

        boolean runTerrain = plan.runTerrain();
        boolean runFeatures = plan.runFeatures();
        boolean runClouds = plan.runClouds();
        boolean useMainDepthForFastClouds = plan.useMainDepthForFastClouds();
        boolean runWaterMask = plan.needsWaterMaskTarget();
        boolean mergeTerrainAndFeatures = plan.mergeTerrainAndFeatures();
        boolean runDepthBoundsCull = plan.runDepthBoundsCull();

        CloudStatus cloudStatus = this.optionsRenderState.cloudStatus;
        int viewDistanceBlocks = this.optionsRenderState.renderDistance * 16;
        CameraRenderState cameraState = this.levelRenderState.cameraRenderState;
        GpuTextureView mainDepthView = this.gameRenderer.mainRenderTarget().getDepthTextureView();
        RenderTarget mainTarget = this.targets.main.get();

        if (runWaterMask) {
            this.executeOitWaterMask(preparedFrame, mainTarget);
        }

        GpuTextureView depthBoundsView = this.targets.depthBounds.get().getColorTextureView();
        GpuTextureView depthBoundsCulledView = this.targets.depthBoundsCulled.get().getColorTextureView();
        GpuTextureView accumulateView = this.targets.accumulate.get().getColorTextureView();
        GpuTextureView[] transmittanceViews = new GpuTextureView[OIT_TRANSMITTANCE_TARGET_COUNT];
        for (int i = 0; i < OIT_TRANSMITTANCE_TARGET_COUNT; i++) {
            transmittanceViews[i] = this.targets.transmittance.get(i).get().getColorTextureView();
        }

        OitRenderPassProvider.Parameters featureParams = new OitRenderPassProvider.Parameters(
                depthBoundsView,
                transmittanceViews,
                accumulateView,
                mainDepthView);

        OitRenderPassProvider.Parameters cloudParams = null;
        if (runClouds) {
            GpuTextureView cloudDepthView = useMainDepthForFastClouds
                    ? mainDepthView
                    : this.targets.oitCloudDepth.get().getDepthTextureView();
            cloudParams = new OitRenderPassProvider.Parameters(
                    depthBoundsCulledView,
                    transmittanceViews,
                    accumulateView,
                    cloudDepthView);
        }

        OitRenderPassProvider.Parameters terrainParams;
        if (runWaterMask) {
            GpuTextureView waterPatchDepthView =
                    this.targets.oitTerrainWithWaterPatchDepth.get().getDepthTextureView();
            terrainParams = new OitRenderPassProvider.Parameters(
                    depthBoundsView,
                    transmittanceViews,
                    accumulateView,
                    waterPatchDepthView);
        } else {
            terrainParams = featureParams;
        }

        GpuTextureView blockAtlasView = runTerrain && !mergeTerrainAndFeatures
                ? this.textureManager.getTexture(TextureAtlas.LOCATION_BLOCKS).getTextureView()
                : null;

        GpuSampler nearestClamp = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        RenderTarget compositeTarget = this.gameRenderer.mainRenderTarget();
        boolean tileLocalComposited = false;

        for (OitStage stage : OitStage.values()) {
            if (stage == OitStage.ACCUMULATE) {
                int tileLocalState = renderopt$tryExecuteTileLocalAccumulateAndComposite(
                        chunks,
                        preparedFrame,
                        cameraState,
                        viewDistanceBlocks,
                        runTerrain,
                        runFeatures,
                        runClouds,
                        useMainDepthForFastClouds,
                        runWaterMask,
                        sodiumChunks,
                        anyPostEffectReadsMainDepth,
                        compositeTarget,
                        mainDepthView,
                        accumulateView,
                        depthBoundsCulledView,
                        transmittanceViews,
                        nearestClamp,
                        featureParams);
                if (tileLocalState == 2) {
                    tileLocalComposited = true;
                    break;
                }
                if (tileLocalState == 1) {
                    // Normal 1-attachment ACCUMULATE fallback already ran inside the pass;
                    // proceed directly to standard OIT_COMPOSITE.
                    break;
                }
            }

            if (mergeTerrainAndFeatures) {
                try (RenderPass pass = OitRenderPassProvider.createRenderPass(
                        stage,
                        () -> "OIT terrain+features",
                        featureParams)) {
                    ((SodiumChunkSectionOitAccess) chunks).renderopt$drawTranslucentOitIntoPass(
                            pass,
                            this.chunkLayerSampler,
                            stage);
                    RenderSystem.bindDefaultUniforms(pass);
                    renderopt$executeFeatureProducers(preparedFrame, stage, pass, cameraState, viewDistanceBlocks);
                }
            } else {
                if (runTerrain) {
                    chunks.renderOit(
                            this.chunkLayerSampler,
                            stage,
                            terrainParams,
                            blockAtlasView,
                            this.gameRenderer.lightmap());
                }
                if (runFeatures) {
                    try (RenderPass pass = OitRenderPassProvider.createRenderPass(
                            stage,
                            () -> "OIT features",
                            featureParams)) {
                        renderopt$executeFeatureProducers(preparedFrame, stage, pass, cameraState, viewDistanceBlocks);
                    }
                }
            }

            if (stage == OitStage.DEPTH_BOUNDS) {
                if (runDepthBoundsCull) {
                    this.executeDepthBoundsCull();
                }
                featureParams.setDepthBoundsTargetView(depthBoundsCulledView);
                terrainParams.setDepthBoundsTargetView(depthBoundsCulledView);
            }

            if (runClouds) {
                if (useMainDepthForFastClouds) {
                    OitCloudFastPath.renderFastCloudsOitDirect(this.cloudRenderer, stage, cloudParams);
                } else {
                    this.cloudRenderer.renderOit(cloudStatus, stage, mainDepthView, cloudParams);
                }
            }

            if (stage == OitStage.DEPTH_BOUNDS && runWaterMask) {
                this.executeOitWaterMask(preparedFrame, mainTarget);
            }
        }

        // Final OIT_COMPOSITE pass (skipped when merged tile-local pass already composited in SRAM)
        if (!tileLocalComposited) {
            try (RenderPass compositePass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                    () -> "OIT composite",
                    compositeTarget.getColorTextureView(),
                    Optional.empty(),
                    compositeTarget.getDepthTextureView(),
                    OptionalDouble.empty())) {
                RenderSystem.bindDefaultUniforms(compositePass);
                compositePass.setUniform("Sampler0", accumulateView, nearestClamp);
                for (int i = 0; i < OIT_TRANSMITTANCE_TARGET_COUNT; i++) {
                    compositePass.setUniform(
                            OitCloudFastPath.oitCoeffUniformName(i),
                            transmittanceViews[i],
                            nearestClamp);
                }
                compositePass.setUniform("DepthBoundsSampler", depthBoundsView, nearestClamp);
                compositePass.setPipeline(RenderSystem.getCompiledPipeline(RenderPipelines.OIT_COMPOSITE));
                compositePass.draw(3, 1, 0, 0);
            }
        }

        ci.cancel();
    }

    /**
     * Attempts to execute {@code OitStage.ACCUMULATE} and {@code OIT_COMPOSITE} in a single
     * tile-local dynamic render pass via {@code VK_KHR_dynamic_rendering_local_read}.
     *
     * @return {@code 2} if merged tile-local accumulate+composite completed cleanly,
     *         {@code 1} if preparation bailed before entering tile-local mode and the standard
     *         1-attachment accumulate pass already executed,
     *         {@code 0} if planner bailed out (or mid-pass abort cleared {@code accumulate}) and
     *         the caller should execute standard {@code ACCUMULATE + OIT_COMPOSITE}.
     */
    @Unique
    private int renderopt$tryExecuteTileLocalAccumulateAndComposite(
            ChunkSectionsToRender chunks,
            FeatureRenderDispatcher.PreparedFrame preparedFrame,
            CameraRenderState cameraState,
            int viewDistanceBlocks,
            boolean runTerrain,
            boolean runFeatures,
            boolean runClouds,
            boolean useMainDepthForFastClouds,
            boolean runWaterMask,
            boolean sodiumChunks,
            boolean anyPostEffectReadsMainDepth,
            RenderTarget compositeTarget,
            GpuTextureView mainDepthView,
            GpuTextureView accumulateView,
            GpuTextureView depthBoundsCulledView,
            GpuTextureView[] transmittanceViews,
            GpuSampler nearestClamp,
            OitRenderPassProvider.Parameters featureParams) {
        if (!TileLocalOitCaps.isDeviceSupported()
                || !TileLocalOitCaps.isSyspropEnabled()
                || !RenderOptConfig.isEnabled()
                || !VulkanFastPathConfig.isTileLocalOitEnabled()
                || TileLocalOitCaps.isIncompatiblePipelineLatched()
                || TileLocalOitCaps.isNonLocalReadLatched()
                || TileLocalOitCaps.isRuntimeFallbackLatched()) {
            return 0;
        }
        // Ensure vanilla RenderPipelines.OIT_COMPOSITE has been compiled (O(1) map lookup once
        // cached) so resource-pack overrides of core/oit_composite.fsh or oit_sample.glsl after
        // startup or F3+T reload always update TileLocalOitCaps.isCompositeShaderVanilla().
        RenderSystem.getCompiledPipeline(RenderPipelines.OIT_COMPOSITE);
        if (!TileLocalOitCaps.isUsable()) {
            return 0;
        }
        GpuTextureView mainColorView = compositeTarget != null ? compositeTarget.getColorTextureView() : null;
        if (mainColorView == null
                || mainDepthView == null
                || accumulateView == null
                || transmittanceViews == null
                || transmittanceViews.length < 2
                || transmittanceViews[0] == null
                || transmittanceViews[1] == null) {
            return 0;
        }
        GpuTexture mainColorTex = mainColorView.texture();
        GpuTexture mainDepthTex = mainDepthView.texture();
        GpuTexture accumTex = accumulateView.texture();
        GpuTexture coeff0Tex = transmittanceViews[0].texture();
        GpuTexture coeff1Tex = transmittanceViews[1].texture();
        if (mainColorTex == null || mainDepthTex == null || accumTex == null
                || coeff0Tex == null || coeff1Tex == null) {
            return 0;
        }

        boolean singleMipSingleLayer =
                mainColorView.baseMipLevel() == 0 && mainColorView.mipLevels() == 1
                        && mainColorTex.getMipLevels() == 1 && mainColorTex.getDepthOrLayers() == 1
                        && mainDepthView.baseMipLevel() == 0 && mainDepthView.mipLevels() == 1
                        && mainDepthTex.getMipLevels() == 1 && mainDepthTex.getDepthOrLayers() == 1;

        TileLocalOitPlanner.BailoutReason bailout = TileLocalOitPlanner.planFast(
                TileLocalOitCaps.isSyspropEnabled()
                        && RenderOptConfig.isEnabled()
                        && VulkanFastPathConfig.isTileLocalOitEnabled(),
                TileLocalOitCaps.isDeviceSupported(),
                RenderOptConfig.isPolydiumLegacyVulkanActiveSafe(),
                RenderOptConfig.isIrisShaderActiveSafe(),
                TileLocalOitCaps.isCompositeShaderVanilla(),
                TileLocalOitCaps.isIncompatiblePipelineLatched(),
                TileLocalOitCaps.isNonLocalReadLatched(),
                TileLocalOitCaps.isRuntimeFallbackLatched(),
                runTerrain,
                runFeatures,
                runClouds,
                useMainDepthForFastClouds,
                runWaterMask,
                sodiumChunks,
                anyPostEffectReadsMainDepth,
                OIT_TRANSMITTANCE_TARGET_COUNT,
                1,
                TileLocalOitCaps.maxColorAttachments(),
                mainColorTex.getFormat(),
                accumTex.getFormat(),
                mainDepthTex.getFormat(),
                mainColorView.getWidth(0),
                mainColorView.getHeight(0),
                mainDepthView.getWidth(0),
                mainDepthView.getHeight(0),
                accumulateView.getWidth(0),
                accumulateView.getHeight(0),
                transmittanceViews[0].getWidth(0),
                transmittanceViews[0].getHeight(0),
                transmittanceViews[1].getWidth(0),
                transmittanceViews[1].getHeight(0),
                singleMipSingleLayer);

        if (bailout != TileLocalOitPlanner.BailoutReason.NONE) {
            if (VulkanFastPathConfig.statsEnabled) {
                VulkanFastPathConfig.STAT_TILE_LOCAL_OIT_BAILOUTS.incrementAndGet();
            }
            return 0;
        }

        if (!(mainColorView instanceof VulkanGpuTextureView vkMainColor)
                || !(mainDepthView instanceof VulkanGpuTextureView vkMainDepth)
                || !(transmittanceViews[0] instanceof VulkanGpuTextureView vkCoeff0)
                || !(transmittanceViews[1] instanceof VulkanGpuTextureView vkCoeff1)
                || !(nearestClamp instanceof VulkanGpuSampler vkSampler)
                || !(accumTex instanceof VulkanGpuTexture vkAccumTex)) {
            return 0;
        }

        long depthBoundsCulledImage =
                depthBoundsCulledView instanceof VulkanGpuTextureView vkDb && vkDb.texture() != null
                        ? vkDb.texture().vkImage()
                        : 0L;

        CommandEncoder commandEncoder = RenderSystem.getDevice().createCommandEncoder();
        VulkanCommandEncoderVk2Access encAccess = VulkanEncoderResolver.unwrap(commandEncoder);
        if (encAccess == null) {
            return 0;
        }

        TileLocalOitPassRequest request = this.renderopt$tileLocalRequest.set(
                vkMainColor,
                vkMainDepth,
                vkCoeff0,
                vkCoeff1,
                vkSampler,
                vkAccumTex.vkImage(),
                depthBoundsCulledImage,
                mainColorView.getWidth(0),
                mainColorView.getHeight(0));

        encAccess.vk2$armNextPassTileLocalOit(request);
        try (RenderPass pass = OitRenderPassProvider.createRenderPass(
                OitStage.ACCUMULATE,
                () -> "OIT tile-local accumulate+composite",
                featureParams)) {
            if (runTerrain) {
                ((SodiumChunkSectionOitAccess) chunks).renderopt$drawTranslucentOitIntoPass(
                        pass,
                        this.chunkLayerSampler,
                        OitStage.ACCUMULATE);
                RenderSystem.bindDefaultUniforms(pass);
            }
            if (runFeatures) {
                renderopt$executeFeatureProducers(preparedFrame, OitStage.ACCUMULATE, pass, cameraState, viewDistanceBlocks);
            }
            if (runClouds
                    && useMainDepthForFastClouds
                    && this.cloudRenderer instanceof CloudRendererOitAccess cloudAccess
                    && cloudAccess.renderopt$hasRenderableClouds()) {
                RenderSystem.bindDefaultUniforms(pass);
                for (int i = 0; i < OIT_TRANSMITTANCE_TARGET_COUNT; i++) {
                    pass.setUniform(
                            OitCloudFastPath.oitCoeffUniformName(i),
                            transmittanceViews[i],
                            nearestClamp);
                }
                pass.setUniform("DepthBoundsSampler", depthBoundsCulledView, nearestClamp);
                cloudAccess.renderopt$drawWithPipeline(
                        pass,
                        RenderPipelines.OIT_FLAT_CLOUDS.getPipeline(OitStage.ACCUMULATE));
            }
            if (encAccess.vk2$isTileLocalOitPassActive()) {
                encAccess.vk2$markTileLocalOitReadyForComposite();
            }
        } finally {
            encAccess.vk2$clearPendingTileLocalOitArm();
            this.renderopt$tileLocalRequest.clear();
        }

        int outcome = encAccess.vk2$consumeLastPassTileLocalOitOutcome();
        if (outcome == 1) {
            return 2;
        }
        if (outcome == 2) {
            // Entered tile-local mode (so targets.accumulate clear was discarded) then aborted
            // mid-pass: clear targets.accumulate cleanly and let standard ACCUMULATE + COMPOSITE run.
            commandEncoder.clearColorTexture(accumTex, RENDEROPT_ZERO_CLEAR);
            return 0;
        }
        return 1;
    }

    @Unique
    private void renderopt$executeFeatureProducers(
            FeatureRenderDispatcher.PreparedFrame preparedFrame,
            OitStage stage,
            RenderPass pass,
            CameraRenderState cameraState,
            int viewDistanceBlocks) {
        preparedFrame.executeOit(stage, pass);
        this.worldBorderRenderer.renderOit(
                this.levelRenderState.worldBorderRenderState,
                cameraState.pos,
                viewDistanceBlocks,
                stage,
                pass);
        this.weatherEffectRenderer.renderOit(
                stage,
                this.levelRenderState.weatherRenderState,
                pass);
    }

    @Unique
    private boolean renderopt$hasAnyTranslucentFeatures(
            FeatureRenderDispatcher.PreparedFrame preparedFrame) {
        if (preparedFrame instanceof PreparedFrameOitAccess access) {
            if (access.renderopt$hasAnyOitTranslucent()) {
                return true;
            }
        } else if (preparedFrame != null) {
            return true;
        }

        WorldBorderRenderState border = this.levelRenderState.worldBorderRenderState;
        if (border != null && border.alpha > 0.0) {
            return true;
        }

        WeatherRenderState weather = this.levelRenderState.weatherRenderState;
        return weather != null
                && (!weather.rainColumns.isEmpty() || !weather.snowColumns.isEmpty());
    }

    @Unique
    private boolean renderopt$isCoreOitHandle(ResourceHandle<RenderTarget> handle) {
        if (handle == this.targets.depthBounds
                || handle == this.targets.depthBoundsCulled
                || handle == this.targets.accumulate) {
            return true;
        }
        List<ResourceHandle<RenderTarget>> trans = this.targets.transmittance;
        if (trans != null) {
            for (int i = 0, n = trans.size(); i < n; i++) {
                if (handle == trans.get(i)) {
                    return true;
                }
            }
        }
        return false;
    }
}
