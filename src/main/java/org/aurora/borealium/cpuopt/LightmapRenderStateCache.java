package org.aurora.borealium.cpuopt;

import net.minecraft.client.renderer.state.LightmapRenderState;
import org.joml.Vector3fc;

import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Per-{@code Lightmap} render-state change detector eliminating redundant lightmap Vulkan
 * render passes and UBO updates when the extracted {@link LightmapRenderState} has not
 * meaningfully changed since the last actually-rendered lightmap frame.
 *
 * <p>Owned 1:1 by a {@code Lightmap} instance on the render thread. Tracks all 18 scalar
 * inputs consumed by {@code lightmap.fsh}, the active {@code ClientLevel} identity via a
 * {@link WeakReference} (so dimension switches always re-render without retaining old levels),
 * and a global {@link #onResourceReload()} epoch (so resource-pack / shader reloads like F3+T
 * always invalidate even when numeric inputs are unchanged). The torch-flicker {@code blockFactor}
 * uses a sub-half-LSB epsilon ({@value #BLOCK_FLICKER_EPSILON}, &lt; 0.39 LSB of 8-bit
 * {@code RGBA8_UNORM}, where 0.5/255 &approx; 0.00196) compared against the <em>last rendered</em>
 * value so cumulative flicker never drifts or freezes.</p>
 */
public final class LightmapRenderStateCache {
    /**
     * Sub-half-LSB threshold for {@code blockFactor} torch flicker (&lt; 0.39 LSB of 8-bit RGBA8,
     * safely below 0.5/255 = 0.00196). Never updated on skipped frames so gradual changes always
     * trigger a render once the delta from the last actually-rendered lightmap exceeds this bound.
     */
    public static final float BLOCK_FLICKER_EPSILON = 0.0015f;

    private static final AtomicInteger RESOURCE_RELOAD_EPOCH = new AtomicInteger();

    private boolean valid;
    private int lastReloadEpoch = -1;
    private WeakReference<Object> lastLevelRef;
    private boolean lastLevelWasNull;

    private float blockFactor;
    private float skyFactor;
    private float brightness;
    private float darknessEffectScale;
    private float nightVisionEffectIntensity;
    private float bossOverlayWorldDarkening;

    private float blockLightTintX;
    private float blockLightTintY;
    private float blockLightTintZ;

    private float skyLightColorX;
    private float skyLightColorY;
    private float skyLightColorZ;

    private float ambientColorX;
    private float ambientColorY;
    private float ambientColorZ;

    private float nightVisionColorX;
    private float nightVisionColorY;
    private float nightVisionColorZ;

    /**
     * Advances the global resource-reload epoch so every active {@code Lightmap} re-renders
     * after F3+T / resource pack / shader pack reloads even if numeric inputs are identical.
     */
    public static void onResourceReload() {
        RESOURCE_RELOAD_EPOCH.incrementAndGet();
    }

    /**
     * Returns {@code true} if {@code Lightmap.render} must execute to update the GPU lightmap
     * texture, or {@code false} if the existing GPU texture is guaranteed identical.
     */
    public boolean shouldRender(LightmapRenderState state, Object currentLevel) {
        if (!this.valid || state == null) {
            return true;
        }
        if (this.lastReloadEpoch != RESOURCE_RELOAD_EPOCH.get()) {
            return true;
        }
        if (!sameLevel(currentLevel)) {
            return true;
        }

        Vector3fc blockTint = state.blockLightTint;
        Vector3fc skyColor = state.skyLightColor;
        Vector3fc ambient = state.ambientColor;
        Vector3fc nvColor = state.nightVisionColor;
        if (blockTint == null || skyColor == null || ambient == null || nvColor == null) {
            return true;
        }

        if (hasAnyNaN(state, blockTint, skyColor, ambient, nvColor)) {
            return true;
        }

        // Exact checks for all 17 non-flicker inputs (gamma/brightness, sky/lightning/end-flash,
        // night vision / conduit water vision, darkness effect, boss darkening, and all 4 RGB tints)
        if (state.skyFactor != this.skyFactor
                || state.brightness != this.brightness
                || state.darknessEffectScale != this.darknessEffectScale
                || state.nightVisionEffectIntensity != this.nightVisionEffectIntensity
                || state.bossOverlayWorldDarkening != this.bossOverlayWorldDarkening) {
            return true;
        }

        if (blockTint.x() != this.blockLightTintX
                || blockTint.y() != this.blockLightTintY
                || blockTint.z() != this.blockLightTintZ) {
            return true;
        }
        if (skyColor.x() != this.skyLightColorX
                || skyColor.y() != this.skyLightColorY
                || skyColor.z() != this.skyLightColorZ) {
            return true;
        }
        if (ambient.x() != this.ambientColorX
                || ambient.y() != this.ambientColorY
                || ambient.z() != this.ambientColorZ) {
            return true;
        }
        if (nvColor.x() != this.nightVisionColorX
                || nvColor.y() != this.nightVisionColorY
                || nvColor.z() != this.nightVisionColorZ) {
            return true;
        }

        // Exact zero boundary + sub-half-LSB flicker epsilon against last actually-rendered blockFactor
        if ((state.blockFactor == 0.0f) != (this.blockFactor == 0.0f)) {
            return true;
        }
        return Math.abs(state.blockFactor - this.blockFactor) > BLOCK_FLICKER_EPSILON;
    }

    /**
     * Records a successfully completed lightmap render. Must be invoked only after
     * {@code Lightmap.render} completes without throwing so failed renders never poison the cache.
     */
    public void recordRendered(LightmapRenderState state, Object currentLevel) {
        if (state == null) {
            invalidate();
            return;
        }
        Vector3fc blockTint = state.blockLightTint;
        Vector3fc skyColor = state.skyLightColor;
        Vector3fc ambient = state.ambientColor;
        Vector3fc nvColor = state.nightVisionColor;
        if (blockTint == null || skyColor == null || ambient == null || nvColor == null
                || hasAnyNaN(state, blockTint, skyColor, ambient, nvColor)) {
            invalidate();
            return;
        }

        this.blockFactor = state.blockFactor;
        this.skyFactor = state.skyFactor;
        this.brightness = state.brightness;
        this.darknessEffectScale = state.darknessEffectScale;
        this.nightVisionEffectIntensity = state.nightVisionEffectIntensity;
        this.bossOverlayWorldDarkening = state.bossOverlayWorldDarkening;

        this.blockLightTintX = blockTint.x();
        this.blockLightTintY = blockTint.y();
        this.blockLightTintZ = blockTint.z();

        this.skyLightColorX = skyColor.x();
        this.skyLightColorY = skyColor.y();
        this.skyLightColorZ = skyColor.z();

        this.ambientColorX = ambient.x();
        this.ambientColorY = ambient.y();
        this.ambientColorZ = ambient.z();

        this.nightVisionColorX = nvColor.x();
        this.nightVisionColorY = nvColor.y();
        this.nightVisionColorZ = nvColor.z();

        if (currentLevel == null) {
            this.lastLevelRef = null;
            this.lastLevelWasNull = true;
        } else {
            this.lastLevelRef = new WeakReference<>(currentLevel);
            this.lastLevelWasNull = false;
        }
        this.lastReloadEpoch = RESOURCE_RELOAD_EPOCH.get();
        this.valid = true;
    }

    public void invalidate() {
        this.valid = false;
        this.lastLevelRef = null;
        this.lastLevelWasNull = false;
    }

    public boolean isValid() {
        return this.valid;
    }

    private boolean sameLevel(Object currentLevel) {
        if (currentLevel == null) {
            return this.lastLevelWasNull;
        }
        if (this.lastLevelWasNull || this.lastLevelRef == null) {
            return false;
        }
        return this.lastLevelRef.get() == currentLevel;
    }

    private static boolean hasAnyNaN(
            LightmapRenderState state,
            Vector3fc blockTint,
            Vector3fc skyColor,
            Vector3fc ambient,
            Vector3fc nvColor) {
        return Float.isNaN(state.blockFactor)
                || Float.isNaN(state.skyFactor)
                || Float.isNaN(state.brightness)
                || Float.isNaN(state.darknessEffectScale)
                || Float.isNaN(state.nightVisionEffectIntensity)
                || Float.isNaN(state.bossOverlayWorldDarkening)
                || Float.isNaN(blockTint.x()) || Float.isNaN(blockTint.y()) || Float.isNaN(blockTint.z())
                || Float.isNaN(skyColor.x()) || Float.isNaN(skyColor.y()) || Float.isNaN(skyColor.z())
                || Float.isNaN(ambient.x()) || Float.isNaN(ambient.y()) || Float.isNaN(ambient.z())
                || Float.isNaN(nvColor.x()) || Float.isNaN(nvColor.y()) || Float.isNaN(nvColor.z());
    }
}
