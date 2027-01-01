package org.aurora.borealium.beopt;

import net.minecraft.client.renderer.blockentity.BellRenderer;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.ChestRenderer;
import net.minecraft.client.renderer.blockentity.ShulkerBoxRenderer;
import net.minecraft.client.renderer.blockentity.state.BellRenderState;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.blockentity.state.ChestRenderState;
import net.minecraft.client.renderer.blockentity.state.ShulkerBoxRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.CopperChestBlock;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.entity.BellBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.EnderChestBlockEntity;
import net.minecraft.world.level.block.entity.LidBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.entity.TrappedChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.Vec3;

/**
 * Zero-allocation static render-state extraction fast path for closed chests (regular, trapped,
 * ender, copper, single & double), closed shulker boxes, and resting bells.
 *
 * <p>Eliminates per-frame {@link Vec3} view-distance allocations, {@link BlockEntityRenderState}
 * allocations, {@code DoubleBlockCombiner} neighbor chunk/BE lookups, {@code Combiner} /
 * {@code BrightnessCombiner} / lambda allocations, and repeated {@code BlockState} property
 * lookups when the block entity is static and closed, while invalidating on frame 0 the instant
 * a lid opens, a double-chest neighbor opens/breaks, a block state changes, a crumbling overlay
 * appears, or resources reload. Light coordinates are refreshed in-place every frame for 0-frame
 * lighting accuracy.</p>
 */
public final class BlockEntityStateCacheHelper {
    /** Sentinel returned when a block entity is beyond its 64-block view distance. */
    public static final Object CULLED_SENTINEL = new Object();

    /** Sentinel returned when extraction should fall through to vanilla (animating/uncacheable). */
    public static final Object FALLTHROUGH_SENTINEL = new Object();

    private static final double DEFAULT_VIEW_DIST_SQR = 64.0 * 64.0;

    private BlockEntityStateCacheHelper() {}

    /**
     * Zero-allocation equivalent of
     * {@code Vec3.atCenterOf(pos).closerThan(cameraPos, viewDistance)}.
     */
    public static boolean isWithinViewDistance(BlockPos pos, Vec3 cameraPos, double viewDistanceSqr) {
        if (pos == null || cameraPos == null) {
            return true;
        }
        double dx = (pos.getX() + 0.5) - cameraPos.x;
        double dy = (pos.getY() + 0.5) - cameraPos.y;
        double dz = (pos.getZ() + 0.5) - cameraPos.z;
        return (dx * dx + dy * dy + dz * dz) < viewDistanceSqr;
    }

    /**
     * Attempts fast cached extraction for vanilla {@link ChestRenderer},
     * {@link ShulkerBoxRenderer}, and {@link BellRenderer}.
     *
     * @return {@link #CULLED_SENTINEL} if out of range, {@link #FALLTHROUGH_SENTINEL} if the
     *         caller must fall back to vanilla, or a ready-to-submit cached
     *         {@link BlockEntityRenderState}.
     */
    public static Object tryExtractFast(
            BlockEntityRenderer<?, ?> renderer,
            BlockEntity blockEntity,
            Vec3 cameraPos
    ) {
        if (renderer == null || blockEntity == null || cameraPos == null) {
            return FALLTHROUGH_SENTINEL;
        }
        Class<?> rendererClass = renderer.getClass();
        if (rendererClass == ChestRenderer.class) {
            if (!(blockEntity instanceof LidBlockEntity lid)) {
                return FALLTHROUGH_SENTINEL;
            }
            if (!isWithinViewDistance(blockEntity.getBlockPos(), cameraPos, DEFAULT_VIEW_DIST_SQR)) {
                BlockEntityFastPathConfig.recordDistanceFastCulled();
                return CULLED_SENTINEL;
            }
            boolean xmas = (renderer instanceof ChestRendererAccess access)
                    ? access.borealium$isXmasTextures()
                    : ChestRenderer.xmasTextures();
            return tryExtractClosedChest(blockEntity, lid, xmas);
        }
        if (rendererClass == ShulkerBoxRenderer.class) {
            if (!(blockEntity instanceof ShulkerBoxBlockEntity shulker)) {
                return FALLTHROUGH_SENTINEL;
            }
            if (!isWithinViewDistance(blockEntity.getBlockPos(), cameraPos, DEFAULT_VIEW_DIST_SQR)) {
                BlockEntityFastPathConfig.recordDistanceFastCulled();
                return CULLED_SENTINEL;
            }
            return tryExtractClosedShulker(shulker);
        }
        if (rendererClass == BellRenderer.class) {
            if (!(blockEntity instanceof BellBlockEntity bell)) {
                return FALLTHROUGH_SENTINEL;
            }
            if (!isWithinViewDistance(blockEntity.getBlockPos(), cameraPos, DEFAULT_VIEW_DIST_SQR)) {
                BlockEntityFastPathConfig.recordDistanceFastCulled();
                return CULLED_SENTINEL;
            }
            return tryExtractRestingBell(bell);
        }
        return FALLTHROUGH_SENTINEL;
    }

