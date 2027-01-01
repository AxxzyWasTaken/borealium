package org.aurora.borealium.mixin.p2signopt;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.font.glyphs.BakedGlyph;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;
import org.aurora.borealium.signopt.FastOutlinePreparedText;
import org.aurora.borealium.signopt.SignFastPathConfig;
import org.aurora.borealium.signopt.SignOutlineGlyphBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Replaces vanilla's 8-pass, 8-tap {@link Font#prepare8xTextOutline} (9x total glyph quads per
 * glowing sign character) with a single-pass 4-tap cardinal outline (5x total glyph quads, 44.4%
 * vertex reduction, 8x fewer glyph lookups).
 *
 * <p>Disjoint from {@code FontPreparedTextCacheMixin} (which only wraps {@code prepareText}) and
 * automatically yields when {@code sf-plus} / {@code signs-faster} is loaded or when
 * {@code -Dborealium.signFastPath=false} / {@code -Dborealium.signFastOutline=false} is set.</p>
 */
@Mixin(value = Font.class, remap = false)
public abstract class SignOutlineFontMixin implements SignOutlineGlyphBridge {

    @Shadow
    private BakedGlyph getGlyph(int codePoint, Style style) {
        throw new AssertionError();
    }

    @Override
    public BakedGlyph borealium$getOutlineGlyph(int codePoint, Style style) {
        return this.getGlyph(codePoint, style);
    }

    @Inject(
            method = "prepare8xTextOutline(Lnet/minecraft/util/FormattedCharSequence;FFI)Lnet/minecraft/client/gui/Font$PreparedText;",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void borealium$fast4xCardinalOutline(
            FormattedCharSequence text,
            float x,
            float y,
            int outlineColor,
            CallbackInfoReturnable<Font.PreparedText> cir
    ) {
        if (!SignFastPathConfig.isFastOutlineEnabled()) {
            return;
        }
        cir.setReturnValue(FastOutlinePreparedText.prepare4xCardinals(this, text, x, y, outlineColor));
    }
}
