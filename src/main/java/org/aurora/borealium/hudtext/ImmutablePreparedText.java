package org.aurora.borealium.hudtext;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.font.EmptyArea;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.gui.navigation.ScreenRectangle;

import java.util.ArrayList;
import java.util.List;

/**
 * Immutable, flat-array snapshot of a shaped {@link Font.PreparedText} run.
 *
 * <p>Preserves exact vanilla {@link Font.GlyphVisitor} callback ordering
 * (pre-glyph background effects -> glyphs -> post-glyph underline/strikethrough effects
 * -> empty areas), caches the computed {@link ScreenRectangle} bounds once, and tracks
 * deduplicated {@link GpuTextureView}s so closed/reloaded font atlas textures are detected
 * and evicted before ever reaching submission.</p>
 */
public final class ImmutablePreparedText implements Font.PreparedText {
    private static final TextRenderable[] EMPTY_EFFECTS = new TextRenderable[0];
    private static final TextRenderable.Styled[] EMPTY_GLYPHS = new TextRenderable.Styled[0];
    private static final EmptyArea[] EMPTY_AREAS = new EmptyArea[0];
    private static final GpuTextureView[] EMPTY_VIEWS = new GpuTextureView[0];

    public static final ImmutablePreparedText EMPTY = new ImmutablePreparedText(
            EMPTY_EFFECTS, EMPTY_GLYPHS, EMPTY_EFFECTS, EMPTY_AREAS, null, EMPTY_VIEWS);

    private final TextRenderable[] preGlyphEffects;
    private final TextRenderable.Styled[] glyphs;
    private final TextRenderable[] postGlyphEffects;
    private final EmptyArea[] emptyAreas;
    private final ScreenRectangle bounds;
    private final GpuTextureView[] trackedTextureViews;

    private ImmutablePreparedText(
            TextRenderable[] preGlyphEffects,
            TextRenderable.Styled[] glyphs,
            TextRenderable[] postGlyphEffects,
            EmptyArea[] emptyAreas,
            ScreenRectangle bounds,
            GpuTextureView[] trackedTextureViews
    ) {
        this.preGlyphEffects = preGlyphEffects;
        this.glyphs = glyphs;
        this.postGlyphEffects = postGlyphEffects;
        this.emptyAreas = emptyAreas;
        this.bounds = bounds;
        this.trackedTextureViews = trackedTextureViews;
    }

    /**
     * Captures a vanilla {@link Font.PreparedText} into an immutable flat-array snapshot.
     */
    public static ImmutablePreparedText capture(Font.PreparedText source) {
        if (source == null) {
            return EMPTY;
        }
        if (source instanceof ImmutablePreparedText already) {
            return already;
        }
        CaptureVisitor visitor = new CaptureVisitor();
        source.visit(visitor);
        ScreenRectangle capturedBounds = source.bounds();

        TextRenderable[] pre = visitor.preGlyphEffects == null
                ? EMPTY_EFFECTS
                : visitor.preGlyphEffects.toArray(EMPTY_EFFECTS);
        TextRenderable.Styled[] gl = visitor.glyphs == null
                ? EMPTY_GLYPHS
                : visitor.glyphs.toArray(EMPTY_GLYPHS);
        TextRenderable[] post = visitor.postGlyphEffects == null
                ? EMPTY_EFFECTS
                : visitor.postGlyphEffects.toArray(EMPTY_EFFECTS);
        EmptyArea[] emp = visitor.emptyAreas == null
                ? EMPTY_AREAS
                : visitor.emptyAreas.toArray(EMPTY_AREAS);

        if (pre.length == 0 && gl.length == 0 && post.length == 0 && emp.length == 0 && capturedBounds == null) {
            return EMPTY;
        }

        GpuTextureView[] views = visitor.views == null
                ? EMPTY_VIEWS
                : visitor.views.toArray(EMPTY_VIEWS);
        return new ImmutablePreparedText(pre, gl, post, emp, capturedBounds, views);
    }

    /**
     * Returns {@code true} if every {@link GpuTextureView} referenced by this cached text
     * is still open; returns {@code false} if any backing font atlas texture was closed.
     */
    public boolean areTexturesAlive() {
        for (int i = 0; i < trackedTextureViews.length; i++) {
            GpuTextureView view = trackedTextureViews[i];
            if (view != null && view.isClosed()) {
                return false;
            }
        }
        return true;
    }

    @Override
    public void visit(Font.GlyphVisitor visitor) {
        for (int i = 0; i < preGlyphEffects.length; i++) {
            visitor.acceptEffect(preGlyphEffects[i]);
        }
        for (int i = 0; i < glyphs.length; i++) {
            visitor.acceptGlyph(glyphs[i]);
        }
        for (int i = 0; i < postGlyphEffects.length; i++) {
            visitor.acceptEffect(postGlyphEffects[i]);
        }
        for (int i = 0; i < emptyAreas.length; i++) {
            visitor.acceptEmptyArea(emptyAreas[i]);
        }
    }

    @Override
    public ScreenRectangle bounds() {
        return bounds;
    }

    public int glyphCount() {
        return glyphs.length;
    }

    public int effectCount() {
        return preGlyphEffects.length + postGlyphEffects.length;
    }

    public int emptyAreaCount() {
        return emptyAreas.length;
    }

    public int trackedTextureViewCount() {
        return trackedTextureViews.length;
    }

    private static final class CaptureVisitor implements Font.GlyphVisitor {
        private List<TextRenderable> preGlyphEffects;
        private List<TextRenderable.Styled> glyphs;
        private List<TextRenderable> postGlyphEffects;
        private List<EmptyArea> emptyAreas;
        private List<GpuTextureView> views;
        private boolean seenGlyph;

        @Override
        public void acceptGlyph(TextRenderable.Styled glyph) {
            if (glyph == null) {
                return;
            }
            seenGlyph = true;
            if (glyphs == null) {
                glyphs = new ArrayList<>(16);
            }
            glyphs.add(glyph);
            trackView(glyph.textureView());
        }

        @Override
        public void acceptEffect(TextRenderable effect) {
            if (effect == null) {
                return;
            }
            if (!seenGlyph) {
                if (preGlyphEffects == null) {
                    preGlyphEffects = new ArrayList<>(2);
                }
                preGlyphEffects.add(effect);
            } else {
                if (postGlyphEffects == null) {
                    postGlyphEffects = new ArrayList<>(2);
                }
                postGlyphEffects.add(effect);
            }
            trackView(effect.textureView());
        }

        @Override
        public void acceptEmptyArea(EmptyArea empty) {
            if (empty == null) {
                return;
            }
            if (emptyAreas == null) {
                emptyAreas = new ArrayList<>(4);
            }
            emptyAreas.add(empty);
        }

        private void trackView(GpuTextureView view) {
            if (view == null) {
                return;
            }
            if (views == null) {
                views = new ArrayList<>(2);
                views.add(view);
                return;
            }
            for (int i = 0; i < views.size(); i++) {
                if (views.get(i) == view) {
                    return;
                }
            }
            views.add(view);
        }
    }
}
