package org.aurora.borealium.uma2;

import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.function.Consumer;

/**
 * Linear O(D) per-group draw index-count preparation helper for {@code RenderTypeFeatureRenderer},
 * fixing vanilla's O(G^2 * D) loop that re-iterated every previously added group on each new group.
 */
public final class LinearGroupPreparer {
    private LinearGroupPreparer() {}

    /**
     * Returns an iterator yielding ONLY the most recently added element (the current group)
     * in {@code groups}, turning vanilla's O(G^2 * D) outer loop into O(G * D).
     */
    public static <G> Iterator<G> singletonLastIterator(List<G> groups) {
        if (groups == null || groups.isEmpty()) {
            return Collections.emptyIterator();
        }
        final G last = groups.get(groups.size() - 1);
        return new Iterator<>() {
            private boolean done;

            @Override
            public boolean hasNext() {
                return !done;
            }

            @Override
            public G next() {
                if (done) {
                    throw new NoSuchElementException();
                }
                done = true;
                return last;
            }
        };
    }

    public static <D> void requestIndexCountsForGroup(List<D> currentGroupDraws, Consumer<D> requestIndexCount) {
        if (currentGroupDraws == null || currentGroupDraws.isEmpty()) {
            return;
        }
        for (int i = 0, n = currentGroupDraws.size(); i < n; i++) {
            requestIndexCount.accept(currentGroupDraws.get(i));
        }
    }
}
