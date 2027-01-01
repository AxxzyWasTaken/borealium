package org.aurora.borealium.renderopt;

/**
 * Duck interface on Sodium's {@code DefaultChunkRenderer} exposing whether the
 * {@code TRANSLUCENT} terrain pass has any non-empty batches prepared for this frame.
 */
public interface ChunkRendererDrawQuery {
    boolean renderopt$shouldDrawTranslucent();
}
