package org.aurora.borealium.hudtext;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.font.EmptyArea;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;
import net.minecraft.util.FormattedCharSequence;
import org.joml.Matrix4fc;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

final class PreparedTextCacheTest {

    private static final long ONE_SEC_NS = 1_000_000_000L;

    @Test
    void stringCacheHitReplayOrderAndBounds() {
        AtomicLong clock = new AtomicLong(10_000L);
        PreparedTextCache cache = new PreparedTextCache(64, ONE_SEC_NS, clock::get, false);
        AtomicInteger computeCount = new AtomicInteger();

        StubTextureView view = new StubTextureView();
        StubEffect bgEffect = new StubEffect("bg", view);
        StubGlyph glyphA = new StubGlyph("gA", Style.EMPTY, view);
        StubGlyph glyphB = new StubGlyph("gB", Style.EMPTY, view);
        StubEffect underlineEffect = new StubEffect("ul", view);
        EmptyArea empty = new EmptyArea(10f, 2f, 4f, 7f, 9f, Style.EMPTY);
        ScreenRectangle expectedBounds = new ScreenRectangle(1, 2, 20, 9);

        Font.PreparedText first = cache.getOrPrepareString(
                "FPS: 2400", 2.0f, 4.0f, 0xFFFFFFFF, true, 0x80000000, false,
                () -> {
                    computeCount.incrementAndGet();
                    return fakePreparedText(expectedBounds, List.of(bgEffect), List.of(glyphA, glyphB), List.of(underlineEffect), List.of(empty));
                });

        Font.PreparedText second = cache.getOrPrepareString(
                "FPS: 2400", 2.0f, 4.0f, 0xFFFFFFFF, true, 0x80000000, false,
                () -> {
                    computeCount.incrementAndGet();
                    fail("Expected cache hit, should not recompute");
                    return null;
                });

        assertEquals(1, computeCount.get());
        assertEquals(1, cache.hits());
        assertEquals(1, cache.misses());
        assertSame(first, second);
        assertEquals(expectedBounds, second.bounds());

        // Exact replay order: preGlyphEffects -> glyphs -> postGlyphEffects -> emptyAreas
        List<String> events = new ArrayList<>();
        second.visit(new Font.GlyphVisitor() {
            @Override
            public void acceptGlyph(TextRenderable.Styled glyph) {
                events.add("glyph:" + ((StubGlyph) glyph).id);
            }

            @Override
            public void acceptEffect(TextRenderable effect) {
                events.add("effect:" + ((StubEffect) effect).id);
            }

            @Override
            public void acceptEmptyArea(EmptyArea area) {
                events.add("empty:" + area.advance());
            }
        });
        assertEquals(List.of("effect:bg", "glyph:gA", "glyph:gB", "effect:ul", "empty:4.0"), events);
    }

    @Test
    void stringKeyDistinguishesAllVisualParameters() {
        AtomicLong clock = new AtomicLong(1_000L);
        PreparedTextCache cache = new PreparedTextCache(64, ONE_SEC_NS, clock::get, false);
        AtomicInteger computeCount = new AtomicInteger();

        cache.getOrPrepareString("Hello", 0.0f, 0.0f, 0xFFFFFFFF, true, 0, false,
                () -> taggedPreparedText("base", computeCount));
        // -0.0f and +0.0f normalize identically
        cache.getOrPrepareString("Hello", -0.0f, -0.0f, 0xFFFFFFFF, true, 0, false,
                () -> taggedPreparedText("negzero", computeCount));
        assertEquals(1, computeCount.get());
        assertEquals(1, cache.hits());

        // Distinct coordinates, color, dropShadow, backgroundColor, bidirectional must miss
        cache.getOrPrepareString("Hello", 1.0f, 0.0f, 0xFFFFFFFF, true, 0, false, () -> taggedPreparedText("x", computeCount));
        cache.getOrPrepareString("Hello", 0.0f, 1.0f, 0xFFFFFFFF, true, 0, false, () -> taggedPreparedText("y", computeCount));
        cache.getOrPrepareString("Hello", 0.0f, 0.0f, 0xFF00FF00, true, 0, false, () -> taggedPreparedText("color", computeCount));
        cache.getOrPrepareString("Hello", 0.0f, 0.0f, 0xFFFFFFFF, false, 0, false, () -> taggedPreparedText("shadow", computeCount));
        cache.getOrPrepareString("Hello", 0.0f, 0.0f, 0xFFFFFFFF, true, 0x80000000, false, () -> taggedPreparedText("bg", computeCount));
        cache.getOrPrepareString("Hello", 0.0f, 0.0f, 0xFFFFFFFF, true, 0, true, () -> taggedPreparedText("bidi", computeCount));

        assertEquals(7, computeCount.get());
        assertEquals(7, cache.size());
    }

