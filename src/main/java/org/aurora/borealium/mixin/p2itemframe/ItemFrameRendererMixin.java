package org.aurora.borealium.mixin.p2itemframe;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.client.renderer.MapRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.block.BlockModelRenderState;
import net.minecraft.client.renderer.block.BlockModelResolver;
import net.minecraft.client.renderer.entity.ItemFrameRenderer;
import net.minecraft.client.renderer.entity.state.ItemFrameRenderState;
import net.minecraft.client.renderer.item.ItemModelResolver;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.phys.Vec3;
import org.aurora.borealium.itemframe.ItemFrameCullMath;
import org.aurora.borealium.itemframe.ItemFrameFastPathConfig;
import org.aurora.borealium.itemframe.ItemFrameFastPathStats;
import org.aurora.borealium.itemframe.ItemFrameModelCache;
import org.aurora.borealium.itemframe.ItemFrameRenderStateAccess;
import org.aurora.borealium.itemframe.MapQuadRendererCache;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Item Frame &amp; Glow Item Frame fast path on MC 26.3:
 * <ol>
 *   <li>Zero-allocation cached {@link Vec3} render offsets for all 6 {@link Direction}s.</li>
 *   <li>Skips wasted {@code filled_map} and empty-stack {@code ItemModelResolver} calls when a
 *       valid map (or empty frame) is rendered.</li>
 *   <li>4-slot cached static item-frame block model ({@code normal/glow x empty/map}) avoiding
 *       per-frame {@code BlockModelSet} lookups, {@code RandomSource} reseeds, and
 *       {@code ObjectArrayList} allocations/copies.</li>
 *   <li>Exact per-camera back-face and solid-backing-wall culling for map faces, invisible frames,
 *       and wooden backing boards.</li>
 * </ol>
 */
@Mixin(ItemFrameRenderer.class)
public abstract class ItemFrameRendererMixin {
    private static final int GLOW_ITEM_LIGHT = 15728880;

    @Shadow
    @Final
    private MapRenderer mapRenderer;

    @Inject(
            method = "getRenderOffset(Lnet/minecraft/client/renderer/entity/state/ItemFrameRenderState;)Lnet/minecraft/world/phys/Vec3;",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void borealium$cachedRenderOffset(
            ItemFrameRenderState state,
            CallbackInfoReturnable<Vec3> cir
    ) {
        if (ItemFrameFastPathConfig.isRuntimeEnabled() && state != null && state.direction != null) {
            cir.setReturnValue(ItemFrameModelCache.getRenderOffset(state.direction));
        }
    }

    @Inject(
            method = "extractRenderState(Lnet/minecraft/world/entity/decoration/ItemFrame;Lnet/minecraft/client/renderer/entity/state/ItemFrameRenderState;F)V",
            at = @At("HEAD"),
            require = 0
    )
    private void borealium$prepareExtractState(
            ItemFrame entity,
            ItemFrameRenderState state,
            float partialTick,
            CallbackInfo ci
    ) {
        if (state instanceof ItemFrameRenderStateAccess access) {
            access.borealium$setCachedFrameModel(null);
            boolean backingSolid = ItemFrameFastPathConfig.isRuntimeEnabled()
                    && entity != null
                    && !entity.isInvisible()
                    && ItemFrameModelCache.isBackingBlockSolid(entity);
            access.borealium$setBackingBlockSolid(backingSolid);
        }
    }

    @WrapOperation(
            method = "extractRenderState(Lnet/minecraft/world/entity/decoration/ItemFrame;Lnet/minecraft/client/renderer/entity/state/ItemFrameRenderState;F)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/item/ItemModelResolver;updateForNonLiving(Lnet/minecraft/client/renderer/item/ItemStackRenderState;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;Lnet/minecraft/world/entity/Entity;)V"
            ),
            require = 0
    )
    private void borealium$skipWastedMapOrEmptyItemResolve(
            ItemModelResolver resolver,
            ItemStackRenderState itemState,
            ItemStack stack,
            ItemDisplayContext displayContext,
            Entity entity,
            Operation<Void> original
    ) {
        if (ItemFrameFastPathConfig.isRuntimeEnabled()) {
            if (stack == null || stack.isEmpty()) {
                if (!itemState.isEmpty()) {
                    itemState.clear();
                }
                return;
            }
            if (entity instanceof ItemFrame frame) {
                MapId mapId = frame.getFramedMapId(stack);
                if (mapId != null && frame.level().getMapData(mapId) != null) {
                    if (!itemState.isEmpty()) {
                        itemState.clear();
                    }
                    return;
                }
            }
        }
        original.call(resolver, itemState, stack, displayContext, entity);
    }

