package org.aurora.borealium.mixin.hudtext;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.client.gui.Font;
import net.minecraft.util.FormattedCharSequence;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.hudtext.HudTextConfig;
import org.aurora.borealium.hudtext.PreparedTextCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Caches shaped {@link Font.PreparedText} runs per {@link Font} instance across both
 * {@code prepareText(String, ...)} and {@code prepareText(FormattedCharSequence, ...)} overloads.
 *
 * <p>Stays active even when {@code gnetum} or {@code exordium} is installed so text shaping
 * inside external HUD passes as well as 3D signs/nametags and menus still benefits. Yields
 * immediately with zero lambda allocation or locking when Polydium's own lock-free
 * {@code MixinPreparedTextCache} is present so text runs are never double-cached.</p>
 */
@Mixin(value = Font.class, remap = false)
public abstract class FontPreparedTextCacheMixin {
    @Shadow
    public abstract boolean isBidirectional();

    @Unique
    private volatile PreparedTextCache borealium$preparedTextCache;

    @Unique
    private PreparedTextCache borealium$getOrCreateCache() {
        PreparedTextCache cache = this.borealium$preparedTextCache;
        if (cache == null) {
            synchronized (this) {
                cache = this.borealium$preparedTextCache;
                if (cache == null) {
                    cache = new PreparedTextCache();
                    this.borealium$preparedTextCache = cache;
                }
            }
        }
        return cache;
    }

    @WrapMethod(method = "prepareText(Ljava/lang/String;FFIZI)Lnet/minecraft/client/gui/Font$PreparedText;", require = 0)
    private Font.PreparedText borealium$cachePrepareString(
            String text,
            float x,
            float y,
            int color,
            boolean dropShadow,
            int backgroundColor,
            Operation<Font.PreparedText> original
    ) {
        if (ModCompatMatrix.hasPolydiumSafe() || !HudTextConfig.isPreparedTextCacheEnabled()) {
            return original.call(text, x, y, color, dropShadow, backgroundColor);
        }
        return borealium$getOrCreateCache().getOrPrepareString(
                text,
                x,
                y,
                color,
                dropShadow,
                backgroundColor,
                this.isBidirectional(),
                () -> original.call(text, x, y, color, dropShadow, backgroundColor));
    }

    @WrapMethod(method = "prepareText(Lnet/minecraft/util/FormattedCharSequence;FFIZZI)Lnet/minecraft/client/gui/Font$PreparedText;", require = 0)
    private Font.PreparedText borealium$cachePrepareFormatted(
            FormattedCharSequence text,
            float x,
            float y,
            int color,
            boolean dropShadow,
            boolean includeEmpty,
            int backgroundColor,
            Operation<Font.PreparedText> original
    ) {
        if (ModCompatMatrix.hasPolydiumSafe() || !HudTextConfig.isPreparedTextCacheEnabled()) {
            return original.call(text, x, y, color, dropShadow, includeEmpty, backgroundColor);
        }
        return borealium$getOrCreateCache().getOrPrepareFormatted(
                text,
                x,
                y,
                color,
                dropShadow,
                includeEmpty,
                backgroundColor,
                () -> original.call(text, x, y, color, dropShadow, includeEmpty, backgroundColor));
    }
}
