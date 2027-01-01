package org.aurora.borealium.itemframe;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.textures.GpuTexture;
import net.minecraft.client.renderer.MapRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.block.BlockModelRenderState;
import net.minecraft.client.renderer.block.BlockModelResolver;
import net.minecraft.client.renderer.entity.ItemFrameRenderer;
import net.minecraft.client.renderer.entity.state.ItemFrameRenderState;
import net.minecraft.client.renderer.state.MapRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.resources.MapTextureManager;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import net.minecraft.world.phys.Vec3;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.compat.BorealiumMixinPlugin;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive unit, compatibility, bytecode-contract, and contrasting-workload stress tests for
 * Borealium Wave 10B: Native Vulkan/UMA Item Frame &amp; Map-Art Fast Path.
 */
class ItemFrameFastPathTest {

    private static final List<String> ALL_ITEMFRAME_MIXINS = List.of(
            "org.aurora.borealium.mixin.p2itemframe.BlockModelResolverAccessor",
            "org.aurora.borealium.mixin.p2itemframe.BlockModelRenderStateAccessor",
            "org.aurora.borealium.mixin.p2itemframe.ItemFrameRenderStateMixin",
            "org.aurora.borealium.mixin.p2itemframe.ItemFrameRendererMixin",
            "org.aurora.borealium.mixin.p2itemframe.MapItemSavedDataMixin",
            "org.aurora.borealium.mixin.p2itemframe.MapRenderStateMixin",
            "org.aurora.borealium.mixin.p2itemframe.MapInstanceMixin",
            "org.aurora.borealium.mixin.p2itemframe.MapTextureManagerMixin",
            "org.aurora.borealium.mixin.p2itemframe.MapRendererMixin"
    );

    @AfterEach
    void cleanup() {
        System.clearProperty(ItemFrameFastPathConfig.PROP_ITEM_FRAME_FAST_PATH);
        System.clearProperty(ItemFrameFastPathConfig.PROP_MAP_ATLAS);
        MapRenderCache.clearAll();
        MapAtlasManager.resetAll(null);
        ItemFrameModelCache.clearCache();
        ItemFrameFastPathStats.resetForTesting();
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
    }