    @Test
    void stringHashCollisionNeverMisrenders() {
        // Classic Java String.hashCode() colliding pairs:
        // "Aa".hashCode() == "BB".hashCode() == 2112
        // "FB".hashCode() == "Ea".hashCode() == 2236
        assertEquals("Aa".hashCode(), "BB".hashCode());
        assertEquals("FB".hashCode(), "Ea".hashCode());

        AtomicLong clock = new AtomicLong(1_000L);
        PreparedTextCache cache = new PreparedTextCache(64, ONE_SEC_NS, clock::get, false);
        AtomicInteger computeCount = new AtomicInteger();

        Font.PreparedText resAa = cache.getOrPrepareString("Aa", 0f, 0f, -1, false, 0, false,
                () -> taggedPreparedText("Aa", computeCount));
        Font.PreparedText resBB = cache.getOrPrepareString("BB", 0f, 0f, -1, false, 0, false,
                () -> taggedPreparedText("BB", computeCount));
        Font.PreparedText resFB = cache.getOrPrepareString("FB", 0f, 0f, -1, false, 0, false,
                () -> taggedPreparedText("FB", computeCount));
        Font.PreparedText resEa = cache.getOrPrepareString("Ea", 0f, 0f, -1, false, 0, false,
                () -> taggedPreparedText("Ea", computeCount));

        assertEquals(4, computeCount.get());
        assertNotSame(resAa, resBB);
        assertNotSame(resFB, resEa);
        assertEquals("Aa", extractFirstGlyphId(resAa));
        assertEquals("BB", extractFirstGlyphId(resBB));
        assertEquals("FB", extractFirstGlyphId(resFB));
        assertEquals("Ea", extractFirstGlyphId(resEa));

        // Re-fetching must return each exact colliding entry without confusion
        assertSame(resAa, cache.getOrPrepareString("Aa", 0f, 0f, -1, false, 0, false, () -> fail("hit expected")));
        assertSame(resBB, cache.getOrPrepareString("BB", 0f, 0f, -1, false, 0, false, () -> fail("hit expected")));
        assertSame(resFB, cache.getOrPrepareString("FB", 0f, 0f, -1, false, 0, false, () -> fail("hit expected")));
        assertSame(resEa, cache.getOrPrepareString("Ea", 0f, 0f, -1, false, 0, false, () -> fail("hit expected")));
    }

