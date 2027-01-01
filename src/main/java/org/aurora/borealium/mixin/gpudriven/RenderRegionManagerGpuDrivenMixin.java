package org.aurora.borealium.mixin.gpudriven;

import net.caffeinemc.mods.sodium.client.render.chunk.UniformBufferManager;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.BuilderTaskOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionMeshParts;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegionManager;
import org.aurora.borealium.gpudriven.GpuDrivenTerrainController;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collection;

/**
 * Hands each uploaded {@link BuiltSectionMeshParts}'s verified per-pass tight AABB straight into
 * {@link GpuDrivenTerrainController} immediately before {@code SectionRenderDataStorage.setVertexData},
 * and clears GPU-driven section metadata cleanly whenever Sodium destroys its
 * {@link RenderRegionManager}.
 */
@Mixin(value = RenderRegionManager.class, remap = false)
public abstract class RenderRegionManagerGpuDrivenMixin {
    @Redirect(
            method = "uploadResults(Lnet/caffeinemc/mods/sodium/client/render/chunk/region/RenderRegion;Ljava/util/Collection;Lnet/caffeinemc/mods/sodium/client/render/chunk/UniformBufferManager;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/data/BuiltSectionMeshParts;getVertexSegments()[I"
            ),
            require = 0
    )
    private int[] gpudriven$handoffPendingUploadMesh(BuiltSectionMeshParts instance) {
        GpuDrivenTerrainController.setPendingUploadMesh(instance);
        return instance.getVertexSegments();
    }

    @Inject(
            method = "uploadResults(Lnet/caffeinemc/mods/sodium/client/render/chunk/region/RenderRegion;Ljava/util/Collection;Lnet/caffeinemc/mods/sodium/client/render/chunk/UniformBufferManager;)V",
            at = @At("RETURN"),
            require = 0
    )
    private void gpudriven$clearPendingUploadMesh(
            RenderRegion region,
            Collection<BuilderTaskOutput> results,
            UniformBufferManager uniformBufferManager,
            CallbackInfo ci
    ) {
        GpuDrivenTerrainController.clearPendingUploadMesh();
    }

    @Inject(method = "delete", at = @At("HEAD"), require = 0)
    private void gpudriven$onRegionManagerDelete(CallbackInfo ci) {
        GpuDrivenTerrainController.onWorldUnload();
    }
}