    @WrapOperation(
            method = "extractRenderState(Lnet/minecraft/world/entity/decoration/ItemFrame;Lnet/minecraft/client/renderer/entity/state/ItemFrameRenderState;F)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/block/BlockModelResolver;updateForItemFrame(Lnet/minecraft/client/renderer/block/BlockModelRenderState;ZZ)V"
            ),
            require = 0
    )
    private void borealium$useCachedStaticFrameModel(
            BlockModelResolver resolver,
            BlockModelRenderState frameModel,
            boolean isGlowFrame,
            boolean hasMap,
            Operation<Void> original,
            @Local(argsOnly = true) ItemFrameRenderState state
    ) {
        if (ItemFrameFastPathConfig.isRuntimeEnabled() && state instanceof ItemFrameRenderStateAccess access) {
            ItemFrameModelCache.CachedFrameModel cached =
                    ItemFrameModelCache.getOrResolve(resolver, isGlowFrame, hasMap);
            if (cached != null) {
                access.borealium$setCachedFrameModel(cached);
                if (!frameModel.isEmpty()) {
                    frameModel.clear();
                }
                return;
            }
        }
        original.call(resolver, frameModel, isGlowFrame, hasMap);
    }

    @Inject(
            method = "submit(Lnet/minecraft/client/renderer/entity/state/ItemFrameRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/vertex/PoseStack;pushPose()V",
                    ordinal = 0
            ),
            cancellable = true,
            require = 0
    )
    private void borealium$fastSubmitAndCull(
            ItemFrameRenderState state,
            PoseStack poseStack,
            SubmitNodeCollector collector,
            CameraRenderState cameraRenderState,
            CallbackInfo ci
    ) {
        if (!ItemFrameFastPathConfig.isRuntimeEnabled() || state == null || state.direction == null) {
            return;
        }

        ItemFrameRenderStateAccess access =
                (state instanceof ItemFrameRenderStateAccess a) ? a : null;
        ItemFrameModelCache.CachedFrameModel cachedModel =
                (access != null) ? access.borealium$getCachedFrameModel() : null;
        boolean backingSolid = access != null && access.borealium$isBackingBlockSolid();
        Direction dir = state.direction;
        boolean hasMap = state.mapId != null;
        boolean hasNonMapItem = !hasMap && !state.item.isEmpty();
        boolean hasFrameGeometry = !state.isInvisible && (cachedModel != null || !state.frameModel.isEmpty());

        boolean cullMap = false;
        boolean cullFrame = !hasFrameGeometry;
        Vec3 camPos = (cameraRenderState != null) ? cameraRenderState.pos : null;
        if (camPos != null) {
            if (hasMap) {
                cullMap = ItemFrameCullMath.shouldCullMapFace(
                        dir, state.x, state.y, state.z, camPos.x, camPos.y, camPos.z, state.isInvisible);
            }
            if (!cullFrame) {
                cullFrame = ItemFrameCullMath.shouldCullBackingBoard(
                        dir,
                        state.x,
                        state.y,
                        state.z,
                        camPos.x,
                        camPos.y,
                        camPos.z,
                        state.isInvisible,
                        state.isGlowFrame,
                        state.outlineColor,
                        backingSolid
                );
                if (cullFrame) {
                    ItemFrameFastPathStats.recordBackingBoardCulled();
                }
            }
        }

        boolean drawMap = hasMap && !cullMap;
        boolean drawFrame = !cullFrame;
        if (!drawFrame && !drawMap && !hasNonMapItem) {
            ItemFrameFastPathStats.recordFullFrameCulled(hasMap);
            ci.cancel();
            return;
        }
        if (hasMap && cullMap) {
            ItemFrameFastPathStats.recordMapFaceCulled();
        }

        poseStack.pushPose();
        ItemFrameModelCache.applyFrameTransform(poseStack, dir);

        if (drawFrame) {
            poseStack.pushPose();
            poseStack.translate(-0.5F, -0.5F, -0.5F);
            if (cachedModel != null) {
                cachedModel.submitWithZOffset(
                        poseStack, collector, state.lightCoords, OverlayTexture.NO_OVERLAY, state.outlineColor);
            } else {
                state.frameModel.submitWithZOffset(
                        poseStack, collector, state.lightCoords, OverlayTexture.NO_OVERLAY, state.outlineColor);
            }
            poseStack.popPose();
        }

        if (drawMap) {
            poseStack.translate(0.0F, 0.0F, state.isInvisible ? 0.5F : 0.4375F);
            int rot = (state.rotation % 4) * 2;
            float angle = (rot * 45.0F) + 180.0F;
            if (angle != 360.0F) {
                poseStack.rotateDegrees(Axis.ZP, angle);
            }
            poseStack.scale(0.0078125F, 0.0078125F, 0.0078125F);
            poseStack.translate(-64.0F, -64.0F, -1.0F);
            int light = state.isGlowFrame ? MapQuadRendererCache.GLOW_MAP_LIGHT : state.lightCoords;
            this.mapRenderer.render(state.mapRenderState, poseStack, collector, true, light);
        } else if (hasNonMapItem) {
            poseStack.translate(0.0F, 0.0F, state.isInvisible ? 0.5F : 0.4375F);
            if (state.rotation != 0) {
                poseStack.rotateDegrees(Axis.ZP, state.rotation * 45.0F);
            }
            int light = state.isGlowFrame ? GLOW_ITEM_LIGHT : state.lightCoords;
            poseStack.scale(0.5F, 0.5F, 0.5F);
            state.item.submit(poseStack, collector, light, OverlayTexture.NO_OVERLAY, state.outlineColor);
        }

        poseStack.popPose();
        ci.cancel();
    }
}
