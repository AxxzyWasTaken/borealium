package org.aurora.borealium.batch;

/**
 * Zero-allocation callback target for emitted indirect draw commands.
 */
@FunctionalInterface
public interface DrawCommandSink {
    /**
     * Emits a single indexed draw command at {@code commandIndex}.
     *
     * @param commandIndex zero-based slot in the destination command buffer
     * @param indexCount   number of indices to draw (multiple of 6 for shared quad draws)
     * @param baseVertex   base vertex offset in the region's geometry buffer
     * @param firstIndex   first index offset in the bound index buffer (0 for shared quad buffer)
     */
    void emit(int commandIndex, int indexCount, int baseVertex, long firstIndex);
}
