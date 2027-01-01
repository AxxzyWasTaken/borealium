package org.aurora.borealium.renderopt;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.shader2.DeferredSkyShaderPatcher;
import org.aurora.borealium.shader2.ShaderPackCompatGuard;
import org.aurora.borealium.shader2.VanillaShaderFingerprints;
import org.aurora.borealium.telemetry.BenchTelemetry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Target #5 controller: defers Overworld {@code SkyRenderer.render()} until AFTER solid + cutout
 * terrain and solid features have populated {@code mainDepth} (and strictly BEFORE clouds,
 * translucent terrain/entities, OIT, and weather), executing inside the already-open
 * {@code mainPass} with Reverse-Z far-plane depth ({@code z = 0.0} Vulkan / {@code -w} OpenGL)
 * and {@code DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false)}.
 *
 * <p>On Apple TBDR, hardware Early-Z rejects 100% of terrain-occluded sky pixels before the sky
 * fragment shader executes AND eliminates a separate sky {@code vkCmdBeginRendering} render pass,
 * while remaining 100% compatible with MC 26.3 Wavelet OIT ({@code useImprovedTransparency == true})
 * and {@code DirectSwapchain}.</p>
 */
public final class DeferredSkyController {
    private static final Logger LOGGER = LoggerFactory.getLogger("borealium-renderopt");

    public static final String SYSPROP_DEFERRED_SKY = "borealium.deferredSky";
    public static final String SYSPROP_DEFERRED_SKYBOXIFY = "borealium.deferredSkyboxify";
    public static final String MOD_SKYBOXIFY = "skyboxify";

    /**
     * Sky-replacing / LOD / custom-skybox mods whose sky passes or depth expectations can conflict
     * with far-plane sky deferral. Automatically disables Target #5 when any of these are loaded.
     *
     * <p>{@code skyboxify} (3.4+) is explicitly supported via Reverse-Z far-plane cloning and
     * {@code skyboxify:core/custom_skybox} vertex patching (gated by
     * {@code -Dborealium.deferredSkyboxify}, default {@code true}).</p>
     */
    public static final Set<String> UNSUPPORTED_SKY_MODS = Set.of(
        "nuit",
        "cirrus",
        "atmospherics",
        "overflow",
        "versefall",
        "fabricskyboxes",
        "custom_sky",
        "celestial",
        "betterclouds",
        "better_clouds",
        "distant_horizons",
        "voxy"
    );

