package org.aurora.borealium.hudtext;

import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.FormattedCharSink;

import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Bounded LRU + TTL + epoch-invalidated + 2-hit-admitted cache for shaped {@link Font.PreparedText} runs.
 *
 * <p>Key safety and hot-path guarantees:</p>
 * <ul>
 *   <li><b>Zero obfuscation bugs:</b> strings containing legacy {@code §k}/{@code §K}, any
 *       bidirectional string containing {@code §} (preventing RTL reordering into {@code §k}),
 *       and {@link FormattedCharSequence}s with any {@link Style#isObfuscated()} character are
 *       never cached and fall straight through to vanilla shaping.</li>
 *   <li><b>Zero sprite/player-head staleness:</b> runs referencing non-{@link FontDescription.Resource}
 *       fonts ({@code AtlasSprite} / {@code PlayerSprite}) bypass the cache so animated sprites
 *       and async skin downloads always reflect live textures.</li>
 *   <li><b>Zero hash-collision misrenders:</b> keys store exact text/codepoints, {@code index == 0}
 *       flags, run-length-encoded {@link Style}s, coordinates, color, backgroundColor, dropShadow,
 *       includeEmpty/bidirectional, and {@code fontEpoch} with full value equality.</li>
 *   <li><b>Zero high-churn thrashing:</b> a lightweight 2-hit admission filter (direct-mapped
 *       256-slot 64-bit recent-miss fingerprint table) keeps 1-frame volatile strings (changing FPS
 *       numbers, fading chat alpha, moving coordinates) from allocating snapshots/keys or evicting
 *       warm static text lines.</li>
 *   <li><b>Fast visual-only Style hashing:</b> hashes only cheap visual fields (color, shadowColor,
 *       bold/italic/underline/strikethrough/obfuscated, font) without hashing heavy {@code SHOW_ITEM}
 *       hover components, while preserving exact {@link Style#equals} for correctness.</li>
 *   <li><b>Re-entrancy safe:</b> guards the reusable {@code formattedProbe} so foreign
 *       {@link FormattedCharSequence} callbacks that re-enter {@code prepareText} fall safely
 *       through to vanilla without corrupting probe state.</li>
 *   <li><b>Zero stale/closed texture leaks:</b> cleared eagerly on {@link PreparedTextEpoch} bumps
 *       and validated per-hit via {@link ImmutablePreparedText#areTexturesAlive()}.</li>
 * </ul>
 */
public final class PreparedTextCache {
    /** Maximum codepoints in a single cached text run (guards against huge book/paste bloat). */
    public static final int MAX_CACHED_CODEPOINTS = 512;

    /** Bit 31 of packed codepoint int marks {@code index == 0} (exact vanilla backgroundLeft parity). */
    private static final int INDEX_ZERO_FLAG = 0x8000_0000;

    private static final int SWEEP_CADENCE_MASK = 63;
    private static final int ADMISSION_WAYS = 4;

    private final int maxEntries;
    private final long ttlNs;
    private final LongSupplier clockNs;
    private final boolean useCoarseSystemClock;
    private final boolean admitOnSecondSighting;
    private final LinkedHashMap<Object, CacheEntry> lruMap;
    private final int admissionSetMask;
    private final long[] admissionFingerprints;
    private int admissionPrng = 0x9e3779b9;
    private final StringProbe stringProbe = new StringProbe();
    private final FormattedProbe formattedProbe = new FormattedProbe();

    private boolean formattedProbeInUse;
    private long lastEpoch;
    private long lastSweepNs;
    private long cachedClockNs;
    private int opsSinceSweep;

    // Telemetry counters (synchronized under this cache monitor)
    private long hits;
    private long misses;
    private long admissionFiltered;
    private long obfuscatedBypasses;
    private long uncacheableBypasses;
    private long evictions;
    private long ttlExpirations;
    private long closedTextureEvictions;
    private long clears;

    public PreparedTextCache() {
        this(
                HudTextConfig.textCacheMaxEntries(),
                HudTextConfig.textCacheTtlNs(),
                null,
                true,
                true);
    }

    /**
     * Package/test constructor supporting explicit bounds, TTL, injectable monotonic clock,
     * optional global {@link PreparedTextEpoch} registration, and configurable 2-hit admission.
     */
    public PreparedTextCache(int maxEntries, long ttlNs, LongSupplier clockNs, boolean registerEpoch) {
        this(maxEntries, ttlNs, clockNs, registerEpoch, false);
    }

    public PreparedTextCache(
            int maxEntries,
            long ttlNs,
            LongSupplier clockNs,
            boolean registerEpoch,
            boolean admitOnSecondSighting
    ) {
        this.maxEntries = Math.max(1, maxEntries);
        this.ttlNs = Math.max(1L, ttlNs);
        this.useCoarseSystemClock = (clockNs == null);
        this.clockNs = clockNs != null ? clockNs : System::nanoTime;
        this.admitOnSecondSighting = admitOnSecondSighting;
        int minSets = Math.max(128, (this.maxEntries + 1) >>> 1);
        int setCount = nextPowerOfTwo(minSets);
        this.admissionSetMask = setCount - 1;
        this.admissionFingerprints = new long[setCount * ADMISSION_WAYS];
        this.lastEpoch = PreparedTextEpoch.current();
        long initNow = this.clockNs.getAsLong();
        this.lastSweepNs = initNow;
        this.cachedClockNs = initNow;
        this.lruMap = new LinkedHashMap<>(Math.min(256, this.maxEntries + 1), 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Object, CacheEntry> eldest) {
                if (size() > PreparedTextCache.this.maxEntries) {
                    PreparedTextCache.this.evictions++;
                    return true;
                }
                return false;
            }
        };
        if (registerEpoch) {
            PreparedTextEpoch.register(this);
        }
    }

    /**
     * Returns {@code true} if {@code text} contains legacy obfuscation formatting ({@code §k} or {@code §K}).
     */
    public static boolean containsLegacyObfuscation(String text) {
        if (text == null) {
            return false;
        }
        int len = text.length();
        for (int i = 0; i < len - 1; i++) {
            if (text.charAt(i) == '\u00a7') {
                char code = text.charAt(i + 1);
                if (code == 'k' || code == 'K') {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Fast visual-only hash of {@link Style}, skipping heavy {@code HoverEvent}/{@code ClickEvent}
     * payloads (e.g. {@code SHOW_ITEM} component maps) while remaining 100% consistent with
     * {@link Style#equals}.
     */
    public static int hashStyleVisual(Style style) {
        if (style == null || style == Style.EMPTY) {
            return 1;
        }
        int flags = (style.isBold() ? 1 : 0)
                | (style.isItalic() ? 2 : 0)
                | (style.isUnderlined() ? 4 : 0)
                | (style.isStrikethrough() ? 8 : 0)
                | (style.isObfuscated() ? 16 : 0);
        TextColor color = style.getColor();
        Integer shadow = style.getShadowColor();
        FontDescription font = style.getFont();
        int h = 0x165667b1;
        h = 31 * h + flags;
        h = 31 * h + (color != null ? color.getValue() : 0);
        h = 31 * h + (shadow != null ? shadow : 0);
        h = 31 * h + (font != null ? font.hashCode() : 0);
        return h;
    }

    /**
     * Looks up or computes a cached {@link Font.PreparedText} for {@code Font.prepareText(String, ...)}.
     */
    public Font.PreparedText getOrPrepareString(
            String text,
            float x,
            float y,
            int color,
            boolean dropShadow,
            int backgroundColor,
            boolean bidirectional,
            Supplier<Font.PreparedText> computer
    ) {
        if (text == null || text.length() > MAX_CACHED_CODEPOINTS) {
            synchronized (this) {
                uncacheableBypasses++;
            }
            return computer.get();
        }
        // In bidirectional/RTL mode, "k§" can reorder into "§k"; bypass any §-formatted bidi string.
        if ((bidirectional && text.indexOf('\u00a7') >= 0) || containsLegacyObfuscation(text)) {
            synchronized (this) {
                obfuscatedBypasses++;
            }
            return computer.get();
        }

        long epoch = PreparedTextEpoch.current();
        int xBits = normalizeFloatBits(x);
        int yBits = normalizeFloatBits(y);

        boolean shouldAdmit;
        long now;
        synchronized (this) {
            now = currentClockLocked();
            syncEpochLocked(epoch);
            maybeSweepLocked(now);
            stringProbe.set(text, xBits, yBits, color, backgroundColor, dropShadow, bidirectional, epoch);
            CacheEntry entry = lruMap.get(stringProbe);
            if (entry != null) {
                if (isEntryValidLocked(entry, epoch, now)) {
                    entry.lastAccessNs = now;
                    hits++;
                    return entry.value;
                }
                lruMap.remove(stringProbe);
            }
            misses++;
            shouldAdmit = checkAdmissionLocked(stringProbe.hash, stringProbe.secondaryFingerprint());
        }

        // Compute outside lock to avoid re-entrancy deadlocks with custom font providers.
        Font.PreparedText raw = computer.get();
        if (raw == null || !shouldAdmit) {
            return raw;
        }
        ImmutablePreparedText snapshot = ImmutablePreparedText.capture(raw);
        if (!snapshot.areTexturesAlive()) {
            return snapshot;
        }

        StringKey storedKey = new StringKey(
                text, xBits, yBits, color, backgroundColor, dropShadow, bidirectional, epoch);
        synchronized (this) {
            if (PreparedTextEpoch.current() == epoch) {
                syncEpochLocked(epoch);
                long putNow = this.useCoarseSystemClock ? this.cachedClockNs : clockNs.getAsLong();
                lruMap.put(storedKey, new CacheEntry(snapshot, epoch, putNow));
            }
        }
        return snapshot;
    }

    /**
     * Reads the cache clock under {@code synchronized (this)}. When using the default system clock
     * in production, amortizes {@link System#nanoTime()} to once per 64 lookups (matching the sweep
     * cadence; TTL is seconds-long), while always invoking injected test clocks on every call.
     */
    private long currentClockLocked() {
        if (!this.useCoarseSystemClock) {
            return this.clockNs.getAsLong();
        }
        if ((this.opsSinceSweep & SWEEP_CADENCE_MASK) == 0) {
            this.cachedClockNs = System.nanoTime();
        }
        return this.cachedClockNs;
    }

    /**
     * Looks up or computes a cached {@link Font.PreparedText} for
     * {@code Font.prepareText(FormattedCharSequence, ...)}.
     */
    public Font.PreparedText getOrPrepareFormatted(
            FormattedCharSequence text,
            float x,
            float y,
            int color,
            boolean dropShadow,
            boolean includeEmpty,
            int backgroundColor,
            Supplier<Font.PreparedText> computer
    ) {
        if (text == null) {
            synchronized (this) {
                uncacheableBypasses++;
            }
            return computer.get();
        }

        long epoch = PreparedTextEpoch.current();
        int xBits = normalizeFloatBits(x);
        int yBits = normalizeFloatBits(y);

        FormattedKey missKey = null;
        boolean shouldAdmit;
        synchronized (this) {
            // Re-entrancy guard: if a foreign FormattedCharSequence invokes Font.prepareText
            // recursively on the same thread, fall straight through to vanilla without corrupting probe.
            if (formattedProbeInUse) {
                uncacheableBypasses++;
                return computer.get();
            }

            long now = currentClockLocked();
            syncEpochLocked(epoch);
            maybeSweepLocked(now);

            formattedProbeInUse = true;
            try {
                formattedProbe.reset(xBits, yBits, color, backgroundColor, dropShadow, includeEmpty, epoch);
                text.accept(formattedProbe);
                if (formattedProbe.obfuscated) {
                    obfuscatedBypasses++;
                    return computer.get();
                }
                if (formattedProbe.uncacheable) {
                    uncacheableBypasses++;
                    return computer.get();
                }
                formattedProbe.finishHash();

                CacheEntry entry = lruMap.get(formattedProbe);
                if (entry != null) {
                    if (isEntryValidLocked(entry, epoch, now)) {
                        entry.lastAccessNs = now;
                        hits++;
                        return entry.value;
                    }
                    lruMap.remove(formattedProbe);
                }
                misses++;
                shouldAdmit = checkAdmissionLocked(
                        formattedProbe.hash, formattedProbe.secondaryFingerprint());
                if (shouldAdmit) {
                    missKey = formattedProbe.snapshotKey();
                }
            } finally {
                formattedProbe.clearReferences();
                formattedProbeInUse = false;
            }
        }

        // Compute outside lock to avoid re-entrancy deadlocks with custom font providers.
        Font.PreparedText raw = computer.get();
        if (raw == null || !shouldAdmit || missKey == null) {
            return raw;
        }
        ImmutablePreparedText snapshot = ImmutablePreparedText.capture(raw);
        if (!snapshot.areTexturesAlive()) {
            return snapshot;
        }

        synchronized (this) {
            if (PreparedTextEpoch.current() == epoch) {
                syncEpochLocked(epoch);
                long putNow = this.useCoarseSystemClock ? this.cachedClockNs : clockNs.getAsLong();
                lruMap.put(missKey, new CacheEntry(snapshot, epoch, putNow));
            }
        }
        return snapshot;
    }

    /**
     * 2-hit admission filter backed by a 4-way set-associative fingerprint table sized to
     * {@code >= 2 * maxEntries} slots with empty-way preference and xorshift pseudo-random victim
     * selection (breaking deterministic cyclic thrashing when >4 strings map to the same set).
     *
     * <p>Returns {@code false} on the 1st sighting of a fingerprint and {@code true} on the 2nd
     * sighting so single-frame volatile strings never allocate keys/snapshots or evict warm static
     * entries.</p>
     */
    private boolean checkAdmissionLocked(int primaryHash, int secondaryMix) {
        if (!admitOnSecondSighting) {
            return true;
        }
        long fp = (((long) primaryHash) << 32) | (secondaryMix & 0xFFFF_FFFFL);
        if (fp == 0L) {
            fp = 1L;
        }
        int setIdx = fmix32(primaryHash ^ secondaryMix) & admissionSetMask;
        int base = setIdx << 2;
        int emptyWay = -1;
        for (int w = 0; w < ADMISSION_WAYS; w++) {
            long existing = admissionFingerprints[base + w];
            if (existing == fp) {
                // Free the way upon admission so remaining uncached items in this set can enter.
                admissionFingerprints[base + w] = 0L;
                return true;
            }
            if (existing == 0L && emptyWay < 0) {
                emptyWay = w;
            }
        }
        int targetWay;
        if (emptyWay >= 0) {
            targetWay = emptyWay;
        } else {
            int x = admissionPrng;
            x ^= x << 13;
            x ^= x >>> 17;
            x ^= x << 5;
            admissionPrng = x;
            targetWay = x & 3;
        }
        admissionFingerprints[base + targetWay] = fp;
        admissionFiltered++;
        return false;
    }

    private static int fmix32(int h) {
        h ^= h >>> 16;
        h *= 0x85ebca6b;
        h ^= h >>> 13;
        h *= 0xc2b2ae35;
        h ^= h >>> 16;
        return h;
    }

    private static int nextPowerOfTwo(int v) {
        int n = Math.max(1, v - 1);
        n |= n >>> 1;
        n |= n >>> 2;
        n |= n >>> 4;
        n |= n >>> 8;
        n |= n >>> 16;
        return n + 1;
    }

    /**
     * Explicitly sweeps expired entries using the cache's clock.
     */
    public synchronized int sweepExpired() {
        return sweepExpiredLocked(clockNs.getAsLong());
    }

    public synchronized void clear() {
        clearForEpoch(PreparedTextEpoch.current());
    }

    synchronized void clearForEpoch(long epoch) {
        if (!lruMap.isEmpty()) {
            lruMap.clear();
        }
        Arrays.fill(admissionFingerprints, 0L);
        this.lastEpoch = epoch;
        this.clears++;
    }

    private void syncEpochLocked(long currentEpoch) {
        if (this.lastEpoch != currentEpoch) {
            if (!lruMap.isEmpty()) {
                lruMap.clear();
            }
            Arrays.fill(admissionFingerprints, 0L);
            this.lastEpoch = currentEpoch;
            this.clears++;
        }
    }

    private boolean isEntryValidLocked(CacheEntry entry, long epoch, long nowNs) {
        if (entry.fontEpoch != epoch) {
            return false;
        }
        if ((nowNs - entry.lastAccessNs) > ttlNs) {
            ttlExpirations++;
            return false;
        }
        if (!entry.value.areTexturesAlive()) {
            closedTextureEvictions++;
            return false;
        }
        return true;
    }

    private void maybeSweepLocked(long nowNs) {
        if (lruMap.isEmpty()) {
            return;
        }
        opsSinceSweep++;
        long sweepInterval = Math.max(1L, ttlNs >>> 2);
        if ((opsSinceSweep & SWEEP_CADENCE_MASK) == 0 || (nowNs - lastSweepNs) >= sweepInterval) {
            sweepExpiredLocked(nowNs);
        }
    }

    private int sweepExpiredLocked(long nowNs) {
        lastSweepNs = nowNs;
        int removed = 0;
        // Because lruMap is in access order, the head always has the oldest lastAccessNs.
        Iterator<Map.Entry<Object, CacheEntry>> it = lruMap.entrySet().iterator();
        while (it.hasNext()) {
            CacheEntry entry = it.next().getValue();
            if ((nowNs - entry.lastAccessNs) > ttlNs) {
                it.remove();
                ttlExpirations++;
                removed++;
            } else {
                break;
            }
        }
        return removed;
    }

    private static int normalizeFloatBits(float v) {
        return v == 0.0f ? 0 : Float.floatToRawIntBits(v);
    }

    // --- Telemetry getters ---

    public synchronized int size() { return lruMap.size(); }
    public synchronized long hits() { return hits; }
    public synchronized long misses() { return misses; }
    public synchronized long admissionFiltered() { return admissionFiltered; }
    public synchronized long obfuscatedBypasses() { return obfuscatedBypasses; }
    public synchronized long uncacheableBypasses() { return uncacheableBypasses; }
    public synchronized long evictions() { return evictions; }
    public synchronized long ttlExpirations() { return ttlExpirations; }
    public synchronized long closedTextureEvictions() { return closedTextureEvictions; }
    public synchronized long clears() { return clears; }

    private static final class CacheEntry {
        final ImmutablePreparedText value;
        final long fontEpoch;
        long lastAccessNs;

        CacheEntry(ImmutablePreparedText value, long fontEpoch, long nowNs) {
            this.value = value;
            this.fontEpoch = fontEpoch;
            this.lastAccessNs = nowNs;
        }
    }

    // =========================================================================
    // Exact String keys (immutable stored key + reusable zero-alloc probe)
    // =========================================================================

    private static int hashStringKey(
            String text,
            int xBits,
            int yBits,
            int color,
            int backgroundColor,
            boolean dropShadow,
            boolean bidirectional,
            long fontEpoch
    ) {
        int h = 0x517cc1b7;
        h = 31 * h + text.hashCode();
        h = 31 * h + xBits;
        h = 31 * h + yBits;
        h = 31 * h + color;
        h = 31 * h + backgroundColor;
        h = 31 * h + (dropShadow ? 1231 : 1237);
        h = 31 * h + (bidirectional ? 1231 : 1237);
        h = 31 * h + Long.hashCode(fontEpoch);
        return h;
    }

    private static final class StringKey {
        final String text;
        final int xBits;
        final int yBits;
        final int color;
        final int backgroundColor;
        final boolean dropShadow;
        final boolean bidirectional;
        final long fontEpoch;
        final int hash;

        StringKey(
                String text,
                int xBits,
                int yBits,
                int color,
                int backgroundColor,
                boolean dropShadow,
                boolean bidirectional,
                long fontEpoch
        ) {
            this.text = text;
            this.xBits = xBits;
            this.yBits = yBits;
            this.color = color;
            this.backgroundColor = backgroundColor;
            this.dropShadow = dropShadow;
            this.bidirectional = bidirectional;
            this.fontEpoch = fontEpoch;
            this.hash = hashStringKey(text, xBits, yBits, color, backgroundColor, dropShadow, bidirectional, fontEpoch);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (obj instanceof StringProbe p) {
                return hash == p.hash
                        && xBits == p.xBits
                        && yBits == p.yBits
                        && color == p.color
                        && backgroundColor == p.backgroundColor
                        && dropShadow == p.dropShadow
                        && bidirectional == p.bidirectional
                        && fontEpoch == p.fontEpoch
                        && text.equals(p.text);
            }
            if (obj instanceof StringKey other) {
                return hash == other.hash
                        && xBits == other.xBits
                        && yBits == other.yBits
                        && color == other.color
                        && backgroundColor == other.backgroundColor
                        && dropShadow == other.dropShadow
                        && bidirectional == other.bidirectional
                        && fontEpoch == other.fontEpoch
                        && text.equals(other.text);
            }
            return false;
        }
    }

    private static final class StringProbe {
        String text;
        int xBits;
        int yBits;
        int color;
        int backgroundColor;
        boolean dropShadow;
        boolean bidirectional;
        long fontEpoch;
        int hash;

        void set(
                String text,
                int xBits,
                int yBits,
                int color,
                int backgroundColor,
                boolean dropShadow,
                boolean bidirectional,
                long fontEpoch
        ) {
            this.text = text;
            this.xBits = xBits;
            this.yBits = yBits;
            this.color = color;
            this.backgroundColor = backgroundColor;
            this.dropShadow = dropShadow;
            this.bidirectional = bidirectional;
            this.fontEpoch = fontEpoch;
            this.hash = hashStringKey(text, xBits, yBits, color, backgroundColor, dropShadow, bidirectional, fontEpoch);
        }

        int secondaryFingerprint() {
            int len = text.length();
            int first = len > 0 ? text.charAt(0) : 0;
            int last = len > 0 ? text.charAt(len - 1) : 0;
            return (len * 0x9e3779b1) ^ (first << 16) ^ last ^ xBits ^ Integer.rotateLeft(yBits, 13) ^ color;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (obj instanceof StringKey k) {
                return k.equals(this);
            }
            return this == obj;
        }
    }

    // =========================================================================
    // Exact FormattedCharSequence keys (codepoints + index==0 bit + RLE Styles)
    // =========================================================================

    private static final class FormattedKey {
        final int[] packedCodePoints;
        final Style[] runStyles;
        final int[] runLengths;
        final int xBits;
        final int yBits;
        final int color;
        final int backgroundColor;
        final boolean dropShadow;
        final boolean includeEmpty;
        final long fontEpoch;
        final int hash;

        FormattedKey(
                int[] packedCodePoints,
                Style[] runStyles,
                int[] runLengths,
                int xBits,
                int yBits,
                int color,
                int backgroundColor,
                boolean dropShadow,
                boolean includeEmpty,
                long fontEpoch,
                int hash
        ) {
            this.packedCodePoints = packedCodePoints;
            this.runStyles = runStyles;
            this.runLengths = runLengths;
            this.xBits = xBits;
            this.yBits = yBits;
            this.color = color;
            this.backgroundColor = backgroundColor;
            this.dropShadow = dropShadow;
            this.includeEmpty = includeEmpty;
            this.fontEpoch = fontEpoch;
            this.hash = hash;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (obj instanceof FormattedProbe p) {
                if (hash != p.hash
                        || xBits != p.xBits
                        || yBits != p.yBits
                        || color != p.color
                        || backgroundColor != p.backgroundColor
                        || dropShadow != p.dropShadow
                        || includeEmpty != p.includeEmpty
                        || fontEpoch != p.fontEpoch
                        || packedCodePoints.length != p.charCount
                        || runStyles.length != p.runCount) {
                    return false;
                }
                for (int i = 0; i < packedCodePoints.length; i++) {
                    if (packedCodePoints[i] != p.codePoints[i]) {
                        return false;
                    }
                }
                for (int i = 0; i < runLengths.length; i++) {
                    if (runLengths[i] != p.runLengths[i]) {
                        return false;
                    }
                    Style a = runStyles[i];
                    Style b = p.runStyles[i];
                    if (a != b && !Objects.equals(a, b)) {
                        return false;
                    }
                }
                return true;
            }
            if (obj instanceof FormattedKey other) {
                return hash == other.hash
                        && xBits == other.xBits
                        && yBits == other.yBits
                        && color == other.color
                        && backgroundColor == other.backgroundColor
                        && dropShadow == other.dropShadow
                        && includeEmpty == other.includeEmpty
                        && fontEpoch == other.fontEpoch
                        && Arrays.equals(packedCodePoints, other.packedCodePoints)
                        && Arrays.equals(runLengths, other.runLengths)
                        && Arrays.equals(runStyles, other.runStyles);
            }
            return false;
        }
    }

    private static final class FormattedProbe implements FormattedCharSink {
        int[] codePoints = new int[64];
        Style[] runStyles = new Style[8];
        int[] runLengths = new int[8];
        int charCount;
        int runCount;
        boolean obfuscated;
        boolean uncacheable;

        int xBits;
        int yBits;
        int color;
        int backgroundColor;
        boolean dropShadow;
        boolean includeEmpty;
        long fontEpoch;
        int hash;

        void reset(
                int xBits,
                int yBits,
                int color,
                int backgroundColor,
                boolean dropShadow,
                boolean includeEmpty,
                long fontEpoch
        ) {
            this.charCount = 0;
            this.runCount = 0;
            this.obfuscated = false;
            this.uncacheable = false;
            this.xBits = xBits;
            this.yBits = yBits;
            this.color = color;
            this.backgroundColor = backgroundColor;
            this.dropShadow = dropShadow;
            this.includeEmpty = includeEmpty;
            this.fontEpoch = fontEpoch;
            this.hash = 0;
        }

        @Override
        public boolean accept(int index, Style style, int codePoint) {
            Style s = style != null ? style : Style.EMPTY;
            if (s.isObfuscated()) {
                this.obfuscated = true;
                return false;
            }
            FontDescription fontDesc = s.getFont();
            if (fontDesc != null && !(fontDesc instanceof FontDescription.Resource)) {
                this.uncacheable = true;
                return false;
            }
            if (charCount >= MAX_CACHED_CODEPOINTS) {
                this.uncacheable = true;
                return false;
            }
            if (charCount == codePoints.length) {
                codePoints = Arrays.copyOf(codePoints, Math.min(MAX_CACHED_CODEPOINTS, codePoints.length << 1));
            }
            codePoints[charCount++] = (index == 0) ? (codePoint | INDEX_ZERO_FLAG) : codePoint;

            if (runCount > 0) {
                Style prev = runStyles[runCount - 1];
                if (prev == s || Objects.equals(prev, s)) {
                    runLengths[runCount - 1]++;
                    return true;
                }
            }
            if (runCount == runStyles.length) {
                int nextCap = runStyles.length << 1;
                runStyles = Arrays.copyOf(runStyles, nextCap);
                runLengths = Arrays.copyOf(runLengths, nextCap);
            }
            runStyles[runCount] = s;
            runLengths[runCount] = 1;
            runCount++;
            return true;
        }

        void finishHash() {
            int h = 0x2c9277b5;
            h = 31 * h + xBits;
            h = 31 * h + yBits;
            h = 31 * h + color;
            h = 31 * h + backgroundColor;
            h = 31 * h + (dropShadow ? 1231 : 1237);
            h = 31 * h + (includeEmpty ? 1231 : 1237);
            h = 31 * h + Long.hashCode(fontEpoch);
            h = 31 * h + charCount;
            for (int i = 0; i < charCount; i++) {
                h = 31 * h + codePoints[i];
            }
            h = 31 * h + runCount;
            for (int i = 0; i < runCount; i++) {
                h = 31 * h + runLengths[i];
                h = 31 * h + hashStyleVisual(runStyles[i]);
            }
            this.hash = h;
        }

        int secondaryFingerprint() {
            int first = charCount > 0 ? codePoints[0] : 0;
            int last = charCount > 0 ? codePoints[charCount - 1] : 0;
            return (charCount * 0x85ebca6b) ^ (runCount * 0xc2b2ae35) ^ first ^ Integer.rotateLeft(last, 11) ^ color;
        }

        FormattedKey snapshotKey() {
            return new FormattedKey(
                    Arrays.copyOf(codePoints, charCount),
                    Arrays.copyOf(runStyles, runCount),
                    Arrays.copyOf(runLengths, runCount),
                    xBits,
                    yBits,
                    color,
                    backgroundColor,
                    dropShadow,
                    includeEmpty,
                    fontEpoch,
                    hash);
        }

        void clearReferences() {
            Arrays.fill(runStyles, 0, runCount, null);
            charCount = 0;
            runCount = 0;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (obj instanceof FormattedKey k) {
                return k.equals(this);
            }
            return this == obj;
        }
    }
}
