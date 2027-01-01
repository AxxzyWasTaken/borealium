package org.aurora.borealium.chunkload;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import oshi.hardware.CentralProcessor.LogicalProcessor;
import oshi.hardware.CentralProcessor.PhysicalProcessor;
import oshi.hardware.CentralProcessor.ProcessorCache;
import oshi.util.tuples.Quartet;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link LinuxCpuTopologyFix} covering Apple Silicon multi-cluster SoCs,
 * multi-package/multi-die topologies, x86_64 SMT, single-cluster ARM64, offline CPUs,
 * and Linux cpulist parsing edge cases.
 */
final class LinuxCpuTopologyFixTest {

    @Test
    void appleM4MaxJ616cDetects14PhysicalAnd14LogicalCores(@TempDir Path sysCpu) throws IOException {
        // Exact M4 Max J616C Linux sysfs layout (10P + 4E, 0 SMT):
        //   cpu0:     pkg=0 cluster=1 core=0 siblings=0 (P0)
        //   cpu1..4:  pkg=0 cluster=0 core=0..3 siblings=1..4 (4 E-cores)
        //   cpu5..8:  pkg=0 cluster=1 core=1..4 siblings=5..8 (4 more P0 cores)
        //   cpu9..13: pkg=0 cluster=2 core=0..4 siblings=9..13 (5 P1 cores)
        writeCpu(sysCpu, 0, 0, null, 1, 0, "0", 1024, "cpu:type:aarch64:feature:pcore", null, 0);
        for (int i = 0; i < 4; i++) {
            int cpu = 1 + i;
            writeCpu(sysCpu, cpu, 0, null, 0, i, Integer.toString(cpu), 350, "cpu:type:aarch64:feature:ecore", "1", 0);
        }
        for (int i = 0; i < 4; i++) {
            int cpu = 5 + i;
            writeCpu(sysCpu, cpu, 0, null, 1, 1 + i, Integer.toString(cpu), 1024, "cpu:type:aarch64:feature:pcore", "1", 0);
        }
        for (int i = 0; i < 5; i++) {
            int cpu = 9 + i;
            writeCpu(sysCpu, cpu, 0, null, 2, i, Integer.toString(cpu), 1024, "cpu:type:aarch64:feature:pcore", "1", 0);
        }

        LinuxCpuTopologyFix.ResolvedTopology topo = LinuxCpuTopologyFix.readTopologyFromSysfs(sysCpu);
        assertNotNull(topo);
        assertTrue(topo.hadCoreIdCollision(), "M4 Max resets core_id across clusters");
        assertEquals(1, topo.packageCount());
        assertEquals(14, topo.logicalProcessors().size());
        assertEquals(14, topo.physicalProcessors().size());

        // Every logical CPU maps to a distinct physical core ID in 0..13.
        Set<Integer> physIds = new HashSet<>();
        for (LogicalProcessor lp : topo.logicalProcessors()) {
            assertEquals(0, lp.getPhysicalPackageNumber());
            assertTrue(physIds.add(lp.getPhysicalProcessorNumber()),
                    "Duplicate physical core ID for logical CPU " + lp.getProcessorNumber());
        }
        assertEquals(14, physIds.size());

        // Verify capacities preserved: 4 E-cores (350) + 10 P-cores (1024).
        long eCores = topo.physicalProcessors().stream().filter(p -> p.getEfficiency() == 350).count();
        long pCores = topo.physicalProcessors().stream().filter(p -> p.getEfficiency() == 1024).count();
        assertEquals(4, eCores);
        assertEquals(10, pCores);

        // Verify repairTopology replaces upstream OSHI's broken 5-physical / 14-logical Quartet
        // while preserving caches and feature flags verbatim.
        List<LogicalProcessor> brokenLogical = new ArrayList<>();
        for (int cpu = 0; cpu < 14; cpu++) {
            int collapsedCore = (cpu == 0) ? 0 : (cpu <= 4 ? cpu - 1 : (cpu <= 8 ? cpu - 4 : cpu - 9));
            brokenLogical.add(new LogicalProcessor(cpu, collapsedCore, 0, 0, 0));
        }
        List<PhysicalProcessor> brokenPhysical = new ArrayList<>();
        for (int c = 0; c < 5; c++) {
            brokenPhysical.add(new PhysicalProcessor(0, c, 1024, "cpu:type:aarch64"));
        }
        List<ProcessorCache> caches = List.of(new ProcessorCache(1, 8, 64, 131072, ProcessorCache.Type.DATA));
        List<String> flags = List.of("fp", "asimd", "aes", "pmull");
        Quartet<List<LogicalProcessor>, List<PhysicalProcessor>, List<ProcessorCache>, List<String>> orig =
                new Quartet<>(brokenLogical, brokenPhysical, caches, flags);

        Quartet<List<LogicalProcessor>, List<PhysicalProcessor>, List<ProcessorCache>, List<String>> repaired =
                LinuxCpuTopologyFix.repairTopology(sysCpu, orig);
        assertNotSame(orig, repaired);
        assertEquals(14, repaired.getA().size());
        assertEquals(14, repaired.getB().size());
        assertSame(caches, repaired.getC());
        assertSame(flags, repaired.getD());
    }