    /** Reverse-Z far-plane depth test: passes ONLY uncovered sky pixels (depth == 0.0), writeDepth = false. */
    public static final DepthStencilState FAR_PLANE_DEPTH_STATE =
        new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false);

    private static final ColorTargetState[] EMPTY_COLOR_TARGETS = new ColorTargetState[0];
    private static final VertexFormat[] EMPTY_VERTEX_FORMATS = new VertexFormat[0];

    private static final boolean DEFAULT_ENABLED =
        Boolean.parseBoolean(System.getProperty(SYSPROP_DEFERRED_SKY, "true"));
    private static final boolean DEFAULT_DEFERRED_SKYBOXIFY =
        Boolean.parseBoolean(System.getProperty(SYSPROP_DEFERRED_SKYBOXIFY, "true"));

    private static volatile Boolean enabledOverrideForTest;
    private static volatile Boolean deferredSkyboxifyOverrideForTest;
    private static volatile Boolean skyboxifyLoadedOverrideForTest;
    private static volatile Boolean skyboxifyLoadedCached;
    private static volatile Boolean unsupportedSkyModOverrideForTest;
    private static volatile Boolean unsupportedSkyModCached;

    // One-shot Polydium SkyFarPlane runtime probe & safe overflowanimations-reflection takeover
    private static boolean polydiumSkyProbed;
    private static boolean polydiumOverflowTakeover;
    private static volatile PolydiumSkyFarPlaneProbe.Snapshot lastPolydiumProbe;

    private static final Map<RenderPipeline, RenderPipeline> FAR_PLANE_PIPELINES =
        new IdentityHashMap<>();
    private static final Map<CompiledRenderPipeline, RenderPipeline> COMPILED_TO_BASE_SKY_PIPELINE =
        new IdentityHashMap<>();
    private static final Map<CompiledRenderPipeline, CompiledRenderPipeline> COMPILED_TO_FAR_COMPILED =
        new IdentityHashMap<>();

    // Render-thread deferred sky frame state
    private static SkyRenderer pendingRenderer;
    private static GpuBufferSlice pendingFogBuffer;
    private static SkyRenderState pendingSkyState;
    private static Operation<Void> pendingOperation;

    // Render-thread active host pass state (non-null only while drawing deferred sky)
    private static RenderPass activeHostPass;
    private static GpuTextureView activeHostColorView;
    private static GpuTextureView activeHostDepthView;
    private static boolean drawingDeferredSky;

    private DeferredSkyController() {}

    public static boolean isEnabled() {
        if (!BorealiumServices.isActive()) {
            return false;
        }
        Boolean override = enabledOverrideForTest;
        if (override != null ? !override : !DEFAULT_ENABLED) {
            return false;
        }
        if (ShaderPackCompatGuard.isExternalShaderPackActive()) {
            return false;
        }
        return !hasUnsupportedSkyMod();
    }

    public static boolean isDeferredSkyboxifyEnabled() {
        Boolean override = deferredSkyboxifyOverrideForTest;
        return override != null ? override : DEFAULT_DEFERRED_SKYBOXIFY;
    }

    public static boolean isSkyboxifyLoaded() {
        Boolean override = skyboxifyLoadedOverrideForTest;
        if (override != null) {
            return override;
        }
        Boolean cached = skyboxifyLoadedCached;
        if (cached != null) {
            return cached;
        }
        boolean found = false;
        try {
            FabricLoader loader = FabricLoader.getInstance();
            found = loader != null && loader.isModLoaded(MOD_SKYBOXIFY);
        } catch (Throwable ignored) {
            found = false;
        }
        skyboxifyLoadedCached = found;
        return found;
    }

    public static boolean hasUnsupportedSkyMod() {
        Boolean override = unsupportedSkyModOverrideForTest;
        if (override != null) {
            return override;
        }
        if (isSkyboxifyLoaded() && !isDeferredSkyboxifyEnabled()) {
            return true;
        }
        Boolean cached = unsupportedSkyModCached;
        if (cached != null) {
            return cached;
        }
        boolean found = false;
        try {
            FabricLoader loader = FabricLoader.getInstance();
            if (loader != null) {
                for (String modId : UNSUPPORTED_SKY_MODS) {
                    if (loader.isModLoaded(modId)) {
                        found = true;
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
            found = false;
        }
        unsupportedSkyModCached = found;
        return found;
    }

    /**
     * Pure eligibility check for deferring a sky pass.
     *
     * <p>Note on Polydium coexistence: Polydium's own {@code MixinDeferredSky} already defers
     * non-OIT Overworld sky ({@code useImprovedTransparency == false}), while standing down when
     * Wavelet OIT is enabled ({@code useImprovedTransparency == true}). Borealium therefore defers
     * standalone in both modes and under Polydium whenever {@code useImprovedTransparency == true},
     * guaranteeing zero double-deferral.</p>
     */
    public static boolean canDefer(
        DimensionType.Skybox skybox,
        boolean useImprovedTransparency,
        boolean drawsIntoMainTarget,
        boolean polydiumLoaded
    ) {
        if (!isEnabled()) {
            return false;
        }
        if (skybox != DimensionType.Skybox.OVERWORLD) {
            return false;
        }
        if (!drawsIntoMainTarget) {
            return false;
        }
        if (PolydiumSkyFarPlaneProbe.probeOverflowPlanarSkyFog()
                == PolydiumSkyFarPlaneProbe.PlanarSkyFogState.ENABLED_OR_UNKNOWN) {
            return false;
        }
        if (polydiumLoaded && !useImprovedTransparency && !polydiumOverflowTakeover) {
            return false;
        }
        return true;
    }

    /**
     * Returns whether the one-shot Polydium {@code SkyFarPlane} runtime diagnostic has already run.
     */
    public static boolean isPolydiumSkyProbed() {
        return polydiumSkyProbed;
    }

    /**
     * Returns whether Borealium took over Overworld deferred sky because Polydium's
     * {@code SkyFarPlane} was disabled specifically by an {@code overflowanimations} reflection
     * failure while {@code planarSkyFog} was confirmed OFF.
     */
    public static boolean isPolydiumOverflowTakeoverActive() {
        return polydiumOverflowTakeover;
    }

    public static PolydiumSkyFarPlaneProbe.Snapshot lastPolydiumProbe() {
        return lastPolydiumProbe;
    }

    /**
     * One-shot diagnostic invoked right after {@code SkyRenderer.render} was delegated to Polydium
     * on the first Overworld frame. Inspects {@code SkyFarPlane.hasDeferred()} via cached
     * reflection, logs the exact result under {@code -Dborealium.benchTelemetry=true}, and safely
     * enables Borealium takeover ONLY when Polydium was blocked solely by an
     * {@code overflowanimations} reflection failure while {@code planarSkyFog} is confirmed OFF.
     */
    public static void probePolydiumAfterSkyPass(GameRenderer gameRenderer, SkyRenderState skyState) {
        if (polydiumSkyProbed || skyState == null || skyState.skybox != DimensionType.Skybox.OVERWORLD) {
            return;
        }
        if (gameRenderer != null && gameRenderer.useImprovedTransparency()) {
            return;
        }
        if (isInNetherDimensionSafe()) {
            return;
        }
        polydiumSkyProbed = true;
        PolydiumSkyFarPlaneProbe.Snapshot snap = PolydiumSkyFarPlaneProbe.capture();
        lastPolydiumProbe = snap;
        boolean takeover = isEnabled() && PolydiumSkyFarPlaneProbe.shouldBorealiumTakeOverFromPolydium(snap);
        polydiumOverflowTakeover = takeover;
        if (BenchTelemetry.ENABLED || takeover) {
            LOGGER.info("[borealium-renderopt] {}", PolydiumSkyFarPlaneProbe.formatDiagnostic(snap, takeover));
        }
    }

    /**
     * Runtime eligibility check called from {@code LevelRendererDeferredSkyMixin}.
     */
    public static boolean canDefer(
        SkyRenderer skyRenderer,
        GameRenderer gameRenderer,
        SkyRenderState skyState
    ) {
        if (skyRenderer == null || gameRenderer == null || skyState == null) {
            return false;
        }
        // Skyboxify's MixinLevelRenderer_SkyEvents spoofs DimensionType.skybox() to OVERWORLD in
        // the Nether when a Nether custom skybox pack is active; keep Nether sky on its original
        // non-deferred pass so Nether ceiling/fog behavior stays untouched.
        if (isInNetherDimensionSafe()) {
            return false;
        }
        RenderTarget mainTarget = gameRenderer.mainRenderTarget();
        boolean drawsIntoMain = mainTarget != null
            && skyRenderer instanceof SkyRendererTargetAccess access
            && access.renderopt$getSkyRenderTarget() == mainTarget;
        return canDefer(
            skyState.skybox,
            gameRenderer.useImprovedTransparency(),
            drawsIntoMain,
            RenderOptConfig.hasPolydiumSafe()
        );
    }

    public static void defer(
        SkyRenderer renderer,
        GpuBufferSlice fogBuffer,
        SkyRenderState skyState,
        Operation<Void> original
    ) {
        pendingRenderer = renderer;
        pendingFogBuffer = fogBuffer;
        pendingSkyState = skyState;
        pendingOperation = original;
    }

    public static boolean hasDeferred() {
        return pendingOperation != null;
    }

    public static void clearPending() {
        pendingRenderer = null;
        pendingFogBuffer = null;
        pendingSkyState = null;
        pendingOperation = null;
    }

    /**
     * Draws the previously deferred Overworld sky directly inside the already-open {@code mainPass}
     * (after solid + cutout terrain and solid features, before clouds/translucent/OIT/weather),
     * preserving and restoring {@code RenderSystem.getShaderFog()} cleanly.
     */
    public static void drawDeferredInMainPass(RenderPass mainPass, RenderTarget mainTarget) {
        Operation<Void> op = pendingOperation;
        if (op == null) {
            return;
        }
        SkyRenderer renderer = pendingRenderer;
        GpuBufferSlice skyFog = pendingFogBuffer;
        SkyRenderState skyState = pendingSkyState;
        clearPending();

        if (renderer == null || skyState == null || mainPass == null || mainTarget == null) {
            return;
        }

        GpuBufferSlice savedMainFog = RenderSystem.getShaderFog();
        activeHostPass = mainPass;
        activeHostColorView = mainTarget.getColorTextureView();
        activeHostDepthView = mainTarget.getDepthTextureView();
        drawingDeferredSky = true;
        try {
            op.call(renderer, skyFog, skyState);
        } finally {
            drawingDeferredSky = false;
            activeHostPass = null;
            activeHostColorView = null;
            activeHostDepthView = null;
            if (savedMainFog != null) {
                RenderSystem.setShaderFog(savedMainFog);
            }
            RenderSystem.bindDefaultUniforms(mainPass);
        }
    }

    /**
     * Returns the hosted {@code mainPass} when {@code SkyRenderer.render} attempts to open a
     * matching render pass on {@code mainTarget} during deferred sky execution, avoiding an extra
     * {@code vkCmdBeginRendering} / {@code vkCmdEndRendering} round-trip.
     */
    public static RenderPass hostPassIfMatching(GpuTextureView colorView, GpuTextureView depthView) {
        if (!drawingDeferredSky || activeHostPass == null) {
            return null;
        }
        if (colorView == activeHostColorView && depthView == activeHostDepthView) {
            return activeHostPass;
        }
        return null;
    }

    public static boolean isHostingMainPass() {
        return drawingDeferredSky && activeHostPass != null;
    }

    public static boolean isDrawingDeferredSky() {
        return drawingDeferredSky;
    }

    private static boolean isInNetherDimensionSafe() {
        try {
            Minecraft mc = Minecraft.getInstance();
            ClientLevel level = mc != null ? mc.level : null;
            return level != null && Level.NETHER.equals(level.dimension());
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Returns {@code true} iff {@code pipeline} is a {@code skyboxify:core/custom_skybox} pipeline
     * that has not already been cloned with {@link DeferredSkyShaderPatcher#DEFINE_SKY_FAR_PLANE}.
     */
    public static boolean isSkyboxifyCustomPipeline(RenderPipeline pipeline) {
        if (pipeline == null || !isDeferredSkyboxifyEnabled()) {
            return false;
        }
        if (DeferredSkyShaderPatcher.hasFarPlaneDefine(pipeline.getShaderDefines())) {
            return false;
        }
        Map<ShaderType, Identifier> shaders = pipeline.getShaders();
        Identifier vert = shaders != null ? shaders.get(ShaderType.VERTEX) : null;
        if (vert == null) {
            return false;
        }
        return DeferredSkyShaderPatcher.SKYBOXIFY_CUSTOM_SKYBOX_SHADER.equals(
            VanillaShaderFingerprints.normalizeShaderId(vert.toString())
        );
    }

    /**
     * Records the exact {@code CompiledRenderPipeline -> RenderPipeline} mapping for
     * {@code skyboxify:core/custom_skybox} pipelines (which share one pipeline location across
     * distinct {@code BlendFunction}s) so {@link #remapCompiledPipelineForDeferredSky} can lazily
     * resolve the matching Reverse-Z far-plane clone when {@code SkyFeatureRenderer.endFrame}
     * binds precompiled submits during deferred sky execution.
     */
    public static void registerCompiledSkyPipeline(RenderPipeline base, CompiledRenderPipeline compiled) {
        if (compiled == null || !isSkyboxifyCustomPipeline(base)) {
            return;
        }
        COMPILED_TO_BASE_SKY_PIPELINE.put(compiled, base);
        COMPILED_TO_FAR_COMPILED.remove(compiled);
    }

    public static void clearCompiledSkyPipelines() {
        COMPILED_TO_BASE_SKY_PIPELINE.clear();
        COMPILED_TO_FAR_COMPILED.clear();
    }

    /**
     * Remaps a precompiled {@code skyboxify} custom skybox pipeline to its Reverse-Z far-plane
     * Early-Z companion when {@link #isDrawingDeferredSky()} is active.
     */
    public static CompiledRenderPipeline remapCompiledPipelineForDeferredSky(CompiledRenderPipeline compiled) {
        if (!drawingDeferredSky || compiled == null || !isDeferredSkyboxifyEnabled()) {
            return compiled;
        }
        CompiledRenderPipeline cached = COMPILED_TO_FAR_COMPILED.get(compiled);
        if (cached != null && !cached.isClosed()) {
            return cached;
        }
        RenderPipeline base = COMPILED_TO_BASE_SKY_PIPELINE.get(compiled);
        if (base == null) {
            return compiled;
        }
        RenderPipeline farPipeline = getOrCreateFarPlanePipeline(base);
        if (farPipeline == null) {
            return compiled;
        }
        CompiledRenderPipeline farCompiled = RenderSystem.getCompiledPipelineNullable(farPipeline);
        if (farCompiled == null) {
            return compiled;
        }
        COMPILED_TO_FAR_COMPILED.put(compiled, farCompiled);
        return farCompiled;
    }

    /**
     * Maps supported Overworld sky pipelines ({@code SKY}, {@code SUNRISE_SUNSET}, {@code STARS},
     * {@code CELESTIAL}, and {@code skyboxify:core/custom_skybox}) to their Reverse-Z far-plane
     * Early-Z clones while drawing deferred sky.
     */
    public static RenderPipeline mapPipelineForDeferredSky(RenderPipeline base) {
        if (!drawingDeferredSky || base == null) {
            return base;
        }
        if (base != RenderPipelines.SKY
            && base != RenderPipelines.SUNRISE_SUNSET
            && base != RenderPipelines.STARS
            && base != RenderPipelines.CELESTIAL
            && !isSkyboxifyCustomPipeline(base)) {
            return base;
        }
        return getOrCreateFarPlanePipeline(base);
    }

    /**
     * Clones any MC sky {@link RenderPipeline} into an identical companion pipeline with
     * {@link #FAR_PLANE_DEPTH_STATE} ({@code GREATER_THAN_OR_EQUAL}, {@code writeDepth = false})
     * and {@link DeferredSkyShaderPatcher#DEFINE_SKY_FAR_PLANE} added to its {@link ShaderDefines}.
     */
    public static RenderPipeline getOrCreateFarPlanePipeline(RenderPipeline base) {
        if (base == null) {
            return null;
        }
        RenderPipeline cached = FAR_PLANE_PIPELINES.get(base);
        if (cached != null) {
            return cached;
        }
        RenderPipeline built = cloneFarPlanePipeline(base);
        if (built != null) {
            FAR_PLANE_PIPELINES.put(base, built);
        }
        return built;
    }

    public static RenderPipeline cloneFarPlanePipeline(RenderPipeline base) {
        if (base == null) {
            return null;
        }
        RenderPipeline.Builder builder = RenderPipeline.builder();
        Identifier loc = base.getLocation();
        builder.withLocation(
            Identifier.fromNamespaceAndPath(loc.getNamespace(), loc.getPath() + "_borealium_far")
        );

        Map<ShaderType, Identifier> shaders = base.getShaders();
        Identifier vert = shaders.get(ShaderType.VERTEX);
        Identifier frag = shaders.get(ShaderType.FRAGMENT);
        if (vert != null) {
            builder.withVertexShader(vert);
        }
        if (frag != null) {
            builder.withFragmentShader(frag);
        }

        for (BindGroupLayout layout : base.getBindGroupLayouts()) {
            builder.withBindGroupLayout(layout);
        }

        List<ColorTargetState> colorTargets = base.getColorTargetStates();
        for (int i = 0; i < colorTargets.size(); i++) {
            ColorTargetState state = colorTargets.get(i);
            if (state != null) {
                builder.withColorTargetState(i, state);
            } else {
                builder.withUnusedColorTargetState(i);
            }
        }

        builder.withDepthStencilState(FAR_PLANE_DEPTH_STATE);

        if (base.getPolygonMode() != null) {
            builder.withPolygonMode(base.getPolygonMode());
        }
        builder.withCull(base.isCull());

        List<VertexFormat> bindings = base.getVertexFormatBindings();
        for (int i = 0; i < bindings.size(); i++) {
            VertexFormat vf = bindings.get(i);
            if (vf != null) {
                builder.withVertexBinding(i, vf);
            }
        }

        if (base.getPrimitiveTopology() != null) {
            builder.withPrimitiveTopology(base.getPrimitiveTopology());
        }
        builder.withPushConstantSize(base.pushConstantSize());

        ShaderDefines.Builder definesBuilder = ShaderDefines.builder()
            .define(DeferredSkyShaderPatcher.DEFINE_SKY_FAR_PLANE);
        ShaderDefines baseDefines = base.getShaderDefines();
        if (baseDefines != null) {
            for (String flag : baseDefines.flags()) {
                if (!DeferredSkyShaderPatcher.DEFINE_SKY_FAR_PLANE.equals(flag)) {
                    definesBuilder.define(flag);
                }
            }
            for (Map.Entry<String, String> entry : baseDefines.values().entrySet()) {
                definesBuilder.define(entry.getKey(), entry.getValue());
            }
        }
        builder.withSnippet(new RenderPipeline.Snippet(
            Map.of(),
            Optional.of(definesBuilder.build()),
            Optional.empty(),
            EMPTY_COLOR_TARGETS,
            0,
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            EMPTY_VERTEX_FORMATS,
            Optional.empty(),
            0
        ));
        return builder.build();
    }

    // Test helpers
    public static void setEnabledForTesting(Boolean override) {
        enabledOverrideForTest = override;
    }

    public static void setDeferredSkyboxifyForTesting(Boolean override) {
        deferredSkyboxifyOverrideForTest = override;
    }

    public static void setSkyboxifyLoadedForTesting(Boolean override) {
        skyboxifyLoadedOverrideForTest = override;
    }

    public static void setUnsupportedSkyModForTesting(Boolean override) {
        unsupportedSkyModOverrideForTest = override;
    }

    static void setDrawingDeferredSkyForTesting(boolean drawing) {
        drawingDeferredSky = drawing;
    }

    static RenderPipeline lookupRegisteredBaseForTesting(CompiledRenderPipeline compiled) {
        return COMPILED_TO_BASE_SKY_PIPELINE.get(compiled);
    }

    public static void resetForTesting() {
        enabledOverrideForTest = null;
        deferredSkyboxifyOverrideForTest = null;
        skyboxifyLoadedOverrideForTest = null;
        skyboxifyLoadedCached = null;
        unsupportedSkyModOverrideForTest = null;
        unsupportedSkyModCached = null;
        polydiumSkyProbed = false;
        polydiumOverflowTakeover = false;
        lastPolydiumProbe = null;
        PolydiumSkyFarPlaneProbe.resetForTesting();
        FAR_PLANE_PIPELINES.clear();
        COMPILED_TO_BASE_SKY_PIPELINE.clear();
        COMPILED_TO_FAR_COMPILED.clear();
        clearPending();
        activeHostPass = null;
        activeHostColorView = null;
        activeHostDepthView = null;
        drawingDeferredSky = false;
    }
}
