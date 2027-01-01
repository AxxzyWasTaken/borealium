package org.aurora.borealium.chunkload;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import oshi.hardware.CentralProcessor.LogicalProcessor;
import oshi.hardware.CentralProcessor.PhysicalProcessor;
import oshi.hardware.CentralProcessor.ProcessorCache;
import oshi.util.platform.linux.SysPath;
import oshi.util.tuples.Quartet;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * Repairs OSHI's Linux CPU topology detection on multi-cluster SoCs (such as Apple Silicon
 * M1/M2/M3/M4 on Linux) where {@code /sys/devices/system/cpu/cpuN/topology/core_id} resets
 * per {@code cluster_id} while sharing {@code physical_package_id=0}.
 *
 * <p>Upstream OSHI ({@code oshi.hardware.platform.linux.LinuxCentralProcessor}) keys physical
 * cores solely by {@code (physical_package_id << 16) + core_id}. On an Apple M4 Max J616C
 * (14 physical cores across 3 clusters: cluster 0 core 0..3, cluster 1 core 0..4, cluster 2
 * core 0..4, zero SMT), that collapses all 14 physical cores into 5 keys ({@code 0..4}),
 * causing OSHI and downstream mods such as C2ME to severely under-allocate thread pools.</p>
 *
 * <p>This resolver disambiguates physical cores using the full Linux sysfs topology tuple
 * {@code (physical_package_id, die_id, cluster_id, core_id, min_thread_sibling)} while
 * preserving exact SMT sibling collapsing on x86_64 and single-cluster ARM64 systems.</p>
 */
public final class LinuxCpuTopologyFix {
    private static final Logger LOGGER = LoggerFactory.getLogger("Borealium/OshiTopology");
    private static final int INVALID_TOPOLOGY_ID = -1;
    private static final int KERNEL_UNSET_TOPOLOGY_ID = 65535; // (u16)-1 on Linux sysfs
    private static final AtomicBoolean LOGGED_REPAIR = new AtomicBoolean(false);

    private LinuxCpuTopologyFix() {}

    /**
     * Entry point called from {@code LinuxCentralProcessorMixin} on the return of
     * {@code LinuxCentralProcessor#initProcessorCounts()}.
     */
    public static Quartet<List<LogicalProcessor>, List<PhysicalProcessor>, List<ProcessorCache>, List<String>>
    repairSystemTopology(
            Quartet<List<LogicalProcessor>, List<PhysicalProcessor>, List<ProcessorCache>, List<String>> original
    ) {
        if (original == null) {
            return null;
        }
        try {
            Path sysCpuRoot = Path.of(SysPath.CPU);
            return repairTopology(sysCpuRoot, original);
        } catch (Throwable t) {
            LOGGER.debug("Skipping Linux CPU topology repair due to unexpected error", t);
            return original;
        }
    }

    /**
     * Inspects {@code sysCpuRoot} (normally {@code /sys/devices/system/cpu}) and, if upstream
     * OSHI collapsed distinct multi-cluster physical cores into overlapping {@code core_id}s,
     * returns a repaired {@link Quartet} with accurate {@link LogicalProcessor} and
     * {@link PhysicalProcessor} lists while preserving caches, feature flags, NUMA nodes,
     * processor groups, core capacities, and modalias strings.
     *
     * <p>When no core-ID collision exists (standard x86_64 SMT/non-SMT or single-cluster ARM64),
     * returns {@code original} untouched.</p>
     */
    public static Quartet<List<LogicalProcessor>, List<PhysicalProcessor>, List<ProcessorCache>, List<String>>
    repairTopology(
            Path sysCpuRoot,
            Quartet<List<LogicalProcessor>, List<PhysicalProcessor>, List<ProcessorCache>, List<String>> original
    ) {
        if (original == null || sysCpuRoot == null || !Files.isDirectory(sysCpuRoot)) {
            return original;
        }

        ResolvedTopology resolved = readTopologyFromSysfs(sysCpuRoot, original.getA(), original.getB());
        if (resolved == null || resolved.logicalProcessors().isEmpty() || resolved.physicalProcessors().isEmpty()) {
            return original;
        }

        List<LogicalProcessor> origLogical = original.getA();
        List<PhysicalProcessor> origPhysical = original.getB();
        int origPhysCount = (origPhysical != null) ? origPhysical.size() : 0;
        int origLogCount = (origLogical != null) ? origLogical.size() : 0;

        // Only replace when we actually fixed a multi-cluster/sibling core collapse (or count mismatch).
        if (!resolved.hadCoreIdCollision()
                && resolved.physicalProcessors().size() == origPhysCount
                && resolved.logicalProcessors().size() == origLogCount) {
            return original;
        }

        if (LOGGED_REPAIR.compareAndSet(false, true)) {
            LOGGER.info(
                    "Repaired Linux CPU topology: {} -> {} physical cores, {} logical CPUs across {} package(s)",
                    origPhysCount,
                    resolved.physicalProcessors().size(),
                    resolved.logicalProcessors().size(),
                    resolved.packageCount()
            );
        }

        return new Quartet<>(
                resolved.logicalProcessors(),
                resolved.physicalProcessors(),
                original.getC(),
                original.getD()
        );
    }

