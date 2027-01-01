package org.aurora.borealium.mixin.t9;

import net.caffeinemc.mods.sodium.api.config.ConfigEntryPoint;
import net.caffeinemc.mods.sodium.client.config.ConfigManager;
import net.caffeinemc.mods.sodium.fabric.config.ConfigLoaderFabric;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.entrypoint.EntrypointContainer;
import org.aurora.borealium.BorealiumMod;
import org.aurora.borealium.config.BorealiumTrack9Bootstrap;
import org.aurora.borealium.ui.BorealiumSodiumConfigEntryPoint;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Ensures Track 9 initializes during Sodium's client startup and registers Borealium's
 * Sodium Video Settings pages without double-registering if {@code fabric.mod.json}
 * also declares {@code sodium:config_api_user}.
 */
@Mixin(value = ConfigLoaderFabric.class, remap = false)
public abstract class ConfigLoaderFabricMixin {
    @Inject(method = "collectConfigEntryPoints", at = @At("TAIL"), remap = false)
    private static void borealium$onCollectConfigEntryPoints(CallbackInfo ci) {
        BorealiumTrack9Bootstrap.init();

        boolean alreadyRegistered = false;
        for (EntrypointContainer<ConfigEntryPoint> container : FabricLoader.getInstance()
                .getEntrypointContainers("sodium:config_api_user", ConfigEntryPoint.class)) {
            if (BorealiumMod.MOD_ID.equals(container.getProvider().getMetadata().getId())) {
                alreadyRegistered = true;
                break;
            }
        }
        if (!alreadyRegistered) {
            ConfigManager.registerConfigEntryPoint(BorealiumSodiumConfigEntryPoint::new, BorealiumMod.MOD_ID);
        }
    }
}
