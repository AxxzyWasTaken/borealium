package org.aurora.borealium.mixin.hudtext;

import net.minecraft.client.Options;
import net.minecraft.client.gui.font.FontManager;
import org.aurora.borealium.cpuopt.LightmapRenderStateCache;
import org.aurora.borealium.hudtext.PreparedTextEpoch;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hard-clears all {@code PreparedTextCache} entries and advances {@link PreparedTextEpoch}
 * whenever font packs reload, font options (Unicode / Japanese variants) change, or the
 * {@link FontManager} closes. Also invalidates {@link LightmapRenderStateCache} on resource
 * reload so resource-pack reload invalidation still fires when
 * {@code EntityRenderDispatcherCacheMixin} stands down under Polydium or Blindspot.
 */
@Mixin(value = FontManager.class, remap = false)
public abstract class FontManagerCacheInvalidateMixin {
    @Inject(method = "apply", at = @At("TAIL"), require = 0)
    private void borealium$clearPreparedTextOnFontReload(CallbackInfo ci) {
        PreparedTextEpoch.invalidateAll("FontManager.apply");
        LightmapRenderStateCache.onResourceReload();
    }

    @Inject(method = "updateOptions", at = @At("TAIL"), require = 0)
    private void borealium$clearPreparedTextOnFontOptions(Options options, CallbackInfo ci) {
        PreparedTextEpoch.invalidateAll("FontManager.updateOptions");
    }

    @Inject(method = "close", at = @At("HEAD"), require = 0)
    private void borealium$clearPreparedTextOnFontClose(CallbackInfo ci) {
        PreparedTextEpoch.invalidateAll("FontManager.close");
    }
}
