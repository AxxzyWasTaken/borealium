package org.aurora.borealium.beopt;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.object.bell.BellModel;
import net.minecraft.client.model.object.chest.ChestModel;
import net.minecraft.client.renderer.MultiblockChestResources;
import net.minecraft.client.renderer.OrderedSubmitNodeCollector;
import net.minecraft.client.renderer.Sheets;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.blockentity.BellRenderer;
import net.minecraft.client.renderer.blockentity.ChestRenderer;
import net.minecraft.client.renderer.blockentity.state.BellRenderState;
import net.minecraft.client.renderer.blockentity.state.ChestRenderState;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.sprite.SpriteGetter;
import net.minecraft.client.resources.model.sprite.SpriteId;
import net.minecraft.world.level.block.state.properties.ChestType;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Cached {@link RenderType}/{@link TextureAtlasSprite} lookup tables and zero-boxing static
 * model-state submission helpers for {@link ChestRenderer}, {@code ShulkerBoxRenderer}, and
 * {@link BellRenderer}.
 *
 * <p>Eliminates per-frame {@code Float.valueOf(0.0f)} boxing on closed chests/shulker boxes,
 * {@code new BellModel.State(ticks, null)} allocation on resting bells, {@code Sheets.chooseSprite}
 * switches, {@code spriteId.renderType(model.renderType())} memo-map lookups, and
 * {@code sprites.get(spriteId)} atlas map lookups.</p>
 */
public final class BlockEntitySubmitCache {
    /** Shared boxed zero float to avoid heap boxing for closed chests and shulker boxes. */
    public static final Float ZERO_FLOAT = 0.0f;

    /** Shared immutable resting bell animation state when {@code shakeDirection == null}. */
    public static final BellModel.State RESTING_BELL_STATE = new BellModel.State(0.0f, null);

    private static final int CHEST_MATERIAL_COUNT = ChestRenderState.ChestMaterialType.values().length;
    private static final int CHEST_TYPE_COUNT = ChestType.values().length;
    private static final int CHEST_SLOT_COUNT = CHEST_MATERIAL_COUNT * CHEST_TYPE_COUNT;

    public static final class CachedRenderBinding {
        public final RenderType renderType;
        public final TextureAtlasSprite sprite;

        public CachedRenderBinding(RenderType renderType, TextureAtlasSprite sprite) {
            this.renderType = renderType;
            this.sprite = sprite;
        }
    }

    private static int cachedEpoch = -1;
    private static SpriteGetter cachedSpriteGetter;
    private static final CachedRenderBinding[] CHEST_BINDINGS = new CachedRenderBinding[CHEST_SLOT_COUNT];
    private static final Map<SpriteId, CachedRenderBinding> SHULKER_BINDINGS = new HashMap<>(24);
    private static CachedRenderBinding bellBinding;

    private BlockEntitySubmitCache() {}

    public static synchronized void clearAll() {
        cachedEpoch = -1;
        cachedSpriteGetter = null;
        Arrays.fill(CHEST_BINDINGS, null);
        SHULKER_BINDINGS.clear();
        bellBinding = null;
    }

    private static void ensureValidCache(SpriteGetter sprites) {
        int epoch = BlockEntityFastPathConfig.currentEpoch();
        if (epoch != cachedEpoch || sprites != cachedSpriteGetter) {
            cachedEpoch = epoch;
            cachedSpriteGetter = sprites;
            Arrays.fill(CHEST_BINDINGS, null);
            SHULKER_BINDINGS.clear();
            bellBinding = null;
        }
    }

    /**
     * Fast path for {@code ChestRenderer.submit(ChestRenderState, PoseStack, SubmitNodeCollector, CameraRenderState)}.
     */
    public static void submitChestFast(
            MultiblockChestResources<ChestModel> models,
            SpriteGetter sprites,
            ChestRenderState state,
            PoseStack poseStack,
            SubmitNodeCollector collector
    ) {
        poseStack.pushPose();
        poseStack.mulPose(ChestRenderer.modelTransformation(state.facing));

        Float easedOpenObj;
        float rawOpen = state.open;
        if (rawOpen == 0.0f) {
            easedOpenObj = ZERO_FLOAT;
        } else {
            float inv = 1.0f - rawOpen;
            easedOpenObj = 1.0f - inv * inv * inv;
        }

        ChestModel model = models.select(state.type);
        CachedRenderBinding binding = getOrResolveChestBinding(state.material, state.type, model, sprites);

        collector.submitModel(
                model,
                easedOpenObj,
                poseStack,
                binding.renderType,
                state.lightCoords,
                OverlayTexture.NO_OVERLAY,
                -1,
                binding.sprite,
                0);

        if (state.breakProgress != null) {
            collector.order(1).submitCrumblingOverlay(
                    model,
                    easedOpenObj,
                    poseStack,
                    binding.renderType,
                    state.lightCoords,
                    OverlayTexture.NO_OVERLAY,
                    -1,
                    state.breakProgress);
        }
        poseStack.popPose();
    }