    @Test
    void formattedCharSequenceUsesValueEqualityAndCollisionSafety() {
        AtomicLong clock = new AtomicLong(5_000L);
        PreparedTextCache cache = new PreparedTextCache(64, ONE_SEC_NS, clock::get, false);
        AtomicInteger computeCount = new AtomicInteger();

        Style goldBold = Style.EMPTY.withColor(ChatFormatting.GOLD).withBold(true);
        Style redItalic = Style.EMPTY.withColor(ChatFormatting.RED).withItalic(true);

        // Two distinct FormattedCharSequence lambda instances with identical value must HIT
        FormattedCharSequence seq1 = FormattedCharSequence.forward("Score: 42", goldBold);
        FormattedCharSequence seq2 = FormattedCharSequence.forward("Score: 42", goldBold);
        assertNotSame(seq1, seq2);

        Font.PreparedText r1 = cache.getOrPrepareFormatted(seq1, 4f, 8f, -1, true, false, 0,
                () -> taggedPreparedText("gold", computeCount));
        Font.PreparedText r2 = cache.getOrPrepareFormatted(seq2, 4f, 8f, -1, true, false, 0,
                () -> fail("Distinct lambda with identical content/style must hit cache"));
        assertSame(r1, r2);
        assertEquals(1, computeCount.get());
        assertEquals(1, cache.hits());

        // Same text with different Style must MISS
        FormattedCharSequence seqDiffStyle = FormattedCharSequence.forward("Score: 42", redItalic);
        Font.PreparedText r3 = cache.getOrPrepareFormatted(seqDiffStyle, 4f, 8f, -1, true, false, 0,
                () -> taggedPreparedText("red", computeCount));
        assertNotSame(r1, r3);
        assertEquals(2, computeCount.get());

        // Same visual style but different insertion (non-visual Style field) must still distinguish via Style.equals
        Style goldWithInsertion = goldBold.withInsertion("click-me");
        assertEquals(PreparedTextCache.hashStyleVisual(goldBold), PreparedTextCache.hashStyleVisual(goldWithInsertion));
        Font.PreparedText rIns = cache.getOrPrepareFormatted(
                FormattedCharSequence.forward("Score: 42", goldWithInsertion), 4f, 8f, -1, true, false, 0,
                () -> taggedPreparedText("gold-ins", computeCount));
        assertNotSame(r1, rIns);

        // Same characters/style but different index==0 flag must MISS (backgroundLeft parity)
        FormattedCharSequence seqIdxZero = sink -> sink.accept(0, goldBold, 'A');
        FormattedCharSequence seqIdxNonZero = sink -> sink.accept(1, goldBold, 'A');
        Font.PreparedText z0 = cache.getOrPrepareFormatted(seqIdxZero, 0f, 0f, -1, false, false, 0x80000000,
                () -> taggedPreparedText("idx0", computeCount));
        Font.PreparedText z1 = cache.getOrPrepareFormatted(seqIdxNonZero, 0f, 0f, -1, false, false, 0x80000000,
                () -> taggedPreparedText("idx1", computeCount));
        assertNotSame(z0, z1);

        // Colliding FormattedCharSequence hashes ("Aa" vs "BB") must never collide
        FormattedCharSequence fAa = FormattedCharSequence.forward("Aa", Style.EMPTY);
        FormattedCharSequence fBB = FormattedCharSequence.forward("BB", Style.EMPTY);
        Font.PreparedText resFAa = cache.getOrPrepareFormatted(fAa, 0f, 0f, -1, false, false, 0,
                () -> taggedPreparedText("fAa", computeCount));
        Font.PreparedText resFBB = cache.getOrPrepareFormatted(fBB, 0f, 0f, -1, false, false, 0,
                () -> taggedPreparedText("fBB", computeCount));
        assertNotSame(resFAa, resFBB);
        assertEquals("fAa", extractFirstGlyphId(resFAa));
        assertEquals("fBB", extractFirstGlyphId(resFBB));
    }

    @Test
    void obfuscatedAndBidiFormattedTextAlwaysBypassesCache() {
        AtomicLong clock = new AtomicLong(1_000L);
        PreparedTextCache cache = new PreparedTextCache(64, ONE_SEC_NS, clock::get, false);
        AtomicInteger computeCount = new AtomicInteger();

        // Legacy §k and §K strings
        assertTrue(PreparedTextCache.containsLegacyObfuscation("\u00a7kMagic"));
        assertTrue(PreparedTextCache.containsLegacyObfuscation("Hello \u00a7KWorld"));
        assertFalse(PreparedTextCache.containsLegacyObfuscation("Hello \u00a7aGreen"));
        assertFalse(PreparedTextCache.containsLegacyObfuscation("Trailing \u00a7"));

        Font.PreparedText obf1 = cache.getOrPrepareString("End \u00a7kCredits", 0f, 0f, -1, true, 0, false,
                () -> taggedPreparedText("obf1", computeCount));
        Font.PreparedText obf2 = cache.getOrPrepareString("End \u00a7kCredits", 0f, 0f, -1, true, 0, false,
                () -> taggedPreparedText("obf2", computeCount));
        Font.PreparedText obf3 = cache.getOrPrepareString("End \u00a7KCredits", 0f, 0f, -1, true, 0, false,
                () -> taggedPreparedText("obf3", computeCount));

        // Bidirectional RTL text containing reversed "k§" must also bypass cache
        cache.getOrPrepareString("RTL k\u00a7", 0f, 0f, -1, true, 0, true,
                () -> taggedPreparedText("rtl1", computeCount));
        cache.getOrPrepareString("RTL k\u00a7", 0f, 0f, -1, true, 0, true,
                () -> taggedPreparedText("rtl2", computeCount));

        assertEquals(5, computeCount.get());
        assertNotSame(obf1, obf2);
        assertEquals(0, cache.size());
        assertEquals(5, cache.obfuscatedBypasses());

        // FormattedCharSequence with Style.withObfuscated(true) anywhere in the sequence
        Style obfStyle = Style.EMPTY.withObfuscated(true);
        FormattedCharSequence mixedObf = FormattedCharSequence.composite(
                FormattedCharSequence.forward("Normal ", Style.EMPTY),
                FormattedCharSequence.forward("Magic", obfStyle));

        cache.getOrPrepareFormatted(mixedObf, 0f, 0f, -1, false, false, 0, () -> taggedPreparedText("m1", computeCount));
        cache.getOrPrepareFormatted(mixedObf, 0f, 0f, -1, false, false, 0, () -> taggedPreparedText("m2", computeCount));

        assertEquals(7, computeCount.get());
        assertEquals(0, cache.size());
        assertEquals(7, cache.obfuscatedBypasses());
    }

