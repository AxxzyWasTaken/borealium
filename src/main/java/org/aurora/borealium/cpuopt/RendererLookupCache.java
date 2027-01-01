package org.aurora.borealium.cpuopt;

import java.util.Map;

/**
 * Lock-free open-addressed identity hash table mirroring an immutable registry-keyed renderer map
 * ({@code EntityType<?> -> EntityRenderer} or {@code BlockEntityType<?> -> BlockEntityRenderer}).
 *
 * <p>Stores an immutable {@code Snapshot} in a single {@code volatile} reference so concurrent
 * reads and resource-pack reloads are completely race-free. For known immutable backing maps
 * (Guava {@code ImmutableMap}, JDK {@code ImmutableCollections}), validation is a single pointer
 * equality check with zero {@code Map.size()} interface dispatch; mutable backing maps also check
 * {@code Map.size()} on each lookup.</p>
 */
public final class RendererLookupCache<K, V> {
    private volatile Snapshot<K, V> snapshot;

    @SuppressWarnings("unchecked")
    public V get(Map<K, V> currentMap, K key) {
        if (currentMap == null) {
            return null;
        }
        if (key == null) {
            return currentMap.get(null);
        }
        Snapshot<K, V> snap = this.snapshot;
        if (snap == null
                || snap.sourceMap != currentMap
                || (snap.checkSize && snap.sourceSize != currentMap.size())) {
            snap = rebuild(currentMap);
        }
        if (snap.empty) {
            return null;
        }
        Object[] keys = snap.keys;
        int mask = snap.mask;
        int idx = mix(System.identityHashCode(key)) & mask;
        while (true) {
            Object candidate = keys[idx];
            if (candidate == key) {
                return (V) snap.values[idx];
            }
            if (candidate == null) {
                return null;
            }
            idx = (idx + 1) & mask;
        }
    }

    public void rebuildFrom(Map<K, V> currentMap) {
        if (currentMap == null) {
            this.snapshot = null;
            return;
        }
        rebuild(currentMap);
    }

    public void invalidate() {
        this.snapshot = null;
    }

    static boolean isKnownImmutableMap(Map<?, ?> map) {
        String name = map.getClass().getName();
        return name.startsWith("com.google.common.collect.")
                && name.contains("Immutable")
                || name.startsWith("java.util.ImmutableCollections$")
                || name.equals("java.util.Collections$EmptyMap")
                || name.equals("java.util.Collections$SingletonMap");
    }

    private Snapshot<K, V> rebuild(Map<K, V> map) {
        int size = map.size();
        boolean checkSize = !isKnownImmutableMap(map);
        if (size == 0) {
            Snapshot<K, V> empty = new Snapshot<>(map, 0, checkSize, EMPTY_ARRAY, EMPTY_ARRAY);
            this.snapshot = empty;
            return empty;
        }
        int capacity = tableCapacity(size);
        Object[] keys = new Object[capacity];
        Object[] values = new Object[capacity];
        int mask = capacity - 1;
        int inserted = 0;
        for (Map.Entry<K, V> entry : map.entrySet()) {
            K k = entry.getKey();
            if (k == null) {
                continue;
            }
            int idx = mix(System.identityHashCode(k)) & mask;
            while (keys[idx] != null && keys[idx] != k) {
                idx = (idx + 1) & mask;
            }
            if (keys[idx] == null) {
                inserted++;
            }
            keys[idx] = k;
            values[idx] = entry.getValue();
        }
        Snapshot<K, V> built = new Snapshot<>(map, Math.max(size, inserted), checkSize, keys, values);
        this.snapshot = built;
        return built;
    }

    private static int tableCapacity(int size) {
        int needed = Math.max(16, size * 2 + 1);
        int cap = Integer.highestOneBit(needed - 1) << 1;
        return cap > 0 ? cap : (1 << 30);
    }

    private static int mix(int h) {
        h ^= (h >>> 16);
        h *= 0x85ebca6b;
        h ^= (h >>> 13);
        return h;
    }

    private static final Object[] EMPTY_ARRAY = new Object[0];

    private static final class Snapshot<K, V> {
        final Map<K, V> sourceMap;
        final int sourceSize;
        final boolean checkSize;
        final Object[] keys;
        final Object[] values;
        final int mask;
        final boolean empty;

        Snapshot(Map<K, V> sourceMap, int sourceSize, boolean checkSize, Object[] keys, Object[] values) {
            this.sourceMap = sourceMap;
            this.sourceSize = sourceSize;
            this.checkSize = checkSize;
            this.keys = keys;
            this.values = values;
            this.mask = keys.length - 1;
            this.empty = keys.length == 0;
        }
    }
}
