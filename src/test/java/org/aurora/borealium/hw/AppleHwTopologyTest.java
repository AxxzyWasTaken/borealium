package org.aurora.borealium.hw;

import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumNative;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class AppleHwTopologyTest {

    @Test
    void partitionM4Max10P4E() {
        // M4 Max 14-core (J616C / T6041): 4 E-cores (cpu0..3) + 10 P-cores (cpu4..13)
        long[] caps = {
                450, 450, 450, 450,
                1024, 1024, 1024, 1024, 1024, 1024, 1024, 1024, 1024, 1024
        };
        AppleHwDetector.CorePartition p = AppleHwDetector.partitionCapacities(caps);
        assertEquals(14, p.totalCores());
        assertEquals(10, p.pCores());
        assertEquals(4, p.eCores());
        assertEquals(0x3FF0L, p.pCoreMask());
        assertEquals(0x000FL, p.eCoreMask());
        assertEquals(0L, p.pCoreMask() & p.eCoreMask());
    }

    @Test
    void partitionM4MaxNonSequentialOrReversedCpuIds() {
        // Ensure zero hardcoded CPU index assumptions: P-cores on even/high IDs, E-cores interleaved
        int[] cpuIds = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 12, 13, 14, 15};
        long[] caps  = {1024, 1024, 480, 480, 1024, 1024, 1024, 1024, 1024, 1024, 480, 480, 1024, 1024};
        AppleHwDetector.CorePartition p = AppleHwDetector.partitionCapacities(cpuIds, caps);
        assertEquals(14, p.totalCores());
        assertEquals(10, p.pCores());
        assertEquals(4, p.eCores());
        long expectedEMask = (1L << 2) | (1L << 3) | (1L << 12) | (1L << 13);
        long expectedPMask = (1L << 0) | (1L << 1) | (1L << 4) | (1L << 5) | (1L << 6)
                | (1L << 7) | (1L << 8) | (1L << 9) | (1L << 14) | (1L << 15);
        assertEquals(expectedPMask, p.pCoreMask());
        assertEquals(expectedEMask, p.eCoreMask());
    }

    @Test
    void partitionM3Max12P4E() {
        long[] caps = {
                480, 480, 480, 480,
                1024, 1024, 1024, 1024, 1024, 1024, 1024, 1024, 1024, 1024, 1024, 1024
        };
        AppleHwDetector.CorePartition p = AppleHwDetector.partitionCapacities(caps);
        assertEquals(16, p.totalCores());
        assertEquals(12, p.pCores());
        assertEquals(4, p.eCores());
        assertEquals(0xFFF0L, p.pCoreMask());
        assertEquals(0x000FL, p.eCoreMask());
    }

    @Test
    void partitionM14P4E() {
        long[] caps = {380, 380, 380, 380, 1024, 1024, 1024, 1024};
        AppleHwDetector.CorePartition p = AppleHwDetector.partitionCapacities(caps);
        assertEquals(8, p.totalCores());
        assertEquals(4, p.pCores());
        assertEquals(4, p.eCores());
        assertEquals(0xF0L, p.pCoreMask());
        assertEquals(0x0FL, p.eCoreMask());
    }

    @Test
    void partitionHomogeneousX86Table() {
        long[] caps = new long[24];
        for (int i = 0; i < 24; i++) {
            caps[i] = 1024;
        }
        AppleHwDetector.CorePartition p = AppleHwDetector.partitionCapacities(caps);
        assertEquals(24, p.totalCores());
        assertEquals(24, p.pCores());
        assertEquals(0, p.eCores());
        assertEquals(0xFFFFFFL, p.pCoreMask());
        assertEquals(0L, p.eCoreMask());

        // Minor x86 preferred-core ITMT variation (<10%) stays homogeneous
        long[] slightBoost = {5650000, 5650000, 5500000, 5500000, 5400000, 5400000, 5400000, 5400000};
        AppleHwDetector.CorePartition pBoost = AppleHwDetector.partitionCapacities(slightBoost);
        assertEquals(8, pBoost.pCores());
        assertEquals(0, pBoost.eCores());
        assertEquals(0xFFL, pBoost.pCoreMask());
    }

    @Test
    void parseCpuListFormats() {
        assertArrayEquals(new int[]{0, 1, 2, 3, 4, 5}, AppleHwDetector.parseCpuList("0-5\n"));
        assertArrayEquals(new int[]{0, 1, 2, 3, 6, 7, 8}, AppleHwDetector.parseCpuList("0-3,6-8"));
        assertArrayEquals(new int[]{0, 2, 4, 5, 6}, AppleHwDetector.parseCpuList("0, 2, 4-6"));
        assertArrayEquals(new int[0], AppleHwDetector.parseCpuList(""));
    }

    @Test
    void parseDeviceTreeAppleAndNonAppleSocs() {
        byte[] m4MaxCompat = "apple,j616c\0apple,t6041\0apple,arm-platform\0".getBytes(StandardCharsets.UTF_8);
        AppleHwDetector.SocInfo m4Max = AppleHwDetector.parseDeviceTreeSoc(m4MaxCompat, "Apple MacBook Pro (16-inch, M4 Max)", true);
        assertTrue(m4Max.appleSilicon());
        assertTrue(m4Max.uma());
        assertEquals("Apple M4 Max (t6041)", m4Max.socName());

        byte[] m3MaxCompat = "apple,j516c\0apple,t6031\0apple,arm-platform\0".getBytes(StandardCharsets.UTF_8);
        AppleHwDetector.SocInfo m3Max = AppleHwDetector.parseDeviceTreeSoc(m3MaxCompat, "Apple MacBook Pro (M3 Max)", true);
        assertTrue(m3Max.appleSilicon());
        assertEquals("Apple M3 Max (t6031)", m3Max.socName());

        byte[] m1Compat = "apple,j293\0apple,t8103\0apple,arm-platform\0".getBytes(StandardCharsets.UTF_8);
        AppleHwDetector.SocInfo m1 = AppleHwDetector.parseDeviceTreeSoc(m1Compat, "Apple MacBook Pro (M1)", true);
        assertTrue(m1.appleSilicon());
        assertEquals("Apple M1 (t8103)", m1.socName());

        byte[] m5Compat = "apple,t8142\0apple,arm-platform\0".getBytes(StandardCharsets.UTF_8);
        AppleHwDetector.SocInfo m5 = AppleHwDetector.parseDeviceTreeSoc(m5Compat, null, true);
        assertTrue(m5.appleSilicon());
        assertEquals("Apple M5 (t8142)", m5.socName());

        byte[] qcomCompat = "qcom,sc8280xp\0".getBytes(StandardCharsets.UTF_8);
        AppleHwDetector.SocInfo qcom = AppleHwDetector.parseDeviceTreeSoc(qcomCompat, "Snapdragon 8cx Gen 3", true);
        assertFalse(qcom.appleSilicon());
        assertTrue(qcom.uma());
        assertEquals("Snapdragon 8cx Gen 3", qcom.socName());

        AppleHwDetector.SocInfo x86 = AppleHwDetector.parseDeviceTreeSoc(null, null, false);
        assertFalse(x86.appleSilicon());
        assertFalse(x86.uma());
    }

    @Test
    void optimalChunkBuilderThreadCountMath() {
        // M4 Max 10P+4E -> max(2, 10 - 2) = 8
        assertEquals(8, AppleHwProfile.computeOptimalChunkBuilderThreads(10));
        // M3 Max / M4 Max 16-core 12P+4E -> max(2, 12 - 2) = 10
        assertEquals(10, AppleHwProfile.computeOptimalChunkBuilderThreads(12));
        // M1 / M2 / M3 / M4 base 4P -> max(2, 4 - 2) = 2
        assertEquals(2, AppleHwProfile.computeOptimalChunkBuilderThreads(4));
        // M1 Pro / Max 8P -> max(2, 8 - 2) = 6
        assertEquals(6, AppleHwProfile.computeOptimalChunkBuilderThreads(8));
        // M2 Ultra 16P -> max(2, 16 - 2) = 14
        assertEquals(14, AppleHwProfile.computeOptimalChunkBuilderThreads(16));
        // Small / edge core counts
        assertEquals(2, AppleHwProfile.computeOptimalChunkBuilderThreads(3));
        assertEquals(2, AppleHwProfile.computeOptimalChunkBuilderThreads(2));
        assertEquals(1, AppleHwProfile.computeOptimalChunkBuilderThreads(1));
        assertEquals(1, AppleHwProfile.computeOptimalChunkBuilderThreads(0));
    }

    @Test
    void resolveOptimalChunkBuilderThreadsRespectsConfigAndPlatform() {
        AppleHwProfile m4Max = new AppleHwProfile(
                1, 14, 10, 4, 0x3FF0L, 0x000FL, true, true, true, true, "Apple M4 Max (t6041)"
        );
        AppleHwProfile x86 = new AppleHwProfile(
                1, 24, 24, 0, 0xFFFFFFL, 0L, false, false, false, false, "AMD Ryzen 9 9900X"
        );

        // Default config on Apple Silicon M4 Max -> 8 P-core workers
        assertEquals(8, BorealiumTrack1Bootstrap.resolveOptimalChunkBuilderThreads(m4Max, BorealiumConfigView.DEFAULT, 14));

        // Non-Apple x86 -> defer to Sodium (-1)
        assertEquals(-1, BorealiumTrack1Bootstrap.resolveOptimalChunkBuilderThreads(x86, BorealiumConfigView.DEFAULT, 24));

        // Pinning disabled -> defer to Sodium (-1)
        BorealiumConfigView pinningOff = configWith(true, false, 0);
        assertEquals(-1, BorealiumTrack1Bootstrap.resolveOptimalChunkBuilderThreads(m4Max, pinningOff, 14));

        // Mod disabled -> defer to Sodium (-1)
        BorealiumConfigView disabled = configWith(false, true, 6);
        assertEquals(-1, BorealiumTrack1Bootstrap.resolveOptimalChunkBuilderThreads(m4Max, disabled, 14));

        // Explicit Borealium thread override -> respected and clamped
        BorealiumConfigView override6 = configWith(true, true, 6);
        assertEquals(6, BorealiumTrack1Bootstrap.resolveOptimalChunkBuilderThreads(m4Max, override6, 14));
        BorealiumConfigView override99 = configWith(true, true, 99);
        assertEquals(14, BorealiumTrack1Bootstrap.resolveOptimalChunkBuilderThreads(m4Max, override99, 14));
    }

    @Test
    void syntheticSysfsAndDeviceTreeMatchesBetweenNativeAndJava(@TempDir Path tempDir) throws IOException {
        assertTrue(BorealiumNative.ensureLoaded(), "libborealium_native.so must load for JNI tests");

        // 1. M4 Max 10P+4E with cpu_capacity
        Path m4Dt = tempDir.resolve("m4-dt");
        Path m4Cpu = tempDir.resolve("m4-cpu");
        writeSyntheticTree(
                m4Dt, m4Cpu,
                "apple,j616c\0apple,t6041\0apple,arm-platform\0",
                "Apple MacBook Pro (16-inch, M4 Max)",
                "0-13",
                new long[]{450, 450, 450, 450, 1024, 1024, 1024, 1024, 1024, 1024, 1024, 1024, 1024, 1024},
                true
        );

        AppleHwProfile nativeM4 = AppleHwNative.detectHardwareFromPaths(m4Dt, m4Cpu, null);
        AppleHwProfile javaM4 = AppleHwDetector.detectFromPaths(m4Dt, m4Cpu, null, true, true);
        assertNotNull(nativeM4);
        assertEquals(1, nativeM4.abiVersion());
        assertEquals("Apple M4 Max (t6041)", nativeM4.socName());
        assertTrue(nativeM4.appleSilicon());
        assertTrue(nativeM4.uma());
        assertEquals(14, nativeM4.totalCores());
        assertEquals(10, nativeM4.pCores());
        assertEquals(4, nativeM4.eCores());
        assertEquals(0x3FF0L, nativeM4.pCoreMask());
        assertEquals(0x000FL, nativeM4.eCoreMask());
        assertEquals(8, nativeM4.optimalChunkBuilderThreads());

        assertEquals(nativeM4.socName(), javaM4.socName());
        assertEquals(nativeM4.totalCores(), javaM4.totalCores());
        assertEquals(nativeM4.pCores(), javaM4.pCores());
        assertEquals(nativeM4.eCores(), javaM4.eCores());
        assertEquals(nativeM4.pCoreMask(), javaM4.pCoreMask());
        assertEquals(nativeM4.eCoreMask(), javaM4.eCoreMask());

        // 2. M3 Max 12P+4E using cpufreq/cpuinfo_max_freq fallback (no cpu_capacity files)
        Path m3Dt = tempDir.resolve("m3-dt");
        Path m3Cpu = tempDir.resolve("m3-cpu");
        writeSyntheticTree(
                m3Dt, m3Cpu,
                "apple,t6031\0apple,arm-platform\0",
                "Apple MacBook Pro (M3 Max)",
                "0-15",
                new long[]{
                        2748000, 2748000, 2748000, 2748000,
                        4056000, 4056000, 4056000, 4056000,
                        4056000, 4056000, 4056000, 4056000,
                        4056000, 4056000, 4056000, 4056000
                },
                false
        );

        AppleHwProfile nativeM3 = AppleHwNative.detectHardwareFromPaths(m3Dt, m3Cpu, null);
        assertNotNull(nativeM3);
        assertEquals("Apple M3 Max (t6031)", nativeM3.socName());
        assertTrue(nativeM3.appleSilicon());
        assertEquals(16, nativeM3.totalCores());
        assertEquals(12, nativeM3.pCores());
        assertEquals(4, nativeM3.eCores());
        assertEquals(0xFFF0L, nativeM3.pCoreMask());
        assertEquals(0x000FL, nativeM3.eCoreMask());
        assertEquals(10, nativeM3.optimalChunkBuilderThreads());

        // 3. Homogeneous x86 synthetic tree
        Path x86Cpu = tempDir.resolve("x86-cpu");
        Path x86Info = tempDir.resolve("cpuinfo");
        Files.writeString(x86Info, "processor\t: 0\nmodel name\t: AMD Ryzen 9 9900X 12-Core Processor\n");
        writeSyntheticTree(
                tempDir.resolve("missing-dt"), x86Cpu,
                null, null,
                "0-7",
                new long[]{1024, 1024, 1024, 1024, 1024, 1024, 1024, 1024},
                true
        );

        AppleHwProfile nativeX86 = AppleHwNative.detectHardwareFromPaths(tempDir.resolve("missing-dt"), x86Cpu, x86Info);
        assertNotNull(nativeX86);
        assertFalse(nativeX86.appleSilicon());
        assertFalse(nativeX86.uma());
        assertEquals("AMD Ryzen 9 9900X 12-Core Processor", nativeX86.socName());
        assertEquals(8, nativeX86.totalCores());
        assertEquals(8, nativeX86.pCores());
        assertEquals(0, nativeX86.eCores());
        assertEquals(0xFFL, nativeX86.pCoreMask());
        assertEquals(0L, nativeX86.eCoreMask());
    }

    @Test
    void nativeJniRoundTripAndThreadAffinityPinning() throws InterruptedException {
        assertTrue(BorealiumNative.ensureLoaded(), "Native library should be loaded in test runtime");
        assertTrue(BorealiumNative.isAvailable());

        AppleHwProfile host = AppleHwDetector.detectAndPublish();
        assertNotNull(host);
        assertEquals(1, host.abiVersion());
        assertTrue(host.totalCores() >= 1);
        assertEquals(host.totalCores(), host.pCores() + host.eCores());
        assertTrue(host.pCores() >= 1);
        assertNotEquals(0L, host.pCoreMask());
        assertFalse(host.socName().isBlank());

        // Verify BorealiumMetrics was updated
        assertEquals(host.socName(), BorealiumMetrics.INSTANCE.activeSocName());
        assertEquals(host.pCores(), BorealiumMetrics.INSTANCE.pCoreCount());
        assertEquals(host.eCores(), BorealiumMetrics.INSTANCE.eCoreCount());

        // Test pthread_setaffinity_np round-trip on an isolated worker thread
        AtomicLong initialMask = new AtomicLong();
        AtomicLong singleCoreMask = new AtomicLong();
        AtomicLong restoredMask = new AtomicLong();
        AtomicBoolean pCorePinOk = new AtomicBoolean();
        AtomicBoolean eCorePinOk = new AtomicBoolean();
        AtomicBoolean invalidCoreRejected = new AtomicBoolean();
        AtomicReference<Throwable> error = new AtomicReference<>();

        Thread worker = new Thread(() -> {
            try {
                long orig = AppleHwNative.getCurrentThreadAffinityMask();
                initialMask.set(orig);

                int firstAllowedCpu = Long.numberOfTrailingZeros(orig);
                assertTrue(AppleHwNative.pinCurrentThreadToCore(firstAllowedCpu));
                singleCoreMask.set(AppleHwNative.getCurrentThreadAffinityMask());

                // Invalid CPU IDs must fail cleanly without crashing
                invalidCoreRejected.set(
                        !AppleHwNative.pinCurrentThreadToCore(-1) && !AppleHwNative.pinCurrentThreadToCore(64)
                );

                // P-core and E-core pinning helpers must succeed cleanly (no-op if eCores == 0)
                pCorePinOk.set(AppleHwNative.pinCurrentThreadToPCores());
                eCorePinOk.set(AppleHwNative.pinCurrentThreadToECores());

                assertTrue(AppleHwNative.pinCurrentThreadMask(orig));
                restoredMask.set(AppleHwNative.getCurrentThreadAffinityMask());
            } catch (Throwable t) {
                error.set(t);
            }
        }, "borealium-affinity-test");
        worker.start();
        worker.join(5000);

        assertNull(error.get(), () -> "Worker thread threw: " + error.get());
        assertNotEquals(0L, initialMask.get());
        int expectedCpu = Long.numberOfTrailingZeros(initialMask.get());
        assertEquals(1L << expectedCpu, singleCoreMask.get());
        assertEquals(initialMask.get(), restoredMask.get());
        assertTrue(pCorePinOk.get());
        assertTrue(eCorePinOk.get());
        assertTrue(invalidCoreRejected.get());

        // Bootstrap init should be safe and idempotent
        BorealiumTrack1Bootstrap.init();
        BorealiumTrack1Bootstrap.init();
    }

    private static void writeSyntheticTree(Path dtRoot,
                                           Path cpuRoot,
                                           String compatNulDelimited,
                                           String model,
                                           String onlineRange,
                                           long[] values,
                                           boolean writeCpuCapacity) throws IOException {
        if (compatNulDelimited != null) {
            Files.createDirectories(dtRoot);
            Files.write(dtRoot.resolve("compatible"), compatNulDelimited.getBytes(StandardCharsets.UTF_8));
        }
        if (model != null) {
            Files.createDirectories(dtRoot);
            Files.writeString(dtRoot.resolve("model"), model);
        }
        Files.createDirectories(cpuRoot);
        Files.writeString(cpuRoot.resolve("online"), onlineRange + "\n");
        for (int i = 0; i < values.length; i++) {
            Path cpuDir = cpuRoot.resolve("cpu" + i);
            if (writeCpuCapacity) {
                Files.createDirectories(cpuDir);
                Files.writeString(cpuDir.resolve("cpu_capacity"), values[i] + "\n");
            } else {
                Path freqDir = cpuDir.resolve("cpufreq");
                Files.createDirectories(freqDir);
                Files.writeString(freqDir.resolve("cpuinfo_max_freq"), values[i] + "\n");
            }
        }
    }

    private static BorealiumConfigView configWith(boolean enabled, boolean pCorePinning, int threadOverride) {
        return new BorealiumConfigView() {
            @Override public boolean enabled() { return enabled; }
            @Override public boolean tbdrShaderOpt() { return true; }
            @Override public boolean fastNearestSampling() { return true; }
            @Override public boolean fp16ShaderMath() { return true; }
            @Override public boolean earlyFragmentTests() { return true; }
            @Override public boolean neonQuadOptimizer() { return true; }
            @Override public boolean greedyQuadMerging() { return false; }
            @Override public boolean umaZeroCopyStaging() { return true; }
            @Override public int stagingRingMiB() { return 64; }
            @Override public boolean frontToBackSorting() { return true; }
            @Override public boolean tightAabbCulling() { return true; }
            @Override public boolean vulkanHiZCulling() { return true; }
            @Override public boolean indirectBatchConsolidation() { return true; }
            @Override public boolean pCoreThreadPinning() { return pCorePinning; }
            @Override public int chunkBuilderThreadsOverride() { return threadOverride; }
            @Override public boolean entityParticleOpt() { return true; }
            @Override public boolean f3TelemetryOverlay() { return true; }
        };
    }
}