    @Test
    void twoHitAdmissionFilterBlocksSingleFrameChurnAndProtectsWarmEntries() {
        AtomicLong clock = new AtomicLong(10_000L);
        PreparedTextCache cache = new PreparedTextCache(4, ONE_SEC_NS, clock::get, false, true);
        AtomicInteger computeCount = new AtomicInteger();

        // Warm entry seen twice -> admitted on 2nd call, hits on 3rd call
        cache.getOrPrepareString("StaticLabel", 0f, 0f, -1, false, 0, false,
                () -> taggedPreparedText("static1", computeCount));
        assertEquals(0, cache.size(), "1st sighting must not allocate/admit into LRU");
        assertEquals(1, cache.admissionFiltered());

        Font.PreparedText admitted = cache.getOrPrepareString("StaticLabel", 0f, 0f, -1, false, 0, false,
                () -> taggedPreparedText("static2", computeCount));
        assertEquals(1, cache.size(), "2nd sighting must admit into LRU");
        assertSame(admitted, cache.getOrPrepareString("StaticLabel", 0f, 0f, -1, false, 0, false,
                () -> fail("3rd sighting must hit cache")));

        // Adversarial high-churn workload: 200 unique changing FPS / fading chat lines seen once each
        for (int i = 0; i < 200; i++) {
            final int frame = i;
            cache.getOrPrepareString("XYZ: 123.45 / 64.00 / " + frame, 2f, 20f, -1, false, 0, false,
                    () -> taggedPreparedText("churn-" + frame, computeCount));
        }

        // Warm static entry must NOT have been evicted by 1-shot churn!
        assertEquals(1, cache.size());
        assertEquals(0, cache.evictions());
        assertSame(admitted, cache.getOrPrepareString("StaticLabel", 0f, 0f, -1, false, 0, false,
                () -> fail("Warm static entry must survive single-sighting churn storm")));
    }

    @Test
    void setAssociativeAdmissionCachesFiveHundredCooccurringStaticStringsWithoutLockout() {
        // Regression test for B1: 500 distinct static strings (signs/nametags/F3) drawn in the
        // same order every frame must reach ~100% cache hit rate by frame 3 (no slot lockout).
        AtomicLong clock = new AtomicLong(10_000L);
        PreparedTextCache cache = new PreparedTextCache(2048, ONE_SEC_NS, clock::get, false, true);
        AtomicInteger computeCount = new AtomicInteger();

        int count = 500;
        for (int frame = 0; frame < 3; frame++) {
            for (int i = 0; i < count; i++) {
                final int idx = i;
                cache.getOrPrepareString("Line-" + idx + ": static value", 2.0f, idx * 9.0f, -1, true, 0, false,
                        () -> taggedPreparedText("line-" + idx, computeCount));
            }
        }

        // Frame 1: 500 misses (filtered), Frame 2: 500 misses (admitted), Frame 3: ~500 hits!
        int hitsAfterFrame3 = (int) cache.hits();
        assertTrue(
                hitsAfterFrame3 >= 495,
                "Expected >= 99% hit rate (495/500) by frame 3 for 500 static strings, got " + hitsAfterFrame3);

        // Frame 4 must hit ~100% with zero new computes for already-cached lines
        long hitsBeforeFrame4 = cache.hits();
        for (int i = 0; i < count; i++) {
            final int idx = i;
            cache.getOrPrepareString("Line-" + idx + ": static value", 2.0f, idx * 9.0f, -1, true, 0, false,
                    () -> taggedPreparedText("line-f4-" + idx, computeCount));
        }
        long frame4Hits = cache.hits() - hitsBeforeFrame4;
        assertTrue(frame4Hits >= 499, "Expected >= 499/500 hits on frame 4, got " + frame4Hits);
    }

