package org.aurora.borealium.uma;

import org.aurora.borealium.ffm.NativeFfmBridge;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import static org.junit.jupiter.api.Assertions.*;

class WaylandDirectScanoutBridgeTest {

    @AfterEach
    void resetOverrides() {
        WaylandDirectScanoutBridge.setDisabledOverrideForTest(null);
    }

    @Test
    void nativeLibraryExposesWaylandContentTypeSymbols() {
        assertTrue(NativeFfmBridge.isWaylandContentTypeAvailable(),
                "libborealium_native.so must expose borealium_wayland_{attach,update,detach}_surface");
    }

    @Test
    void detectsWaylandDriverAndComputesRetinaSafeOpaqueExtents() {
        assertTrue(WaylandDirectScanoutBridge.isWaylandVideoDriver("wayland"));
        assertTrue(WaylandDirectScanoutBridge.isWaylandVideoDriver("Wayland"));
        assertTrue(WaylandDirectScanoutBridge.isWaylandVideoDriver(" wayland "));
        assertFalse(WaylandDirectScanoutBridge.isWaylandVideoDriver("x11"));
        assertFalse(WaylandDirectScanoutBridge.isWaylandVideoDriver("cocoa"));
        assertFalse(WaylandDirectScanoutBridge.isWaylandVideoDriver("windows"));
        assertFalse(WaylandDirectScanoutBridge.isWaylandVideoDriver(""));
        assertFalse(WaylandDirectScanoutBridge.isWaylandVideoDriver(null));

        // 1x, 1.5x fractional, and 2x Retina (1728x1117 logical -> 3456x2234 physical)
        assertEquals(1920, WaylandDirectScanoutBridge.computeOpaqueExtent(1920, 1920));
        assertEquals(2880, WaylandDirectScanoutBridge.computeOpaqueExtent(1920, 2880));
        assertEquals(3456, WaylandDirectScanoutBridge.computeOpaqueExtent(1728, 3456));
        assertEquals(2234, WaylandDirectScanoutBridge.computeOpaqueExtent(1117, 2234));
        assertEquals(0, WaylandDirectScanoutBridge.computeOpaqueExtent(-10, -5));

        assertEquals(
                WaylandDirectScanoutBridge.FLAG_SET_CONTENT_TYPE | WaylandDirectScanoutBridge.FLAG_SET_OPAQUE,
                WaylandDirectScanoutBridge.buildAttachFlags(true));
        assertEquals(
                WaylandDirectScanoutBridge.FLAG_SET_CONTENT_TYPE,
                WaylandDirectScanoutBridge.buildAttachFlags(false));
    }

    @Test
    void killSwitchZeroHandlesAndNullNativeArgsFailSafelyWithoutCrash() {
        // Kill switch disables bridge cleanly
        WaylandDirectScanoutBridge.setDisabledOverrideForTest(Boolean.TRUE);
        assertFalse(WaylandDirectScanoutBridge.isEnabled());
        assertEquals(WaylandDirectScanoutBridge.STATUS_UNSUPPORTED,
                WaylandDirectScanoutBridge.attachGameWindow(0x1234L, 1728, 1117, 3456, 2234));
        assertEquals(WaylandDirectScanoutBridge.STATUS_UNSUPPORTED,
                WaylandDirectScanoutBridge.updateGameWindow(0x1234L, 1728, 1117, 3456, 2234));

        // Re-enable and verify zero window handles safely no-op
        WaylandDirectScanoutBridge.setDisabledOverrideForTest(Boolean.FALSE);
        assertTrue(WaylandDirectScanoutBridge.isEnabled());
        assertEquals(WaylandDirectScanoutBridge.STATUS_UNSUPPORTED,
                WaylandDirectScanoutBridge.attachGameWindow(0L, 1728, 1117, 3456, 2234));
        assertEquals(WaylandDirectScanoutBridge.STATUS_UNSUPPORTED,
                WaylandDirectScanoutBridge.updateGameWindow(0L, 1728, 1117, 3456, 2234));
        assertDoesNotThrow(() -> WaylandDirectScanoutBridge.detachGameWindow(0L));
        assertDoesNotThrow(() -> WaylandDirectScanoutBridge.detachGameWindow(0xDEADBEEFL));
        assertEquals(0, WaylandDirectScanoutBridge.activeAttachedWindowCount());

        // Direct FFM boundary check: NULL display/surface returns BOREALIUM_WL_ERR_NULL_ARG (-1)
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment outHandle = arena.allocate(ValueLayout.ADDRESS);
            outHandle.set(ValueLayout.JAVA_LONG, 0L, 0xCAFEBABEL);
            int rc = NativeFfmBridge.waylandAttachSurface(
                    MemorySegment.NULL,
                    MemorySegment.NULL,
                    WaylandDirectScanoutBridge.CONTENT_TYPE_GAME,
                    3456,
                    2234,
                    WaylandDirectScanoutBridge.FLAG_SET_CONTENT_TYPE | WaylandDirectScanoutBridge.FLAG_SET_OPAQUE,
                    outHandle);
            assertEquals(-1, rc);
            assertEquals(0L, outHandle.get(ValueLayout.JAVA_LONG, 0L),
                    "outHandle must be cleared to NULL on error");

            assertEquals(-1, NativeFfmBridge.waylandUpdateSurface(
                    MemorySegment.NULL,
                    WaylandDirectScanoutBridge.CONTENT_TYPE_GAME,
                    3456,
                    2234,
                    WaylandDirectScanoutBridge.FLAG_SET_OPAQUE));
            assertDoesNotThrow(() -> NativeFfmBridge.waylandDetachSurface(MemorySegment.NULL));
        }
    }
}