    /**
     * Reads and resolves the full Linux sysfs CPU topology under {@code sysCpuRoot}.
     * Exposed package-private/public for direct unit testing on synthetic sysfs trees.
     */
    public static ResolvedTopology readTopologyFromSysfs(Path sysCpuRoot) {
        return readTopologyFromSysfs(sysCpuRoot, null, null);
    }

    static ResolvedTopology readTopologyFromSysfs(
            Path sysCpuRoot,
            List<LogicalProcessor> origLogical,
            List<PhysicalProcessor> origPhysical
    ) {
        if (sysCpuRoot == null || !Files.isDirectory(sysCpuRoot)) {
            return null;
        }

        List<CpuSysfsEntry> entries = scanCpuEntries(sysCpuRoot);
        if (entries.isEmpty()) {
            return null;
        }
        entries.sort(Comparator.comparingInt(CpuSysfsEntry::processorNumber));

        Map<Integer, LogicalProcessor> origLogByCpu = new HashMap<>();
        if (origLogical != null) {
            for (LogicalProcessor lp : origLogical) {
                origLogByCpu.put(lp.getProcessorNumber(), lp);
            }
        }
        Map<Long, PhysicalProcessor> origPhysByPkgCore = new HashMap<>();
        if (origPhysical != null) {
            for (PhysicalProcessor pp : origPhysical) {
                origPhysByPkgCore.put(packPkgCore(pp.getPhysicalPackageNumber(), pp.getPhysicalProcessorNumber()), pp);
            }
        }

        // Collect unique physical core keys grouped per physical package.
        Map<Integer, LinkedHashMap<PhysicalCoreKey, List<CpuSysfsEntry>>> byPackage = new LinkedHashMap<>();
        for (CpuSysfsEntry entry : entries) {
            PhysicalCoreKey key = new PhysicalCoreKey(
                    entry.packageId(),
                    entry.dieId(),
                    entry.clusterId(),
                    entry.coreId(),
                    entry.minSiblingCpu()
            );
            byPackage
                    .computeIfAbsent(entry.packageId(), k -> new LinkedHashMap<>())
                    .computeIfAbsent(key, k -> new ArrayList<>(2))
                    .add(entry);
        }

        // Determine per-package physical processor numbering.
        // Preserve raw core_id when there is no collision within the package (100% identical to upstream OSHI
        // on x86_64 and single-cluster ARM64). When collisions exist (multi-cluster SoCs), assign deterministic
        // sequential 0..K-1 physical core IDs sorted by (dieId, clusterId, coreId, minSiblingCpu).
        Map<PhysicalCoreKey, Integer> assignedCoreNumbers = new HashMap<>();
        boolean anyCollision = false;
        List<PhysicalProcessor> physicalProcessors = new ArrayList<>();

        List<Integer> sortedPackages = new ArrayList<>(byPackage.keySet());
        sortedPackages.sort(Integer::compareTo);

        for (int pkgId : sortedPackages) {
            LinkedHashMap<PhysicalCoreKey, List<CpuSysfsEntry>> coresInPkg = byPackage.get(pkgId);
            Set<Integer> seenRawCoreIds = new HashSet<>();
            boolean pkgHasCollision = false;
            for (PhysicalCoreKey key : coresInPkg.keySet()) {
                if (!seenRawCoreIds.add(key.coreId())) {
                    pkgHasCollision = true;
                }
            }
            if (pkgHasCollision) {
                anyCollision = true;
            }

            List<PhysicalCoreKey> sortedKeys = new ArrayList<>(coresInPkg.keySet());
            sortedKeys.sort(PhysicalCoreKey.CANONICAL_ORDER);

            int nextSeqId = 0;
            for (PhysicalCoreKey key : sortedKeys) {
                int assignedId = pkgHasCollision ? nextSeqId++ : key.coreId();
                assignedCoreNumbers.put(key, assignedId);

                List<CpuSysfsEntry> siblings = coresInPkg.get(key);
                int maxCapacity = 0;
                String modAlias = "";
                for (CpuSysfsEntry sib : siblings) {
                    if (sib.capacity() > maxCapacity) {
                        maxCapacity = sib.capacity();
                    }
                    if (modAlias.isEmpty() && !sib.modAlias().isEmpty()) {
                        modAlias = sib.modAlias();
                    }
                }
                if (modAlias.isEmpty()) {
                    PhysicalProcessor fallback = origPhysByPkgCore.get(packPkgCore(pkgId, key.coreId()));
                    if (fallback != null && fallback.getIdString() != null) {
                        modAlias = fallback.getIdString();
                    }
                }
                physicalProcessors.add(new PhysicalProcessor(pkgId, assignedId, maxCapacity, modAlias));
            }
        }

        List<LogicalProcessor> logicalProcessors = new ArrayList<>(entries.size());
        for (CpuSysfsEntry entry : entries) {
            PhysicalCoreKey key = new PhysicalCoreKey(
                    entry.packageId(),
                    entry.dieId(),
                    entry.clusterId(),
                    entry.coreId(),
                    entry.minSiblingCpu()
            );
            int assignedCoreId = assignedCoreNumbers.get(key);
            LogicalProcessor origLp = origLogByCpu.get(entry.processorNumber());
            int numaNode = entry.numaNode() >= 0
                    ? entry.numaNode()
                    : (origLp != null ? origLp.getNumaNode() : 0);
            int processorGroup = (origLp != null) ? origLp.getProcessorGroup() : 0;
            logicalProcessors.add(new LogicalProcessor(
                    entry.processorNumber(),
                    assignedCoreId,
                    entry.packageId(),
                    numaNode,
                    processorGroup
            ));
        }

        return new ResolvedTopology(
                logicalProcessors,
                physicalProcessors,
                sortedPackages.size(),
                anyCollision
        );
    }

