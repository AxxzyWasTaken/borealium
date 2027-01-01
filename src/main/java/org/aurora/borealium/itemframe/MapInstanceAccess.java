package org.aurora.borealium.itemframe;

import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;

/**
 * Duck interface implemented on package-private
 * {@code net.minecraft.client.resources.MapTextureManager$MapInstance} so
 * {@code MapTextureManagerMixin} can execute an O(1), zero-boxing, zero-lambda fast path without
 * touching package-private types directly.
 */
public interface MapInstanceAccess {
    MapItemSavedData borealium$getMapData();

    DynamicTexture borealium$getDynamicTexture();

    Identifier borealium$getLocation();

    boolean borealium$requiresUpload();

    void borealium$replaceMapData(MapItemSavedData data);

    void borealium$updateTextureIfNeeded();

    void borealium$forceUpload();
}