    @Test
    void appleM4MaxWithoutThreadSiblingsStillResolves14CoresViaClusterId(@TempDir Path sysCpu) throws IOException {
        writeCpu(sysCpu, 0, 0, null, 1, 0, null, 1024, "", null, -1);
        for (int i = 0; i < 4; i++) {
            writeCpu(sysCpu, 1 + i, 0, null, 0, i, null, 350, "", "1", -1);
        }
        for (int i = 0; i < 4; i++) {
            writeCpu(sysCpu, 5 + i, 0, null, 1, 1 + i, null, 1024, "", "1", -1);
        }
        for (int i = 0; i < 5; i++) {
            writeCpu(sysCpu, 9 + i, 0, null, 2, i, null, 1024, "", "1", -1);
        }

        LinuxCpuTopologyFix.ResolvedTopology topo = LinuxCpuTopologyFix.readTopologyFromSysfs(sysCpu);
        assertNotNull(topo);
        assertTrue(topo.hadCoreIdCollision());
        assertEquals(14, topo.physicalProcessors().size());
        assertEquals(14, topo.logicalProcessors().size());
    }

    @Test
    void multiPackageAndMultiDieAppleSiliconM2UltraAndM1Max(@TempDir Path sysCpu) throws IOException {
        // Case 1: M2 Ultra modeled as 2 physical packages, each with 3 clusters (4E + 4P + 4P = 12/pkg -> 24 total)
        Path twoPkg = sysCpu.resolve("m2-ultra-2pkg");
        Files.createDirectories(twoPkg);
        int cpu = 0;
        for (int pkg = 0; pkg < 2; pkg++) {
            for (int cluster = 0; cluster < 3; cluster++) {
                int cap = (cluster == 0) ? 350 : 1024;
                for (int core = 0; core < 4; core++) {
                    writeCpu(twoPkg, cpu, pkg, null, cluster, core, Integer.toString(cpu), cap, "", "1", pkg);
                    cpu++;
                }
            }
        }
        LinuxCpuTopologyFix.ResolvedTopology twoPkgTopo = LinuxCpuTopologyFix.readTopologyFromSysfs(twoPkg);
        assertNotNull(twoPkgTopo);
        assertTrue(twoPkgTopo.hadCoreIdCollision());
        assertEquals(2, twoPkgTopo.packageCount());
        assertEquals(24, twoPkgTopo.physicalProcessors().size());
        assertEquals(24, twoPkgTopo.logicalProcessors().size());
        long pkg0Cores = twoPkgTopo.physicalProcessors().stream().filter(p -> p.getPhysicalPackageNumber() == 0).count();
        long pkg1Cores = twoPkgTopo.physicalProcessors().stream().filter(p -> p.getPhysicalPackageNumber() == 1).count();
        assertEquals(12, pkg0Cores);
        assertEquals(12, pkg1Cores);

        // Case 2: M2 Ultra modeled as 1 physical package with 2 dies, each resetting cluster_id=0..2 and core_id=0..3
        Path twoDie = sysCpu.resolve("m2-ultra-2die");
        Files.createDirectories(twoDie);
        cpu = 0;
        for (int die = 0; die < 2; die++) {
            for (int cluster = 0; cluster < 3; cluster++) {
                int cap = (cluster == 0) ? 350 : 1024;
                for (int core = 0; core < 4; core++) {
                    writeCpu(twoDie, cpu, 0, die, cluster, core, Integer.toString(cpu), cap, "", "1", 0);
                    cpu++;
                }
            }
        }
        LinuxCpuTopologyFix.ResolvedTopology twoDieTopo = LinuxCpuTopologyFix.readTopologyFromSysfs(twoDie);
        assertNotNull(twoDieTopo);
        assertTrue(twoDieTopo.hadCoreIdCollision());
        assertEquals(1, twoDieTopo.packageCount());
        assertEquals(24, twoDieTopo.physicalProcessors().size());
        assertEquals(24, twoDieTopo.logicalProcessors().size());

        // Case 3: M1 Max (10-core: 2E cluster 0 + 4P cluster 1 + 4P cluster 2)
        Path m1Max = sysCpu.resolve("m1-max");
        Files.createDirectories(m1Max);
        writeCpu(m1Max, 0, 0, null, 0, 0, "0", 350, "", null, 0);
        writeCpu(m1Max, 1, 0, null, 0, 1, "1", 350, "", "1", 0);
        for (int i = 0; i < 4; i++) {
            writeCpu(m1Max, 2 + i, 0, null, 1, i, Integer.toString(2 + i), 1024, "", "1", 0);
        }
        for (int i = 0; i < 4; i++) {
            writeCpu(m1Max, 6 + i, 0, null, 2, i, Integer.toString(6 + i), 1024, "", "1", 0);
        }
        LinuxCpuTopologyFix.ResolvedTopology m1Topo = LinuxCpuTopologyFix.readTopologyFromSysfs(m1Max);
        assertNotNull(m1Topo);
        assertTrue(m1Topo.hadCoreIdCollision());
        assertEquals(10, m1Topo.physicalProcessors().size());
        assertEquals(10, m1Topo.logicalProcessors().size());
    }

