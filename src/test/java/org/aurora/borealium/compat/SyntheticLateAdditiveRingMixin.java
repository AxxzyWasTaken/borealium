package org.aurora.borealium.compat;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.client.renderer.MappableRingBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Test-only mixin at {@code priority = 500} (wrapping OUTERMOST around Borealium's default
 * {@code priority = 1000}) that adds an offset onto {@code intValue=3} in {@code <init>},
 * {@code rotate}, and {@code close}, verifying that Borealium never feeds
 * {@code this.buffers.length} into an outermost additive {@code @ModifyExpressionValue}.
 */
@Mixin(value = MappableRingBuffer.class, priority = 500, remap = false)
public abstract class SyntheticLateAdditiveRingMixin {
    @ModifyExpressionValue(
            method = {"<init>", "close"},
            at = @At(value = "CONSTANT", args = "intValue=3"),
            require = 0,
            expect = 0
    )
    private int test$lateIncreaseBufferSize(int original) {
        return original + 6;
    }

    @ModifyExpressionValue(
            method = "rotate",
            at = @At(value = "CONSTANT", args = "intValue=3"),
            require = 0,
            expect = 0
    )
    private int test$lateRotateIncreaseBufferSize(int original) {
        int mode = Integer.getInteger("borealium.test.syntheticRingRotateMode", 2);
        if (mode == 0) {
            return original;
        }
        return mode == 1 ? original + 3 : original + 6;
    }
}
