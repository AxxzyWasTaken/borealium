package org.aurora.borealium.sched2;

import org.aurora.borealium.hw.AppleHwDetector;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * Immutable multi-cluster L2 CPU topology model for heterogeneous Apple Silicon SoCs
 * (e.g. Apple M4 Max J616C: P0=cpu0,5-8 [0x01E1], E0=cpu1-4 [0x001E], P1=cpu9-13 [0x3E00])
 * with safe fallback on single-P-cluster and symmetric x86/ARM hosts.
 */
public final class ClusterTopology {
    public static final int MAX_P_CLUSTERS = 8;

    private final int abiVersion;
    private final int totalCores;
    private final int pCores;
    private final int eCores;
    private final long[] pClusterMasks;
    private final int[] pClusterCounts;
    private final long eClusterMask;
    private final int eClusterCount;
    private final long allOnlineMask;
    private final int renderCoreId;
    private final boolean heterogeneous;
    private final boolean appleSilicon;
    private final boolean distinctPClusters;

    public ClusterTopology(
            int abiVersion,
            int totalCores,
            int pCores,
            int eCores,
            long[] pClusterMasks,
            long eClusterMask,
            int eClusterCount,
            long allOnlineMask,
            int renderCoreId,
            boolean heterogeneous,
            boolean appleSilicon,
            boolean distinctPClusters
    ) {
        this.abiVersion = abiVersion;
        this.totalCores = Math.max(0, totalCores);
        this.pCores = Math.max(0, pCores);
        this.eCores = Math.max(0, eCores);
        int count = (pClusterMasks == null) ? 0 : Math.min(pClusterMasks.length, MAX_P_CLUSTERS);
        this.pClusterMasks = new long[count];
        this.pClusterCounts = new int[count];
        for (int i = 0; i < count; i++) {
            this.pClusterMasks[i] = pClusterMasks[i];
            this.pClusterCounts[i] = Long.bitCount(pClusterMasks[i]);
        }
        this.eClusterMask = eClusterMask;
        this.eClusterCount = Math.max(0, eClusterCount);
        this.allOnlineMask = allOnlineMask;
        this.renderCoreId = renderCoreId;
        this.heterogeneous = heterogeneous;
        this.appleSilicon = appleSilicon;
        this.distinctPClusters = distinctPClusters && count >= 2;
    }

    public int abiVersion() { return abiVersion; }
    public int totalCores() { return totalCores; }
    public int pCores() { return pCores; }
    public int eCores() { return eCores; }
    public int pClusterCount() { return pClusterMasks.length; }
    public long pClusterMask(int index) { return (index >= 0 && index < pClusterMasks.length) ? pClusterMasks[index] : 0L; }
    public int pClusterCoreCount(int index) { return (index >= 0 && index < pClusterCounts.length) ? pClusterCounts[index] : 0; }
    public long[] pClusterMasksCopy() { return Arrays.copyOf(pClusterMasks, pClusterMasks.length); }
    public long eClusterMask() { return eClusterMask; }
    public int eClusterCount() { return eClusterCount; }
    public long allOnlineMask() { return allOnlineMask; }
    public int renderCoreId() { return renderCoreId; }
    public boolean isHeterogeneous() { return heterogeneous; }
    public boolean isAppleSilicon() { return appleSilicon; }
    public boolean hasDistinctPClusters() { return distinctPClusters; }

    public long allPCoreMask() {
        long mask = 0L;
        for (long m : pClusterMasks) {
            mask |= m;
        }
        return mask;
    }

    /**
     * Returns true when multi-cluster / heterogeneous thread affinity pinning should be applied.
     * Always false on symmetric non-Apple x86/ARM hosts so default OS scheduling is preserved.
     */
    public boolean shouldApplyClusterPinning() {
        return (heterogeneous || appleSilicon) && pCores >= 2 && pClusterMasks.length >= 1 && renderCoreId >= 0;
    }

    /**
     * Preferred single P0 core ID mask (avoids boot/IRQ cpu0 when other P0 cores exist,
     * e.g. cpu5 = 0x0020 on J616C).
     */
    public long renderCoreMask() {
        if (renderCoreId < 0 || renderCoreId >= 64) {
            return 0L;
        }
        return 1L << renderCoreId;
    }

