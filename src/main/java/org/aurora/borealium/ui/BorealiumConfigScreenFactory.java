package org.aurora.borealium.ui;

import net.minecraft.client.gui.screens.Screen;
import org.aurora.borealium.BorealiumMod;
import org.aurora.borealium.compat.ModCompatMatrix;

/**
 * Safe entry point for constructing Borealium's Cloth Config screen.
 * <p>
 * Deliberately holds zero direct imports of {@code me.shedaniel.clothconfig2.*} so loading this class
 * never triggers {@link NoClassDefFoundError} when Cloth Config is absent.
 */
public final class BorealiumConfigScreenFactory {
    private BorealiumConfigScreenFactory() {}

    /**
     * Creates Borealium's categorized Cloth Config screen if Cloth Config is installed,
     * otherwise logs a concise notice and returns {@code parent} safely.
     */
    public static Screen create(Screen parent) {
        if (!ModCompatMatrix.hasClothConfig()) {
            BorealiumMod.LOGGER.info("Cloth Config is not installed; use Sodium Video Settings or config/borealium.json");
            return parent;
        }
        try {
            return BorealiumClothConfigScreen.create(parent);
        } catch (LinkageError | RuntimeException e) {
            BorealiumMod.LOGGER.warn("Failed to build Cloth Config screen, returning to parent: {}", e.getMessage());
            return parent;
        }
    }

    public static boolean isAvailable() {
        return ModCompatMatrix.hasClothConfig();
    }
}
