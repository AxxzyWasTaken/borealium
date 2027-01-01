package org.aurora.borealium.compat;

import org.slf4j.Logger;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Hardware-agnostic JVM startup flag advisor.
 *
 * <p>Checks only universal, RAM-size-independent Java optimization flags (Generational ZGC,
 * Java 25+ Compact Object Headers, 512 MiB+ code cache, SIMD memory ops, and disabling
 * hsperfdata shared memory I/O) so recommendations apply equally well to both low-RAM
 * laptops (such as a MacBook Neo) and high-RAM workstations without hardcoding heap sizes,
 * {@code -XX:+AlwaysPreTouch}, or OS-specific library overrides.
 */
public final class JvmFlagAdvisor {
    public static final String FLAG_USE_ZGC = "-XX:+UseZGC";
    public static final String FLAG_Z_GENERATIONAL = "-XX:+ZGenerational";
    public static final String FLAG_COMPACT_HEADERS = "-XX:+UseCompactObjectHeaders";
    public static final String FLAG_RESERVED_CODE_CACHE = "-XX:ReservedCodeCacheSize=512m";
    public static final String FLAG_USE_SIMD_MEMORY_OPS = "-XX:+UseSIMDForMemoryOps";
    public static final String FLAG_PERF_DISABLE_SHARED_MEM = "-XX:+PerfDisableSharedMem";

    public static final long MIN_RESERVED_CODE_CACHE_BYTES = 512L * 1024L * 1024L;
    private static final String RESERVED_CODE_CACHE_PREFIX = "-XX:ReservedCodeCacheSize=";

    private static volatile Report cachedReport;

    private JvmFlagAdvisor() {}

    public record Report(
            int javaFeatureVersion,
            boolean zgcEnabled,
            boolean zGenerationalEnabled,
            boolean compactHeadersSupported,
            boolean compactHeadersEnabled,
            long reservedCodeCacheBytes,
            boolean reservedCodeCacheSufficient,
            boolean simdForMemoryOpsEnabled,
            boolean perfDisableSharedMemEnabled,
            List<String> recommendedFlags,
            List<String> missingFlags
    ) {
        public boolean isOptimal() {
            return missingFlags.isEmpty();
        }

        public String recommendedFlagsString() {
            return String.join(" ", recommendedFlags);
        }

        public String missingFlagsString() {
            return String.join(" ", missingFlags);
        }

        public String formatStatusLine() {
            if (isOptimal()) {
                return "JVM Flags (Java " + javaFeatureVersion + "): Optimal (" + recommendedFlagsString() + ")";
            }
            return "JVM Flags (Java " + javaFeatureVersion + "): Missing " + missingFlagsString()
                    + " (add to launcher JVM args for lower GC stutter, JIT headroom & memory overhead)";
        }
    }

    public static boolean isArm64Arch(String osArch) {
        if (osArch == null) {
            return false;
        }
        String norm = osArch.trim().toLowerCase(Locale.ROOT);
        return "aarch64".equals(norm) || "arm64".equals(norm);
    }

    public static Report analyze() {
        Report r = cachedReport;
        if (r != null) {
            return r;
        }
        List<String> vmArgs = Collections.emptyList();
        try {
            vmArgs = ManagementFactory.getRuntimeMXBean().getInputArguments();
        } catch (Throwable ignored) {
            // Fall through with empty args if RuntimeMXBean is restricted.
        }
        r = analyze(Runtime.version().feature(), vmArgs, System.getProperty("os.arch", ""));
        cachedReport = r;
        return r;
    }

    public static Report analyze(int javaFeatureVersion, List<String> vmArgs) {
        return analyze(javaFeatureVersion, vmArgs, System.getProperty("os.arch", ""));
    }

