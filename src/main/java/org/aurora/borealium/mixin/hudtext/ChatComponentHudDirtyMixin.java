package org.aurora.borealium.mixin.hudtext;

import net.minecraft.client.gui.components.ChatComponent;
import net.minecraft.client.multiplayer.chat.GuiMessageSource;
import net.minecraft.client.multiplayer.chat.GuiMessageTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MessageSignature;
import org.aurora.borealium.hudtext.OffscreenHudCompositor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Instantly invalidates Borealium's offscreen HUD cache whenever chat messages arrive, are
 * deleted/cleared, scrolled, or rescaled.
 *
 * <p>Automatically stands down in {@code BorealiumMixinPlugin} when {@code gnetum} or
 * {@code exordium} is installed.</p>
 */
@Mixin(value = ChatComponent.class, remap = false)
public abstract class ChatComponentHudDirtyMixin {
    @Inject(method = "addMessage", at = @At("HEAD"), require = 0)
    private void borealium$invalidateOnAddChatMessage(
            Component message,
            MessageSignature signature,
            GuiMessageSource source,
            GuiMessageTag tag,
            CallbackInfo ci
    ) {
        OffscreenHudCompositor.getInstance().invalidate("ChatComponent.addMessage");
    }

    @Inject(method = "clearMessages", at = @At("HEAD"), require = 0)
    private void borealium$invalidateOnClearChat(boolean clearSentHistory, CallbackInfo ci) {
        OffscreenHudCompositor.getInstance().invalidate("ChatComponent.clearMessages");
    }

    @Inject(method = "deleteMessage", at = @At("HEAD"), require = 0)
    private void borealium$invalidateOnDeleteChat(MessageSignature signature, CallbackInfo ci) {
        OffscreenHudCompositor.getInstance().invalidate("ChatComponent.deleteMessage");
    }

    @Inject(method = "scrollChat", at = @At("HEAD"), require = 0)
    private void borealium$invalidateOnScrollChat(int amount, CallbackInfo ci) {
        OffscreenHudCompositor.getInstance().invalidate("ChatComponent.scrollChat");
    }

    @Inject(method = "resetChatScroll", at = @At("HEAD"), require = 0)
    private void borealium$invalidateOnResetChatScroll(CallbackInfo ci) {
        OffscreenHudCompositor.getInstance().invalidate("ChatComponent.resetChatScroll");
    }

    @Inject(method = "rescaleChat", at = @At("HEAD"), require = 0)
    private void borealium$invalidateOnRescaleChat(CallbackInfo ci) {
        OffscreenHudCompositor.getInstance().invalidate("ChatComponent.rescaleChat");
    }
}
