package org.aurora.borealium.hudtext;

import net.minecraft.client.renderer.state.gui.GuiElementRenderState;

import java.util.function.Consumer;

/**
 * Duck interface implemented by {@code GuiRenderStateSplitMixin} to expose stratum-boundary
 * splitting for Borealium's offscreen HUD compositor without touching package-private
 * {@code GuiRenderState$Node}.
 */
public interface GuiRenderStateSplitAccess {
    /**
     * Returns the 0-based index of the current stratum in {@code GuiRenderState.strata}.
     */
    int borealium$currentStratumIndex();

    /**
     * Traverses {@code BEFORE_BLUR} elements in exact vanilla order, invoking
     * {@code onSplitBoundary} once from the stratum-traversal wrapper right before entering
     * stratum {@code >= splitStratum}.
     *
     * @return {@code true} if the split boundary was genuinely observed (or no strata reached
     *         {@code splitStratum}); {@code false} if strata {@code >= splitStratum} existed but
     *         the {@code traverse} wrapper did not fire (indicating a mixin injection failure,
     *         so the compositor must abort cleanly to vanilla rendering).
     */
    boolean borealium$forEachBeforeBlurWithSplit(
            int splitStratum,
            Consumer<GuiElementRenderState> elementConsumer,
            Runnable onSplitBoundary
    );
}
