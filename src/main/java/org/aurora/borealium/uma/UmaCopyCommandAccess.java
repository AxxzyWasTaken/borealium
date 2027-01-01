package org.aurora.borealium.uma;

import com.mojang.renderpearl.api.buffers.GpuBuffer;

/**
 * Duck interface mixed onto Sodium's package-private {@code MappedStagingBuffer$CopyCommand}.
 */
public interface UmaCopyCommandAccess {
    GpuBuffer borealium$buffer();

    long borealium$readOffset();

    long borealium$writeOffset();

    long borealium$bytes();
}
