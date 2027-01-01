package org.aurora.borealium.particles;

import net.minecraft.client.particle.Particle;
import org.aurora.borealium.compat.BorealiumMixinPlugin;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.compat.PolydiumCoexistPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.InputStream;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

final class OverflowParticlesCompatTest {
    @AfterEach
    void tearDown() {
        OverflowParticlesCompat.resetForTesting();
        ModCompatMatrix.setInstanceForTesting(null);
        PolydiumCoexistPolicy.resetForTesting();
    }

    @Test
    void inactiveWhenOverflowParticlesIsAbsentAndFailsSafeWithoutExternalJar() {
        ModCompatMatrix withoutOp = ModCompatMatrix.detect(probeOf(Set.of("sodium")), () -> false);
        ModCompatMatrix.setInstanceForTesting(withoutOp);
        assertFalse(OverflowParticlesCompat.isActive());

        ModCompatMatrix withOp = ModCompatMatrix.detect(probeOf(Set.of("sodium", "overflowparticles")), () -> false);
        ModCompatMatrix.setInstanceForTesting(withOp);
        assertTrue(OverflowParticlesCompat.isActive());
        // OverflowParticles JAR is not on unit-test classpath, so reflective Handles.AVAILABLE == false
        // and sizeScaleOrNaNIfFallback must fail-safe to Float.NaN (vanilla fallback), while light stays unchanged.
        assertTrue(Float.isNaN(OverflowParticlesCompat.sizeScaleOrNaNIfFallback(null)));
        assertEquals(0x00C000A0, OverflowParticlesCompat.adjustPackedLight(0x00C000A0));
    }

    @Test
    void probeMirrorsOverflowParticlesScaleCustomColorAndStaticLightSemantics() {
        // 1. Mod disabled: unity scale, unchanged light
        OverflowParticlesCompat.setProbeForTesting(probe(false, true, true, 2.5F));
        assertTrue(OverflowParticlesCompat.isActive());
        assertEquals(1.0F, OverflowParticlesCompat.sizeScaleOrNaNIfFallback(null), 0.0F);
        assertEquals(0x00800040, OverflowParticlesCompat.adjustPackedLight(0x00800040));

        // 2. Mod enabled, custom size scale, no custom color, normal light
        OverflowParticlesCompat.setProbeForTesting(probe(true, false, false, 1.75F));
        assertEquals(1.75F, OverflowParticlesCompat.sizeScaleOrNaNIfFallback(null), 0.0F);
        assertEquals(0x00800040, OverflowParticlesCompat.adjustPackedLight(0x00800040));

        // 3. Mod enabled, custom color enabled -> returns NaN so particle falls back to vanilla extractRotatedQuad
        OverflowParticlesCompat.setProbeForTesting(probe(true, false, true, 1.25F));
        assertTrue(Float.isNaN(OverflowParticlesCompat.sizeScaleOrNaNIfFallback(null)));

        // 4. Mod enabled, static particle lighting enabled -> full-bright 0xF000F0
        OverflowParticlesCompat.setProbeForTesting(probe(true, true, false, 0.5F));
        assertEquals(0.5F, OverflowParticlesCompat.sizeScaleOrNaNIfFallback(null), 0.0F);
        assertEquals(OverflowParticlesCompat.FULL_BRIGHT_PACKED_LIGHT,
                OverflowParticlesCompat.adjustPackedLight(0x00200010));
        assertEquals(0x00F000F0, OverflowParticlesCompat.FULL_BRIGHT_PACKED_LIGHT);

        // 5. Non-finite scale falls back cleanly to vanilla
        OverflowParticlesCompat.setProbeForTesting(probe(true, false, false, Float.POSITIVE_INFINITY));
        assertTrue(Float.isNaN(OverflowParticlesCompat.sizeScaleOrNaNIfFallback(null)));
    }

