package org.aurora.borealium.signopt;

import com.mojang.blaze3d.font.GlyphInfo;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.gui.font.glyphs.BakedGlyph;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.network.chat.Style;
import net.minecraft.util.ARGB;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.FormattedCharSink;
import net.minecraft.util.Mth;

import java.util.ArrayList;
import java.util.List;

/**
 * Single-pass 4-tap cardinal glowing sign outline builder implementing {@link Font.PreparedText}.
 *
 * <p>Vanilla {@code Font.prepare8xTextOutline} traverses the {@link FormattedCharSequence} 8 times
 * (all 8 cardinal + diagonal neighbors around each glyph), looking up each {@link BakedGlyph}
 * 8 times, allocating 8 {@code Style.withColor} copies per glyph, and emitting 8 outline quads
 * (+ 1 center quad = 9 quads per character). This implementation performs a single traversal,
 * resolves each glyph and outlined {@link Style} once, skips empty/space glyphs on the first tap,
 * and emits 4 cardinal outline quads {@code (-d,0), (+d,0), (0,-d), (0,+d)} — cutting outline
 * glyph quads by 50% (total glowing sign glyph vertices by 44.4%) and glyph lookups by 8x while
 * preserving crisp, unbroken 1px cardinal outlines on Minecraft's pixel font.</p>
 */
public final class FastOutlinePreparedText implements Font.PreparedText {
    public static final int VANILLA_OUTLINE_TAPS = 8;
    public static final int FAST_OUTLINE_TAPS = 4;

    private final List<TextRenderable.Styled> glyphs;
    private final float left;
    private final float top;
    private final float right;
    private final float bottom;

    private FastOutlinePreparedText(
            List<TextRenderable.Styled> glyphs,
            float left,
            float top,
            float right,
            float bottom
    ) {
        this.glyphs = glyphs;
        this.left = left;
        this.top = top;
        this.right = right;
        this.bottom = bottom;
    }

    /**
     * Builds a 4-tap cardinal outline {@link Font.PreparedText} in a single pass over {@code text}.
     */
    public static FastOutlinePreparedText prepare4xCardinals(
            SignOutlineGlyphBridge glyphSource,
            FormattedCharSequence text,
            float x,
            float y,
            int outlineColor
    ) {
        SignFastPathConfig.recordFastOutlineBuilt();
        OutlineSink sink = new OutlineSink(glyphSource, x, y, outlineColor);
        if (text != null && text != FormattedCharSequence.EMPTY) {
            text.accept(sink);
        }
        return sink.build();
    }

    @Override
    public void visit(Font.GlyphVisitor visitor) {
        List<TextRenderable.Styled> list = this.glyphs;
        for (int i = 0, len = list.size(); i < len; i++) {
            visitor.acceptGlyph(list.get(i));
        }
    }

    @Override
    public ScreenRectangle bounds() {
        if (this.left >= this.right || this.top >= this.bottom) {
            return null;
        }
        int x0 = Mth.floor(this.left);
        int y0 = Mth.floor(this.top);
        int x1 = Mth.ceil(this.right);
        int y1 = Mth.ceil(this.bottom);
        return new ScreenRectangle(x0, y0, x1 - x0, y1 - y0);
    }

    public int glyphCount() {
        return this.glyphs.size();
    }

    /**
     * Computes exact shadow color parity with vanilla {@code Font$PreparedTextBuilder.getShadowColor}
     * when {@code drawShadow == false}.
     */
    static int computeOutlineShadowColor(Style style, int outlineColor) {
        Integer styleShadow = style.getShadowColor();
        if (styleShadow == null) {
            return 0;
        }
        float alpha = ARGB.alphaFloat(outlineColor);
        if (alpha != 1.0f) {
            float shadowAlpha = ARGB.alphaFloat(styleShadow);
            return ARGB.color(ARGB.as8BitChannel(alpha * shadowAlpha), styleShadow);
        }
        return styleShadow;
    }

