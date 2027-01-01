package org.aurora.borealium.vk2;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.device.SurfaceException;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.GameRenderState;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.gpudriven.GpuDrivenCaps;
import org.aurora.borealium.mixin.p2vk.GuiRenderStateBlurAccessor;
import org.aurora.borealium.vk.VulkanHiZController;
import org.aurora.borealium.vk2.DirectSwapchainPolicy.Fallback;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/** Collects the per-frame gates from Minecraft and acquires the swapchain image for the encoder. */
public final class DirectSwapchainFrame {
    private static final Logger LOGGER = LoggerFactory.getLogger("borealium-vk2");

    private static final DirectSwapchainPolicy.FrameState STATE = new DirectSwapchainPolicy.FrameState();
    private static final DirectSwapchainPolicy.ScreenBlurGate BLUR_GATE = new DirectSwapchainPolicy.ScreenBlurGate();
    private static Boolean incompatibleModLoaded;
    private static GpuSurface surface;
    private static boolean prevShouldRenderLevel;
    private static boolean beginSawPreRenderBlur;

    /** Polydium then translates dynamic rendering into render passes, which this path was not built for. */
    private static final boolean FORCED_LEGACY_PASSES = Boolean.getBoolean("polydium.vulkan.legacyRenderPasses");

    private DirectSwapchainFrame() {
    }

    /** Called right before {@code GameRenderer.render()} inside {@code Minecraft.renderFrame()}. */
    public static void begin(
            GameRenderer renderer, GpuSurface windowSurface, Window window, boolean surfaceUsable, boolean frameCapture) {
        surface = windowSurface;
        DirectSwapchainPolicy.FrameState s = STATE;
        s.configured = DirectSwapchain.isConfigured();
        boolean ephemeralConfigured = EphemeralMainDepth.isConfigured();
        if (!s.configured && !ephemeralConfigured) {
            DirectSwapchain.beginFrame(s, 0L, 0L);
            EphemeralMainDepth.beginFrame(0L, false, false, false, false, false, false, false);
            return;
        }

        if (s.configured) {
            DirectSwapchainScreenshots.replay();
        }

        VulkanCommandEncoderVk2Access encoder =
                VulkanEncoderResolver.unwrap(RenderSystem.getDevice().createCommandEncoder());
        boolean directFastPaths = encoder != null && encoder.vk2$canRenderDirect() && !FORCED_LEGACY_PASSES;
        boolean ephemeralFastPaths = encoder != null && encoder.vk2$canUseEphemeralMainDepth() && !FORCED_LEGACY_PASSES;

        GameRenderState render = renderer.gameRenderState();
        RenderTarget main = renderer.mainRenderTarget();
        long mainColor = 0L;
        long mainDepth = 0L;
        boolean mainIsRgba8 = false;
        if (main.getColorTexture() instanceof VulkanGpuTexture color
                && main.getDepthTexture() instanceof VulkanGpuTexture depth) {
            mainIsRgba8 = color.getFormat() == GpuFormat.RGBA8_UNORM
                    && color.getMipLevels() == 1
                    && color.getDepthOrLayers() == 1;
            mainColor = color.vkImage();
            mainDepth = depth.vkImage();
        } else if (main.getDepthTexture() instanceof VulkanGpuTexture depth) {
            mainDepth = depth.vkImage();
        }

        boolean irisShaders = ModCompatMatrix.isIrisShaderActive();
        boolean incompatibleMod = isIncompatibleModLoaded();
        boolean mainColorReadPrevFrame = DirectSwapchain.wasMainColorReadSinceLastBegin();
        boolean shouldRenderLevel = render.shouldRenderLevel;
        boolean worldJoinedThisFrame = shouldRenderLevel && !prevShouldRenderLevel;
        prevShouldRenderLevel = shouldRenderLevel;

        boolean hasBlurMod = ModCompatMatrix.hasBlurModSafe();
        boolean screenOpen = hasBlurMod && isScreenOpen();
        boolean preRenderBlurStratum = ((GuiRenderStateBlurAccessor) render.guiRenderState)
                .borealium$firstStratumAfterBlur() != Integer.MAX_VALUE;
        beginSawPreRenderBlur = preRenderBlurStratum;

        long nowNanos = (worldJoinedThisFrame || BLUR_GATE.needsTimestamp(hasBlurMod, screenOpen))
                ? System.nanoTime()
                : 0L;
        if (worldJoinedThisFrame) {
            BLUR_GATE.noteWorldJoin(nowNanos);
        }
        boolean modBlur = hasBlurMod
                && BLUR_GATE.update(true, screenOpen, mainColorReadPrevFrame, nowNanos);
        boolean settleOrPostBlur = BLUR_GATE.updateSettleAndPostRenderBlur(
                mainColorReadPrevFrame, preRenderBlurStratum, nowNanos);
        boolean menuBlur = modBlur || settleOrPostBlur;
        boolean screenshotPending = DirectSwapchainScreenshots.hasPending()
                || render.shouldRenderLevel
                        && renderer instanceof DirectSwapchainGameRendererAccess access
                        && access.vk2$worldScreenshotDue();
        boolean gpuDriven = GpuDrivenCaps.isGpuDrivenActive() || VulkanHiZController.isActive();

        if (encoder != null) {
            encoder.vk2$pruneDiscardedMainDepth(mainDepth);
        }
        EphemeralMainDepth.beginFrame(
                mainDepth,
                ephemeralFastPaths,
                irisShaders,
                incompatibleMod,
                gpuDriven,
                render.shouldRenderLevel,
                screenshotPending || frameCapture,
                menuBlur);

        if (!s.configured) {
            DirectSwapchain.beginFrame(s, mainColor, mainDepth);
            return;
        }

        s.fastPathsAvailable = directFastPaths;

        DirectSwapchainSurfaceAccess vkSurface = resolve(windowSurface);
        s.vulkanSurface = vkSurface != null;
        s.swapchainUsageSupported = vkSurface != null && vkSurface.vk2$directUsageSupported();
        // Polydium defers the acquire past rendering; the encoder then acquires at the first main pass.
        s.surfaceReady = surfaceUsable
                && !window.isIconified()
                && windowSurface.currentConfiguration().isPresent()
                && (windowSurface.isAcquired() || ModCompatMatrix.hasPolydiumSafe());

        int width = render.windowRenderState.width;
        int height = render.windowRenderState.height;
        s.sizesMatch = vkSurface != null
                && width > 0 && height > 0
                && main.width == width && main.height == height
                && vkSurface.vk2$swapchainWidth() == width && vkSurface.vk2$swapchainHeight() == height;
        s.mainIsRgba8 = mainIsRgba8;

        s.irisShaders = irisShaders;
        s.incompatibleMod = incompatibleMod;
        s.improvedTransparency = render.optionsRenderState.improvedTransparency;
        s.postEffect = render.shouldRenderLevel && !render.requestedPostEffects.isEmpty();
        s.menuBlur = menuBlur;
        s.screenshotPending = screenshotPending;
        s.frameCapture = frameCapture;
        s.gpuDriven = gpuDriven;
        DirectSwapchain.beginFrame(s, mainColor, mainDepth);
    }