    @Test
    void mixinPluginUnblocksGpuInstancedParticlesUnderOverflowParticles() {
        PolydiumCoexistPolicy.setNativeAvailableOverrideForTesting(true);
        PolydiumCoexistPolicy.setStartupFlagsForTesting(PolydiumCoexistPolicy.StartupFlags.DEFAULTS);

        List<String> instancedMixins = List.of(
                "org.aurora.borealium.mixin.particles.QuadParticleRenderStateInstancedMixin",
                "org.aurora.borealium.mixin.particles.SingleQuadParticleInstancedMixin",
                "org.aurora.borealium.mixin.particles.QuadParticleFeatureRendererInstancedMixin"
        );
        Set<String> standaloneWithOp = Set.of("sodium", "overflowparticles");
        Predicate<String> oneClientWithOp = Set.of(
                "sodium", "polydium", "mixinsquared", "overflowparticles", "particle_core")::contains;
        Function<String, Optional<String>> auditedPolydium =
                id -> "polydium".equals(id) ? Optional.of("1.5.3+26.3") : Optional.empty();

        for (String mixin : instancedMixins) {
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, standaloneWithOp::contains),
                    "GPU-instanced particle mixin must stay active standalone with overflowparticles: " + mixin);
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, oneClientWithOp, auditedPolydium),
                    "GPU-instanced particle mixin must stay active on OneClient with overflowparticles: " + mixin);
        }

        // Legacy fallback mixin still stands down under overflowparticles
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.p2uma.SingleQuadParticleMixin", standaloneWithOp::contains));
        assertTrue(PolydiumCoexistPolicy.shouldCancelParticleExtractMixins(oneClientWithOp));
    }

    @Test
    void singleQuadParticleInstancedMixinChecksExactRenderStateClassAndOverflowCompat() throws Exception {
        String resource = "org/aurora/borealium/mixin/particles/SingleQuadParticleInstancedMixin.class";
        ClassNode node = new ClassNode();
        try (InputStream is = getClass().getClassLoader().getResourceAsStream(resource)) {
            assertNotNull(is, "Missing SingleQuadParticleInstancedMixin bytecode");
            new ClassReader(is.readAllBytes()).accept(node, 0);
        }

        boolean sawGetClass = false;
        boolean sawQuadRenderStateClassLiteral = false;
        boolean sawCompatIsActive = false;
        boolean sawCompatScale = false;
        boolean sawCompatLight = false;

        for (MethodNode m : node.methods) {
            if (!"borealium$extractInstanced".equals(m.name)) {
                continue;
            }
            for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof MethodInsnNode mi) {
                    if ("java/lang/Object".equals(mi.owner) && "getClass".equals(mi.name)) {
                        sawGetClass = true;
                    } else if ("org/aurora/borealium/particles/OverflowParticlesCompat".equals(mi.owner)) {
                        if ("isActive".equals(mi.name)) sawCompatIsActive = true;
                        if ("sizeScaleOrNaNIfFallback".equals(mi.name)) sawCompatScale = true;
                        if ("adjustPackedLight".equals(mi.name)) sawCompatLight = true;
                    }
                } else if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Type t) {
                    if ("net/minecraft/client/renderer/state/level/QuadParticleRenderState".equals(t.getInternalName())) {
                        sawQuadRenderStateClassLiteral = true;
                    }
                }
            }
        }

        assertTrue(sawGetClass && sawQuadRenderStateClassLiteral,
                "SingleQuadParticleInstancedMixin must check exact QuadParticleRenderState.class so BlendingRenderState and preview collectors fall through");
        assertTrue(sawCompatIsActive && sawCompatScale && sawCompatLight,
                "SingleQuadParticleInstancedMixin must apply OverflowParticlesCompat scale/color/light checks");
    }

    private static OverflowParticlesCompat.Probe probe(
            boolean enabled,
            boolean staticLight,
            boolean customColor,
            float sizeScale
    ) {
        return new OverflowParticlesCompat.Probe() {
            @Override
            public boolean isModEnabled() {
                return enabled;
            }

            @Override
            public boolean isStaticParticleColor() {
                return staticLight;
            }

            @Override
            public boolean hasCustomColor(Particle particle) {
                return customColor;
            }

            @Override
            public float getParticleSizeScale(Particle particle) {
                return sizeScale;
            }
        };
    }

    private static ModCompatMatrix.ModProbe probeOf(Set<String> loaded) {
        return new ModCompatMatrix.ModProbe() {
            @Override
            public boolean isModLoaded(String modId) {
                return loaded.contains(modId);
            }

            @Override
            public Optional<String> getModVersion(String modId) {
                return "sodium".equals(modId) && loaded.contains(modId)
                        ? Optional.of("0.9.4+mc26.3")
                        : Optional.empty();
            }
        };
    }
}
