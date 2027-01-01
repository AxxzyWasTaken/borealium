package org.aurora.borealium.renderopt;

import net.minecraft.util.ARGB;
import net.minecraft.util.Mth;
import org.aurora.borealium.bench.BorealiumBenchmark;
import org.aurora.borealium.compat.BorealiumMixinPlugin;
import org.aurora.borealium.shader2.ShaderPackCompatGuard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for Wave 7B visually-lossless HUD vignette no-op skip ({@link HudVignetteSkip} +
 * {@code HudVignetteMixin}) and {@link BorealiumBenchmark#LEG_BUFFER_CAPACITY}.
 */
final class HudVignetteSkipTest {

    private static final String MIXIN_FQCN = "org.aurora.borealium.mixin.renderopt.HudVignetteMixin";

    @BeforeEach
    void setUp() {
        HudVignetteSkip.resetForTesting();
        ShaderPackCompatGuard.resetForTesting();
    }

    @AfterEach
    void tearDown() {
        HudVignetteSkip.resetForTesting();
        ShaderPackCompatGuard.resetForTesting();
    }

    /**
     * Exact reproduction of MC 26.3 {@code Hud.extractVignette} color math for verifying all
     * daylight, cave, and world-border tint regimes.
     */
    private static int computeVanillaVignetteColor(float vignetteBrightness, float borderWarningFactor) {
        float clampedBrightness = Mth.clamp(vignetteBrightness, 0.0f, 1.0f);
        if (borderWarningFactor > 0.0f) {
            float border = Mth.clamp(borderWarningFactor, 0.0f, 1.0f);
            float r = clampedBrightness * (1.0f - border);
            float gb = clampedBrightness + (1.0f - clampedBrightness) * border;
            return ARGB.colorFromFloat(1.0f, r, gb, gb);
        }
        return ARGB.colorFromFloat(1.0f, clampedBrightness, clampedBrightness, clampedBrightness);
    }

    @Test
    void detectsExactZeroRgbNoOpColorAndSkipsBlit() {
        assertEquals(0xFF000000, HudVignetteSkip.NO_OP_VIGNETTE_COLOR);
        assertEquals(0xFF000000, computeVanillaVignetteColor(0.0f, 0.0f));
        assertTrue(HudVignetteSkip.isNoOpColor(0xFF000000));
        assertTrue(HudVignetteSkip.shouldSkipVignette(true, 0xFF000000));

        // Sub-1-LSB daylight brightness quantizes to 0xFF000000 via ARGB.as8BitChannel (Mth.floor(f * 255))
        int subLsbColor = computeVanillaVignetteColor(0.49f / 255.0f, 0.0f);
        assertEquals(0xFF000000, subLsbColor);
        assertTrue(HudVignetteSkip.shouldSkipVignette(true, subLsbColor));

        // Non-vignette pipeline must never be skipped even when color == 0xFF000000
        assertFalse(HudVignetteSkip.shouldSkipVignette(false, 0xFF000000));
    }

    @Test
    void preservesNonZeroCaveVignetteAcrossAllVisibleLevels() {
        // Exact 1-LSB cave vignette (>= 1/255) must render normally
        int oneLsbCave = computeVanillaVignetteColor(1.0f / 255.0f, 0.0f);
        assertEquals(0xFF010101, oneLsbCave);
        assertFalse(HudVignetteSkip.isNoOpColor(oneLsbCave));
        assertFalse(HudVignetteSkip.shouldSkipVignette(true, oneLsbCave));

        // Typical shaded overhang (sky light 14 -> target ~0.2222) and deep cave (1.0f)
        for (float brightness : new float[] { 1.0f / 255.0f, 0.01f, 0.2222f, 0.5f, 0.85f, 1.0f }) {
            int color = computeVanillaVignetteColor(brightness, 0.0f);
            assertNotEquals(0xFF000000, color, "Expected non-zero cave color for brightness=" + brightness);
            assertFalse(HudVignetteSkip.shouldSkipVignette(true, color),
                    "Non-zero cave vignette MUST render for brightness=" + brightness);
        }

        // Single non-zero channel guards
        assertFalse(HudVignetteSkip.isNoOpColor(0xFF010000));
        assertFalse(HudVignetteSkip.isNoOpColor(0xFF000100));
        assertFalse(HudVignetteSkip.isNoOpColor(0xFF000001));
        assertFalse(HudVignetteSkip.isNoOpColor(0x00000000));
    }

    @Test
    void preservesWorldBorderRedTintEvenInFullDaylight() {
        // World border uses subtractive ONE_MINUS_SRC_COLOR: high G/B subtracts green & blue leaving red
        int minimalBorderInDaylight = computeVanillaVignetteColor(0.0f, 1.0f / 255.0f);
        assertEquals(0xFF000101, minimalBorderInDaylight);
        assertFalse(HudVignetteSkip.isNoOpColor(minimalBorderInDaylight));
        assertFalse(HudVignetteSkip.shouldSkipVignette(true, minimalBorderInDaylight));

        int halfBorderInDaylight = computeVanillaVignetteColor(0.0f, 0.5f);
        assertEquals(0xFF007F7F, halfBorderInDaylight);
        assertFalse(HudVignetteSkip.shouldSkipVignette(true, halfBorderInDaylight));

        int fullBorderInDaylight = computeVanillaVignetteColor(0.0f, 1.0f);
        assertEquals(0xFF00FFFF, fullBorderInDaylight);
        assertFalse(HudVignetteSkip.shouldSkipVignette(true, fullBorderInDaylight));

        // World border combined with cave darkening
        int borderInCave = computeVanillaVignetteColor(0.5f, 0.5f);
        assertNotEquals(0xFF000000, borderInCave);
        assertFalse(HudVignetteSkip.shouldSkipVignette(true, borderInCave));
    }

    @Test
    void snapsDecayingDaylightTailBelowHalfLsbWithoutAffectingCaveFadeIn() {
        float floor = HudVignetteSkip.QUANTIZATION_SNAP_FLOOR;
        assertEquals(0.5f / 255.0f, floor, 1e-9f);

        // Decaying below 0.5/255 snaps cleanly to 0.0f
        float before = 0.00198f;
        float after = before * 0.99f; // 0.0019602 < 0.0019607844
        assertTrue(after < floor);
        assertEquals(0.0f, HudVignetteSkip.snapDecayingBrightness(before, after));

        // Decaying right at/above 0.5/255 does NOT snap yet
        float atFloor = floor;
        assertEquals(atFloor, HudVignetteSkip.snapDecayingBrightness(atFloor * 1.01f, atFloor));
        assertEquals(0.004f, HudVignetteSkip.snapDecayingBrightness(0.005f, 0.004f));
        assertEquals(0.5f, HudVignetteSkip.snapDecayingBrightness(0.51f, 0.5f));

        // Rising from 0.0f (entering a dark cave or shade): MUST NOT snap even when < 0.5/255!
        float firstCaveTick = 0.0005f;
        assertTrue(firstCaveTick < floor);
        assertEquals(firstCaveTick, HudVignetteSkip.snapDecayingBrightness(0.0f, firstCaveTick),
                "Rising cave fade-in must never be snapped back to 0.0f");
        assertEquals(0.0015f, HudVignetteSkip.snapDecayingBrightness(0.0010f, 0.0015f));

        // Already 0.0f stays 0.0f without triggering spurious change
        assertEquals(0.0f, HudVignetteSkip.snapDecayingBrightness(0.0f, 0.0f));
        // Negative values clamp cleanly to 0.0f
        assertEquals(0.0f, HudVignetteSkip.snapDecayingBrightness(0.001f, -0.0001f));

        // Full daylight decay simulation from 1.0f reaches exact 0.0f instead of decaying forever
        float b = 1.0f;
        int ticks = 0;
        while (b > 0.0f && ticks < 2000) {
            float prev = b;
            b = prev + (0.0f - prev) * 0.01f;
            b = HudVignetteSkip.snapDecayingBrightness(prev, b);
            ticks++;
        }
        assertEquals(0.0f, b, "Daylight decay must terminate at exact 0.0f");
        assertTrue(ticks > 550 && ticks < 700, "Expected snap near ~621 ticks, got " + ticks);
    }

    @Test
    void respectsSyspropGateMasterToggleShaderPackGuardAndCounters() {
        assertTrue(HudVignetteSkip.parseConfiguredProperty(null));
        assertTrue(HudVignetteSkip.parseConfiguredProperty(""));
        assertTrue(HudVignetteSkip.parseConfiguredProperty("  "));
        assertTrue(HudVignetteSkip.parseConfiguredProperty("true"));
        assertTrue(HudVignetteSkip.parseConfiguredProperty("TRUE"));
        assertFalse(HudVignetteSkip.parseConfiguredProperty("false"));
        assertFalse(HudVignetteSkip.parseConfiguredProperty("FALSE"));

        // Disabled via -Dborealium.vignetteNoOpSkip=false
        HudVignetteSkip.setConfiguredForTesting(false);
        assertFalse(HudVignetteSkip.isActive());
        assertFalse(HudVignetteSkip.shouldSkipVignette(true, 0xFF000000));
        assertEquals("vignetteSkip=off", HudVignetteSkip.statusText());

        // Enabled via sysprop, disabled via master toggle (/borealium toggle OFF)
        HudVignetteSkip.setConfiguredForTesting(true);
        HudVignetteSkip.setEnabledForTesting(false);
        assertFalse(HudVignetteSkip.isActive());
        assertFalse(HudVignetteSkip.shouldSkipVignette(true, 0xFF000000));

        // Re-enabled, blocked while Iris/Vitrail external shader pack is active
        HudVignetteSkip.setEnabledForTesting(true);
        ShaderPackCompatGuard.setProbeForTesting(new ShaderPackCompatGuard.Probe() {
            @Override public boolean isIrisLoaded() { return true; }
            @Override public boolean isIrisPackActive() { return true; }
            @Override public boolean isVitrailLoaded() { return false; }
            @Override public boolean isVitrailPackActive() { return false; }
        });
        assertFalse(HudVignetteSkip.isActive());
        assertFalse(HudVignetteSkip.shouldSkipVignette(true, 0xFF000000));

        // External shader pack off -> active + counters work
        ShaderPackCompatGuard.resetForTesting();
        assertTrue(HudVignetteSkip.isActive());
        assertTrue(HudVignetteSkip.shouldSkipVignette(true, 0xFF000000));

        HudVignetteSkip.recordBlitSkipped();
        HudVignetteSkip.recordBlitSkipped();
        HudVignetteSkip.recordBlitSubmitted();
        HudVignetteSkip.recordQuantizationSnap();
        assertEquals(2L, HudVignetteSkip.blitsSkipped());
        assertEquals(1L, HudVignetteSkip.blitsSubmitted());
        assertEquals(1L, HudVignetteSkip.quantizationSnaps());
        assertEquals("vignetteSkip=ON (2/3, snaps=1)", HudVignetteSkip.statusText());
    }

    @Test
    void mixinAppliesAcrossAllEnvironmentsWithPriority1100AndZeroInnerClasses() throws IOException {
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(MIXIN_FQCN, id -> false));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(MIXIN_FQCN, Set.of("sodium")::contains));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(MIXIN_FQCN, Set.of("polydium", "sodium", "gnetum")::contains));

        Path mixinClassDir = Path.of("build/classes/java/main/org/aurora/borealium/mixin/renderopt");
        Path mixinClassFile = mixinClassDir.resolve("HudVignetteMixin.class");
        assertTrue(Files.isRegularFile(mixinClassFile), "HudVignetteMixin.class must be compiled");

        try (Stream<Path> files = Files.list(mixinClassDir)) {
            List<String> innerClasses = files
                    .map(p -> p.getFileName().toString())
                    .filter(name -> name.startsWith("HudVignetteMixin$"))
                    .toList();
            assertTrue(innerClasses.isEmpty(), "HudVignetteMixin must have zero $ inner classes: " + innerClasses);
        }

        ClassNode node = new ClassNode();
        new ClassReader(Files.readAllBytes(mixinClassFile)).accept(node, 0);
        int priority = -1;
        if (node.invisibleAnnotations != null) {
            for (AnnotationNode ann : node.invisibleAnnotations) {
                if ("Lorg/spongepowered/asm/mixin/Mixin;".equals(ann.desc) && ann.values != null) {
                    for (int i = 0; i + 1 < ann.values.size(); i += 2) {
                        if ("priority".equals(ann.values.get(i))) {
                            priority = (Integer) ann.values.get(i + 1);
                        }
                    }
                }
            }
        }
        assertEquals(1100, priority, "HudVignetteMixin must use priority 1100 to compose cleanly above Polydium");
    }

    @Test
    void benchmarkLegBufferCapacityIs65536() {
        assertEquals(65_536, BorealiumBenchmark.LEG_BUFFER_CAPACITY,
                "LEG_BUFFER_CAPACITY must be 65,536 so 5s legs record up to 13,107 FPS without saturating");
    }
}
