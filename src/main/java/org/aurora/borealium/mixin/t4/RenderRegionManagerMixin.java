package org.aurora.borealium.mixin.t4;

import net.caffeinemc.mods.sodium.client.gpu.arena.staging.StagingBuffer;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegionManager;
import org.aurora.borealium.uma.UmaStagingSizer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(value = RenderRegionManager.class, remap = false)
public abstract class RenderRegionManagerMixin {
    @ModifyArg(
            method = "createStagingBuffer",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/caffeinemc/mods/sodium/client/gpu/arena/staging/MojangStagingBuffer;<init>(I)V"
            ),
            index = 0
    )
    private static int borealium$scaleStagingBufferSize(int defaultCapacity) {
        return UmaStagingSizer.selectStagingCapacityBytes(defaultCapacity);
    }
}