    /**
     * Fast path for {@code ShulkerBoxRenderer.submit} model submission, replacing per-frame
     * {@code SpriteId.renderType} + {@code SpriteGetter.get} + {@code Float.valueOf(0f)}.
     */
    public static <S> void submitShulkerModelFast(
            OrderedSubmitNodeCollector collector,
            Model<S> model,
            S animState,
            PoseStack poseStack,
            int lightCoords,
            int overlayCoords,
            int tintedColor,
            SpriteId spriteId,
            SpriteGetter sprites,
            int outlineColor
    ) {
        CachedRenderBinding binding = getOrResolveShulkerBinding(spriteId, model, sprites);
        collector.submitModel(
                model,
                animState,
                poseStack,
                binding.renderType,
                lightCoords,
                overlayCoords,
                tintedColor,
                binding.sprite,
                outlineColor);
    }

    /**
     * Fast path for {@code BellRenderer.submit(BellRenderState, PoseStack, SubmitNodeCollector, CameraRenderState)}.
     */
    public static void submitBellFast(
            BellModel model,
            SpriteGetter sprites,
            BellRenderState state,
            PoseStack poseStack,
            SubmitNodeCollector collector
    ) {
        BellModel.State modelState = (state.shakeDirection == null)
                ? RESTING_BELL_STATE
                : new BellModel.State(state.ticks, state.shakeDirection);

        CachedRenderBinding binding = getOrResolveBellBinding(model, sprites);
        collector.submitModel(
                model,
                modelState,
                poseStack,
                binding.renderType,
                state.lightCoords,
                OverlayTexture.NO_OVERLAY,
                -1,
                binding.sprite,
                0);

        if (state.breakProgress != null) {
            collector.order(1).submitCrumblingOverlay(
                    model,
                    modelState,
                    poseStack,
                    binding.renderType,
                    state.lightCoords,
                    OverlayTexture.NO_OVERLAY,
                    -1,
                    state.breakProgress);
        }
    }

    /**
     * Returns shared {@link #ZERO_FLOAT} for {@code 0.0f}, avoiding heap boxing.
     */
    public static Float boxProgressZeroSafe(float value) {
        return value == 0.0f ? ZERO_FLOAT : Float.valueOf(value);
    }

    private static synchronized CachedRenderBinding getOrResolveChestBinding(
            ChestRenderState.ChestMaterialType material,
            ChestType type,
            ChestModel model,
            SpriteGetter sprites
    ) {
        ensureValidCache(sprites);
        int slot = material.ordinal() * CHEST_TYPE_COUNT + type.ordinal();
        CachedRenderBinding binding = CHEST_BINDINGS[slot];
        if (binding != null) {
            BlockEntityFastPathConfig.recordSubmitCacheHit();
            return binding;
        }
        SpriteId spriteId = Sheets.chooseSprite(material, type);
        RenderType renderType = spriteId.renderType(model.renderType());
        TextureAtlasSprite sprite = sprites.get(spriteId);
        binding = new CachedRenderBinding(renderType, sprite);
        CHEST_BINDINGS[slot] = binding;
        BlockEntityFastPathConfig.recordSubmitCacheMiss();
        return binding;
    }

    private static synchronized CachedRenderBinding getOrResolveShulkerBinding(
            SpriteId spriteId,
            Model<?> model,
            SpriteGetter sprites
    ) {
        ensureValidCache(sprites);
        CachedRenderBinding binding = SHULKER_BINDINGS.get(spriteId);
        if (binding != null) {
            BlockEntityFastPathConfig.recordSubmitCacheHit();
            return binding;
        }
        RenderType renderType = spriteId.renderType(model.renderType());
        TextureAtlasSprite sprite = sprites.get(spriteId);
        binding = new CachedRenderBinding(renderType, sprite);
        SHULKER_BINDINGS.put(spriteId, binding);
        BlockEntityFastPathConfig.recordSubmitCacheMiss();
        return binding;
    }

    private static synchronized CachedRenderBinding getOrResolveBellBinding(
            BellModel model,
            SpriteGetter sprites
    ) {
        ensureValidCache(sprites);
        if (bellBinding != null) {
            BlockEntityFastPathConfig.recordSubmitCacheHit();
            return bellBinding;
        }
        RenderType renderType = BellRenderer.BELL_TEXTURE.renderType(model.renderType());
        TextureAtlasSprite sprite = sprites.get(BellRenderer.BELL_TEXTURE);
        bellBinding = new CachedRenderBinding(renderType, sprite);
        BlockEntityFastPathConfig.recordSubmitCacheMiss();
        return bellBinding;
    }
}
