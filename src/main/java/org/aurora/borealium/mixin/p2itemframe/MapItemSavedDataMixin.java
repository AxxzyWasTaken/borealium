package org.aurora.borealium.mixin.p2itemframe;

import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import org.aurora.borealium.itemframe.MapDataRevisionAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Tracks a monotonic revision counter on {@link MapItemSavedData} bumped on every pixel or
 * decoration mutation so {@code MapRenderCache} invalidates in O(1) without hashing 16 KiB color
 * buffers or iterating decoration maps every frame.
 */
@Mixin(MapItemSavedData.class)
public abstract class MapItemSavedDataMixin implements MapDataRevisionAccess {
    @Unique
    private int borealium$revision = 1;

    @Override
    public int borealium$getRevision() {
        return this.borealium$revision;
    }

    @Override
    public void borealium$bumpRevision() {
        this.borealium$revision++;
    }

    @Inject(method = "setColor(IIB)V", at = @At("TAIL"), require = 0)
    private void borealium$onSetColor(int x, int y, byte color, CallbackInfo ci) {
        this.borealium$revision++;
    }

    @Inject(method = "addClientSideDecorations(Ljava/util/List;)V", at = @At("TAIL"), require = 0)
    private void borealium$onAddClientSideDecorations(java.util.List<?> decorations, CallbackInfo ci) {
        this.borealium$revision++;
    }

    @Inject(method = "removeDecoration(Ljava/lang/String;)V", at = @At("TAIL"), require = 0)
    private void borealium$onRemoveDecoration(String key, CallbackInfo ci) {
        this.borealium$revision++;
    }

    @Inject(
            method = "addDecoration(Lnet/minecraft/core/Holder;Lnet/minecraft/world/level/LevelAccessor;Ljava/lang/String;DDDLnet/minecraft/network/chat/Component;)V",
            at = @At("TAIL"),
            require = 0
    )
    private void borealium$onAddDecoration(CallbackInfo ci) {
        this.borealium$revision++;
    }
}