    private static List<CpuSysfsEntry> scanCpuEntries(Path sysCpuRoot) {
        List<CpuSysfsEntry> entries = new ArrayList<>();
        try (Stream<Path> stream = Files.list(sysCpuRoot)) {
            stream.forEach(cpuDir -> {
                Path fileNamePath = cpuDir.getFileName();
                if (fileNamePath == null) {
                    return;
                }
                int cpuNum = parseCpuDirIndex(fileNamePath.toString());
                if (cpuNum < 0 || !Files.isDirectory(cpuDir)) {
                    return;
                }
                // Skip offline CPUs (sysfs online == "0" or missing topology dir).
                Path onlineFile = cpuDir.resolve("online");
                if (Files.isRegularFile(onlineFile)) {
                    String online = readTrimmed(onlineFile);
                    if ("0".equals(online)) {
                        return;
                    }
                }
                Path topoDir = cpuDir.resolve("topology");
                if (!Files.isDirectory(topoDir)) {
                    return;
                }

                int pkgId = Math.max(0, readIntOrDefault(topoDir.resolve("physical_package_id"), 0));
                int dieId = readValidTopologyId(topoDir.resolve("die_id"));
                int clusterId = readValidTopologyId(topoDir.resolve("cluster_id"));
                int coreId = Math.max(0, readIntOrDefault(topoDir.resolve("core_id"), 0));
                int minSibling = parseMinSiblingCpuId(topoDir.resolve("thread_siblings_list"), cpuNum);
                int capacity = Math.max(0, readIntOrDefault(cpuDir.resolve("cpu_capacity"), 0));
                String modAlias = readModAlias(cpuDir.resolve("uevent"));
                int numaNode = readNumaNode(cpuDir);

                entries.add(new CpuSysfsEntry(
                        cpuNum, pkgId, dieId, clusterId, coreId, minSibling, capacity, modAlias, numaNode
                ));
            });
        } catch (IOException ignored) {
            return List.of();
        }
        return entries;
    }

    static int parseCpuDirIndex(String name) {
        if (name == null || name.length() <= 3 || !name.startsWith("cpu")) {
            return -1;
        }
        int val = 0;
        for (int i = 3; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            val = val * 10 + (c - '0');
            if (val > 1_000_000) {
                return -1;
            }
        }
        return val;
    }

