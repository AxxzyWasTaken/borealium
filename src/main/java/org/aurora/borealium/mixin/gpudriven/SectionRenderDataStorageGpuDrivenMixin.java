package org.aurora.borealium.mixin.gpudriven;

import net.caffeinemc.mods.sodium.client.gpu.arena.BufferSegment;
import net.caffeinemc.mods.sodium.client.render.chunk.data.SectionRenderDataStorage;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import org.aurora.borealium.gpudriven.GpuDrivenTerrainController;
import org.aurora.borealium.gpudriven.SectionStorageOwnerAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Incrementally mirrors Sodium section geometry mutations (upload/remesh, removal, arena resize,
 * defragmentation segment move, storage deletion) into Borealium's persistent GPU section metadata
 * SSBO with zero per-frame full-world rebuild.
 */
@Mixin(value = SectionRenderDataStorage.class, remap = false)
public abstract class SectionRenderDataStorageGpuDrivenMixin implements SectionStorageOwnerAccess {
    @Unique
    private RenderRegion gpudriven$region;

    @Unique
    private int gpudriven$passIndex = -1;

    @Override
    public void gpudriven$setOwner(RenderRegion region, int passIndex) {
        this.gpudriven$region = region;
        this.gpudriven$passIndex = passIndex;
    }

    @Override
    public RenderRegion gpudriven$region() {
        return this.gpudriven$region;
    }

    @Override
    public int gpudriven$passIndex() {
        return this.gpudriven$passIndex;
    }

    @Inject(method = "setVertexData", at = @At("TAIL"), require = 0)
    private void gpudriven$onSetVertexData(
            int localSectionIndex,
            BufferSegment allocation,
            int[] vertexCounts,
            CallbackInfo ci
    ) {
        GpuDrivenTerrainController.onSectionVertexDataSet(
                (SectionRenderDataStorage) (Object) this,
                localSectionIndex
        );
    }

    @Inject(method = "removeData(IZZ)V", at = @At("TAIL"), require = 0)
    private void gpudriven$onRemoveData(
            int localSectionIndex,
            boolean removeVertices,
            boolean removeIndices,
            CallbackInfo ci
    ) {
        if (removeVertices) {
            GpuDrivenTerrainController.onSectionRemoved(
                    (SectionRenderDataStorage) (Object) this,
                    localSectionIndex
            );
        }
    }

    @Inject(method = "onBufferResized", at = @At("TAIL"), require = 0)
    private void gpudriven$onBufferResized(CallbackInfo ci) {
        GpuDrivenTerrainController.onStorageBufferResized((SectionRenderDataStorage) (Object) this);
    }

    @Inject(method = "onVertexSegmentChanged", at = @At("TAIL"), require = 0)
    private void gpudriven$onVertexSegmentChanged(int localSectionIndex, CallbackInfo ci) {
        GpuDrivenTerrainController.onStorageVertexSegmentChanged(
                (SectionRenderDataStorage) (Object) this,
                localSectionIndex
        );
    }

    @Inject(method = "delete", at = @At("HEAD"), require = 0)
    private void gpudriven$onDelete(CallbackInfo ci) {
        GpuDrivenTerrainController.onStorageDeleted((SectionRenderDataStorage) (Object) this);
    }
}
