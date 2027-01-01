package org.aurora.borealium.mixin.t4;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import org.aurora.borealium.uma.UmaCopyCommandAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(
        targets = "net.caffeinemc.mods.sodium.client.gpu.arena.staging.MappedStagingBuffer$CopyCommand",
        remap = false
)
public abstract class CopyCommandMixin implements UmaCopyCommandAccess {
    @Shadow
    @Final
    private GpuBuffer buffer;

    @Shadow
    @Final
    private long readOffset;

    @Shadow
    @Final
    private long writeOffset;

    @Shadow
    private long bytes;

    @Override
    public GpuBuffer borealium$buffer() {
        return this.buffer;
    }

    @Override
    public long borealium$readOffset() {
        return this.readOffset;
    }

    @Override
    public long borealium$writeOffset() {
        return this.writeOffset;
    }

    @Override
    public long borealium$bytes() {
        return this.bytes;
    }
}
