package org.aurora.borealium.itemframe;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.MapRenderState;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.MapTextureManager;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.world.level.saveddata.maps.MapDecoration;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;

import java.util.ArrayList;
import java.util.List;

/**
 * O(1) primitive-{@code int}-keyed map render-state cache and zero-allocation map rendering fast
 * path for {@code MapRenderer}.
 *
 * <p>Eliminates per-frame {@code MapDecorationRenderState} allocations, {@code TextureAtlas.getSprite}
 * hash lookups, {@code MapTextureManager} boxing/lambda allocations, and {@code RenderTypes.text}
 * memoization map lookups whenever a map's {@code (dataRef, dataRevision, managerRevision, atlasRef)}
 * has not changed.</p>
 */
public final class MapRenderCache {
    private static final MapRenderState.MapDecorationRenderState[] EMPTY_DECORATIONS =
            new MapRenderState.MapDecorationRenderState[0];

    private static final Int2ObjectOpenHashMap<CachedMapEntry> ENTRIES = new Int2ObjectOpenHashMap<>(64);
    private static final Int2IntOpenHashMap MANAGER_REVISIONS = new Int2IntOpenHashMap(64);
    private static final List<MapRenderState.MapDecorationRenderState> SCRATCH_DECORATIONS = new ArrayList<>(8);

    private static Identifier cachedDecoAtlasLocation;
    private static RenderType cachedDecoRenderType;

    static {
        MANAGER_REVISIONS.defaultReturnValue(0);
    }

    private MapRenderCache() {}

    /**
     * Increments the manager-side revision for {@code mapId} (called on {@code MapTextureManager#update}
     * and whenever {@code MapInstance#replaceMapData} swaps the backing {@code MapItemSavedData}).
     */
    public static int bumpManagerRevision(int mapId) {
        int next = MANAGER_REVISIONS.get(mapId) + 1;
        MANAGER_REVISIONS.put(mapId, next);
        return next;
    }

    public static int getManagerRevision(int mapId) {
        return MANAGER_REVISIONS.get(mapId);
    }

    public static void clearAll() {
        ENTRIES.clear();
        MANAGER_REVISIONS.clear();
        SCRATCH_DECORATIONS.clear();
        cachedDecoAtlasLocation = null;
        cachedDecoRenderType = null;
    }

    public static int cachedEntryCount() {
        return ENTRIES.size();
    }

    /**
     * Pure-logic cache validation helper exposed for deterministic unit testing without GPU/atlas
     * bootstrap.
     */
    public static boolean isEntryValid(
            Object cachedDataRef,
            Object currentDataRef,
            int cachedDataRevision,
            int currentDataRevision,
            int cachedManagerRevision,
            int currentManagerRevision,
            Object cachedSpritesRef,
            Object currentSpritesRef
    ) {
        return cachedDataRef == currentDataRef
                && cachedDataRevision == currentDataRevision
                && cachedManagerRevision == currentManagerRevision
                && cachedSpritesRef == currentSpritesRef;
    }

    /**
     * Fast cached replacement for {@code MapRenderer#extractRenderState(MapId, MapItemSavedData, MapRenderState)}.
     */
    public static void extractFast(
            MapTextureManager textureManager,
            TextureAtlas decorationSprites,
            MapId mapId,
            MapItemSavedData data,
            MapRenderState outState
    ) {
        int id = mapId.id();
        int dataRev = (data instanceof MapDataRevisionAccess rev) ? rev.borealium$getRevision() : 0;
        int mgrRev = MANAGER_REVISIONS.get(id);
        boolean atlasEnabled = ItemFrameFastPathConfig.isMapAtlasEnabled();

        CachedMapEntry entry = ENTRIES.get(id);
        if (entry != null
                && isEntryValid(
                        entry.dataRef, data,
                        entry.dataRevision, dataRev,
                        entry.managerRevision, mgrRev,
                        entry.decorationSpritesRef, decorationSprites)) {
            MapAtlasTile tile = entry.atlasTile;
            if (atlasEnabled && (tile == null || !tile.isReadyForRender(entry.textureLocation))) {
                textureManager.prepareMapTexture(mapId, data);
                tile = MapAtlasManager.getTile(id);
                entry.atlasTile = tile;
            }
            applyEntryToState(entry, atlasEnabled ? tile : null, outState);
            ItemFrameFastPathStats.recordMapCacheHit();
            return;
        }

        // Cache miss: prepare texture (uses zero-alloc MapTextureManagerMixin + uploads atlas tile)
        Identifier textureLocation = textureManager.prepareMapTexture(mapId, data);
        MapRenderState.MapDecorationRenderState[] extractedDecos = extractDecorations(decorationSprites, data);
        RenderType renderType = (entry != null && textureLocation.equals(entry.textureLocation) && entry.cachedRenderType != null)
                ? entry.cachedRenderType
                : RenderTypes.text(textureLocation);
        MapAtlasTile tile = atlasEnabled ? MapAtlasManager.getTile(id) : null;

        if (entry == null) {
            entry = new CachedMapEntry();
            ENTRIES.put(id, entry);
        }
        entry.dataRef = data;
        entry.dataRevision = dataRev;
        entry.managerRevision = mgrRev;
        entry.decorationSpritesRef = decorationSprites;
        entry.textureLocation = textureLocation;
        entry.cachedRenderType = renderType;
        entry.atlasTile = tile;
        entry.decorations = extractedDecos;

        applyEntryToState(entry, atlasEnabled ? tile : null, outState);
        ItemFrameFastPathStats.recordMapCacheMiss();
    }

