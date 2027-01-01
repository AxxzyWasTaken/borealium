package org.aurora.borealium.mixin.world;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.Lightmap;
import net.minecraft.client.renderer.state.LightmapRenderState;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.cpuopt.LightmapRenderStateCache;
import org.aurora.borealium.world.BlindspotMicroTaxBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Re-enables {@link LightmapRenderStateCache} when {@code blindspot} is installed (without
 * {@code badoptimizations}). {@code BorealiumMixinPlugin} stands down {@code cpuopt.LightmapCacheMixin}
 * under {@code blindspot}, even though Blindspot 0.6.0 does not touch {@link Lightmap}.
 *
 * <p>Inactive when {@code blindspot} is absent so it never duplicates {@code cpuopt.LightmapCacheMixin}.</p>
 */
@Mixin(Lightmap.class)
public abstract class LightmapBlindspotBridgeMixin {

    @Unique
    private final LightmapRenderStateCache borealium$bridgeStateCache = new LightmapRenderStateCache();

    @Inject(
            method = "render(Lnet/minecraft/client/renderer/state/LightmapRenderState;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void borealium$skipUnchangedLightmapRenderUnderBlindspot(LightmapRenderState state, CallbackInfo ci) {
        if (!BlindspotMicroTaxBridge.isActive()) {
            return;
        }
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENABLED) == 0) {
            this.borealium$bridgeStateCache.invalidate();
            return;
        }
        if (state == null || !state.needsUpdate) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        Object level = (mc != null) ? mc.level : null;
        if (!this.borealium$bridgeStateCache.shouldRender(state, level)) {
            ci.cancel();
        }
    }

    @Inject(
            method = "render(Lnet/minecraft/client/renderer/state/LightmapRenderState;)V",
            at = @At("TAIL"),
            require = 0
    )
    private void borealium$recordRenderedLightmapStateUnderBlindspot(LightmapRenderState state, CallbackInfo ci) {
        if (!BlindspotMicroTaxBridge.isActive()) {
            return;
        }
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENABLED) == 0) {
            this.borealium$bridgeStateCache.invalidate();
            return;
        }
        if (state == null || !state.needsUpdate) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        Object level = (mc != null) ? mc.level : null;
        this.borealium$bridgeStateCache.recordRendered(state, level);
    }

    @Inject(method = "close()V", at = @At("HEAD"), require = 0)
    private void borealium$invalidateBridgeOnClose(CallbackInfo ci) {
        this.borealium$bridgeStateCache.invalidate();
    }
}
