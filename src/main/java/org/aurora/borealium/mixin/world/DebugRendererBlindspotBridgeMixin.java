package org.aurora.borealium.mixin.world;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.debug.DebugScreenEntries;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.debug.ChunkCullingDebugRenderer;
import net.minecraft.client.renderer.debug.DebugRenderer;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.world.BlindspotMicroTaxBridge;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * Re-enables the empty {@link DebugRenderer#emitGizmos} fast path when {@code blindspot} is
 * installed (without {@code badoptimizations}). Blindspot 0.6.0 does not touch
 * {@link DebugRenderer}, so skipping per-frame {@code createDebugValueAccess()} and
 * {@code ChunkCullingDebugRenderer} map probes stays safe and avoids duplicating
 * {@code cpuopt.DebugRendererFastPathMixin}.
 */
@Mixin(DebugRenderer.class)
public abstract class DebugRendererBlindspotBridgeMixin {

    @Shadow
    @Final
    private List<DebugRenderer.SimpleDebugRenderer> renderers;

    @Shadow
    private long lastDebugEntriesVersion;

    @Unique
    private boolean borealium$bridgeFastEmpty;

    @Unique
    private int borealium$bridgeCachedRendererCount = -1;

    @Inject(method = "refreshRendererList()V", at = @At("TAIL"), require = 0)
    private void borealium$updateBridgeFastEmptyFlag(CallbackInfo ci) {
        if (!BlindspotMicroTaxBridge.isActive()) {
            return;
        }
        int size = this.renderers.size();
        this.borealium$bridgeCachedRendererCount = size;
        if (size == 0) {
            this.borealium$bridgeFastEmpty = true;
            return;
        }
        if (size == 1 && this.renderers.get(0) instanceof ChunkCullingDebugRenderer) {
            Minecraft mc = Minecraft.getInstance();
            this.borealium$bridgeFastEmpty = mc != null
                    && mc.debugEntries != null
                    && !mc.debugEntries.isCurrentlyEnabled(DebugScreenEntries.CHUNK_SECTION_PATHS)
                    && !mc.debugEntries.isCurrentlyEnabled(DebugScreenEntries.CHUNK_SECTION_VISIBILITY);
            return;
        }
        this.borealium$bridgeFastEmpty = false;
    }

    @Inject(
            method = "emitGizmos(Lnet/minecraft/client/renderer/culling/Frustum;DDDF)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void borealium$skipEmptyDebugGizmosUnderBlindspot(
            Frustum frustum,
            double camX,
            double camY,
            double camZ,
            float partialTick,
            CallbackInfo ci
    ) {
        if (!BlindspotMicroTaxBridge.isActive()) {
            return;
        }
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENABLED) == 0) {
            return;
        }
        if (!this.borealium$bridgeFastEmpty) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.debugEntries == null) {
            return;
        }
        if (mc.debugEntries.getCurrentlyEnabledVersion() != this.lastDebugEntriesVersion) {
            return;
        }
        int size = this.renderers.size();
        if (size != this.borealium$bridgeCachedRendererCount) {
            return;
        }
        if (size == 1) {
            if (!(this.renderers.get(0) instanceof ChunkCullingDebugRenderer)) {
                return;
            }
            if (mc.gameRenderer == null
                    || mc.gameRenderer.mainCamera() == null
                    || mc.gameRenderer.mainCamera().getCapturedFrustum() != null) {
                return;
            }
        }
        ci.cancel();
    }
}
