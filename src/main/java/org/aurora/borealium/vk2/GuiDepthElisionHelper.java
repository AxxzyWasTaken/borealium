package org.aurora.borealium.vk2;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.minecraft.client.Minecraft;
import org.aurora.borealium.compat.ModCompatMatrix;

import java.util.List;
import java.util.OptionalDouble;
import java.util.function.Predicate;

/**
 * Coordinates dead 2D GUI depth clear and depth attachment elimination.
 *
 * <p>When no queued GUI draw in a range requires a depth buffer
 * ({@code pipeline.wantsDepthTexture() == false}), the pre-GUI depth clear and
 * the {@code MainTarget} depth attachment are both omitted. If a modded GUI pipeline
 * requests depth testing/writing, the deferred clear is lazily fused into that
 * render pass via {@code OptionalDouble.of(clearDepth)} ({@code LOAD_OP_CLEAR}).</p>
 *
 * <p>When a blur post-process mod ({@code blur} or {@code polyblur}) is installed,
 * elision stays active during gameplay (no open screen or overlay) and yields safely
 * whenever a screen/overlay is open plus through {@link DirectSwapchainPolicy.ScreenBlurGate}'s
 * close-grace window so blur fade-out passes always see an intact depth buffer.</p>
 */
public final class GuiDepthElisionHelper {
    private static final DirectSwapchainPolicy.ScreenBlurGate BLUR_GATE =
            new DirectSwapchainPolicy.ScreenBlurGate();

    private static Object deferredDepthTexture;
    private static double deferredClearDepth;
    private static boolean hasDeferredClear;

    private GuiDepthElisionHelper() {
    }

    /**
     * Returns whether an installed blur mod may still read/blur the main target on this frame
     * (screen/overlay open or within {@link DirectSwapchainPolicy.ScreenBlurGate#CLOSE_GRACE_NANOS}
     * after closing a screen).
     *
     * <p>Safe to call multiple times within the same frame (3-argument gate update is idempotent
     * per frame).</p>
     */
    public static boolean isBlurModBlocking(
            boolean hasBlurMod, boolean hasOpenScreen, long nowNanos) {
        return BLUR_GATE.update(hasBlurMod, hasOpenScreen, nowNanos);
    }

    /**
     * Pure predicate deciding whether GUI depth clear/attachment elision is eligible on the
     * current frame using the shared {@link DirectSwapchainPolicy.ScreenBlurGate}.
     */
    public static boolean canElideGuiDepth(
            boolean enabled,
            boolean hasBlurMod,
            boolean hasOpenScreen,
            boolean hasPanorama,
            long nowNanos) {
        return canElideGuiDepthWithGate(
                BLUR_GATE, enabled, hasBlurMod, hasOpenScreen, hasPanorama, nowNanos);
    }

    /**
     * Pure predicate with an explicit {@link DirectSwapchainPolicy.ScreenBlurGate} for
     * isolated callers and deterministic unit tests.
     */
    public static boolean canElideGuiDepthWithGate(
            DirectSwapchainPolicy.ScreenBlurGate gate,
            boolean enabled,
            boolean hasBlurMod,
            boolean hasOpenScreen,
            boolean hasPanorama,
            long nowNanos) {
        if (!enabled || hasPanorama) {
            return false;
        }
        if (gate == null) {
            return !hasBlurMod || !hasOpenScreen;
        }
        return !gate.update(hasBlurMod, hasOpenScreen, nowNanos);
    }

