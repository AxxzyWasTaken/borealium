package org.aurora.borealium.mixin.renderopt;

import net.minecraft.client.renderer.SubmitNodeCollection;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.phase.FeatureRenderPhase;
import org.aurora.borealium.renderopt.PreparedFrameOitAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.List;
import java.util.Map;

/**
 * Win #1 query mixin on {@code FeatureRenderDispatcher$PreparedFrame} checking whether any
 * {@code oitTranslucent} feature groups exist (mirrors vanilla {@code hasAnyOutline()}).
 */
@Mixin(targets = "net.minecraft.client.renderer.feature.FeatureRenderDispatcher$PreparedFrame", remap = false)
public abstract class PreparedFrameOitMixin implements PreparedFrameOitAccess {

    @Shadow
    private SubmitNodeStorage submitNodeStorage;

    @Shadow
    @Final
    private Map<FeatureRenderPhase<?>, List<?>> groupsByPhase;

    @Override
    public boolean renderopt$hasAnyOitTranslucent() {
        SubmitNodeStorage storage = this.submitNodeStorage;
        if (storage == null) {
            return false;
        }
        for (SubmitNodeCollection col : storage.getSubmitsPerOrder().values()) {
            List<?> groups = this.groupsByPhase.getOrDefault(col.oitTranslucent, List.of());
            if (!groups.isEmpty()) {
                return true;
            }
        }
        return false;
    }
}
