package org.aurora.borealium.vk2;

import net.fabricmc.loader.api.FabricLoader;

import java.util.Arrays;

/**
 * Zero-allocation primitive open-addressed LRU cache of {@code VkBufferView} handles for texel
 * buffers (such as Sodium's {@code u_SectionTimeInfo}) keyed by
 * {@code (vkBuffer, offset, range, vkFormat)} to avoid per-draw {@code vkCreateBufferView} +
 * deferred {@code vkDestroyBufferView} churn inside {@code VulkanRenderPass.pushDescriptors()}.
 *
 * <p>Eliminates all per-lookup {@link Key} allocations and {@link Long} boxing. Automatically
 * defers to {@code sgvulkanite}'s own buffer-view cache when {@code sgvulkanite} is loaded so
 * both hook sites remain cleanly composable.
 */
public final class TexelBufferViewCache {
    public static final int DEFAULT_MAX_ENTRIES = 256;

    private static volatile Boolean cachedSgvulkaniteLoaded;

    @FunctionalInterface
    public interface BufferViewCreator {
        /**
         * Creates a new {@code VkBufferView} handle, returning {@code 0L} on failure.
         */
        long create(long vkBuffer, long offset, long range, int vkFormat);
    }

    @FunctionalInterface
    public interface BufferViewDestroyer {
        void destroy(long vkBufferView);
    }

    public static final class Key {
        public final long vkBuffer;
        public final long offset;
        public final long range;
        public final int vkFormat;
        private final int hash;

