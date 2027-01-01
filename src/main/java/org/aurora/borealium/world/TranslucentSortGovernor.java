package org.aurora.borealium.world;

/**
 * Adaptive translucent BSP sort governor for Sodium's {@code RenderSectionManager}.
 *
 * <p>Sections within {@value #NEAR_IMMEDIATE_DISTANCE} blocks of the camera always sort immediately
 * with zero throttling so nearby water, glass, and portals remain artifact-free. Distant sections
 * (&gt; 64 blocks) use distance-scaled positional and angular hysteresis plus a speed-adaptive
 * per-frame sort budget so rapid camera motion (Elytra flight, fast boating, turning) does not
 * enqueue dozens of redundant BSP sorts per frame.
 *
 * <p>Deferred sections are never dropped permanently: they coalesce into a zero-allocation
 * primitive pending table (preserving {@code isDirect} via sticky bitwise OR) and flush
 * nearest-first as budget becomes available, on camera settle, on teleport, or as soon as the
 * section enters near range, keeping Sodium's direct-sort trigger state machine balanced.
 */
public final class TranslucentSortGovernor {

    public static final double NEAR_IMMEDIATE_DISTANCE = 64.0;
    public static final double NEAR_IMMEDIATE_DISTANCE_SQ = NEAR_IMMEDIATE_DISTANCE * NEAR_IMMEDIATE_DISTANCE;

    public static final double TELEPORT_DISTANCE_SQ = 32.0 * 32.0;
    public static final double FAST_MOVE_DISTANCE_SQ = 1.2 * 1.2;
    public static final double MEDIUM_MOVE_DISTANCE_SQ = 0.35 * 0.35;
    public static final double SETTLE_MOVE_DISTANCE_SQ = 0.05 * 0.05;

    public static final int FAST_DISTANT_BUDGET = 2;
    public static final int MEDIUM_DISTANT_BUDGET = 4;
    public static final int BASE_DISTANT_BUDGET = 8;
    public static final int SETTLED_DISTANT_BUDGET = 16;
    public static final int TELEPORT_FLUSH_BUDGET = 256;

    public static final int HYSTERESIS_WINDOW_FRAMES = 6;
    public static final int MAX_DEFER_FRAMES = 12;
    public static final int SETTLED_FRAME_THRESHOLD = 2;

    @FunctionalInterface
    public interface SortConsumer {
        void accept(long sectionPos, boolean isDirect);
    }

    private final LastSortTable lastSortTable = new LastSortTable(64);
    private final PendingSortTable pendingTable = new PendingSortTable(64);

    // Scratch arrays reused across frames for nearest-first flushing without allocation.
    private long[] flushKeys = new long[32];
    private boolean[] flushDirect = new boolean[32];
    private double[] flushDistSq = new double[32];

    private boolean hasCamera;
    private double camX;
    private double camY;
    private double camZ;

    private long frameIndex;
    private int settledFrames;
    private boolean teleportThisFrame;
    private int distantBudgetThisFrame = BASE_DISTANT_BUDGET;
    private int distantSortsThisFrame;
    private boolean flushing;

    private long totalConsidered;
    private long totalImmediate;
    private long totalDeferred;
    private long totalFlushed;

