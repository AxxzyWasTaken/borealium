package org.aurora.borealium.mixin.p2sched;

import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import org.aurora.borealium.sched2.ClusterThreadScheduler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Wraps Sodium's Async Cull Thread entrypoint so it pins itself to the non-render P0 cores
 * (sharing P0's 16 MiB L2 with the Render Thread without preempting the dedicated render core)
 * and sets {@code nice +1}.
 */
@Mixin(value = RenderSectionManager.class, remap = false)
public abstract class AsyncCullThreadPinMixin {
    @ModifyVariable(method = "makeAsyncCullThread", at = @At("HEAD"), argsOnly = true, require = 0)
    private static Runnable borealium$wrapAsyncCullRunnable(Runnable original) {
        if (original == null) {
            return null;
        }
        return () -> {
            ClusterThreadScheduler.pinAsyncCullThread();
            original.run();
        };
    }
}
