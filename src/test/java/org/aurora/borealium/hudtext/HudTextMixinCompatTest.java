package org.aurora.borealium.hudtext;

import org.aurora.borealium.compat.BorealiumMixinPlugin;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

final class HudTextMixinCompatTest {

    private static final String BASE = "org.aurora.borealium.mixin.hudtext";

    private static final List<String> PREPARED_TEXT_CACHE_MIXINS = List.of(
            BASE + ".FontPreparedTextCacheMixin",
            BASE + ".FontManagerCacheInvalidateMixin",
            BASE + ".MinecraftFontEpochMixin"
    );

    private static final List<String> OFFSCREEN_HUD_COMPOSITOR_MIXINS = List.of(
            BASE + ".HudExtractInvoker",
            BASE + ".GuiHudCompositorMixin",
            BASE + ".HudHudCompositorMixin",
            BASE + ".GuiRenderStateSplitMixin",
            BASE + ".GuiRendererHudCompositorMixin",
            BASE + ".GameRendererHudResizeMixin",
            BASE + ".ChatComponentHudDirtyMixin"
    );

    @Test
    void allHudTextMixinsApplyWhenNoExternalHudModIsLoaded() {
        Set<String> standalone = Set.of();
        Set<String> oneClientWithoutGnetum = Set.of("sodium", "polydium", "sgvulkanite", "ixeris", "immediatelyfast");

        for (String mixin : PREPARED_TEXT_CACHE_MIXINS) {
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, standalone::contains),
                    "Prepared-Text mixin must apply standalone: " + mixin);
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, oneClientWithoutGnetum::contains),
                    "Prepared-Text mixin must apply alongside Polydium+Sodium: " + mixin);
        }
        for (String mixin : OFFSCREEN_HUD_COMPOSITOR_MIXINS) {
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, standalone::contains),
                    "Offscreen HUD mixin must apply standalone: " + mixin);
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, oneClientWithoutGnetum::contains),
                    "Offscreen HUD mixin must apply alongside Polydium+Sodium when gnetum/exordium absent: " + mixin);
        }
    }

    @Test
    void gnetumStandsDownOffscreenHudCompositorWhileKeepingPreparedTextCacheOn() {
        Set<String> gnetumOnly = Set.of(BorealiumMixinPlugin.GNETUM_MOD_ID);
        Set<String> oneClientWithGnetum = Set.of("sodium", "polydium", "gnetum", "ixeris", "immediatelyfast");

        for (String mixin : OFFSCREEN_HUD_COMPOSITOR_MIXINS) {
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, gnetumOnly::contains),
                    "Offscreen HUD mixin MUST stand down when gnetum is present: " + mixin);
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, oneClientWithGnetum::contains),
                    "Offscreen HUD mixin MUST stand down in OneClient+gnetum pack: " + mixin);
        }
        for (String mixin : PREPARED_TEXT_CACHE_MIXINS) {
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, gnetumOnly::contains),
                    "Prepared-Text cache mixin MUST stay ON when gnetum is present: " + mixin);
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, oneClientWithGnetum::contains),
                    "Prepared-Text cache mixin MUST stay ON in OneClient+gnetum pack: " + mixin);
        }
    }

    @Test
    void exordiumStandsDownOffscreenHudCompositorWhileKeepingPreparedTextCacheOn() {
        Set<String> exordiumOnly = Set.of(BorealiumMixinPlugin.EXORDIUM_MOD_ID);

        for (String mixin : OFFSCREEN_HUD_COMPOSITOR_MIXINS) {
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, exordiumOnly::contains),
                    "Offscreen HUD mixin MUST stand down when exordium is present: " + mixin);
        }
        for (String mixin : PREPARED_TEXT_CACHE_MIXINS) {
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, exordiumOnly::contains),
                    "Prepared-Text cache mixin MUST stay ON when exordium is present: " + mixin);
        }
    }

    @Test
    void modCompatMatrixAndHudTextConfigReflectGnetumAndExordiumRuntimeStandDown() {
        try {
            ModCompatMatrix withGnetum = ModCompatMatrix.detect(probeFor(Set.of("sodium", "gnetum")), () -> false);
            assertTrue(withGnetum.gnetumDetected());
            assertFalse(withGnetum.exordiumDetected());
            assertTrue(withGnetum.externalHudModDetected());
            assertTrue(withGnetum.companionMods().contains("gnetum"));

            ModCompatMatrix.setInstanceForTesting(withGnetum);
            assertTrue(ModCompatMatrix.hasExternalHudModSafe());
            assertFalse(HudTextConfig.isHudCompositorEnabled(),
                    "Runtime HUD compositor config must report false when gnetum is detected");
            assertTrue(HudTextConfig.isPreparedTextCacheEnabled(),
                    "Runtime Prepared-Text cache config must stay true when gnetum is detected");

            ModCompatMatrix withoutExternalHud = ModCompatMatrix.detect(probeFor(Set.of("sodium", "polydium")), () -> false);
            assertFalse(withoutExternalHud.externalHudModDetected());
            ModCompatMatrix.setInstanceForTesting(withoutExternalHud);
            assertFalse(ModCompatMatrix.hasExternalHudModSafe());
            assertTrue(HudTextConfig.isHudCompositorEnabled());
            assertTrue(HudTextConfig.isPreparedTextCacheEnabled());
        } finally {
            ModCompatMatrix.setInstanceForTesting(null);
        }
    }

    @Test
    void tekstStandsDownFontPreparedTextCacheWhileKeepingReloadHooksAndStandaloneCacheActive() {
        Set<String> standalone = Set.of("sodium");
        Set<String> tekstOnly = Set.of(BorealiumMixinPlugin.TEKST_MOD_ID);
        Set<String> oneClientWithTekst = Set.of("sodium", "polydium", "gnetum", "tekst");

        String fontCacheMixin = BASE + ".FontPreparedTextCacheMixin";
        String fontManagerMixin = BASE + ".FontManagerCacheInvalidateMixin";
        String fontEpochMixin = BASE + ".MinecraftFontEpochMixin";

        // Standalone keeps FontPreparedTextCacheMixin active
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(fontCacheMixin, standalone::contains));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(fontManagerMixin, standalone::contains));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(fontEpochMixin, standalone::contains));

        // Tekst stands down FontPreparedTextCacheMixin only; reload/epoch hooks stay ON
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(fontCacheMixin, tekstOnly::contains),
                "FontPreparedTextCacheMixin must stand down when tekst is loaded");
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(fontCacheMixin, oneClientWithTekst::contains),
                "FontPreparedTextCacheMixin must stand down in OneClient+tekst pack");
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(fontManagerMixin, tekstOnly::contains),
                "FontManagerCacheInvalidateMixin must stay ON under tekst (also invalidates lightmap cache)");
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(fontEpochMixin, tekstOnly::contains),
                "MinecraftFontEpochMixin must stay ON under tekst");

        try {
            ModCompatMatrix withTekst = ModCompatMatrix.detect(probeFor(Set.of("sodium", "polydium", "tekst")), () -> false);
            assertTrue(withTekst.tekstDetected());
            assertTrue(withTekst.companionMods().contains(ModCompatMatrix.MOD_TEKST));
            assertEquals(Boolean.TRUE, withTekst.snapshotMap().get(ModCompatMatrix.MOD_TEKST));

            ModCompatMatrix.setInstanceForTesting(withTekst);
            assertTrue(ModCompatMatrix.hasTekst());
            assertTrue(ModCompatMatrix.hasTekstSafe());
            assertFalse(HudTextConfig.isPreparedTextCacheEnabled(),
                    "Runtime Prepared-Text cache config must yield when tekst is detected");

            ModCompatMatrix withoutTekst = ModCompatMatrix.detect(probeFor(Set.of("sodium")), () -> false);
            assertFalse(withoutTekst.tekstDetected());
            assertEquals(Boolean.FALSE, withoutTekst.snapshotMap().get(ModCompatMatrix.MOD_TEKST));

            ModCompatMatrix.setInstanceForTesting(withoutTekst);
            assertFalse(ModCompatMatrix.hasTekst());
            assertFalse(ModCompatMatrix.hasTekstSafe());
            assertTrue(HudTextConfig.isPreparedTextCacheEnabled(),
                    "Runtime Prepared-Text cache must remain active for standalone users");
        } finally {
            ModCompatMatrix.setInstanceForTesting(null);
        }
    }

    private static ModCompatMatrix.ModProbe probeFor(Set<String> loaded) {
        return new ModCompatMatrix.ModProbe() {
            @Override
            public boolean isModLoaded(String modId) {
                return loaded.contains(modId);
            }

            @Override
            public Optional<String> getModVersion(String modId) {
                return "sodium".equals(modId) && loaded.contains(modId)
                        ? Optional.of("0.9.2+mc26.3")
                        : Optional.empty();
            }
        };
    }
}
