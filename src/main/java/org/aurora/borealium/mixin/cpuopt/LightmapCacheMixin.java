package org.aurora.borealium.mixin.cpuopt;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.Lightmap;
import net.minecraft.client.renderer.state.LightmapRenderState;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.cpuopt.LightmapRenderStateCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Skips redundant lightmap Vulkan render passes and UBO updates in {@link Lightmap#render}
 * when all extracted lightmap inputs (gamma, sky/lightning/end-flash, night vision, conduit
 * water vision, darkness, boss darkening, RGB tints, dimension/level, resource-pack/shader
 * reload epoch, and torch flicker beyond 0.39 LSB) are unchanged since the last actually-rendered
 * lightmap texture.
 *
 * <p>Automatically stands down in {@code BorealiumMixinPlugin} when {@code badoptimizations}
 * or {@code blindspot} is installed.</p>
 */
@Mixin(Lightmap.class)
public abstract class LightmapCacheMixin {

    @Unique
    private final LightmapRenderStateCache borealium$stateCache = new LightmapRenderStateCache();

    @Inject(
            method = "render(Lnet/minecraft/client/renderer/state/LightmapRenderState;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void borealium$skipUnchangedLightmapRender(LightmapRenderState state, CallbackInfo ci) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENABLED) == 0) {
            this.borealium$stateCache.invalidate();
            return;
        }
        if (state == null || !state.needsUpdate) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        Object level = (mc != null) ? mc.level : null;
        if (!this.borealium$stateCache.shouldRender(state, level)) {
            ci.cancel();
        }
    }

    @Inject(
            method = "render(Lnet/minecraft/client/renderer/state/LightmapRenderState;)V",
            at = @At("TAIL"),
            require = 0
    )
    private void borealium$recordRenderedLightmapState(LightmapRenderState state, CallbackInfo ci) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENABLED) == 0) {
            this.borealium$stateCache.invalidate();
            return;
        }
        if (state == null || !state.needsUpdate) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        Object level = (mc != null) ? mc.level : null;
        this.borealium$stateCache.recordRendered(state, level);
    }

    @Inject(method = "close()V", at = @At("HEAD"), require = 0)
    private void borealium$invalidateOnClose(CallbackInfo ci) {
        this.borealium$stateCache.invalidate();
    }
}
