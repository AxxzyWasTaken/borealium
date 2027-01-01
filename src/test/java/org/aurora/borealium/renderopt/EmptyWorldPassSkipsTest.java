package org.aurora.borealium.renderopt;

import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.ParticleGroupRenderState;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import net.minecraft.client.renderer.state.level.WorldBorderRenderState;
import org.aurora.borealium.compat.BorealiumMixinPlugin;
import org.aurora.borealium.shader2.ShaderPackCompatGuard;
import org.joml.Vector4f;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for Wave 8E visually-lossless empty world render pass skips:
 * clear weather, invisible world border, empty particles, daytime sky stars/sunrise,
 * kill-switch gating, and MixinPlugin compatibility.
 */
final class EmptyWorldPassSkipsTest {

    private static ShaderPackCompatGuard.Probe probe(boolean irisPackActive) {
        return new ShaderPackCompatGuard.Probe() {
            @Override public boolean isIrisLoaded() { return irisPackActive; }
            @Override public boolean isIrisPackActive() { return irisPackActive; }
            @Override public boolean isVitrailLoaded() { return false; }
            @Override public boolean isVitrailPackActive() { return false; }
        };
    }

    @BeforeEach
    void setUp() {
        EmptyWorldPassSkips.resetForTesting();
        EmptyWorldPassSkips.setConfiguredForTesting(Boolean.TRUE);
        EmptyWorldPassSkips.setEnabledForTesting(Boolean.TRUE);
        ShaderPackCompatGuard.setProbeForTesting(probe(false));
    }

    @AfterEach
    void tearDown() {
        ShaderPackCompatGuard.resetForTesting();
        EmptyWorldPassSkips.resetForTesting();
    }

    @Test
    void propertyParsingDefaultsToTrueAndRespectsExplicitFalse() {
        assertTrue(EmptyWorldPassSkips.parseConfiguredProperty(null));
        assertTrue(EmptyWorldPassSkips.parseConfiguredProperty(""));
        assertTrue(EmptyWorldPassSkips.parseConfiguredProperty("   "));
        assertTrue(EmptyWorldPassSkips.parseConfiguredProperty("true"));
        assertTrue(EmptyWorldPassSkips.parseConfiguredProperty("TRUE"));
        assertFalse(EmptyWorldPassSkips.parseConfiguredProperty("false"));
        assertFalse(EmptyWorldPassSkips.parseConfiguredProperty("FALSE"));
        assertFalse(EmptyWorldPassSkips.parseConfiguredProperty("0"));
    }

    @Test
    void clearWeatherSkipsOnlyWhenBothRainAndSnowColumnsAreEmpty() {
        WeatherRenderState clear = new WeatherRenderState();
        assertTrue(EmptyWorldPassSkips.isWeatherEmpty(clear));
        assertTrue(EmptyWorldPassSkips.shouldSkipWeather(clear, true));
        assertEquals(1L, EmptyWorldPassSkips.weatherSkipped());

        // Desert biome with active rain intensity > 0 but zero local columns: still pixel-exact empty
        clear.intensity = 1.0f;
        assertTrue(EmptyWorldPassSkips.isWeatherEmpty(clear));
        assertTrue(EmptyWorldPassSkips.shouldSkipWeather(clear, true));
        assertEquals(2L, EmptyWorldPassSkips.weatherSkipped());

        // Raining: never skip
        WeatherRenderState raining = new WeatherRenderState();
        raining.rainColumns.add(new WeatherEffectRenderer.ColumnInstance(0, 0, 64, 128, 0.0f, 0.0f, 0xF000F0));
        assertFalse(EmptyWorldPassSkips.isWeatherEmpty(raining));
        assertFalse(EmptyWorldPassSkips.shouldSkipWeather(raining, true));

        // Snowing: never skip
        WeatherRenderState snowing = new WeatherRenderState();
        snowing.snowColumns.add(new WeatherEffectRenderer.ColumnInstance(4, -2, 70, 120, 0.5f, 0.25f, 0xF000F0));
        assertFalse(EmptyWorldPassSkips.isWeatherEmpty(snowing));
        assertFalse(EmptyWorldPassSkips.shouldSkipWeather(snowing, true));

        // Both raining and snowing: never skip
        WeatherRenderState mixed = new WeatherRenderState();
        mixed.rainColumns.add(new WeatherEffectRenderer.ColumnInstance(1, 1, 64, 128, 0.0f, 0.0f, 0xF000F0));
        mixed.snowColumns.add(new WeatherEffectRenderer.ColumnInstance(2, 2, 64, 128, 0.0f, 0.0f, 0xF000F0));
        assertFalse(EmptyWorldPassSkips.isWeatherEmpty(mixed));
        assertFalse(EmptyWorldPassSkips.shouldSkipWeather(mixed, true));

        // Null state is conservatively not skipped
        assertFalse(EmptyWorldPassSkips.isWeatherEmpty(null));
        assertFalse(EmptyWorldPassSkips.shouldSkipWeather(null, true));
        assertEquals(2L, EmptyWorldPassSkips.weatherSkipped());
    }

