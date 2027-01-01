package org.aurora.borealium.sched2;

import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumNative;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.config.BorealiumConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class ClusterTopologyTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        ClusterThreadScheduler.setTopologyForTesting(null);
    }

    @Test
    void detectsM4MaxJ616cMultiClusterL2TopologyJavaAndNativeParity() throws IOException {
        Path dt = tempDir.resolve("dt-j616c");
        Path cpu = tempDir.resolve("cpu-j616c");
        Path cpuinfo = tempDir.resolve("cpuinfo-j616c");
        Files.createDirectories(dt);
        Files.writeString(dt.resolve("compatible"), "apple,j616c\0apple,t6041\0apple,arm-platform\0", StandardCharsets.UTF_8);

        // Real J616C topology: P0 = cpu0,5-8 (cap 1024), E0 = cpu1-4 (cap 440), P1 = cpu9-13 (cap 1024)
        for (int c = 0; c < 14; c++) {
            boolean isE = (c >= 1 && c <= 4);
            String l2Shared = isE ? "1-4" : (c <= 8 ? "0,5-8" : "9-13");
            writeCpuSysfs(cpu, c, isE ? 440 : 1024, l2Shared, null, null);
        }
        Files.writeString(cpuinfo, "processor : 0\nCPU implementer : 0x61\n", StandardCharsets.UTF_8);

        ClusterTopology javaTopo = ClusterTopology.detectFromPathsJava(dt, cpu, cpuinfo);
        assertJ616cTopology(javaTopo);

        // Verify native C implementation matches Java 1:1 when native library is loaded
        if (BorealiumNative.ensureLoaded()) {
            ClusterTopology nativeTopo = ClusterTopologyNative.detectClustersFromPaths(dt, cpu, cpuinfo);
            assertJ616cTopology(nativeTopo);
            assertEquals(javaTopo.totalCores(), nativeTopo.totalCores());
            assertEquals(javaTopo.pCores(), nativeTopo.pCores());
            assertEquals(javaTopo.eCores(), nativeTopo.eCores());
            assertEquals(javaTopo.pClusterCount(), nativeTopo.pClusterCount());
            assertArrayEquals(javaTopo.pClusterMasksCopy(), nativeTopo.pClusterMasksCopy());
            assertEquals(javaTopo.eClusterMask(), nativeTopo.eClusterMask());
            assertEquals(javaTopo.renderCoreId(), nativeTopo.renderCoreId());
            assertEquals(javaTopo.hasDistinctPClusters(), nativeTopo.hasDistinctPClusters());
        }
    }

    private static void assertJ616cTopology(ClusterTopology topo) {
        assertTrue(topo.isAppleSilicon());
        assertTrue(topo.isHeterogeneous());
        assertTrue(topo.hasDistinctPClusters());
        assertTrue(topo.shouldApplyClusterPinning());

        assertEquals(14, topo.totalCores());
        assertEquals(10, topo.pCores());
        assertEquals(4, topo.eCores());
        assertEquals(2, topo.pClusterCount());

        // P0 = cpu0,5-8 (0x01E1), P1 = cpu9-13 (0x3E00), E = cpu1-4 (0x001E)
        assertEquals(0x01E1L, topo.pClusterMask(0));
        assertEquals(0x3E00L, topo.pClusterMask(1));
        assertEquals(0x001EL, topo.eClusterMask());
        assertEquals(5, topo.pClusterCoreCount(0));
        assertEquals(5, topo.pClusterCoreCount(1));
        assertEquals(4, topo.eClusterCount());

        // Placement masks avoid boot/IRQ cpu0 while keeping P0 (cpu5-8) strictly isolated from P1 & E
        assertEquals(5, topo.renderCoreId());
        assertEquals(0x0020L, topo.renderCoreMask());
        assertEquals(0x01E0L, topo.renderThreadMask());
        assertEquals(0x01E0L, topo.p0SharedMask());
        assertEquals(0x3E00L, topo.chunkBuilderMask());
        assertEquals(0x001EL, topo.ioWorkerMask());
        assertEquals(0x3E1EL, topo.backgroundWorkerMask());

        // Strict disjointness invariants (cpu0 excluded from render/P0 shared; P0 disjoint from P1/E/bg)
        assertEquals(0L, topo.renderThreadMask() & 1L);
        assertEquals(0L, topo.p0SharedMask() & 1L);
        assertEquals(0L, topo.renderThreadMask() & topo.chunkBuilderMask());
        assertEquals(0L, topo.renderThreadMask() & topo.ioWorkerMask());
        assertEquals(0L, topo.p0SharedMask() & topo.chunkBuilderMask());
        assertEquals(0L, topo.p0SharedMask() & topo.ioWorkerMask());
        assertEquals(0L, topo.pClusterMask(0) & topo.backgroundWorkerMask());

        // Optimal ChunkBuilder count on 5P+5P = 5 workers pinned strictly to P1
        assertEquals(5, topo.optimalChunkBuilderThreads());
    }

    @Test
    void detectsSinglePClusterAppleSiliconAndCpufreqFallback() throws IOException {
        Path dt = tempDir.resolve("dt-m4");
        Path cpu = tempDir.resolve("cpu-m4");
        Path cpuinfo = tempDir.resolve("cpuinfo-m4");
        Files.createDirectories(dt);
        Files.writeString(dt.resolve("compatible"), "apple,t8132\0apple,arm-platform\0", StandardCharsets.UTF_8);

        // Base M4 (4P + 6E): only cpufreq/related_cpus present (no cache/index2)
        for (int c = 0; c < 10; c++) {
            boolean isE = c < 6;
            writeCpuSysfs(cpu, c, isE ? 400 : 1024, null, null, isE ? "0-5" : "6-9");
        }
        Files.writeString(cpuinfo, "processor : 0\nCPU implementer : 0x61\n", StandardCharsets.UTF_8);

        ClusterTopology topo = ClusterTopology.detectFromPathsJava(dt, cpu, cpuinfo);
        assertTrue(topo.isAppleSilicon());
        assertTrue(topo.isHeterogeneous());
        assertFalse(topo.hasDistinctPClusters());
        assertTrue(topo.shouldApplyClusterPinning());

        assertEquals(1, topo.pClusterCount());
        assertEquals(0x03C0L, topo.pClusterMask(0)); // cpu6-9
        assertEquals(0x003FL, topo.eClusterMask());  // cpu0-5
        assertEquals(6, topo.renderCoreId());
        assertEquals(1L << 6, topo.renderCoreMask());
        assertEquals(0x03C0L, topo.renderThreadMask()); // cpu6-9 (no cpu0 in P0)
        assertEquals(0x03C0L, topo.p0SharedMask());
        assertEquals(0x03C0L, topo.chunkBuilderMask());
        assertEquals(0x003FL, topo.ioWorkerMask());
        assertEquals(0x003FL, topo.backgroundWorkerMask());
        assertEquals(2, topo.optimalChunkBuilderThreads());
    }

    @Test
    void symmetricX86Ryzen24ThreadSafelyFallsBackWithoutPinning() throws IOException {
        Path dt = tempDir.resolve("dt-x86");
        Path cpu = tempDir.resolve("cpu-x86");
        Path cpuinfo = tempDir.resolve("cpuinfo-x86");
        Files.createDirectories(dt);

        // Ryzen 9 9900X: 12 physical cores x 2 SMT threads, each pair shares L2
        for (int c = 0; c < 24; c++) {
            int pair = c % 12;
            String shared = pair + "," + (pair + 12);
            writeCpuSysfs(cpu, c, -1, shared, null, null);
        }
        Files.writeString(cpuinfo, "vendor_id : AuthenticAMD\nmodel name : AMD Ryzen 9 9900X\n", StandardCharsets.UTF_8);

        ClusterTopology javaTopo = ClusterTopology.detectFromPathsJava(dt, cpu, cpuinfo);
        assertFalse(javaTopo.isAppleSilicon());
        assertFalse(javaTopo.isHeterogeneous());
        assertFalse(javaTopo.hasDistinctPClusters());
        assertFalse(javaTopo.shouldApplyClusterPinning());
        assertEquals(1, javaTopo.pClusterCount());
        assertEquals(-1, javaTopo.optimalChunkBuilderThreads());

        if (BorealiumNative.ensureLoaded()) {
            ClusterTopology nativeTopo = ClusterTopologyNative.detectClustersFromPaths(dt, cpu, cpuinfo);
            assertFalse(nativeTopo.shouldApplyClusterPinning());
            assertFalse(nativeTopo.hasDistinctPClusters());
            assertEquals(1, nativeTopo.pClusterCount());
        }
    }

    @Test
    void lazyRenderPinNeverClampsAvailableProcessorsOrCapsChunkBuilderBelowDefault() {
        int procsBefore = Runtime.getRuntime().availableProcessors();

        ClusterTopology symmetric = new ClusterTopology(
                1, 24, 24, 0, new long[]{0xFFFFFFL}, 0L, 0, 0xFFFFFFL, 0, false, false, false
        );
        ClusterThreadScheduler.setTopologyForTesting(symmetric);
        assertFalse(ClusterThreadScheduler.pinRenderThreadLazily(0));
        assertFalse(ClusterThreadScheduler.pinRenderThreadLazily(100));

        ClusterTopology j616c = new ClusterTopology(
                1, 14, 10, 4, new long[]{0x01E1L, 0x3E00L}, 0x001EL, 4, 0x3FFFL, 0, true, true, true
        );
        ClusterThreadScheduler.setTopologyForTesting(j616c);

        // Render thread must NEVER narrow its sched_setaffinity mask (avoids 14->4 availableProcessors()
        // clamp and pthread clone() inheritance trap), both below and above the frame threshold.
        assertFalse(ClusterThreadScheduler.pinRenderThreadLazily(0));
        assertFalse(ClusterThreadScheduler.pinRenderThreadLazily(ClusterThreadScheduler.LAZY_RENDER_PIN_FRAME_THRESHOLD - 1));
        assertFalse(ClusterThreadScheduler.pinRenderThreadLazily(ClusterThreadScheduler.LAZY_RENDER_PIN_FRAME_THRESHOLD));
        assertFalse(ClusterThreadScheduler.pinRenderThreadLazily(500));
        assertEquals(procsBefore, Runtime.getRuntime().availableProcessors(),
                "Render-thread lazy hook must never reduce Runtime.availableProcessors()");

        // When chunkBuilderThreadsOverride == 0, NEVER cap ChunkBuilder below Sodium's default (-1 = keep default)
        BorealiumConfigView defaultCfg = BorealiumServices.config();
        assertEquals(-1, ClusterThreadScheduler.resolveClusterOptimalChunkBuilderThreads(j616c, defaultCfg, 14));
        assertEquals(-1, ClusterThreadScheduler.resolveClusterOptimalChunkBuilderThreads(j616c, defaultCfg, 6));

        // Explicit positive user override is still honored and clamped to defaultThreads
        BorealiumConfig overrideCfg = new BorealiumConfig();
        overrideCfg.setChunkBuilderThreadsOverride(8);
        assertEquals(8, ClusterThreadScheduler.resolveClusterOptimalChunkBuilderThreads(j616c, overrideCfg, 14));
        assertEquals(6, ClusterThreadScheduler.resolveClusterOptimalChunkBuilderThreads(j616c, overrideCfg, 6));

        // Restoring without pinning is a safe no-op
        assertDoesNotThrow(ClusterThreadScheduler::restoreRenderThreadAffinity);
    }

    @Test
    void nativeLinuxSchedulingControlsWorkOnWorkerThread() throws InterruptedException {
        if (!BorealiumNative.ensureLoaded()) {
            return;
        }
        AtomicBoolean batchOk = new AtomicBoolean(false);
        AtomicBoolean niceOk = new AtomicBoolean(false);
        AtomicBoolean slackOk = new AtomicBoolean(false);

        Thread worker = new Thread(() -> {
            batchOk.set(ClusterTopologyNative.setThreadBatch());
            niceOk.set(ClusterTopologyNative.setThreadNice(6));
            slackOk.set(ClusterTopologyNative.setTimerSlackNs(1L));
        }, "Borealium-Sched2-TestWorker");
        worker.start();
        worker.join(5000);
        assertFalse(worker.isAlive());

        if (System.getProperty("os.name", "").toLowerCase().contains("linux")) {
            assertTrue(batchOk.get(), "SCHED_BATCH should succeed unprivileged on Linux");
            assertTrue(niceOk.get(), "Raising nice (+6) should succeed unprivileged on Linux");
            assertTrue(slackOk.get(), "PR_SET_TIMERSLACK should succeed on Linux");
        }
    }

    private static void writeCpuSysfs(
            Path cpuRoot,
            int cpuId,
            int capacity,
            String l2SharedList,
            String clusterCpusList,
            String cpufreqRelated
    ) throws IOException {
        Path cpuDir = cpuRoot.resolve("cpu" + cpuId);
        Files.createDirectories(cpuDir);
        if (capacity >= 0) {
            Files.writeString(cpuDir.resolve("cpu_capacity"), capacity + "\n", StandardCharsets.UTF_8);
        }
        if (l2SharedList != null) {
            Path cacheDir = cpuDir.resolve("cache/index2");
            Files.createDirectories(cacheDir);
            Files.writeString(cacheDir.resolve("shared_cpu_list"), l2SharedList + "\n", StandardCharsets.UTF_8);
        }
        if (clusterCpusList != null) {
            Path topoDir = cpuDir.resolve("topology");
            Files.createDirectories(topoDir);
            Files.writeString(topoDir.resolve("cluster_cpus_list"), clusterCpusList + "\n", StandardCharsets.UTF_8);
        }
        if (cpufreqRelated != null) {
            Path freqDir = cpuDir.resolve("cpufreq");
            Files.createDirectories(freqDir);
            Files.writeString(freqDir.resolve("related_cpus"), cpufreqRelated + "\n", StandardCharsets.UTF_8);
        }
    }
}