    /**
     * Returns {@code true} if Minecraft currently has an open screen or overlay.
     * Safe in offline unit-test environments without a booted {@link Minecraft} instance.
     */
    public static boolean isScreenOpenSafe() {
        try {
            Minecraft mc = Minecraft.getInstance();
            return mc != null
                    && mc.gui != null
                    && (mc.gui.screen() != null || mc.gui.overlay() != null);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Returns {@code true} if a title-screen panorama is active on the current frame.
     * Safe in offline unit-test environments without a booted {@link Minecraft} instance.
     */
    public static boolean hasPanoramaSafe() {
        try {
            Minecraft mc = Minecraft.getInstance();
            return mc != null
                    && mc.gameRenderer != null
                    && mc.gameRenderer.gameRenderState() != null
                    && mc.gameRenderer.gameRenderState().guiRenderState != null
                    && mc.gameRenderer.gameRenderState().guiRenderState.panoramaRenderState != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Runtime check for whether an installed blur mod is currently blocking GUI depth elision
     * or ephemeral GUI depth discard on the active frame.
     */
    public static boolean isBlurModBlockingCurrentFrame() {
        boolean hasBlurMod = ModCompatMatrix.hasBlurModSafe();
        if (!hasBlurMod) {
            return false;
        }
        boolean screenOpen = isScreenOpenSafe();
        long nowNanos = BLUR_GATE.needsTimestamp(true, screenOpen) ? System.nanoTime() : 0L;
        return isBlurModBlocking(true, screenOpen, nowNanos);
    }

    /**
     * Runtime check for whether GUI depth clear/attachment elision is eligible on the active frame.
     */
    public static boolean canElideGuiDepthCurrentFrame(boolean checkPanorama) {
        boolean enabled = VulkanFastPathConfig.isGuiDepthElisionEnabled();
        if (!enabled) {
            return false;
        }
        boolean hasPanorama = checkPanorama && hasPanoramaSafe();
        if (hasPanorama) {
            return false;
        }
        boolean hasBlurMod = ModCompatMatrix.hasBlurModSafe();
        if (!hasBlurMod) {
            return true;
        }
        boolean screenOpen = isScreenOpenSafe();
        long nowNanos = BLUR_GATE.needsTimestamp(true, screenOpen) ? System.nanoTime() : 0L;
        return canElideGuiDepth(true, true, screenOpen, false, nowNanos);
    }

    /**
     * Scans a {@code GuiRenderer.draws} slice {@code [start, end)} via {@link GuiDrawVk2Access}
     * without requiring a lambda or inner class inside {@code GuiRendererDepthMixin}.
     */
    public static boolean anyVk2DrawNeedsDepth(List<?> draws, int start, int end) {
        if (draws == null || draws.isEmpty()) {
            return false;
        }
        int clampedStart = Math.max(0, start);
        int clampedEnd = Math.min(draws.size(), end);
        for (int i = clampedStart; i < clampedEnd; i++) {
            Object draw = draws.get(i);
            if (draw == null) {
                continue;
            }
            if (!(draw instanceof GuiDrawVk2Access access)) {
                // Conservative fallback if duck interface is unexpectedly absent
                return true;
            }
            RenderPipeline pipeline = access.vk2$pipeline();
            if (pipeline == null || pipeline.wantsDepthTexture()) {
                return true;
            }
        }
        return false;
    }

    static void resetBlurGateForTesting() {
        BLUR_GATE.update(false, false, 0L);
    }

    /**
     * Returns {@code true} if any element in {@code items[start..end)} satisfies
     * {@code needsDepth}.
     */
    public static <T> boolean anyDrawNeedsDepth(List<T> items, int start, int end, Predicate<T> needsDepth) {
        if (items == null || items.isEmpty()) {
            return false;
        }
        int clampedStart = Math.max(0, start);
        int clampedEnd = Math.min(items.size(), end);
        for (int i = clampedStart; i < clampedEnd; i++) {
            T item = items.get(i);
            if (item != null && needsDepth.test(item)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Pure predicate helper for unit tests: returns {@code true} if depth attachment
     * can be safely elided for the given pipeline depth-usage flags.
     */
    public static boolean canElideDepthAttachment(boolean[] drawWantsDepth) {
        if (!VulkanFastPathConfig.isGuiDepthElisionEnabled()) {
            return false;
        }
        if (drawWantsDepth == null) {
            return true;
        }
        for (boolean wants : drawWantsDepth) {
            if (wants) {
                return false;
            }
        }
        return true;
    }

    public static void markPreGuiDepthClearDeferred(Object depthTexture, double clearDepth) {
        deferredDepthTexture = depthTexture;
        deferredClearDepth = clearDepth;
        hasDeferredClear = depthTexture != null;
        if (hasDeferredClear && VulkanFastPathConfig.statsEnabled) {
            VulkanFastPathConfig.STAT_GUI_DEPTH_CLEARS_ELIDED.incrementAndGet();
        }
    }

    public static boolean hasDeferredPreGuiDepthClear() {
        return hasDeferredClear;
    }

    /**
     * Consumes the deferred pre-GUI depth clear if it matches {@code depthTexture},
     * returning the exact clear depth (e.g. {@code 0.0} for Reversed-Z) to pass into
     * {@code RenderPassDescriptor} as {@code LOAD_OP_CLEAR}.
     */
    public static OptionalDouble consumeDeferredPreGuiDepthClear(Object depthTexture) {
        if (hasDeferredClear && depthTexture != null && depthTexture == deferredDepthTexture) {
            double d = deferredClearDepth;
            hasDeferredClear = false;
            deferredDepthTexture = null;
            return OptionalDouble.of(d);
        }
        return OptionalDouble.empty();
    }

    public static void endGuiPhase() {
        hasDeferredClear = false;
        deferredDepthTexture = null;
        deferredClearDepth = 0.0;
    }
}
