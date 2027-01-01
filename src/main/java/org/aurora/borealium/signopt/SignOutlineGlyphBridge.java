package org.aurora.borealium.signopt;

import net.minecraft.client.gui.font.glyphs.BakedGlyph;
import net.minecraft.network.chat.Style;

/**
 * Bridge interface implemented by {@code SignOutlineFontMixin} on {@link net.minecraft.client.gui.Font}
 * so {@link FastOutlinePreparedText} can resolve baked glyphs in a single pass with zero lambda
 * allocation and zero inner classes inside {@code org.aurora.borealium.mixin.*}.
 */
public interface SignOutlineGlyphBridge {
    BakedGlyph borealium$getOutlineGlyph(int codePoint, Style style);
}