    @Test
    void backFaceCullingMathCoversAllSixDirectionsAndMargins() {
        double fx = 10.5;
        double fy = 64.5;
        double fz = -20.5;

        for (Direction dir : Direction.values()) {
            double nx = dir.getStepX();
            double ny = dir.getStepY();
            double nz = dir.getStepZ();

            // Pick a large orthogonal tangent vector to verify plane-distance invariance at edge angles.
            double tx = (nx == 0.0) ? 50.0 : 0.0;
            double ty = (ny == 0.0) ? -35.0 : 0.0;
            double tz = (nz == 0.0) ? 42.0 : 0.0;

            // 1. Camera strictly in front (+0.5 blocks along normal + large lateral offset)
            assertFalse(ItemFrameCullMath.shouldCullMapFace(
                    dir, fx, fy, fz, fx + nx * 0.5 + tx, fy + ny * 0.5 + ty, fz + nz * 0.5 + tz, false));
            assertFalse(ItemFrameCullMath.shouldCullMapFace(
                    dir, fx, fy, fz, fx + nx * 0.5 + tx, fy + ny * 0.5 + ty, fz + nz * 0.5 + tz, true));
            assertFalse(ItemFrameCullMath.shouldCullBackingBoard(
                    dir, fx, fy, fz, fx + nx * 0.5 + tx, fy + ny * 0.5 + ty, fz + nz * 0.5 + tz,
                    false, false, 0, true));

            // 2. Camera exactly coplanar with frame center (dot == 0.0):
            //    - Visible map sits at +0.039 -> culled!
            //    - Invisible map sits at -0.023 -> NOT culled (camera is still in front of it!).
            //    - Backing board -> NOT culled!
            assertEquals(0.0, ItemFrameCullMath.facingDot(dir, fx, fy, fz, fx + tx, fy + ty, fz + tz), 1e-12);
            assertTrue(ItemFrameCullMath.shouldCullMapFace(
                    dir, fx, fy, fz, fx + tx, fy + ty, fz + tz, false));
            assertFalse(ItemFrameCullMath.shouldCullMapFace(
                    dir, fx, fy, fz, fx + tx, fy + ty, fz + tz, true));
            assertFalse(ItemFrameCullMath.shouldCullBackingBoard(
                    dir, fx, fy, fz, fx + tx, fy + ty, fz + tz, false, false, 0, true));

            // 3. Camera at dot = -0.02 (between frame center and wall plane):
            //    - Visible map culled; invisible map NOT culled (still in front of -0.02336); backing board NOT culled.
            double c2x = fx - nx * 0.02 + tx;
            double c2y = fy - ny * 0.02 + ty;
            double c2z = fz - nz * 0.02 + tz;
            assertTrue(ItemFrameCullMath.shouldCullMapFace(dir, fx, fy, fz, c2x, c2y, c2z, false));
            assertFalse(ItemFrameCullMath.shouldCullMapFace(dir, fx, fy, fz, c2x, c2y, c2z, true));
            assertFalse(ItemFrameCullMath.shouldCullBackingBoard(dir, fx, fy, fz, c2x, c2y, c2z, false, false, 0, true));

            // 4. Camera at dot = -0.03125 (exact backing wall plane):
            //    - Both visible and invisible maps culled; backing board still within 0.0625 margin.
            double c3x = fx - nx * 0.03125 + tx;
            double c3y = fy - ny * 0.03125 + ty;
            double c3z = fz - nz * 0.03125 + tz;
            assertTrue(ItemFrameCullMath.shouldCullMapFace(dir, fx, fy, fz, c3x, c3y, c3z, false));
            assertTrue(ItemFrameCullMath.shouldCullMapFace(dir, fx, fy, fz, c3x, c3y, c3z, true));
            assertFalse(ItemFrameCullMath.shouldCullBackingBoard(dir, fx, fy, fz, c3x, c3y, c3z, false, false, 0, true));

            // 5. Camera at dot = -0.07 (strictly behind regular frame margin 0.0625, within glow margin 0.09375):
            double c4x = fx - nx * 0.07 + tx;
            double c4y = fy - ny * 0.07 + ty;
            double c4z = fz - nz * 0.07 + tz;
            assertTrue(ItemFrameCullMath.shouldCullBackingBoard(dir, fx, fy, fz, c4x, c4y, c4z, false, false, 0, true));
            assertFalse(ItemFrameCullMath.shouldCullBackingBoard(dir, fx, fy, fz, c4x, c4y, c4z, false, true, 0, true));

            // 6. Camera at dot = -0.15 (strictly behind both regular and glow frame margins):
            double c5x = fx - nx * 0.15 + tx;
            double c5y = fy - ny * 0.15 + ty;
            double c5z = fz - nz * 0.15 + tz;
            assertTrue(ItemFrameCullMath.shouldCullBackingBoard(dir, fx, fy, fz, c5x, c5y, c5z, false, false, 0, true));
            assertTrue(ItemFrameCullMath.shouldCullBackingBoard(dir, fx, fy, fz, c5x, c5y, c5z, false, true, 0, true));
            // Non-solid backing (glass/fence/floating) must NEVER cull the wooden backing board:
            assertFalse(ItemFrameCullMath.shouldCullBackingBoard(dir, fx, fy, fz, c5x, c5y, c5z, false, false, 0, false));
            // Glowing outline effect (outlineColor != 0) must NEVER cull the frame model:
            assertFalse(ItemFrameCullMath.shouldCullBackingBoard(dir, fx, fy, fz, c5x, c5y, c5z, false, false, 0xFFFFFF, true));
            // Invisible frame has no backing board -> always culled:
            assertTrue(ItemFrameCullMath.shouldCullBackingBoard(dir, fx, fy, fz, fx + nx * 2.0, fy + ny * 2.0, fz + nz * 2.0, true, false, 0, false));
        }

        // Fail-safe on null direction and non-finite coordinates
        assertFalse(ItemFrameCullMath.shouldCullMapFace(null, 0, 0, 0, 0, 0, -5, false));
        assertFalse(ItemFrameCullMath.shouldCullMapFace(Direction.NORTH, Double.NaN, 0, 0, 0, 0, 5, false));
        assertFalse(ItemFrameCullMath.shouldCullBackingBoard(Direction.SOUTH, 0, 0, 0, 0, 0, Double.NEGATIVE_INFINITY, false, false, 0, true));
    }