    @Test
    void x86SmtNeverOvercountsThreadsAndLeavesOriginalQuartetUntouched(@TempDir Path root) throws IOException {
        // Test all three x86_64 Linux sysfs variants for cluster_id: 65535 ((u16)-1), -1, and absent.
        Integer[] clusterVariants = new Integer[]{65535, -1, null};
        for (int v = 0; v < clusterVariants.length; v++) {
            Path sysCpu = root.resolve("x86-variant-" + v);
            Files.createDirectories(sysCpu);
            Integer clusterVal = clusterVariants[v];

            List<LogicalProcessor> origLogical = new ArrayList<>();
            List<PhysicalProcessor> origPhysical = new ArrayList<>();

            // 12 physical cores, 24 logical threads (siblings "c,c+12") like Ryzen 9 9900X
            for (int c = 0; c < 12; c++) {
                String sibs = c + "," + (c + 12);
                writeCpu(sysCpu, c, 0, 0, clusterVal, c, sibs, 0, "", c == 0 ? null : "1", 0);
                writeCpu(sysCpu, c + 12, 0, 0, clusterVal, c, sibs, 0, "", "1", 0);
                origPhysical.add(new PhysicalProcessor(0, c, 0, ""));
            }
            for (int cpu = 0; cpu < 24; cpu++) {
                origLogical.add(new LogicalProcessor(cpu, cpu % 12, 0, 0, 0));
            }

            LinuxCpuTopologyFix.ResolvedTopology topo = LinuxCpuTopologyFix.readTopologyFromSysfs(sysCpu);
            assertNotNull(topo);
            assertFalse(topo.hadCoreIdCollision(), "x86_64 SMT must NOT report core_id collision");
            assertEquals(1, topo.packageCount());
            assertEquals(12, topo.physicalProcessors().size(), "Must NOT overcount 24 SMT threads as 24 physical cores");
            assertEquals(24, topo.logicalProcessors().size());

            // Verify every pair (c, c+12) maps to the exact same physical core ID.
            Map<Integer, Integer> cpuToCore = new HashMap<>();
            for (LogicalProcessor lp : topo.logicalProcessors()) {
                cpuToCore.put(lp.getProcessorNumber(), lp.getPhysicalProcessorNumber());
            }
            for (int c = 0; c < 12; c++) {
                assertEquals(c, cpuToCore.get(c));
                assertEquals(c, cpuToCore.get(c + 12));
            }

            // repairTopology must return the exact original Quartet reference untouched.
            Quartet<List<LogicalProcessor>, List<PhysicalProcessor>, List<ProcessorCache>, List<String>> orig =
                    new Quartet<>(origLogical, origPhysical, List.of(), List.of("avx2", "avx512f"));
            Quartet<List<LogicalProcessor>, List<PhysicalProcessor>, List<ProcessorCache>, List<String>> result =
                    LinuxCpuTopologyFix.repairTopology(sysCpu, orig);
            assertSame(orig, result);
        }
    }

