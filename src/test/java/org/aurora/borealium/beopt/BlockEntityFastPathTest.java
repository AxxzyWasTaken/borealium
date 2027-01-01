package org.aurora.borealium.beopt;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.blockentity.BellRenderer;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.ChestRenderer;
import net.minecraft.client.renderer.blockentity.ShulkerBoxRenderer;
import net.minecraft.client.renderer.blockentity.state.BellRenderState;
import net.minecraft.client.renderer.blockentity.state.ChestRenderState;
import net.minecraft.client.renderer.blockentity.state.ShulkerBoxRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.EnderChestBlockEntity;
import net.minecraft.world.level.block.entity.TrappedChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.aurora.borealium.compat.BorealiumMixinPlugin;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

final class BlockEntityFastPathTest {

    private static final String MIXIN_BASE = "org.aurora.borealium.mixin";

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @BeforeEach
    void setUp() {
        BlockEntityFastPathConfig.resetDefaultsForTesting();
        BlockEntityFastPathConfig.resetCountersForTesting();
        BlockEntitySubmitCache.clearAll();
    }

    @AfterEach
    void tearDown() {
        BlockEntityFastPathConfig.resetDefaultsForTesting();
        BlockEntityFastPathConfig.resetCountersForTesting();
        BlockEntitySubmitCache.clearAll();
    }

    @Test
    void singleAndDoubleChestCacheValidationInvalidatesOnLidOpenNeighborChangeOrReload() throws Exception {
        int epoch = BlockEntityFastPathConfig.currentEpoch();
        ChestRenderState state = new ChestRenderState();

        // Single closed chest entry
        StaticBlockEntityCacheEntry single = new StaticBlockEntityCacheEntry(
                epoch, null, null, state, false, false, null, null, null);

        assertTrue(StaticBlockEntityCacheEntry.isChestCacheValid(
                single, epoch, null, null, false, 0.0f, 0.0f, true, null, null, 0.0f, 0.0f));
        // Lid begins opening at partialTick 0 or 1 -> immediate frame-0 invalidation
        assertFalse(StaticBlockEntityCacheEntry.isChestCacheValid(
                single, epoch, null, null, false, 0.05f, 0.0f, true, null, null, 0.0f, 0.0f));
        assertFalse(StaticBlockEntityCacheEntry.isChestCacheValid(
                single, epoch, null, null, false, 0.0f, 0.1f, true, null, null, 0.0f, 0.0f));
        // Resource reload epoch bump -> invalid
        assertFalse(StaticBlockEntityCacheEntry.isChestCacheValid(
                single, epoch + 1, null, null, false, 0.0f, 0.0f, true, null, null, 0.0f, 0.0f));
        // Xmas texture flag change -> invalid
        assertFalse(StaticBlockEntityCacheEntry.isChestCacheValid(
                single, epoch, null, null, true, 0.0f, 0.0f, true, null, null, 0.0f, 0.0f));

        // Double chest entry with real ChestBlockEntity partner reference
        BlockState chestState = Blocks.CHEST.defaultBlockState();
        ChestBlockEntity partner = new ChestBlockEntity(BlockPos.ZERO, chestState);
        StaticBlockEntityCacheEntry dbl = new StaticBlockEntityCacheEntry(
                epoch, null, chestState, state, true, false, partner, chestState, null);

        // Both halves closed & present -> valid
        assertTrue(StaticBlockEntityCacheEntry.isChestCacheValid(
                dbl, epoch, null, chestState, false, 0.0f, 0.0f, false, null, chestState, 0.0f, 0.0f));
        // Partner chest opens -> immediate invalidation!
        assertFalse(StaticBlockEntityCacheEntry.isChestCacheValid(
                dbl, epoch, null, chestState, false, 0.0f, 0.0f, false, null, chestState, 0.1f, 0.0f));
        assertFalse(StaticBlockEntityCacheEntry.isChestCacheValid(
                dbl, epoch, null, chestState, false, 0.0f, 0.0f, false, null, chestState, 0.0f, 0.2f));
        // Partner chest broken/removed -> immediate invalidation!
        assertFalse(StaticBlockEntityCacheEntry.isChestCacheValid(
                dbl, epoch, null, chestState, false, 0.0f, 0.0f, true, null, chestState, 0.0f, 0.0f));
        // Partner block state changes -> immediate invalidation!
        assertFalse(StaticBlockEntityCacheEntry.isChestCacheValid(
                dbl, epoch, null, chestState, false, 0.0f, 0.0f, false, null, Blocks.AIR.defaultBlockState(), 0.0f, 0.0f));

        // Verify resolveChestMaterial parity across chest types
        assertEquals(ChestRenderState.ChestMaterialType.REGULAR,
                BlockEntityStateCacheHelper.resolveChestMaterial(partner, chestState, false));
        assertEquals(ChestRenderState.ChestMaterialType.CHRISTMAS,
                BlockEntityStateCacheHelper.resolveChestMaterial(partner, chestState, true));
        TrappedChestBlockEntity trapped = new TrappedChestBlockEntity(BlockPos.ZERO, Blocks.TRAPPED_CHEST.defaultBlockState());
        assertEquals(ChestRenderState.ChestMaterialType.TRAPPED,
                BlockEntityStateCacheHelper.resolveChestMaterial(trapped, Blocks.TRAPPED_CHEST.defaultBlockState(), false));
        EnderChestBlockEntity ender = new EnderChestBlockEntity(BlockPos.ZERO, Blocks.ENDER_CHEST.defaultBlockState());
        assertEquals(ChestRenderState.ChestMaterialType.ENDER_CHEST,
                BlockEntityStateCacheHelper.resolveChestMaterial(ender, Blocks.ENDER_CHEST.defaultBlockState(), true));
    }

