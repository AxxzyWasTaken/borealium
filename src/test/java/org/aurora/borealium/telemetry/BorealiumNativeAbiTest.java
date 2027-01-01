package org.aurora.borealium.telemetry;

import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumNative;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BorealiumNativeAbiTest {

    @Test
    void loadsNativeLibraryAndMatchesAbiV1() {
        assertTrue(BorealiumNative.ensureLoaded(), "libborealium_native.so should load on test classpath");
        assertTrue(BorealiumNative.isAvailable());
        assertEquals(1, BorealiumNative.nativeAbiVersion());
        assertTrue(BorealiumMetrics.INSTANCE.nativeLoaded());
    }
}
