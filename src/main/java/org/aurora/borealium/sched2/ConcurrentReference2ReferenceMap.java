package org.aurora.borealium.sched2;

import it.unimi.dsi.fastutil.objects.AbstractReference2ReferenceMap;
import it.unimi.dsi.fastutil.objects.ObjectArraySet;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import it.unimi.dsi.fastutil.objects.Reference2ReferenceMap;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lock-free concurrent {@link Reference2ReferenceMap} adapter backed by {@link ConcurrentHashMap}
 * for {@code NativeBuffer.ACTIVE_BUFFERS}, eliminating global {@code synchronized} monitor
 * contention between ChunkBuilder worker threads and the Render Thread.
 *
 * <p>Identity semantics are preserved via {@link IdentityKey} wrapper (or direct keys for
 * {@link java.lang.ref.Reference} subclasses which inherit {@code Object.equals/hashCode}).
 */
public final class ConcurrentReference2ReferenceMap<K, V> extends AbstractReference2ReferenceMap<K, V> {
    private final ConcurrentHashMap<Object, V> backing;
    private final boolean directIdentityKeys;

    /**
     * @param initialCapacity    initial hash table capacity
     * @param directIdentityKeys true when keys are known to use {@code Object.equals/hashCode}
     *                           identity semantics (e.g. {@link java.lang.ref.PhantomReference}),
     *                           avoiding wrapper allocations on every {@code put}/{@code remove}.
     */
    public ConcurrentReference2ReferenceMap(int initialCapacity, boolean directIdentityKeys) {
        this.backing = new ConcurrentHashMap<>(Math.max(16, initialCapacity));
        this.directIdentityKeys = directIdentityKeys;
    }

    public ConcurrentReference2ReferenceMap(int initialCapacity) {
        this(initialCapacity, false);
    }

    private Object wrapKey(Object key) {
        return directIdentityKeys ? key : new IdentityKey(key);
    }

    @SuppressWarnings("unchecked")
    private K unwrapKey(Object wrapped) {
        return directIdentityKeys ? (K) wrapped : (K) ((IdentityKey) wrapped).ref;
    }

    @Override
    public V put(K key, V value) {
        if (key == null || value == null) {
            return defRetValue;
        }
        V prev = backing.put(wrapKey(key), value);
        return prev != null ? prev : defRetValue;
    }

    @Override
    public V get(Object key) {
        if (key == null) {
            return defRetValue;
        }
        V val = backing.get(wrapKey(key));
        return val != null ? val : defRetValue;
    }

    @Override
    public V remove(Object key) {
        if (key == null) {
            return defRetValue;
        }
        V prev = backing.remove(wrapKey(key));
        return prev != null ? prev : defRetValue;
    }

    @Override
    public boolean containsKey(Object key) {
        return key != null && backing.containsKey(wrapKey(key));
    }

    @Override
    public int size() {
        return backing.size();
    }

    @Override
    public boolean isEmpty() {
        return backing.isEmpty();
    }

    @Override
    public void clear() {
        backing.clear();
    }

    @Override
    public ObjectSet<Reference2ReferenceMap.Entry<K, V>> reference2ReferenceEntrySet() {
        ObjectArraySet<Reference2ReferenceMap.Entry<K, V>> entries = new ObjectArraySet<>(backing.size());
        for (Map.Entry<Object, V> e : backing.entrySet()) {
            entries.add(new BasicEntry<>(unwrapKey(e.getKey()), e.getValue()));
        }
        return entries;
    }

    private static final class IdentityKey {
        final Object ref;
        final int hash;

        IdentityKey(Object ref) {
            this.ref = ref;
            this.hash = System.identityHashCode(ref);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof IdentityKey ik && this.ref == ik.ref;
        }
    }
}
