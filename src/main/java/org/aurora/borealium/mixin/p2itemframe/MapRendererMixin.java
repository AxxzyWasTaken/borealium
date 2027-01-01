package org.aurora.borealium.mixin.p2itemframe;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.MapRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.MapRenderState;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.resources.MapTextureManager;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import org.aurora.borealium.itemframe.ItemFrameFastPathConfig;
import org.aurora.borealium.itemframe.MapRenderCache;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Wires {@link MapRenderer#extractRenderState} and {@link MapRenderer#render} to
 * {@link MapRenderCache} for O(1) revision-validated extraction and atlas-batched zero-allocation
 * quad submission.
 */
@Mixin(MapRenderer.class)
public abstract class MapRendererMixin {
    @Shadow
    @Final
    private TextureAtlas decorationSprites;

    @Shadow
    @Final
    private MapTextureManager mapTextureManager;

    @Inject(
            method = "extractRenderState(Lnet/minecraft/world/level/saveddata/maps/MapId;Lnet/minecraft/world/level/saveddata/maps/MapItemSavedData;Lnet/minecraft/client/renderer/state/MapRenderState;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void borealium$cachedExtractRenderState(
            MapId mapId,
            MapItemSavedData data,
            MapRenderState state,
            CallbackInfo ci
    ) {
        if (!ItemFrameFastPathConfig.isRuntimeEnabled()
                || mapId == null
                || data == null
                || state == null) {
            return;
        }
        MapRenderCache.extractFast(this.mapTextureManager, this.decorationSprites, mapId, data, state);
        ci.cancel();
    }

    @Inject(
            method = "render(Lnet/minecraft/client/renderer/state/MapRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;ZI)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void borealium$batchedRenderMap(
            MapRenderState state,
            PoseStack poseStack,
            SubmitNodeCollector collector,
            boolean inFrame,
            int lightCoords,
            CallbackInfo ci
    ) {
        if (!ItemFrameFastPathConfig.isRuntimeEnabled()
                || state == null
                || state.texture == null) {
            return;
        }
        MapRenderCache.renderFast(state, poseStack, collector, inFrame, lightCoords);
        ci.cancel();
    }
}
