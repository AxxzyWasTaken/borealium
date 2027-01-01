package org.aurora.borealium.uma;

import com.mojang.renderpearl.api.device.DeviceType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UmaStagingSizerTest {

    @Test
    void preservesDefaultWhenInactiveOrDiscrete() {
        int def = UmaStagingSizer.DEFAULT_SODIUM_STAGING_BYTES;
        assertEquals(def, UmaStagingSizer.computeStagingCapacityBytes(def, false, true, 64, 1L << 32));
        assertEquals(def, UmaStagingSizer.computeStagingCapacityBytes(def, true, false, 64, 1L << 32));
    }

    @Test
    void scalesAndClampsConfigTo16Through128MiB() {
        long largeLimit = 4L * 1024L * 1024L * 1024L;

        // Default 64 MiB
        assertEquals(64 * 1024 * 1024,
                UmaStagingSizer.computeStagingCapacityBytes(32_000_000, true, true, 64, largeLimit));

        // Clamp below 16 MiB
        assertEquals(16 * 1024 * 1024,
                UmaStagingSizer.computeStagingCapacityBytes(32_000_000, true, true, 4, largeLimit));
        assertEquals(16 * 1024 * 1024,
                UmaStagingSizer.computeStagingCapacityBytes(32_000_000, true, true, -10, largeLimit));

        // Clamp above 128 MiB
        assertEquals(128 * 1024 * 1024,
                UmaStagingSizer.computeStagingCapacityBytes(32_000_000, true, true, 256, largeLimit));
    }

    @Test
    void clampsSafelyToDeviceMaxMemoryAllocationSizeAnd4KAligns() {
        // Odd limit 24 MiB + 123 bytes -> aligned down to 24 MiB
        long limit = 24L * 1024L * 1024L + 123L;
        int computed = UmaStagingSizer.computeStagingCapacityBytes(32_000_000, true, true, 64, limit);
        assertEquals(24 * 1024 * 1024, computed);
        assertEquals(0, computed % UmaStagingSizer.ALIGN_BYTES);

        // Even smaller device limit overrides MIN_STAGING_MIB
        int tiny = UmaStagingSizer.computeStagingCapacityBytes(32_000_000, true, true, 64, 8L * 1024L * 1024L);
        assertEquals(8 * 1024 * 1024, tiny);
    }

    @Test
    void detectsAppleSiliconAndHoneykrispUmaCorrectly() {
        assertTrue(UmaDetector.isAppleSiliconUma(
                UmaNative.HOST_APPLE_SILICON | UmaNative.HOST_ARM64,
                "Unknown", "Unknown", "", DeviceType.INTEGRATED));

        assertTrue(UmaDetector.isAppleSiliconUma(
                0,
                "Apple M4 Max", "Apple", "Honeykrisp (Mesa 26.0)", DeviceType.INTEGRATED));

        assertTrue(UmaDetector.isAppleSiliconUma(
                UmaNative.HOST_ARM64,
                "GPU", "Mesa", "honeykrisp", DeviceType.INTEGRATED));

        assertFalse(UmaDetector.isAppleSiliconUma(
                0,
                "NVIDIA GeForce RTX 4090", "NVIDIA", "570.124", DeviceType.DISCRETE));
    }
}
