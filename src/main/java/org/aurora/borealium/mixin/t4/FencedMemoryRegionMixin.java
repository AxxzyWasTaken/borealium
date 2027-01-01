package org.aurora.borealium.mixin.t4;

import com.mojang.renderpearl.api.commands.GpuFence;
import org.aurora.borealium.uma.UmaFencedRegionAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(
        targets = "net.caffeinemc.mods.sodium.client.gpu.arena.staging.MappedStagingBuffer$FencedMemoryRegion",
        remap = false
)
public abstract class FencedMemoryRegionMixin implements UmaFencedRegionAccess {
    @Shadow
    @Final
    private GpuFence fence;

    @Shadow
    @Final
    private int length;

    @Override
    public GpuFence borealium$fence() {
        return this.fence;
    }

    @Override
    public int borealium$length() {
        return this.length;
    }
}