    /**
     * Multi-core P0 cluster mask for the Minecraft Render Thread, keeping it within P0's
     * shared 16 MiB L2 cache while avoiding single-core cpu0 IRQ/softirq contention and
     * single-core preemption spikes (e.g. cpu5-8 = 0x01E0 on J616C).
     */
    public long renderThreadMask() {
        if (pClusterMasks.length == 0) {
            return 0L;
        }
        long p0 = pClusterMasks[0];
        long p0NoCpu0 = p0 & ~1L;
        return (Long.bitCount(p0NoCpu0) >= 2) ? p0NoCpu0 : p0;
    }

    /**
     * P0 cores sharing the same 16 MiB L2 cache as the Render Thread while avoiding Linux
     * boot/IRQ core cpu0 when multiple P0 cores exist (e.g. cpu5-8 = 0x01E0 on J616C).
     * Used for Integrated Server + Sodium AsyncCull Thread.
     */
    public long p0SharedMask() {
        if (pClusterMasks.length == 0) {
            return 0L;
        }
        long p0 = pClusterMasks[0];
        long p0NoCpu0 = p0 & ~1L;
        return (p0NoCpu0 != 0L) ? p0NoCpu0 : p0;
    }

    /**
     * Dedicated non-P0 P-cluster(s) for Sodium ChunkBuilder meshing workers so heavy meshing
     * traffic never thrashes P0's L2 cache (e.g. P1 = cpu9-13 = 0x3E00 on J616C).
     * Falls back to P0 non-render cores on single-P-cluster SoCs (e.g. base M1/M2/M3/M4).
     */
    public long chunkBuilderMask() {
        if (pClusterMasks.length >= 2) {
            long mask = 0L;
            for (int i = 1; i < pClusterMasks.length; i++) {
                mask |= pClusterMasks[i];
            }
            if (mask != 0L) {
                return mask;
            }
        }
        return p0SharedMask();
    }

    /**
     * Optimal ChunkBuilder worker count for cluster-isolated meshing:
     * - Multi-P-cluster (e.g. M4 Max J616C 5P+5P): exact P1+ core count (5 workers, zero P0 spill).
     * - Single-P-cluster Apple Silicon (e.g. M4 base 4P): {@code max(2, pCores - 2)}.
     * - Symmetric / non-heterogeneous hosts: {@code -1} (defer to Sodium/Track 1 default).
     */
    public int optimalChunkBuilderThreads() {
        if (!shouldApplyClusterPinning()) {
            return -1;
        }
        if (distinctPClusters && pClusterMasks.length >= 2) {
            int workers = 0;
            for (int i = 1; i < pClusterCounts.length; i++) {
                workers += pClusterCounts[i];
            }
            return Math.max(2, workers);
        }
        if (pCores <= 1) {
            return 1;
        }
        return Math.max(2, pCores - 2);
    }

    /**
     * E-cluster mask for I/O, compression, Netty, and asset threads (e.g. cpu1-4 = 0x001E on J616C).
     */
    public long ioWorkerMask() {
        return (eClusterMask != 0L) ? eClusterMask : chunkBuilderMask();
    }

    /**
     * Background / C2ME-style worker mask: E-cluster (plus P1 overflow when distinct P-clusters exist),
     * strictly excluding P0 so Render/Server/AsyncCull stay completely isolated.
     */
    public long backgroundWorkerMask() {
        if (eClusterMask != 0L) {
            if (distinctPClusters) {
                return eClusterMask | chunkBuilderMask();
            }
            return eClusterMask;
        }
        return chunkBuilderMask();
    }

    public String summary() {
        StringBuilder sb = new StringBuilder();
        sb.append("ClusterTopology[total=").append(totalCores)
                .append(", ").append(pCores).append("P+").append(eCores).append("E");
        for (int i = 0; i < pClusterMasks.length; i++) {
            sb.append(", P").append(i).append("=0x").append(Long.toHexString(pClusterMasks[i]))
                    .append('(').append(pClusterCounts[i]).append(')');
        }
        sb.append(", E=0x").append(Long.toHexString(eClusterMask))
                .append('(').append(eClusterCount).append(')')
                .append(", renderCpu=").append(renderCoreId)
                .append(", distinctP=").append(distinctPClusters)
                .append(", hetero=").append(heterogeneous)
                .append(", apple=").append(appleSilicon)
                .append(']');
        return sb.toString();
    }

