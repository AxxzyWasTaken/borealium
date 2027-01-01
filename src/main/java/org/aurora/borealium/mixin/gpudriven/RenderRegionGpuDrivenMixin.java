package org.aurora.borealium.mixin.gpudriven;

import net.caffeinemc.mods.sodium.client.render.chunk.data.SectionRenderDataStorage;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import org.aurora.borealium.gpudriven.GpuDrivenTerrainController;
import org.aurora.borealium.gpudriven.RegionSlotAccess;
import org.aurora.borealium.gpudriven.SectionStorageOwnerAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Associates each Sodium {@link RenderRegion} with a dense GPU region slot index and tags newly
 * created non-translucent {@link SectionRenderDataStorage} instances with their owning region and
 * pass index for O(1) incremental metadata tracking.
 */
@Mixin(value = RenderRegion.class, remap = false)
public abstract class RenderRegionGpuDrivenMixin implements RegionSlotAccess {
    @Unique
    private int gpudriven$slot = -1;

    @Override
    public int gpudriven$getSlot() {
        return this.gpudriven$slot;
    }

    @Override
    public void gpudriven$setSlot(int slot) {
        this.gpudriven$slot = slot;
    }

    @Inject(method = "createStorage", at = @At("RETURN"), require = 0)
    private void gpudriven$tagCreatedStorage(
            TerrainRenderPass pass,
            CallbackInfoReturnable<SectionRenderDataStorage> cir
    ) {
        SectionRenderDataStorage storage = cir.getReturnValue();
        if (storage != null && pass != null && !pass.isTranslucent()) {
            int passIndex = DefaultTerrainRenderPasses.getPassIndex(pass);
            if ((passIndex & ~1) == 0) {
                ((SectionStorageOwnerAccess) (Object) storage).gpudriven$setOwner(
                        (RenderRegion) (Object) this,
                        passIndex
                );
            }
        }
    }

    @Inject(method = "delete", at = @At("HEAD"), require = 0)
    private void gpudriven$onRegionDelete(CallbackInfo ci) {
        GpuDrivenTerrainController.onRegionDeleted((RenderRegion) (Object) this);
    }
}