    @Test
    void reentrantFormattedCharSequenceDoesNotCorruptSharedProbe() {
        AtomicLong clock = new AtomicLong(1_000L);
        PreparedTextCache cache = new PreparedTextCache(32, ONE_SEC_NS, clock::get, false);
        AtomicInteger computeCount = new AtomicInteger();

        FormattedCharSequence reentrant = sink -> {
            // Re-enter prepareText on the same cache from inside accept()
            Font.PreparedText nested = cache.getOrPrepareFormatted(
                    FormattedCharSequence.forward("Inner", Style.EMPTY),
                    0f, 0f, -1, false, false, 0,
                    () -> taggedPreparedText("inner", computeCount));
            assertNotNull(nested);
            return sink.accept(0, Style.EMPTY, 'O') && sink.accept(1, Style.EMPTY, 'K');
        };

        Font.PreparedText outer = cache.getOrPrepareFormatted(
                reentrant, 0f, 0f, -1, false, false, 0,
                () -> taggedPreparedText("outer", computeCount));
        assertEquals("outer", extractFirstGlyphId(outer));
        assertTrue(cache.uncacheableBypasses() >= 1);

        // Subsequent normal call must still work cleanly and hit the cached outer entry
        Font.PreparedText hit = cache.getOrPrepareFormatted(
                FormattedCharSequence.forward("OK", Style.EMPTY),
                0f, 0f, -1, false, false, 0,
                () -> fail("Outer key 'OK' must remain intact after re-entrant call"));
        assertSame(outer, hit);
    }

    @Test
    void nonResourceSpriteFontAndOversizedStringsBypassCache() {
        AtomicLong clock = new AtomicLong(1_000L);
        PreparedTextCache cache = new PreparedTextCache(64, ONE_SEC_NS, clock::get, false);
        AtomicInteger computeCount = new AtomicInteger();

        // AtlasSprite font description must bypass cache (animated sprite safety)
        FontDescription spriteFont = new FontDescription.AtlasSprite(
                Identifier.withDefaultNamespace("blocks"),
                Identifier.withDefaultNamespace("block/water_still"));
        Style spriteStyle = Style.EMPTY.withFont(spriteFont);
        FormattedCharSequence spriteSeq = FormattedCharSequence.forward("X", spriteStyle);

        cache.getOrPrepareFormatted(spriteSeq, 0f, 0f, -1, false, false, 0, () -> taggedPreparedText("sp1", computeCount));
        cache.getOrPrepareFormatted(spriteSeq, 0f, 0f, -1, false, false, 0, () -> taggedPreparedText("sp2", computeCount));
        assertEquals(2, computeCount.get());
        assertEquals(0, cache.size());
        assertEquals(2, cache.uncacheableBypasses());

        // Over MAX_CACHED_CODEPOINTS must bypass cache
        String huge = "A".repeat(PreparedTextCache.MAX_CACHED_CODEPOINTS + 1);
        cache.getOrPrepareString(huge, 0f, 0f, -1, false, 0, false, () -> taggedPreparedText("huge", computeCount));
        assertEquals(3, computeCount.get());
        assertEquals(0, cache.size());
        assertEquals(3, cache.uncacheableBypasses());
    }

    @Test
    void boundedLruEvictsLeastRecentlyUsedEntry() {
        AtomicLong clock = new AtomicLong(1_000L);
        PreparedTextCache cache = new PreparedTextCache(3, ONE_SEC_NS, clock::get, false);
        AtomicInteger computeCount = new AtomicInteger();

        cache.getOrPrepareString("K1", 0f, 0f, -1, false, 0, false, () -> taggedPreparedText("K1", computeCount));
        cache.getOrPrepareString("K2", 0f, 0f, -1, false, 0, false, () -> taggedPreparedText("K2", computeCount));
        cache.getOrPrepareString("K3", 0f, 0f, -1, false, 0, false, () -> taggedPreparedText("K3", computeCount));
        assertEquals(3, cache.size());

        // Touch K1 so K2 becomes the least-recently-used entry
        cache.getOrPrepareString("K1", 0f, 0f, -1, false, 0, false, () -> fail("K1 must hit"));
        assertEquals(1, cache.hits());

        // Insert K4 -> K2 must be evicted, K1/K3/K4 stay cached
        cache.getOrPrepareString("K4", 0f, 0f, -1, false, 0, false, () -> taggedPreparedText("K4", computeCount));
        assertEquals(3, cache.size());
        assertEquals(1, cache.evictions());

        cache.getOrPrepareString("K1", 0f, 0f, -1, false, 0, false, () -> fail("K1 must survive"));
        cache.getOrPrepareString("K3", 0f, 0f, -1, false, 0, false, () -> fail("K3 must survive"));
        cache.getOrPrepareString("K4", 0f, 0f, -1, false, 0, false, () -> fail("K4 must survive"));

        // K2 must miss and recompute
        int before = computeCount.get();
        cache.getOrPrepareString("K2", 0f, 0f, -1, false, 0, false, () -> taggedPreparedText("K2-recomputed", computeCount));
        assertEquals(before + 1, computeCount.get());
    }

