package org.aurora.borealium.itemframe;

/**
 * Duck interface implemented on {@code net.minecraft.world.level.saveddata.maps.MapItemSavedData}
 * to track a monotonic revision counter incremented whenever map pixels or decorations mutate.
 */
public interface MapDataRevisionAccess {
    int borealium$getRevision();

    void borealium$bumpRevision();
}
