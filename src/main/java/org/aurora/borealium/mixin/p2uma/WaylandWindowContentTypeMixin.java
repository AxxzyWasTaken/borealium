package org.aurora.borealium.mixin.p2uma;

import com.mojang.blaze3d.platform.DisplayData;
import com.mojang.blaze3d.platform.MonitorManager;
import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.platform.WindowEventHandler;
import com.mojang.renderpearl.api.device.GpuBackend;
import org.aurora.borealium.uma.WaylandDirectScanoutBridge;
import org.aurora.borealium.vk2.PolydiumPresentAsyncPolicy;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Attaches {@code wp_content_type_v1} ({@code game}) and full-surface opaque region hints to
 * Minecraft's SDL3 Wayland window so compositors like Hyprland can enable direct scanout
 * straight to the display controller with zero compositor GPU pass.
 *
 * <p>Cleanly detaches owned Wayland proxies on {@link Window#close()} before
 * {@code SDL_DestroyWindow} runs, and safely no-ops on X11/macOS/Windows/headless runtimes.</p>
 */
@Mixin(Window.class)
public abstract class WaylandWindowContentTypeMixin {
    @Shadow
    @Final
    private long handle;

    @Shadow
    private int width;

    @Shadow
    private int height;

    @Shadow
    private int framebufferWidth;

    @Shadow
    private int framebufferHeight;

    @Shadow
    private boolean fullscreenRequested;

    @Shadow
    private boolean fullscreen;

    @Inject(
            method = "<init>(Lcom/mojang/blaze3d/platform/WindowEventHandler;Lcom/mojang/blaze3d/platform/DisplayData;Ljava/lang/String;ZLjava/lang/String;Lcom/mojang/blaze3d/platform/MonitorManager;Lcom/mojang/renderpearl/api/device/GpuBackend;I)V",
            at = @At("RETURN")
    )
    private void borealium$attachWaylandContentType(
            WindowEventHandler eventHandler,
            DisplayData displayData,
            String fullscreenVideoModeString,
            boolean allowWindowIcon,
            String title,
            MonitorManager monitorManager,
            GpuBackend backend,
            int flags,
            CallbackInfo ci
    ) {
        WaylandDirectScanoutBridge.attachGameWindow(
                this.handle,
                this.width,
                this.height,
                this.framebufferWidth,
                this.framebufferHeight
        );
    }

    @Inject(method = "updateFullscreenIfChanged()V", at = @At("HEAD"), require = 0)
    private void borealium$drainPresentBeforeFullscreenChange(CallbackInfo ci) {
        if (this.fullscreenRequested != this.fullscreen) {
            PolydiumPresentAsyncPolicy.onBeforeFullscreenTransition();
        }
    }

    @Inject(method = "setMode()V", at = @At("HEAD"), require = 0)
    private void borealium$drainPresentBeforeSetMode(CallbackInfo ci) {
        PolydiumPresentAsyncPolicy.onBeforeFullscreenTransition();
    }

    @Inject(
            method = {
                    "onResize(II)V",
                    "onFramebufferResize(II)V",
                    "updateFullscreenState()V",
                    "setMode()V"
            },
            at = @At("RETURN"),
            require = 0
    )
    private void borealium$updateWaylandOpaqueRegion(CallbackInfo ci) {
        WaylandDirectScanoutBridge.updateGameWindow(
                this.handle,
                this.width,
                this.height,
                this.framebufferWidth,
                this.framebufferHeight
        );
    }

    @Inject(method = "close()V", at = @At("HEAD"))
    private void borealium$detachWaylandContentType(CallbackInfo ci) {
        WaylandDirectScanoutBridge.detachGameWindow(this.handle);
    }
}
