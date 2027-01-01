package org.aurora.borealium.mixin.p2uma;

import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import org.aurora.borealium.uma2.LinearGroupPreparer;
import org.aurora.borealium.uma2.UmaHardwareGate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.Iterator;
import java.util.List;

/**
 * Fixes vanilla's O(G^2 * D) loop in {@link RenderTypeFeatureRenderer#prepareGroup}: after adding
 * {@code currentGroup} to {@code groups}, vanilla iterates over every previously added group and
 * re-calls {@code stagedVertexBuffer.requestIndexCount(draw)}. Redirecting the outer {@code groups}
 * iterator to yield only the newly added group reduces total work to O(G * D) with identical final
 * state and full compatibility with ImmediatelyFast's {@code Group} mixin.
 */
@Mixin(RenderTypeFeatureRenderer.class)
public abstract class RenderTypeFeatureRendererMixin {
    @Redirect(
            method = "prepareGroup(Lnet/minecraft/client/renderer/feature/FeatureFrameContext;Ljava/util/List;Z)V",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/List;iterator()Ljava/util/Iterator;",
                    ordinal = 0
            )
    )
    private Iterator<?> borealium$iterateOnlyCurrentGroup(List<?> groups) {
        if (!UmaHardwareGate.isPhase2UmaActive()) {
            return groups.iterator();
        }
        return LinearGroupPreparer.singletonLastIterator(groups);
    }
}
