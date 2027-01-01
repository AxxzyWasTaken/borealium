package org.aurora.borealium.entities;

/**
 * Duck interface implemented by {@code RenderTypeFeatureRenderer$Group} via
 * {@code RenderTypeFeatureRendererGroupMixin}. Lives outside {@code org.aurora.borealium.mixin.*}
 * to satisfy Mixin classloading hygiene.
 */
public interface RenderTypeGroupSortAccess {
    void borealium$sortOpaqueDrawsIfAllowed();
}
