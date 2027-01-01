package org.aurora.borealium.renderopt;

import net.minecraft.client.renderer.state.level.ParticleGroupRenderState;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import net.minecraft.client.renderer.state.level.WorldBorderRenderState;
import org.aurora.borealium.shader2.ShaderPackCompatGuard;
import org.joml.Vector4fc;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Visually-lossless early-out predicates and configuration for empty MC 26.3 world render passes
 * (clear weather, invisible world border, zero-particle submission/prepare, and daytime sky
 * stars/sunrise no-ops).
 *
 * <p>Controlled by {@code -Dborealium.skipEmptyWorldPasses} (default {@code true}), gated by
 * {@link RenderOptConfig#isEnabled()} and {@link ShaderPackCompatGuard#isExternalShaderPackActive()}
 * so live {@code /borealium toggle}, paired A/B/B/A benchmarks, and external shader packs behave
 * cleanly.</p>
 */
public final class EmptyWorldPassSkips {
    /** System property enabling empty world pass skips (defaults to {@code true} when unset). */
    public static final String SYSPROP = "borealium.skipEmptyWorldPasses";

    /**
     * Exact vanilla alpha visibility cutoff in {@code SkyRenderer.renderSunriseAndSunset}
     * ({@code color.w() <= 0.001f -> return}).
     */
    public static final float SUNRISE_ALPHA_EPSILON = 0.001f;

    private static volatile Boolean configured;
    private static volatile Boolean configuredOverrideForTesting;
    private static volatile Boolean enabledOverrideForTesting;

    private static final AtomicLong WEATHER_SKIPPED = new AtomicLong();
    private static final AtomicLong WORLD_BORDER_SKIPPED = new AtomicLong();
    private static final AtomicLong PARTICLES_SUBMIT_SKIPPED = new AtomicLong();
    private static final AtomicLong PARTICLES_PREPARE_SKIPPED = new AtomicLong();
    private static final AtomicLong SKY_STARS_SKIPPED = new AtomicLong();
    private static final AtomicLong SKY_SUNRISE_SKIPPED = new AtomicLong();

    private EmptyWorldPassSkips() {
    }

    /**
     * Parses the {@value #SYSPROP} property value (unset or blank defaults to {@code true}).
     */
    public static boolean parseConfiguredProperty(String property) {
        if (property == null) {
            return true;
        }
        String trimmed = property.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty()) {
            return true;
        }
        return Boolean.parseBoolean(trimmed);
    }

    /**
     * Returns whether {@value #SYSPROP} is configured on (defaults to {@code true}).
     */
    public static boolean isConfigured() {
        Boolean override = configuredOverrideForTesting;
        if (override != null) {
            return override;
        }
        Boolean cached = configured;
        if (cached == null) {
            cached = parseConfiguredProperty(System.getProperty(SYSPROP));
            configured = cached;
        }
        return cached;
    }

    /**
     * Returns {@code true} when empty world pass skips are active for the current frame.
     */
    public static boolean isActive() {
        if (!isConfigured()) {
            return false;
        }
        Boolean enabledOverride = enabledOverrideForTesting;
        boolean masterEnabled = (enabledOverride != null) ? enabledOverride : RenderOptConfig.isEnabled();
        return masterEnabled && !ShaderPackCompatGuard.isExternalShaderPackActive();
    }

    // --- Clear weather ---

    /**
     * Returns {@code true} when {@link WeatherRenderState} has zero rain columns and zero snow
     * columns. A {@code null} state returns {@code false} to preserve vanilla behavior.
     */
    public static boolean isWeatherEmpty(WeatherRenderState state) {
        if (state == null) {
            return false;
        }
        boolean noRain = state.rainColumns == null || state.rainColumns.isEmpty();
        boolean noSnow = state.snowColumns == null || state.snowColumns.isEmpty();
        return noRain && noSnow;
    }

    /**
     * Runtime gate for skipping {@code WeatherEffectRenderer.prepare/render/renderOit}.
     */
    public static boolean shouldSkipWeather(WeatherRenderState state, boolean recordStat) {
        if (isWeatherEmpty(state) && isActive()) {
            if (recordStat) {
                WEATHER_SKIPPED.incrementAndGet();
            }
            return true;
        }
        return false;
    }

    // --- Invisible world border ---

    /**
     * Returns {@code true} when {@link WorldBorderRenderState} is invisible ({@code alpha <= 0.0}
     * or {@code NaN}). A {@code null} state returns {@code false} to preserve vanilla behavior.
     */
    public static boolean isWorldBorderInvisible(WorldBorderRenderState state) {
        return state != null && !(state.alpha > 0.0);
    }

    /**
     * Returns {@code true} when {@link WorldBorderRenderState} either has {@code alpha <= 0.0}
     * (or {@code NaN}) OR all four border faces lie at distance {@code >= viewDistance} from
     * {@code (camX, camZ)}, in which case vanilla {@code WorldBorderRenderer.draw} emits zero
     * quads.
     */
    public static boolean isWorldBorderInvisible(
            WorldBorderRenderState state, double camX, double camZ, double viewDistance) {
        if (state == null) {
            return false;
        }
        if (!(state.alpha > 0.0)) {
            return true;
        }
        return (camZ - state.minZ) >= viewDistance
                && (state.maxZ - camZ) >= viewDistance
                && (camX - state.minX) >= viewDistance
                && (state.maxX - camX) >= viewDistance;
    }

    /**
     * Runtime gate for skipping {@code WorldBorderRenderer.prepare}.
     */
    public static boolean shouldSkipWorldBorderPrepare(WorldBorderRenderState state) {
        return isWorldBorderInvisible(state) && isActive();
    }

    /**
     * Runtime gate for skipping {@code WorldBorderRenderer.render/renderOit}.
     */
    public static boolean shouldSkipWorldBorderRender(
            WorldBorderRenderState state, double camX, double camZ, double viewDistance) {
        if (isWorldBorderInvisible(state, camX, camZ, viewDistance) && isActive()) {
            WORLD_BORDER_SKIPPED.incrementAndGet();
            return true;
        }
        return false;
    }

    // --- Empty particles ---

    /**
     * Returns {@code true} when {@code particles} is empty or contains only empty
     * {@link QuadParticleRenderState} entries (where {@code isEmpty()} also accounts for
     * Borealium's GPU-instanced particle buckets). Any non-quad or non-empty group returns
     * {@code false}.
     */
    public static boolean areParticlesEmpty(List<ParticleGroupRenderState> particles) {
        if (particles == null || particles.isEmpty()) {
            return true;
        }
        for (int i = 0, n = particles.size(); i < n; i++) {
            ParticleGroupRenderState group = particles.get(i);
            if (group == null) {
                continue;
            }
            if (!(group instanceof QuadParticleRenderState quad) || !quad.isEmpty()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Runtime gate for skipping {@code ParticlesRenderState.submit}.
     */
    public static boolean shouldSkipParticleSubmit(List<ParticleGroupRenderState> particles) {
        if (areParticlesEmpty(particles) && isActive()) {
            PARTICLES_SUBMIT_SKIPPED.incrementAndGet();
            return true;
        }
        return false;
    }

    /**
     * Returns {@code true} when {@code QuadParticleFeatureRenderer.groups} is empty so
     * {@code finishPrepare} can skip allocating and uploading an unused {@code DynamicTransforms}
     * UBO slice.
     */
    public static boolean isPreparedParticleGroupListEmpty(List<?> preparedGroups) {
        return preparedGroups == null || preparedGroups.isEmpty();
    }

    /**
     * Runtime gate for skipping {@code QuadParticleFeatureRenderer.finishPrepare}.
     */
    public static boolean shouldSkipEmptyParticlePrepare(List<?> preparedGroups) {
        if (isPreparedParticleGroupListEmpty(preparedGroups) && isActive()) {
            PARTICLES_PREPARE_SKIPPED.incrementAndGet();
            return true;
        }
        return false;
    }

    // --- Daytime sky stars / sunrise ---

    /**
     * Returns {@code true} when star brightness is non-positive (or {@code NaN}), making stars
     * completely invisible.
     */
    public static boolean isStarBrightnessInvisible(float starBrightness) {
        return !(starBrightness > 0.0f);
    }

    /**
     * Runtime gate for skipping {@code SkyRenderer.renderStars}.
     */
    public static boolean shouldSkipStars(float starBrightness) {
        if (isStarBrightnessInvisible(starBrightness) && isActive()) {
            SKY_STARS_SKIPPED.incrementAndGet();
            return true;
        }
        return false;
    }

    /**
     * Returns {@code true} when the sunrise/sunset color is {@code null} or its alpha channel is
     * at or below vanilla's visibility cutoff ({@value #SUNRISE_ALPHA_EPSILON}, or {@code NaN}).
     */
    public static boolean isSunriseColorInvisible(Vector4fc sunriseColor) {
        return sunriseColor == null || !(sunriseColor.w() > SUNRISE_ALPHA_EPSILON);
    }

    /**
     * Runtime gate for skipping {@code SkyRenderer.renderSunriseAndSunset}.
     */
    public static boolean shouldSkipSunrise(Vector4fc sunriseColor) {
        if (isSunriseColorInvisible(sunriseColor) && isActive()) {
            SKY_SUNRISE_SKIPPED.incrementAndGet();
            return true;
        }
        return false;
    }

    // --- Telemetry ---

    public static long weatherSkipped() {
        return WEATHER_SKIPPED.get();
    }

    public static long worldBorderSkipped() {
        return WORLD_BORDER_SKIPPED.get();
    }

    public static long particlesSubmitSkipped() {
        return PARTICLES_SUBMIT_SKIPPED.get();
    }

    public static long particlesPrepareSkipped() {
        return PARTICLES_PREPARE_SKIPPED.get();
    }

    public static long skyStarsSkipped() {
        return SKY_STARS_SKIPPED.get();
    }

    public static long skySunriseSkipped() {
        return SKY_SUNRISE_SKIPPED.get();
    }

    public static String statusText() {
        if (!isConfigured()) {
            return "emptyWorldSkips=off";
        }
        return "emptyWorldSkips=ON (weather=" + WEATHER_SKIPPED.get()
                + ", border=" + WORLD_BORDER_SKIPPED.get()
                + ", partSub=" + PARTICLES_SUBMIT_SKIPPED.get()
                + ", partPrep=" + PARTICLES_PREPARE_SKIPPED.get()
                + ", stars=" + SKY_STARS_SKIPPED.get()
                + ", sunrise=" + SKY_SUNRISE_SKIPPED.get() + ")";
    }

    // --- Test helpers ---

    static void setConfiguredForTesting(Boolean value) {
        configuredOverrideForTesting = value;
    }

    static void setEnabledForTesting(Boolean value) {
        enabledOverrideForTesting = value;
    }

    static void resetForTesting() {
        configuredOverrideForTesting = null;
        enabledOverrideForTesting = null;
        configured = null;
        WEATHER_SKIPPED.set(0L);
        WORLD_BORDER_SKIPPED.set(0L);
        PARTICLES_SUBMIT_SKIPPED.set(0L);
        PARTICLES_PREPARE_SKIPPED.set(0L);
        SKY_STARS_SKIPPED.set(0L);
        SKY_SUNRISE_SKIPPED.set(0L);
    }
}
