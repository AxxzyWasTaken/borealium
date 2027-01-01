package org.aurora.borealium.hw;

import org.aurora.borealium.api.BorealiumNative;

import java.nio.file.Path;

/**
 * JNI bridge for Linux Apple Silicon hardware topology detection and pthread CPU affinity pinning.
 * All public entry points degrade cleanly to safe no-ops/fallbacks when the native library is unavailable.
 */
public final class AppleHwNative {
    private static final int FIELD_COUNT = 7;

    private static final long FLAG_ARM64         = 1L << 0;
    private static final long FLAG_APPLE_SILICON = 1L << 1;
    private static final long FLAG_NEON          = 1L << 2;
    private static final long FLAG_UMA           = 1L << 3;

    private AppleHwNative() {}

    /**
     * Detects host hardware via native C sysfs/device-tree probing, falling back to pure Java if native is unavailable.
     */
    public static AppleHwProfile detectHardware() {
        if (BorealiumNative.ensureLoaded()) {
            long[] fields = new long[FIELD_COUNT];
            String[] socOut = new String[1];
            int rc = nativeDetectHardware(fields, socOut);
            if (rc == 0) {
                return unpackProfile(fields, socOut[0]);
            }
        }
        return AppleHwDetector.detectJavaFallback();
    }

    /**
     * Package-private hook allowing unit tests to exercise the exact native C parser against synthetic sysfs/DT trees.
     */
    static AppleHwProfile detectHardwareFromPaths(Path dtRoot, Path cpuRoot, Path cpuinfoPath) {
        if (!BorealiumNative.ensureLoaded()) {
            return null;
        }
        long[] fields = new long[FIELD_COUNT];
        String[] socOut = new String[1];
        String dtStr = dtRoot != null ? dtRoot.toAbsolutePath().toString() : null;
        String cpuStr = cpuRoot != null ? cpuRoot.toAbsolutePath().toString() : null;
        String infoStr = cpuinfoPath != null ? cpuinfoPath.toAbsolutePath().toString() : null;
        int rc = nativeDetectHardwareFromPaths(dtStr, cpuStr, infoStr, fields, socOut);
        if (rc != 0) {
            return null;
        }
        return unpackProfile(fields, socOut[0]);
    }

    /**
     * Pins the calling OS thread to the detected P-core bitmask via {@code pthread_setaffinity_np}.
     * Safe no-op returning {@code false} if native library is unavailable.
     */
    public static boolean pinCurrentThreadToPCores() {
        if (!BorealiumNative.ensureLoaded()) {
            return false;
        }
        return nativePinCurrentThreadToPCores() == 0;
    }

    /**
     * Pins the calling OS thread to the detected E-core bitmask (optional background/IO helper).
     * Safe no-op returning {@code false} if native library is unavailable.
     */
    public static boolean pinCurrentThreadToECores() {
        if (!BorealiumNative.ensureLoaded()) {
            return false;
        }
        return nativePinCurrentThreadToECores() == 0;
    }

    /**
     * Pins the calling OS thread to a single CPU core ID (0..63).
     * Safe no-op returning {@code false} if native library is unavailable or cpuId is invalid.
     */
    public static boolean pinCurrentThreadToCore(int cpuId) {
        if (!BorealiumNative.ensureLoaded()) {
            return false;
        }
        return nativePinCurrentThreadToCore(cpuId) == 0;
    }

    /**
     * Pins the calling OS thread to an explicit 64-bit CPU bitmask.
     */
    public static boolean pinCurrentThreadMask(long cpuMask) {
        if (!BorealiumNative.ensureLoaded()) {
            return false;
        }
        return nativePinCurrentThreadMask(cpuMask) == 0;
    }

    /**
     * Reads the calling OS thread's current 64-bit CPU affinity bitmask, or 0 if unavailable.
     */
    public static long getCurrentThreadAffinityMask() {
        if (!BorealiumNative.ensureLoaded()) {
            return 0L;
        }
        return nativeGetCurrentThreadAffinityMask();
    }

    private static AppleHwProfile unpackProfile(long[] fields, String socName) {
        long flags = fields[6];
        return new AppleHwProfile(
                (int) fields[0],
                (int) fields[1],
                (int) fields[2],
                (int) fields[3],
                fields[4],
                fields[5],
                (flags & FLAG_ARM64) != 0L,
                (flags & FLAG_APPLE_SILICON) != 0L,
                (flags & FLAG_NEON) != 0L,
                (flags & FLAG_UMA) != 0L,
                socName != null ? socName : "unknown"
        );
    }

    private static native int nativeDetectHardware(long[] outFields, String[] outSocName);

    private static native int nativeDetectHardwareFromPaths(String dtRoot,
                                                            String cpuRoot,
                                                            String cpuinfoPath,
                                                            long[] outFields,
                                                            String[] outSocName);

    private static native int nativePinCurrentThreadToPCores();

    private static native int nativePinCurrentThreadToECores();

    private static native int nativePinCurrentThreadToCore(int cpuId);

    private static native int nativePinCurrentThreadMask(long cpuMask);

    private static native long nativeGetCurrentThreadAffinityMask();
}
