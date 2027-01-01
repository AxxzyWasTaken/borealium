package org.aurora.borealium.sched2;

import org.aurora.borealium.compat.ModCompatMatrix;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class CompanionModCompatTest {

    @AfterEach
    void tearDown() {
        ModCompatMatrix.setInstanceForTesting(null);
    }

    private static ModCompatMatrix.ModProbe probeOf(Set<String> mods, String sodiumVersion) {
        return new ModCompatMatrix.ModProbe() {
            @Override
            public boolean isModLoaded(String modId) {
                return mods.contains(modId);
            }

            @Override
            public Optional<String> getModVersion(String modId) {
                if (ModCompatMatrix.MOD_SODIUM.equals(modId) && mods.contains(modId)) {
                    return Optional.ofNullable(sodiumVersion);
                }
                return Optional.empty();
            }
        };
    }

    @Test
    void detectsSgVulkaniteGreedyMeshingAndBlindspotCompanions() {
        ModCompatMatrix matrix = ModCompatMatrix.detect(
                probeOf(Set.of("sodium", "sgvulkanite", "greedy_meshing", "blindspot", "c2me"), "0.9.4+mc26.3"),
                () -> false
        );
        ModCompatMatrix.setInstanceForTesting(matrix);

        assertTrue(matrix.sodiumVersionOk());
        assertTrue(matrix.sgVulkaniteDetected());
        assertTrue(matrix.greedyMeshingDetected());
        assertTrue(matrix.blindspotDetected());

        assertTrue(ModCompatMatrix.isSgVulkaniteLoaded());
        assertTrue(ModCompatMatrix.isGreedyMeshingLoaded());
        assertTrue(ModCompatMatrix.isBlindspotLoaded());
        assertTrue(ModCompatMatrix.shouldDeferGreedyMerge());
        assertTrue(ModCompatMatrix.hasShaderDiscardMod());

        assertTrue(matrix.companionMods().contains("sgvulkanite"));
        assertTrue(matrix.companionMods().contains("greedy_meshing"));
        assertTrue(matrix.companionMods().contains("blindspot"));

        Map<String, Boolean> snap = matrix.snapshotMap();
        assertEquals(Boolean.TRUE, snap.get(ModCompatMatrix.MOD_SGVULKANITE));
        assertEquals(Boolean.TRUE, snap.get(ModCompatMatrix.MOD_GREEDY_MESHING));
        assertEquals(Boolean.TRUE, snap.get(ModCompatMatrix.MOD_BLINDSPOT));
    }

    @Test
    void helpersReturnFalseWhenCompanionModsAbsent() {
        ModCompatMatrix matrix = ModCompatMatrix.detect(
                probeOf(Set.of("sodium", "lithium"), "0.9.2+mc26.3"),
                () -> false
        );
        ModCompatMatrix.setInstanceForTesting(matrix);

        assertTrue(matrix.sodiumVersionOk());
        assertFalse(ModCompatMatrix.isSgVulkaniteLoaded());
        assertFalse(ModCompatMatrix.isGreedyMeshingLoaded());
        assertFalse(ModCompatMatrix.isBlindspotLoaded());
        assertFalse(ModCompatMatrix.shouldDeferGreedyMerge());
        assertFalse(ModCompatMatrix.hasShaderDiscardMod());
    }

    @Test
    void sgVulkaniteAloneTriggersDiscardGuardWithoutDeferringGreedyMerge() {
        ModCompatMatrix matrix = ModCompatMatrix.detect(
                probeOf(Set.of("sodium", "sgvulkanite"), "0.9.4+mc26.3"),
                () -> false
        );
        ModCompatMatrix.setInstanceForTesting(matrix);

        assertTrue(ModCompatMatrix.isSgVulkaniteLoaded());
        assertFalse(ModCompatMatrix.isGreedyMeshingLoaded());
        assertFalse(ModCompatMatrix.isBlindspotLoaded());
        assertFalse(ModCompatMatrix.shouldDeferGreedyMerge());
        assertTrue(ModCompatMatrix.hasShaderDiscardMod());
    }

    @Test
    void blindspotAloneDoesNotTriggerShaderDiscardOrGreedyDefer() {
        ModCompatMatrix matrix = ModCompatMatrix.detect(
                probeOf(Set.of("sodium", "blindspot"), "0.9.4+mc26.3"),
                () -> false
        );
        ModCompatMatrix.setInstanceForTesting(matrix);

        assertFalse(ModCompatMatrix.isSgVulkaniteLoaded());
        assertFalse(ModCompatMatrix.isGreedyMeshingLoaded());
        assertTrue(ModCompatMatrix.isBlindspotLoaded());
        assertFalse(ModCompatMatrix.shouldDeferGreedyMerge());
        assertFalse(ModCompatMatrix.hasShaderDiscardMod());
    }

    @Test
    void greedyMeshingAloneDefersGreedyMergeWithoutShaderDiscardGuard() {
        ModCompatMatrix matrix = ModCompatMatrix.detect(
                probeOf(Set.of("sodium", "greedy_meshing"), "0.9.4+mc26.3"),
                () -> false
        );
        ModCompatMatrix.setInstanceForTesting(matrix);

        assertTrue(ModCompatMatrix.isGreedyMeshingLoaded());
        assertTrue(ModCompatMatrix.shouldDeferGreedyMerge());
        assertFalse(ModCompatMatrix.hasShaderDiscardMod());
    }
}
