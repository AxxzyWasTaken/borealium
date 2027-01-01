package org.aurora.borealium.config;

import org.aurora.borealium.BorealiumMod;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.ui.BorealiumKeybinds;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Idempotent Track 9 startup coordinator: loads persistent config, registers
 * {@link org.aurora.borealium.api.BorealiumServices#setConfig}, runs modpack compatibility
 * detection, and registers the live A/B toggle keybind.
 */
public final class BorealiumTrack9Bootstrap {
    private static final AtomicBoolean INITIALIZED = new AtomicBoolean(false);

    private BorealiumTrack9Bootstrap() {}

    public static void init() {
        if (!INITIALIZED.compareAndSet(false, true)) {
            return;
        }
        BorealiumConfig config = BorealiumConfig.init();
        ModCompatMatrix.init();
        BorealiumKeybinds.register();
        BorealiumMod.LOGGER.info("Borealium Track 9 ready ({}, staging={} MiB)",
                config.statusLabel(), config.stagingRingMiB());
    }

    public static boolean isInitialized() {
        return INITIALIZED.get();
    }
}