    @Test
    void shulkerAndBellCacheValidationInvalidatesOnAnimationColorOrReload() {
        int epoch = BlockEntityFastPathConfig.currentEpoch();

        StaticBlockEntityCacheEntry shulker = new StaticBlockEntityCacheEntry(
                epoch, null, null, new ShulkerBoxRenderState(), false, false, null, null, DyeColor.PURPLE);
        assertTrue(StaticBlockEntityCacheEntry.isShulkerCacheValid(
                shulker, epoch, null, null, DyeColor.PURPLE, true, 0.0f, 0.0f));
        assertFalse(StaticBlockEntityCacheEntry.isShulkerCacheValid(
                shulker, epoch, null, null, DyeColor.PURPLE, false, 0.0f, 0.0f));
        assertFalse(StaticBlockEntityCacheEntry.isShulkerCacheValid(
                shulker, epoch, null, null, DyeColor.PURPLE, true, 0.0f, 0.01f));
        assertFalse(StaticBlockEntityCacheEntry.isShulkerCacheValid(
                shulker, epoch, null, null, DyeColor.RED, true, 0.0f, 0.0f));
        assertFalse(StaticBlockEntityCacheEntry.isShulkerCacheValid(
                shulker, epoch + 1, null, null, DyeColor.PURPLE, true, 0.0f, 0.0f));

        StaticBlockEntityCacheEntry bell = new StaticBlockEntityCacheEntry(
                epoch, null, null, new BellRenderState(), false, false, null, null, null);
        assertTrue(StaticBlockEntityCacheEntry.isBellCacheValid(bell, epoch, null, null, false));
        assertFalse(StaticBlockEntityCacheEntry.isBellCacheValid(bell, epoch, null, null, true));
        assertFalse(StaticBlockEntityCacheEntry.isBellCacheValid(bell, epoch + 1, null, null, false));
    }

    @Test
    void viewDistanceConfigAndSubmitCacheZeroBoxingWorkCorrectly() {
        BlockPos pos = new BlockPos(10, 64, 10);
        double maxDistSqr = 64.0 * 64.0;

        assertTrue(BlockEntityStateCacheHelper.isWithinViewDistance(pos, new Vec3(10.5, 64.5, 74.4), maxDistSqr));
        assertFalse(BlockEntityStateCacheHelper.isWithinViewDistance(pos, new Vec3(10.5, 64.5, 74.5), maxDistSqr));
        assertFalse(BlockEntityStateCacheHelper.isWithinViewDistance(pos, new Vec3(10.5, 64.5, 90.0), maxDistSqr));
        assertTrue(BlockEntityStateCacheHelper.isWithinViewDistance(pos, null, maxDistSqr));

        // Zero-boxing singleton and resting bell singleton
        assertSame(BlockEntitySubmitCache.ZERO_FLOAT, BlockEntitySubmitCache.boxProgressZeroSafe(0.0f));
        assertEquals(0.5f, BlockEntitySubmitCache.boxProgressZeroSafe(0.5f));
        assertNull(BlockEntitySubmitCache.RESTING_BELL_STATE.shakeDirection());
        assertEquals(0.0f, BlockEntitySubmitCache.RESTING_BELL_STATE.ticks());

        // Epoch invalidation & opt-out
        int before = BlockEntityFastPathConfig.currentEpoch();
        int after = BlockEntityFastPathConfig.invalidateAll();
        assertEquals(before + 1, after);

        BlockEntityFastPathConfig.setEnabledForTesting(false);
        assertFalse(BlockEntityFastPathConfig.isEnabled());
        BlockEntityFastPathConfig.setEnabledForTesting(true);
        assertTrue(BlockEntityFastPathConfig.isEnabled());
    }

