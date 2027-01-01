package org.aurora.borealium.mixin.world;

import net.minecraft.client.renderer.debug.GameTestBlockHighlightRenderer;
import org.aurora.borealium.api.BorealiumServices;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;

/**
 * Eliminates per-frame {@code Util.getMillis()} ({@code System.nanoTime()}), capturing
 * {@code Predicate} + {@code BiConsumer} lambda allocations, and {@code HashMap$EntryIterator}
 * overhead in {@link GameTestBlockHighlightRenderer#emitGizmos()} when no GameTest markers are
 * registered (100% of normal gameplay frames).
 */
@Mixin(GameTestBlockHighlightRenderer.class)
public abstract class GameTestBlockHighlightFastPathMixin {

    @Shadow
    @Final
    private Map<?, ?> markers;

    @Inject(method = "emitGizmos()V", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$skipEmptyGameTestMarkers(CallbackInfo ci) {
        if (BorealiumServices.isActive() && this.markers.isEmpty()) {
            ci.cancel();
        }
    }
}
