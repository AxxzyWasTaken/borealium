package org.aurora.borealium.mixin.entities;

import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.aurora.borealium.entities.RenderTypeDrawBatcher;
import org.aurora.borealium.entities.RenderTypeGroupSortAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/**
 * Adds a zero-allocation O(1) state-validated {@link RenderType} draw cache and post-build
 * deterministic pipeline/texture sort to {@code RenderTypeFeatureRenderer$Group} strictly when
 * {@code canReorder == true}.
 *
 * <p>When {@code canReorder == false} (strictly ordered / translucent groups), every hook is
 * a strict no-op so back-to-front translucent ordering is preserved bit-for-bit.</p>
 */
@Mixin(targets = "net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer$Group")
public abstract class RenderTypeFeatureRendererGroupMixin implements RenderTypeGroupSortAccess {
    @Shadow
    @Final
    private boolean canReorder;

    @Shadow
    @Final
    private List<StagedVertexBuffer.Draw> draws;

    @Shadow
    @Final
    private List<PreparedRenderType> drawRenderTypes;

    @Inject(
            method = "getOrAddDraw(Lnet/minecraft/client/renderer/rendertype/RenderType;)Lnet/minecraft/client/renderer/StagedVertexBuffer$Draw;",
            at = @At("HEAD"),
            cancellable = true
    )
    private void borealium$lookupCachedOpaqueDraw(
            RenderType renderType,
            CallbackInfoReturnable<StagedVertexBuffer.Draw> cir
    ) {
        if (!RenderTypeDrawBatcher.canCacheRenderType(this.canReorder, renderType)) {
            // Invalidate the live cache across non-opaque/order-sensitive RenderTypes so our
            // shortcut never bypasses vanilla's RenderType.prepare()/state checks across them.
            if (this.canReorder) {
                RenderTypeDrawBatcher.invalidateLive(this);
            }
            return;
        }
        StagedVertexBuffer.Draw hit = RenderTypeDrawBatcher.lookupLive(this, renderType);
        if (hit != null) {
            cir.setReturnValue(hit);
        }
    }

    @Inject(
            method = "getOrAddDraw(Lnet/minecraft/client/renderer/rendertype/RenderType;)Lnet/minecraft/client/renderer/StagedVertexBuffer$Draw;",
            at = @At("RETURN")
    )
    private void borealium$storeCachedOpaqueDraw(
            RenderType renderType,
            CallbackInfoReturnable<StagedVertexBuffer.Draw> cir
    ) {
        if (!RenderTypeDrawBatcher.canCacheRenderType(this.canReorder, renderType)) {
            return;
        }
        StagedVertexBuffer.Draw draw = cir.getReturnValue();
        if (draw != null) {
            RenderTypeDrawBatcher.storeLive(this, renderType, draw);
        }
    }

    @Override
    public void borealium$sortOpaqueDrawsIfAllowed() {
        RenderTypeDrawBatcher.sortPreparedGroupDraws(this.draws, this.drawRenderTypes, this.canReorder);
    }
}