    public void beginFrame(double cameraX, double cameraY, double cameraZ) {
        if (!this.hasCamera) {
            this.hasCamera = true;
            this.camX = cameraX;
            this.camY = cameraY;
            this.camZ = cameraZ;
            this.frameIndex = 1L;
            this.settledFrames = 0;
            this.teleportThisFrame = false;
            this.distantBudgetThisFrame = BASE_DISTANT_BUDGET;
            this.distantSortsThisFrame = 0;
            return;
        }

        double dx = cameraX - this.camX;
        double dy = cameraY - this.camY;
        double dz = cameraZ - this.camZ;
        double moveDistSq = dx * dx + dy * dy + dz * dz;

        this.camX = cameraX;
        this.camY = cameraY;
        this.camZ = cameraZ;
        this.frameIndex++;
        this.distantSortsThisFrame = 0;

        if (moveDistSq >= TELEPORT_DISTANCE_SQ) {
            this.teleportThisFrame = true;
            this.settledFrames = 0;
            this.distantBudgetThisFrame = TELEPORT_FLUSH_BUDGET;
        } else {
            this.teleportThisFrame = false;
            if (moveDistSq < SETTLE_MOVE_DISTANCE_SQ) {
                this.settledFrames++;
                this.distantBudgetThisFrame = (this.settledFrames >= SETTLED_FRAME_THRESHOLD)
                        ? SETTLED_DISTANT_BUDGET
                        : BASE_DISTANT_BUDGET;
            } else {
                this.settledFrames = 0;
                if (moveDistSq >= FAST_MOVE_DISTANCE_SQ) {
                    this.distantBudgetThisFrame = FAST_DISTANT_BUDGET;
                } else if (moveDistSq >= MEDIUM_MOVE_DISTANCE_SQ) {
                    this.distantBudgetThisFrame = MEDIUM_DISTANT_BUDGET;
                } else {
                    this.distantBudgetThisFrame = BASE_DISTANT_BUDGET;
                }
            }
        }
    }

    /**
     * Decides whether a translucent sort request should execute immediately or be coalesced/deferred.
     *
     * @return {@code true} if the sort has been deferred/coalesced for a later flush (caller should cancel
     *         immediate scheduling); {@code false} if the sort must run immediately.
     */
    public boolean shouldDeferSort(long sectionPos, boolean isDirect, boolean governorEnabled) {
        if (this.flushing || !governorEnabled || !this.hasCamera) {
            return false;
        }

        this.totalConsidered++;

        double cx = sectionCenterX(sectionPos);
        double cy = sectionCenterY(sectionPos);
        double cz = sectionCenterZ(sectionPos);
        double dx = cx - this.camX;
        double dy = cy - this.camY;
        double dz = cz - this.camZ;
        double distSq = dx * dx + dy * dy + dz * dz;

        if (this.teleportThisFrame || distSq <= NEAR_IMMEDIATE_DISTANCE_SQ) {
            this.pendingTable.remove(sectionPos);
            this.lastSortTable.put(sectionPos, this.camX, this.camY, this.camZ, this.frameIndex);
            this.totalImmediate++;
            return false;
        }

        boolean withinHysteresis = isWithinHysteresis(sectionPos, cx, cy, cz, distSq);
        if (withinHysteresis || this.distantSortsThisFrame >= this.distantBudgetThisFrame) {
            this.pendingTable.upsert(sectionPos, isDirect, this.frameIndex);
            this.totalDeferred++;
            return true;
        }

        this.pendingTable.remove(sectionPos);
        this.lastSortTable.put(sectionPos, this.camX, this.camY, this.camZ, this.frameIndex);
        this.distantSortsThisFrame++;
        this.totalImmediate++;
        return false;
    }