        public Key(long vkBuffer, long offset, long range, int vkFormat) {
            this.vkBuffer = vkBuffer;
            this.offset = offset;
            this.range = range;
            this.vkFormat = vkFormat;
            this.hash = hashKey(vkBuffer, offset, range, vkFormat);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof Key other)) {
                return false;
            }
            return vkBuffer == other.vkBuffer
                    && offset == other.offset
                    && range == other.range
                    && vkFormat == other.vkFormat;
        }
    }

    private final int maxEntries;
    private final int tableMask;
    private final int[] hashTable;      // bucket -> entry slot index (-1 = empty)
    private final long[] entryBuf;
    private final long[] entryOffset;
    private final long[] entryRange;
    private final int[] entryFormat;
    private final long[] entryView;
    private final int[] entryPrev;      // doubly-linked LRU prev (-1 = head/LRU)
    private final int[] entryNext;      // doubly-linked LRU next (-1 = tail/MRU)
    private final int[] freeStack;
    private int freeTop;
    private int lruHead = -1;           // eldest entry
    private int lruTail = -1;           // most recently used entry
    private int size = 0;

    public TexelBufferViewCache() {
        this(DEFAULT_MAX_ENTRIES);
    }

    public TexelBufferViewCache(int maxEntries) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be > 0");
        }
        this.maxEntries = maxEntries;
        int tableSize = Integer.highestOneBit(Math.max(16, maxEntries * 2) - 1) << 1;
        this.tableMask = tableSize - 1;
        this.hashTable = new int[tableSize];
        Arrays.fill(this.hashTable, -1);

        this.entryBuf = new long[maxEntries];
        this.entryOffset = new long[maxEntries];
        this.entryRange = new long[maxEntries];
        this.entryFormat = new int[maxEntries];
        this.entryView = new long[maxEntries];
        this.entryPrev = new int[maxEntries];
        this.entryNext = new int[maxEntries];
        this.freeStack = new int[maxEntries];
        for (int i = 0; i < maxEntries; i++) {
            this.freeStack[i] = maxEntries - 1 - i;
            this.entryPrev[i] = -1;
            this.entryNext[i] = -1;
        }
        this.freeTop = maxEntries;
    }

    private static int hashKey(long vkBuffer, long offset, long range, int vkFormat) {
        long h = vkBuffer * 0x9E3779B97F4A7C15L;
        h ^= offset * 0xBF58476D1CE4E5B9L;
        h ^= range * 0x94D049BB133111EBL;
        h ^= (long) vkFormat * 0x517CC1B727220A95L;
        h ^= (h >>> 32);
        return (int) h;
    }

    /**
     * Returns {@code true} when {@code sgvulkanite} is loaded in Fabric and owns the
     * texel-buffer view cache.
     */
    public static boolean isDeferredToSgvulkanite() {
        Boolean cached = cachedSgvulkaniteLoaded;
        if (cached != null) {
            return cached;
        }
        boolean loaded = false;
        try {
            FabricLoader loader = FabricLoader.getInstance();
            if (loader != null) {
                loaded = loader.isModLoaded("sgvulkanite");
            }
        } catch (Throwable ignored) {
            loaded = false;
        }
        cachedSgvulkaniteLoaded = loaded;
        return loaded;
    }

    /** Test hook to override/reset mod-presence detection. */
    public static void setSgvulkaniteLoadedForTest(Boolean override) {
        cachedSgvulkaniteLoaded = override;
    }

    public static boolean isCacheActive() {
        return VulkanFastPathConfig.isTexelBufferViewCacheEnabled() && !isDeferredToSgvulkanite();
    }

    public synchronized long getOrCreate(
            long vkBuffer,
            long offset,
            long range,
            int vkFormat,
            BufferViewCreator creator,
            BufferViewDestroyer deferredEvictionDestroyer) {
        if (vkBuffer == 0L) {
            return 0L;
        }
        int slot = findSlot(vkBuffer, offset, range, vkFormat);
        if (slot >= 0) {
            touchLru(slot);
            if (VulkanFastPathConfig.statsEnabled) {
                VulkanFastPathConfig.STAT_BUFFER_VIEW_CACHE_HITS.incrementAndGet();
            }
            return entryView[slot];
        }

        long created = creator.create(vkBuffer, offset, range, vkFormat);
        if (created == 0L) {
            return 0L;
        }
        if (VulkanFastPathConfig.statsEnabled) {
            VulkanFastPathConfig.STAT_BUFFER_VIEW_CACHE_MISSES.incrementAndGet();
        }
        insertOrReplace(vkBuffer, offset, range, vkFormat, created, deferredEvictionDestroyer);
        return created;
    }

    /**
     * Looks up a cached {@code VkBufferView} handle without creating one.
     *
     * @return cached handle or {@code 0L} on miss.
     */
    public synchronized long get(long vkBuffer, long offset, long range, int vkFormat) {
        if (vkBuffer == 0L || size == 0) {
            return 0L;
        }
        int slot = findSlot(vkBuffer, offset, range, vkFormat);
        if (slot >= 0) {
            touchLru(slot);
            if (VulkanFastPathConfig.statsEnabled) {
                VulkanFastPathConfig.STAT_BUFFER_VIEW_CACHE_HITS.incrementAndGet();
            }
            return entryView[slot];
        }
        return 0L;
    }

    /**
     * Inserts an already-created {@code VkBufferView} handle into the cache, evicting
     * the LRU entry via {@code deferredEvictionDestroyer} if over capacity.
     */
    public synchronized void put(
            long vkBuffer,
            long offset,
            long range,
            int vkFormat,
            long vkBufferView,
            BufferViewDestroyer deferredEvictionDestroyer) {
        if (vkBuffer == 0L || vkBufferView == 0L) {
            return;
        }
        if (VulkanFastPathConfig.statsEnabled) {
            VulkanFastPathConfig.STAT_BUFFER_VIEW_CACHE_MISSES.incrementAndGet();
        }
        insertOrReplace(vkBuffer, offset, range, vkFormat, vkBufferView, deferredEvictionDestroyer);
    }

    /**
     * Removes and destroys all cached views belonging to {@code vkBuffer}.
     * Call immediately before {@code vmaDestroyBuffer} (or queue destruction on buffer close).
     */
    public synchronized int invalidateBuffer(long vkBuffer, BufferViewDestroyer destroyer) {
        if (vkBuffer == 0L || size == 0) {
            return 0;
        }
        int removed = 0;
        int cur = lruHead;
        while (cur != -1) {
            int nextSlot = entryNext[cur];
            if (entryBuf[cur] == vkBuffer) {
                long view = entryView[cur];
                removeSlot(cur);
                removed++;
                if (view != 0L && destroyer != null) {
                    destroyer.destroy(view);
                }
            }
            cur = nextSlot;
        }
        return removed;
    }

    /**
     * Destroys every cached {@code VkBufferView}. Call on {@code VulkanDevice.close()}
     * before {@code vkDestroyDevice}.
     */
    public synchronized int destroyAll(BufferViewDestroyer destroyer) {
        if (size == 0) {
            return 0;
        }
        int count = size;
        if (destroyer != null) {
            int cur = lruHead;
            while (cur != -1) {
                long view = entryView[cur];
                if (view != 0L) {
                    destroyer.destroy(view);
                }
                cur = entryNext[cur];
            }
        }
        Arrays.fill(hashTable, -1);
        for (int i = 0; i < maxEntries; i++) {
            freeStack[i] = maxEntries - 1 - i;
            entryBuf[i] = 0L;
            entryView[i] = 0L;
            entryPrev[i] = -1;
            entryNext[i] = -1;
        }
        freeTop = maxEntries;
        lruHead = -1;
        lruTail = -1;
        size = 0;
        return count;
    }

    public synchronized int size() {
        return size;
    }

    private int findSlot(long vkBuffer, long offset, long range, int vkFormat) {
        int mask = tableMask;
        int bucket = hashKey(vkBuffer, offset, range, vkFormat) & mask;
        while (true) {
            int slot = hashTable[bucket];
            if (slot < 0) {
                return -1;
            }
            if (entryBuf[slot] == vkBuffer
                    && entryOffset[slot] == offset
                    && entryRange[slot] == range
                    && entryFormat[slot] == vkFormat) {
                return slot;
            }
            bucket = (bucket + 1) & mask;
        }
    }

    private void insertOrReplace(
            long vkBuffer,
            long offset,
            long range,
            int vkFormat,
            long vkBufferView,
            BufferViewDestroyer destroyer) {
        int existing = findSlot(vkBuffer, offset, range, vkFormat);
        if (existing >= 0) {
            long prevView = entryView[existing];
            entryView[existing] = vkBufferView;
            touchLru(existing);
            if (prevView != 0L && prevView != vkBufferView && destroyer != null) {
                destroyer.destroy(prevView);
            }
            return;
        }

        if (size >= maxEntries && lruHead != -1) {
            int eldest = lruHead;
            long evicted = entryView[eldest];
            removeSlot(eldest);
            if (evicted != 0L && destroyer != null) {
                destroyer.destroy(evicted);
            }
        }

        int slot = freeStack[--freeTop];
        entryBuf[slot] = vkBuffer;
        entryOffset[slot] = offset;
        entryRange[slot] = range;
        entryFormat[slot] = vkFormat;
        entryView[slot] = vkBufferView;

        int mask = tableMask;
        int bucket = hashKey(vkBuffer, offset, range, vkFormat) & mask;
        while (hashTable[bucket] >= 0) {
            bucket = (bucket + 1) & mask;
        }
        hashTable[bucket] = slot;

        appendTail(slot);
        size++;
    }

    private void removeSlot(int slot) {
        unlinkLru(slot);

        int mask = tableMask;
        int bucket = hashKey(entryBuf[slot], entryOffset[slot], entryRange[slot], entryFormat[slot]) & mask;
        while (true) {
            int s = hashTable[bucket];
            if (s < 0) {
                break;
            }
            if (s == slot) {
                // Backward-shift deletion preserves open-addressing probe chains with zero tombstones.
                int hole = bucket;
                int cur = (bucket + 1) & mask;
                while (true) {
                    int cs = hashTable[cur];
                    if (cs < 0) {
                        break;
                    }
                    int ideal = hashKey(entryBuf[cs], entryOffset[cs], entryRange[cs], entryFormat[cs]) & mask;
                    if (((cur - ideal) & mask) >= ((cur - hole) & mask)) {
                        hashTable[hole] = cs;
                        hole = cur;
                    }
                    cur = (cur + 1) & mask;
                }
                hashTable[hole] = -1;
                break;
            }
            bucket = (bucket + 1) & mask;
        }

        entryBuf[slot] = 0L;
        entryView[slot] = 0L;
        freeStack[freeTop++] = slot;
        size--;
    }

    private void appendTail(int slot) {
        entryPrev[slot] = lruTail;
        entryNext[slot] = -1;
        if (lruTail != -1) {
            entryNext[lruTail] = slot;
        } else {
            lruHead = slot;
        }
        lruTail = slot;
    }

    private void unlinkLru(int slot) {
        int p = entryPrev[slot];
        int n = entryNext[slot];
        if (p != -1) {
            entryNext[p] = n;
        } else {
            lruHead = n;
        }
        if (n != -1) {
            entryPrev[n] = p;
        } else {
            lruTail = p;
        }
        entryPrev[slot] = -1;
        entryNext[slot] = -1;
    }

    private void touchLru(int slot) {
        if (slot == lruTail) {
            return;
        }
        unlinkLru(slot);
        appendTail(slot);
    }
}