    @Test
    void ttlExpiryAndSweepEvictStaleEntriesWhileKeepingFreshOnes() {
        AtomicLong clock = new AtomicLong(1_000_000L);
        PreparedTextCache cache = new PreparedTextCache(64, ONE_SEC_NS, clock::get, false);
        AtomicInteger computeCount = new AtomicInteger();

        cache.getOrPrepareString("stale", 0f, 0f, -1, false, 0, false, () -> taggedPreparedText("stale", computeCount));

        // 500ms later: still valid; also insert "fresh"
        clock.addAndGet(500_000_000L);
        cache.getOrPrepareString("stale", 0f, 0f, -1, false, 0, false, () -> fail("Should hit before TTL"));
        cache.getOrPrepareString("fresh", 0f, 0f, -1, false, 0, false, () -> taggedPreparedText("fresh", computeCount));
        assertEquals(1, cache.hits());

        // Advance 700ms, touch only "fresh", advance 400ms (stale=1100ms expired, fresh=400ms valid)
        clock.addAndGet(700_000_000L);
        cache.getOrPrepareString("fresh", 0f, 0f, -1, false, 0, false, () -> fail("fresh should hit at 700ms"));
        clock.addAndGet(400_000_000L);

        int swept = cache.sweepExpired();
        assertEquals(1, swept);
        assertEquals(1, cache.size());
        assertTrue(cache.ttlExpirations() >= 1);

        // "fresh" still hits, "stale" misses
        cache.getOrPrepareString("fresh", 0f, 0f, -1, false, 0, false, () -> fail("fresh must survive sweep"));
        int before = computeCount.get();
        cache.getOrPrepareString("stale", 0f, 0f, -1, false, 0, false, () -> taggedPreparedText("stale2", computeCount));
        assertEquals(before + 1, computeCount.get());
    }

    @Test
    void epochReloadHardClearsRegisteredCache() {
        AtomicLong clock = new AtomicLong(10_000L);
        PreparedTextCache cache = new PreparedTextCache(64, ONE_SEC_NS, clock::get, true);
        AtomicInteger computeCount = new AtomicInteger();

        cache.getOrPrepareString("ReloadMe", 0f, 0f, -1, false, 0, false, () -> taggedPreparedText("v1", computeCount));
        assertEquals(1, cache.size());

        long prevEpoch = PreparedTextEpoch.current();
        long nextEpoch = PreparedTextEpoch.invalidateAll("unit-test-reload");
        assertTrue(nextEpoch > prevEpoch);
        assertEquals(0, cache.size());

        // Subsequent lookup must recompute
        Font.PreparedText v2 = cache.getOrPrepareString("ReloadMe", 0f, 0f, -1, false, 0, false,
                () -> taggedPreparedText("v2", computeCount));
        assertEquals(2, computeCount.get());
        assertEquals("v2", extractFirstGlyphId(v2));
    }