    /**
     * Flushes eligible pending distant sorts nearest-first up to this frame's budget (plus any sections
     * that have entered near range or require immediate flush on teleport).
     */
    public int flushPending(SortConsumer consumer, boolean governorEnabled) {
        if (consumer == null || this.pendingTable.size == 0 || !this.hasCamera) {
            return 0;
        }

        if (!governorEnabled || this.teleportThisFrame) {
            return flushAllInternal(consumer);
        }

        int count = 0;
        int remainingDistant = Math.max(0, this.distantBudgetThisFrame - this.distantSortsThisFrame);
        int maxEligibleDistant = (this.settledFrames >= SETTLED_FRAME_THRESHOLD)
                ? this.distantBudgetThisFrame
                : remainingDistant;

        // Pass 1: flush every pending section that moved inside near range (unlimited, zero visual lag)
        // and collect distant candidates for nearest-first selection.
        int tableCap = this.pendingTable.keys.length;
        int nearCount = 0;
        for (int i = 0; i < tableCap; i++) {
            if (this.pendingTable.flags[i] == 0) {
                continue;
            }
            long key = this.pendingTable.keys[i];
            double cx = sectionCenterX(key);
            double cy = sectionCenterY(key);
            double cz = sectionCenterZ(key);
            double dx = cx - this.camX;
            double dy = cy - this.camY;
            double dz = cz - this.camZ;
            double distSq = dx * dx + dy * dy + dz * dz;

            if (distSq <= NEAR_IMMEDIATE_DISTANCE_SQ) {
                ensureFlushCapacity(nearCount + 1);
                this.flushKeys[nearCount] = key;
                this.flushDirect[nearCount] = this.pendingTable.direct[i] != 0;
                this.flushDistSq[nearCount] = distSq;
                nearCount++;
            }
        }

        if (nearCount > 0) {
            count += dispatchBatch(consumer, nearCount, false);
        }

        if (this.pendingTable.size == 0) {
            return count;
        }

        // Collect eligible distant candidates (aged past MAX_DEFER_FRAMES, settled camera, or cleared hysteresis)
        int distCandCount = 0;
        for (int i = 0; i < tableCap; i++) {
            if (this.pendingTable.flags[i] == 0) {
                continue;
            }
            long key = this.pendingTable.keys[i];
            long age = this.frameIndex - this.pendingTable.queuedFrame[i];
            double cx = sectionCenterX(key);
            double cy = sectionCenterY(key);
            double cz = sectionCenterZ(key);
            double dx = cx - this.camX;
            double dy = cy - this.camY;
            double dz = cz - this.camZ;
            double distSq = dx * dx + dy * dy + dz * dz;

            boolean agedOut = age >= MAX_DEFER_FRAMES;
            boolean eligible = agedOut
                    || this.settledFrames >= SETTLED_FRAME_THRESHOLD
                    || !isWithinHysteresis(key, cx, cy, cz, distSq);
            if (!eligible) {
                continue;
            }

            // Overdue entries must still respect a modest cap per frame unless budget allows more,
            // ensuring direct triggers remain balanced without stalling on steady motion.
            if (maxEligibleDistant <= 0 && !agedOut) {
                continue;
            }

            ensureFlushCapacity(distCandCount + 1);
            this.flushKeys[distCandCount] = key;
            this.flushDirect[distCandCount] = this.pendingTable.direct[i] != 0;
            // Prioritize overdue entries before newer distant ones, otherwise nearest-first.
            this.flushDistSq[distCandCount] = agedOut ? (distSq * 0.25) : distSq;
            distCandCount++;
        }

        if (distCandCount == 0) {
            return count;
        }

        // Insertion sort nearest-first (and find at least up to budget/aged limit)
        sortFlushScratch(distCandCount);
        int limit = Math.min(distCandCount, Math.max(maxEligibleDistant, 1));
        count += dispatchBatch(consumer, limit, true);
        return count;
    }

    private int flushAllInternal(SortConsumer consumer) {
        int cap = this.pendingTable.keys.length;
        int n = 0;
        for (int i = 0; i < cap; i++) {
            if (this.pendingTable.flags[i] != 0) {
                long key = this.pendingTable.keys[i];
                double cx = sectionCenterX(key);
                double cy = sectionCenterY(key);
                double cz = sectionCenterZ(key);
                double dx = cx - this.camX;
                double dy = cy - this.camY;
                double dz = cz - this.camZ;
                ensureFlushCapacity(n + 1);
                this.flushKeys[n] = key;
                this.flushDirect[n] = this.pendingTable.direct[i] != 0;
                this.flushDistSq[n] = dx * dx + dy * dy + dz * dz;
                n++;
            }
        }
        if (n == 0) {
            return 0;
        }
        sortFlushScratch(n);
        return dispatchBatch(consumer, n, false);
    }

    private int dispatchBatch(SortConsumer consumer, int n, boolean countDistant) {
        for (int i = 0; i < n; i++) {
            long key = this.flushKeys[i];
            this.pendingTable.remove(key);
            this.lastSortTable.put(key, this.camX, this.camY, this.camZ, this.frameIndex);
        }

        boolean prevFlushing = this.flushing;
        this.flushing = true;
        try {
            for (int i = 0; i < n; i++) {
                consumer.accept(this.flushKeys[i], this.flushDirect[i]);
            }
        } finally {
            this.flushing = prevFlushing;
        }

        if (countDistant) {
            this.distantSortsThisFrame += n;
        }
        this.totalFlushed += n;
        return n;
    }