    @Test
    void contrastingCameraOscillationAcrossBackFaceBoundaryIsDeterministic() {
        for (Direction dir : Direction.values()) {
            double nx = dir.getStepX();
            double ny = dir.getStepY();
            double nz = dir.getStepZ();
            for (int step = 0; step < 200; step++) {
                double eps = (step % 2 == 0) ? 1.0e-7 : -1.0e-7;
                boolean culled = ItemFrameCullMath.shouldCullMapFace(
                        dir, 0.0, 0.0, 0.0, nx * eps, ny * eps, nz * eps, false);
                assertEquals(eps <= 0.0, culled, "Unexpected cull flip at dir=" + dir + " eps=" + eps);
            }
        }
    }

    @Test
    void staticRenderOffsetAndTransformConstantsMatchVanillaAcrossAllSixDirections() {
        for (Direction dir : Direction.values()) {
            Vec3 offset1 = ItemFrameModelCache.getRenderOffset(dir);
            Vec3 offset2 = ItemFrameModelCache.getRenderOffset(dir);
            assertSame(offset1, offset2, "Cached Vec3 render offset must return exact singleton for " + dir);

            assertEquals((double) (dir.getStepX() * 0.3F), offset1.x, 1e-12);
            assertEquals(-0.25, offset1.y, 1e-12);
            assertEquals((double) (dir.getStepZ() * 0.3F), offset1.z, 1e-12);

            float expectedXRot = dir.getAxis().isHorizontal()
                    ? 0.0F
                    : -90.0F * dir.getAxisDirection().getStep();
            float expectedYRot = dir.getAxis().isHorizontal()
                    ? 180.0F - dir.toYRot()
                    : 180.0F;
            assertEquals(expectedXRot, ItemFrameModelCache.getFrameXRot(dir), 1e-6F);
            assertEquals(expectedYRot, ItemFrameModelCache.getFrameYRot(dir), 1e-6F);
        }

        // Verify all 4 item-frame model variants map to distinct slots 0..3.
        Set<Integer> slots = new HashSet<>();
        slots.add(ItemFrameModelCache.variantSlot(false, false));
        slots.add(ItemFrameModelCache.variantSlot(false, true));
        slots.add(ItemFrameModelCache.variantSlot(true, false));
        slots.add(ItemFrameModelCache.variantSlot(true, true));
        assertEquals(Set.of(0, 1, 2, 3), slots);
    }

    @Test
    void mapRevisionCacheValidationAndThrashInvalidationWorkCleanly() {
        Object dataA = new Object();
        Object dataB = new Object();
        Object spritesA = new Object();
        Object spritesB = new Object();

        assertTrue(MapRenderCache.isEntryValid(dataA, dataA, 1, 1, 0, 0, spritesA, spritesA));
        assertFalse(MapRenderCache.isEntryValid(dataA, dataB, 1, 1, 0, 0, spritesA, spritesA),
                "Swapped MapItemSavedData instance must invalidate cache");
        assertFalse(MapRenderCache.isEntryValid(dataA, dataA, 1, 2, 0, 0, spritesA, spritesA),
                "Incremented data revision must invalidate cache");
        assertFalse(MapRenderCache.isEntryValid(dataA, dataA, 1, 1, 0, 1, spritesA, spritesA),
                "Incremented manager revision must invalidate cache");
        assertFalse(MapRenderCache.isEntryValid(dataA, dataA, 1, 1, 0, 0, spritesA, spritesB),
                "Swapped TextureAtlas on resource reload must invalidate cache");

        // Contrasting worst-case stress: 1,000 maps updated 50 times each
        for (int mapId = 0; mapId < 1000; mapId++) {
            assertEquals(0, MapRenderCache.getManagerRevision(mapId));
            for (int iter = 1; iter <= 50; iter++) {
                assertEquals(iter, MapRenderCache.bumpManagerRevision(mapId));
            }
            assertEquals(50, MapRenderCache.getManagerRevision(mapId));
        }

        MapRenderCache.clearAll();
        assertEquals(0, MapRenderCache.getManagerRevision(0));
        assertEquals(0, MapRenderCache.getManagerRevision(999));
        assertEquals(0, MapRenderCache.cachedEntryCount());
    }

