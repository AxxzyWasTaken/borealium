package org.aurora.borealium.uma;

import org.aurora.borealium.ffm.NativeFfmBridge;
import org.aurora.borealium.vk2.PolydiumPresentThreadBridge;
import org.lwjgl.sdl.SDLInit;
import org.lwjgl.sdl.SDLProperties;
import org.lwjgl.sdl.SDLVideo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Unlocks Wayland/Hyprland Direct Scanout on Minecraft's SDL3 Wayland toplevel by attaching
 * {@code wp_content_type_v1} ({@code game}) and reinforcing a full-surface opaque region
 * ({@code wl_surface::set_opaque_region}).
 *
 * <p>Safely no-ops on X11, XWayland, macOS, Windows, headless JVMs, and Wayland compositors
 * that do not advertise {@code wp_content_type_manager_v1}. Never touches
 * {@code wp_tearing_control_manager_v1} (owned by Mesa Vulkan WSI).</p>
 */
public final class WaylandDirectScanoutBridge {
    private static final Logger LOGGER = LoggerFactory.getLogger("Borealium/WaylandScanout");

    public static final int CONTENT_TYPE_NONE  = 0;
    public static final int CONTENT_TYPE_PHOTO = 1;
    public static final int CONTENT_TYPE_VIDEO = 2;
    public static final int CONTENT_TYPE_GAME  = 3;

    public static final int FLAG_SET_CONTENT_TYPE = 1 << 0;
    public static final int FLAG_SET_OPAQUE       = 1 << 1;
    public static final int FLAG_COMMIT           = 1 << 2;

    public static final int STATUS_UNSUPPORTED      = 0;
    public static final int STATUS_CONTENT_TYPE_SET = 1 << 0;
    public static final int STATUS_OPAQUE_SET       = 1 << 1;

    private static final boolean DISABLED_BY_PROPERTY =
            Boolean.getBoolean("borealium.wayland.contentType.disable");
    private static final boolean OPAQUE_DISABLED_BY_PROPERTY =
            Boolean.getBoolean("borealium.wayland.opaqueRegion.disable");

    private static final ConcurrentHashMap<Long, AttachedWindow> ATTACHED_WINDOWS = new ConcurrentHashMap<>();
    private static final Set<Long> ATTACHED_SURFACES = ConcurrentHashMap.newKeySet();
    private static final AtomicBoolean LOGGED_ERROR = new AtomicBoolean(false);

    private static volatile Boolean testDisableOverride;

    private static final class AttachedWindow {
        final long nativeHandle;
        final long wlSurface;
        int lastOpaqueW;
        int lastOpaqueH;

        AttachedWindow(long nativeHandle, long wlSurface, int lastOpaqueW, int lastOpaqueH) {
            this.nativeHandle = nativeHandle;
            this.wlSurface = wlSurface;
            this.lastOpaqueW = lastOpaqueW;
            this.lastOpaqueH = lastOpaqueH;
        }
    }

    private WaylandDirectScanoutBridge() {}

    public static boolean isEnabled() {
        Boolean override = testDisableOverride;
        if (override != null) {
            return !override;
        }
        return !DISABLED_BY_PROPERTY;
    }

    public static boolean isWaylandVideoDriver(String sdlVideoDriver) {
        return sdlVideoDriver != null && "wayland".equalsIgnoreCase(sdlVideoDriver.trim());
    }

    /**
     * Computes an opaque region extent that safely covers the entire Wayland surface across
     * 1x, fractional, and 2x HiDPI/Retina scale factors without risking {@code int32} overflow
     * (the Wayland protocol clips opaque regions to the surface's logical bounds on commit).
     */
    public static int computeOpaqueExtent(int logicalSize, int framebufferSize) {
        int max = Math.max(logicalSize, framebufferSize);
        return Math.max(0, max);
    }

