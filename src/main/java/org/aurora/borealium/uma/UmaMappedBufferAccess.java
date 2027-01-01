package org.aurora.borealium.uma;

import com.mojang.renderpearl.api.buffers.GpuBuffer;

/**
 * Duck interface mixed onto Sodium's package-private {@code MappedStagingBuffer$MappedBuffer}.
 */
public interface UmaMappedBufferAccess {
    GpuBuffer borealium$buffer();

    long borealium$mapAddr();
}