    @Test
    void mapAtlasLayoutPackingAntiBleedUvAndMruTileCacheAreExact() {
        assertEquals(2048, MapAtlasLayout.selectPageSize(16384));
        assertEquals(2048, MapAtlasLayout.selectPageSize(2048));
        assertEquals(1024, MapAtlasLayout.selectPageSize(1024));
        assertEquals(0, MapAtlasLayout.selectPageSize(512));

        MapAtlasLayout layout = new MapAtlasLayout(2048);
        assertEquals(16, layout.tilesPerAxis());
        assertEquals(256, layout.tilesPerPage());
        assertEquals(4096, layout.maxTotalTiles());

        // Verify non-overlapping multi-page slot allocation across 600 maps (3 pages)
        Set<String> seenCoords = new HashSet<>();
        for (int slot = 0; slot < 600; slot++) {
            int page = layout.pageIndexForSlot(slot);
            int local = layout.localSlotForSlot(slot);
            int col = layout.colForLocalSlot(local);
            int row = layout.rowForLocalSlot(local);
            assertEquals(slot / 256, page);
            assertTrue(col >= 0 && col < 16);
            assertTrue(row >= 0 && row < 16);
            assertTrue(seenCoords.add(page + ":" + col + ":" + row), "Duplicate atlas tile at slot " + slot);
        }

        // Verify anti-bleed UV inset maps EVERY 128x128 pixel center to its EXACT integer texel
        // across all 16 columns/rows with zero boundary bleed.
        for (int idx = 0; idx < 16; idx++) {
            float u0 = layout.u0(idx);
            float u1 = layout.u1(idx);
            assertTrue(u0 < u1);
            assertTrue(u0 * 2048.0F > idx * 128.0F, "u0 must stay strictly inside tile start");
            assertTrue(u1 * 2048.0F < (idx + 1) * 128.0F, "u1 must stay strictly inside tile end");

            for (int px = 0; px < 128; px++) {
                float t = (px + 0.5F) / 128.0F;
                float u = u0 + t * (u1 - u0);
                int sampledTexel = (int) Math.floor(u * 2048.0F);
                assertEquals(idx * 128 + px, sampledTexel,
                        "Nearest-neighbor texel mismatch at tile=" + idx + " pixel=" + px);
            }
        }

        // Verify MapAtlasTile lifecycle + 2-slot MRU zero-alloc CustomGeometryRenderer cache
        Identifier mapLoc0 = Identifier.withDefaultNamespace("map/0");
        Identifier mapLoc1 = Identifier.withDefaultNamespace("map/1");
        MapAtlasTile tile = new MapAtlasTile(
                0, 0, 2, 3, 256, 384,
                layout.u0(2), layout.v0(3), layout.u1(2), layout.v1(3),
                null
        );
        assertFalse(tile.isUploaded());
        assertTrue(tile.isDirty());
        assertFalse(tile.isReadyForRender(mapLoc0)); // null RenderType + not uploaded

        tile.markUploaded(mapLoc0);
        assertTrue(tile.isUploaded());
        assertFalse(tile.isDirty());
        assertFalse(tile.isReadyForRender(mapLoc1)); // mismatched texture location never passes

        tile.markDirty();
        assertTrue(tile.isDirty());
        assertFalse(tile.isReadyForRender(mapLoc0));

        SubmitNodeCollector.CustomGeometryRenderer rA = tile.getOrCreateQuadRenderer(0x00F000F0);
        assertSame(rA, tile.getOrCreateQuadRenderer(0x00F000F0), "Slot 0 MRU hit must reuse exact instance");
        SubmitNodeCollector.CustomGeometryRenderer rB = tile.getOrCreateQuadRenderer(MapQuadRendererCache.GLOW_MAP_LIGHT);
        assertNotSame(rA, rB);
        assertSame(rA, tile.getOrCreateQuadRenderer(0x00F000F0), "Slot 1 MRU hit must reuse exact instance");
        assertSame(rB, tile.getOrCreateQuadRenderer(MapQuadRendererCache.GLOW_MAP_LIGHT), "Promoted MRU hit must reuse exact instance");

        // Verify Full-UV cache covers all 256 standard packed lights + glow light with zero allocations
        SubmitNodeCollector.CustomGeometryRenderer glow1 = MapQuadRendererCache.getFullUvRenderer(MapQuadRendererCache.GLOW_MAP_LIGHT);
        SubmitNodeCollector.CustomGeometryRenderer glow2 = MapQuadRendererCache.getFullUvRenderer(MapQuadRendererCache.GLOW_MAP_LIGHT);
        assertSame(glow1, glow2);
        for (int sky = 0; sky < 16; sky++) {
            for (int block = 0; block < 16; block++) {
                int packed = (sky << 20) | (block << 4);
                SubmitNodeCollector.CustomGeometryRenderer first = MapQuadRendererCache.getFullUvRenderer(packed);
                SubmitNodeCollector.CustomGeometryRenderer second = MapQuadRendererCache.getFullUvRenderer(packed);
                assertSame(first, second, "Standard packed light " + packed + " must hit flat cache");
            }
        }
    }

