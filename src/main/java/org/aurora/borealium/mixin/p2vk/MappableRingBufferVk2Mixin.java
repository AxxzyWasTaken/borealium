package org.aurora.borealium.mixin.p2vk;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import net.minecraft.client.renderer.MappableRingBuffer;
import org.aurora.borealium.vk2.AdaptiveInFlightPolicy;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;

/**
 * Widens {@link MappableRingBuffer} from {@code 3} to {@code 4} slots when adaptive triple
 * in-flight submission ({@link AdaptiveInFlightPolicy}) is enabled at startup.
 *
 * <p>{@code Minecraft.renderFrame()} invokes {@code encoder.submit()} (incrementing
 * {@code currentSubmitIndex} from {@code S} to {@code S + 1}) before
 * {@code DynamicGpuData.reset()} and {@code LevelRenderer.endFrame()} invoke
 * {@code MappableRingBuffer.rotate()}, stamping each slot's fence with {@code S + 1}
 * (a {@code +1} off-by-one). With only 3 slots, {@code K = 3} would block in
 * {@code currentBuffer()} on Frame {@code N - 1} and silently collapse back to {@code K = 2}.
 * Widening to 4 slots preserves full {@code K = 3} pipelining while {@code rotate()} and
 * {@code close()} always bound on {@code this.buffers.length}.</p>
 */
@Mixin(value = MappableRingBuffer.class, remap = false)
public abstract class MappableRingBufferVk2Mixin {
    @Shadow
    @Final
    private GpuBuffer[] buffers;

    @ModifyConstant(method = "<init>", constant = @Constant(intValue = 3), require = 3)
    private static int borealium$widenRingBufferSlots(int original) {
        return AdaptiveInFlightPolicy.startupMappableRingBufferSlots();
    }

    @ModifyConstant(method = "rotate", constant = @Constant(intValue = 3), require = 1)
    private int borealium$rotateModuloActualLength(int original) {
        return this.buffers != null && this.buffers.length > 0 ? this.buffers.length : original;
    }

    @ModifyConstant(method = "close", constant = @Constant(intValue = 3), require = 1)
    private int borealium$closeActualLength(int original) {
        return this.buffers != null && this.buffers.length > 0 ? this.buffers.length : original;
    }
}
