package org.aurora.borealium.mixin.world;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.fog.FogRenderer;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.world.FogUboStateCache;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Eliminates redundant per-frame {@code FogRenderer} Vulkan host-map, {@code Std140Builder}
 * allocation, unmap, and {@code MappableRingBuffer#rotate()} fence creation when all 10 fog
 * uniform floats are bit-identical across consecutive frames.
 *
 * <p>Uses only non-conflicting {@code @Inject} hooks on {@code updateBuffer}, {@code endFrame},
 * and {@code close} (zero overlap with Sodium's {@code setupFog} hook or Polydium).</p>
 */
@Mixin(FogRenderer.class)
public abstract class FogRendererFastPathMixin {

    @Shadow
    @Final
    private MappableRingBuffer regularBuffer;

    @Unique
    private final FogUboStateCache borealium$fogUboCache = new FogUboStateCache();

    @Inject(
            method = "updateBuffer(Lnet/minecraft/client/renderer/fog/FogData;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void borealium$skipOrFastWriteFogUbo(FogData fogData, CallbackInfo ci) {
        if (!BorealiumServices.isActive()) {
            if (this.borealium$fogUboCache.consumeRotateOnDisable()) {
                this.regularBuffer.rotate();
            }
            return;
        }
        if (fogData == null || fogData.color == null) {
            if (this.borealium$fogUboCache.consumeRotateOnDisable()) {
                this.regularBuffer.rotate();
            }
            return;
        }

        Vector4f color = fogData.color;
        int action = this.borealium$fogUboCache.decideUpdate(
                color.x,
                color.y,
                color.z,
                color.w,
                fogData.environmentalStart,
                fogData.environmentalEnd,
                fogData.renderDistanceStart,
                fogData.renderDistanceEnd,
                fogData.skyEnd,
                fogData.cloudEnd
        );
        if (action == FogUboStateCache.ACTION_SKIP_UNCHANGED) {
            ci.cancel();
            return;
        }
        try {
            if (action == FogUboStateCache.ACTION_ROTATE_AND_WRITE) {
                this.regularBuffer.rotate();
            }
            try (GpuBufferSlice.MappedView view = this.regularBuffer.currentBuffer().map(false, true)) {
                FogUboStateCache.writeStd140(
                        view.data(),
                        color.x,
                        color.y,
                        color.z,
                        color.w,
                        fogData.environmentalStart,
                        fogData.environmentalEnd,
                        fogData.renderDistanceStart,
                        fogData.renderDistanceEnd,
                        fogData.skyEnd,
                        fogData.cloudEnd
                );
            }
            ci.cancel();
        } catch (Throwable t) {
            this.borealium$fogUboCache.reset();
            throw t;
        }
    }

    @Inject(method = "endFrame()V", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$skipUnchangedFogRingRotate(CallbackInfo ci) {
        if (BorealiumServices.isActive()) {
            if (this.borealium$fogUboCache.shouldSkipEndFrameRotate()) {
                ci.cancel();
            }
            return;
        }
        // When Borealium toggles off, let vanilla endFrame() perform the single cleanup rotation.
        this.borealium$fogUboCache.consumeRotateOnDisable();
    }

    @Inject(method = "close()V", at = @At("HEAD"), require = 0)
    private void borealium$resetFogUboCacheOnClose(CallbackInfo ci) {
        this.borealium$fogUboCache.reset();
    }
}
