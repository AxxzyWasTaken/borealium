package org.aurora.borealium.uma2;

/**
 * Coordination bridge between {@code FrontendRenderPass} and {@code VulkanRenderPass} so external
 * raw command-buffer hooks (such as {@code sgvulkanite}) cleanly invalidate both frontend and
 * backend state-elision caches across all resource types (pipeline, uniforms, VBs, IB).
 */
public interface RenderPassInvalidationBridge {
    boolean borealium$hasExternalInvalidation();

    long borealium$invalidationEpoch();

    void borealium$invalidateTrackedState();

    default void borealium$markDescriptorsPushed() {
    }

    default void borealium$releaseStateTracker() {
    }
}
