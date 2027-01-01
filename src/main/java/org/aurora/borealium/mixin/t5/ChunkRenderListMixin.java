package org.aurora.borealium.mixin.t5;

import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.SortItemsProvider;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import org.aurora.borealium.cull.BorealiumCullHooks;
import org.aurora.borealium.cull.ChunkRenderListOrderTracker;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = ChunkRenderList.class, remap = false)
public abstract class ChunkRenderListMixin implements ChunkRenderListOrderTracker {
    @Shadow
    @Final
    private RenderRegion region;

    @Shadow
    private int lastRelativeCameraSectionX;

    @Shadow
    private int lastRelativeCameraSectionY;

    @Shadow
    private int lastRelativeCameraSectionZ;

    @Unique
    private long borealium$lastOrderSig = Long.MIN_VALUE;

    @Unique
    private boolean borealium$clearedInPrepare = false;

    /**
     * When Track 5/6 culling is active inside {@code RenderSectionManager.finalizeRenderLists},
     * defer pre-cull section-set diffing to {@link BorealiumCullHooks} so cached batches are not
     * thrashed when pre-cull count differs from the previous frame's post-cull count.
     * Camera relative-section invalidation is still performed immediately here.
     */
    @Inject(method = "prepareForRender", at = @At("HEAD"), cancellable = true)
    private void borealium$deferSectionSetInvalidation(
            SectionPos cameraPos,
            SortItemsProvider sortItems,
            CallbackInfo ci) {
        if (!BorealiumCullHooks.shouldDeferBatchInvalidation()) {
            this.borealium$clearedInPrepare = false;
            return;
        }
        int relX = Mth.clamp(cameraPos.getX() - this.region.getChunkX(), -1, 8);
        int relY = Mth.clamp(cameraPos.getY() - this.region.getChunkY(), -1, 4);
        int relZ = Mth.clamp(cameraPos.getZ() - this.region.getChunkZ(), -1, 8);
        if (relX != this.lastRelativeCameraSectionX
                || relY != this.lastRelativeCameraSectionY
                || relZ != this.lastRelativeCameraSectionZ) {
            this.region.clearAllCachedBatches();
            this.lastRelativeCameraSectionX = relX;
            this.lastRelativeCameraSectionY = relY;
            this.lastRelativeCameraSectionZ = relZ;
            this.borealium$clearedInPrepare = true;
        } else {
            this.borealium$clearedInPrepare = false;
        }
        ci.cancel();
    }

    @Override
    public long borealium$getLastOrderSig() {
        return this.borealium$lastOrderSig;
    }

    @Override
    public void borealium$setLastOrderSig(long sig) {
        this.borealium$lastOrderSig = sig;
    }

    @Override
    public boolean borealium$wasClearedInPrepare() {
        return this.borealium$clearedInPrepare;
    }

    @Override
    public void borealium$setClearedInPrepare(boolean cleared) {
        this.borealium$clearedInPrepare = cleared;
    }
}