    @Test
    void compatMatrixAndMixinPluginAutoYieldToFastFramerateAndRespectOptOutFlag() {
        // 1. ModCompatMatrix detects all 4 Fast FrameRate mod ID variants (including fastimageframes)
        for (String fastFrId : List.of(
                ModCompatMatrix.MOD_FAST_FRAMERATE,
                ModCompatMatrix.MOD_FAST_FRAMERATE_ALT,
                ModCompatMatrix.MOD_FAST_FRAMERATE_SNAKE,
                ModCompatMatrix.MOD_FAST_IMAGE_FRAMES)) {
            ModCompatMatrix.ModProbe probe = new ModCompatMatrix.ModProbe() {
                @Override
                public boolean isModLoaded(String modId) {
                    return fastFrId.equals(modId);
                }

                @Override
                public Optional<String> getModVersion(String modId) {
                    return fastFrId.equals(modId) ? Optional.of("1.0.0") : Optional.empty();
                }
            };
            ModCompatMatrix matrix = ModCompatMatrix.detect(probe, () -> false);
            assertTrue(matrix.fastFramerateDetected(), "ModCompatMatrix must detect " + fastFrId);
            assertTrue(matrix.companionMods().contains(ModCompatMatrix.MOD_FAST_FRAMERATE));
            assertEquals(Boolean.TRUE, matrix.snapshotMap().get(ModCompatMatrix.MOD_FAST_FRAMERATE));

            // BorealiumMixinPlugin must stand down ALL p2itemframe mixins when Fast FrameRate is loaded
            for (String mixin : ALL_ITEMFRAME_MIXINS) {
                assertFalse(
                        BorealiumMixinPlugin.shouldApplyMixin(mixin, fastFrId::equals),
                        "Mixin must auto-yield when " + fastFrId + " is loaded: " + mixin);
            }
        }

        // 2. Standalone and Polydium+Sodium (without Fast FrameRate) enable all 9 mixins by default
        Set<String> polydiumPack = Set.of("polydium", "sodium", "mixinsquared");
        for (String mixin : ALL_ITEMFRAME_MIXINS) {
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, id -> false),
                    "Mixin must apply standalone by default: " + mixin);
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, polydiumPack::contains),
                    "Mixin must apply alongside Polydium+Sodium by default: " + mixin);
        }

        // 3. Explicit opt-out system property -Dborealium.itemFrameFastPath=false disables all 9 mixins
        System.setProperty(ItemFrameFastPathConfig.PROP_ITEM_FRAME_FAST_PATH, "false");
        assertFalse(ItemFrameFastPathConfig.isEnabledBySystemProperty());
        assertFalse(ItemFrameFastPathConfig.isRuntimeEnabled());
        for (String mixin : ALL_ITEMFRAME_MIXINS) {
            assertFalse(
                    BorealiumMixinPlugin.shouldApplyMixin(mixin, id -> false),
                    "Mixin must stand down when -Dborealium.itemFrameFastPath=false: " + mixin);
        }

        // 4. Clearing property restores default enabled state
        System.clearProperty(ItemFrameFastPathConfig.PROP_ITEM_FRAME_FAST_PATH);
        assertTrue(ItemFrameFastPathConfig.isEnabledBySystemProperty());
        assertTrue(ItemFrameFastPathConfig.isRuntimeEnabled());
        assertTrue(ItemFrameFastPathConfig.isMapAtlasEnabled());
    }

    @Test
    void targetMc263ClassesMethodsAndFieldsExistWithExactSignatures() throws Exception {
        // ItemFrameRenderer hooks
        Method submit = ItemFrameRenderer.class.getDeclaredMethod(
                "submit",
                ItemFrameRenderState.class,
                PoseStack.class,
                SubmitNodeCollector.class,
                CameraRenderState.class
        );
        assertEquals(void.class, submit.getReturnType());

        Method getRenderOffset = ItemFrameRenderer.class.getDeclaredMethod(
                "getRenderOffset",
                ItemFrameRenderState.class
        );
        assertEquals(Vec3.class, getRenderOffset.getReturnType());

        Method extractItemFrame = ItemFrameRenderer.class.getDeclaredMethod(
                "extractRenderState",
                ItemFrame.class,
                ItemFrameRenderState.class,
                float.class
        );
        assertEquals(void.class, extractItemFrame.getReturnType());

        Field mapRendererField = ItemFrameRenderer.class.getDeclaredField("mapRenderer");
        assertEquals(MapRenderer.class, mapRendererField.getType());

        // BlockModelResolver / BlockModelRenderState hooks
        Field modelManagerField = BlockModelResolver.class.getDeclaredField("modelManager");
        assertNotNull(modelManagerField);
        Method updateForItemFrame = BlockModelResolver.class.getDeclaredMethod(
                "updateForItemFrame",
                BlockModelRenderState.class,
                boolean.class,
                boolean.class
        );
        assertEquals(void.class, updateForItemFrame.getReturnType());

        assertNotNull(BlockModelRenderState.class.getDeclaredField("modelParts"));
        assertNotNull(BlockModelRenderState.class.getDeclaredField("transformation"));
        assertNotNull(BlockModelRenderState.class.getDeclaredField("specialRenderer"));
        assertNotNull(BlockModelRenderState.class.getDeclaredField("tintLayers"));
        assertNotNull(BlockModelRenderState.class.getDeclaredField("blockLightCoords"));

        // MapRenderer hooks
        Method mapRender = MapRenderer.class.getDeclaredMethod(
                "render",
                MapRenderState.class,
                PoseStack.class,
                SubmitNodeCollector.class,
                boolean.class,
                int.class
        );
        assertEquals(void.class, mapRender.getReturnType());

        Method mapExtract = MapRenderer.class.getDeclaredMethod(
                "extractRenderState",
                MapId.class,
                MapItemSavedData.class,
                MapRenderState.class
        );
        assertEquals(void.class, mapExtract.getReturnType());
        assertNotNull(MapRenderer.class.getDeclaredField("decorationSprites"));
        assertNotNull(MapRenderer.class.getDeclaredField("mapTextureManager"));

        // MapTextureManager & MapTextureManager$MapInstance hooks
        Method prepareMapTexture = MapTextureManager.class.getDeclaredMethod(
                "prepareMapTexture",
                MapId.class,
                MapItemSavedData.class
        );
        assertEquals(Identifier.class, prepareMapTexture.getReturnType());

        Method updateMap = MapTextureManager.class.getDeclaredMethod(
                "update",
                MapId.class,
                MapItemSavedData.class
        );
        assertEquals(void.class, updateMap.getReturnType());

        Method resetData = MapTextureManager.class.getDeclaredMethod("resetData");
        assertEquals(void.class, resetData.getReturnType());
        assertNotNull(MapTextureManager.class.getDeclaredField("maps"));
        assertNotNull(MapTextureManager.class.getDeclaredField("textureManager"));

        Class<?> mapInstanceClass = Class.forName("net.minecraft.client.resources.MapTextureManager$MapInstance");
        assertNotNull(mapInstanceClass.getDeclaredField("data"));
        assertNotNull(mapInstanceClass.getDeclaredField("texture"));
        assertNotNull(mapInstanceClass.getDeclaredField("requiresUpload"));
        assertNotNull(mapInstanceClass.getDeclaredField("location"));
        assertNotNull(mapInstanceClass.getDeclaredMethod("replaceMapData", MapItemSavedData.class));
        assertNotNull(mapInstanceClass.getDeclaredMethod("updateTextureIfNeeded"));
        assertNotNull(mapInstanceClass.getDeclaredMethod("forceUpload"));

        // MapItemSavedData revision mutation hooks
        assertNotNull(MapItemSavedData.class.getDeclaredMethod("setColor", int.class, int.class, byte.class));
        assertNotNull(MapItemSavedData.class.getDeclaredMethod("addClientSideDecorations", List.class));
        assertNotNull(MapItemSavedData.class.getDeclaredMethod("removeDecoration", String.class));
        assertNotNull(MapItemSavedData.class.getDeclaredMethod(
                "addDecoration",
                Holder.class,
                LevelAccessor.class,
                String.class,
                double.class,
                double.class,
                double.class,
                Component.class
        ));

        // RenderPearl CommandEncoder partial sub-rect upload hook
        Method writeSubRect = CommandEncoder.class.getMethod(
                "writeToTexture",
                GpuTexture.class,
                NativeImage.class,
                int.class,
                int.class,
                int.class,
                int.class
        );
        assertEquals(void.class, writeSubRect.getReturnType());

        // VertexConsumer quad submission method used by MapQuadRendererCache
        assertNotNull(VertexConsumer.class.getMethod(
                "addVertex",
                PoseStack.Pose.class,
                float.class,
                float.class,
                float.class
        ));
    }
}
