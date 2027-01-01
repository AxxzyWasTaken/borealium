package org.aurora.borealium.uma;

import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * Aggressively coalesces {@code CopyCommand}-style buffer copies across adjacent, overlapping,
 * out-of-order (such as {@code BufferArena.alloc}'s descending offsets), and multi-buffer queues.
 *
 * <p>Co-linear runs are merged purely in metadata with zero memory copies. Out-of-order,
 * partially overlapping, or small-gap runs can be repacked in original sequence order into a
 * single contiguous staging slice so Honeykrisp/Vulkan records a single {@code vkCmdCopyBuffer}
 * and transfer barrier per coalesced run.</p>
 *
 * <p>For live staging flushes on the render thread, {@link Scratch} and {@link RingCursor} provide
 * a 100% zero-allocation primitive-array execution engine backed by FastUtil
 * {@link Reference2IntOpenHashMap}.</p>
 */
public final class UmaCopyCoalescer {
    public static final long DEFAULT_MAX_REPACK_GROUP_BYTES = 2L * 1024L * 1024L; // 2 MiB
    public static final long DEFAULT_MAX_BYTES_PER_SAVED_COPY = 1024L * 1024L;   // 1 MiB per saved barrier

    private static final Comparator<CopySpec> BY_WRITE_OFFSET_THEN_SEQ = (a, b) -> {
        int cmp = Long.compare(a.writeOffset(), b.writeOffset());
        return cmp != 0 ? cmp : Integer.compare(a.seq(), b.seq());
    };

    private static final Comparator<CopySpec> BY_SEQ = Comparator.comparingInt(CopySpec::seq);

    private UmaCopyCoalescer() {}

    public record CopySpec(
            Object buffer,
            long readOffset,
            long writeOffset,
            long bytes,
            int seq
    ) {
        public long writeEnd() {
            return this.writeOffset + this.bytes;
        }

        public long readEnd() {
            return this.readOffset + this.bytes;
        }
    }

    public record CoalescedCopy(
            Object buffer,
            long readOffset,
            long writeOffset,
            long bytes,
            boolean repacked,
            List<CopySpec> sources
    ) {}

    public record Result(
            List<CoalescedCopy> commands,
            int inputCount,
            int outputCount,
            int copiesSaved,
            long totalCopyBytes
    ) {}

    @FunctionalInterface
    public interface StagingAllocator {
        /**
         * Attempts to reserve {@code bytes} contiguous staging ring bytes for repacking.
         *
         * @return starting staging offset >= 0, or -1 if insufficient ring space is available.
         */
        long tryAllocate(int bytes);
    }

    /**
     * Reusable zero-allocation ring cursor replacing per-flush lambda + boxed array captures.
     */
    public static final class RingCursor {
        public int capacity;
        public int pos;
        public int remaining;
        public long extraBytes;

        public void reset(int capacity, int pos, int remaining) {
            this.capacity = capacity;
            this.pos = pos >= capacity ? 0 : Math.max(0, pos);
            this.remaining = Math.max(0, remaining);
            this.extraBytes = 0L;
        }

        public long tryAllocate(int needed) {
            if (needed <= 0 || needed > this.capacity) {
                return -1L;
            }
            int curPos = this.pos;
            int curRem = this.remaining;
            int tailAvail = Math.min(curRem, this.capacity - curPos);
            int skip = (needed <= tailAvail) ? 0 : tailAvail;
            int totalNeed = skip + needed;
            if (totalNeed > curRem) {
                return -1L;
            }
            int writePos = (skip == 0) ? curPos : 0;
            int nextPos = writePos + needed;
            if (nextPos >= this.capacity) {
                nextPos = 0;
            }
            this.pos = nextPos;
            this.remaining = curRem - totalNeed;
            this.extraBytes += totalNeed;
            return writePos;
        }
    }

    /**
     * Reusable zero-allocation primitive-array coalescing engine for {@code MappedStagingBuffer.flush}.
     *
     * <p>All internal arrays grow lazily by doubling and are reused across frames; steady-state
     * flushes allocate 0 bytes on the JVM heap.</p>
     */
    public static final class Scratch {
        private static final int INITIAL_CAP = 64;
        private static final int INITIAL_BUF_CAP = 16;

        // Input copy commands (SoA)
        private Object[] inBuf = new Object[INITIAL_CAP];
        private long[] inRead = new long[INITIAL_CAP];
        private long[] inWrite = new long[INITIAL_CAP];
        private long[] inBytes = new long[INITIAL_CAP];
        private int[] inSeq = new int[INITIAL_CAP];
        private int[] inNext = new int[INITIAL_CAP];
        private int inCount;
        private int highInCount;

        // Per-buffer grouping (reference identity, zero boxing)
        private final Reference2IntOpenHashMap<Object> bufMap = new Reference2IntOpenHashMap<>(INITIAL_BUF_CAP);
        private Object[] bufObjs = new Object[INITIAL_BUF_CAP];
        private int[] bufHead = new int[INITIAL_BUF_CAP];
        private int[] bufTail = new int[INITIAL_BUF_CAP];
        private int[] bufLen = new int[INITIAL_BUF_CAP];
        private int bufCount;
        private int highBufCount;

        // Per-buffer working index arrays
        private int[] workIdx = new int[INITIAL_CAP];
        private int[] activeIdx = new int[INITIAL_CAP];
        private boolean[] shadowed = new boolean[INITIAL_CAP];

        // Output coalesced copies (SoA)
        private Object[] outBuf = new Object[INITIAL_CAP];
        private long[] outRead = new long[INITIAL_CAP];
        private long[] outWrite = new long[INITIAL_CAP];
        private long[] outBytes = new long[INITIAL_CAP];
        private boolean[] outRepacked = new boolean[INITIAL_CAP];
        private int[] outRepackStart = new int[INITIAL_CAP];
        private int[] outRepackCount = new int[INITIAL_CAP];
        private int outCount;
        private int highOutCount;

        // Flat index pool of source commands for repacked outputs
        private int[] repackSrcIdx = new int[INITIAL_CAP];
        private int repackSrcCount;

        private int submittedCount;
        private long totalCopyBytes;

        public Scratch() {
            this.bufMap.defaultReturnValue(-1);
        }

        public void reset() {
            if (this.highInCount > 0) {
                Arrays.fill(this.inBuf, 0, this.highInCount, null);
                this.highInCount = 0;
            }
            if (this.highBufCount > 0) {
                Arrays.fill(this.bufObjs, 0, this.highBufCount, null);
                this.highBufCount = 0;
            }
            if (this.highOutCount > 0) {
                Arrays.fill(this.outBuf, 0, this.highOutCount, null);
                this.highOutCount = 0;
            }
            if (!this.bufMap.isEmpty()) {
                this.bufMap.clear();
            }
            this.inCount = 0;
            this.bufCount = 0;
            this.outCount = 0;
            this.repackSrcCount = 0;
            this.submittedCount = 0;
            this.totalCopyBytes = 0L;
        }

        public void add(Object buffer, long readOffset, long writeOffset, long bytes, int seq) {
            this.submittedCount++;
            if (bytes <= 0L) {
                return;
            }
            int idx = this.inCount;
            if (idx >= this.inBuf.length) {
                growInputs(idx + 1);
            }
            this.inBuf[idx] = buffer;
            this.inRead[idx] = readOffset;
            this.inWrite[idx] = writeOffset;
            this.inBytes[idx] = bytes;
            this.inSeq[idx] = seq;
            this.inNext[idx] = -1;
            this.inCount = idx + 1;
            if (this.inCount > this.highInCount) {
                this.highInCount = this.inCount;
            }

            int bIdx = this.bufMap.getInt(buffer);
            if (bIdx < 0) {
                bIdx = this.bufCount;
                if (bIdx >= this.bufObjs.length) {
                    growBuffers(bIdx + 1);
                }
                this.bufMap.put(buffer, bIdx);
                this.bufObjs[bIdx] = buffer;
                this.bufHead[bIdx] = idx;
                this.bufTail[bIdx] = idx;
                this.bufLen[bIdx] = 1;
                this.bufCount = bIdx + 1;
                if (this.bufCount > this.highBufCount) {
                    this.highBufCount = this.bufCount;
                }
            } else {
                this.inNext[this.bufTail[bIdx]] = idx;
                this.bufTail[bIdx] = idx;
                this.bufLen[bIdx]++;
            }
        }

        public int coalesce(
                long maxGapBytes,
                long maxRepackGroupBytes,
                long maxBytesPerSavedCopy,
                RingCursor ring
        ) {
            this.outCount = 0;
            this.repackSrcCount = 0;
            this.totalCopyBytes = 0L;

            if (this.bufCount == 0) {
                return 0;
            }
            long clampedGap = Math.max(0L, maxGapBytes);

            for (int b = 0; b < this.bufCount; b++) {
                Object buf = this.bufObjs[b];
                int n = this.bufLen[b];
                if (n == 1) {
                    int only = this.bufHead[b];
                    emitCopy(buf, this.inRead[only], this.inWrite[only], this.inBytes[only], false, 0, 0);
                    continue;
                }
                coalesceBufferGroup(b, buf, n, clampedGap, maxRepackGroupBytes, maxBytesPerSavedCopy, ring);
            }

            long total = 0L;
            for (int i = 0; i < this.outCount; i++) {
                total += this.outBytes[i];
            }
            this.totalCopyBytes = total;
            return this.outCount;
        }

        public int inputCount() {
            return this.submittedCount;
        }

        public int outputCount() {
            return this.outCount;
        }

        public int copiesSaved() {
            return Math.max(0, this.submittedCount - this.outCount);
        }

        public long totalCopyBytes() {
            return this.totalCopyBytes;
        }

        public Object outBuffer(int i) {
            return this.outBuf[i];
        }

        public long outReadOffset(int i) {
            return this.outRead[i];
        }

        public long outWriteOffset(int i) {
            return this.outWrite[i];
        }

        public long outBytes(int i) {
            return this.outBytes[i];
        }

        public boolean outRepacked(int i) {
            return this.outRepacked[i];
        }

        /**
         * Copies all source ranges of repacked output {@code outIndex} in sequence order into its
         * contiguous staging slice at {@code stagingBaseAddr + outReadOffset(outIndex)}.
         */
        public void materializeRepack(long stagingBaseAddr, int outIndex) {
            if (!this.outRepacked[outIndex] || stagingBaseAddr == 0L) {
                return;
            }
            long dstBase = stagingBaseAddr + this.outRead[outIndex];
            long copyWriteBase = this.outWrite[outIndex];
            int start = this.outRepackStart[outIndex];
            int end = start + this.outRepackCount[outIndex];
            long cursorEnd = 0L;
            for (int i = start; i < end; i++) {
                int src = this.repackSrcIdx[i];
                long relOff = this.inWrite[src] - copyWriteBase;
                if (relOff > cursorEnd) {
                    UmaNative.zero(dstBase + cursorEnd, relOff - cursorEnd);
                }
                long len = this.inBytes[src];
                UmaNative.streamCopy(stagingBaseAddr + this.inRead[src], dstBase + relOff, len);
                long srcEnd = relOff + len;
                if (srcEnd > cursorEnd) {
                    cursorEnd = srcEnd;
                }
            }
        }

        private void coalesceBufferGroup(
                int bIdx,
                Object buf,
                int n,
                long maxGapBytes,
                long maxRepackGroupBytes,
                long maxBytesPerSavedCopy,
                RingCursor ring
        ) {
            ensureWorkCapacity(n);
            int[] w = this.workIdx;
            int k = 0;
            for (int cur = this.bufHead[bIdx]; cur >= 0; cur = this.inNext[cur]) {
                w[k++] = cur;
            }
            sortIndicesByWriteThenSeq(w, 0, n);

            int runStartPos = 0;
            long runEnd = this.inWrite[w[0]] + this.inBytes[w[0]];

            for (int i = 1; i < n; i++) {
                int idx = w[i];
                long wOff = this.inWrite[idx];
                boolean mergeable = (wOff <= runEnd) || ((wOff - runEnd) <= maxGapBytes);
                if (mergeable) {
                    long nextEnd = wOff + this.inBytes[idx];
                    if (nextEnd > runEnd) {
                        runEnd = nextEnd;
                    }
                } else {
                    flushPrimitiveRun(buf, w, runStartPos, i, maxRepackGroupBytes, maxBytesPerSavedCopy, ring);
                    runStartPos = i;
                    runEnd = wOff + this.inBytes[idx];
                }
            }
            flushPrimitiveRun(buf, w, runStartPos, n, maxRepackGroupBytes, maxBytesPerSavedCopy, ring);
        }

        private void flushPrimitiveRun(
                Object buf,
                int[] w,
                int from,
                int to,
                long maxRepackGroupBytes,
                long maxBytesPerSavedCopy,
                RingCursor ring
        ) {
            int runLen = to - from;
            if (runLen == 1) {
                int only = w[from];
                emitCopy(buf, this.inRead[only], this.inWrite[only], this.inBytes[only], false, 0, 0);
                return;
            }

            int activeLen = pruneShadowedPrimitive(w, from, to);
            int[] act = this.activeIdx;
            if (activeLen == 1) {
                int only = act[0];
                emitCopy(buf, this.inRead[only], this.inWrite[only], this.inBytes[only], false, 0, 0);
                return;
            }

            if (isStrictlyColinearPrimitive(act, activeLen)) {
                int head = act[0];
                int tail = act[activeLen - 1];
                long totalLen = (this.inWrite[tail] + this.inBytes[tail]) - this.inWrite[head];
                emitCopy(buf, this.inRead[head], this.inWrite[head], totalLen, false, 0, 0);
                return;
            }

            long effectiveStart = this.inWrite[act[0]];
            long effectiveEnd = effectiveStart;
            for (int i = 0; i < activeLen; i++) {
                int idx = act[i];
                long end = this.inWrite[idx] + this.inBytes[idx];
                if (end > effectiveEnd) {
                    effectiveEnd = end;
                }
            }
            long span = effectiveEnd - effectiveStart;
            int savedCopies = activeLen - 1;
            boolean underGroupCap = span > 0L && span <= maxRepackGroupBytes && span <= Integer.MAX_VALUE;
            boolean underRatioCap = maxBytesPerSavedCopy <= 0L
                    || maxBytesPerSavedCopy == Long.MAX_VALUE
                    || (span / savedCopies) <= maxBytesPerSavedCopy
                    || span <= safeMultiply(savedCopies, maxBytesPerSavedCopy);

            if (ring != null && underGroupCap && underRatioCap) {
                long dstReadOffset = ring.tryAllocate((int) span);
                if (dstReadOffset >= 0L) {
                    sortIndicesBySeq(act, 0, activeLen);
                    int rStart = appendRepackSources(act, activeLen);
                    emitCopy(buf, dstReadOffset, effectiveStart, span, true, rStart, activeLen);
                    return;
                }
            }

            emitFallbackBySeq(buf, act, activeLen);
        }

        private void emitFallbackBySeq(Object buf, int[] act, int activeLen) {
            sortIndicesBySeq(act, 0, activeLen);
            int first = act[0];
            long curRead = this.inRead[first];
            long curWrite = this.inWrite[first];
            long curBytes = this.inBytes[first];

            for (int i = 1; i < activeLen; i++) {
                int nxt = act[i];
                long nRead = this.inRead[nxt];
                long nWrite = this.inWrite[nxt];
                long nBytes = this.inBytes[nxt];
                if (curWrite + curBytes == nWrite && curRead + curBytes == nRead) {
                    curBytes += nBytes;
                } else {
                    emitCopy(buf, curRead, curWrite, curBytes, false, 0, 0);
                    curRead = nRead;
                    curWrite = nWrite;
                    curBytes = nBytes;
                }
            }
            emitCopy(buf, curRead, curWrite, curBytes, false, 0, 0);
        }

        private int pruneShadowedPrimitive(int[] w, int from, int to) {
            int n = to - from;
            boolean[] shad = this.shadowed;
            int[] act = this.activeIdx;
            int kept = 0;
            for (int i = 0; i < n; i++) {
                int ci = w[from + i];
                long cWrite = this.inWrite[ci];
                long cEnd = cWrite + this.inBytes[ci];
                int cSeq = this.inSeq[ci];
                boolean isShad = false;
                for (int j = 0; j < n; j++) {
                    if (i == j) continue;
                    int oi = w[from + j];
                    if (this.inSeq[oi] > cSeq
                            && this.inWrite[oi] <= cWrite
                            && (this.inWrite[oi] + this.inBytes[oi]) >= cEnd) {
                        isShad = true;
                        break;
                    }
                }
                shad[i] = isShad;
                if (!isShad) {
                    act[kept++] = ci;
                }
            }
            return kept;
        }

        private boolean isStrictlyColinearPrimitive(int[] act, int len) {
            for (int i = 1; i < len; i++) {
                int prev = act[i - 1];
                int cur = act[i];
                if (this.inWrite[cur] != this.inWrite[prev] + this.inBytes[prev]
                        || this.inRead[cur] != this.inRead[prev] + this.inBytes[prev]) {
                    return false;
                }
            }
            return true;
        }

        private void emitCopy(
                Object buf, long readOff, long writeOff, long bytes,
                boolean repacked, int repackStart, int repackCount
        ) {
            int o = this.outCount;
            if (o >= this.outBuf.length) {
                growOutputs(o + 1);
            }
            this.outBuf[o] = buf;
            this.outRead[o] = readOff;
            this.outWrite[o] = writeOff;
            this.outBytes[o] = bytes;
            this.outRepacked[o] = repacked;
            this.outRepackStart[o] = repackStart;
            this.outRepackCount[o] = repackCount;
            this.outCount = o + 1;
            if (this.outCount > this.highOutCount) {
                this.highOutCount = this.outCount;
            }
        }

        private int appendRepackSources(int[] act, int len) {
            int start = this.repackSrcCount;
            int need = start + len;
            if (need > this.repackSrcIdx.length) {
                int next = this.repackSrcIdx.length;
                while (next < need) next <<= 1;
                this.repackSrcIdx = Arrays.copyOf(this.repackSrcIdx, next);
            }
            System.arraycopy(act, 0, this.repackSrcIdx, start, len);
            this.repackSrcCount = need;
            return start;
        }

        private int cmpWriteThenSeq(int a, int b) {
            int cmp = Long.compare(this.inWrite[a], this.inWrite[b]);
            return cmp != 0 ? cmp : Integer.compare(this.inSeq[a], this.inSeq[b]);
        }

        private void sortIndicesByWriteThenSeq(int[] arr, int from, int to) {
            int n = to - from;
            if (n <= 32) {
                for (int i = from + 1; i < to; i++) {
                    int key = arr[i];
                    int j = i - 1;
                    while (j >= from && cmpWriteThenSeq(arr[j], key) > 0) {
                        arr[j + 1] = arr[j];
                        j--;
                    }
                    arr[j + 1] = key;
                }
                return;
            }
            for (int start = (n >>> 1) - 1; start >= 0; start--) {
                siftDownWrite(arr, from, start, n);
            }
            for (int end = n - 1; end > 0; end--) {
                int tmp = arr[from];
                arr[from] = arr[from + end];
                arr[from + end] = tmp;
                siftDownWrite(arr, from, 0, end);
            }
        }

        private void siftDownWrite(int[] arr, int base, int root, int end) {
            while (true) {
                int child = (root << 1) + 1;
                if (child >= end) return;
                int swap = root;
                if (cmpWriteThenSeq(arr[base + swap], arr[base + child]) < 0) swap = child;
                if (child + 1 < end && cmpWriteThenSeq(arr[base + swap], arr[base + child + 1]) < 0) swap = child + 1;
                if (swap == root) return;
                int tmp = arr[base + root];
                arr[base + root] = arr[base + swap];
                arr[base + swap] = tmp;
                root = swap;
            }
        }

        private void sortIndicesBySeq(int[] arr, int from, int to) {
            int n = to - from;
            if (n <= 32) {
                for (int i = from + 1; i < to; i++) {
                    int key = arr[i];
                    int keySeq = this.inSeq[key];
                    int j = i - 1;
                    while (j >= from && this.inSeq[arr[j]] > keySeq) {
                        arr[j + 1] = arr[j];
                        j--;
                    }
                    arr[j + 1] = key;
                }
                return;
            }
            for (int start = (n >>> 1) - 1; start >= 0; start--) {
                siftDownSeq(arr, from, start, n);
            }
            for (int end = n - 1; end > 0; end--) {
                int tmp = arr[from];
                arr[from] = arr[from + end];
                arr[from + end] = tmp;
                siftDownSeq(arr, from, 0, end);
            }
        }

        private void siftDownSeq(int[] arr, int base, int root, int end) {
            while (true) {
                int child = (root << 1) + 1;
                if (child >= end) return;
                int swap = root;
                if (this.inSeq[arr[base + swap]] < this.inSeq[arr[base + child]]) swap = child;
                if (child + 1 < end && this.inSeq[arr[base + swap]] < this.inSeq[arr[base + child + 1]]) swap = child + 1;
                if (swap == root) return;
                int tmp = arr[base + root];
                arr[base + root] = arr[base + swap];
                arr[base + swap] = tmp;
                root = swap;
            }
        }

        private void growInputs(int minCap) {
            int next = this.inBuf.length;
            while (next < minCap) next <<= 1;
            this.inBuf = Arrays.copyOf(this.inBuf, next);
            this.inRead = Arrays.copyOf(this.inRead, next);
            this.inWrite = Arrays.copyOf(this.inWrite, next);
            this.inBytes = Arrays.copyOf(this.inBytes, next);
            this.inSeq = Arrays.copyOf(this.inSeq, next);
            this.inNext = Arrays.copyOf(this.inNext, next);
        }

        private void growBuffers(int minCap) {
            int next = this.bufObjs.length;
            while (next < minCap) next <<= 1;
            this.bufObjs = Arrays.copyOf(this.bufObjs, next);
            this.bufHead = Arrays.copyOf(this.bufHead, next);
            this.bufTail = Arrays.copyOf(this.bufTail, next);
            this.bufLen = Arrays.copyOf(this.bufLen, next);
        }

        private void ensureWorkCapacity(int minCap) {
            if (minCap <= this.workIdx.length) return;
            int next = this.workIdx.length;
            while (next < minCap) next <<= 1;
            this.workIdx = new int[next];
            this.activeIdx = new int[next];
            this.shadowed = new boolean[next];
        }

        private void growOutputs(int minCap) {
            int next = this.outBuf.length;
            while (next < minCap) next <<= 1;
            this.outBuf = Arrays.copyOf(this.outBuf, next);
            this.outRead = Arrays.copyOf(this.outRead, next);
            this.outWrite = Arrays.copyOf(this.outWrite, next);
            this.outBytes = Arrays.copyOf(this.outBytes, next);
            this.outRepacked = Arrays.copyOf(this.outRepacked, next);
            this.outRepackStart = Arrays.copyOf(this.outRepackStart, next);
            this.outRepackCount = Arrays.copyOf(this.outRepackCount, next);
        }
    }

    /**
     * Convenience entry point using a monotonic virtual allocator above existing read offsets.
     */
    public static Result coalesce(List<CopySpec> input, long maxGapBytes) {
        long maxReadEnd = 0L;
        for (int i = 0; i < input.size(); i++) {
            CopySpec s = input.get(i);
            if (s.bytes() > 0L) {
                long end = s.readEnd();
                if (end > maxReadEnd) {
                    maxReadEnd = end;
                }
            }
        }
        final long[] cursor = {maxReadEnd};
        StagingAllocator virtualAllocator = needed -> {
            long offset = cursor[0];
            cursor[0] += needed;
            return offset;
        };
        return coalesce(input, maxGapBytes, Long.MAX_VALUE, Long.MAX_VALUE, virtualAllocator);
    }

    /**
     * Copies a {@code repacked} {@link CoalescedCopy}'s source ranges in sequence order into its
     * contiguous staging slice at {@code stagingBaseAddr + copy.readOffset()}, zero-filling any
     * bridged gaps.
     */
    public static void materializeRepack(long stagingBaseAddr, CoalescedCopy copy) {
        if (!copy.repacked() || stagingBaseAddr == 0L) {
            return;
        }
        long dstBase = stagingBaseAddr + copy.readOffset();
        List<CopySpec> sources = copy.sources();
        long cursorEnd = 0L;
        for (int i = 0; i < sources.size(); i++) {
            CopySpec src = sources.get(i);
            long relOff = src.writeOffset() - copy.writeOffset();
            if (relOff > cursorEnd) {
                UmaNative.zero(dstBase + cursorEnd, relOff - cursorEnd);
            }
            UmaNative.streamCopy(stagingBaseAddr + src.readOffset(), dstBase + relOff, src.bytes());
            long srcEnd = relOff + src.bytes();
            if (srcEnd > cursorEnd) {
                cursorEnd = srcEnd;
            }
        }
    }

    public static Result coalesce(
            List<CopySpec> input,
            long maxGapBytes,
            long maxRepackGroupBytes,
            long maxBytesPerSavedCopy,
            StagingAllocator allocator
    ) {
        int inputCount = input.size();
        if (inputCount == 0) {
            return new Result(List.of(), 0, 0, 0, 0L);
        }

        long clampedGap = Math.max(0L, maxGapBytes);

        // Group commands by destination buffer identity while preserving first-seen buffer order.
        IdentityHashMap<Object, List<CopySpec>> byBuffer = new IdentityHashMap<>();
        List<Object> bufferOrder = new ArrayList<>();

        for (int i = 0; i < inputCount; i++) {
            CopySpec spec = input.get(i);
            if (spec.bytes() <= 0L) {
                continue;
            }
            List<CopySpec> list = byBuffer.get(spec.buffer());
            if (list == null) {
                list = new ArrayList<>(4);
                byBuffer.put(spec.buffer(), list);
                bufferOrder.add(spec.buffer());
            }
            list.add(spec);
        }

        if (bufferOrder.isEmpty()) {
            return new Result(List.of(), inputCount, 0, inputCount, 0L);
        }

        List<CoalescedCopy> out = new ArrayList<>(inputCount);
        for (int b = 0; b < bufferOrder.size(); b++) {
            Object buf = bufferOrder.get(b);
            List<CopySpec> cmds = byBuffer.get(buf);
            if (cmds.size() == 1) {
                CopySpec only = cmds.get(0);
                out.add(new CoalescedCopy(buf, only.readOffset(), only.writeOffset(), only.bytes(), false, List.of()));
                continue;
            }
            coalesceSingleBuffer(
                    buf, cmds, clampedGap, maxRepackGroupBytes, maxBytesPerSavedCopy, allocator, out
            );
        }

        long totalBytes = 0L;
        for (int i = 0; i < out.size(); i++) {
            totalBytes += out.get(i).bytes();
        }
        int outputCount = out.size();
        int saved = Math.max(0, inputCount - outputCount);
        return new Result(out, inputCount, outputCount, saved, totalBytes);
    }

    private static void coalesceSingleBuffer(
            Object buffer,
            List<CopySpec> cmds,
            long maxGapBytes,
            long maxRepackGroupBytes,
            long maxBytesPerSavedCopy,
            StagingAllocator allocator,
            List<CoalescedCopy> out
    ) {
        cmds.sort(BY_WRITE_OFFSET_THEN_SEQ);

        List<CopySpec> run = new ArrayList<>(cmds.size());
        CopySpec first = cmds.get(0);
        run.add(first);
        long runStart = first.writeOffset();
        long runEnd = first.writeEnd();

        for (int i = 1; i < cmds.size(); i++) {
            CopySpec next = cmds.get(i);
            long wOff = next.writeOffset();
            boolean mergeable = (wOff <= runEnd) || ((wOff - runEnd) <= maxGapBytes);
            if (mergeable) {
                run.add(next);
                long nextEnd = next.writeEnd();
                if (nextEnd > runEnd) {
                    runEnd = nextEnd;
                }
            } else {
                flushRun(buffer, run, runStart, runEnd, maxRepackGroupBytes, maxBytesPerSavedCopy, allocator, out);
                run.clear();
                run.add(next);
                runStart = wOff;
                runEnd = next.writeEnd();
            }
        }
        flushRun(buffer, run, runStart, runEnd, maxRepackGroupBytes, maxBytesPerSavedCopy, allocator, out);
    }

    private static void flushRun(
            Object buffer,
            List<CopySpec> run,
            long runStart,
            long runEnd,
            long maxRepackGroupBytes,
            long maxBytesPerSavedCopy,
            StagingAllocator allocator,
            List<CoalescedCopy> out
    ) {
        if (run.size() == 1) {
            CopySpec only = run.get(0);
            out.add(new CoalescedCopy(buffer, only.readOffset(), only.writeOffset(), only.bytes(), false, List.of()));
            return;
        }

        List<CopySpec> active = pruneCompletelyShadowed(run);
        if (active.size() == 1) {
            CopySpec only = active.get(0);
            out.add(new CoalescedCopy(buffer, only.readOffset(), only.writeOffset(), only.bytes(), false, List.of()));
            return;
        }

        if (isStrictlyColinearAdjacent(active)) {
            CopySpec head = active.get(0);
            long totalLen = active.get(active.size() - 1).writeEnd() - head.writeOffset();
            out.add(new CoalescedCopy(buffer, head.readOffset(), head.writeOffset(), totalLen, false, List.of()));
            return;
        }

        long effectiveStart = active.get(0).writeOffset();
        long effectiveEnd = effectiveStart;
        for (int i = 0; i < active.size(); i++) {
            long end = active.get(i).writeEnd();
            if (end > effectiveEnd) {
                effectiveEnd = end;
            }
        }
        long span = effectiveEnd - effectiveStart;
        int savedCopies = active.size() - 1;
        boolean underGroupCap = span > 0L && span <= maxRepackGroupBytes && span <= Integer.MAX_VALUE;
        boolean underRatioCap = maxBytesPerSavedCopy <= 0L
                || maxBytesPerSavedCopy == Long.MAX_VALUE
                || (span / savedCopies) <= maxBytesPerSavedCopy
                || span <= safeMultiply(savedCopies, maxBytesPerSavedCopy);

        if (allocator != null && underGroupCap && underRatioCap) {
            long dstReadOffset = allocator.tryAllocate((int) span);
            if (dstReadOffset >= 0L) {
                List<CopySpec> replayBySeq = new ArrayList<>(active);
                replayBySeq.sort(BY_SEQ);
                out.add(new CoalescedCopy(
                        buffer,
                        dstReadOffset,
                        effectiveStart,
                        span,
                        true,
                        Collections.unmodifiableList(replayBySeq)
                ));
                return;
            }
        }

        List<CopySpec> fallbackOrder = new ArrayList<>(active);
        fallbackOrder.sort(BY_SEQ);
        CoalescedCopy current = null;
        for (int i = 0; i < fallbackOrder.size(); i++) {
            CopySpec next = fallbackOrder.get(i);
            if (current != null
                    && current.writeOffset() + current.bytes() == next.writeOffset()
                    && current.readOffset() + current.bytes() == next.readOffset()) {
                current = new CoalescedCopy(
                        buffer,
                        current.readOffset(),
                        current.writeOffset(),
                        current.bytes() + next.bytes(),
                        false,
                        List.of()
                );
            } else {
                if (current != null) {
                    out.add(current);
                }
                current = new CoalescedCopy(
                        buffer,
                        next.readOffset(),
                        next.writeOffset(),
                        next.bytes(),
                        false,
                        List.of()
                );
            }
        }
        if (current != null) {
            out.add(current);
        }
    }

    private static List<CopySpec> pruneCompletelyShadowed(List<CopySpec> sortedByWrite) {
        int n = sortedByWrite.size();
        boolean[] shadowed = new boolean[n];
        int kept = 0;
        for (int i = 0; i < n; i++) {
            CopySpec candidate = sortedByWrite.get(i);
            for (int j = 0; j < n; j++) {
                if (i == j) {
                    continue;
                }
                CopySpec other = sortedByWrite.get(j);
                if (other.seq() > candidate.seq()
                        && other.writeOffset() <= candidate.writeOffset()
                        && other.writeEnd() >= candidate.writeEnd()) {
                    shadowed[i] = true;
                    break;
                }
            }
            if (!shadowed[i]) {
                kept++;
            }
        }
        if (kept == n) {
            return sortedByWrite;
        }
        List<CopySpec> result = new ArrayList<>(kept);
        for (int i = 0; i < n; i++) {
            if (!shadowed[i]) {
                result.add(sortedByWrite.get(i));
            }
        }
        return result;
    }

    private static boolean isStrictlyColinearAdjacent(List<CopySpec> sortedByWrite) {
        for (int i = 1; i < sortedByWrite.size(); i++) {
            CopySpec prev = sortedByWrite.get(i - 1);
            CopySpec cur = sortedByWrite.get(i);
            if (cur.writeOffset() != prev.writeEnd() || cur.readOffset() != prev.readEnd()) {
                return false;
            }
        }
        return true;
    }

    private static long safeMultiply(int count, long perUnit) {
        if (count <= 0 || perUnit <= 0L) {
            return 0L;
        }
        if (perUnit > Long.MAX_VALUE / count) {
            return Long.MAX_VALUE;
        }
        return count * perUnit;
    }
}
