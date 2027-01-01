package org.aurora.borealium.mixin.p2itemframe;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.resources.MapTextureManager;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import org.aurora.borealium.itemframe.ItemFrameFastPathConfig;
import org.aurora.borealium.itemframe.ItemFrameModelCache;
import org.aurora.borealium.itemframe.MapAtlasManager;
import org.aurora.borealium.itemframe.MapDataRevisionAccess;
import org.aurora.borealium.itemframe.MapInstanceAccess;
import org.aurora.borealium.itemframe.MapRenderCache;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Eliminates per-frame {@code Integer} boxing and capturing {@code BiFunction} allocations inside
 * {@link MapTextureManager#prepareMapTexture} and {@link MapTextureManager#update}, tracks dirty
 * map revisions, feeds UMA-friendly {@code 128 x 128} sub-rect uploads into {@link MapAtlasManager},
 * and cleans up all GPU atlas pages on {@link MapTextureManager#resetData}.
 */
@Mixin(MapTextureManager.class)
public abstract class MapTextureManagerMixin {
    @Shadow
    @Final
    private Int2ObjectMap<?> maps;

    @Shadow
    @Final
    private TextureManager textureManager;

    @Inject(
            method = "prepareMapTexture(Lnet/minecraft/world/level/saveddata/maps/MapId;Lnet/minecraft/world/level/saveddata/maps/MapItemSavedData;)Lnet/minecraft/resources/Identifier;",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void borealium$fastPrepareMapTexture(
            MapId mapId,
            MapItemSavedData data,
            CallbackInfoReturnable<Identifier> cir
    ) {
        if (!ItemFrameFastPathConfig.isRuntimeEnabled() || mapId == null || data == null) {
            return;
        }
        int id = mapId.id();
        Object raw = this.maps.get(id);
        if (raw instanceof MapInstanceAccess inst) {
            boolean dataChanged = inst.borealium$getMapData() != data;
            if (dataChanged) {
                inst.borealium$replaceMapData(data);
                MapRenderCache.bumpManagerRevision(id);
                MapAtlasManager.markDirty(id);
            }
            boolean neededUpload = inst.borealium$requiresUpload();
            if (neededUpload) {
                inst.borealium$updateTextureIfNeeded();
            }
            Identifier loc = inst.borealium$getLocation();
            if (ItemFrameFastPathConfig.isMapAtlasEnabled()) {
                MapAtlasManager.ensureUploaded(
                        id,
                        loc,
                        inst.borealium$getDynamicTexture(),
                        this.textureManager,
                        neededUpload || dataChanged
                );
            }
            cir.setReturnValue(loc);
        }
    }

    @Inject(
            method = "prepareMapTexture(Lnet/minecraft/world/level/saveddata/maps/MapId;Lnet/minecraft/world/level/saveddata/maps/MapItemSavedData;)Lnet/minecraft/resources/Identifier;",
            at = @At("RETURN"),
            require = 0
    )
    private void borealium$uploadNewMapToAtlas(
            MapId mapId,
            MapItemSavedData data,
            CallbackInfoReturnable<Identifier> cir
    ) {
        if (!ItemFrameFastPathConfig.isMapAtlasEnabled() || mapId == null) {
            return;
        }
        int id = mapId.id();
        Identifier returnedLoc = cir.getReturnValue();
        if (MapAtlasManager.isMapTileReady(id, returnedLoc)) {
            return;
        }
        Object raw = this.maps.get(id);
        if (raw instanceof MapInstanceAccess inst) {
            MapAtlasManager.ensureUploaded(
                    id,
                    inst.borealium$getLocation(),
                    inst.borealium$getDynamicTexture(),
                    this.textureManager,
                    false
            );
        }
    }

    @Inject(
            method = "update(Lnet/minecraft/world/level/saveddata/maps/MapId;Lnet/minecraft/world/level/saveddata/maps/MapItemSavedData;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void borealium$onMapUpdate(MapId mapId, MapItemSavedData data, CallbackInfo ci) {
        if (mapId == null) {
            return;
        }
        int id = mapId.id();
        MapRenderCache.bumpManagerRevision(id);
        MapAtlasManager.markDirty(id);
        if (data instanceof MapDataRevisionAccess rev) {
            rev.borealium$bumpRevision();
        }
        if (ItemFrameFastPathConfig.isRuntimeEnabled() && data != null) {
            Object raw = this.maps.get(id);
            if (raw instanceof MapInstanceAccess inst) {
                if (inst.borealium$getMapData() != data) {
                    inst.borealium$replaceMapData(data);
                }
                inst.borealium$forceUpload();
                ci.cancel();
            }
        }
    }

    @Inject(method = "resetData()V", at = @At("HEAD"), require = 0)
    private void borealium$onResetData(CallbackInfo ci) {
        MapRenderCache.clearAll();
        MapAtlasManager.resetAll(this.textureManager);
        ItemFrameModelCache.clearCache();
    }
}
