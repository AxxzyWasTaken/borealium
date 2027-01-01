package org.aurora.borealium.itemframe;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.api.device.GpuDevice;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.Identifier;
import org.aurora.borealium.BorealiumMod;

import java.util.ArrayList;
import java.util.List;

/**
 * Multi-page client-side Map-Art GPU texture atlas manager.
 *
 * <p>Packs up to 256 {@code 128 x 128} maps into each {@code 2048 x 2048} RenderPearl texture page
 * registered under {@code borealium:map_atlas/page_<N>} with a single shared
 * {@code RenderTypes.text(pageId)} instance. Consecutive map quads on a map-art wall collapse from
 * N separate Vulkan draws + descriptor binds into a single batched {@code StagedVertexBuffer.Draw}
 * per atlas page, while keeping vanilla {@code minecraft:map/<id>} textures intact for full mod
 * compatibility.</p>
 */
public final class MapAtlasManager {
    private static final Int2ObjectOpenHashMap<MapAtlasTile> TILES_BY_MAP_ID = new Int2ObjectOpenHashMap<>(64);
    private static final List<PageEntry> PAGES = new ArrayList<>(4);

    private static MapAtlasLayout activeLayout;
    private static int nextLinearSlot;
    private static boolean atlasDisabledByRuntimeError;

    private MapAtlasManager() {}

    /**
     * Ensures {@code mapId} has an assigned atlas tile and that its {@code 128 x 128} pixels are
     * uploaded into the GPU atlas page whenever first seen, marked dirty, or updated.
     */
    public static MapAtlasTile ensureUploaded(
            int mapId,
            Identifier sourceLocation,
            DynamicTexture dynamicTexture,
            TextureManager textureManager,
            boolean forceUpload
    ) {
        if (atlasDisabledByRuntimeError
                || sourceLocation == null
                || dynamicTexture == null
                || textureManager == null) {
            return null;
        }
        MapAtlasTile tile = TILES_BY_MAP_ID.get(mapId);
        if (tile != null && !forceUpload && tile.isReadyForRender(sourceLocation)) {
            return tile;
        }

        NativeImage pixels = dynamicTexture.getPixels();
        if (pixels == null) {
            return null;
        }

        try {
            MapAtlasLayout layout = ensureLayout();
            if (layout == null) {
                return null;
            }
            if (tile == null) {
                tile = allocateTile(mapId, layout, textureManager);
                if (tile == null) {
                    return null;
                }
            }
            if (tile.pageIndex < 0 || tile.pageIndex >= PAGES.size()) {
                return null;
            }
            PageEntry page = PAGES.get(tile.pageIndex);
            if (page == null || !page.texture.isValid()) {
                return null;
            }
            if (page.texture.uploadTile(pixels, tile.destX, tile.destY)) {
                tile.markUploaded(sourceLocation);
                ItemFrameFastPathStats.recordAtlasTileUploaded();
                return tile;
            }
        } catch (Throwable t) {
            atlasDisabledByRuntimeError = true;
            BorealiumMod.LOGGER.warn(
                    "Borealium map atlas disabled after GPU upload error (falling back cleanly to per-map textures): {}",
                    t.toString());
        }
        return null;
    }

    public static MapAtlasTile getTile(int mapId) {
        return TILES_BY_MAP_ID.get(mapId);
    }

    public static boolean isMapTileReady(int mapId, Identifier sourceLocation) {
        if (atlasDisabledByRuntimeError || sourceLocation == null) {
            return true;
        }
        MapAtlasTile tile = TILES_BY_MAP_ID.get(mapId);
        if (tile == null) {
            return activeLayout != null && nextLinearSlot >= activeLayout.maxTotalTiles();
        }
        return tile.isReadyForRender(sourceLocation);
    }

    public static void markDirty(int mapId) {
        MapAtlasTile tile = TILES_BY_MAP_ID.get(mapId);
        if (tile != null) {
            tile.markDirty();
        }
    }

