package org.aurora.borealium.ui;

import com.mojang.blaze3d.platform.InputConstants;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import org.aurora.borealium.BorealiumMod;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.config.BorealiumConfig;
import org.aurora.borealium.shader.BorealiumShaderOptimizer;
import org.aurora.borealium.telemetry.BorealiumTelemetryGate;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Registers the live A/B comparison hotkey ({@code F8} default, {@code key.borealium.toggle})
 * and handles periodic Iris shader-pack state synchronization on client ticks.
 */
public final class BorealiumKeybinds {
    public static final String TOGGLE_KEY_ID = "key.borealium.toggle";
    public static final Identifier CATEGORY_ID = Identifier.fromNamespaceAndPath(BorealiumMod.MOD_ID, "general");

    private static final int IRIS_POLL_INTERVAL_TICKS = 20;
    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);

    private static KeyMapping.Category category;
    private static KeyMapping toggleKey;
    private static int tickCounter = 0;

    private BorealiumKeybinds() {}

    public static void register() {
        if (!REGISTERED.compareAndSet(false, true)) {
            return;
        }

        category = KeyMapping.Category.register(CATEGORY_ID);
        toggleKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                TOGGLE_KEY_ID,
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_F8,
                category
        ));

        ClientTickEvents.END_CLIENT_TICK.register(BorealiumKeybinds::onEndClientTick);
    }

    public static KeyMapping toggleKey() {
        return toggleKey;
    }

    private static void onEndClientTick(Minecraft client) {
        if (client != null && client.getDebugOverlay() != null) {
            BorealiumTelemetryGate.setF3OverlayVisible(
                    client.getDebugOverlay().showDebugScreen(),
                    BorealiumServices.config().f3TelemetryOverlay()
            );
        }

        if (ModCompatMatrix.hasIris()) {
            tickCounter++;
            if (tickCounter >= IRIS_POLL_INTERVAL_TICKS) {
                tickCounter = 0;
                boolean prevIris = BorealiumMetrics.INSTANCE.irisShaderPackActive();
                ModCompatMatrix.refreshIrisState();
                boolean nowIris = BorealiumMetrics.INSTANCE.irisShaderPackActive();
                if (prevIris != nowIris && BorealiumConfig.getInstance().innerLeafSolidDemotion()) {
                    SodiumWorldRenderer renderer = SodiumWorldRenderer.instanceNullable();
                    if (renderer != null) {
                        renderer.reload();
                    }
                }
            }
        }

        if (toggleKey == null) {
            return;
        }

        while (toggleKey.consumeClick()) {
            handleToggle(client);
        }
    }

    static void handleToggle(Minecraft client) {
        BorealiumConfig config = BorealiumConfig.getInstance();
        boolean prevInnerLeaf = config.innerLeafSolidDemotion();
        boolean nowEnabled = config.toggleEnabled();
        if (ModCompatMatrix.hasIris()) {
            ModCompatMatrix.refreshIrisState();
        }
        BorealiumServices.refreshFeatureBits();
        config.save();
        BorealiumShaderOptimizer.invalidatePipelines();

        SodiumWorldRenderer renderer = SodiumWorldRenderer.instanceNullable();
        if (renderer != null) {
            if (config.innerLeafSolidDemotion() != prevInnerLeaf) {
                renderer.reload();
            } else {
                renderer.scheduleTerrainUpdate();
            }
        }

        Component actionBarMessage = formatActionBarMessage(config, nowEnabled);
        if (client != null && client.player != null) {
            client.player.sendOverlayMessage(actionBarMessage);
        }

        BorealiumMod.LOGGER.info("Live A/B toggle -> {}", config.statusLabel());
    }

    public static Component formatActionBarMessage(BorealiumConfig config, boolean enabled) {
        if (enabled) {
            return Component.translatableWithFallback(
                    "borealium.toggle.on",
                    "Borealium: ON (%s)",
                    config.preset().toComponent()
            ).withStyle(ChatFormatting.AQUA);
        }
        return Component.translatableWithFallback(
                "borealium.toggle.off",
                "Borealium: OFF (Sodium Baseline)"
        ).withStyle(ChatFormatting.YELLOW);
    }
}
