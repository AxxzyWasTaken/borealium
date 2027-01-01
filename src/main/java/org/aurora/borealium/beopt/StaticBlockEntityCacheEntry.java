package org.aurora.borealium.beopt;

import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Per-{@link net.minecraft.world.level.block.entity.BlockEntity} cached static render state entry
 * with exact dirty-invalidation metadata.
 *
 * <p>Stores the immutable static metadata captured when a chest is closed ({@code openness == 0}),
 * a shulker box is closed ({@code progress == 0}), or a bell is at rest ({@code !shaking}).
 * Dynamic {@code lightCoords} are refreshed in-place on cache hits so torch/sky-light changes
 * reflect on frame 0 with zero heap allocations.</p>
 */
public final class StaticBlockEntityCacheEntry {
    public final int epoch;
    public final Level level;
    public final BlockState blockState;
    public final BlockEntityRenderState renderState;

    // Chest-specific validation fields
    public final boolean isDoubleChest;
    public final boolean xmasTextures;
    public final ChestBlockEntity neighborChest;
    public final BlockState neighborBlockState;

    // Shulker-specific validation field
    public final DyeColor shulkerColor;

    public StaticBlockEntityCacheEntry(
            int epoch,
            Level level,
            BlockState blockState,
            BlockEntityRenderState renderState,
            boolean isDoubleChest,
            boolean xmasTextures,
            ChestBlockEntity neighborChest,
            BlockState neighborBlockState,
            DyeColor shulkerColor
    ) {
        this.epoch = epoch;
        this.level = level;
        this.blockState = blockState;
        this.renderState = renderState;
        this.isDoubleChest = isDoubleChest;
        this.xmasTextures = xmasTextures;
        this.neighborChest = neighborChest;
        this.neighborBlockState = neighborBlockState;
        this.shulkerColor = shulkerColor;
    }

    /**
     * Pure validation predicate for a cached chest render state (unit-testable with arbitrary
     * openness/state/epoch/neighbor values).
     */
    public static boolean isChestCacheValid(
            StaticBlockEntityCacheEntry entry,
            int currentEpoch,
            Level currentLevel,
            BlockState currentBlockState,
            boolean currentXmasTextures,
            float selfOpen0,
            float selfOpen1,
            boolean neighborRemoved,
            Level neighborLevel,
            BlockState currentNeighborBlockState,
            float neighborOpen0,
            float neighborOpen1
    ) {
        if (entry == null
                || entry.epoch != currentEpoch
                || entry.level != currentLevel
                || entry.blockState != currentBlockState
                || entry.xmasTextures != currentXmasTextures) {
            return false;
        }
        if (selfOpen0 != 0.0f || selfOpen1 != 0.0f) {
            return false;
        }
        if (entry.isDoubleChest) {
            if (entry.neighborChest == null
                    || neighborRemoved
                    || neighborLevel != currentLevel
                    || currentNeighborBlockState != entry.neighborBlockState) {
                return false;
            }
            if (neighborOpen0 != 0.0f || neighborOpen1 != 0.0f) {
                return false;
            }
        }
        return true;
    }

    /**
     * Pure validation predicate for a cached shulker box render state.
     */
    public static boolean isShulkerCacheValid(
            StaticBlockEntityCacheEntry entry,
            int currentEpoch,
            Level currentLevel,
            BlockState currentBlockState,
            DyeColor currentColor,
            boolean closedStatus,
            float progress0,
            float progress1
    ) {
        return entry != null
                && entry.epoch == currentEpoch
                && entry.level == currentLevel
                && entry.blockState == currentBlockState
                && entry.shulkerColor == currentColor
                && closedStatus
                && progress0 == 0.0f
                && progress1 == 0.0f;
    }

    /**
     * Pure validation predicate for a cached resting bell render state.
     */
    public static boolean isBellCacheValid(
            StaticBlockEntityCacheEntry entry,
            int currentEpoch,
            Level currentLevel,
            BlockState currentBlockState,
            boolean shaking
    ) {
        return entry != null
                && entry.epoch == currentEpoch
                && entry.level == currentLevel
                && entry.blockState == currentBlockState
                && !shaking;
    }
}