    @Test
    void mixinPluginAndCompatMatrixAutoYieldBlockEntityFastPathForEveryExternalBeMeshMod() {
        String[] beMixins = {
                MIXIN_BASE + ".p2beopt.BlockEntityCacheSlotMixin",
                MIXIN_BASE + ".p2beopt.BlockEntityRenderDispatcherFastPathMixin",
                MIXIN_BASE + ".p2beopt.ChestRendererFastPathMixin",
                MIXIN_BASE + ".p2beopt.ShulkerBoxRendererFastPathMixin",
                MIXIN_BASE + ".p2beopt.BellRendererFastPathMixin"
        };

        String[] externalBeMods = {
                ModCompatMatrix.MOD_OBE,
                ModCompatMatrix.MOD_BETTER_BLOCK_ENTITIES,
                ModCompatMatrix.MOD_BBE,
                ModCompatMatrix.MOD_ENHANCED_BLOCK_ENTITIES,
                ModCompatMatrix.MOD_EBE,
                ModCompatMatrix.MOD_EBE_RELOADED,
                ModCompatMatrix.MOD_FASTCHEST
        };

        // Active standalone and alongside sodium/polydium/moreculling/entityculling
        Set<String> standalone = Set.of();
        Set<String> safePack = Set.of(
                ModCompatMatrix.MOD_SODIUM,
                ModCompatMatrix.MOD_POLYDIUM,
                ModCompatMatrix.MOD_MORE_CULLING,
                ModCompatMatrix.MOD_ENTITY_CULLING
        );
        for (String mixin : beMixins) {
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, standalone::contains),
                    mixin + " must apply standalone");
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, safePack::contains),
                    mixin + " must apply when no external BE meshing mod is installed");
        }

        // Auto-yield whenever ANY external BE meshing mod is loaded
        for (String modId : externalBeMods) {
            Set<String> loaded = Set.of(modId, ModCompatMatrix.MOD_SODIUM);
            for (String mixin : beMixins) {
                assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, loaded::contains),
                        mixin + " MUST yield when " + modId + " is loaded");
            }
            ModCompatMatrix matrix = ModCompatMatrix.detect(probeOf(loaded), () -> false);
            assertTrue(matrix.externalBlockEntityMeshModDetected(),
                    "ModCompatMatrix must flag external BE mesh mod for " + modId);
            assertTrue(matrix.companionMods().contains(modId));
            assertTrue(matrix.snapshotMap().get(modId));
        }
    }

    @Test
    void mc263BlockEntityTargetMethodsAndFieldsExistWithExactSignatures() throws Exception {
        Method tryExtract = BlockEntityRenderDispatcher.class.getDeclaredMethod(
                "tryExtractRenderState",
                BlockEntity.class,
                float.class,
                ModelFeatureRenderer.CrumblingOverlay.class,
                boolean.class);
        assertNotNull(tryExtract);

        Method reload = BlockEntityRenderDispatcher.class.getDeclaredMethod(
                "onResourceManagerReload",
                ResourceManager.class);
        assertNotNull(reload);

        Method chestSubmit = ChestRenderer.class.getDeclaredMethod(
                "submit",
                ChestRenderState.class,
                PoseStack.class,
                SubmitNodeCollector.class,
                CameraRenderState.class);
        assertNotNull(chestSubmit);

        Field xmas = ChestRenderer.class.getDeclaredField("xmasTextures");
        assertEquals(boolean.class, xmas.getType());

        Method shulkerSubmit = ShulkerBoxRenderer.class.getDeclaredMethod(
                "submit",
                PoseStack.class,
                SubmitNodeCollector.class,
                int.class,
                int.class,
                float.class,
                ModelFeatureRenderer.CrumblingOverlay.class,
                net.minecraft.client.resources.model.sprite.SpriteId.class,
                int.class);
        assertNotNull(shulkerSubmit);

        Class<?> shulkerModelClass = Class.forName(
                "net.minecraft.client.renderer.blockentity.ShulkerBoxRenderer$ShulkerBoxModel");
        assertNotNull(shulkerModelClass.getDeclaredMethod("setupAnim", Float.class));

        Method bellSubmit = BellRenderer.class.getDeclaredMethod(
                "submit",
                BellRenderState.class,
                PoseStack.class,
                SubmitNodeCollector.class,
                CameraRenderState.class);
        assertNotNull(bellSubmit);
        assertNotNull(BellRenderer.BELL_TEXTURE);

        // MC 26.3 renders beds as baked chunk models; BedRenderer no longer exists
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName("net.minecraft.client.renderer.blockentity.BedRenderer"));
    }

    private static ModCompatMatrix.ModProbe probeOf(Set<String> loaded) {
        return new ModCompatMatrix.ModProbe() {
            @Override
            public boolean isModLoaded(String modId) {
                return loaded.contains(modId);
            }

            @Override
            public Optional<String> getModVersion(String modId) {
                return loaded.contains(modId) ? Optional.of("1.0.0") : Optional.empty();
            }
        };
    }
}
