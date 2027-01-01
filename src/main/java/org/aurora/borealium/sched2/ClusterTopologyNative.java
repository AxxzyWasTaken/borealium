package org.aurora.borealium.sched2;

import org.aurora.borealium.api.BorealiumNative;

import java.nio.file.Path;
import java.util.Arrays;

/**
 * JNI bridge for multi-cluster L2 topology detection and Linux scheduling controls
 * ({@code setpriority}, {@code SCHED_BATCH}, {@code PR_SET_TIMERSLACK}).
 * All entry points degrade safely when the native library is unavailable.
 */
public final class ClusterTopologyNative {
    private static final int HEADER_LEN = 10;
    private static final long FLAG_HETEROGENEOUS = 1L << 0;
    private static final long FLAG_APPLE_SILICON = 1L << 1;
    private static final long FLAG_DISTINCT_P_CLUSTERS = 1L << 2;

    private ClusterTopologyNative() {}

    public static ClusterTopology detectClusters() {
        if (BorealiumNative.ensureLoaded()) {
            long[] header = new long[HEADER_LEN];
            long[] pMasks = new long[ClusterTopology.MAX_P_CLUSTERS];
            try {
                int rc = nativeDetectClusters(header, pMasks);
                if (rc == 0) {
                    return unpack(header, pMasks);
                }
            } catch (UnsatisfiedLinkError ignored) {
                // Fall back to pure-Java sysfs parser
            }
        }
        return ClusterTopology.detectFromPathsJava(
                Path.of("/proc/device-tree"),
                Path.of("/sys/devices/system/cpu"),
                Path.of("/proc/cpuinfo")
        );
    }

    public static ClusterTopology detectClustersFromPaths(Path dtRoot, Path cpuRoot, Path cpuinfoPath) {
        if (BorealiumNative.ensureLoaded()) {
            long[] header = new long[HEADER_LEN];
            long[] pMasks = new long[ClusterTopology.MAX_P_CLUSTERS];
            String dtStr = dtRoot != null ? dtRoot.toAbsolutePath().toString() : null;
            String cpuStr = cpuRoot != null ? cpuRoot.toAbsolutePath().toString() : null;
            String infoStr = cpuinfoPath != null ? cpuinfoPath.toAbsolutePath().toString() : null;
            try {
                int rc = nativeDetectClustersFromPaths(dtStr, cpuStr, infoStr, header, pMasks);
                if (rc == 0) {
                    return unpack(header, pMasks);
                }
            } catch (UnsatisfiedLinkError ignored) {
                // Fall back to pure-Java sysfs parser
            }
        }
        return ClusterTopology.detectFromPathsJava(dtRoot, cpuRoot, cpuinfoPath);
    }

    public static boolean setThreadNice(int niceVal) {
        if (!BorealiumNative.ensureLoaded()) {
            return false;
        }
        try {
            return nativeSetThreadNice(niceVal) == 0;
        } catch (UnsatisfiedLinkError ignored) {
            return false;
        }
    }

    public static boolean setThreadBatch() {
        if (!BorealiumNative.ensureLoaded()) {
            return false;
        }
        try {
            return nativeSetThreadBatch() == 0;
        } catch (UnsatisfiedLinkError ignored) {
            return false;
        }
    }

    public static boolean setTimerSlackNs(long ns) {
        if (!BorealiumNative.ensureLoaded()) {
            return false;
        }
        try {
            return nativeSetTimerSlackNs(Math.max(1L, ns)) == 0;
        } catch (UnsatisfiedLinkError ignored) {
            return false;
        }
    }

    private static ClusterTopology unpack(long[] header, long[] pMasks) {
        int count = (int) Math.max(0L, Math.min(ClusterTopology.MAX_P_CLUSTERS, header[4]));
        long[] trimmed = Arrays.copyOf(pMasks, count);
        long flags = header[9];
        return new ClusterTopology(
                (int) header[0],
                (int) header[1],
                (int) header[2],
                (int) header[3],
                trimmed,
                header[5],
                (int) header[6],
                header[7],
                (int) header[8],
                (flags & FLAG_HETEROGENEOUS) != 0L,
                (flags & FLAG_APPLE_SILICON) != 0L,
                (flags & FLAG_DISTINCT_P_CLUSTERS) != 0L
        );
    }

    private static native int nativeDetectClusters(long[] outHeader, long[] outPClusterMasks);

    private static native int nativeDetectClustersFromPaths(
            String dtRoot,
            String cpuRoot,
            String cpuinfoPath,
            long[] outHeader,
            long[] outPClusterMasks
    );

    private static native int nativeSetThreadNice(int niceVal);

    private static native int nativeSetThreadBatch();

    private static native int nativeSetTimerSlackNs(long ns);
}