    private boolean isWithinHysteresis(long sectionPos, double cx, double cy, double cz, double distSq) {
        int slot = this.lastSortTable.findSlot(sectionPos);
        if (slot < 0) {
            return false;
        }
        long elapsed = this.frameIndex - this.lastSortTable.frame[slot];
        if (elapsed >= HYSTERESIS_WINDOW_FRAMES) {
            return false;
        }

        double prevX = this.lastSortTable.camX[slot];
        double prevY = this.lastSortTable.camY[slot];
        double prevZ = this.lastSortTable.camZ[slot];

        double sdx = this.camX - prevX;
        double sdy = this.camY - prevY;
        double sdz = this.camZ - prevZ;
        double shiftSq = sdx * sdx + sdy * sdy + sdz * sdz;

        // Positional threshold: ~6% of distance, clamped to [2.0, 12.0] blocks (squared: [4.0, 144.0]).
        double minShiftSq = distSq * 0.0036;
        if (minShiftSq < 4.0) {
            minShiftSq = 4.0;
        } else if (minShiftSq > 144.0) {
            minShiftSq = 144.0;
        }
        if (shiftSq >= minShiftSq) {
            return false;
        }

        // Angular view-vector change from section center: reject hysteresis if angle exceeds ~2.4..6.3 deg.
        double ax = prevX - cx;
        double ay = prevY - cy;
        double az = prevZ - cz;
        double bx = this.camX - cx;
        double by = this.camY - cy;
        double bz = this.camZ - cz;

        double dot = ax * bx + ay * by + az * bz;
        if (dot <= 0.0) {
            return false;
        }

        double crossX = ay * bz - az * by;
        double crossY = az * bx - ax * bz;
        double crossZ = ax * by - ay * bx;
        double crossSq = crossX * crossX + crossY * crossY + crossZ * crossZ;
        double lenASq = ax * ax + ay * ay + az * az;
        double lenBSq = bx * bx + by * by + bz * bz;

        double sinMaxSq = distSq * 0.00000045;
        if (sinMaxSq < 0.0018) {
            sinMaxSq = 0.0018;
        } else if (sinMaxSq > 0.012) {
            sinMaxSq = 0.012;
        }

        return crossSq <= sinMaxSq * (lenASq * lenBSq);
    }

    public void onSectionRemoved(int sectionX, int sectionY, int sectionZ) {
        long key = packSectionPos(sectionX, sectionY, sectionZ);
        this.pendingTable.remove(key);
        this.lastSortTable.remove(key);
    }

    public void clear() {
        this.pendingTable.clear();
        this.lastSortTable.clear();
        this.hasCamera = false;
        this.frameIndex = 0L;
        this.settledFrames = 0;
        this.teleportThisFrame = false;
        this.distantBudgetThisFrame = BASE_DISTANT_BUDGET;
        this.distantSortsThisFrame = 0;
        this.flushing = false;
    }

    public int pendingCount() {
        return this.pendingTable.size;
    }

    public int trackedSectionCount() {
        return this.lastSortTable.size;
    }

    public int distantBudgetThisFrame() {
        return this.distantBudgetThisFrame;
    }

    public int distantSortsThisFrame() {
        return this.distantSortsThisFrame;
    }

    public boolean isTeleportThisFrame() {
        return this.teleportThisFrame;
    }

    public long totalConsidered() {
        return this.totalConsidered;
    }

    public long totalImmediate() {
        return this.totalImmediate;
    }

    public long totalDeferred() {
        return this.totalDeferred;
    }

    public long totalFlushed() {
        return this.totalFlushed;
    }

    public static long packSectionPos(int x, int y, int z) {
        return (((long) x & 0x3FFFFFL) << 42)
                | (((long) z & 0x3FFFFFL) << 20)
                | ((long) y & 0xFFFFFL);
    }

    public static double sectionCenterX(long sectionPos) {
        int sx = (int) (sectionPos >> 42);
        return (sx << 4) + 8.0;
    }

    public static double sectionCenterY(long sectionPos) {
        int sy = (int) ((sectionPos << 44) >> 44);
        return (sy << 4) + 8.0;
    }

    public static double sectionCenterZ(long sectionPos) {
        int sz = (int) ((sectionPos << 22) >> 42);
        return (sz << 4) + 8.0;
    }

