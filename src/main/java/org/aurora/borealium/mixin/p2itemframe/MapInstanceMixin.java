package org.aurora.borealium.mixin.p2itemframe;

import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import org.aurora.borealium.itemframe.MapInstanceAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Exposes package-private {@code MapTextureManager$MapInstance} fields and methods via
 * {@link MapInstanceAccess} so {@code MapTextureManagerMixin} can run a zero-boxing, zero-lambda
 * O(1) lookup path.
 */
@Mixin(targets = "net.minecraft.client.resources.MapTextureManager$MapInstance")
public abstract class MapInstanceMixin implements MapInstanceAccess {
    @Shadow
    private MapItemSavedData data;

    @Shadow
    @Final
    private DynamicTexture texture;

    @Shadow
    private boolean requiresUpload;

    @Shadow
    @Final
    private Identifier location;

    @Shadow
    private void replaceMapData(MapItemSavedData data) {
        throw new AssertionError();
    }

    @Shadow
    private void updateTextureIfNeeded() {
        throw new AssertionError();
    }

    @Shadow
    public void forceUpload() {
        throw new AssertionError();
    }

    @Override
    public MapItemSavedData borealium$getMapData() {
        return this.data;
    }

    @Override
    public DynamicTexture borealium$getDynamicTexture() {
        return this.texture;
    }

    @Override
    public Identifier borealium$getLocation() {
        return this.location;
    }

    @Override
    public boolean borealium$requiresUpload() {
        return this.requiresUpload;
    }

    @Override
    public void borealium$replaceMapData(MapItemSavedData newData) {
        this.replaceMapData(newData);
    }

    @Override
    public void borealium$updateTextureIfNeeded() {
        this.updateTextureIfNeeded();
    }

    @Override
    public void borealium$forceUpload() {
        this.forceUpload();
    }
}