    @Test
    void worldBorderSkipsZeroAlphaAndAllFacesOutOfViewDistanceAndPreservesVisibleBorder() {
        WorldBorderRenderState border = new WorldBorderRenderState();
        border.minX = -1000.0;
        border.maxX = 1000.0;
        border.minZ = -1000.0;
        border.maxZ = 1000.0;

        // Alpha == 0.0 -> invisible
        border.alpha = 0.0;
        assertTrue(EmptyWorldPassSkips.isWorldBorderInvisible(border));
        assertTrue(EmptyWorldPassSkips.shouldSkipWorldBorderPrepare(border));
        assertTrue(EmptyWorldPassSkips.shouldSkipWorldBorderRender(border, 0.0, 0.0, 192.0));
        assertEquals(1L, EmptyWorldPassSkips.worldBorderSkipped());

        // Negative or NaN alpha -> invisible
        border.alpha = -0.01;
        assertTrue(EmptyWorldPassSkips.isWorldBorderInvisible(border));
        border.alpha = Double.NaN;
        assertTrue(EmptyWorldPassSkips.isWorldBorderInvisible(border));

        // Visible alpha AND near east border (distance 20 < 192) -> MUST NOT skip
        border.alpha = 0.35;
        assertFalse(EmptyWorldPassSkips.isWorldBorderInvisible(border));
        assertFalse(EmptyWorldPassSkips.shouldSkipWorldBorderPrepare(border));
        assertFalse(EmptyWorldPassSkips.shouldSkipWorldBorderRender(border, 980.0, 0.0, 192.0));

        // Visible alpha AND camera outside border (negative distance < 192) -> MUST NOT skip
        assertFalse(EmptyWorldPassSkips.shouldSkipWorldBorderRender(border, 1010.0, 0.0, 192.0));

        // Visible alpha BUT all four border faces are >= viewDistance (1000 >= 192) -> zero quads emitted
        assertTrue(EmptyWorldPassSkips.isWorldBorderInvisible(border, 0.0, 0.0, 192.0));
        assertTrue(EmptyWorldPassSkips.shouldSkipWorldBorderRender(border, 0.0, 0.0, 192.0));
        assertEquals(2L, EmptyWorldPassSkips.worldBorderSkipped());

        // Null state is conservatively not skipped
        assertFalse(EmptyWorldPassSkips.isWorldBorderInvisible(null));
        assertFalse(EmptyWorldPassSkips.isWorldBorderInvisible(null, 0.0, 0.0, 192.0));
    }

