package org.aurora.borealium.mixin.p2hiz;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import net.caffeinemc.mods.sodium.client.render.chunk.DefaultChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderListIterable;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import org.aurora.borealium.gpudriven.GpuDrivenTerrainController;
import org.aurora.borealium.hiz2.SoftwareHiZController;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hooks {@link DefaultChunkRenderer#prepare} HEAD to non-blockingly consume the ready
 * E-core Software Hi-Z visibility bitset and invalidate ONLY {@code RenderRegion} cached
 * {@code MultiDrawBatch} instances whose 256-bit visibility mask changed since the last frame,
 * and applies non-destructive per-section slice-mask culling inside {@code fillCommandBuffer}
 * without pruning {@code SortedRenderLists}.
 */
@Mixin(value = DefaultChunkRenderer.class, remap = false, priority = 900)
public abstract class DefaultChunkRendererP2HiZMixin {

    @Inject(method = "prepare", at = @At("HEAD"), require = 0)
    private void borealium$p2hizConsumeAndDiffRegions(
            ChunkRenderListIterable renderLists,
            CameraTransform camera,
            boolean useTranslucentSorting,
            CallbackInfo ci
    ) {
        // Always invoke even on GPU-driven frames so stale software masks are immediately
        // cleared and previously culled TRANSLUCENT/opaque batches are healed.
        SoftwareHiZController.onPrepareChunkRender(renderLists, camera);
    }

    @ModifyExpressionValue(
            method = "fillCommandBuffer",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/data/SectionRenderDataUnsafe;getSliceMask(J)I"
            ),
            require = 0
    )
    private static int borealium$p2hizFilterSectionMask(
            int originalMask,
            @Local(index = 15) int sectionX,
            @Local(index = 16) int sectionY,
            @Local(index = 17) int sectionZ
    ) {
        if (originalMask == 0 || GpuDrivenTerrainController.isFrameActive() || !SoftwareHiZController.isCullingMaskActive()) {
            return originalMask;
        }
        if (!SoftwareHiZController.isSectionVisible(sectionX, sectionY, sectionZ)) {
            return 0;
        }
        return originalMask;
    }
}
