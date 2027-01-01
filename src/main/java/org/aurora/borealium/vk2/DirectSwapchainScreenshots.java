package org.aurora.borealium.vk2;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;

import java.util.ArrayDeque;
import java.util.function.Consumer;

/**
 * Screenshots copy the main target, usually between two frames. After a direct frame that target
 * still holds an older picture, so the request waits for one offscreen frame and is replayed at the
 * start of the frame after it.
 */
public final class DirectSwapchainScreenshots {
    private record Request(RenderTarget target, int downscaleFactor, Consumer<NativeImage> callback) {
    }

    private static final ArrayDeque<Request> PENDING = new ArrayDeque<>();
    private static boolean replaying;

    private DirectSwapchainScreenshots() {
    }

    /** Returns {@code true} if the request was queued and must not run now. */
    public static boolean defer(RenderTarget target, int downscaleFactor, Consumer<NativeImage> callback) {
        return !replaying
                && target == Minecraft.getInstance().gameRenderer.mainRenderTarget()
                && deferMainTarget(target, downscaleFactor, callback);
    }

    static boolean deferMainTarget(RenderTarget target, int downscaleFactor, Consumer<NativeImage> callback) {
        DirectSwapchain.disarm(DirectSwapchainPolicy.Fallback.SCREENSHOT);
        if (!DirectSwapchain.isMainStale()) {
            return false;
        }
        PENDING.add(new Request(target, downscaleFactor, callback));
        return true;
    }

    public static boolean hasPending() {
        return !PENDING.isEmpty();
    }

    public static boolean isReplaying() {
        return replaying;
    }

    /** Runs the queued requests if the last frame filled the main target. Called between frames. */
    public static void replay() {
        if (PENDING.isEmpty() || DirectSwapchain.isMainStale()) {
            return;
        }
        replaying = true;
        try {
            Request request;
            while ((request = PENDING.poll()) != null) {
                Screenshot.takeScreenshot(request.target(), request.downscaleFactor(), request.callback());
            }
        } finally {
            replaying = false;
        }
    }

    static void resetForTesting() {
        PENDING.clear();
        replaying = false;
    }
}
