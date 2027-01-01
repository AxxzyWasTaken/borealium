package org.aurora.borealium.mixin.p2itemframe;

import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.state.MapRenderState;
import net.minecraft.resources.Identifier;
import org.aurora.borealium.itemframe.MapAtlasTile;
import org.aurora.borealium.itemframe.MapRenderStateAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Attaches cached per-map {@link RenderType} and client-side {@link MapAtlasTile} references
 * directly to {@link MapRenderState} with zero per-frame hash lookups.
 */
@Mixin(MapRenderState.class)
public abstract class MapRenderStateMixin implements MapRenderStateAccess {
    @Unique
    private RenderType borealium$cachedRenderType;

    @Unique
    private Identifier borealium$cachedTextureLocation;

    @Unique
    private MapAtlasTile borealium$atlasTile;

    @Override
    public RenderType borealium$getCachedRenderType() {
        return this.borealium$cachedRenderType;
    }

    @Override
    public Identifier borealium$getCachedTextureLocation() {
        return this.borealium$cachedTextureLocation;
    }

    @Override
    public MapAtlasTile borealium$getAtlasTile() {
        return this.borealium$atlasTile;
    }

    @Override
    public void borealium$setCachedRenderInfo(
            RenderType renderType,
            Identifier textureLocation,
            MapAtlasTile atlasTile
    ) {
        this.borealium$cachedRenderType = renderType;
        this.borealium$cachedTextureLocation = textureLocation;
        this.borealium$atlasTile = atlasTile;
    }
}
