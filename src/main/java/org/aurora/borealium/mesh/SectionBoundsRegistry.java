package org.aurora.borealium.mesh;

import org.aurora.borealium.cull.SectionCullSorter;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;

/**
 * Lock-free optimistic-read, zero-boxing long-keyed registry storing tight per-section AABBs.
 *
 * <p>Uses 64 stripes with explicit 128-byte-padded inline seqlocks (eliminating Apple M4 L1/L2
 * cache-line false sharing across P-clusters even after ZGC compaction) and flat primitive
 * {@code float[cap * 6]} storage (zero {@link SectionBounds} allocation on {@code put}, zero
 * ZGC pointer chasing on {@link #getInto} / {@link #fillCullSorter}).</p>
 *
 * <p>Keys use Minecraft's exact {@code SectionPos.asLong(sectionX, sectionY, sectionZ)} encoding.</p>
 */
public final class SectionBoundsRegistry {
    public static final SectionBoundsRegistry INSTANCE = new SectionBoundsRegistry();

    private static final int STRIPE_COUNT = 64;
    private static final int STRIPE_MASK = STRIPE_COUNT - 1;
    private static final int INITIAL_STRIPE_CAPACITY = 64;
    private static final long EMPTY_KEY = Long.MIN_VALUE;

    private final Stripe[] stripes;
    private volatile boolean hasAnyEntry;

    public SectionBoundsRegistry() {
        this.stripes = new Stripe[STRIPE_COUNT];
        for (int i = 0; i < STRIPE_COUNT; i++) {
            this.stripes[i] = new Stripe();
        }
    }

    /**
     * Exact match for {@code net.minecraft.core.SectionPos.asLong(int x, int y, int z)} in MC 26.3.
     */
    public static long packSectionPos(int sectionX, int sectionY, int sectionZ) {
        return (((long) sectionX & 0x3FFFFFL) << 42)
                | ((long) sectionY & 0xFFFFFL)
                | (((long) sectionZ & 0x3FFFFFL) << 20);
    }

    public void put(long sectionKey, SectionBounds bounds) {
        if (bounds == null) {
            remove(sectionKey);
            return;
        }
        put(sectionKey, bounds.minX(), bounds.minY(), bounds.minZ(),
                bounds.maxX(), bounds.maxY(), bounds.maxZ());
    }

    public void put(long sectionKey, float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        long h = mix64(sectionKey);
        stripes[(int) (h & STRIPE_MASK)].put(sectionKey, (int) (h >>> 6), minX, minY, minZ, maxX, maxY, maxZ);
        if (!hasAnyEntry) {
            hasAnyEntry = true;
        }
    }

    /**
     * Lock-free hint returning {@code false} when no bounds have been inserted since creation or
     * the last {@link #clear()}, allowing hot loops to skip stripe probes completely.
     */
    public boolean hasEntries() {
        return hasAnyEntry;
    }

    public void put(int sectionX, int sectionY, int sectionZ,
                    float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        put(packSectionPos(sectionX, sectionY, sectionZ), minX, minY, minZ, maxX, maxY, maxZ);
    }

    /**
     * Zero-allocation lookup writing {@code [minX, minY, minZ, maxX, maxY, maxZ]} into {@code out6}.
     *
     * @return {@code true} if the section key was present
     */
    public boolean getInto(long sectionKey, float[] out6) {
        long h = mix64(sectionKey);
        return stripes[(int) (h & STRIPE_MASK)].getInto(sectionKey, (int) (h >>> 6), out6);
    }

    public boolean getInto(int sectionX, int sectionY, int sectionZ, float[] out6) {
        return getInto(packSectionPos(sectionX, sectionY, sectionZ), out6);
    }

    /**
     * Zero-allocation lookup writing world/camera-relative bounds directly into {@link SectionCullSorter}.
     */
    public boolean fillCullSorter(
            long sectionKey,
            SectionCullSorter sorter,
            int slot,
            float baseX, float baseY, float baseZ,
            float epsilon
    ) {
        long h = mix64(sectionKey);
        return stripes[(int) (h & STRIPE_MASK)].fillCullSorter(
                sectionKey, (int) (h >>> 6), sorter, slot, baseX, baseY, baseZ, epsilon);
    }

    public SectionBounds get(long sectionKey) {
        long h = mix64(sectionKey);
        return stripes[(int) (h & STRIPE_MASK)].get(sectionKey, (int) (h >>> 6));
    }

    public SectionBounds get(int sectionX, int sectionY, int sectionZ) {
        return get(packSectionPos(sectionX, sectionY, sectionZ));
    }

    public boolean remove(long sectionKey) {
        long h = mix64(sectionKey);
        return stripes[(int) (h & STRIPE_MASK)].remove(sectionKey, (int) (h >>> 6));
    }

