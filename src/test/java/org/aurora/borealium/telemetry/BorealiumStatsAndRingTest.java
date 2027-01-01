package org.aurora.borealium.telemetry;

import org.aurora.borealium.bench.BorealiumBenchmark;
import org.aurora.borealium.bench.BorealiumBenchmark.FrametimeStats;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BorealiumStatsAndRingTest {

    @BeforeEach
    void setUp() {
        BorealiumTelemetryGate.resetForTests();
        BorealiumBenchmark.INSTANCE.resetForTests();
    }

    @AfterEach
    void tearDown() {
        BorealiumTelemetryGate.resetForTests();
        BorealiumBenchmark.INSTANCE.resetForTests();
    }

    @Test
    void emptyAndNonPositiveSamplesReturnZeroStats() {
        assertEquals(FrametimeStats.EMPTY, BorealiumBenchmark.computeStats(null));
        assertEquals(FrametimeStats.EMPTY, BorealiumBenchmark.computeStats(new long[0]));
        assertEquals(FrametimeStats.EMPTY, BorealiumBenchmark.computeStats(new long[] {0L, -5_000_000L}));
    }

    @Test
    void singleSampleExactMetrics() {
        long tenMsNs = 10_000_000L;
        FrametimeStats s = BorealiumBenchmark.computeStats(new long[] {tenMsNs});

        assertEquals(1, s.sampleCount());
        assertEquals(100.0, s.meanFps(), 1e-6);
        assertEquals(100.0, s.onePercentLowFps(), 1e-6);
        assertEquals(100.0, s.pointOnePercentLowFps(), 1e-6);
        assertEquals(10.0, s.meanMs(), 1e-6);
        assertEquals(10.0, s.p50Ms(), 1e-6);
        assertEquals(10.0, s.p95Ms(), 1e-6);
        assertEquals(10.0, s.p99Ms(), 1e-6);
        assertEquals(0.0, s.jitterStddevMs(), 1e-6);
    }

    @Test
    void evenSampleCountComputesExactInterpolatedMedian() {
        FrametimeStats s = BorealiumBenchmark.computeStats(new long[] {
                40_000_000L, 10_000_000L, 30_000_000L, 20_000_000L
        });
        assertEquals(4, s.sampleCount());
        assertEquals(25.0, s.meanMs(), 1e-6);
        assertEquals(25.0, s.p50Ms(), 1e-6);
        assertEquals(40.0, s.meanFps(), 1e-6);
    }

    @Test
    void bimodalStutterSpikesReflectOnePercentAndPointOnePercentLows() {
        // 1000 frames: 980 fast frames at 5.0 ms (200 FPS), 19 spikes at 40.0 ms (25 FPS), 1 severe spike at 100.0 ms (10 FPS)
        long[] samples = new long[1000];
        for (int i = 0; i < 980; i++) {
            samples[i] = 5_000_000L;
        }
        for (int i = 980; i < 999; i++) {
            samples[i] = 40_000_000L;
        }
        samples[999] = 100_000_000L;

        // Reverse deterministically to ensure sorting is exercised
        for (int i = 0, j = samples.length - 1; i < j; i++, j--) {
            long tmp = samples[i];
            samples[i] = samples[j];
            samples[j] = tmp;
        }

        FrametimeStats s = BorealiumBenchmark.computeStats(samples);
        assertEquals(1000, s.sampleCount());

        // Total time = 980*5 + 19*40 + 100 = 4900 + 760 + 100 = 5760 ms -> mean = 5.76 ms
        assertEquals(5.76, s.meanMs(), 1e-4);
        assertEquals(1000.0 / 5.76, s.meanFps(), 1e-3);

        // Slowest 1% (10 frames): 9*40 + 100 = 460 ms -> avg 46.0 ms -> 21.739 FPS
        assertEquals(1000.0 / 46.0, s.onePercentLowFps(), 1e-3);

        // Slowest 0.1% (1 frame): 100.0 ms -> 10.0 FPS
        assertEquals(10.0, s.pointOnePercentLowFps(), 1e-4);

        assertEquals(5.0, s.p50Ms(), 1e-6);
        assertEquals(5.0, s.p95Ms(), 1e-6);
        assertEquals(40.0, s.p99Ms(), 1e-6);
        assertTrue(s.jitterStddevMs() > 5.0, "jitter stddev should be substantial on spikes");
        assertTrue(s.pointOnePercentLowFps() <= s.onePercentLowFps());
        assertTrue(s.onePercentLowFps() <= s.meanFps());
        assertTrue(s.p50Ms() <= s.p95Ms() && s.p95Ms() <= s.p99Ms());
    }

    @Test
    void ringBufferCapsAt4096SamplesAndEvictsOldest() {
        BorealiumTelemetryGate.setProfilingEnabled(true);
        BorealiumBenchmark bench = new BorealiumBenchmark();

        // Push 1000 slow frames (20 ms = 50 FPS) followed by 4096 fast frames (4 ms = 250 FPS)
        long t = 1_000_000_000L;
        for (int i = 0; i < 1000; i++) {
            t += 20_000_000L;
            bench.onFrameDurationNs(20_000_000L, t);
        }
        for (int i = 0; i < BorealiumBenchmark.RING_CAPACITY; i++) {
            t += 4_000_000L;
            bench.onFrameDurationNs(4_000_000L, t);
        }

        assertEquals(BorealiumBenchmark.RING_CAPACITY, bench.ringSampleCount());
        FrametimeStats live = bench.snapshotLiveStats();
        assertEquals(BorealiumBenchmark.RING_CAPACITY, live.sampleCount());
        assertEquals(250.0, live.meanFps(), 1e-4);
        assertEquals(250.0, live.onePercentLowFps(), 1e-4);
        assertEquals(250.0, live.pointOnePercentLowFps(), 1e-4);
        assertEquals(4.0, live.p50Ms(), 1e-6);
        assertEquals(4.0, live.p99Ms(), 1e-6);
    }
}
