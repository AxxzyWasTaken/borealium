package org.aurora.borealium.mixin.p2sched;

import net.minecraft.server.MinecraftServer;
import org.aurora.borealium.sched2.ClusterThreadScheduler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Pins the Integrated Server thread to the non-render P0 cores (e.g. {@code cpu5-8} on M4 Max
 * J616C) so chunk/world state shares P0's 16 MiB L2 cache with the Render Thread without
 * preempting the Render Thread's dedicated core.
 */
@Mixin(MinecraftServer.class)
public abstract class ServerThreadPinMixin {
    @Inject(method = "runServer", at = @At("HEAD"), require = 0)
    private void borealium$pinIntegratedServerToP0Shared(CallbackInfo ci) {
        ClusterThreadScheduler.pinServerThread();
    }
}