    /**
     * Releases all GPU atlas pages from {@link TextureManager} and resets all tile assignments on
     * world disconnect / {@code MapTextureManager#resetData}.
     */
    public static void resetAll(TextureManager textureManager) {
        if (!PAGES.isEmpty()) {
            for (int i = 0; i < PAGES.size(); i++) {
                PageEntry page = PAGES.get(i);
                if (page != null) {
                    if (textureManager != null) {
                        try {
                            textureManager.release(page.location);
                        } catch (Throwable ignored) {
                            page.texture.close();
                        }
                    } else {
                        page.texture.close();
                    }
                }
            }
            PAGES.clear();
        }
        if (!TILES_BY_MAP_ID.isEmpty()) {
            for (MapAtlasTile tile : TILES_BY_MAP_ID.values()) {
                if (tile != null) {
                    tile.invalidate();
                }
            }
            TILES_BY_MAP_ID.clear();
        }
        activeLayout = null;
        nextLinearSlot = 0;
        atlasDisabledByRuntimeError = false;
    }

    public static int activePageCount() {
        return PAGES.size();
    }

    public static int activeTileCount() {
        return TILES_BY_MAP_ID.size();
    }

    private static MapAtlasLayout ensureLayout() {
        if (activeLayout != null) {
            return activeLayout;
        }
        int maxTex = MapAtlasLayout.PREFERRED_PAGE_SIZE;
        try {
            GpuDevice device = RenderSystem.getDevice();
            if (device != null) {
                DeviceInfo info = device.getDeviceInfo();
                if (info != null && info.limits() != null) {
                    maxTex = info.limits().maxTextureSize();
                }
            }
        } catch (Throwable ignored) {
            // Keep default 2048 if DeviceInfo query is unavailable.
        }
        int pageSize = MapAtlasLayout.selectPageSize(maxTex);
        if (pageSize <= 0) {
            atlasDisabledByRuntimeError = true;
            return null;
        }
        activeLayout = new MapAtlasLayout(pageSize);
        return activeLayout;
    }

    private static MapAtlasTile allocateTile(int mapId, MapAtlasLayout layout, TextureManager textureManager) {
        if (nextLinearSlot >= layout.maxTotalTiles()) {
            // Cap total GPU atlas footprint; excess maps cleanly fall back to vanilla per-map draws.
            return null;
        }
        int slot = nextLinearSlot++;
        int pageIdx = layout.pageIndexForSlot(slot);
        int localSlot = layout.localSlotForSlot(slot);
        int col = layout.colForLocalSlot(localSlot);
        int row = layout.rowForLocalSlot(localSlot);

        while (PAGES.size() <= pageIdx) {
            int newPageIdx = PAGES.size();
            Identifier location = Identifier.fromNamespaceAndPath("borealium", "map_atlas/page_" + newPageIdx);
            MapAtlasPageTexture tex = new MapAtlasPageTexture(newPageIdx, layout.pageSize());
            textureManager.register(location, tex);
            RenderType rt = RenderTypes.text(location);
            PAGES.add(new PageEntry(location, tex, rt));
        }

        PageEntry page = PAGES.get(pageIdx);
        MapAtlasTile tile = new MapAtlasTile(
                mapId,
                pageIdx,
                col,
                row,
                layout.destPixelX(col),
                layout.destPixelY(row),
                layout.u0(col),
                layout.v0(row),
                layout.u1(col),
                layout.v1(row),
                page.renderType
        );
        TILES_BY_MAP_ID.put(mapId, tile);
        return tile;
    }

    private static final class PageEntry {
        final Identifier location;
        final MapAtlasPageTexture texture;
        final RenderType renderType;

        PageEntry(Identifier location, MapAtlasPageTexture texture, RenderType renderType) {
            this.location = location;
            this.texture = texture;
            this.renderType = renderType;
        }
    }
}
