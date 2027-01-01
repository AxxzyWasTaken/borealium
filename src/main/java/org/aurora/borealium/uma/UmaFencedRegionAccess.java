package org.aurora.borealium.uma;

import com.mojang.renderpearl.api.commands.GpuFence;

/**
 * Duck interface mixed onto Sodium's package-private {@code MappedStagingBuffer$FencedMemoryRegion}.
 */
public interface UmaFencedRegionAccess {
    GpuFence borealium$fence();

    int borealium$length();
}