    /**
     * Parses a Linux kernel cpulist string (e.g., {@code "0"}, {@code "0,12"}, {@code "0-1"},
     * {@code "0-1,8-9"}, or strided {@code "0-6:2"}) and returns the minimum CPU index if and
     * only if the list is valid and contains {@code selfCpu}. Otherwise returns {@code -1}.
     */
    static int parseMinSiblingCpuId(String cpuList, int selfCpu) {
        if (cpuList == null || cpuList.isEmpty()) {
            return INVALID_TOPOLOGY_ID;
        }
        int minCpu = Integer.MAX_VALUE;
        boolean containsSelf = false;
        String[] parts = cpuList.split(",");
        for (String rawPart : parts) {
            String part = rawPart.trim();
            if (part.isEmpty()) {
                continue;
            }
            int stride = 1;
            int colonIdx = part.indexOf(':');
            if (colonIdx >= 0) {
                stride = parseNonNegativeInt(part.substring(colonIdx + 1).trim());
                if (stride <= 0) {
                    return INVALID_TOPOLOGY_ID;
                }
                part = part.substring(0, colonIdx).trim();
            }
            int dashIdx = part.indexOf('-');
            if (dashIdx >= 0) {
                int start = parseNonNegativeInt(part.substring(0, dashIdx).trim());
                int end = parseNonNegativeInt(part.substring(dashIdx + 1).trim());
                if (start < 0 || end < start) {
                    return INVALID_TOPOLOGY_ID;
                }
                if (start < minCpu) {
                    minCpu = start;
                }
                if (selfCpu >= start && selfCpu <= end && ((selfCpu - start) % stride == 0)) {
                    containsSelf = true;
                }
            } else {
                int cpu = parseNonNegativeInt(part);
                if (cpu < 0) {
                    return INVALID_TOPOLOGY_ID;
                }
                if (cpu < minCpu) {
                    minCpu = cpu;
                }
                if (cpu == selfCpu) {
                    containsSelf = true;
                }
            }
        }
        return (containsSelf && minCpu != Integer.MAX_VALUE) ? minCpu : INVALID_TOPOLOGY_ID;
    }

    private static int parseMinSiblingCpuId(Path path, int selfCpu) {
        String text = readTrimmed(path);
        return (text == null) ? INVALID_TOPOLOGY_ID : parseMinSiblingCpuId(text, selfCpu);
    }

    private static int readValidTopologyId(Path path) {
        int val = readIntOrDefault(path, INVALID_TOPOLOGY_ID);
        if (val < 0 || val >= KERNEL_UNSET_TOPOLOGY_ID) {
            return INVALID_TOPOLOGY_ID;
        }
        return val;
    }

    private static int readIntOrDefault(Path path, int defaultValue) {
        String text = readTrimmed(path);
        if (text == null || text.isEmpty()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException ignored) {
            return defaultValue;
        }
    }

    private static int parseNonNegativeInt(String text) {
        if (text == null || text.isEmpty()) {
            return -1;
        }
        try {
            int v = Integer.parseInt(text);
            return v >= 0 ? v : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static String readModAlias(Path ueventPath) {
        if (!Files.isRegularFile(ueventPath)) {
            return "";
        }
        try {
            List<String> lines = Files.readAllLines(ueventPath, StandardCharsets.UTF_8);
            for (String line : lines) {
                if (line.startsWith("MODALIAS=")) {
                    return line.substring("MODALIAS=".length()).trim();
                }
            }
        } catch (IOException ignored) {
            // Best-effort metadata
        }
        return "";
    }

    private static int readNumaNode(Path cpuDir) {
        try (Stream<Path> stream = Files.list(cpuDir)) {
            int found = -1;
            for (Path p : (Iterable<Path>) stream::iterator) {
                Path fn = p.getFileName();
                if (fn == null) {
                    continue;
                }
                String name = fn.toString();
                if (name.length() > 4 && name.startsWith("node")) {
                    int idx = parseNonNegativeInt(name.substring(4));
                    if (idx >= 0) {
                        found = idx;
                        break;
                    }
                }
            }
            return found;
        } catch (IOException ignored) {
            return -1;
        }
    }

    private static String readTrimmed(Path path) {
        if (!Files.isRegularFile(path)) {
            return null;
        }
        try {
            return Files.readString(path, StandardCharsets.UTF_8).trim();
        } catch (IOException ignored) {
            return null;
        }
    }

    private static long packPkgCore(int pkgId, int coreId) {
        return (((long) pkgId) << 32) | (coreId & 0xFFFFFFFFL);
    }

    private record CpuSysfsEntry(
            int processorNumber,
            int packageId,
            int dieId,
            int clusterId,
            int coreId,
            int minSiblingCpu,
            int capacity,
            String modAlias,
            int numaNode
    ) {}

    private record PhysicalCoreKey(
            int packageId,
            int dieId,
            int clusterId,
            int coreId,
            int minSiblingCpu
    ) {
        static final Comparator<PhysicalCoreKey> CANONICAL_ORDER = Comparator
                .comparingInt(PhysicalCoreKey::packageId)
                .thenComparingInt(PhysicalCoreKey::dieId)
                .thenComparingInt(PhysicalCoreKey::clusterId)
                .thenComparingInt(PhysicalCoreKey::coreId)
                .thenComparingInt(PhysicalCoreKey::minSiblingCpu);
    }

    public record ResolvedTopology(
            List<LogicalProcessor> logicalProcessors,
            List<PhysicalProcessor> physicalProcessors,
            int packageCount,
            boolean hadCoreIdCollision
    ) {}
}