    private static Object tryExtractClosedChest(
            BlockEntity blockEntity,
            LidBlockEntity lid,
            boolean xmasTextures
    ) {
        Level level = blockEntity.getLevel();
        if (level == null || blockEntity.isRemoved()) {
            return FALLTHROUGH_SENTINEL;
        }
        float open0 = lid.getOpenNess(0.0f);
        float open1 = lid.getOpenNess(1.0f);
        if (open0 != 0.0f || open1 != 0.0f) {
            return FALLTHROUGH_SENTINEL;
        }
        if (!(blockEntity instanceof BlockEntityCacheAccess cacheAccess)) {
            return FALLTHROUGH_SENTINEL;
        }

        BlockState blockState = blockEntity.getBlockState();
        int epoch = BlockEntityFastPathConfig.currentEpoch();
        StaticBlockEntityCacheEntry entry = cacheAccess.borealium$getStaticBeCache();

        if (entry != null && entry.renderState instanceof ChestRenderState cachedState) {
            ChestBlockEntity neighbor = entry.neighborChest;
            boolean valid = StaticBlockEntityCacheEntry.isChestCacheValid(
                    entry,
                    epoch,
                    level,
                    blockState,
                    xmasTextures,
                    open0,
                    open1,
                    neighbor == null || neighbor.isRemoved(),
                    neighbor != null ? neighbor.getLevel() : null,
                    neighbor != null ? neighbor.getBlockState() : null,
                    neighbor != null ? neighbor.getOpenNess(0.0f) : 0.0f,
                    neighbor != null ? neighbor.getOpenNess(1.0f) : 0.0f);
            if (valid) {
                int selfLight = LightCoordsUtil.getLightCoords(level, blockEntity.getBlockPos());
                if (entry.isDoubleChest && neighbor != null) {
                    int neighborLight = LightCoordsUtil.getLightCoords(level, neighbor.getBlockPos());
                    cachedState.lightCoords = LightCoordsUtil.max(selfLight, neighborLight);
                } else {
                    cachedState.lightCoords = selfLight;
                }
                BlockEntityFastPathConfig.recordChestStateHit();
                return cachedState;
            }
        }

        // Cache miss on a closed chest: build & cache static ChestRenderState.
        ChestType chestType = blockState.hasProperty(ChestBlock.TYPE)
                ? blockState.getValue(ChestBlock.TYPE)
                : ChestType.SINGLE;
        Direction facing = blockState.getValue(ChestBlock.FACING);
        ChestRenderState.ChestMaterialType material = resolveChestMaterial(blockEntity, blockState, xmasTextures);

        boolean isDouble = chestType != ChestType.SINGLE;
        ChestBlockEntity partnerChest = null;
        BlockState partnerState = null;

        if (isDouble) {
            Block block = blockState.getBlock();
            if (!(block instanceof ChestBlock chestBlock)) {
                return FALLTHROUGH_SENTINEL;
            }
            Direction connectedDir = ChestBlock.getConnectedDirection(blockState);
            BlockPos partnerPos = blockEntity.getBlockPos().relative(connectedDir);
            BlockEntity candidate = level.getBlockEntity(partnerPos);
            if (!(candidate instanceof ChestBlockEntity partner) || partner.isRemoved()) {
                // Neighbor half not loaded yet -> let vanilla combine handle gracefully.
                return FALLTHROUGH_SENTINEL;
            }
            BlockState candidateState = partner.getBlockState();
            if (!chestBlock.chestCanConnectTo(candidateState)
                    || !candidateState.hasProperty(ChestBlock.TYPE)
                    || candidateState.getValue(ChestBlock.TYPE) != chestType.getOpposite()
                    || candidateState.getValue(ChestBlock.FACING) != facing) {
                return FALLTHROUGH_SENTINEL;
            }
            if (partner.getOpenNess(0.0f) != 0.0f || partner.getOpenNess(1.0f) != 0.0f) {
                return FALLTHROUGH_SENTINEL;
            }
            partnerChest = partner;
            partnerState = candidateState;
        }

        ChestRenderState state = new ChestRenderState();
        BlockEntityRenderState.extractBase(blockEntity, state, null);
        state.type = chestType;
        state.facing = facing;
        state.material = material;
        state.open = 0.0f;
        if (isDouble && partnerChest != null) {
            int partnerLight = LightCoordsUtil.getLightCoords(level, partnerChest.getBlockPos());
            state.lightCoords = LightCoordsUtil.max(state.lightCoords, partnerLight);
        }

        cacheAccess.borealium$setStaticBeCache(new StaticBlockEntityCacheEntry(
                epoch,
                level,
                blockState,
                state,
                isDouble,
                xmasTextures,
                partnerChest,
                partnerState,
                null));
        BlockEntityFastPathConfig.recordChestStateMiss();
        return state;
    }