    @Test
    void emptyParticlesSkipSubmitAndPrepareWhilePreservingNonEmptyAndCustomGroups() {
        // Empty list skips submit
        assertTrue(EmptyWorldPassSkips.areParticlesEmpty(List.of()));
        assertTrue(EmptyWorldPassSkips.shouldSkipParticleSubmit(List.of()));
        assertEquals(1L, EmptyWorldPassSkips.particlesSubmitSkipped());

        // List containing only an empty QuadParticleRenderState (e.g. all frustum-culled) skips submit
        QuadParticleRenderState emptyQuad = new QuadParticleRenderState();
        assertTrue(emptyQuad.isEmpty());
        assertTrue(EmptyWorldPassSkips.areParticlesEmpty(List.of(emptyQuad)));
        assertTrue(EmptyWorldPassSkips.shouldSkipParticleSubmit(List.of(emptyQuad)));
        assertEquals(2L, EmptyWorldPassSkips.particlesSubmitSkipped());

        // QuadParticleRenderState with a live particle -> MUST NOT skip
        QuadParticleRenderState liveQuad = new QuadParticleRenderState();
        liveQuad.add(SingleQuadParticle.Layer.OPAQUE, 1f, 2f, 3f, 0f, 0f, 0f, 1f, 0.25f, 0f, 1f, 0f, 1f, 0xFFFFFFFF, 0xF000F0);
        assertFalse(liveQuad.isEmpty());
        assertFalse(EmptyWorldPassSkips.areParticlesEmpty(List.of(liveQuad)));
        assertFalse(EmptyWorldPassSkips.shouldSkipParticleSubmit(List.of(liveQuad)));

        // Non-quad custom ParticleGroupRenderState -> conservatively MUST NOT skip
        ParticleGroupRenderState customGroup = new ParticleGroupRenderState() {
            @Override
            public void submit(SubmitNodeCollector collector, CameraRenderState cameraRenderState) {
            }
        };
        List<ParticleGroupRenderState> mixed = new ArrayList<>();
        mixed.add(emptyQuad);
        mixed.add(customGroup);
        assertFalse(EmptyWorldPassSkips.areParticlesEmpty(mixed));
        assertFalse(EmptyWorldPassSkips.shouldSkipParticleSubmit(mixed));

        // QuadParticleFeatureRenderer.finishPrepare skip: empty groups skip, non-empty preserve
        assertTrue(EmptyWorldPassSkips.isPreparedParticleGroupListEmpty(List.of()));
        assertTrue(EmptyWorldPassSkips.shouldSkipEmptyParticlePrepare(List.of()));
        assertEquals(1L, EmptyWorldPassSkips.particlesPrepareSkipped());

        assertFalse(EmptyWorldPassSkips.isPreparedParticleGroupListEmpty(List.of(new Object())));
        assertFalse(EmptyWorldPassSkips.shouldSkipEmptyParticlePrepare(List.of(new Object())));
        assertEquals(1L, EmptyWorldPassSkips.particlesPrepareSkipped());
    }

    @Test
    void daytimeSkyStarsAndSunriseSkipOnlyWhenInvisible() {
        // Stars: <= 0.0f or NaN skip; any positive brightness preserves stars
        assertTrue(EmptyWorldPassSkips.isStarBrightnessInvisible(0.0f));
        assertTrue(EmptyWorldPassSkips.isStarBrightnessInvisible(-0.1f));
        assertTrue(EmptyWorldPassSkips.isStarBrightnessInvisible(Float.NaN));
        assertTrue(EmptyWorldPassSkips.shouldSkipStars(0.0f));
        assertEquals(1L, EmptyWorldPassSkips.skyStarsSkipped());

        assertFalse(EmptyWorldPassSkips.isStarBrightnessInvisible(0.0001f));
        assertFalse(EmptyWorldPassSkips.isStarBrightnessInvisible(0.5f));
        assertFalse(EmptyWorldPassSkips.shouldSkipStars(0.25f));
        assertEquals(1L, EmptyWorldPassSkips.skyStarsSkipped());

        // Sunrise/sunset: null, alpha == 0, alpha <= 0.001f, or NaN skip; > 0.001f preserves
        assertTrue(EmptyWorldPassSkips.isSunriseColorInvisible(null));
        assertTrue(EmptyWorldPassSkips.isSunriseColorInvisible(new Vector4f(1.0f, 0.5f, 0.2f, 0.0f)));
        assertTrue(EmptyWorldPassSkips.isSunriseColorInvisible(new Vector4f(1.0f, 0.5f, 0.2f, 0.001f)));
        assertTrue(EmptyWorldPassSkips.isSunriseColorInvisible(new Vector4f(1.0f, 0.5f, 0.2f, -0.5f)));
        assertTrue(EmptyWorldPassSkips.isSunriseColorInvisible(new Vector4f(1.0f, 0.5f, 0.2f, Float.NaN)));
        assertTrue(EmptyWorldPassSkips.shouldSkipSunrise(new Vector4f(1.0f, 0.5f, 0.2f, 0.0f)));
        assertEquals(1L, EmptyWorldPassSkips.skySunriseSkipped());

        assertFalse(EmptyWorldPassSkips.isSunriseColorInvisible(new Vector4f(1.0f, 0.5f, 0.2f, 0.002f)));
        assertFalse(EmptyWorldPassSkips.isSunriseColorInvisible(new Vector4f(1.0f, 0.4f, 0.1f, 0.8f)));
        assertFalse(EmptyWorldPassSkips.shouldSkipSunrise(new Vector4f(1.0f, 0.4f, 0.1f, 0.8f)));
        assertEquals(1L, EmptyWorldPassSkips.skySunriseSkipped());
    }

