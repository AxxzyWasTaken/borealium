package org.aurora.borealium.vk2;

import com.mojang.renderpearl.api.device.GpuSurface;

import java.util.Collection;

/**
 * Swapchain present-mode and image-count policy for uncapped Wayland/Vulkan presentation.
 *
 * <ul>
 *   <li>VSync ON ({@code enableVsync == true}): prefers {@code FIFO}, falling back to
 *       {@code FIFO_RELAXED}, {@code MAILBOX}, or {@code IMMEDIATE} if strictly necessary.</li>
 *   <li>VSync OFF ({@code enableVsync == false}): prefers {@code IMMEDIATE}, then {@code MAILBOX},
 *       then {@code FIFO_RELAXED}, then {@code FIFO}.</li>
 *   <li>For uncapped modes ({@code IMMEDIATE} / {@code MAILBOX}), targets {@code minImageCount >= 4}
 *       clamped cleanly to {@code [capsMin, capsMax == 0 ? max(6, capsMin) : max(capsMin, capsMax)]}
 *       so Wayland WSI (which supports up to 6 images on Aurora Mesa) avoids acquire stalls while
 *       strictly honoring Vulkan {@code VkSurfaceCapabilitiesKHR} bounds.</li>
 * </ul>
 */
public final class WaylandPresentPolicy {
    public static final int TARGET_UNCAPPED_MIN_IMAGES = 4;
    public static final int TARGET_VSYNC_MIN_IMAGES = 3;
    public static final int UNLIMITED_MAX_IMAGES_CAP = 6;

    private WaylandPresentPolicy() {
    }

    public static boolean isUncappedMode(GpuSurface.PresentMode mode) {
        return mode == GpuSurface.PresentMode.IMMEDIATE || mode == GpuSurface.PresentMode.MAILBOX;
    }

    /**
     * Selects the optimal supported {@link GpuSurface.PresentMode} for the requested VSync state.
     */
    public static GpuSurface.PresentMode selectPresentMode(
            Collection<GpuSurface.PresentMode> supportedModes,
            boolean enableVsync
    ) {
        if (supportedModes == null || supportedModes.isEmpty()) {
            throw new IllegalStateException("No supported presentation mode was found");
        }
        if (enableVsync) {
            if (supportedModes.contains(GpuSurface.PresentMode.FIFO)) {
                return GpuSurface.PresentMode.FIFO;
            }
            if (supportedModes.contains(GpuSurface.PresentMode.FIFO_RELAXED)) {
                return GpuSurface.PresentMode.FIFO_RELAXED;
            }
            if (supportedModes.contains(GpuSurface.PresentMode.MAILBOX)) {
                return GpuSurface.PresentMode.MAILBOX;
            }
            if (supportedModes.contains(GpuSurface.PresentMode.IMMEDIATE)) {
                return GpuSurface.PresentMode.IMMEDIATE;
            }
        } else {
            if (supportedModes.contains(GpuSurface.PresentMode.IMMEDIATE)) {
                return GpuSurface.PresentMode.IMMEDIATE;
            }
            if (supportedModes.contains(GpuSurface.PresentMode.MAILBOX)) {
                return GpuSurface.PresentMode.MAILBOX;
            }
            if (supportedModes.contains(GpuSurface.PresentMode.FIFO_RELAXED)) {
                return GpuSurface.PresentMode.FIFO_RELAXED;
            }
            if (supportedModes.contains(GpuSurface.PresentMode.FIFO)) {
                return GpuSurface.PresentMode.FIFO;
            }
        }
        throw new IllegalStateException("No supported presentation mode was found");
    }

    /**
     * Computes a Vulkan-spec-valid {@code VkSwapchainCreateInfoKHR.minImageCount} cleanly clamped
     * to {@code [capsMinImageCount, capsMaxImageCount == 0 ? max(6, capsMinImageCount) : max(capsMinImageCount, capsMaxImageCount)]}.
     */
    public static int selectMinImageCount(
            GpuSurface.PresentMode mode,
            int capsMinImageCount,
            int capsMaxImageCount,
            boolean uncappedOptimizationEnabled
    ) {
        int safeMin = Math.max(1, capsMinImageCount);
        int effectiveMax = (capsMaxImageCount <= 0)
                ? Math.max(UNLIMITED_MAX_IMAGES_CAP, safeMin)
                : Math.max(safeMin, capsMaxImageCount);

        int desired = (uncappedOptimizationEnabled && isUncappedMode(mode))
                ? TARGET_UNCAPPED_MIN_IMAGES
                : TARGET_VSYNC_MIN_IMAGES;

        if (desired < safeMin) {
            return safeMin;
        }
        if (desired > effectiveMax) {
            return effectiveMax;
        }
        return desired;
    }
}
