package org.aurora.borealium.compat;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class JvmFlagAdvisorTest {

    @Test
    void java25AllFiveUniversalFlagsAreAcceptedOnArm64() {
        JvmFlagAdvisor.Report r = JvmFlagAdvisor.analyze(25, List.of(
                "-Xmx4G",
                "-XX:+UseZGC",
                "-XX:+UseCompactObjectHeaders",
                "-XX:ReservedCodeCacheSize=512m",
                "-XX:+UseSIMDForMemoryOps",
                "-XX:+PerfDisableSharedMem"
        ), "aarch64");
        assertTrue(r.isOptimal());
        assertTrue(r.zgcEnabled());
        assertTrue(r.zGenerationalEnabled());
        assertTrue(r.compactHeadersSupported());
        assertTrue(r.compactHeadersEnabled());
        assertTrue(r.reservedCodeCacheSufficient());
        assertEquals(512L * 1024L * 1024L, r.reservedCodeCacheBytes());
        assertTrue(r.simdForMemoryOpsEnabled());
        assertTrue(r.perfDisableSharedMemEnabled());
        assertTrue(r.missingFlags().isEmpty());
        assertEquals(
                "-XX:+UseZGC -XX:+UseCompactObjectHeaders -XX:ReservedCodeCacheSize=512m "
                        + "-XX:+UseSIMDForMemoryOps -XX:+PerfDisableSharedMem",
                r.recommendedFlagsString()
        );
    }

    @Test
    void x86HostNeverEmitsUseSimdForMemoryOps() {
        for (String arch : List.of("amd64", "x86_64", "x86", "i386", "")) {
            JvmFlagAdvisor.Report optimal = JvmFlagAdvisor.analyze(25, List.of(
                    "-XX:+UseZGC",
                    "-XX:+UseCompactObjectHeaders",
                    "-XX:ReservedCodeCacheSize=512m",
                    "-XX:+PerfDisableSharedMem"
            ), arch);
            assertTrue(optimal.isOptimal(), "x86_64 must be optimal without UseSIMDForMemoryOps for arch=" + arch);
            assertFalse(optimal.recommendedFlags().contains(JvmFlagAdvisor.FLAG_USE_SIMD_MEMORY_OPS));
            assertFalse(optimal.missingFlags().contains(JvmFlagAdvisor.FLAG_USE_SIMD_MEMORY_OPS));
            assertEquals(
                    "-XX:+UseZGC -XX:+UseCompactObjectHeaders -XX:ReservedCodeCacheSize=512m -XX:+PerfDisableSharedMem",
                    optimal.recommendedFlagsString()
            );

            JvmFlagAdvisor.Report missing = JvmFlagAdvisor.analyze(25, List.of("-Xmx4G"), arch);
            assertFalse(missing.missingFlags().contains(JvmFlagAdvisor.FLAG_USE_SIMD_MEMORY_OPS));
            assertFalse(missing.recommendedFlagsString().contains("UseSIMDForMemoryOps"));
        }

        // Null osArch also fails safe (never emits ARM64-only flag)
        JvmFlagAdvisor.Report nullArch = JvmFlagAdvisor.analyze(25, List.of(), null);
        assertFalse(nullArch.recommendedFlags().contains(JvmFlagAdvisor.FLAG_USE_SIMD_MEMORY_OPS));

        // Both aarch64 and arm64 (case-insensitive) emit UseSIMDForMemoryOps
        for (String armArch : List.of("aarch64", "arm64", "AARCH64", "ARM64")) {
            assertTrue(JvmFlagAdvisor.isArm64Arch(armArch));
            JvmFlagAdvisor.Report r = JvmFlagAdvisor.analyze(25, List.of(), armArch);
            assertTrue(r.recommendedFlags().contains(JvmFlagAdvisor.FLAG_USE_SIMD_MEMORY_OPS));
            assertTrue(r.missingFlags().contains(JvmFlagAdvisor.FLAG_USE_SIMD_MEMORY_OPS));
        }
    }

    @Test
    void java25MissingFlagsNeverRequireHeapPreTouchOrShaderc() {
        JvmFlagAdvisor.Report r = JvmFlagAdvisor.analyze(25, List.of("-Xmx2G", "-XX:+UseG1GC"), "aarch64");
        assertFalse(r.isOptimal());
        assertEquals(List.of(
                "-XX:+UseZGC",
                "-XX:+UseCompactObjectHeaders",
                "-XX:ReservedCodeCacheSize=512m",
                "-XX:+UseSIMDForMemoryOps",
                "-XX:+PerfDisableSharedMem"
        ), r.missingFlags());
        String rec = r.recommendedFlagsString();
        assertFalse(rec.contains("-Xmx"));
        assertFalse(rec.contains("-Xms"));
        assertFalse(rec.contains("AlwaysPreTouch"));
        assertFalse(rec.contains("shaderc"));
        assertTrue(r.formatStatusLine().contains("Missing"));
    }

    @Test
    void java21RequestsZGenerationalAndSkipsCompactHeaders() {
        JvmFlagAdvisor.Report r = JvmFlagAdvisor.analyze(21, List.of(
                "-XX:+UseZGC",
                "-XX:ReservedCodeCacheSize=512m",
                "-XX:+UseSIMDForMemoryOps",
                "-XX:+PerfDisableSharedMem"
        ), "aarch64");
        assertFalse(r.isOptimal());
        assertFalse(r.compactHeadersSupported());
        assertEquals(List.of("-XX:+ZGenerational"), r.missingFlags());
        assertEquals(
                "-XX:+UseZGC -XX:+ZGenerational -XX:ReservedCodeCacheSize=512m "
                        + "-XX:+UseSIMDForMemoryOps -XX:+PerfDisableSharedMem",
                r.recommendedFlagsString()
        );
    }

    @Test
    void java24OmitsBothZGenerationalAndCompactHeaders() {
        JvmFlagAdvisor.Report r = JvmFlagAdvisor.analyze(24, List.of(
                "-XX:+UseZGC",
                "-XX:ReservedCodeCacheSize=512M",
                "-XX:+UseSIMDForMemoryOps",
                "-XX:+PerfDisableSharedMem"
        ), "arm64");
        assertTrue(r.isOptimal());
        assertTrue(r.zGenerationalEnabled());
        assertFalse(r.compactHeadersSupported());
        assertEquals(
                "-XX:+UseZGC -XX:ReservedCodeCacheSize=512m -XX:+UseSIMDForMemoryOps -XX:+PerfDisableSharedMem",
                r.recommendedFlagsString()
        );
    }

    @Test
    void reservedCodeCacheSizeAcceptsKilobytesMegabytesGigabytesAndBytes() {
        List<String> validSizes = List.of(
                "512m",
                "512M",
                "768m",
                "524288k",
                "524288K",
                "1g",
                "1G",
                "2g",
                "536870912"
        );
        for (String size : validSizes) {
            JvmFlagAdvisor.Report r = JvmFlagAdvisor.analyze(25, List.of(
                    "-XX:+UseZGC",
                    "-XX:+UseCompactObjectHeaders",
                    "-XX:ReservedCodeCacheSize=" + size,
                    "-XX:+UseSIMDForMemoryOps",
                    "-XX:+PerfDisableSharedMem"
            ), "aarch64");
            assertTrue(r.isOptimal(), "Expected sufficient code cache for size=" + size);
            assertTrue(r.reservedCodeCacheSufficient(), "Expected sufficient flag for size=" + size);
        }

        List<String> tooSmallOrInvalid = List.of(
                "256m",
                "511m",
                "524287k",
                "536870911",
                "0m",
                "-512m",
                "512x",
                ""
        );
        for (String size : tooSmallOrInvalid) {
            JvmFlagAdvisor.Report r = JvmFlagAdvisor.analyze(25, List.of(
                    "-XX:+UseZGC",
                    "-XX:+UseCompactObjectHeaders",
                    "-XX:ReservedCodeCacheSize=" + size,
                    "-XX:+UseSIMDForMemoryOps",
                    "-XX:+PerfDisableSharedMem"
            ), "aarch64");
            assertFalse(r.isOptimal(), "Expected insufficient code cache for size=" + size);
            assertEquals(List.of("-XX:ReservedCodeCacheSize=512m"), r.missingFlags());
        }
    }

    @Test
    void laterDisableOrSmallerFlagOverridesEarlierFlag() {
        JvmFlagAdvisor.Report r = JvmFlagAdvisor.analyze(25, List.of(
                "-XX:+UseZGC",
                "-XX:-UseZGC",
                "-XX:+UseCompactObjectHeaders",
                "-XX:ReservedCodeCacheSize=1g",
                "-XX:ReservedCodeCacheSize=256m",
                "-XX:+UseSIMDForMemoryOps",
                "-XX:-UseSIMDForMemoryOps",
                "-XX:+PerfDisableSharedMem",
                "-XX:-PerfDisableSharedMem"
        ), "aarch64");
        assertFalse(r.isOptimal());
        assertEquals(List.of(
                "-XX:+UseZGC",
                "-XX:ReservedCodeCacheSize=512m",
                "-XX:+UseSIMDForMemoryOps",
                "-XX:+PerfDisableSharedMem"
        ), r.missingFlags());
    }
}