    @Test
    void killSwitchMasterToggleAndShaderPackGuardDisableAllSkips() {
        WeatherRenderState clear = new WeatherRenderState();
        WorldBorderRenderState invisibleBorder = new WorldBorderRenderState();
        invisibleBorder.alpha = 0.0;
        Vector4f zeroSunrise = new Vector4f(0f, 0f, 0f, 0f);

        // -Dborealium.skipEmptyWorldPasses=false
        EmptyWorldPassSkips.setConfiguredForTesting(Boolean.FALSE);
        assertFalse(EmptyWorldPassSkips.shouldSkipWeather(clear, true));
        assertFalse(EmptyWorldPassSkips.shouldSkipWorldBorderPrepare(invisibleBorder));
        assertFalse(EmptyWorldPassSkips.shouldSkipWorldBorderRender(invisibleBorder, 0, 0, 192));
        assertFalse(EmptyWorldPassSkips.shouldSkipParticleSubmit(List.of()));
        assertFalse(EmptyWorldPassSkips.shouldSkipEmptyParticlePrepare(List.of()));
        assertFalse(EmptyWorldPassSkips.shouldSkipStars(0.0f));
        assertFalse(EmptyWorldPassSkips.shouldSkipSunrise(zeroSunrise));
        assertEquals("emptyWorldSkips=off", EmptyWorldPassSkips.statusText());

        // Master Borealium toggle off
        EmptyWorldPassSkips.setConfiguredForTesting(Boolean.TRUE);
        EmptyWorldPassSkips.setEnabledForTesting(Boolean.FALSE);
        assertFalse(EmptyWorldPassSkips.shouldSkipWeather(clear, true));
        assertFalse(EmptyWorldPassSkips.shouldSkipParticleSubmit(List.of()));

        // External shader pack active (Iris/Vitrail)
        EmptyWorldPassSkips.setEnabledForTesting(Boolean.TRUE);
        ShaderPackCompatGuard.setProbeForTesting(probe(true));
        assertFalse(EmptyWorldPassSkips.shouldSkipWeather(clear, true));
        assertFalse(EmptyWorldPassSkips.shouldSkipStars(0.0f));
        assertFalse(EmptyWorldPassSkips.shouldSkipSunrise(zeroSunrise));
    }

