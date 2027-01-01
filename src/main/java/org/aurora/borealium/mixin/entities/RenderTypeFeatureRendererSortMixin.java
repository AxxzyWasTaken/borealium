package org.aurora.borealium.mixin.entities;

import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import org.aurora.borealium.entities.RenderTypeDrawBatcher;
import org.aurora.borealium.entities.RenderTypeGroupSortAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * Triggers opaque-only pipeline/texture draw batch sorting immediately after the newly built
 * {@code RenderTypeFeatureRenderer$Group} is appended to {@code groups}, composing cleanly with
 * {@code p2uma.RenderTypeFeatureRendererMixin}.
 */
@Mixin(RenderTypeFeatureRenderer.class)
public abstract class RenderTypeFeatureRendererSortMixin {
    @Shadow
    @Final
    private List<?> groups;

    @Inject(
            method = "prepareGroup(Lnet/minecraft/client/renderer/feature/FeatureFrameContext;Ljava/util/List;Z)V",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/List;add(Ljava/lang/Object;)Z",
                    shift = At.Shift.AFTER
            )
    )
    private void borealium$sortOpaqueGroupDraws(
            FeatureFrameContext ctx,
            List<?> submits,
            boolean strictlyOrdered,
            CallbackInfo ci
    ) {
        if (this.groups == null || this.groups.isEmpty()) {
            return;
        }
        Object newestGroup = this.groups.get(this.groups.size() - 1);
        RenderTypeDrawBatcher.releaseLiveCache(newestGroup);
        if (strictlyOrdered) {
            return;
        }
        if (newestGroup instanceof RenderTypeGroupSortAccess access) {
            access.borealium$sortOpaqueDrawsIfAllowed();
        }
    }
}
