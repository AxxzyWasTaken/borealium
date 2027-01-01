package org.aurora.borealium.mixin.p2sched;

import net.minecraft.util.Util;
import org.aurora.borealium.sched2.ClusterThreadScheduler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Pins Minecraft's {@code Util.IO_POOL} and {@code Util.DOWNLOAD_POOL} worker threads to the
 * E-cluster ({@code cpu1-4} on M4 Max J616C) with {@code nice +2} so disk/network/compression
 * I/O stays completely off the P-cores.
 */
@Mixin(Util.class)
public abstract class IoExecutorPinMixin {
    @ModifyVariable(method = "lambda$makeIoExecutor$0", at = @At("HEAD"), argsOnly = true, require = 0)
    private static Runnable borealium$wrapIoWorkerRunnable(Runnable original) {
        if (original == null) {
            return null;
        }
        return () -> {
            ClusterThreadScheduler.pinIoWorker();
            original.run();
        };
    }
}