    @Test
    void newSkipMixinsApplyUnderBothStandaloneAndPolydium() {
        String[] skipMixins = {
                "org.aurora.borealium.mixin.renderopt.WeatherEffectRendererSkipMixin",
                "org.aurora.borealium.mixin.renderopt.WorldBorderRendererSkipMixin",
                "org.aurora.borealium.mixin.renderopt.ParticlesRenderStateSkipMixin",
                "org.aurora.borealium.mixin.renderopt.QuadParticleFeatureRendererEmptySkipMixin",
                "org.aurora.borealium.mixin.renderopt.SkyRendererSkipMixin"
        };
        Set<String> noMods = Set.of();
        Set<String> polydiumAndSodium = Set.of("polydium", "sodium");
        for (String mixin : skipMixins) {
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, noMods::contains),
                    "Vanilla skip mixin must apply standalone: " + mixin);
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, polydiumAndSodium::contains),
                    "Vanilla skip mixin must apply alongside Polydium: " + mixin);
        }
    }

    @Test
    void mc263TargetMethodsAndShadowFieldsMatchExactBytecode() throws IOException {
        ClassNode weather = readClassNode("net/minecraft/client/renderer/WeatherEffectRenderer");
        Set<String> weatherMethods = methodKeys(weather);
        assertTrue(weatherMethods.contains(
                "prepare(Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/client/renderer/state/level/WeatherRenderState;)V"));
        assertTrue(weatherMethods.contains(
                "render(Lnet/minecraft/client/renderer/state/level/WeatherRenderState;Lcom/mojang/renderpearl/api/commands/RenderPass;)V"));
        assertTrue(weatherMethods.contains(
                "renderOit(Lnet/minecraft/client/renderer/oit/OitStage;Lnet/minecraft/client/renderer/state/level/WeatherRenderState;Lcom/mojang/renderpearl/api/commands/RenderPass;)V"));

        ClassNode border = readClassNode("net/minecraft/client/renderer/WorldBorderRenderer");
        Set<String> borderMethods = methodKeys(border);
        assertTrue(borderMethods.contains(
                "prepare(Lnet/minecraft/client/renderer/state/level/WorldBorderRenderState;Lnet/minecraft/world/phys/Vec3;DD)V"));
        assertTrue(borderMethods.contains(
                "render(Lnet/minecraft/client/renderer/state/level/WorldBorderRenderState;Lcom/mojang/renderpearl/api/commands/RenderPass;Lnet/minecraft/world/phys/Vec3;D)V"));
        assertTrue(borderMethods.contains(
                "renderOit(Lnet/minecraft/client/renderer/state/level/WorldBorderRenderState;Lnet/minecraft/world/phys/Vec3;DLnet/minecraft/client/renderer/oit/OitStage;Lcom/mojang/renderpearl/api/commands/RenderPass;)V"));

        ClassNode particles = readClassNode("net/minecraft/client/renderer/state/level/ParticlesRenderState");
        assertTrue(fieldKeys(particles).contains("particles:Ljava/util/List;"));
        assertTrue(methodKeys(particles).contains(
                "submit(Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V"));

        ClassNode quadParticles = readClassNode("net/minecraft/client/renderer/feature/QuadParticleFeatureRenderer");
        assertTrue(fieldKeys(quadParticles).contains("groups:Ljava/util/List;"));
        assertTrue(methodKeys(quadParticles).contains(
                "finishPrepare(Lnet/minecraft/client/renderer/feature/FeatureFrameContext;)V"));

        ClassNode sky = readClassNode("net/minecraft/client/renderer/SkyRenderer");
        Set<String> skyMethods = methodKeys(sky);
        assertTrue(skyMethods.contains(
                "renderStars(Lcom/mojang/renderpearl/api/commands/RenderPass;FLcom/mojang/blaze3d/vertex/PoseStack;)V"));
        assertTrue(skyMethods.contains(
                "renderSunriseAndSunset(Lcom/mojang/renderpearl/api/commands/RenderPass;Lcom/mojang/blaze3d/vertex/PoseStack;FLorg/joml/Vector4fc;)V"));
    }

    private static ClassNode readClassNode(String internalName) throws IOException {
        try (InputStream in = EmptyWorldPassSkipsTest.class.getClassLoader()
                .getResourceAsStream(internalName + ".class")) {
            assertNotNull(in, "MC 26.3 class resource not found: " + internalName);
            ClassNode node = new ClassNode();
            new ClassReader(in).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);
            return node;
        }
    }

    private static Set<String> methodKeys(ClassNode node) {
        return node.methods.stream()
                .map((MethodNode m) -> m.name + m.desc)
                .collect(Collectors.toSet());
    }

    private static Set<String> fieldKeys(ClassNode node) {
        return node.fields.stream()
                .map((FieldNode f) -> f.name + ":" + f.desc)
                .collect(Collectors.toSet());
    }
}