    private static Object tryExtractClosedShulker(ShulkerBoxBlockEntity shulker) {
        Level level = shulker.getLevel();
        if (level == null || shulker.isRemoved()) {
            return FALLTHROUGH_SENTINEL;
        }
        boolean closedStatus = shulker.getAnimationStatus() == ShulkerBoxBlockEntity.AnimationStatus.CLOSED;
        float progress0 = shulker.getProgress(0.0f);
        float progress1 = shulker.getProgress(1.0f);
        if (!closedStatus || progress0 != 0.0f || progress1 != 0.0f) {
            return FALLTHROUGH_SENTINEL;
        }
        if (!(shulker instanceof BlockEntityCacheAccess cacheAccess)) {
            return FALLTHROUGH_SENTINEL;
        }

        BlockState blockState = shulker.getBlockState();
        DyeColor color = shulker.getColor();
        int epoch = BlockEntityFastPathConfig.currentEpoch();
        StaticBlockEntityCacheEntry entry = cacheAccess.borealium$getStaticBeCache();

        if (entry != null && entry.renderState instanceof ShulkerBoxRenderState cachedState
                && StaticBlockEntityCacheEntry.isShulkerCacheValid(
                        entry, epoch, level, blockState, color, true, progress0, progress1)) {
            cachedState.lightCoords = LightCoordsUtil.getLightCoords(level, shulker.getBlockPos());
            BlockEntityFastPathConfig.recordShulkerStateHit();
            return cachedState;
        }

        ShulkerBoxRenderState state = new ShulkerBoxRenderState();
        BlockEntityRenderState.extractBase(shulker, state, null);
        state.direction = blockState.getValueOrElse(ShulkerBoxBlock.FACING, Direction.UP);
        state.color = color;
        state.progress = 0.0f;

        cacheAccess.borealium$setStaticBeCache(new StaticBlockEntityCacheEntry(
                epoch,
                level,
                blockState,
                state,
                false,
                false,
                null,
                null,
                color));
        BlockEntityFastPathConfig.recordShulkerStateMiss();
        return state;
    }

    private static Object tryExtractRestingBell(BellBlockEntity bell) {
        Level level = bell.getLevel();
        if (level == null || bell.isRemoved() || bell.shaking) {
            return FALLTHROUGH_SENTINEL;
        }
        if (!(bell instanceof BlockEntityCacheAccess cacheAccess)) {
            return FALLTHROUGH_SENTINEL;
        }

        BlockState blockState = bell.getBlockState();
        int epoch = BlockEntityFastPathConfig.currentEpoch();
        StaticBlockEntityCacheEntry entry = cacheAccess.borealium$getStaticBeCache();

        if (entry != null && entry.renderState instanceof BellRenderState cachedState
                && StaticBlockEntityCacheEntry.isBellCacheValid(entry, epoch, level, blockState, false)) {
            cachedState.lightCoords = LightCoordsUtil.getLightCoords(level, bell.getBlockPos());
            BlockEntityFastPathConfig.recordBellStateHit();
            return cachedState;
        }

        BellRenderState state = new BellRenderState();
        BlockEntityRenderState.extractBase(bell, state, null);
        state.ticks = 0.0f;
        state.shakeDirection = null;

        cacheAccess.borealium$setStaticBeCache(new StaticBlockEntityCacheEntry(
                epoch,
                level,
                blockState,
                state,
                false,
                false,
                null,
                null,
                null));
        BlockEntityFastPathConfig.recordBellStateMiss();
        return state;
    }

    /**
     * Exact parity with {@code ChestRenderer.getChestMaterial(BlockEntity, boolean)}.
     */
    static ChestRenderState.ChestMaterialType resolveChestMaterial(
            BlockEntity blockEntity,
            BlockState blockState,
            boolean xmasTextures
    ) {
        Block block = blockState.getBlock();
        if (block instanceof CopperChestBlock copperChest) {
            return switch (copperChest.getState()) {
                case UNAFFECTED -> ChestRenderState.ChestMaterialType.COPPER_UNAFFECTED;
                case EXPOSED -> ChestRenderState.ChestMaterialType.COPPER_EXPOSED;
                case WEATHERED -> ChestRenderState.ChestMaterialType.COPPER_WEATHERED;
                case OXIDIZED -> ChestRenderState.ChestMaterialType.COPPER_OXIDIZED;
            };
        }
        if (blockEntity instanceof EnderChestBlockEntity) {
            return ChestRenderState.ChestMaterialType.ENDER_CHEST;
        }
        if (xmasTextures) {
            return ChestRenderState.ChestMaterialType.CHRISTMAS;
        }
        if (blockEntity instanceof TrappedChestBlockEntity) {
            return ChestRenderState.ChestMaterialType.TRAPPED;
        }
        return ChestRenderState.ChestMaterialType.REGULAR;
    }
}
