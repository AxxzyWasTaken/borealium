package org.aurora.borealium.itemframe;

import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.resources.Identifier;

/**
 * Duck interface implemented on {@code net.minecraft.client.renderer.state.MapRenderState}
 * to carry the pre-resolved {@link RenderType} and client-side {@link MapAtlasTile} from
 * {@code MapRenderer#extractRenderState} to {@code MapRenderer#render} with zero per-frame lookups.
 */
public interface MapRenderStateAccess {
    RenderType borealium$getCachedRenderType();

    Identifier borealium$getCachedTextureLocation();

    MapAtlasTile borealium$getAtlasTile();

    void borealium$setCachedRenderInfo(RenderType renderType, Identifier textureLocation, MapAtlasTile atlasTile);
}
