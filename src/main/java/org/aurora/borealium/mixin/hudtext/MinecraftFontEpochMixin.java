package org.aurora.borealium.mixin.hudtext;

import net.minecraft.client.Minecraft;
import org.aurora.borealium.hudtext.OffscreenHudCompositor;
import org.aurora.borealium.hudtext.PreparedTextEpoch;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Invalidates {@link PreparedTextEpoch} (and notifies {@link OffscreenHudCompositor})
 * immediately whenever GUI scale or display layout changes via {@link Minecraft#resizeGui()}.
 */
@Mixin(value = Minecraft.class, remap = false)
public abstract class MinecraftFontEpochMixin {
    @Inject(method = "resizeGui", at = @At("TAIL"), require = 0)
    private void borealium$invalidateOnGuiScaleChange(CallbackInfo ci) {
        PreparedTextEpoch.invalidateAll("Minecraft.resizeGui");
        OffscreenHudCompositor.getInstance().invalidate("Minecraft.resizeGui");
    }
}
