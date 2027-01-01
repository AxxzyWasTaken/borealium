package org.aurora.borealium.gpudriven;

/**
 * Duck interface implemented on Sodium's {@code RenderRegion} storing its assigned dense GPU
 * region slot index ({@code [0..MAX_REGION_SLOTS-1]}, or {@code -1} when unassigned).
 */
public interface RegionSlotAccess {
    int gpudriven$getSlot();

    void gpudriven$setSlot(int slot);
}
