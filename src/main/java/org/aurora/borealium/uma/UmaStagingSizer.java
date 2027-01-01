package org.aurora.borealium.uma;

import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumServices;

/**
 * Computes UMA-scaled Sodium staging buffer capacity safely clamped to [16, 128] MiB
 * and the active Vulkan device's {@code maxMemoryAllocationSize}.
 */
public final class UmaStagingSizer {
    public static final int DEFAULT_SODIUM_STAGING_BYTES = 32_000_000;
    public static final int MIN_STAGING_MIB = 16;
    public static final int MAX_STAGING_MIB = 128;
    public static final int ALIGN_BYTES = 4096;

    private static final long BYTES_PER_MIB = 1024L * 1024L;

    private UmaStagingSizer() {}

    public static int selectStagingCapacityBytes(int defaultSodiumBytes) {
        BorealiumConfigView cfg = BorealiumServices.config();
        return computeStagingCapacityBytes(
                defaultSodiumBytes,
                cfg.enabled(),
                UmaDetector.isCurrentDeviceUma(),
                cfg.stagingRingMiB(),
                UmaDetector.queryMaxMemoryAllocationSize()
        );
    }

    public static int computeStagingCapacityBytes(
            int defaultSodiumBytes,
            boolean borealisActive,
            boolean isUma,
            int configuredMiB,
            long maxMemoryAllocationSize
    ) {
        if (!borealisActive || !isUma) {
            return defaultSodiumBytes;
        }
        int clampedMiB = Math.max(MIN_STAGING_MIB, Math.min(MAX_STAGING_MIB, configuredMiB));
        long desiredBytes = (long) clampedMiB * BYTES_PER_MIB;

        if (maxMemoryAllocationSize > 0L) {
            long alignedLimit = (maxMemoryAllocationSize / ALIGN_BYTES) * ALIGN_BYTES;
            long effectiveLimit = alignedLimit >= ALIGN_BYTES ? alignedLimit : maxMemoryAllocationSize;
            desiredBytes = Math.min(desiredBytes, effectiveLimit);
        }

        long maxSafeInt = Integer.MAX_VALUE - ALIGN_BYTES;
        desiredBytes = Math.min(desiredBytes, maxSafeInt);
        if (desiredBytes >= ALIGN_BYTES) {
            desiredBytes = (desiredBytes / ALIGN_BYTES) * ALIGN_BYTES;
        }
        return (int) Math.max(1L, desiredBytes);
    }
}
