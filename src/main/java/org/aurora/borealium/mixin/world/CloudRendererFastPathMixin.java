package org.aurora.borealium.mixin.world;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.renderer.CloudRenderer;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.world.phys.Vec3;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.world.CloudUboStateCache;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Eliminates per-frame {@code CloudRenderer} Vulkan fence creation in {@code endFrame()} when
 * clouds are disabled, empty, paused, or unchanged, and eliminates per-frame {@code Vector4f} and
 * {@code Std140Builder} heap allocations when updating {@code CloudRenderer#ubo}.
 *
 * <p>Does not touch {@code buildMesh} or {@code utb} (zero conflict with Sodium's
 * {@code CloudRendererMixin}).</p>
 */
@Mixin(CloudRenderer.class)
public abstract class CloudRendererFastPathMixin {

    @Shadow
    @Final
    private MappableRingBuffer ubo;

    @Shadow
    private CloudRenderer.TextureData texture;

    @Unique
    private final CloudUboStateCache borealium$cloudUboCache = new CloudUboStateCache();

    @Inject(
            method = "prepare(ILnet/minecraft/client/CloudStatus;FILnet/minecraft/world/phys/Vec3;JF)V",
            at = @At(
                    value = "FIELD",
                    target = "Lnet/minecraft/client/renderer/CloudRenderer;ubo:Lnet/minecraft/client/renderer/MappableRingBuffer;",
                    opcode = Opcodes.GETFIELD
            ),
            cancellable = true,
            require = 0
    )
    private void borealium$fastCloudUboUpdate(
            int color,
            CloudStatus status,
            float cloudHeight,
            int cloudRange,
            Vec3 cameraPos,
            long ticks,
            float partialTick,
            CallbackInfo ci
    ) {
        if (!BorealiumServices.isActive()) {
            if (this.borealium$cloudUboCache.consumeRotateOnDisable()) {
                this.ubo.rotate();
            }
            return;
        }
        CloudRenderer.TextureData tex = this.texture;
        if (tex == null || cameraPos == null || tex.width() <= 0 || tex.height() <= 0) {
            if (this.borealium$cloudUboCache.consumeRotateOnDisable()) {
                this.ubo.rotate();
            }
            return;
        }

        float offsetX = CloudUboStateCache.computeCloudOffsetX(cameraPos.x, tex.width(), ticks, partialTick);
        float offsetY = CloudUboStateCache.computeCloudOffsetY(cloudHeight, cameraPos.y);
        float offsetZ = CloudUboStateCache.computeCloudOffsetZ(cameraPos.z, tex.height());

        int action = this.borealium$cloudUboCache.decideUpdate(color, offsetX, offsetY, offsetZ);
        if (action == CloudUboStateCache.ACTION_SKIP_UNCHANGED) {
            ci.cancel();
            return;
        }
        try {
            if (action == CloudUboStateCache.ACTION_ROTATE_AND_WRITE) {
                this.ubo.rotate();
            }
            try (GpuBufferSlice.MappedView view = this.ubo.currentBuffer().map(false, true)) {
                CloudUboStateCache.writeStd140(view.data(), color, offsetX, offsetY, offsetZ);
            }
            ci.cancel();
        } catch (Throwable t) {
            this.borealium$cloudUboCache.reset();
            throw t;
        }
    }

    @Inject(method = "endFrame()V", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$skipUnusedCloudUboRotate(CallbackInfo ci) {
        if (BorealiumServices.isActive()) {
            if (this.borealium$cloudUboCache.shouldSkipEndFrameRotate()) {
                ci.cancel();
            }
            return;
        }
        this.borealium$cloudUboCache.consumeRotateOnDisable();
    }

    @Inject(method = "close()V", at = @At("HEAD"), require = 0)
    private void borealium$resetCloudUboCacheOnClose(CallbackInfo ci) {
        this.borealium$cloudUboCache.reset();
    }
}