    public boolean remove(int sectionX, int sectionY, int sectionZ) {
        return remove(packSectionPos(sectionX, sectionY, sectionZ));
    }

    public void clear() {
        hasAnyEntry = false;
        for (Stripe stripe : stripes) {
            stripe.clear();
        }
    }

    public int size() {
        int total = 0;
        for (Stripe stripe : stripes) {
            total += stripe.size();
        }
        return total;
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private static int slotForKey(long key, int mask) {
        return (int) ((mix64(key) >>> 6) & mask);
    }

    /**
     * Single stripe with an inline 128-byte-padded seqlock and flat primitive {@code float[cap * 6]}
     * bounds storage. Total footprint exceeds 256 bytes so two stripes can never share an Apple M4
     * 128-byte cache line even after ZGC relocation.
     */
    private static final class Stripe {
        private static final VarHandle SEQ_VH;

        static {
            try {
                SEQ_VH = MethodHandles.lookup().findVarHandle(Stripe.class, "seq", long.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        // 128-byte leading cache-line guard before seqlock counter
        @SuppressWarnings("unused")
        private long pre0, pre1, pre2, pre3, pre4, pre5, pre6, pre7,
                     pre8, pre9, pre10, pre11, pre12, pre13, pre14, pre15;

        // Even = quiescent, Odd = exclusive writer active
        private volatile long seq;

        // 128-byte trailing cache-line guard after seqlock counter
        @SuppressWarnings("unused")
        private long post0, post1, post2, post3, post4, post5, post6, post7,
                     post8, post9, post10, post11, post12, post13, post14, post15;

        private long[] keys;
        private float[] bounds;
        private int size;
        private int resizeThreshold;
        private boolean hasSentinelKey;
        private float sMinX, sMinY, sMinZ, sMaxX, sMaxY, sMaxZ;

        Stripe() {
            this.keys = new long[INITIAL_STRIPE_CAPACITY];
            Arrays.fill(this.keys, EMPTY_KEY);
            this.bounds = new float[INITIAL_STRIPE_CAPACITY * 6];
            this.resizeThreshold = (INITIAL_STRIPE_CAPACITY * 2) / 3;
        }

        private long lockWrite() {
            for (;;) {
                long s = (long) SEQ_VH.getOpaque(this);
                if ((s & 1L) == 0L && SEQ_VH.compareAndSet(this, s, s + 1L)) {
                    return s;
                }
                Thread.onSpinWait();
            }
        }

        private void unlockWrite(long prevEvenSeq) {
            SEQ_VH.setRelease(this, prevEvenSeq + 2L);
        }

        boolean getInto(long key, int slotHash, float[] out6) {
            for (;;) {
                long s0 = (long) SEQ_VH.getAcquire(this);
                if ((s0 & 1L) != 0L) {
                    Thread.onSpinWait();
                    continue;
                }

                boolean found = false;
                float x0 = 0f, y0 = 0f, z0 = 0f, x1 = 0f, y1 = 0f, z1 = 0f;

                if (key == EMPTY_KEY) {
                    if (this.hasSentinelKey) {
                        x0 = this.sMinX; y0 = this.sMinY; z0 = this.sMinZ;
                        x1 = this.sMaxX; y1 = this.sMaxY; z1 = this.sMaxZ;
                        found = true;
                    }
                } else {
                    long[] kArr = this.keys;
                    float[] bArr = this.bounds;
                    int len = kArr.length;
                    if (len == 0 || bArr.length != len * 6) {
                        Thread.onSpinWait();
                        continue;
                    }
                    int mask = len - 1;
                    int idx = slotHash & mask;
                    for (int probes = 0; probes < len; probes++) {
                        long k = kArr[idx];
                        if (k == key) {
                            int base = idx * 6;
                            x0 = bArr[base];
                            y0 = bArr[base + 1];
                            z0 = bArr[base + 2];
                            x1 = bArr[base + 3];
                            y1 = bArr[base + 4];
                            z1 = bArr[base + 5];
                            found = true;
                            break;
                        }
                        if (k == EMPTY_KEY) {
                            break;
                        }
                        idx = (idx + 1) & mask;
                    }
                }

                VarHandle.loadLoadFence();
                long s1 = (long) SEQ_VH.getOpaque(this);
                if (s0 == s1) {
                    if (found) {
                        out6[0] = x0; out6[1] = y0; out6[2] = z0;
                        out6[3] = x1; out6[4] = y1; out6[5] = z1;
                    }
                    return found;
                }
            }
        }

        boolean fillCullSorter(
                long key, int slotHash,
                SectionCullSorter sorter, int slot,
                float baseX, float baseY, float baseZ, float epsilon
        ) {
            for (;;) {
                long s0 = (long) SEQ_VH.getAcquire(this);
                if ((s0 & 1L) != 0L) {
                    Thread.onSpinWait();
                    continue;
                }

                boolean found = false;
                float x0 = 0f, y0 = 0f, z0 = 0f, x1 = 0f, y1 = 0f, z1 = 0f;

                if (key == EMPTY_KEY) {
                    if (this.hasSentinelKey) {
                        x0 = this.sMinX; y0 = this.sMinY; z0 = this.sMinZ;
                        x1 = this.sMaxX; y1 = this.sMaxY; z1 = this.sMaxZ;
                        found = true;
                    }
                } else {
                    long[] kArr = this.keys;
                    float[] bArr = this.bounds;
                    int len = kArr.length;
                    if (len == 0 || bArr.length != len * 6) {
                        Thread.onSpinWait();
                        continue;
                    }
                    int mask = len - 1;
                    int idx = slotHash & mask;
                    for (int probes = 0; probes < len; probes++) {
                        long k = kArr[idx];
                        if (k == key) {
                            int base = idx * 6;
                            x0 = bArr[base];
                            y0 = bArr[base + 1];
                            z0 = bArr[base + 2];
                            x1 = bArr[base + 3];
                            y1 = bArr[base + 4];
                            z1 = bArr[base + 5];
                            found = true;
                            break;
                        }
                        if (k == EMPTY_KEY) {
                            break;
                        }
                        idx = (idx + 1) & mask;
                    }
                }

                VarHandle.loadLoadFence();
                long s1 = (long) SEQ_VH.getOpaque(this);
                if (s0 == s1) {
                    if (found) {
                        if (x0 <= x1 && y0 <= y1 && z0 <= z1) {
                            sorter.setSectionBounds(
                                    slot,
                                    baseX + x0 - epsilon, baseY + y0 - epsilon, baseZ + z0 - epsilon,
                                    baseX + x1 + epsilon, baseY + y1 + epsilon, baseZ + z1 + epsilon
                            );
                        } else {
                            sorter.setSectionBounds(
                                    slot,
                                    baseX + x0, baseY + y0, baseZ + z0,
                                    baseX + x1, baseY + y1, baseZ + z1
                            );
                        }
                    }
                    return found;
                }
            }
        }

        SectionBounds get(long key, int slotHash) {
            for (;;) {
                long s0 = (long) SEQ_VH.getAcquire(this);
                if ((s0 & 1L) != 0L) {
                    Thread.onSpinWait();
                    continue;
                }

                boolean found = false;
                float x0 = 0f, y0 = 0f, z0 = 0f, x1 = 0f, y1 = 0f, z1 = 0f;

                if (key == EMPTY_KEY) {
                    if (this.hasSentinelKey) {
                        x0 = this.sMinX; y0 = this.sMinY; z0 = this.sMinZ;
                        x1 = this.sMaxX; y1 = this.sMaxY; z1 = this.sMaxZ;
                        found = true;
                    }
                } else {
                    long[] kArr = this.keys;
                    float[] bArr = this.bounds;
                    int len = kArr.length;
                    if (len == 0 || bArr.length != len * 6) {
                        Thread.onSpinWait();
                        continue;
                    }
                    int mask = len - 1;
                    int idx = slotHash & mask;
                    for (int probes = 0; probes < len; probes++) {
                        long k = kArr[idx];
                        if (k == key) {
                            int base = idx * 6;
                            x0 = bArr[base];
                            y0 = bArr[base + 1];
                            z0 = bArr[base + 2];
                            x1 = bArr[base + 3];
                            y1 = bArr[base + 4];
                            z1 = bArr[base + 5];
                            found = true;
                            break;
                        }
                        if (k == EMPTY_KEY) {
                            break;
                        }
                        idx = (idx + 1) & mask;
                    }
                }

                VarHandle.loadLoadFence();
                long s1 = (long) SEQ_VH.getOpaque(this);
                if (s0 == s1) {
                    return found ? new SectionBounds(x0, y0, z0, x1, y1, z1) : null;
                }
            }
        }

        void put(long key, int slotHash,
                 float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
            long stamp = lockWrite();
            try {
                if (key == EMPTY_KEY) {
                    if (!hasSentinelKey) {
                        hasSentinelKey = true;
                        size++;
                    }
                    sMinX = minX; sMinY = minY; sMinZ = minZ;
                    sMaxX = maxX; sMaxY = maxY; sMaxZ = maxZ;
                    return;
                }
                if (size >= resizeThreshold) {
                    rehash(keys.length << 1);
                }
                long[] kArr = this.keys;
                float[] bArr = this.bounds;
                int mask = kArr.length - 1;
                int idx = slotHash & mask;
                while (true) {
                    long k = kArr[idx];
                    if (k == EMPTY_KEY) {
                        kArr[idx] = key;
                        int base = idx * 6;
                        bArr[base]     = minX;
                        bArr[base + 1] = minY;
                        bArr[base + 2] = minZ;
                        bArr[base + 3] = maxX;
                        bArr[base + 4] = maxY;
                        bArr[base + 5] = maxZ;
                        size++;
                        return;
                    }
                    if (k == key) {
                        int base = idx * 6;
                        bArr[base]     = minX;
                        bArr[base + 1] = minY;
                        bArr[base + 2] = minZ;
                        bArr[base + 3] = maxX;
                        bArr[base + 4] = maxY;
                        bArr[base + 5] = maxZ;
                        return;
                    }
                    idx = (idx + 1) & mask;
                }
            } finally {
                unlockWrite(stamp);
            }
        }

        boolean remove(long key, int slotHash) {
            long stamp = lockWrite();
            try {
                if (key == EMPTY_KEY) {
                    if (!hasSentinelKey) {
                        return false;
                    }
                    hasSentinelKey = false;
                    size--;
                    return true;
                }
                long[] kArr = this.keys;
                float[] bArr = this.bounds;
                int mask = kArr.length - 1;
                int idx = slotHash & mask;
                while (true) {
                    long k = kArr[idx];
                    if (k == EMPTY_KEY) {
                        return false;
                    }
                    if (k == key) {
                        /* Backward-shift deletion preserves probe chains with zero tombstones. */
                        int hole = idx;
                        int cur = (idx + 1) & mask;
                        while (true) {
                            long ck = kArr[cur];
                            if (ck == EMPTY_KEY) {
                                break;
                            }
                            int ideal = slotForKey(ck, mask);
                            if (((cur - ideal) & mask) >= ((cur - hole) & mask)) {
                                kArr[hole] = ck;
                                int dstBase = hole * 6;
                                int srcBase = cur * 6;
                                bArr[dstBase]     = bArr[srcBase];
                                bArr[dstBase + 1] = bArr[srcBase + 1];
                                bArr[dstBase + 2] = bArr[srcBase + 2];
                                bArr[dstBase + 3] = bArr[srcBase + 3];
                                bArr[dstBase + 4] = bArr[srcBase + 4];
                                bArr[dstBase + 5] = bArr[srcBase + 5];
                                hole = cur;
                            }
                            cur = (cur + 1) & mask;
                        }
                        kArr[hole] = EMPTY_KEY;
                        size--;
                        return true;
                    }
                    idx = (idx + 1) & mask;
                }
            } finally {
                unlockWrite(stamp);
            }
        }

        void clear() {
            long stamp = lockWrite();
            try {
                Arrays.fill(keys, EMPTY_KEY);
                hasSentinelKey = false;
                size = 0;
            } finally {
                unlockWrite(stamp);
            }
        }

        int size() {
            for (;;) {
                long s0 = (long) SEQ_VH.getAcquire(this);
                if ((s0 & 1L) != 0L) {
                    Thread.onSpinWait();
                    continue;
                }
                int s = this.size;
                VarHandle.loadLoadFence();
                long s1 = (long) SEQ_VH.getOpaque(this);
                if (s0 == s1) {
                    return s;
                }
            }
        }

        private void rehash(int newCap) {
            long[] oldKeys = this.keys;
            float[] oldBounds = this.bounds;
            long[] newKeys = new long[newCap];
            Arrays.fill(newKeys, EMPTY_KEY);
            float[] newBounds = new float[newCap * 6];
            int mask = newCap - 1;

            for (int i = 0; i < oldKeys.length; i++) {
                long k = oldKeys[i];
                if (k != EMPTY_KEY) {
                    int idx = slotForKey(k, mask);
                    while (newKeys[idx] != EMPTY_KEY) {
                        idx = (idx + 1) & mask;
                    }
                    newKeys[idx] = k;
                    int dstBase = idx * 6;
                    int srcBase = i * 6;
                    newBounds[dstBase]     = oldBounds[srcBase];
                    newBounds[dstBase + 1] = oldBounds[srcBase + 1];
                    newBounds[dstBase + 2] = oldBounds[srcBase + 2];
                    newBounds[dstBase + 3] = oldBounds[srcBase + 3];
                    newBounds[dstBase + 4] = oldBounds[srcBase + 4];
                    newBounds[dstBase + 5] = oldBounds[srcBase + 5];
                }
            }
            this.keys = newKeys;
            this.bounds = newBounds;
            this.resizeThreshold = (newCap * 2) / 3;
        }
    }
}
