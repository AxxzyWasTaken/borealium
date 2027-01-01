package org.aurora.borealium.mixin.p2vk;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.util.Util;
import org.aurora.borealium.vk2.DirectSwapchain;
import org.aurora.borealium.vk2.DirectSwapchainGameRendererAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = GameRenderer.class, remap = false)
public abstract class GameRendererDirectSwapchainMixin implements DirectSwapchainGameRendererAccess {
    @Shadow
    @Final
    private Minecraft minecraft;

    @Shadow
    private boolean hasWorldScreenshot;

    @Shadow
    private long lastScreenshotAttempt;

    @Inject(method = "render", at = @At("HEAD"), require = 1)
    private void borealium$noteMainTargetRefresh(CallbackInfo ci) {
        DirectSwapchain.onRenderStart();
    }

    /**
     * A new singleplayer world copies the main target for its icon, at most once per second. The
     * 50 ms margin covers the time between this check and vanilla's own.
     */
    @Override
    public boolean vk2$worldScreenshotDue() {
        return !this.hasWorldScreenshot
                && this.minecraft.isLocalServer()
                && Util.getMillis() - this.lastScreenshotAttempt >= 950L;
    }
}
