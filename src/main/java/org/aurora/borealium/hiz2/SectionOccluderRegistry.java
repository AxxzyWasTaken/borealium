package org.aurora.borealium.hiz2;

import org.aurora.borealium.mesh.SectionBoundsRegistry;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.StampedLock;

/**
 * Lock-free optimistic-read, zero-allocation striped primitive registry storing up to 3
 * strictly-inscribed solid occluder boxes (24 bits each) per 16x16x16 chunk section.
 *
 * <p>Populated offline on Sodium's chunk-meshing worker threads directly from
 * {@code DirectionalVisGraph}'s solid-only {@code BlockState.isSolidRender()} bitmask
 * (never including glass, water, ice, leaves, slabs, or stairs -> zero Classic Transparency
 * contamination and zero per-frame voxel scanning).
 */
public final class SectionOccluderRegistry {
    public static final SectionOccluderRegistry INSTANCE = new SectionOccluderRegistry();

    private static final int FULL_SOLID_BOX = SoftwareHiZNative.packBox(0, 0, 0, 16, 16, 16);
    private static final int STRIPE_COUNT = 64;
    private static final int STRIPE_MASK = STRIPE_COUNT - 1;
    private static final int INITIAL_STRIPE_CAPACITY = 64;
    private static final long EMPTY_KEY = Long.MIN_VALUE;

    private static final ThreadLocal<int[]> TL_OUT_BOXES = ThreadLocal.withInitial(() -> new int[3]);

    private final Stripe[] stripes;
    private final AtomicLong rebuildGeneration = new AtomicLong(1L);

    public SectionOccluderRegistry() {
        this.stripes = new Stripe[STRIPE_COUNT];
        for (int i = 0; i < STRIPE_COUNT; i++) {
            this.stripes[i] = new Stripe();
        }
    }

    public static long packSectionKey(int sx, int sy, int sz) {
        return SectionBoundsRegistry.packSectionPos(sx, sy, sz);
    }

    /** Monotonic counter bumped whenever any section's occluders change (for static-camera reuse). */
    public long getRebuildGeneration() {
        return rebuildGeneration.get();
    }

    /**
     * Extracts up to 3 inscribed solid boxes from Sodium's {@code DirectionalVisGraph} bitmask
     * and stores them for section {@code (sx, sy, sz)}.
     *
     * @param solidMask64 64-long solid-only bitmask ({@code index = x | (z << 4) | (y << 8)})
     * @param filledCount count of solid voxels reported by {@code DirectionalVisGraph} (or {@code -1} if unknown)
     * @return number of extracted boxes in {@code [0..3]}
     */
    public int extractAndPut(int sx, int sy, int sz, long[] solidMask64, int filledCount) {
        long key = packSectionKey(sx, sy, sz);
        if (solidMask64 == null || solidMask64.length < 64) {
            remove(key);
            return 0;
        }
        if (filledCount >= 0 && filledCount < 24) {
            remove(key);
            return 0;
        }
        if (filledCount == 4096) {
            put(key, 1, FULL_SOLID_BOX, 0, 0);
            return 1;
        }
        int[] out = TL_OUT_BOXES.get();
        out[0] = 0;
        out[1] = 0;
        out[2] = 0;
        int count = SoftwareHiZNative.extractInscribedBoxes(solidMask64, out);
        if (count <= 0) {
            remove(key);
            return 0;
        }
        put(key, count, out[0], out[1], out[2]);
        return count;
    }

    public void put(int sx, int sy, int sz, int count, int box0, int box1, int box2) {
        put(packSectionKey(sx, sy, sz), count, box0, box1, box2);
    }

    public void put(long sectionKey, int count, int box0, int box1, int box2) {
        if (count <= 0) {
            remove(sectionKey);
            return;
        }
        int clamped = Math.min(count, 3);
        if (stripeFor(sectionKey).put(sectionKey, (byte) clamped, box0, box1, box2)) {
            rebuildGeneration.incrementAndGet();
        }
    }

    /**
     * Zero-allocation lookup writing up to 3 packed 24-bit boxes into {@code outBoxes3}.
     *
     * @return number of boxes in {@code [0..3]}
     */
    public int getBoxes(int sx, int sy, int sz, int[] outBoxes3) {
        return getBoxes(packSectionKey(sx, sy, sz), outBoxes3);
    }

