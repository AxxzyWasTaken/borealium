package org.aurora.borealium.uma2;

import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.gui.font.glyphs.BakedSheetGlyph;
import net.minecraft.client.gui.render.TextureSetup;
import org.joml.Matrix4f;

/**
 * Per-thread scratch matrix and small identity-keyed {@link TextureSetup} ring cache for
 * {@code GlyphRenderState}, eliminating per-glyph {@code Matrix4f} and {@code TextureSetup}
 * allocation churn while staying 100% compatible with ImmediatelyFast and dynamic GUI elements.
 */
public final class GlyphRenderCache {
    private static final int CACHE_SIZE = 16;

    private static final ThreadLocal<GlyphRenderCache> THREAD_CACHE = ThreadLocal.withInitial(GlyphRenderCache::new);

    /**
     * Caches whether a {@link TextRenderable} implementation is a vanilla {@link BakedSheetGlyph}
     * inner class ({@code GlyphInstance} / {@code EffectInstance}) without calling native
     * {@link Class#getEnclosingClass()} reflection on every glyph.
     */
    private static final ClassValue<Boolean> SAFE_SCRATCH_RENDERABLE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return type.getEnclosingClass() == BakedSheetGlyph.class;
        }
    };

    private final Matrix4f scratchMatrix = new Matrix4f();
    private final GpuTextureView[] tex0 = new GpuTextureView[CACHE_SIZE];
    private final GpuSampler[] smp0 = new GpuSampler[CACHE_SIZE];
    private final GpuTextureView[] lightmap = new GpuTextureView[CACHE_SIZE];
    private final GpuSampler[] lightmapSmp = new GpuSampler[CACHE_SIZE];
    private final TextureSetup[] setups = new TextureSetup[CACHE_SIZE];
    private int nextEvict;
    private boolean scratchInUse;

    public static Matrix4f acquireIdentityMatrix() {
        return THREAD_CACHE.get().scratchMatrix.identity();
    }

    public static GlyphRenderCache currentThreadCache() {
        return THREAD_CACHE.get();
    }

    /**
     * Returns {@code true} only for vanilla {@link BakedSheetGlyph} renderables
     * ({@code GlyphInstance} / {@code EffectInstance}) which consume the pose matrix
     * synchronously without retaining a reference to it.
     */
    public static boolean isSafeScratchRenderable(TextRenderable renderable) {
        return renderable != null && SAFE_SCRATCH_RENDERABLE.get(renderable.getClass());
    }

    /**
     * Acquires the per-thread scratch identity matrix with re-entrancy protection; returns
     * {@code null} if a nested render call is already using the scratch matrix.
     */
    public Matrix4f tryAcquireScratchIdentityMatrix() {
        if (this.scratchInUse) {
            return null;
        }
        this.scratchInUse = true;
        return this.scratchMatrix.identity();
    }

    public void releaseScratchMatrix() {
        this.scratchInUse = false;
    }

    /**
     * Looks up or creates a {@link TextureSetup} via {@link TextureSetup#singleTextureWithLightmap},
     * preserving vanilla factory hooks while caching repeated lookups by identity.
     */
    public TextureSetup getOrCreateSingleTextureWithLightmap(
            GpuTextureView textureView,
            GpuSampler sampler,
            GpuTextureView lightmapView,
            GpuSampler lightmapSampler
    ) {
        return getOrCreateWithLightmapInternal(textureView, sampler, lightmapView, lightmapSampler, true);
    }

    /**
     * Looks up or creates a {@link TextureSetup} for {@code (textureView, sampler, lightmapView, lightmapSampler)}.
     * Evicts any stale/closed entries automatically so closed textures are never returned or leaked.
     */
    public TextureSetup getOrCreateWithLightmap(
            GpuTextureView textureView,
            GpuSampler sampler,
            GpuTextureView lightmapView,
            GpuSampler lightmapSampler
    ) {
        return getOrCreateWithLightmapInternal(textureView, sampler, lightmapView, lightmapSampler, false);
    }

    private TextureSetup getOrCreateWithLightmapInternal(
            GpuTextureView textureView,
            GpuSampler sampler,
            GpuTextureView lightmapView,
            GpuSampler lightmapSampler,
            boolean useVanillaFactory
    ) {
        if (textureView == null || sampler == null || lightmapView == null || lightmapSampler == null) {
            return useVanillaFactory
                    ? TextureSetup.singleTextureWithLightmap(textureView, sampler)
                    : new TextureSetup(textureView, null, lightmapView, sampler, null, lightmapSampler);
        }
        int freeSlot = -1;
        for (int i = 0; i < CACHE_SIZE; i++) {
            GpuTextureView t = tex0[i];
            if (t == null) {
                if (freeSlot == -1) {
                    freeSlot = i;
                }
                continue;
            }
            if (t.isClosed() || (lightmap[i] != null && lightmap[i].isClosed())) {
                clearSlot(i);
                if (freeSlot == -1) {
                    freeSlot = i;
                }
                continue;
            }
            if (t == textureView
                    && smp0[i] == sampler
                    && lightmap[i] == lightmapView
                    && lightmapSmp[i] == lightmapSampler) {
                return setups[i];
            }
        }

        TextureSetup created = useVanillaFactory
                ? TextureSetup.singleTextureWithLightmap(textureView, sampler)
                : new TextureSetup(textureView, null, lightmapView, sampler, null, lightmapSampler);
        if (!textureView.isClosed() && !lightmapView.isClosed()) {
            int slot = freeSlot != -1 ? freeSlot : (nextEvict++ & (CACHE_SIZE - 1));
            tex0[slot] = textureView;
            smp0[slot] = sampler;
            lightmap[slot] = lightmapView;
            lightmapSmp[slot] = lightmapSampler;
            setups[slot] = created;
        }
        return created;
    }

    public void clear() {
        for (int i = 0; i < CACHE_SIZE; i++) {
            clearSlot(i);
        }
        nextEvict = 0;
        scratchInUse = false;
    }

    private void clearSlot(int i) {
        tex0[i] = null;
        smp0[i] = null;
        lightmap[i] = null;
        lightmapSmp[i] = null;
        setups[i] = null;
    }
}
