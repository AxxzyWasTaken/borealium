package org.aurora.borealium.itemframe;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import it.unimi.dsi.fastutil.ints.IntList;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.block.BlockModelRenderState;
import net.minecraft.client.renderer.block.BlockModelResolver;
import net.minecraft.client.renderer.block.BlockModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.resources.model.ModelManager;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.aurora.borealium.mixin.p2itemframe.BlockModelRenderStateAccessor;
import org.aurora.borealium.mixin.p2itemframe.BlockModelResolverAccessor;
import org.joml.Matrix4fc;

import java.util.List;

/**
 * Static cache for the 4 vanilla item-frame block models ({@code normal/glow x empty/map}),
 * precomputed 6-direction {@link Vec3} render offsets, and precomputed 6-direction frame
 * transforms.
 *
 * <p>Eliminates per-frame {@code new Vec3(...)} allocations (2 per item frame per frame),
 * per-frame {@code BlockModelSet} hash lookups, {@code RandomSource} allocations/reseeds,
 * {@code ObjectArrayList} allocations in both {@code extractRenderState} and {@code submit},
 * and per-frame {@code RenderTypes.entitySolidZOffsetForward} memoization map lookups.</p>
 */
public final class ItemFrameModelCache {
    private static final int DIRECTION_COUNT = Direction.values().length;
    private static final int FRAME_VARIANT_COUNT = 4;

    private static final Vec3[] CACHED_RENDER_OFFSETS = new Vec3[DIRECTION_COUNT];
    private static final double[] COMBINED_TX = new double[DIRECTION_COUNT];
    private static final double[] COMBINED_TY = new double[DIRECTION_COUNT];
    private static final double[] COMBINED_TZ = new double[DIRECTION_COUNT];
    private static final float[] FRAME_X_ROT = new float[DIRECTION_COUNT];
    private static final float[] FRAME_Y_ROT = new float[DIRECTION_COUNT];

    static {
        for (Direction dir : Direction.values()) {
            int ord = dir.ordinal();
            double ox = (double) (dir.getStepX() * 0.3F);
            double oy = -0.25;
            double oz = (double) (dir.getStepZ() * 0.3F);
            CACHED_RENDER_OFFSETS[ord] = new Vec3(ox, oy, oz);
            COMBINED_TX[ord] = dir.getStepX() * 0.46875 - ox;
            COMBINED_TY[ord] = dir.getStepY() * 0.46875 - oy;
            COMBINED_TZ[ord] = dir.getStepZ() * 0.46875 - oz;
            if (dir.getAxis().isHorizontal()) {
                FRAME_X_ROT[ord] = 0.0F;
                FRAME_Y_ROT[ord] = 180.0F - dir.toYRot();
            } else {
                FRAME_X_ROT[ord] = -90.0F * dir.getAxisDirection().getStep();
                FRAME_Y_ROT[ord] = 180.0F;
            }
        }
    }

    private static final ThreadLocal<BlockPos.MutableBlockPos> SCRATCH_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    private static final CachedFrameModel[] SLOTS = new CachedFrameModel[FRAME_VARIANT_COUNT];
    private static BlockModelSet cachedModelSet;
    private static RenderType cachedZOffsetRenderType;
    private static BlockModelRenderState scratchState;

    private ItemFrameModelCache() {}

    /**
     * Returns the constant {@link Vec3} render offset for {@code direction} with zero allocation.
     */
    public static Vec3 getRenderOffset(Direction direction) {
        return CACHED_RENDER_OFFSETS[direction.ordinal()];
    }

    /**
     * Applies the exact vanilla item-frame base translation and facing rotation using precomputed
     * per-{@link Direction} constants (1 combined translate instead of 2 + skips no-op X=0 rot).
     */
    public static void applyFrameTransform(PoseStack poseStack, Direction direction) {
        int ord = direction.ordinal();
        poseStack.translate(COMBINED_TX[ord], COMBINED_TY[ord], COMBINED_TZ[ord]);
        float xRot = FRAME_X_ROT[ord];
        if (xRot != 0.0F) {
            poseStack.rotateDegrees(Axis.XP, xRot);
        }
        float yRot = FRAME_Y_ROT[ord];
        if (yRot != 0.0F) {
            poseStack.rotateDegrees(Axis.YP, yRot);
        }
    }

    public static float getFrameXRot(Direction direction) {
        return FRAME_X_ROT[direction.ordinal()];
    }

    public static float getFrameYRot(Direction direction) {
        return FRAME_Y_ROT[direction.ordinal()];
    }

    /**
     * Zero-allocation check testing whether the block directly behind {@code entity} is a full
     * solid opaque block ({@code BlockState.isSolidRender()}).
     */
    public static boolean isBackingBlockSolid(ItemFrame entity) {
        if (entity == null) {
            return false;
        }
        Level level = entity.level();
        Direction dir = entity.getDirection();
        BlockPos framePos = entity.getPos();
        if (level == null || dir == null || framePos == null) {
            return false;
        }
        BlockPos.MutableBlockPos mutable = SCRATCH_POS.get();
        mutable.set(
                framePos.getX() - dir.getStepX(),
                framePos.getY() - dir.getStepY(),
                framePos.getZ() - dir.getStepZ()
        );
        return level.getBlockState(mutable).isSolidRender();
    }