    public int getBoxes(long sectionKey, int[] outBoxes3) {
        return stripeFor(sectionKey).get(sectionKey, outBoxes3);
    }

    public boolean remove(int sx, int sy, int sz) {
        return remove(packSectionKey(sx, sy, sz));
    }

    public boolean remove(long sectionKey) {
        boolean removed = stripeFor(sectionKey).remove(sectionKey);
        if (removed) {
            rebuildGeneration.incrementAndGet();
        }
        return removed;
    }

    public void clear() {
        for (Stripe stripe : stripes) {
            stripe.clear();
        }
        rebuildGeneration.incrementAndGet();
    }

    public int size() {
        int total = 0;
        for (Stripe stripe : stripes) {
            total += stripe.size();
        }
        return total;
    }

    private Stripe stripeFor(long key) {
        return stripes[(int) (mix64(key) & STRIPE_MASK)];
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private static int slotFor(long key, int mask) {
        return (int) ((mix64(key) >>> 6) & mask);
    }

    private static final class Stripe {
        private final StampedLock lock = new StampedLock();
        private long[] keys;
        private byte[] counts;
        private int[] box0s;
        private int[] box1s;
        private int[] box2s;
        private int size;
        private int resizeThreshold;
        private boolean hasSentinel;
        private byte sentinelCount;
        private int sentinelB0, sentinelB1, sentinelB2;

        Stripe() {
            this.keys = new long[INITIAL_STRIPE_CAPACITY];
            Arrays.fill(this.keys, EMPTY_KEY);
            this.counts = new byte[INITIAL_STRIPE_CAPACITY];
            this.box0s = new int[INITIAL_STRIPE_CAPACITY];
            this.box1s = new int[INITIAL_STRIPE_CAPACITY];
            this.box2s = new int[INITIAL_STRIPE_CAPACITY];
            this.resizeThreshold = (INITIAL_STRIPE_CAPACITY * 2) / 3;
        }

        int get(long key, int[] outBoxes3) {
            long stamp = lock.tryOptimisticRead();
            int c = lookupUnsafe(key, outBoxes3);
            if (lock.validate(stamp)) {
                return c;
            }
            stamp = lock.readLock();
            try {
                return lookupUnsafe(key, outBoxes3);
            } finally {
                lock.unlockRead(stamp);
            }
        }

        private int lookupUnsafe(long key, int[] out) {
            if (key == EMPTY_KEY) {
                if (!hasSentinel) return 0;
                out[0] = sentinelB0;
                out[1] = sentinelB1;
                out[2] = sentinelB2;
                return sentinelCount & 0xFF;
            }
            long[] kArr = this.keys;
            byte[] cArr = this.counts;
            int[] b0Arr = this.box0s;
            int[] b1Arr = this.box1s;
            int[] b2Arr = this.box2s;
            int len = kArr.length;
            if (len == 0 || cArr.length != len || b0Arr.length != len || b1Arr.length != len || b2Arr.length != len) {
                return 0;
            }
            int mask = len - 1;
            int idx = slotFor(key, mask);
            for (int probes = 0; probes < len; probes++) {
                long k = kArr[idx];
                if (k == key) {
                    int c = cArr[idx] & 0xFF;
                    out[0] = b0Arr[idx];
                    out[1] = b1Arr[idx];
                    out[2] = b2Arr[idx];
                    return c;
                }
                if (k == EMPTY_KEY) {
                    return 0;
                }
                idx = (idx + 1) & mask;
            }
            return 0;
        }

        boolean put(long key, byte count, int b0, int b1, int b2) {
            long stamp = lock.writeLock();
            try {
                if (key == EMPTY_KEY) {
                    boolean changed = !hasSentinel || sentinelCount != count
                            || sentinelB0 != b0 || sentinelB1 != b1 || sentinelB2 != b2;
                    if (!hasSentinel) {
                        hasSentinel = true;
                        size++;
                    }
                    sentinelCount = count;
                    sentinelB0 = b0;
                    sentinelB1 = b1;
                    sentinelB2 = b2;
                    return changed;
                }
                if (size >= resizeThreshold) {
                    rehash(keys.length << 1);
                }
                int mask = keys.length - 1;
                int idx = slotFor(key, mask);
                while (true) {
                    long k = keys[idx];
                    if (k == EMPTY_KEY) {
                        keys[idx] = key;
                        counts[idx] = count;
                        box0s[idx] = b0;
                        box1s[idx] = b1;
                        box2s[idx] = b2;
                        size++;
                        return true;
                    }
                    if (k == key) {
                        boolean changed = counts[idx] != count
                                || box0s[idx] != b0 || box1s[idx] != b1 || box2s[idx] != b2;
                        counts[idx] = count;
                        box0s[idx] = b0;
                        box1s[idx] = b1;
                        box2s[idx] = b2;
                        return changed;
                    }
                    idx = (idx + 1) & mask;
                }
            } finally {
                lock.unlockWrite(stamp);
            }
        }

        boolean remove(long key) {
            long stamp = lock.writeLock();
            try {
                if (key == EMPTY_KEY) {
                    if (!hasSentinel) return false;
                    hasSentinel = false;
                    sentinelCount = 0;
                    size--;
                    return true;
                }
                int mask = keys.length - 1;
                int idx = slotFor(key, mask);
                while (true) {
                    long k = keys[idx];
                    if (k == EMPTY_KEY) return false;
                    if (k == key) {
                        int hole = idx;
                        int cur = (idx + 1) & mask;
                        while (true) {
                            long ck = keys[cur];
                            if (ck == EMPTY_KEY) break;
                            int ideal = slotFor(ck, mask);
                            if (((cur - ideal) & mask) >= ((cur - hole) & mask)) {
                                keys[hole] = ck;
                                counts[hole] = counts[cur];
                                box0s[hole] = box0s[cur];
                                box1s[hole] = box1s[cur];
                                box2s[hole] = box2s[cur];
                                hole = cur;
                            }
                            cur = (cur + 1) & mask;
                        }
                        keys[hole] = EMPTY_KEY;
                        counts[hole] = 0;
                        size--;
                        return true;
                    }
                    idx = (idx + 1) & mask;
                }
            } finally {
                lock.unlockWrite(stamp);
            }
        }

        void clear() {
            long stamp = lock.writeLock();
            try {
                Arrays.fill(keys, EMPTY_KEY);
                Arrays.fill(counts, (byte) 0);
                hasSentinel = false;
                sentinelCount = 0;
                size = 0;
            } finally {
                lock.unlockWrite(stamp);
            }
        }

        int size() {
            long stamp = lock.tryOptimisticRead();
            int s = this.size;
            if (lock.validate(stamp)) return s;
            stamp = lock.readLock();
            try {
                return this.size;
            } finally {
                lock.unlockRead(stamp);
            }
        }

        private void rehash(int newCap) {
            long[] oldKeys = this.keys;
            byte[] oldCounts = this.counts;
            int[] oldB0 = this.box0s;
            int[] oldB1 = this.box1s;
            int[] oldB2 = this.box2s;

            long[] newKeys = new long[newCap];
            Arrays.fill(newKeys, EMPTY_KEY);
            byte[] newCounts = new byte[newCap];
            int[] newB0 = new int[newCap];
            int[] newB1 = new int[newCap];
            int[] newB2 = new int[newCap];
            int mask = newCap - 1;

            for (int i = 0; i < oldKeys.length; i++) {
                long k = oldKeys[i];
                if (k != EMPTY_KEY) {
                    int idx = slotFor(k, mask);
                    while (newKeys[idx] != EMPTY_KEY) {
                        idx = (idx + 1) & mask;
                    }
                    newKeys[idx] = k;
                    newCounts[idx] = oldCounts[i];
                    newB0[idx] = oldB0[i];
                    newB1[idx] = oldB1[i];
                    newB2[idx] = oldB2[i];
                }
            }
            this.keys = newKeys;
            this.counts = newCounts;
            this.box0s = newB0;
            this.box1s = newB1;
            this.box2s = newB2;
            this.resizeThreshold = (newCap * 2) / 3;
        }
    }
}
