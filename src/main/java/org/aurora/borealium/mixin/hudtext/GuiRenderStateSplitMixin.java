package org.aurora.borealium.mixin.hudtext;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import org.aurora.borealium.hudtext.GuiRenderStateSplitAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;
import java.util.function.Consumer;

/**
 * Exposes stratum-boundary splitting on {@link GuiRenderState} via {@link GuiRenderStateSplitAccess}
 * without referencing package-private {@code GuiRenderState$Node}.
 *
 * <p>Automatically stands down in {@code BorealiumMixinPlugin} when {@code gnetum} or
 * {@code exordium} is installed.</p>
 */
@Mixin(value = GuiRenderState.class, remap = false)
public abstract class GuiRenderStateSplitMixin implements GuiRenderStateSplitAccess {
    @Shadow
    @Final
    private List<?> strata;

    @Shadow
    public abstract void forEachElement(
            Consumer<GuiElementRenderState> consumer,
            GuiRenderState.TraverseRange range
    );

    @Unique
    private int borealium$splitStratum = -1;

    @Unique
    private Runnable borealium$onSplitBoundary;

    @Unique
    private boolean borealium$splitFired;

    @Unique
    private boolean borealium$sawAnyStratumVisit;

    @Override
    public int borealium$currentStratumIndex() {
        return Math.max(0, this.strata.size() - 1);
    }

    @Override
    public boolean borealium$forEachBeforeBlurWithSplit(
            int splitStratum,
            Consumer<GuiElementRenderState> elementConsumer,
            Runnable onSplitBoundary
    ) {
        int clampedSplit = Math.max(0, splitStratum);
        int strataCount = this.strata.size();
        this.borealium$splitStratum = clampedSplit;
        this.borealium$onSplitBoundary = onSplitBoundary;
        this.borealium$splitFired = false;
        this.borealium$sawAnyStratumVisit = false;
        try {
            this.forEachElement(elementConsumer, GuiRenderState.TraverseRange.BEFORE_BLUR);
            if (this.borealium$splitFired) {
                return true;
            }
            // If strata existed at or past clampedSplit, the WrapOperation on List.get SHOULD
            // have fired. If it did not, treat this as a failed mixin hook and abort cleanly!
            if (strataCount > clampedSplit) {
                return false;
            }
            // Only empty/below-split frames can legitimately finish without hitting clampedSplit;
            // still require that if strataCount > 0, the wrapper saw at least one stratum visit.
            if (strataCount > 0 && !this.borealium$sawAnyStratumVisit) {
                return false;
            }
            if (onSplitBoundary != null) {
                onSplitBoundary.run();
            }
            return true;
        } finally {
            this.borealium$splitStratum = -1;
            this.borealium$onSplitBoundary = null;
            this.borealium$splitFired = false;
            this.borealium$sawAnyStratumVisit = false;
        }
    }

    @WrapOperation(
            method = "traverse(Ljava/util/function/Consumer;Lnet/minecraft/client/renderer/state/gui/GuiRenderState$TraverseRange;)V",
            at = @At(value = "INVOKE", target = "Ljava/util/List;get(I)Ljava/lang/Object;"),
            require = 0
    )
    private Object borealium$notifyAtStratumSplit(List<?> list, int index, Operation<Object> original) {
        if (this.borealium$splitStratum >= 0 && list == this.strata) {
            this.borealium$sawAnyStratumVisit = true;
            if (!this.borealium$splitFired && index >= this.borealium$splitStratum) {
                this.borealium$splitFired = true;
                Runnable cb = this.borealium$onSplitBoundary;
                if (cb != null) {
                    cb.run();
                }
            }
        }
        return original.call(list, index);
    }
}