    private static void applyEntryToState(
            CachedMapEntry entry,
            MapAtlasTile tile,
            MapRenderState outState
    ) {
        outState.texture = entry.textureLocation;
        MapRenderState.MapDecorationRenderState[] decos = entry.decorations;
        List<MapRenderState.MapDecorationRenderState> outDecos = outState.decorations;
        if (decos.length == 0) {
            if (!outDecos.isEmpty()) {
                outDecos.clear();
            }
        } else {
            outDecos.clear();
            for (int i = 0; i < decos.length; i++) {
                outDecos.add(decos[i]);
            }
        }
        if (outState instanceof MapRenderStateAccess access) {
            access.borealium$setCachedRenderInfo(entry.cachedRenderType, entry.textureLocation, tile);
        }
    }

    private static MapRenderState.MapDecorationRenderState[] extractDecorations(
            TextureAtlas decorationSprites,
            MapItemSavedData data
    ) {
        SCRATCH_DECORATIONS.clear();
        for (MapDecoration dec : data.getDecorations()) {
            MapRenderState.MapDecorationRenderState st = new MapRenderState.MapDecorationRenderState();
            st.atlasSprite = decorationSprites.getSprite(dec.getSpriteLocation());
            st.x = dec.x();
            st.y = dec.y();
            st.rot = dec.rot();
            st.name = dec.name().orElse(null);
            st.renderOnFrame = dec.renderOnFrame();
            SCRATCH_DECORATIONS.add(st);
        }
        int count = SCRATCH_DECORATIONS.size();
        if (count == 0) {
            return EMPTY_DECORATIONS;
        }
        MapRenderState.MapDecorationRenderState[] arr =
                SCRATCH_DECORATIONS.toArray(new MapRenderState.MapDecorationRenderState[count]);
        SCRATCH_DECORATIONS.clear();
        return arr;
    }

