package org.aurora.borealium.batch;

/**
 * Duck interface mixed into Sodium's {@code MultiDrawBatch} to retain the pre-coalescing
 * draw count across frames where cached batches are reused without rebuilding.
 */
public interface CoalescedBatchState {
    int borealium$getUncoalescedDrawCount();

    void borealium$setUncoalescedDrawCount(int count);
}