    private void ensureFlushCapacity(int required) {
        if (required <= this.flushKeys.length) {
            return;
        }
        int nextCap = Math.max(required, this.flushKeys.length << 1);
        long[] nextKeys = new long[nextCap];
        boolean[] nextDir = new boolean[nextCap];
        double[] nextDist = new double[nextCap];
        System.arraycopy(this.flushKeys, 0, nextKeys, 0, this.flushKeys.length);
        System.arraycopy(this.flushDirect, 0, nextDir, 0, this.flushDirect.length);
        System.arraycopy(this.flushDistSq, 0, nextDist, 0, this.flushDistSq.length);
        this.flushKeys = nextKeys;
        this.flushDirect = nextDir;
        this.flushDistSq = nextDist;
    }

    private void sortFlushScratch(int n) {
        for (int i = 1; i < n; i++) {
            long k = this.flushKeys[i];
            boolean d = this.flushDirect[i];
            double dist = this.flushDistSq[i];
            int j = i - 1;
            while (j >= 0 && this.flushDistSq[j] > dist) {
                this.flushKeys[j + 1] = this.flushKeys[j];
                this.flushDirect[j + 1] = this.flushDirect[j];
                this.flushDistSq[j + 1] = this.flushDistSq[j];
                j--;
            }
            this.flushKeys[j + 1] = k;
            this.flushDirect[j + 1] = d;
            this.flushDistSq[j + 1] = dist;
        }
    }

    private static int mixSlot(long key, int mask) {
        long h = key * 0x9E3779B97F4A7C15L;
        h ^= (h >>> 32);
        return ((int) h) & mask;
    }

    private static boolean canShiftBackward(int hole, int scan, int natural) {
        return (hole < scan)
                ? (natural <= hole || natural > scan)
                : (natural <= hole && natural > scan);
    }

    private static final class LastSortTable {
        long[] keys;
        byte[] flags;
        double[] camX;
        double[] camY;
        double[] camZ;
        long[] frame;
        int mask;
        int size;

        LastSortTable(int initialCap) {
            int cap = Integer.highestOneBit(Math.max(16, initialCap) - 1) << 1;
            this.keys = new long[cap];
            this.flags = new byte[cap];
            this.camX = new double[cap];
            this.camY = new double[cap];
            this.camZ = new double[cap];
            this.frame = new long[cap];
            this.mask = cap - 1;
        }

        int findSlot(long key) {
            int idx = mixSlot(key, this.mask);
            while (this.flags[idx] != 0) {
                if (this.keys[idx] == key) {
                    return idx;
                }
                idx = (idx + 1) & this.mask;
            }
            return -1;
        }

        void put(long key, double x, double y, double z, long frameIdx) {
            if ((this.size + 1) * 4 >= this.keys.length * 3) {
                rehash(this.keys.length << 1);
            }
            int idx = mixSlot(key, this.mask);
            while (this.flags[idx] != 0) {
                if (this.keys[idx] == key) {
                    this.camX[idx] = x;
                    this.camY[idx] = y;
                    this.camZ[idx] = z;
                    this.frame[idx] = frameIdx;
                    return;
                }
                idx = (idx + 1) & this.mask;
            }
            this.keys[idx] = key;
            this.flags[idx] = 1;
            this.camX[idx] = x;
            this.camY[idx] = y;
            this.camZ[idx] = z;
            this.frame[idx] = frameIdx;
            this.size++;
        }

        void remove(long key) {
            int idx = findSlot(key);
            if (idx < 0) {
                return;
            }
            int hole = idx;
            int scan = (hole + 1) & this.mask;
            while (this.flags[scan] != 0) {
                int natural = mixSlot(this.keys[scan], this.mask);
                if (canShiftBackward(hole, scan, natural)) {
                    this.keys[hole] = this.keys[scan];
                    this.flags[hole] = 1;
                    this.camX[hole] = this.camX[scan];
                    this.camY[hole] = this.camY[scan];
                    this.camZ[hole] = this.camZ[scan];
                    this.frame[hole] = this.frame[scan];
                    hole = scan;
                }
                scan = (scan + 1) & this.mask;
            }
            this.flags[hole] = 0;
            this.size--;
        }