    /**
     * Fast, allocation-minimized map quad + decoration submission matching vanilla
     * {@code MapRenderer#render} bit-for-bit, using the batched {@link MapAtlasTile} page
     * {@link RenderType} when ready and falling back cleanly to per-map cached {@link RenderType}.
     */
    public static void renderFast(
            MapRenderState state,
            PoseStack poseStack,
            SubmitNodeCollector collector,
            boolean inFrame,
            int lightCoords
    ) {
        Identifier texture = state.texture;
        MapRenderStateAccess access = (state instanceof MapRenderStateAccess a) ? a : null;
        MapAtlasTile tile = (access != null && ItemFrameFastPathConfig.isMapAtlasEnabled())
                ? access.borealium$getAtlasTile()
                : null;

        RenderType mapRenderType;
        SubmitNodeCollector.CustomGeometryRenderer quadRenderer;
        if (tile != null && tile.isReadyForRender(texture)) {
            mapRenderType = tile.pageRenderType;
            quadRenderer = tile.getOrCreateQuadRenderer(lightCoords);
        } else {
            if (access != null
                    && access.borealium$getCachedRenderType() != null
                    && texture.equals(access.borealium$getCachedTextureLocation())) {
                mapRenderType = access.borealium$getCachedRenderType();
            } else {
                mapRenderType = RenderTypes.text(texture);
            }
            quadRenderer = MapQuadRendererCache.getFullUvRenderer(lightCoords);
        }

        collector.submitCustomGeometry(poseStack, mapRenderType, quadRenderer);

        List<MapRenderState.MapDecorationRenderState> decorations = state.decorations;
        int count = decorations.size();
        if (count == 0) {
            return;
        }

        int renderedIdx = 0;
        for (int i = 0; i < count; i++) {
            MapRenderState.MapDecorationRenderState dec = decorations.get(i);
            if (inFrame && !dec.renderOnFrame) {
                continue;
            }
            poseStack.pushPose();
            poseStack.translate(dec.x / 2.0F + 64.0F, dec.y / 2.0F + 64.0F, -0.02F);
            poseStack.rotateDegrees(Axis.ZP, (float) (dec.rot * 360) / 16.0F);
            poseStack.scale(4.0F, 4.0F, 3.0F);
            poseStack.translate(-0.125F, 0.125F, 0.0F);
            TextureAtlasSprite sprite = dec.atlasSprite;
            if (sprite != null) {
                float zOffset = renderedIdx * -0.001F;
                RenderType decoRt = resolveDecorationRenderType(sprite.atlasLocation());
                collector.submitCustomGeometry(
                        poseStack,
                        decoRt,
                        new DecorationQuadRenderer(zOffset, sprite, lightCoords)
                );
            }
            poseStack.popPose();
            if (dec.name != null) {
                Font font = Minecraft.getInstance().font;
                float textWidth = (float) font.width(dec.name);
                float textScale = Mth.clamp(25.0F / textWidth, 0.0F, 6.0F / 9.0F);
                poseStack.pushPose();
                poseStack.translate(
                        dec.x / 2.0F + 64.0F - textWidth * textScale / 2.0F,
                        dec.y / 2.0F + 64.0F + 4.0F,
                        -0.025F
                );
                poseStack.scale(textScale, textScale, -1.0F);
                poseStack.translate(0.0F, 0.0F, 0.1F);
                collector.order(1).submitText(
                        poseStack,
                        0.0F,
                        0.0F,
                        dec.name.getVisualOrderText(),
                        false,
                        Font.DisplayMode.NORMAL,
                        lightCoords,
                        -1,
                        Integer.MIN_VALUE,
                        0
                );
                poseStack.popPose();
            }
            renderedIdx++;
        }
    }

    private static RenderType resolveDecorationRenderType(Identifier atlasLocation) {
        if (atlasLocation.equals(cachedDecoAtlasLocation) && cachedDecoRenderType != null) {
            return cachedDecoRenderType;
        }
        RenderType rt = RenderTypes.text(atlasLocation);
        cachedDecoAtlasLocation = atlasLocation;
        cachedDecoRenderType = rt;
        return rt;
    }

    private static final class CachedMapEntry {
        MapItemSavedData dataRef;
        int dataRevision;
        int managerRevision;
        TextureAtlas decorationSpritesRef;
        Identifier textureLocation;
        RenderType cachedRenderType;
        MapAtlasTile atlasTile;
        MapRenderState.MapDecorationRenderState[] decorations = EMPTY_DECORATIONS;
    }

    private static final class DecorationQuadRenderer implements SubmitNodeCollector.CustomGeometryRenderer {
        private final float zOffset;
        private final TextureAtlasSprite sprite;
        private final int lightCoords;

        DecorationQuadRenderer(float zOffset, TextureAtlasSprite sprite, int lightCoords) {
            this.zOffset = zOffset;
            this.sprite = sprite;
            this.lightCoords = lightCoords;
        }

        @Override
        public void render(PoseStack.Pose pose, VertexConsumer consumer) {
            float z = this.zOffset;
            TextureAtlasSprite s = this.sprite;
            int light = this.lightCoords;
            consumer.addVertex(pose, -1.0F, 1.0F, z).setColor(-1).setUv(s.getU0(), s.getV0()).setLight(light);
            consumer.addVertex(pose, 1.0F, 1.0F, z).setColor(-1).setUv(s.getU1(), s.getV0()).setLight(light);
            consumer.addVertex(pose, 1.0F, -1.0F, z).setColor(-1).setUv(s.getU1(), s.getV1()).setLight(light);
            consumer.addVertex(pose, -1.0F, -1.0F, z).setColor(-1).setUv(s.getU0(), s.getV1()).setLight(light);
        }
    }
}
