package org.aurora.borealium.compat;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.client.renderer.MappableRingBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Test-only mixin mirroring Gnetum 4.8.0's {@code me.decce.gnetum.mixins.MappableRingBufferMixin}
 * ({@code priority = 2000}) so real MixinExtras composition with {@code MappableRingBufferVk2Mixin}
 * is always tested even in CI environments without the external Gnetum JAR.
 */
@Mixin(value = MappableRingBuffer.class, priority = 2000, remap = false)
public abstract class SyntheticGnetumEarlyRingMixin {
    @ModifyExpressionValue(
            method = {"<init>", "close"},
            at = @At(value = "CONSTANT", args = "intValue=3"),
            require = 0,
            expect = 0
    )
    private int test$earlyIncreaseBufferSize(int original) {
        return original + 6;
    }

    @ModifyExpressionValue(
            method = "rotate",
            at = @At(value = "CONSTANT", args = "intValue=3"),
            require = 0,
            expect = 0
    )
    private int test$earlyRotateIncreaseBufferSize(int original) {
        int mode = Integer.getInteger("borealium.test.syntheticRingRotateMode", 2);
        if (mode == 0) {
            return original;
        }
        return mode == 1 ? original + 3 : original + 6;
    }
}
