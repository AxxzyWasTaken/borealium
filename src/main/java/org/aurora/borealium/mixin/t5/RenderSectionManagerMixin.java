package org.aurora.borealium.mixin.t5;

import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.SortedRenderLists;
import net.caffeinemc.mods.sodium.client.render.viewport.Viewport;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.minecraft.client.Camera;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.cull.BorealiumCullHooks;
import org.aurora.borealium.hiz2.HiZHysteresisFsm;
import org.aurora.borealium.hiz2.SoftwareHiZController;
import org.aurora.borealium.sched2.RenderBatchEpoch;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hooks Sodium 0.9.2's {@link RenderSectionManager#finalizeRenderLists} to run Track 5's
 * tight-AABB frustum/fog/Hi-Z culler and front-to-back TBDR sorter on freshly built
 * {@link SortedRenderLists}.
 */
@Mixin(value = RenderSectionManager.class, remap = false)
public abstract class RenderSectionManagerMixin {
    @Shadow
    private SortedRenderLists renderLists;

    @Shadow
    @Final
    private int renderDistance;

    @Unique
    private SortedRenderLists borealium$lastProcessedLists;

    @Unique
    private long borealium$lastCullEpoch = Long.MIN_VALUE;

    @Inject(method = "finalizeRenderLists", at = @At("HEAD"))
    private void borealium$beginFinalizeRenderLists(
            Camera camera,
            Viewport viewport,
            FogParameters fogParameters,
            boolean spectator,
            CallbackInfo ci
    ) {
        BorealiumCullHooks.beginFinalizeRenderLists(this.renderDistance);
    }

    @Inject(method = "finalizeRenderLists", at = @At("RETURN"))
    private void borealium$onFinalizeRenderLists(
            Camera camera,
            Viewport viewport,
            FogParameters fogParameters,
            boolean spectator,
            CallbackInfo ci
    ) {
        try {
            if (this.renderLists == null) {
                return;
            }
            long cullEpoch = RenderBatchEpoch.cullEpoch();
            if (this.renderLists == this.borealium$lastProcessedLists
                    && cullEpoch == this.borealium$lastCullEpoch) {
                int bits = BorealiumServices.featureBits;
                if ((bits & BorealiumServices.BIT_F3_TELEMETRY) != 0) {
                    BorealiumCullHooks.replayLastFrameMetrics();
                }
                if ((bits & BorealiumServices.BIT_P2_HIZ) != 0
                        && SoftwareHiZController.getFsmState() == HiZHysteresisFsm.State.PROBE) {
                    BorealiumCullHooks.submitSoftwareHiZ(this.renderLists, camera, viewport);
                }
                return;
            }
            this.borealium$lastProcessedLists = this.renderLists;
            this.borealium$lastCullEpoch = cullEpoch;
            BorealiumCullHooks.processRenderLists(
                    this.renderLists,
                    camera,
                    viewport,
                    fogParameters,
                    this.renderDistance
            );
        } finally {
            BorealiumCullHooks.endFinalizeRenderLists();
        }
    }

    @Inject(method = "destroy", at = @At("HEAD"), require = 0)
    private void borealium$onWorldUnloadClearCullRegistries(CallbackInfo ci) {
        this.borealium$lastProcessedLists = null;
        this.borealium$lastCullEpoch = Long.MIN_VALUE;
        BorealiumCullHooks.onWorldUnload();
    }
}
