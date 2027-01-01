package org.aurora.borealium.itemframe;

import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.resources.Identifier;

/**
 * Per-map atlas tile descriptor containing its assigned page, sub-rect UV bounds, shared page
 * {@link RenderType}, dirty state, and a 2-slot inline MRU {@code (lightCoords, CustomGeometryRenderer)}
 * cache so repeated frames allocate zero objects.
 */
public final class MapAtlasTile {
    public final int mapId;
    public final int pageIndex;
    public final int col;
    public final int row;
    public final int destX;
    public final int destY;
    public final float u0;
    public final float v0;
    public final float u1;
    public final float v1;
    public final RenderType pageRenderType;

    private volatile Identifier sourceLocation;
    private volatile boolean uploaded;
    private volatile boolean dirty;

    // Render-thread 2-entry inline MRU cache for zero-allocation quad submission.
    private int cachedLight0 = Integer.MIN_VALUE;
    private SubmitNodeCollector.CustomGeometryRenderer cachedRenderer0;
    private int cachedLight1 = Integer.MIN_VALUE;
    private SubmitNodeCollector.CustomGeometryRenderer cachedRenderer1;

    public MapAtlasTile(
            int mapId,
            int pageIndex,
            int col,
            int row,
            int destX,
            int destY,
            float u0,
            float v0,
            float u1,
            float v1,
            RenderType pageRenderType
    ) {
        this.mapId = mapId;
        this.pageIndex = pageIndex;
        this.col = col;
        this.row = row;
        this.destX = destX;
        this.destY = destY;
        this.u0 = u0;
        this.v0 = v0;
        this.u1 = u1;
        this.v1 = v1;
        this.pageRenderType = pageRenderType;
        this.uploaded = false;
        this.dirty = true;
    }

    public boolean isUploaded() {
        return uploaded;
    }

    public boolean isDirty() {
        return dirty;
    }

    public void markDirty() {
        this.dirty = true;
    }

    public void markUploaded(Identifier sourceLocation) {
        this.sourceLocation = sourceLocation;
        this.uploaded = true;
        this.dirty = false;
    }

    public void invalidate() {
        this.uploaded = false;
        this.dirty = true;
        this.sourceLocation = null;
    }

    /**
     * Verifies this tile is uploaded, clean, has a valid page {@link RenderType}, and still
     * corresponds to {@code expectedTexture} (so external mods that swap {@code MapRenderState.texture}
     * never render stale atlas pixels).
     */
    public boolean isReadyForRender(Identifier expectedTexture) {
        return uploaded
                && !dirty
                && pageRenderType != null
                && expectedTexture != null
                && expectedTexture.equals(sourceLocation);
    }

    /**
     * Returns a cached {@link SubmitNodeCollector.CustomGeometryRenderer} for {@code lightCoords}
     * using a 2-slot MRU cache (zero allocations on steady-state map walls and dual-light maps).
     */
    public SubmitNodeCollector.CustomGeometryRenderer getOrCreateQuadRenderer(int lightCoords) {
        if (cachedRenderer0 != null && cachedLight0 == lightCoords) {
            return cachedRenderer0;
        }
        if (cachedRenderer1 != null && cachedLight1 == lightCoords) {
            // Promote slot 1 to slot 0
            int l = cachedLight1;
            SubmitNodeCollector.CustomGeometryRenderer r = cachedRenderer1;
            cachedLight1 = cachedLight0;
            cachedRenderer1 = cachedRenderer0;
            cachedLight0 = l;
            cachedRenderer0 = r;
            return r;
        }
        SubmitNodeCollector.CustomGeometryRenderer created =
                MapQuadRendererCache.createAtlasQuadRenderer(u0, v0, u1, v1, lightCoords);
        cachedLight1 = cachedLight0;
        cachedRenderer1 = cachedRenderer0;
        cachedLight0 = lightCoords;
        cachedRenderer0 = created;
        return created;
    }
}