        void clear() {
            if (this.size > 0) {
                java.util.Arrays.fill(this.flags, (byte) 0);
                this.size = 0;
            }
        }

        private void rehash(int newCap) {
            long[] oldKeys = this.keys;
            byte[] oldFlags = this.flags;
            double[] oldX = this.camX;
            double[] oldY = this.camY;
            double[] oldZ = this.camZ;
            long[] oldFrame = this.frame;

            this.keys = new long[newCap];
            this.flags = new byte[newCap];
            this.camX = new double[newCap];
            this.camY = new double[newCap];
            this.camZ = new double[newCap];
            this.frame = new long[newCap];
            this.mask = newCap - 1;
            this.size = 0;

            for (int i = 0; i < oldKeys.length; i++) {
                if (oldFlags[i] != 0) {
                    put(oldKeys[i], oldX[i], oldY[i], oldZ[i], oldFrame[i]);
                }
            }
        }
    }

    private static final class PendingSortTable {
        long[] keys;
        byte[] flags;
        byte[] direct;
        long[] queuedFrame;
        int mask;
        int size;

        PendingSortTable(int initialCap) {
            int cap = Integer.highestOneBit(Math.max(16, initialCap) - 1) << 1;
            this.keys = new long[cap];
            this.flags = new byte[cap];
            this.direct = new byte[cap];
            this.queuedFrame = new long[cap];
            this.mask = cap - 1;
        }

        void upsert(long key, boolean isDirect, long frameIdx) {
            if ((this.size + 1) * 4 >= this.keys.length * 3) {
                rehash(this.keys.length << 1);
            }
            int idx = mixSlot(key, this.mask);
            while (this.flags[idx] != 0) {
                if (this.keys[idx] == key) {
                    if (isDirect) {
                        this.direct[idx] = 1;
                    }
                    return;
                }
                idx = (idx + 1) & this.mask;
            }
            this.keys[idx] = key;
            this.flags[idx] = 1;
            this.direct[idx] = isDirect ? (byte) 1 : (byte) 0;
            this.queuedFrame[idx] = frameIdx;
            this.size++;
        }

        void remove(long key) {
            int idx = mixSlot(key, this.mask);
            int found = -1;
            while (this.flags[idx] != 0) {
                if (this.keys[idx] == key) {
                    found = idx;
                    break;
                }
                idx = (idx + 1) & this.mask;
            }
            if (found < 0) {
                return;
            }
            int hole = found;
            int scan = (hole + 1) & this.mask;
            while (this.flags[scan] != 0) {
                int natural = mixSlot(this.keys[scan], this.mask);
                if (canShiftBackward(hole, scan, natural)) {
                    this.keys[hole] = this.keys[scan];
                    this.flags[hole] = 1;
                    this.direct[hole] = this.direct[scan];
                    this.queuedFrame[hole] = this.queuedFrame[scan];
                    hole = scan;
                }
                scan = (scan + 1) & this.mask;
            }
            this.flags[hole] = 0;
            this.size--;
        }

        void clear() {
            if (this.size > 0) {
                java.util.Arrays.fill(this.flags, (byte) 0);
                this.size = 0;
            }
        }

        private void rehash(int newCap) {
            long[] oldKeys = this.keys;
            byte[] oldFlags = this.flags;
            byte[] oldDir = this.direct;
            long[] oldFrame = this.queuedFrame;

            this.keys = new long[newCap];
            this.flags = new byte[newCap];
            this.direct = new byte[newCap];
            this.queuedFrame = new long[newCap];
            this.mask = newCap - 1;
            this.size = 0;

            for (int i = 0; i < oldKeys.length; i++) {
                if (oldFlags[i] != 0) {
                    int idx = mixSlot(oldKeys[i], this.mask);
                    while (this.flags[idx] != 0) {
                        idx = (idx + 1) & this.mask;
                    }
                    this.keys[idx] = oldKeys[i];
                    this.flags[idx] = 1;
                    this.direct[idx] = oldDir[i];
                    this.queuedFrame[idx] = oldFrame[i];
                    this.size++;
                }
            }
        }
    }
}