    public static Report analyze(int javaFeatureVersion, List<String> vmArgs, String osArch) {
        List<String> args = vmArgs != null ? vmArgs : Collections.emptyList();

        boolean zgcEnabled = false;
        boolean zGenFlagged = false;
        boolean zGenExplicitlyDisabled = false;
        boolean compactEnabled = false;
        long reservedCodeCacheBytes = -1L;
        boolean simdForMemoryOpsEnabled = false;
        boolean perfDisableSharedMemEnabled = false;

        for (String raw : args) {
            if (raw == null) {
                continue;
            }
            String arg = raw.trim();
            if (FLAG_USE_ZGC.equals(arg)) {
                zgcEnabled = true;
            } else if ("-XX:-UseZGC".equals(arg)) {
                zgcEnabled = false;
            } else if (FLAG_Z_GENERATIONAL.equals(arg)) {
                zGenFlagged = true;
                zGenExplicitlyDisabled = false;
            } else if ("-XX:-ZGenerational".equals(arg)) {
                zGenFlagged = false;
                zGenExplicitlyDisabled = true;
            } else if (FLAG_COMPACT_HEADERS.equals(arg)) {
                compactEnabled = true;
            } else if ("-XX:-UseCompactObjectHeaders".equals(arg)) {
                compactEnabled = false;
            } else if (arg.startsWith(RESERVED_CODE_CACHE_PREFIX)) {
                String value = arg.substring(RESERVED_CODE_CACHE_PREFIX.length());
                reservedCodeCacheBytes = parseByteSize(value);
            } else if (FLAG_USE_SIMD_MEMORY_OPS.equals(arg)) {
                simdForMemoryOpsEnabled = true;
            } else if ("-XX:-UseSIMDForMemoryOps".equals(arg)) {
                simdForMemoryOpsEnabled = false;
            } else if (FLAG_PERF_DISABLE_SHARED_MEM.equals(arg)) {
                perfDisableSharedMemEnabled = true;
            } else if ("-XX:-PerfDisableSharedMem".equals(arg)) {
                perfDisableSharedMemEnabled = false;
            }
        }

        // Java 24+ makes Generational ZGC the sole/default ZGC mode.
        boolean zGenerationalEffective = zgcEnabled
                && (javaFeatureVersion >= 24 || (zGenFlagged && !zGenExplicitlyDisabled));
        boolean compactSupported = javaFeatureVersion >= 25;
        boolean reservedCodeCacheSufficient = reservedCodeCacheBytes >= MIN_RESERVED_CODE_CACHE_BYTES;

        List<String> recommended = new ArrayList<>(6);
        List<String> missing = new ArrayList<>(6);

        recommended.add(FLAG_USE_ZGC);
        if (!zgcEnabled) {
            missing.add(FLAG_USE_ZGC);
        }

        if (javaFeatureVersion >= 21 && javaFeatureVersion < 24) {
            recommended.add(FLAG_Z_GENERATIONAL);
            if (!zGenerationalEffective) {
                missing.add(FLAG_Z_GENERATIONAL);
            }
        }

        if (compactSupported) {
            recommended.add(FLAG_COMPACT_HEADERS);
            if (!compactEnabled) {
                missing.add(FLAG_COMPACT_HEADERS);
            }
        }

        recommended.add(FLAG_RESERVED_CODE_CACHE);
        if (!reservedCodeCacheSufficient) {
            missing.add(FLAG_RESERVED_CODE_CACHE);
        }

        // -XX:+UseSIMDForMemoryOps is an aarch64-only HotSpot option (rejected on x86_64).
        if (isArm64Arch(osArch)) {
            recommended.add(FLAG_USE_SIMD_MEMORY_OPS);
            if (!simdForMemoryOpsEnabled) {
                missing.add(FLAG_USE_SIMD_MEMORY_OPS);
            }
        }

        recommended.add(FLAG_PERF_DISABLE_SHARED_MEM);
        if (!perfDisableSharedMemEnabled) {
            missing.add(FLAG_PERF_DISABLE_SHARED_MEM);
        }

        return new Report(
                javaFeatureVersion,
                zgcEnabled,
                zGenerationalEffective,
                compactSupported,
                compactEnabled,
                reservedCodeCacheBytes,
                reservedCodeCacheSufficient,
                simdForMemoryOpsEnabled,
                perfDisableSharedMemEnabled,
                Collections.unmodifiableList(recommended),
                Collections.unmodifiableList(missing)
        );
    }

    /**
     * Parses a HotSpot JVM byte-size argument such as {@code 512m}, {@code 512M},
     * {@code 524288k}, {@code 1g}, {@code 1G}, or raw byte count {@code 536870912}.
     * Returns {@code -1L} on invalid syntax, negative values, or overflow.
     */
    public static long parseByteSize(String rawValue) {
        if (rawValue == null) {
            return -1L;
        }
        String s = rawValue.trim();
        if (s.isEmpty()) {
            return -1L;
        }
        long multiplier = 1L;
        char last = s.charAt(s.length() - 1);
        if (Character.isLetter(last)) {
            switch (Character.toLowerCase(last)) {
                case 'k' -> multiplier = 1024L;
                case 'm' -> multiplier = 1024L * 1024L;
                case 'g' -> multiplier = 1024L * 1024L * 1024L;
                case 't' -> multiplier = 1024L * 1024L * 1024L * 1024L;
                default -> {
                    return -1L;
                }
            }
            s = s.substring(0, s.length() - 1);
        }
        if (s.isEmpty()) {
            return -1L;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return -1L;
            }
        }
        try {
            long num = Long.parseLong(s);
            return Math.multiplyExact(num, multiplier);
        } catch (NumberFormatException | ArithmeticException e) {
            return -1L;
        }
    }

    public static String recommendedFlagsString() {
        return analyze().recommendedFlagsString();
    }

    public static void logStartupAdvice(Logger logger) {
        if (logger == null) {
            return;
        }
        Report report = analyze();
        if (report.isOptimal()) {
            logger.info("[Borealium] {}", report.formatStatusLine());
        } else {
            logger.info("[Borealium] {} | Recommended launcher JVM args: {}",
                    report.formatStatusLine(), report.recommendedFlagsString());
        }
    }
}