    /**
     * Pure-Java Linux sysfs multi-cluster topology parser (1:1 mirror of {@code hw_topology.c}),
     * used as a fallback when the native JNI library is unavailable and for direct unit testing.
     */
    public static ClusterTopology detectFromPathsJava(Path dtRoot, Path cpuRoot, Path cpuinfoPath) {
        var base = AppleHwDetector.detectFromPaths(dtRoot, cpuRoot, cpuinfoPath, false, false);
        long pMask = base.pCoreMask();
        long eMask = base.eCoreMask();
        boolean hetero = base.pCores() > 0 && base.eCores() > 0;
        boolean apple = base.appleSilicon();

        if (pMask == 0L) {
            return new ClusterTopology(
                    base.abiVersion(), base.totalCores(), base.pCores(), base.eCores(),
                    new long[0], eMask, base.eCores(), pMask | eMask, -1, hetero, apple, false
            );
        }

        long[] discovered = new long[MAX_P_CLUSTERS];
        int clusterCount = 0;
        long remainingP = pMask;
        boolean overflowed = false;

        for (int cpu = 0; cpu < 64 && remainingP != 0L; cpu++) {
            long bit = 1L << cpu;
            if ((remainingP & bit) == 0L) {
                continue;
            }
            long rawCluster = readCpuClusterMaskJava(cpuRoot, cpu);
            long pCluster = ((rawCluster & pMask) | bit) & remainingP;
            if (pCluster == 0L) {
                pCluster = bit;
            }
            if (clusterCount < MAX_P_CLUSTERS) {
                discovered[clusterCount++] = pCluster;
                remainingP &= ~pCluster;
            } else {
                overflowed = true;
                break;
            }
        }

        boolean collapseSymmetric = false;
        if (!hetero && !apple) {
            if (overflowed || clusterCount == 0) {
                collapseSymmetric = true;
            } else if (clusterCount >= 2) {
                int maxGroup = 0;
                for (int i = 0; i < clusterCount; i++) {
                    maxGroup = Math.max(maxGroup, Long.bitCount(discovered[i]));
                }
                if (maxGroup <= 2 || clusterCount > 4) {
                    collapseSymmetric = true;
                }
            }
        } else if (overflowed) {
            discovered[MAX_P_CLUSTERS - 1] |= remainingP;
        }

        long[] finalMasks;
        boolean distinctP;
        if (collapseSymmetric || clusterCount == 0) {
            finalMasks = new long[]{pMask};
            distinctP = false;
        } else {
            finalMasks = Arrays.copyOf(discovered, clusterCount);
            sortMasksByLowestBit(finalMasks);
            distinctP = clusterCount >= 2;
        }

        int renderCpu = -1;
        if (finalMasks.length > 0 && finalMasks[0] != 0L) {
            long p0NoCpu0 = finalMasks[0] & ~1L;
            renderCpu = Long.numberOfTrailingZeros(p0NoCpu0 != 0L ? p0NoCpu0 : finalMasks[0]);
        }

        return new ClusterTopology(
                base.abiVersion(),
                base.totalCores(),
                base.pCores(),
                base.eCores(),
                finalMasks,
                eMask,
                base.eCores(),
                pMask | eMask,
                renderCpu,
                hetero,
                apple,
                distinctP
        );
    }

    private static long readCpuClusterMaskJava(Path cpuRoot, int cpuId) {
        if (cpuRoot == null || cpuId < 0 || cpuId >= 64) {
            return 0L;
        }
        String[] relPaths = {
                "cpu" + cpuId + "/cache/index2/shared_cpu_list",
                "cpu" + cpuId + "/topology/cluster_cpus_list",
                "cpu" + cpuId + "/cpufreq/related_cpus"
        };
        for (String rel : relPaths) {
            Path p = cpuRoot.resolve(rel);
            if (!Files.isRegularFile(p)) {
                continue;
            }
            try {
                String text = Files.readString(p, StandardCharsets.UTF_8);
                int[] cpus = AppleHwDetector.parseCpuList(text);
                if (cpus.length > 0) {
                    long mask = 0L;
                    for (int c : cpus) {
                        if (c >= 0 && c < 64) {
                            mask |= (1L << c);
                        }
                    }
                    if (mask != 0L) {
                        return mask;
                    }
                }
            } catch (IOException ignored) {
                // try next sysfs path
            }
        }
        return 0L;
    }

    private static void sortMasksByLowestBit(long[] masks) {
        for (int i = 1; i < masks.length; i++) {
            long key = masks[i];
            int keyLow = Long.numberOfTrailingZeros(key);
            int j = i;
            while (j > 0 && Long.numberOfTrailingZeros(masks[j - 1]) > keyLow) {
                masks[j] = masks[j - 1];
                j--;
            }
            masks[j] = key;
        }
    }
}