    @Test
    void closedTextureViewEvictsEntryImmediatelyOnNextLookup() {
        AtomicLong clock = new AtomicLong(10_000L);
        PreparedTextCache cache = new PreparedTextCache(64, ONE_SEC_NS, clock::get, false);
        AtomicInteger computeCount = new AtomicInteger();

        StubTextureView liveView = new StubTextureView();
        Font.PreparedText first = cache.getOrPrepareString("AtlasGlyph", 0f, 0f, -1, false, 0, false, () -> {
            computeCount.incrementAndGet();
            return fakePreparedText(
                    new ScreenRectangle(0, 0, 8, 9),
                    List.of(),
                    List.of(new StubGlyph("v1", Style.EMPTY, liveView)),
                    List.of(),
                    List.of());
        });
        assertSame(first, cache.getOrPrepareString("AtlasGlyph", 0f, 0f, -1, false, 0, false, () -> fail("must hit while open")));

        // Simulate font atlas recreation closing the old GpuTextureView
        liveView.close();

        StubTextureView freshView = new StubTextureView();
        Font.PreparedText rebuilt = cache.getOrPrepareString("AtlasGlyph", 0f, 0f, -1, false, 0, false, () -> {
            computeCount.incrementAndGet();
            return fakePreparedText(
                    new ScreenRectangle(0, 0, 8, 9),
                    List.of(),
                    List.of(new StubGlyph("v2", Style.EMPTY, freshView)),
                    List.of(),
                    List.of());
        });

        assertEquals(2, computeCount.get());
        assertEquals(1, cache.closedTextureEvictions());
        assertEquals("v2", extractFirstGlyphId(rebuilt));
    }

    // --- Test stubs ---

    private static Font.PreparedText taggedPreparedText(String id, AtomicInteger counter) {
        counter.incrementAndGet();
        StubTextureView view = new StubTextureView();
        return fakePreparedText(
                new ScreenRectangle(0, 0, 10, 9),
                List.of(),
                List.of(new StubGlyph(id, Style.EMPTY, view)),
                List.of(),
                List.of());
    }

    private static String extractFirstGlyphId(Font.PreparedText prepared) {
        String[] found = new String[1];
        prepared.visit(new Font.GlyphVisitor() {
            @Override
            public void acceptGlyph(TextRenderable.Styled glyph) {
                if (found[0] == null && glyph instanceof StubGlyph sg) {
                    found[0] = sg.id;
                }
            }
        });
        return found[0];
    }

    private static Font.PreparedText fakePreparedText(
            ScreenRectangle bounds,
            List<TextRenderable> preEffects,
            List<TextRenderable.Styled> glyphs,
            List<TextRenderable> postEffects,
            List<EmptyArea> emptyAreas
    ) {
        return new Font.PreparedText() {
            @Override
            public void visit(Font.GlyphVisitor visitor) {
                for (TextRenderable e : preEffects) visitor.acceptEffect(e);
                for (TextRenderable.Styled g : glyphs) visitor.acceptGlyph(g);
                for (TextRenderable e : postEffects) visitor.acceptEffect(e);
                for (EmptyArea a : emptyAreas) visitor.acceptEmptyArea(a);
            }

            @Override
            public ScreenRectangle bounds() {
                return bounds;
            }
        };
    }

    private static final class StubTextureView implements GpuTextureView {
        private final AtomicBoolean closed = new AtomicBoolean(false);

        @Override
        public boolean isClosed() {
            return closed.get();
        }

        @Override
        public void close() {
            closed.set(true);
        }

        @Override
        public GpuTexture texture() {
            return null;
        }

        @Override
        public int baseMipLevel() {
            return 0;
        }

        @Override
        public int mipLevels() {
            return 1;
        }

        @Override
        public int getWidth(int mipLevel) {
            return 256;
        }

        @Override
        public int getHeight(int mipLevel) {
            return 256;
        }
    }

    private static class StubEffect implements TextRenderable {
        final String id;
        final GpuTextureView view;

        StubEffect(String id, GpuTextureView view) {
            this.id = id;
            this.view = view;
        }

        @Override
        public void render(Matrix4fc pose, VertexConsumer consumer, int packedLight, boolean flat) {}

        @Override
        public RenderType renderType(Font.DisplayMode displayMode) {
            return null;
        }

        @Override
        public GpuTextureView textureView() {
            return view;
        }

        @Override
        public RenderPipeline guiPipeline() {
            return null;
        }

        @Override
        public float left() { return 0; }
        @Override
        public float top() { return 0; }
        @Override
        public float right() { return 10; }
        @Override
        public float bottom() { return 9; }
    }

    private static final class StubGlyph extends StubEffect implements TextRenderable.Styled {
        private final Style style;

        StubGlyph(String id, Style style, GpuTextureView view) {
            super(id, view);
            this.style = style;
        }

        @Override
        public Style style() {
            return style;
        }
    }
}