    @Test
    void singleClusterArm64WithoutClusterIdPreservesExactCounts(@TempDir Path sysCpu) throws IOException {
        List<LogicalProcessor> origLogical = new ArrayList<>();
        List<PhysicalProcessor> origPhysical = new ArrayList<>();
        for (int c = 0; c < 8; c++) {
            writeCpu(sysCpu, c, 0, null, null, c, Integer.toString(c), 1024, "", c == 0 ? null : "1", 0);
            origLogical.add(new LogicalProcessor(c, c, 0, 0, 0));
            origPhysical.add(new PhysicalProcessor(0, c, 1024, ""));
        }

        LinuxCpuTopologyFix.ResolvedTopology topo = LinuxCpuTopologyFix.readTopologyFromSysfs(sysCpu);
        assertNotNull(topo);
        assertFalse(topo.hadCoreIdCollision());
        assertEquals(1, topo.packageCount());
        assertEquals(8, topo.physicalProcessors().size());
        assertEquals(8, topo.logicalProcessors().size());

        Quartet<List<LogicalProcessor>, List<PhysicalProcessor>, List<ProcessorCache>, List<String>> orig =
                new Quartet<>(origLogical, origPhysical, List.of(), List.of());
        assertSame(orig, LinuxCpuTopologyFix.repairTopology(sysCpu, orig));
    }

    @Test
    void olderArm64KernelWithoutClusterIdStillDisambiguatesViaThreadSiblings(@TempDir Path sysCpu) throws IOException {
        // Older kernel without cluster_id file where two 4-core clusters both report core_id=0..3,
        // but thread_siblings_list correctly shows each CPU is its own sole sibling ("0".."7").
        for (int cpu = 0; cpu < 8; cpu++) {
            writeCpu(sysCpu, cpu, 0, null, null, cpu % 4, Integer.toString(cpu), 1024, "", "1", 0);
        }

        LinuxCpuTopologyFix.ResolvedTopology topo = LinuxCpuTopologyFix.readTopologyFromSysfs(sysCpu);
        assertNotNull(topo);
        assertTrue(topo.hadCoreIdCollision());
        assertEquals(8, topo.physicalProcessors().size());
        assertEquals(8, topo.logicalProcessors().size());
    }

    @Test
    void offlineCpusAreExcludedFromPhysicalAndLogicalCounts(@TempDir Path sysCpu) throws IOException {
        writeCpu(sysCpu, 0, 0, null, 0, 0, "0", 1024, "", null, 0);
        writeCpu(sysCpu, 1, 0, null, 0, 1, "1", 1024, "", "1", 0);
        writeCpu(sysCpu, 2, 0, null, 1, 0, "2", 1024, "", "0", 0); // offline
        writeCpu(sysCpu, 3, 0, null, 1, 1, "3", 1024, "", "1", 0);

        LinuxCpuTopologyFix.ResolvedTopology topo = LinuxCpuTopologyFix.readTopologyFromSysfs(sysCpu);
        assertNotNull(topo);
        assertEquals(3, topo.logicalProcessors().size());
        assertEquals(3, topo.physicalProcessors().size());
        assertTrue(topo.logicalProcessors().stream().noneMatch(lp -> lp.getProcessorNumber() == 2));
    }

