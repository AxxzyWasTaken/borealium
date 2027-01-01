package org.aurora.borealium.mixin.p2vk;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.GpuFence;
import net.minecraft.client.renderer.MappableRingBuffer;
import org.aurora.borealium.vk2.AdaptiveInFlightPolicy;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Ensures {@link MappableRingBuffer} has at least {@code 4} slots when adaptive triple
 * in-flight submission ({@link AdaptiveInFlightPolicy}) is enabled at startup, while composing
 * cleanly with third-party ring-widening mixins such as Gnetum's
 * {@code MappableRingBufferMixin} ({@code priority = 2000}) and Polydium's
 * {@code MixinMappableRingBufferPersistentMap} / {@code UniformRing}.
 *
 * <p>{@code Minecraft.renderFrame()} invokes {@code encoder.submit()} (incrementing
 * {@code currentSubmitIndex} from {@code S} to {@code S + 1}) before
 * {@code DynamicGpuData.reset()} and {@code LevelRenderer.endFrame()} invoke
 * {@code MappableRingBuffer.rotate()}, stamping each slot's fence with {@code S + 1}
 * (a {@code +1} off-by-one). With only 3 slots, {@code K = 3} would block in
 * {@code currentBuffer()} on Frame {@code N - 1} and silently collapse back to {@code K = 2}.</p>
 *
 * <p>Uses MixinExtras {@link ModifyExpressionValue} at default priority ({@code 1000}) returning
 * {@code Math.max(original, minSlots)} rather than {@code this.buffers.length}. Because
 * {@code @ModifyExpressionValue} nests LIFO on the target {@code iconst_3} constant, higher-priority
 * mixins such as Gnetum ({@code priority = 2000}) execute innermost ({@code 3 + 6 = 9}) and
 * Borealium wraps outermost ({@code Math.max(9, 4) = 9}), preserving Gnetum's 9-slot ring and
 * modulo untouched. Conversely, if a lower-priority mixin ({@code priority < 1000}) wraps outermost
 * and adds an offset {@code +K}, it adds consistently onto {@code 4} across {@code <init>},
 * {@code rotate()}, and {@code close()} instead of overflowing {@code this.buffers.length}. A tail
 * guard on {@code rotate()} further guarantees {@code this.current} stays in bounds of
 * {@code buffers} and {@code fences}.</p>
 */
@Mixin(value = MappableRingBuffer.class, remap = false)
public abstract class MappableRingBufferVk2Mixin {
    @Shadow
    @Final
    private GpuBuffer[] buffers;

    @Shadow
    @Final
    private GpuFence[] fences;

    @Shadow
    private int current;

    @ModifyExpressionValue(
            method = "<init>",
            at = @At(value = "CONSTANT", args = "intValue=3"),
            require = 3
    )
    private int borealium$widenRingBufferSlots(int original) {
        return Math.max(original, AdaptiveInFlightPolicy.startupMappableRingBufferSlots());
    }

    @ModifyExpressionValue(
            method = "rotate",
            at = @At(value = "CONSTANT", args = "intValue=3"),
            require = 1
    )
    private int borealium$rotateMinRingBufferSlots(int original) {
        return Math.max(original, AdaptiveInFlightPolicy.startupMappableRingBufferSlots());
    }

    @ModifyExpressionValue(
            method = "close",
            at = @At(value = "CONSTANT", args = "intValue=3"),
            require = 1
    )
    private int borealium$closeMinRingBufferSlots(int original) {
        return Math.max(original, AdaptiveInFlightPolicy.startupMappableRingBufferSlots());
    }

    @Inject(method = "rotate", at = @At("TAIL"), require = 1)
    private void borealium$clampCurrentIndex(CallbackInfo ci) {
        if (this.buffers == null || this.fences == null) {
            return;
        }
        int limit = Math.min(this.buffers.length, this.fences.length);
        if (limit > 0 && (this.current < 0 || this.current >= limit)) {
            this.current = Math.floorMod(this.current, limit);
        }
    }
}
