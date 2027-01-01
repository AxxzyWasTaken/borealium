package org.aurora.borealium.particles;

import net.minecraft.client.particle.Particle;
import org.aurora.borealium.compat.ModCompatMatrix;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Bytecode-audited compatibility bridge for {@code overflowparticles} (tested against
 * {@code overflowparticles-1.3.0+26.3.jar}).
 *
 * <p>{@code overflowparticles} leaves Minecraft's standard {@link net.minecraft.client.renderer.state.level.QuadParticleRenderState}
 * pipeline intact for normal ({@code blendMode == 0}) particles, hooking only:
 * <ul>
 *   <li>{@code SingleQuadParticle.extract} at {@code HEAD} (priority {@code 1000}, running BEFORE
 *       Borealium's priority {@code 1100} instanced hook) for disable/shielding and fade alpha;</li>
 *   <li>{@code QuadParticleGroup.extractRenderState} to wrap {@code state} in
 *       {@code BlendingRenderState} (a subclass of {@code QuadParticleRenderState}) when a
 *       per-particle custom blend mode is configured; and</li>
 *   <li>{@code SingleQuadParticle.extractRotatedQuad} for per-particle scale
 *       ({@code ParticleConfig.getSize()}), per-particle custom color
 *       ({@code ParticleConfig.getCustomColor()}), and global full-bright lighting
 *       ({@code OverflowParticlesConfig.isStaticParticleColor()} -> {@code 0xF000F0}).</li>
 * </ul>
 *
 * <p>When {@code overflowparticles} is absent, {@link #isActive()} short-circuits immediately
 * with zero reflection overhead. When present, this bridge mirrors the per-particle scale and
 * global full-bright light into Borealium's GPU-instanced path and falls back to vanilla
 * {@code extractRotatedQuad} for individual particles with custom colors enabled (or if reflection
 * cannot resolve a future {@code overflowparticles} version).</p>
 */
public final class OverflowParticlesCompat {
    /** Exact full-bright packed light constant used by {@code Mixin_StaticParticleColor} ({@code 0xF000F0}). */
    public static final int FULL_BRIGHT_PACKED_LIGHT = 15728880;

    private static final String CONFIG_CLASS =
            "org.polyfrost.overflowparticles.client.config.OverflowParticlesConfig";
    private static final String MANAGER_CLASS =
            "org.polyfrost.overflowparticles.client.config.PerParticleConfigManager";
    private static final String PARTICLE_CONFIG_CLASS =
            "org.polyfrost.overflowparticles.client.config.ParticleConfig";

    /**
     * Test seam allowing unit tests to exercise every {@code overflowparticles} branch without
     * loading the external mod JAR onto the unit test classpath.
     */
    public interface Probe {
        boolean isModEnabled();

        boolean isStaticParticleColor();

        boolean hasCustomColor(Particle particle);

        float getParticleSizeScale(Particle particle);
    }

    private static volatile Probe probeOverrideForTesting;

    private OverflowParticlesCompat() {}

    /**
     * Returns {@code true} when {@code overflowparticles} is loaded (or a unit-test probe is
     * installed) so {@code SingleQuadParticleInstancedMixin} should apply its scale/color/light
     * adjustments.
     */
    public static boolean isActive() {
        return probeOverrideForTesting != null || ModCompatMatrix.hasOverflowParticlesSafe();
    }

    /**
     * Returns the per-particle size multiplier from {@code overflowparticles} for {@code particle},
     * or {@link Float#NaN} when that particle must fall back to vanilla {@code extractRotatedQuad}
     * (e.g. custom per-particle color enabled, non-finite scale, or incompatible mod version).
     */
    public static float sizeScaleOrNaNIfFallback(Particle particle) {
        Probe probe = probeOverrideForTesting;
        if (probe != null) {
            if (!probe.isModEnabled()) {
                return 1.0F;
            }
            if (probe.hasCustomColor(particle)) {
                return Float.NaN;
            }
            float scale = probe.getParticleSizeScale(particle);
            return Float.isFinite(scale) ? scale : Float.NaN;
        }
        if (!Handles.AVAILABLE) {
            return Float.NaN;
        }
        try {
            if (!(boolean) Handles.GET_MOD_ENABLED.invokeExact()) {
                return 1.0F;
            }
            Object cfg = Handles.GET_CONFIG.invokeExact(particle);
            if (cfg == null) {
                return 1.0F;
            }
            if ((boolean) Handles.GET_CUSTOM_COLOR.invokeExact(cfg)) {
                return Float.NaN;
            }
            float scale = (float) Handles.GET_SIZE.invokeExact(cfg);
            return Float.isFinite(scale) ? scale : Float.NaN;
        } catch (Throwable ignored) {
            return Float.NaN;
        }
    }

    /**
     * Mirrors {@code Mixin_StaticParticleColor}: returns {@link #FULL_BRIGHT_PACKED_LIGHT} when
     * {@code overflowparticles} is enabled and static particle lighting is turned on.
     */
    public static int adjustPackedLight(int packedLight) {
        Probe probe = probeOverrideForTesting;
        if (probe != null) {
            return (probe.isModEnabled() && probe.isStaticParticleColor())
                    ? FULL_BRIGHT_PACKED_LIGHT
                    : packedLight;
        }
        if (!Handles.AVAILABLE) {
            return packedLight;
        }
        try {
            if ((boolean) Handles.GET_MOD_ENABLED.invokeExact()
                    && (boolean) Handles.IS_STATIC_COLOR.invokeExact()) {
                return FULL_BRIGHT_PACKED_LIGHT;
            }
            return packedLight;
        } catch (Throwable ignored) {
            return packedLight;
        }
    }

    /**
     * Lazy reflection holder resolved once on first use when {@code overflowparticles} is present.
     */
    private static final class Handles {
        static final MethodHandle GET_MOD_ENABLED;
        static final MethodHandle IS_STATIC_COLOR;
        static final MethodHandle GET_CONFIG;
        static final MethodHandle GET_CUSTOM_COLOR;
        static final MethodHandle GET_SIZE;
        static final boolean AVAILABLE;

        static {
            MethodHandle modEnabled = null;
            MethodHandle staticColor = null;
            MethodHandle getConfig = null;
            MethodHandle customColor = null;
            MethodHandle getSize = null;
            boolean ok = false;
            try {
                ClassLoader cl = OverflowParticlesCompat.class.getClassLoader();
                Class<?> configClass = Class.forName(CONFIG_CLASS, false, cl);
                Class<?> managerClass = Class.forName(MANAGER_CLASS, false, cl);
                Class<?> particleConfigClass = Class.forName(PARTICLE_CONFIG_CLASS, false, cl);
                MethodHandles.Lookup lookup = MethodHandles.publicLookup();

                modEnabled = lookup.findStatic(
                        configClass,
                        "getModEnabled",
                        MethodType.methodType(boolean.class));
                staticColor = lookup.findStatic(
                        configClass,
                        "isStaticParticleColor",
                        MethodType.methodType(boolean.class));
                getConfig = lookup.findStatic(
                        managerClass,
                        "getConfig",
                        MethodType.methodType(particleConfigClass, Particle.class))
                        .asType(MethodType.methodType(Object.class, Particle.class));
                customColor = lookup.findVirtual(
                        particleConfigClass,
                        "getCustomColor",
                        MethodType.methodType(boolean.class))
                        .asType(MethodType.methodType(boolean.class, Object.class));
                getSize = lookup.findVirtual(
                        particleConfigClass,
                        "getSize",
                        MethodType.methodType(float.class))
                        .asType(MethodType.methodType(float.class, Object.class));
                ok = true;
            } catch (Throwable ignored) {
                ok = false;
            }
            GET_MOD_ENABLED = modEnabled;
            IS_STATIC_COLOR = staticColor;
            GET_CONFIG = getConfig;
            GET_CUSTOM_COLOR = customColor;
            GET_SIZE = getSize;
            AVAILABLE = ok;
        }
    }

    // --- Test hooks ---

    public static void setProbeForTesting(Probe probe) {
        probeOverrideForTesting = probe;
    }

    public static void resetForTesting() {
        probeOverrideForTesting = null;
    }
}