    @Test
    void cpulistParserHandlesSingletonsPairsRangesStridesAndInvalidInputs() {
        assertEquals(0, LinuxCpuTopologyFix.parseMinSiblingCpuId("0", 0));
        assertEquals(0, LinuxCpuTopologyFix.parseMinSiblingCpuId("0,12", 0));
        assertEquals(0, LinuxCpuTopologyFix.parseMinSiblingCpuId("0,12", 12));
        assertEquals(4, LinuxCpuTopologyFix.parseMinSiblingCpuId("4-5", 5));
        assertEquals(0, LinuxCpuTopologyFix.parseMinSiblingCpuId("0-1,8-9", 9));
        assertEquals(0, LinuxCpuTopologyFix.parseMinSiblingCpuId("0-6:2", 4));
        // Self not in stride (odd number in 0-6:2) -> invalid (-1)
        assertEquals(-1, LinuxCpuTopologyFix.parseMinSiblingCpuId("0-6:2", 3));
        // Self missing from list -> invalid (-1)
        assertEquals(-1, LinuxCpuTopologyFix.parseMinSiblingCpuId("0,12", 5));
        // Malformed inputs -> invalid (-1)
        assertEquals(-1, LinuxCpuTopologyFix.parseMinSiblingCpuId("", 0));
        assertEquals(-1, LinuxCpuTopologyFix.parseMinSiblingCpuId(null, 0));
        assertEquals(-1, LinuxCpuTopologyFix.parseMinSiblingCpuId("5-2", 3));
        assertEquals(-1, LinuxCpuTopologyFix.parseMinSiblingCpuId("0-4:0", 2));
        assertEquals(-1, LinuxCpuTopologyFix.parseMinSiblingCpuId("abc", 0));

        // Directory index parser
        assertEquals(0, LinuxCpuTopologyFix.parseCpuDirIndex("cpu0"));
        assertEquals(13, LinuxCpuTopologyFix.parseCpuDirIndex("cpu13"));
        assertEquals(-1, LinuxCpuTopologyFix.parseCpuDirIndex("cpuidle"));
        assertEquals(-1, LinuxCpuTopologyFix.parseCpuDirIndex("cpufreq"));
        assertEquals(-1, LinuxCpuTopologyFix.parseCpuDirIndex("cpu"));
        assertEquals(-1, LinuxCpuTopologyFix.parseCpuDirIndex("node0"));
    }

    private static void writeCpu(
            Path sysCpu,
            int cpuNum,
            int pkgId,
            Integer dieId,
            Integer clusterId,
            int coreId,
            String threadSiblingsList,
            int capacity,
            String modAlias,
            String online,
            int numaNode
    ) throws IOException {
        Path cpuDir = sysCpu.resolve("cpu" + cpuNum);
        Path topoDir = cpuDir.resolve("topology");
        Files.createDirectories(topoDir);

        writeText(topoDir.resolve("physical_package_id"), Integer.toString(pkgId));
        writeText(topoDir.resolve("core_id"), Integer.toString(coreId));
        if (dieId != null) {
            writeText(topoDir.resolve("die_id"), Integer.toString(dieId));
        }
        if (clusterId != null) {
            writeText(topoDir.resolve("cluster_id"), Integer.toString(clusterId));
        }
        if (threadSiblingsList != null) {
            writeText(topoDir.resolve("thread_siblings_list"), threadSiblingsList);
        }
        if (capacity > 0) {
            writeText(cpuDir.resolve("cpu_capacity"), Integer.toString(capacity));
        }
        if (modAlias != null && !modAlias.isEmpty()) {
            writeText(cpuDir.resolve("uevent"), "DRIVER=processor\nMODALIAS=" + modAlias + "\n");
        }
        if (online != null) {
            writeText(cpuDir.resolve("online"), online);
        }
        if (numaNode >= 0) {
            Files.createDirectories(cpuDir.resolve("node" + numaNode));
        }
    }

    private static void writeText(Path path, String content) throws IOException {
        Files.writeString(path, content + "\n", StandardCharsets.UTF_8);
    }
}