    /**
     * Resolves and caches the immutable {@link CachedFrameModel} for one of the 4 vanilla item
     * frame variants ({@code isGlowFrame x hasMap}). Automatically invalidates on resource-pack
     * reload when {@link ModelManager#getBlockModelSet()} changes identity.
     *
     * @return cached immutable model, or {@code null} if a custom special renderer or empty model
     *         requires falling back to vanilla {@link BlockModelRenderState}.
     */
    public static CachedFrameModel getOrResolve(
            BlockModelResolver resolver,
            boolean isGlowFrame,
            boolean hasMap
    ) {
        if (!(resolver instanceof BlockModelResolverAccessor accessor)) {
            return null;
        }
        ModelManager modelManager = accessor.borealium$getModelManager();
        if (modelManager == null) {
            return null;
        }
        BlockModelSet currentSet = modelManager.getBlockModelSet();
        if (currentSet == null) {
            return null;
        }
        if (currentSet != cachedModelSet) {
            clearCache();
            cachedModelSet = currentSet;
        }

        int slot = variantSlot(isGlowFrame, hasMap);
        CachedFrameModel existing = SLOTS[slot];
        if (existing != null) {
            ItemFrameFastPathStats.recordFrameModelCacheHit();
            return existing;
        }

        if (scratchState == null) {
            scratchState = new BlockModelRenderState();
        }
        resolver.updateForItemFrame(scratchState, isGlowFrame, hasMap);
        if (!(scratchState instanceof BlockModelRenderStateAccessor stateAcc)) {
            return null;
        }
        if (stateAcc.borealium$getSpecialRenderer() != null) {
            return null;
        }
        List<BlockStateModelPart> parts = stateAcc.borealium$getModelParts();
        if (parts == null || parts.isEmpty()) {
            return null;
        }

        List<BlockStateModelPart> immutableParts = List.copyOf(parts);
        IntList tints = stateAcc.borealium$getTintLayers();
        int[] tintArray = (tints != null && !tints.isEmpty())
                ? tints.toArray(BlockModelRenderState.EMPTY_TINTS)
                : BlockModelRenderState.EMPTY_TINTS;
        Matrix4fc transform = stateAcc.borealium$getTransformation();
        int blockLight = scratchState.blockLightCoords;
        RenderType rt = cachedZOffsetRenderType;
        if (rt == null) {
            rt = RenderTypes.entitySolidZOffsetForward(TextureAtlas.LOCATION_BLOCKS);
            cachedZOffsetRenderType = rt;
        }

        CachedFrameModel resolved = new CachedFrameModel(immutableParts, transform, tintArray, blockLight, rt);
        SLOTS[slot] = resolved;
        scratchState.clear();
        return resolved;
    }

    public static int variantSlot(boolean isGlowFrame, boolean hasMap) {
        return (isGlowFrame ? 2 : 0) | (hasMap ? 1 : 0);
    }

    public static void clearCache() {
        for (int i = 0; i < FRAME_VARIANT_COUNT; i++) {
            SLOTS[i] = null;
        }
        cachedModelSet = null;
        cachedZOffsetRenderType = null;
    }

    /**
     * Immutable snapshot of one of the 4 static item-frame models, submitted directly without
     * copying {@code modelParts} into a fresh {@code ObjectArrayList} per frame.
     */
    public static final class CachedFrameModel {
        private final List<BlockStateModelPart> modelParts;
        private final Matrix4fc transformation;
        private final int[] tintLayers;
        private final int blockLightCoords;
        private final RenderType zOffsetRenderType;

        public CachedFrameModel(
                List<BlockStateModelPart> modelParts,
                Matrix4fc transformation,
                int[] tintLayers,
                int blockLightCoords,
                RenderType zOffsetRenderType
        ) {
            this.modelParts = modelParts;
            this.transformation = transformation;
            this.tintLayers = tintLayers;
            this.blockLightCoords = blockLightCoords;
            this.zOffsetRenderType = zOffsetRenderType;
        }

        public void submitWithZOffset(
                PoseStack poseStack,
                SubmitNodeCollector collector,
                int lightCoords,
                int overlayCoords,
                int outlineColor
        ) {
            int mergedLight = LightCoordsUtil.max(lightCoords, this.blockLightCoords);
            if (this.transformation != null) {
                poseStack.pushPose();
                poseStack.mulPose(this.transformation);
                collector.submitBlockModel(
                        poseStack,
                        this.zOffsetRenderType,
                        this.modelParts,
                        this.tintLayers,
                        mergedLight,
                        overlayCoords,
                        outlineColor
                );
                poseStack.popPose();
            } else {
                collector.submitBlockModel(
                        poseStack,
                        this.zOffsetRenderType,
                        this.modelParts,
                        this.tintLayers,
                        mergedLight,
                        overlayCoords,
                        outlineColor
                );
            }
        }
    }
}
