package org.aurora.borealium.mixin.t3;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.pipeline.BlockRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.material.Material;
import net.caffeinemc.mods.sodium.client.render.model.AbstractBlockRenderContext;
import net.caffeinemc.mods.sodium.client.render.model.MutableQuadViewImpl;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import org.aurora.borealium.mesh.InnerLeafDemotion;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Demotes strictly surrounded interior {@code LeavesBlock}s from {@code CUTOUT} to {@code SOLID}
 * during Sodium chunk meshing so Apple Silicon TBDR hardware HSR can reject occluded forest
 * fragments while preserving outer Fancy leaf silhouettes and non-cube/overlay leaf models.
 *
 * <p>Deliberately leaves {@code ModelBlockRenderer.forceOpaque}'s return value untouched and
 * performs the {@code CUTOUT -> SOLID} layer demotion inside {@code processQuad} only for the
 * first unit-cube face-aligned {@code CUTOUT} quad on each cull face. If either hook fails to
 * apply, no quads are demoted (fail-safe).</p>
 */
@Mixin(value = BlockRenderer.class, remap = false)
public abstract class BlockRendererLeafDemotionMixin extends AbstractBlockRenderContext {

    @Unique
    private boolean borealium$interiorLeafDemoted;

    @Unique
    private int borealium$demotedFaceMask;

    @WrapOperation(
            method = "renderModel",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/block/ModelBlockRenderer;forceOpaque(ZLnet/minecraft/world/level/block/state/BlockState;)Z"
            )
    )
    private boolean borealium$checkInteriorLeafDemotion(
            boolean cutoutLeaves,
            BlockState state,
            Operation<Boolean> original,
            @Local(argsOnly = true, ordinal = 0) BlockPos pos
    ) {
        this.borealium$interiorLeafDemoted = false;
        this.borealium$demotedFaceMask = 0;
        boolean baseForceOpaque = original.call(cutoutLeaves, state);
        if (!baseForceOpaque) {
            this.borealium$interiorLeafDemoted =
                    InnerLeafDemotion.shouldDemoteInteriorLeaf(cutoutLeaves, state, this.slice, pos);
        }
        return baseForceOpaque;
    }

    @WrapOperation(
            method = "processQuad",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/terrain/material/DefaultMaterials;forChunkLayer(Lnet/minecraft/client/renderer/chunk/ChunkSectionLayer;)Lnet/caffeinemc/mods/sodium/client/render/chunk/terrain/material/Material;"
            )
    )
    private Material borealium$demoteUnitCubeLeafQuadToSolid(
            ChunkSectionLayer layer,
            Operation<Material> original,
            @Local(argsOnly = true) MutableQuadViewImpl quad
    ) {
        if (this.borealium$interiorLeafDemoted && layer == ChunkSectionLayer.CUTOUT) {
            Direction cullFace = quad.getCullFace();
            if (cullFace != null) {
                int faceBit = 1 << cullFace.ordinal();
                if ((this.borealium$demotedFaceMask & faceBit) == 0
                        && InnerLeafDemotion.isUnitCubeFaceAlignedQuad(quad, cullFace)) {
                    this.borealium$demotedFaceMask |= faceBit;
                    layer = ChunkSectionLayer.SOLID;
                }
            }
        }
        return original.call(layer);
    }

    @Inject(method = "renderModel", at = @At("RETURN"))
    private void borealium$clearInteriorLeafDemoted(CallbackInfo ci) {
        this.borealium$interiorLeafDemoted = false;
        this.borealium$demotedFaceMask = 0;
    }
}
