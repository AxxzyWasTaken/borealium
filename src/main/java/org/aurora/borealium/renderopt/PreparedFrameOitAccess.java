package org.aurora.borealium.renderopt;

/**
 * Duck interface on {@code FeatureRenderDispatcher$PreparedFrame} exposing whether any
 * {@code oitTranslucent} feature groups were prepared for this frame.
 */
public interface PreparedFrameOitAccess {
    boolean renderopt$hasAnyOitTranslucent();
}
