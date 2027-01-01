package org.aurora.borealium.sched2;

import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.hw.AppleHwNative;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * M4 10P+4E L2-cluster-aware thread scheduler.
 *
 * <p>Core placement policy on Apple M4 Max (J616C: P0=cpu0,5-8, E=cpu1-4, P1=cpu9-13):
 * <ul>
 *   <li><b>Render Thread:</b> Left on the full online CPU mask so Linux
 *       {@link Runtime#availableProcessors()} never drops below 14 and {@code clone()}
 *       affinity inheritance never traps lazily spawned threads. Only sets
 *       {@code timerslack=1ns} lazily once in-world. Core isolation is achieved strictly
 *       from the worker side.</li>
 *   <li><b>Integrated Server + Sodium AsyncCull:</b> Non-boot P0 cores (cpu5-8, 0x01E0).</li>
 *   <li><b>Sodium ChunkBuilder Workers:</b> Dedicated P1 cluster (cpu9-13, 0x3E00) with
 *       {@code SCHED_BATCH} + {@code nice +6} (zero P0 L2 thrashing), without capping worker
 *       count below Sodium's default.</li>
 *   <li><b>I/O &amp; Background / C2ME Workers:</b> E-cluster (cpu1-4, 0x001E; or E+P1 with
 *       {@code SCHED_BATCH} + {@code nice +12} when C2ME is active), strictly excluding P0.</li>
 * </ul>
 */
public final class ClusterThreadScheduler {
    private static final Logger LOGGER = LoggerFactory.getLogger("Borealium/Sched2");

    /** Defer render-thread timer-slack adjustment until N in-world frames. */
    public static final int LAZY_RENDER_PIN_FRAME_THRESHOLD = 30;
    public static final int CHUNK_BUILDER_NICE = 6;
    public static final int ASYNC_CULL_NICE = 1;
    public static final int IO_WORKER_NICE = 2;
    public static final int BACKGROUND_WORKER_NICE = 12;

    private static volatile ClusterTopology cachedTopology;
    private static boolean renderTimerSlackApplied;
    private static final AtomicBoolean LOGGED_TOPOLOGY = new AtomicBoolean(false);
    private static final AtomicInteger CHUNK_BUILDER_WORKER_ORDINAL = new AtomicInteger(0);

    private ClusterThreadScheduler() {}

    public static ClusterTopology getTopology() {
        ClusterTopology current = cachedTopology;
        if (current != null) {
            return current;
        }
        synchronized (ClusterThreadScheduler.class) {
            if (cachedTopology == null) {
                cachedTopology = ClusterTopologyNative.detectClusters();
                if (LOGGED_TOPOLOGY.compareAndSet(false, true)) {
                    LOGGER.info("Detected L2 cluster topology: {}", cachedTopology.summary());
                }
            }
            return cachedTopology;
        }
    }

    /** Test-only override hook. */
    static void setTopologyForTesting(ClusterTopology topology) {
        cachedTopology = topology;
        renderTimerSlackApplied = false;
        CHUNK_BUILDER_WORKER_ORDINAL.set(0);
    }

    public static boolean isEnabled() {
        return (BorealiumServices.featureBits & BorealiumServices.BIT_P2_SCHED) != 0;
    }

    /**
     * Resolves ChunkBuilder worker count override for multi-cluster Apple Silicon.
     * Never caps automatic worker counts below Sodium's default: only applies an
     * explicit user {@code chunkBuilderThreadsOverride > 0}, returning {@code -1}
     * otherwise so Sodium keeps its full default worker pool.
     */
    public static int resolveClusterOptimalChunkBuilderThreads() {
        return resolveClusterOptimalChunkBuilderThreads(
                getTopology(),
                BorealiumServices.config(),
                Runtime.getRuntime().availableProcessors()
        );
    }

    public static int resolveClusterOptimalChunkBuilderThreads(
            ClusterTopology topology,
            BorealiumConfigView cfg,
            int maxAvailableThreads
    ) {
        if (topology == null || cfg == null || !cfg.enabled()) {
            return -1;
        }
        int explicitOverride = cfg.chunkBuilderThreadsOverride();
        if (explicitOverride > 0) {
            return Math.min(explicitOverride, Math.max(1, maxAvailableThreads));
        }
        return -1;
    }

    /**
     * Never narrows the Render Thread's {@code sched_setaffinity} mask: narrowing it
     * shrinks {@link Runtime#availableProcessors()} on Linux (clamping Sodium
     * {@code ChunkBuilder} restarts) and causes {@code clone()} inheritance to pile
     * lazily spawned threads onto the narrowed subset.
     *
     * <p>Only applies {@code timerslack=1ns} once after {@link #LAZY_RENDER_PIN_FRAME_THRESHOLD}
     * frames and always returns {@code false} (no affinity mask narrowing).
     */
    public static boolean pinRenderThreadLazily(int currentFrame) {
        if (renderTimerSlackApplied || currentFrame < LAZY_RENDER_PIN_FRAME_THRESHOLD || !isEnabled()) {
            return false;
        }
        ClusterTopology topo = getTopology();
        if (!topo.shouldApplyClusterPinning()) {
            renderTimerSlackApplied = true;
            return false;
        }
        renderTimerSlackApplied = true;
        ClusterTopologyNative.setTimerSlackNs(1L);
        return false;
    }

    /**
     * Resets lazy render-thread scheduler state on world unload. Since the Render Thread
     * is never pinned to a narrowed mask, no {@code sched_setaffinity} syscall is needed.
     */
    public static void restoreRenderThreadAffinity() {
        renderTimerSlackApplied = false;
        CHUNK_BUILDER_WORKER_ORDINAL.set(0);
    }

    /**
     * Pins the Integrated Server thread to the non-render P0 cores (sharing P0 L2 with Render).
     */
    public static boolean pinServerThread() {
        if (!isEnabled()) {
            return false;
        }
        ClusterTopology topo = getTopology();
        if (!topo.shouldApplyClusterPinning()) {
            return false;
        }
        long mask = topo.p0SharedMask();
        if (mask == 0L) {
            return false;
        }
        boolean ok = AppleHwNative.pinCurrentThreadMask(mask);
        if (ok) {
            LOGGER.debug("Pinned Integrated Server thread to P0-shared mask=0x{}", Long.toHexString(mask));
        }
        return ok;
    }

    /**
     * Pins Sodium's Async Cull Thread to P0 non-render cores + {@code nice +1}.
     */
    public static boolean pinAsyncCullThread() {
        if (!isEnabled()) {
            return false;
        }
        ClusterTopology topo = getTopology();
        if (!topo.shouldApplyClusterPinning()) {
            return false;
        }
        long mask = topo.p0SharedMask();
        if (mask == 0L) {
            return false;
        }
        boolean ok = AppleHwNative.pinCurrentThreadMask(mask);
        ClusterTopologyNative.setThreadNice(ASYNC_CULL_NICE);
        return ok;
    }

    /**
     * Resolves the CPU affinity mask for the {@code workerOrdinal}-th Sodium ChunkBuilder worker.
     *
     * <p>On multi-P-cluster Apple Silicon (e.g. M4 Max J616C: P0=5 cores, P1=5 cores, E=4 cores),
     * pinning all 8 default ChunkBuilder workers onto the 5-core P1 cluster creates 1.6x
     * oversubscription and scheduling/L2 jitter. Pinning the first {@code pClusterCoreCount(1)}
     * (5) workers strictly to P1 and placing overflow workers onto {@code backgroundWorkerMask()}
     * (P1+E, strictly disjoint from P0) preserves full 8-thread world-load throughput while
     * eliminating P1 oversubscription and keeping P0 100% isolated for the Render Thread.</p>
     */
    public static long resolveChunkBuilderWorkerMask(ClusterTopology topo, int workerOrdinal) {
        if (topo == null || !topo.shouldApplyClusterPinning()) {
            return 0L;
        }
        long p1Mask = topo.chunkBuilderMask();
        if (p1Mask == 0L) {
            return 0L;
        }
        if (topo.hasDistinctPClusters()) {
            int p1Cores = topo.pClusterCoreCount(1);
            long bgMask = topo.backgroundWorkerMask();
            if (p1Cores > 0 && workerOrdinal >= p1Cores && bgMask != 0L) {
                return bgMask;
            }
        }
        return p1Mask;
    }

    /**
     * Pins a Sodium ChunkBuilder worker thread to dedicated P1 cluster (with overflow workers
     * beyond P1's core count placed on P1+E, strictly excluding P0) + {@code SCHED_BATCH} +
     * {@code nice +6}. On homogeneous hosts, applies {@code SCHED_BATCH} + {@code nice +6}
     * without CPU pinning.
     */
    public static boolean pinChunkBuilderWorker() {
        if (!isEnabled()) {
            return false;
        }
        ClusterTopology topo = getTopology();
        ClusterTopologyNative.setThreadBatch();
        ClusterTopologyNative.setThreadNice(CHUNK_BUILDER_NICE);
        int ordinal = CHUNK_BUILDER_WORKER_ORDINAL.getAndIncrement();
        long mask = resolveChunkBuilderWorkerMask(topo, ordinal);
        if (mask == 0L) {
            return false;
        }
        return AppleHwNative.pinCurrentThreadMask(mask);
    }

    /**
     * Pins I/O / Netty / asset workers to the E-cluster + {@code nice +2}.
     */
    public static boolean pinIoWorker() {
        if (!isEnabled()) {
            return false;
        }
        ClusterTopology topo = getTopology();
        if (!topo.shouldApplyClusterPinning() || topo.eClusterMask() == 0L) {
            return false;
        }
        ClusterTopologyNative.setThreadNice(IO_WORKER_NICE);
        return AppleHwNative.pinCurrentThreadMask(topo.ioWorkerMask());
    }

    /**
     * Pins background / C2ME-style worker threads to E-cluster (or E+P1 when C2ME is active),
     * strictly excluding P0, with {@code SCHED_BATCH} + {@code nice +12}.
     */
    public static boolean pinBackgroundWorker() {
        if (!isEnabled()) {
            return false;
        }
        ClusterTopology topo = getTopology();
        if (!topo.shouldApplyClusterPinning()) {
            return false;
        }
        long mask = ModCompatMatrix.hasC2me() ? topo.backgroundWorkerMask() : topo.ioWorkerMask();
        if (mask == 0L) {
            return false;
        }
        ClusterTopologyNative.setThreadBatch();
        ClusterTopologyNative.setThreadNice(BACKGROUND_WORKER_NICE);
        return AppleHwNative.pinCurrentThreadMask(mask);
    }
}
