package org.aurora.borealium.uma;

/**
 * Duck interface mixed onto {@code ArenaAggregator$DefragBudget} to enforce per-frame time deadlines.
 */
public interface UmaBudgetControl {
    void borealium$setDeadlineNs(long deadlineNs);

    long borealium$getDeadlineNs();

    boolean borealium$isTimedOut();
}