    /** Called right after {@code GameRenderer.render()}. */
    public static void afterRender() {
        afterRender(null);
    }

    /**
     * Called right after {@code GameRenderer.render()}. Detects late blur strata submitted during
     * rendering (when {@code firstStratumAfterBlur} was still {@code Integer.MAX_VALUE} in
     * {@link #begin}) so subsequent frames stay cleanly on {@link Fallback#MENU_BLUR} instead of
     * repeatedly tripping {@link Fallback#MAIN_SAMPLED}.
     */
    public static void afterRender(GameRenderer renderer) {
        if (!beginSawPreRenderBlur && renderer != null) {
            GameRenderState render = renderer.gameRenderState();
            if (render != null
                    && render.guiRenderState != null
                    && ((GuiRenderStateBlurAccessor) render.guiRenderState).borealium$firstStratumAfterBlur()
                            != Integer.MAX_VALUE) {
                BLUR_GATE.notePostRenderBlur(System.nanoTime());
            }
        }
        DirectSwapchain.disarm(Fallback.NO_MAIN_PASS);
        EphemeralMainDepth.endFrame();
    }

    /** Makes sure this frame owns a swapchain image; disarms and returns {@code null} if it cannot. */
    public static DirectSwapchainSurfaceAccess acquire() {
        GpuSurface current = surface;
        DirectSwapchainSurfaceAccess vkSurface = resolve(current);
        if (vkSurface == null) {
            DirectSwapchain.disarm(Fallback.NOT_VULKAN_SURFACE);
            return null;
        }
        if (!current.isAcquired()) {
            if (current.isSuboptimal()) {
                // Leave it to the normal acquire after rendering, which reconfigures first.
                DirectSwapchain.disarm(Fallback.SURFACE_NOT_READY);
                return null;
            }
            try {
                current.acquireNextTexture();
            } catch (SurfaceException e) {
                // The surface marked itself out of date, so the normal path reconfigures it.
                DirectSwapchain.disarm(Fallback.ACQUIRE_FAILED);
                return null;
            }
            DirectSwapchain.markAcquiredHere();
        }
        if (vkSurface.vk2$acquiredImage() == 0L || vkSurface.vk2$acquiredImageView() == 0L) {
            DirectSwapchain.disarm(Fallback.ACQUIRE_FAILED);
            return null;
        }
        return vkSurface;
    }

    private static DirectSwapchainSurfaceAccess resolve(GpuSurface candidate) {
        return candidate instanceof DirectSwapchainFrontAccess front
                && front.vk2$backend() instanceof DirectSwapchainSurfaceAccess access
                ? access
                : null;
    }

    private static boolean isIncompatibleModLoaded() {
        Boolean cached = incompatibleModLoaded;
        if (cached == null) {
            List<String> found =
                    DirectSwapchainPolicy.findIncompatibleMods(FabricLoader.getInstance()::isModLoaded);
            if (!found.isEmpty()) {
                LOGGER.info("[borealium-vk2] Direct-to-swapchain: incompatible mods: {}", String.join(", ", found));
            }
            cached = !found.isEmpty();
            incompatibleModLoaded = cached;
        }
        return cached;
    }

    private static boolean isScreenOpen() {
        Minecraft minecraft = Minecraft.getInstance();
        return minecraft != null
                && minecraft.gui != null
                && (minecraft.gui.screen() != null || minecraft.gui.overlay() != null);
    }
}
