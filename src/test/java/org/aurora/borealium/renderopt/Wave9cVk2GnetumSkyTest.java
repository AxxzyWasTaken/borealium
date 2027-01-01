package org.aurora.borealium.renderopt;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PolygonMode;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.dimension.DimensionType;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.compat.BorealiumMixinPlugin;
import org.aurora.borealium.renderopt.PolydiumSkyFarPlaneProbe.PlanarSkyFogState;
import org.aurora.borealium.shader2.DeferredSkyShaderPatcher;
import org.aurora.borealium.shader2.Shader2PipelineCoordinator;
import org.aurora.borealium.shader2.ShaderPackCompatGuard;
import org.aurora.borealium.telemetry.BenchTelemetry;
import org.joml.Vector4f;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for Wave 9C-2:
 * <ul>
 *   <li>Fix 2: Gnetum 4.8.0 native tiled-blitter double-wrap avoidance, adaptive wake-up/sleep,
 *       composite pipeline telemetry counters, and Sodium {@code VertexBufferWriter} bounds scan.</li>
 *   <li>Fix 3: {@code smoothskies} {@code vec4(clampedPosition, 1.0)} shader patching + SPIR-V
 *       validation, safe {@code PolydiumSkyFarPlaneProbe} when absent, and conservative
 *       {@code overflowanimations} reflection-failure takeover guarding {@code planarSkyFog}.</li>
 * </ul>
 */
final class Wave9cVk2GnetumSkyTest {
    private static final int M4_WIDTH = 3428;
    private static final int M4_HEIGHT = 2124;
    private static final int M4_GUI_SCALE = 4;
    private static final Vector4f TRANSPARENT_BLACK = new Vector4f(0.0f, 0.0f, 0.0f, 0.0f);

    private static final String SMOOTH_SKIES_SKY_VSH = """
        #version 330
        #extension GL_ARB_separate_shader_objects : require

        layout(std140) uniform DynamicTransforms {
            mat4 ModelViewMat;
            vec4 ColorModulator;
            vec3 ModelOffset;
            mat4 TextureMat;
        };
        layout(std140) uniform Projection {
            mat4 ProjMat;
        };

        layout(location = 0) in vec3 Position;

        void main() {
            vec3 clampedPosition = vec3(Position.x, max(Position.y, -16.0), Position.z);
            gl_Position = ProjMat * ModelViewMat * vec4(clampedPosition, 1.0);
        }
        """;

    private static final String BRANCHED_SKY_VSH = """
        #version 330
        #extension GL_ARB_separate_shader_objects : require

        layout(std140) uniform DynamicTransforms {
            mat4 ModelViewMat;
            vec4 ColorModulator;
            vec3 ModelOffset;
            mat4 TextureMat;
        };
        layout(std140) uniform Projection {
            mat4 ProjMat;
        };

        layout(location = 0) in vec3 Position;

        void main() {
            vec3 clampedPosition = Position;
            if (Position.y < 0.0) {
                gl_Position = ProjMat * ModelViewMat * vec4(clampedPosition, 1.0);
            } else {
                gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
            }
        }
        """;

    @TempDir
    Path tempDir;

    private RenderPipeline gnetumFastBlit;
    private RenderPipeline gnetumBlit;
    private RenderPipeline gnetumQuadFastBlit;
    private RenderPipeline gnetumQuadBlit;
    private RenderPipeline standardGuiQuadPipeline;

    @BeforeEach
    void setUp() {
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
        ShaderPackCompatGuard.resetForTesting();
        DeferredSkyController.resetForTesting();
        GnetumSparseCompositeController.resetForTesting();
        GnetumSparseConfig.setMasterActiveOverrideForTesting(true);

        gnetumFastBlit = stubPipeline("gnetum", "fast_blit_pipeline", PrimitiveTopology.TRIANGLES);
        gnetumBlit = stubPipeline("gnetum", "blit_pipeline", PrimitiveTopology.TRIANGLES);
        gnetumQuadFastBlit = stubPipeline("gnetum", "quad_fast_blit_pipeline", PrimitiveTopology.QUADS);
        gnetumQuadBlit = stubPipeline("gnetum", "quad_blit_pipeline", PrimitiveTopology.QUADS);
        standardGuiQuadPipeline = stubPipeline("minecraft", "pipeline/gui_textured", PrimitiveTopology.QUADS);
    }

