package org.aurora.borealium.config;

import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.compat.PolydiumCoexistPolicy;
import org.aurora.borealium.ui.BorealiumConfigScreenFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class ModCompatMatrixTest {

    @AfterEach
    void cleanup() {
        ModCompatMatrix.setInstanceForTesting(null);
        PolydiumCoexistPolicy.resetForTesting();
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
    }

    private static ModCompatMatrix.ModProbe fakeProbe(Map<String, String> installedMods) {
        return new ModCompatMatrix.ModProbe() {
            @Override
            public boolean isModLoaded(String modId) {
                return installedMods.containsKey(modId);
            }

            @Override
            public Optional<String> getModVersion(String modId) {
                return Optional.ofNullable(installedMods.get(modId));
            }
        };
    }

    @Test
    void sodiumVersionCompatibilityChecks() {
        assertTrue(ModCompatMatrix.isSodiumVersionSupported("0.9.0"));
        assertTrue(ModCompatMatrix.isSodiumVersionSupported("0.9.2+mc26.3"));
        assertTrue(ModCompatMatrix.isSodiumVersionSupported("0.9.0-beta.1+mc26.3"));
        assertTrue(ModCompatMatrix.isSodiumVersionSupported("0.10.0"));
        assertTrue(ModCompatMatrix.isSodiumVersionSupported("1.0.0"));

        assertFalse(ModCompatMatrix.isSodiumVersionSupported("0.8.9"));
        assertFalse(ModCompatMatrix.isSodiumVersionSupported("0.8.9+mc26.3"));
        assertFalse(ModCompatMatrix.isSodiumVersionSupported("0.6.13+mc1.21.4"));
        assertFalse(ModCompatMatrix.isSodiumVersionSupported(""));
        assertFalse(ModCompatMatrix.isSodiumVersionSupported(null));
        assertFalse(ModCompatMatrix.isSodiumVersionSupported("invalid"));
    }

    @Test
    void detectsAllTrackedModpackModsAndAliases() {
        Map<String, String> fullPack = Map.ofEntries(
                Map.entry("sodium", "0.9.2+mc26.3"),
                Map.entry("iris", "1.12.0+mc26.3"),
                Map.entry("polydium", "1.5.3+26.3"),
                Map.entry("immediatelyfast", "1.4.0"),
                Map.entry("entityculling", "1.8.0"),
                Map.entry("moreculling", "1.7.0"),
                Map.entry("optileaves", "1.0.0"),
                Map.entry("sodiumleafculling", "1.0.1"),
                Map.entry("ixeris", "3.0.0"),
                Map.entry("c2me", "0.3.0"),
                Map.entry("lithium", "0.16.0"),
                Map.entry("modernfix", "5.21.0"),
                Map.entry("ferritecore", "8.0.0"),
                Map.entry("dynamic_fps", "3.9.0"),
                Map.entry("cloth-config", "26.3.159"),
                Map.entry("modmenu", "15.0.0"),
                Map.entry("sgvulkanite", "0.1.0+mc26.3"),
                Map.entry("greedy_meshing", "0.6.4+26.3"),
                Map.entry("particle_core", "0.2.5"),
                Map.entry("polyblur", "1.0.0")
        );

        ModCompatMatrix matrix = ModCompatMatrix.detect(fakeProbe(fullPack), () -> false);
        ModCompatMatrix.setInstanceForTesting(matrix);

        assertTrue(ModCompatMatrix.hasSodium());
        assertEquals("0.9.2+mc26.3", ModCompatMatrix.sodiumVersion());
        assertTrue(ModCompatMatrix.isSodiumVersionCompatible());
        assertTrue(ModCompatMatrix.hasIris());
        assertFalse(ModCompatMatrix.isIrisShaderActive());
        assertTrue(ModCompatMatrix.hasPolydium());
        assertTrue(ModCompatMatrix.hasPolydiumIfInitialized());
        assertTrue(ModCompatMatrix.hasPolydiumSafe());
        assertTrue(ModCompatMatrix.shouldDeferRenderPearlVulkanHooks());
        assertTrue(ModCompatMatrix.hasImmediatelyFast());
        assertTrue(ModCompatMatrix.hasImmediatelyFastSafe());
        assertTrue(ModCompatMatrix.hasEntityCulling());
        assertTrue(ModCompatMatrix.hasMoreCulling());
        assertTrue(ModCompatMatrix.hasOptiLeaves());
        assertTrue(ModCompatMatrix.hasSodiumLeafCulling());
        assertTrue(ModCompatMatrix.hasIxeris());
        assertTrue(ModCompatMatrix.hasIxerisSafe());
        assertTrue(ModCompatMatrix.hasC2me());
        assertTrue(ModCompatMatrix.hasLithium());
        assertTrue(ModCompatMatrix.hasModernFix());
        assertTrue(ModCompatMatrix.hasFerriteCore());
        assertTrue(ModCompatMatrix.hasDynamicFps());
        assertTrue(ModCompatMatrix.hasClothConfig());
        assertTrue(ModCompatMatrix.hasModMenu());
        assertTrue(ModCompatMatrix.hasSgVulkanite());
        assertTrue(ModCompatMatrix.hasSgVulkaniteIfInitialized());
        assertTrue(ModCompatMatrix.hasGreedyMeshing());
        assertTrue(ModCompatMatrix.hasParticleCore());
        assertTrue(ModCompatMatrix.hasBlurModSafe());

        assertTrue(ModCompatMatrix.shouldDeferEntityCulling());
        assertTrue(ModCompatMatrix.shouldDeferImmediateBatching());
        assertTrue(ModCompatMatrix.shouldDeferBlockFaceCulling());
        assertFalse(ModCompatMatrix.shouldDeferTbdrShaders());

        // Also check cloth-config2 alternate mod id
        ModCompatMatrix altCloth = ModCompatMatrix.detect(fakeProbe(Map.of("cloth-config2", "26.3.159")), null);
        assertTrue(altCloth.clothConfigDetected());
    }

    @Test
    void irisShaderPackStatePropagatesToBorealiumMetrics() {
        AtomicBoolean shaderPackEnabled = new AtomicBoolean(true);
        ModCompatMatrix matrix = ModCompatMatrix.detect(
                fakeProbe(Map.of("sodium", "0.9.2+mc26.3", "iris", "1.12.0")),
                shaderPackEnabled::get
        );
        ModCompatMatrix.setInstanceForTesting(matrix);

        assertTrue(ModCompatMatrix.isIrisShaderActive());
        assertTrue(BorealiumMetrics.INSTANCE.irisShaderPackActive());
        assertTrue(ModCompatMatrix.shouldDeferTbdrShaders());

        // Live shader pack toggle OFF
        shaderPackEnabled.set(false);
        assertFalse(ModCompatMatrix.refreshIrisState());
        assertFalse(BorealiumMetrics.INSTANCE.irisShaderPackActive());
        assertFalse(ModCompatMatrix.shouldDeferTbdrShaders());

        // Faulty Iris query never crashes and fails safe to false
        ModCompatMatrix throwingIris = ModCompatMatrix.detect(
                fakeProbe(Map.of("iris", "1.12.0")),
                () -> { throw new IllegalStateException("simulated iris error"); }
        );
        assertFalse(throwingIris.irisShaderPackActive());
        assertFalse(BorealiumMetrics.INSTANCE.irisShaderPackActive());
    }

    @Test
    void summaryLineIsSingleLineAndInformative() {
        ModCompatMatrix matrix = ModCompatMatrix.detect(
                fakeProbe(Map.of(
                        "sodium", "0.9.2+mc26.3",
                        "iris", "1.12.0",
                        "lithium", "0.16.0",
                        "ferritecore", "8.0.0",
                        "cloth-config", "26.3.159"
                )),
                () -> true
        );

        String summary = matrix.formatSummaryLine();
        assertFalse(summary.contains("\n"));
        assertFalse(summary.contains("\r"));
        assertTrue(summary.contains("sodium=0.9.2+mc26.3 (ok)"));
        assertTrue(summary.contains("shaderpack=ACTIVE"));
        assertTrue(summary.contains("cloth-config=yes"));
        assertTrue(summary.contains("lithium"));
        assertTrue(summary.contains("ferritecore"));
    }

    @Test
    void screenFactorySafelyReturnsParentWhenClothConfigAbsent() {
        ModCompatMatrix noCloth = ModCompatMatrix.detect(
                fakeProbe(Map.of("sodium", "0.9.2+mc26.3")),
                null
        );
        ModCompatMatrix.setInstanceForTesting(noCloth);

        assertFalse(BorealiumConfigScreenFactory.isAvailable());
        assertNull(BorealiumConfigScreenFactory.create(null));
    }

    @Test
    void polydiumPolicyBooleansUseConstructorCacheWhenNoTestOverridesAreActive() {
        PolydiumCoexistPolicy.resetForTesting();
        assertFalse(PolydiumCoexistPolicy.hasTestOverrides());

        ModCompatMatrix audited = ModCompatMatrix.detect(
                fakeProbe(Map.of(
                        "sodium", "0.9.4+mc26.3",
                        "polydium", PolydiumCoexistPolicy.AUDITED_POLYDIUM_VERSION + "+26.3",
                        "mixinsquared", "0.3.7"
                )),
                () -> false
        );
        ModCompatMatrix.setInstanceForTesting(audited);

        assertTrue(audited.isPolydiumAdditiveCoexistActive());
        assertTrue(audited.isPolydiumVulkanTakeoverActive());
        assertFalse(audited.isPolydiumLegacyVulkanActive());
        assertFalse(audited.isPolydiumOcclusionTakeoverActive());
        assertTrue(audited.isPolydiumSpirvCacheCancelled());
        assertTrue(audited.isPolydiumParticleTakeoverActive());
        assertFalse(ModCompatMatrix.isPolydiumLegacyVulkanActiveSafe());
        assertFalse(ModCompatMatrix.shouldDeferRenderPearlVulkanHooks());

        // Dynamic test override still takes effect when explicitly installed in tests
        PolydiumCoexistPolicy.setTakeoverOverrideForTesting(false);
        assertTrue(PolydiumCoexistPolicy.hasTestOverrides());
        assertFalse(audited.isPolydiumVulkanTakeoverActive());
        assertTrue(audited.isPolydiumLegacyVulkanActive());
        assertTrue(ModCompatMatrix.isPolydiumLegacyVulkanActiveSafe());

        // Clearing overrides returns to constructor-cached fast path
        PolydiumCoexistPolicy.setTakeoverOverrideForTesting(null);
        assertFalse(PolydiumCoexistPolicy.hasTestOverrides());
        assertTrue(audited.isPolydiumVulkanTakeoverActive());
        assertFalse(audited.isPolydiumLegacyVulkanActive());
    }
}
