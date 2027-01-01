package org.aurora.borealium.mixin.t10;

import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.DebugScreenOverlay;
import org.aurora.borealium.bench.BorealiumBenchmark;
import org.aurora.borealium.telemetry.BorealiumF3Overlay;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

@Mixin(DebugScreenOverlay.class)
public abstract class DebugScreenOverlayMixin {
    @Inject(method = "logFrameDuration", at = @At("HEAD"))
    private void borealium$onLogFrameDuration(long frameDurationNs, CallbackInfo ci) {
        BorealiumBenchmark.INSTANCE.onFrameDurationNs(frameDurationNs);
    }

    @Inject(
            method = "extractRenderState",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/components/DebugScreenOverlay;extractLines(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Ljava/util/List;ZI)V",
                    ordinal = 0
            )
    )
    private void borealium$appendTelemetryLines(
            GuiGraphicsExtractor graphics,
            CallbackInfo ci,
            @Local(ordinal = 0) List<String> leftLines
    ) {
        BorealiumF3Overlay.INSTANCE.appendLines(leftLines);
    }
}