    @AfterEach
    void tearDown() {
        DeferredSkyController.resetForTesting();
        GnetumSparseCompositeController.resetForTesting();
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
        ShaderPackCompatGuard.resetForTesting();
    }

    // =========================================================================
    // Fix 2: Gnetum double-wrap avoidance, telemetry, and VertexBufferWriter
    // =========================================================================

    @Test
    void gnetumNativeTiledBlitterSkipsDoubleWrappingAndCountsPipelines() {
        GnetumSparseCompositeController.setNativeTiledBlitterPresentForTesting(true);
        GnetumSparseCompositeController.setQuadPipelinesForTesting(gnetumQuadFastBlit, gnetumQuadBlit);

        StubGpuTexture tex = new StubGpuTexture("gnetum_back / Color", M4_WIDTH, M4_HEIGHT);
        GnetumSparseCompositeController.onClearColor(tex, TRANSPARENT_BLACK);

        // Under Gnetum 4.8.0 native TiledRenderState, beginGuiRender must NOT arm tracking
        // (eliminating double VertexConsumer wrapping on every HUD refresh).
        assertTrue(GnetumSparseCompositeController.shouldSkipVertexWrapping());
        GnetumSparseCompositeController.beginGuiRender(tex, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertFalse(GnetumSparseCompositeController.isTrackingActive(),
                "Double-wrapping must stay disabled when Gnetum native TiledRenderState is active");
        GnetumSparseCompositeController.endGuiRender();

        // QUAD_FAST_BLIT and QUAD_BLIT pass straight through while incrementing exact counters.
        GuiElementRenderState quadFastElem = stubBlitElement(gnetumQuadFastBlit, tex);
        GuiElementRenderState quadElem = stubBlitElement(gnetumQuadBlit, tex);
        var r1 = GnetumSparseCompositeController.evaluateComposite(
                quadFastElem, false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        var r2 = GnetumSparseCompositeController.evaluateComposite(
                quadElem, false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertFalse(r1.replaced());
        assertSame(quadFastElem, r1.state());
        assertEquals(GnetumSparseCompositeController.FallbackReason.NATIVE_TILED_ACTIVE, r1.fallbackReason());
        assertFalse(r2.replaced());
        assertSame(quadElem, r2.state());
        assertEquals(1L, GnetumSparseCompositeController.quadFastBlitCount());
        assertEquals(1L, GnetumSparseCompositeController.quadBlitCount());
        assertEquals(2L, GnetumSparseCompositeController.nativeTiledPassthroughs());
        assertEquals(0L, GnetumSparseCompositeController.fastBlitCount());

        // Adaptive wake-up: if Gnetum ever emits FAST_BLIT (e.g. markAllTiles()), Borealium arms tracking.
        var rFastInitial = GnetumSparseCompositeController.evaluateComposite(
                stubBlitElement(gnetumFastBlit, tex), false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertFalse(rFastInitial.replaced());
        assertEquals(1L, GnetumSparseCompositeController.fastBlitCount());
        assertFalse(GnetumSparseCompositeController.shouldSkipVertexWrapping(),
                "Observing FAST_BLIT must wake up Borealium sparse tracking");

        // Next clean transparent clear + HUD draw now tracks and replaces FAST_BLIT sparsely!
        GnetumSparseCompositeController.onClearColor(tex, TRANSPARENT_BLACK);
        GnetumSparseCompositeController.beginGuiRender(tex, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertTrue(GnetumSparseCompositeController.isTrackingActive());
        GuiElementRenderState hudQuad = new StubElement(standardGuiQuadPipeline, null, null, vc -> {
            vc.addVertex(337.5f, 509.0f, 0.0f).setUv(0f, 0f);
            vc.addVertex(337.5f, 531.0f, 0.0f).setUv(0f, 1f);
            vc.addVertex(519.5f, 531.0f, 0.0f).setUv(1f, 1f);
            vc.addVertex(519.5f, 509.0f, 0.0f).setUv(1f, 0f);
        });
        VertexConsumer wrapped = GnetumSparseCompositeController.beginTrackingElement(new NoopVertexConsumer(), hudQuad);
        hudQuad.buildVertices(wrapped);
        GnetumSparseCompositeController.endTrackingElement();
        GnetumSparseCompositeController.endGuiRender();

        var rFastReplaced = GnetumSparseCompositeController.evaluateComposite(
                stubBlitElement(gnetumFastBlit, tex), false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertTrue(rFastReplaced.replaced(), "Woken-up tracking must sparsely replace FAST_BLIT");
        assertEquals(1L, GnetumSparseCompositeController.sparseReplacements());
        assertEquals(2L, GnetumSparseCompositeController.fastBlitCount());

        // Adaptive sleep: sustained native QUAD_FAST_BLIT disengages double-wrapping again.
        for (int i = 0; i < GnetumSparseCompositeController.NATIVE_TILED_QUIET_DRAWS; i++) {
            GnetumSparseCompositeController.evaluateComposite(
                    quadFastElem, false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        }
        assertTrue(GnetumSparseCompositeController.shouldSkipVertexWrapping(),
                "Sustained QUAD_FAST_BLIT must disengage double-wrapping again");

        String summary = GnetumSparseCompositeController.formatBenchTelemetrySummary();
        assertTrue(summary.contains("fastBlit=2"));
        assertTrue(summary.contains("quadFastBlit=" + (1 + GnetumSparseCompositeController.NATIVE_TILED_QUIET_DRAWS)));
        assertTrue(summary.contains("quadBlit=1"));
        assertTrue(summary.contains("sparseReplaced=1"));
        assertTrue(summary.contains("doubleWrapAvoided=true"));
    }

    @Test
    void gnetumVertexWriterBridgeScansOffHeapPositionsAndGatesMixinOnGnetumPlusSodium() {
        String mixin = "org.aurora.borealium.mixin.renderopt.GnetumTileTrackingVertexConsumerMixin";
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, Set.<String>of()::contains));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, Set.of(BorealiumMixinPlugin.GNETUM_MOD_ID)::contains));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, Set.of(BorealiumMixinPlugin.SODIUM_MOD_ID)::contains));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(
                mixin, Set.of(BorealiumMixinPlugin.GNETUM_MOD_ID, BorealiumMixinPlugin.SODIUM_MOD_ID)::contains));

        VertexFormat fmt = DefaultVertexFormat.POSITION_TEX;
        assertEquals(0, GnetumVertexWriterBridge.findPositionOffset(fmt));
        assertEquals(-1, GnetumVertexWriterBridge.findPositionOffset(null));

        int stride = fmt.getVertexSize();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long ptr = stack.nmalloc(stride * 4);
            float[][] coords = {
                {12.5f, 20.0f, 0.0f},
                {12.5f, 44.25f, 0.0f},
                {194.5f, 44.25f, 0.0f},
                {194.5f, 20.0f, 0.0f}
            };
            for (int i = 0; i < 4; i++) {
                long base = ptr + (long) i * stride;
                MemoryUtil.memPutFloat(base, coords[i][0]);
                MemoryUtil.memPutFloat(base + 4L, coords[i][1]);
                MemoryUtil.memPutFloat(base + 8L, coords[i][2]);
            }
            float[] bounds = {
                Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY,
                Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY
            };
            assertTrue(GnetumVertexWriterBridge.scanBounds(ptr, 4, fmt, bounds));
            assertEquals(12.5f, bounds[0], 1e-6f);
            assertEquals(20.0f, bounds[1], 1e-6f);
            assertEquals(194.5f, bounds[2], 1e-6f);
            assertEquals(44.25f, bounds[3], 1e-6f);

            // Missing format / null ptr falls back conservatively to full bounds.
            float[] fallbackBounds = {
                Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY,
                Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY
            };
            assertFalse(GnetumVertexWriterBridge.scanBounds(0L, 4, fmt, fallbackBounds));
            assertEquals(0.0f, fallbackBounds[0], 1e-6f);
            assertEquals(GnetumVertexWriterBridge.FALLBACK_MAX_COORD, fallbackBounds[2], 1e-6f);
        }
    }

    // =========================================================================
    // Fix 3: smoothskies clampedPosition shader patch + Polydium SkyFarPlane probe
    // =========================================================================

    @Test
    void smoothSkiesClampedPositionAndBranchedSkyShadersPatchAndValidateForVulkanAndOpenGl() throws Exception {
        ShaderDefines farPlaneDefines = ShaderDefines.builder()
                .define(DeferredSkyShaderPatcher.DEFINE_SKY_FAR_PLANE)
                .build();

        assertTrue(DeferredSkyShaderPatcher.hasSmoothSkiesClampedPosition(SMOOTH_SKIES_SKY_VSH));

        // Untouched without DEFINE_SKY_FAR_PLANE
        assertEquals(SMOOTH_SKIES_SKY_VSH, DeferredSkyShaderPatcher.patchVertexShader(
                "minecraft:core/sky", ShaderType.VERTEX, SMOOTH_SKIES_SKY_VSH, ShaderDefines.EMPTY));

        // SmoothSkies clampedPosition patch + glslc + spirv-val (Vulkan & OpenGL)
        String patchedSmooth = Shader2PipelineCoordinator.transformShader(
                "minecraft:core/sky", SMOOTH_SKIES_SKY_VSH, ShaderType.VERTEX, farPlaneDefines);
        assertTrue(patchedSmooth.contains("vec4(clampedPosition, 1.0)"));
        assertTrue(patchedSmooth.contains(DeferredSkyShaderPatcher.CLAMP_MARKER));
        assertTrue(patchedSmooth.contains("gl_Position.z = 0.0;"));
        assertTrue(patchedSmooth.contains("gl_Position.z = -gl_Position.w;"));
        compileAndValidateBothDepthModes("smoothskies_sky", patchedSmooth);

        // Branched gl_Position assignment clamps after if/else (before main() closing brace) so BOTH branches clamp!
        String patchedBranched = DeferredSkyShaderPatcher.patchVertexShader(
                "minecraft:core/sky", ShaderType.VERTEX, BRANCHED_SKY_VSH, farPlaneDefines);
        assertTrue(patchedBranched.contains(DeferredSkyShaderPatcher.CLAMP_MARKER));
        int elseCloseIdx = patchedBranched.lastIndexOf("vec4(Position, 1.0);");
        int clampIdx = patchedBranched.indexOf(DeferredSkyShaderPatcher.CLAMP_MARKER);
        assertTrue(clampIdx > elseCloseIdx, "Clamp must appear after both if/else branches");
        // Verify clamp sits outside the else block (closing '}' of else comes before CLAMP_MARKER)
        assertTrue(patchedBranched.substring(elseCloseIdx, clampIdx).contains("}"),
                "Clamp must run after the closing brace of the if/else block");
        compileAndValidateBothDepthModes("branched_sky", patchedBranched);
    }

    @Test
    void polydiumSkyFarPlaneProbeIsSafeWhenAbsentAndGuardsOverflowTakeover() {
        // 1. Safe probe when Polydium and OverflowAnimations are absent from classpath.
        PolydiumSkyFarPlaneProbe.Snapshot absent = PolydiumSkyFarPlaneProbe.capture();
        assertFalse(absent.polydiumPresent());
        assertFalse(absent.polydiumHasDeferred());
        assertEquals(PlanarSkyFogState.NOT_LOADED, absent.overflowPlanarSkyFogState());
        assertFalse(PolydiumSkyFarPlaneProbe.shouldBorealiumTakeOverFromPolydium(absent));

        // 2. When Polydium SkyFarPlane IS active: no takeover, zero double-deferral.
        PolydiumSkyFarPlaneProbe.Snapshot polydiumActive = new PolydiumSkyFarPlaneProbe.Snapshot(
                true, true, true, true, false, false, false, true, true, false, PlanarSkyFogState.CONFIRMED_OFF);
        assertFalse(PolydiumSkyFarPlaneProbe.shouldBorealiumTakeOverFromPolydium(polydiumActive));

        // 3. When Polydium is blocked by overflowanimations reflection failure AND planarSkyFog is CONFIRMED_OFF:
        //    Borealium safely takes over deferred sky (with skyboxify + smoothskies support)!
        PolydiumSkyFarPlaneProbe.Snapshot overflowReflBlockedOff = new PolydiumSkyFarPlaneProbe.Snapshot(
                true, false, true, true, true, true, false, true, true, false, PlanarSkyFogState.CONFIRMED_OFF);
        assertTrue(PolydiumSkyFarPlaneProbe.shouldBorealiumTakeOverFromPolydium(overflowReflBlockedOff));
        assertTrue(PolydiumSkyFarPlaneProbe.formatDiagnostic(overflowReflBlockedOff, true)
                .contains("borealiumTakeover=true"));

        // Verify DeferredSkyController.probePolydiumAfterSkyPass activates takeover cleanly:
        PolydiumSkyFarPlaneProbe.setSnapshotOverrideForTesting(overflowReflBlockedOff);
        PolydiumSkyFarPlaneProbe.setOverflowStateOverrideForTesting(PlanarSkyFogState.CONFIRMED_OFF);
        assertFalse(DeferredSkyController.canDefer(DimensionType.Skybox.OVERWORLD, false, true, true),
                "Before probe, Polydium owns non-OIT deferred sky");
        SkyRenderState overworldSky = new SkyRenderState();
        overworldSky.skybox = DimensionType.Skybox.OVERWORLD;
        DeferredSkyController.probePolydiumAfterSkyPass(null, overworldSky);
        assertTrue(DeferredSkyController.isPolydiumSkyProbed());
        assertTrue(DeferredSkyController.isPolydiumOverflowTakeoverActive());
        assertTrue(DeferredSkyController.canDefer(DimensionType.Skybox.OVERWORLD, false, true, true),
                "After confirmed overflowanimations reflection block with planarSkyFog OFF, Borealium takes over");

        // 4. If planarSkyFog is ENABLED_OR_UNKNOWN: NEVER take over and NEVER defer!
        DeferredSkyController.resetForTesting();
        PolydiumSkyFarPlaneProbe.Snapshot overflowPlanarOn = new PolydiumSkyFarPlaneProbe.Snapshot(
                true, false, true, true, true, true, false, true, true, false, PlanarSkyFogState.ENABLED_OR_UNKNOWN);
        assertFalse(PolydiumSkyFarPlaneProbe.shouldBorealiumTakeOverFromPolydium(overflowPlanarOn));
        PolydiumSkyFarPlaneProbe.setSnapshotOverrideForTesting(overflowPlanarOn);
        PolydiumSkyFarPlaneProbe.setOverflowStateOverrideForTesting(PlanarSkyFogState.ENABLED_OR_UNKNOWN);
        DeferredSkyController.probePolydiumAfterSkyPass(null, overworldSky);
        assertFalse(DeferredSkyController.isPolydiumOverflowTakeoverActive());
        assertFalse(DeferredSkyController.canDefer(DimensionType.Skybox.OVERWORLD, false, true, true));
        assertFalse(DeferredSkyController.canDefer(DimensionType.Skybox.OVERWORLD, false, true, false),
                "Even standalone, Borealium must stand down when planarSkyFog is enabled or unknown");

        // 5. If user explicitly disabled Polydium deferredSky toggle or skyMod is present: never take over.
        PolydiumSkyFarPlaneProbe.Snapshot userDisabled = new PolydiumSkyFarPlaneProbe.Snapshot(
                true, false, false, true, true, true, false, true, true, false, PlanarSkyFogState.CONFIRMED_OFF);
        assertFalse(PolydiumSkyFarPlaneProbe.shouldBorealiumTakeOverFromPolydium(userDisabled));
        PolydiumSkyFarPlaneProbe.Snapshot skyModPresent = new PolydiumSkyFarPlaneProbe.Snapshot(
                true, false, true, true, true, true, false, true, true, true, PlanarSkyFogState.CONFIRMED_OFF);
        assertFalse(PolydiumSkyFarPlaneProbe.shouldBorealiumTakeOverFromPolydium(skyModPresent));
    }

    @Test
    void benchTelemetryFirstExternalStackFrameSkipsInternalFrames() {
        StackTraceElement[] stack = {
            new StackTraceElement("java.lang.Thread", "getStackTrace", "Thread.java", 1600),
            new StackTraceElement("org.aurora.borealium.vk2.DirectSwapchain", "report", "DirectSwapchain.java", 400),
            new StackTraceElement("com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder", "x", "V.java", 10),
            new StackTraceElement("com.example.blurmod.BlurRenderer", "renderBlur", "BlurRenderer.java", 88),
            new StackTraceElement("net.minecraft.client.renderer.GameRenderer", "render", "GameRenderer.java", 500)
        };
        assertEquals("com.example.blurmod.BlurRenderer#renderBlur:88",
                BenchTelemetry.firstExternalStackFrame(stack));
        assertEquals("unknown", BenchTelemetry.firstExternalStackFrame(null));
    }

    // ---- Helpers ----

    private void compileAndValidateBothDepthModes(String name, String glsl) throws Exception {
        Path vshFile = Files.writeString(tempDir.resolve(name + ".vert"), glsl, StandardCharsets.UTF_8);

        Path vkSpv = tempDir.resolve(name + ".vk.vert.spv");
        runCmd(List.of(
                "glslc", "--target-env=vulkan1.2", "-fauto-bind-uniforms", "-O", "-Werror",
                "-DRENDERPEARL_DEPTH_IS_ZERO_TO_ONE",
                "-D" + DeferredSkyShaderPatcher.DEFINE_SKY_FAR_PLANE,
                "-o", vkSpv.toString(), vshFile.toString()));
        runCmd(List.of("spirv-val", "--target-env", "vulkan1.2", vkSpv.toString()));

        Path glSpv = tempDir.resolve(name + ".gl.vert.spv");
        runCmd(List.of(
                "glslc", "--target-env=vulkan1.2", "-fauto-bind-uniforms", "-O", "-Werror",
                "-D" + DeferredSkyShaderPatcher.DEFINE_SKY_FAR_PLANE,
                "-o", glSpv.toString(), vshFile.toString()));
        runCmd(List.of("spirv-val", "--target-env", "vulkan1.2", glSpv.toString()));
    }

    private static String runCmd(List<String> cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        if (code != 0) {
            fail("Command failed (exit " + code + "): " + String.join(" ", cmd) + "\n" + output);
        }
        return output;
    }

    private static GuiElementRenderState stubBlitElement(RenderPipeline pipeline, StubGpuTexture tex) {
        TextureSetup setup = TextureSetup.singleTexture(new StubGpuTextureView(tex), null);
        return new StubElement(pipeline, setup, null, vc -> {});
    }

    private static RenderPipeline stubPipeline(String namespace, String path, PrimitiveTopology topology) {
        return new StubRenderPipeline(
                Identifier.fromNamespaceAndPath(namespace, path),
                topology,
                DefaultVertexFormat.POSITION_TEX);
    }

    private static final class StubRenderPipeline extends RenderPipeline {
        StubRenderPipeline(Identifier location, PrimitiveTopology topology, VertexFormat format) {
            super(
                    location,
                    new EnumMap<>(ShaderType.class),
                    null,
                    List.of(),
                    new ColorTargetState[0],
                    DepthStencilState.DEFAULT,
                    PolygonMode.FILL,
                    false,
                    new VertexFormat[] {format},
                    topology,
                    0,
                    0);
        }
    }

    private static final class StubGpuTexture implements GpuTexture {
        private final String label;
        private final int width;
        private final int height;
        private boolean closed;

        StubGpuTexture(String label, int width, int height) {
            this.label = label;
            this.width = width;
            this.height = height;
        }

        @Override public int getWidth(int mipLevel) { return Math.max(1, width >> mipLevel); }
        @Override public int getHeight(int mipLevel) { return Math.max(1, height >> mipLevel); }
        @Override public int getDepthOrLayers() { return 1; }
        @Override public int getMipLevels() { return 1; }
        @Override public GpuFormat getFormat() { return GpuFormat.RGBA8_UNORM; }
        @Override public int usage() { return 0; }
        @Override public String getLabel() { return label; }
        @Override public boolean isClosed() { return closed; }
        @Override public void close() { closed = true; }
    }

    private static final class StubGpuTextureView implements GpuTextureView {
        private final GpuTexture texture;
        StubGpuTextureView(GpuTexture texture) { this.texture = texture; }
        @Override public GpuTexture texture() { return texture; }
        @Override public int baseMipLevel() { return 0; }
        @Override public int mipLevels() { return 1; }
        @Override public int getWidth(int mipLevel) { return texture.getWidth(mipLevel); }
        @Override public int getHeight(int mipLevel) { return texture.getHeight(mipLevel); }
        @Override public boolean isClosed() { return texture.isClosed(); }
        @Override public void close() {}
    }

    private record StubElement(
            RenderPipeline pipeline,
            TextureSetup textureSetup,
            ScreenRectangle scissorArea,
            java.util.function.Consumer<VertexConsumer> builder
    ) implements GuiElementRenderState {
        @Override
        public void buildVertices(VertexConsumer consumer) {
            builder.accept(consumer);
        }

        @Override
        public ScreenRectangle bounds() {
            return null;
        }
    }

    private static final class NoopVertexConsumer implements VertexConsumer {
        @Override public VertexConsumer addVertex(float x, float y, float z) { return this; }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { return this; }
        @Override public VertexConsumer setColor(int color) { return this; }
        @Override public VertexConsumer setUv(float u, float v) { return this; }
        @Override public VertexConsumer setUv1(int u, int v) { return this; }
        @Override public VertexConsumer setUv2(int u, int v) { return this; }
        @Override public VertexConsumer setUv3(float u, float v) { return this; }
        @Override public VertexConsumer setNormal(float x, float y, float z) { return this; }
        @Override public VertexConsumer setLineWidth(float width) { return this; }
    }
}