    private static final class OutlineSink implements FormattedCharSink {
        private final SignOutlineGlyphBridge glyphSource;
        private final float baseY;
        private final int outlineColor;
        private final List<TextRenderable.Styled> glyphs = new ArrayList<>(32);

        private float cursorX;
        private float left = Float.MAX_VALUE;
        private float top = Float.MAX_VALUE;
        private float right = -Float.MAX_VALUE;
        private float bottom = -Float.MAX_VALUE;

        private Style lastRawStyle;
        private Style lastOutlinedStyle;
        private int lastShadowColor;

        OutlineSink(SignOutlineGlyphBridge glyphSource, float startX, float y, int outlineColor) {
            this.glyphSource = glyphSource;
            this.cursorX = startX;
            this.baseY = y;
            this.outlineColor = outlineColor;
        }

        @Override
        public boolean accept(int index, Style style, int codePoint) {
            BakedGlyph glyph = this.glyphSource.borealium$getOutlineGlyph(codePoint, style);
            if (glyph == null) {
                return true;
            }
            GlyphInfo info = glyph.info();
            boolean bold = style.isBold();
            float advance = info.getAdvance(bold);
            float shadowOffset = info.getShadowOffset();
            float boldOffset = bold ? info.getBoldOffset() : 0.0f;

            Style outlinedStyle;
            int shadowColor;
            if (style == this.lastRawStyle) {
                outlinedStyle = this.lastOutlinedStyle;
                shadowColor = this.lastShadowColor;
            } else {
                outlinedStyle = style.withColor(this.outlineColor);
                shadowColor = computeOutlineShadowColor(outlinedStyle, this.outlineColor);
                this.lastRawStyle = style;
                this.lastOutlinedStyle = outlinedStyle;
                this.lastShadowColor = shadowColor;
            }

            float cx = this.cursorX;
            float cy = this.baseY;
            this.cursorX = cx + advance;

            // Tap 1: Left (-shadowOffset, 0). If glyph is empty (e.g. space), skip remaining 3 taps.
            TextRenderable.Styled g0 = glyph.createGlyph(
                    cx - shadowOffset, cy, this.outlineColor, shadowColor, outlinedStyle, boldOffset, shadowOffset);
            if (g0 == null) {
                return true;
            }
            addGlyph(g0);

            // Tap 2: Right (+shadowOffset, 0)
            TextRenderable.Styled g1 = glyph.createGlyph(
                    cx + shadowOffset, cy, this.outlineColor, shadowColor, outlinedStyle, boldOffset, shadowOffset);
            if (g1 != null) {
                addGlyph(g1);
            }

            // Tap 3: Up (0, -shadowOffset)
            TextRenderable.Styled g2 = glyph.createGlyph(
                    cx, cy - shadowOffset, this.outlineColor, shadowColor, outlinedStyle, boldOffset, shadowOffset);
            if (g2 != null) {
                addGlyph(g2);
            }

            // Tap 4: Down (0, +shadowOffset)
            TextRenderable.Styled g3 = glyph.createGlyph(
                    cx, cy + shadowOffset, this.outlineColor, shadowColor, outlinedStyle, boldOffset, shadowOffset);
            if (g3 != null) {
                addGlyph(g3);
            }
            return true;
        }

        private void addGlyph(TextRenderable.Styled styled) {
            this.glyphs.add(styled);
            float gl = styled.left();
            float gt = styled.top();
            float gr = styled.right();
            float gb = styled.bottom();
            if (gl < this.left) this.left = gl;
            if (gt < this.top) this.top = gt;
            if (gr > this.right) this.right = gr;
            if (gb > this.bottom) this.bottom = gb;
        }

        FastOutlinePreparedText build() {
            return new FastOutlinePreparedText(this.glyphs, this.left, this.top, this.right, this.bottom);
        }
    }
}
