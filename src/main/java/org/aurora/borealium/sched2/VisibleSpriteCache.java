package org.aurora.borealium.sched2;

import java.util.IdentityHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Cached deduplicated animated-sprite list keyed by {@code (visibilityGraphIdentity, spriteEpoch)}.
 *
 * <p>On steady-camera frames where neither {@code SortedRenderLists} nor any section's animated
 * sprite array has changed, iterating a compact flat array of unique sprites eliminates all
 * per-frame {@code ReversibleObjectArrayIterator} / {@code ByteIterator} allocations and
 * redundant {@code SpriteUtil.markSpriteActive()} calls across hundreds of visible sections.
 *
 * @param <S> sprite type ({@code TextureAtlasSprite} at runtime; arbitrary object in unit tests)
 */
public final class VisibleSpriteCache<S> {
    private Object cachedGraphKey;
    private long cachedEpoch = Long.MIN_VALUE;
    private Object[] cachedUniqueSprites;
    private final IdentityHashMap<S, Boolean> scratchDedup = new IdentityHashMap<>(64);
    private long cacheHits;
    private long cacheMisses;

    /**
     * Resolves (or rebuilds) the deduplicated sprite array for {@code graphKey} at {@code spriteEpoch}
     * and invokes {@code marker} once per unique visible sprite.
     */
    @SuppressWarnings("unchecked")
    public void forEachUniqueSprite(
            Object graphKey,
            long spriteEpoch,
            Consumer<Consumer<S>> collector,
            Consumer<S> marker
    ) {
        if (graphKey == null) {
            return;
        }
        if (graphKey == this.cachedGraphKey && spriteEpoch == this.cachedEpoch && this.cachedUniqueSprites != null) {
            this.cacheHits++;
            Object[] arr = this.cachedUniqueSprites;
            for (int i = 0; i < arr.length; i++) {
                marker.accept((S) arr[i]);
            }
            return;
        }

        this.cacheMisses++;
        this.scratchDedup.clear();
        collector.accept(sprite -> {
            if (sprite != null) {
                this.scratchDedup.put(sprite, Boolean.TRUE);
            }
        });

        int count = this.scratchDedup.size();
        Object[] unique = (count == 0) ? EMPTY_ARRAY : new Object[count];
        int idx = 0;
        for (S sprite : this.scratchDedup.keySet()) {
            unique[idx++] = sprite;
            marker.accept(sprite);
        }
        this.scratchDedup.clear();

        this.cachedGraphKey = graphKey;
        this.cachedEpoch = spriteEpoch;
        this.cachedUniqueSprites = unique;
    }

    /**
     * Convenience overload that builds via a supplier returning an array of unique sprites.
     */
    public Object[] getOrCompute(Object graphKey, long spriteEpoch, Supplier<Object[]> builder) {
        if (graphKey != null && graphKey == this.cachedGraphKey
                && spriteEpoch == this.cachedEpoch && this.cachedUniqueSprites != null) {
            this.cacheHits++;
            return this.cachedUniqueSprites;
        }
        this.cacheMisses++;
        Object[] built = builder.get();
        this.cachedGraphKey = graphKey;
        this.cachedEpoch = spriteEpoch;
        this.cachedUniqueSprites = (built != null) ? built : EMPTY_ARRAY;
        return this.cachedUniqueSprites;
    }

    public void invalidate() {
        this.cachedGraphKey = null;
        this.cachedEpoch = Long.MIN_VALUE;
        this.cachedUniqueSprites = null;
        this.scratchDedup.clear();
    }

    public int cachedSpriteCount() {
        return cachedUniqueSprites != null ? cachedUniqueSprites.length : 0;
    }

    public long cacheHits() { return cacheHits; }
    public long cacheMisses() { return cacheMisses; }

    private static final Object[] EMPTY_ARRAY = new Object[0];
}