    /**
     * Computes request flags for attach/update from the opaque-region toggle.
     */
    public static int buildAttachFlags(boolean includeOpaqueRegion) {
        return includeOpaqueRegion
                ? (FLAG_SET_CONTENT_TYPE | FLAG_SET_OPAQUE)
                : FLAG_SET_CONTENT_TYPE;
    }

    /**
     * Attaches {@code wp_content_type_v1(GAME)} and full opaque region to an SDL3 Wayland window.
     * Safe to invoke on any OS/driver; returns {@code 0} when not running on Wayland or disabled.
     */
    public static int attachGameWindow(
            long sdlWindowHandle,
            int logicalWidth,
            int logicalHeight,
            int framebufferWidth,
            int framebufferHeight
    ) {
        if (!isEnabled() || sdlWindowHandle == 0L || !NativeFfmBridge.isWaylandContentTypeAvailable()) {
            return STATUS_UNSUPPORTED;
        }
        AttachedWindow existing = ATTACHED_WINDOWS.get(sdlWindowHandle);
        if (existing != null) {
            return updateGameWindow(sdlWindowHandle, logicalWidth, logicalHeight, framebufferWidth, framebufferHeight);
        }

        try {
            String driver = SDLVideo.SDL_GetCurrentVideoDriver();
            if (!isWaylandVideoDriver(driver)) {
                return STATUS_UNSUPPORTED;
            }

            // Hint SDL3 metadata as well (no-op if unsupported by SDL build).
            try {
                SDLInit.SDL_SetAppMetadataProperty(SDLInit.SDL_PROP_APP_METADATA_TYPE_STRING, "game");
            } catch (Throwable ignored) {
                // Non-fatal metadata hint.
            }

            int props = SDLVideo.SDL_GetWindowProperties(sdlWindowHandle);
            if (props == 0) {
                return STATUS_UNSUPPORTED;
            }
            long wlDisplay = SDLProperties.SDL_GetPointerProperty(
                    props, SDLVideo.SDL_PROP_WINDOW_WAYLAND_DISPLAY_POINTER, 0L);
            long wlSurface = SDLProperties.SDL_GetPointerProperty(
                    props, SDLVideo.SDL_PROP_WINDOW_WAYLAND_SURFACE_POINTER, 0L);
            if (wlDisplay == 0L || wlSurface == 0L) {
                return STATUS_UNSUPPORTED;
            }

            if (!ATTACHED_SURFACES.add(wlSurface)) {
                return STATUS_UNSUPPORTED;
            }

            int opaqueW = computeOpaqueExtent(logicalWidth, framebufferWidth);
            int opaqueH = computeOpaqueExtent(logicalHeight, framebufferHeight);
            int flags = buildAttachFlags(!OPAQUE_DISABLED_BY_PROPERTY && opaqueW > 0 && opaqueH > 0);

            PolydiumPresentThreadBridge.drainIfActive();

            long nativeHandle = 0L;
            int status;
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment outPtr = arena.allocate(ValueLayout.ADDRESS);
                outPtr.set(ValueLayout.JAVA_LONG, 0L, 0L);
                status = NativeFfmBridge.waylandAttachSurface(
                        MemorySegment.ofAddress(wlDisplay),
                        MemorySegment.ofAddress(wlSurface),
                        CONTENT_TYPE_GAME,
                        opaqueW,
                        opaqueH,
                        flags,
                        outPtr
                );
                nativeHandle = outPtr.get(ValueLayout.JAVA_LONG, 0L);
            }

            if (status > 0 && nativeHandle != 0L) {
                ATTACHED_WINDOWS.put(sdlWindowHandle, new AttachedWindow(nativeHandle, wlSurface, opaqueW, opaqueH));
                boolean ctSet = (status & STATUS_CONTENT_TYPE_SET) != 0;
                boolean opqSet = (status & STATUS_OPAQUE_SET) != 0;
                LOGGER.info(
                        "Wayland direct-scanout hints attached (wp_content_type_v1=game: {}, opaqueRegion={}x{}: {})",
                        ctSet, opaqueW, opaqueH, opqSet
                );
                return status;
            }

            ATTACHED_SURFACES.remove(wlSurface);
            if (nativeHandle != 0L) {
                NativeFfmBridge.waylandDetachSurface(MemorySegment.ofAddress(nativeHandle));
            }
            if (status < 0 && LOGGED_ERROR.compareAndSet(false, true)) {
                LOGGER.debug("Wayland direct-scanout attach skipped/unavailable (rc={})", status);
            }
            return status;
        } catch (Throwable t) {
            if (LOGGED_ERROR.compareAndSet(false, true)) {
                LOGGER.debug("Wayland direct-scanout attach unavailable on this runtime", t);
            }
            return STATUS_UNSUPPORTED;
        }
    }

    /**
     * Zero-roundtrip update of the opaque region after window resize or fullscreen transitions.
     */
    public static int updateGameWindow(
            long sdlWindowHandle,
            int logicalWidth,
            int logicalHeight,
            int framebufferWidth,
            int framebufferHeight
    ) {
        if (!isEnabled() || OPAQUE_DISABLED_BY_PROPERTY || sdlWindowHandle == 0L) {
            return STATUS_UNSUPPORTED;
        }
        AttachedWindow attached = ATTACHED_WINDOWS.get(sdlWindowHandle);
        if (attached == null || attached.nativeHandle == 0L) {
            return STATUS_UNSUPPORTED;
        }
        int opaqueW = computeOpaqueExtent(logicalWidth, framebufferWidth);
        int opaqueH = computeOpaqueExtent(logicalHeight, framebufferHeight);
        if (opaqueW <= 0 || opaqueH <= 0) {
            return STATUS_UNSUPPORTED;
        }
        if (opaqueW == attached.lastOpaqueW && opaqueH == attached.lastOpaqueH) {
            return STATUS_OPAQUE_SET;
        }
        try {
            PolydiumPresentThreadBridge.drainIfActive();
            int rc = NativeFfmBridge.waylandUpdateSurface(
                    MemorySegment.ofAddress(attached.nativeHandle),
                    CONTENT_TYPE_GAME,
                    opaqueW,
                    opaqueH,
                    FLAG_SET_OPAQUE
            );
            if (rc > 0) {
                attached.lastOpaqueW = opaqueW;
                attached.lastOpaqueH = opaqueH;
            }
            return rc;
        } catch (Throwable t) {
            if (LOGGED_ERROR.compareAndSet(false, true)) {
                LOGGER.debug("Wayland direct-scanout opaque update skipped", t);
            }
            return STATUS_UNSUPPORTED;
        }
    }

    /**
     * Cleanly destroys the {@code wp_content_type_v1} and {@code wl_compositor} proxies owned
     * for {@code sdlWindowHandle} immediately before {@code SDL_DestroyWindow}.
     */
    public static void detachGameWindow(long sdlWindowHandle) {
        if (sdlWindowHandle == 0L) {
            return;
        }
        AttachedWindow attached = ATTACHED_WINDOWS.remove(sdlWindowHandle);
        if (attached == null) {
            return;
        }
        ATTACHED_SURFACES.remove(attached.wlSurface);
        if (attached.nativeHandle != 0L && NativeFfmBridge.isWaylandContentTypeAvailable()) {
            try {
                PolydiumPresentThreadBridge.drainIfActive();
                NativeFfmBridge.waylandDetachSurface(MemorySegment.ofAddress(attached.nativeHandle));
            } catch (Throwable ignored) {
                // Best-effort cleanup during window shutdown.
            }
        }
    }

    public static int activeAttachedWindowCount() {
        return ATTACHED_WINDOWS.size();
    }

    static void setDisabledOverrideForTest(Boolean disabled) {
        testDisableOverride = disabled;
    }
}
