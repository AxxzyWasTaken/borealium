package org.aurora.borealium.mixin.p2uma;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import org.aurora.borealium.vk2.PolydiumPresentAsyncPolicy;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Serializes world disconnect and level teardown on the Render thread against Polydium's
 * asynchronous {@code PresentThread} so Wayland {@code wl_surface} events pumped during
 * {@code Minecraft.disconnect} / {@code clearClientLevel} / {@code updateLevelInEngines(null)}
 * never race with an in-flight {@code vkQueuePresentKHR} on {@code "Polydium Present"}.
 *
 * <p>Zero per-frame cost: hooks run exclusively on disconnect/teardown transitions and gracefully
 * no-op when Polydium's {@code PresentThread} is not active.</p>
 */
@Mixin(Minecraft.class)
public abstract class MinecraftWaylandPresentSyncMixin {
    @WrapMethod(
            method = "disconnect(Lnet/minecraft/client/gui/screens/Screen;ZZ)V",
            require = 0
    )
    private void borealium$syncPresentThreadOnDisconnect(
            Screen nextScreen,
            boolean keepResourcePacks,
            boolean stopSound,
            Operation<Void> original
    ) {
        PolydiumPresentAsyncPolicy.onEnterDisconnect();
        try {
            original.call(nextScreen, keepResourcePacks, stopSound);
        } finally {
            PolydiumPresentAsyncPolicy.onExitDisconnect();
        }
    }

    @WrapMethod(
            method = "clearClientLevel(Lnet/minecraft/client/gui/screens/Screen;)V",
            require = 0
    )
    private void borealium$syncPresentThreadOnClearClientLevel(
            Screen nextScreen,
            Operation<Void> original
    ) {
        PolydiumPresentAsyncPolicy.onEnterDisconnect();
        try {
            original.call(nextScreen);
        } finally {
            PolydiumPresentAsyncPolicy.onExitDisconnect();
        }
    }

    @Inject(
            method = "updateLevelInEngines(Lnet/minecraft/client/multiplayer/ClientLevel;Z)V",
            at = @At("HEAD"),
            require = 0
    )
    private void borealium$syncPresentThreadOnLevelTeardown(
            ClientLevel level,
            boolean stopSound,
            CallbackInfo ci
    ) {
        if (level == null) {
            PolydiumPresentAsyncPolicy.onLevelTeardown();
        }
    }
}
