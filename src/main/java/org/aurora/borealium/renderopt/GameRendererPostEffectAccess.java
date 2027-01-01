package org.aurora.borealium.renderopt;

/**
 * Duck interface on {@code GameRenderer} exposing whether any active post-processing chain in
 * {@code GameRenderer.appliedPostEffects} reads {@code PostChain.MAIN_TARGET_ID}'s depth buffer.
 */
public interface GameRendererPostEffectAccess {
    boolean renderopt$anyPostEffectReadsMainDepth();
}
