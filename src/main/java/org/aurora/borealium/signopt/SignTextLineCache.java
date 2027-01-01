package org.aurora.borealium.signopt;

import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.PlainTextContents;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.FormattedCharSink;
import net.minecraft.world.level.block.entity.SignText;
import org.aurora.borealium.hudtext.PreparedTextEpoch;

import java.util.List;
import java.util.WeakHashMap;

/**
 * Per-{@link SignText} revision cache storing pre-split {@link FormattedCharSequence} lines,
 * precomputed half-widths ({@code -font.width(line) / 2.0f}), and per-line non-empty flags.
 *
 * <p>Because {@link SignText} is immutable in Minecraft 26.3, editing a sign produces a new
 * {@link SignText} instance (naturally invalidating the old entry via weak reference GC), and
 * font/resource reloads automatically invalidate all entries via {@link PreparedTextEpoch}.</p>
 */
public final class SignTextLineCache {
    public static final int MAX_ENTRIES = 4096;

    /**
     * Immutable cached layout for a single {@link SignText} face.
     */
    public static final class CachedSignLines {
        public static final CachedSignLines EMPTY = new CachedSignLines(
                new FormattedCharSequence[0],
                new float[0],
                new boolean[0],
                false,
                0,
                false,
                0
        );

        public final FormattedCharSequence[] lines;
        public final float[] halfNegWidths;
        public final boolean[] nonEmpty;
        public final boolean hasAnyText;
        public final int nonEmptyCount;
        final boolean filtered;
        final int maxLineWidth;

        CachedSignLines(
                FormattedCharSequence[] lines,
                float[] halfNegWidths,
                boolean[] nonEmpty,
                boolean hasAnyText,
                int nonEmptyCount,
                boolean filtered,
                int maxLineWidth
        ) {
            this.lines = lines;
            this.halfNegWidths = halfNegWidths;
            this.nonEmpty = nonEmpty;
            this.hasAnyText = hasAnyText;
            this.nonEmptyCount = nonEmptyCount;
            this.filtered = filtered;
            this.maxLineWidth = maxLineWidth;
        }
    }

    /**
     * Functional abstraction over {@link Font#split} and {@link Font#width} so caching logic
     * is 100% unit-testable without a live Minecraft client bootstrap.
     */
    public interface LineLayouter {
        FormattedCharSequence splitFirstLine(Component component, int maxLineWidth);
        int width(FormattedCharSequence sequence);
    }

    private static final class NonEmptyProbe implements FormattedCharSink {
        boolean found;

        @Override
        public boolean accept(int index, net.minecraft.network.chat.Style style, int codePoint) {
            this.found = true;
            return false; // Stop on first codepoint
        }
    }

    private static final WeakHashMap<SignText, CachedSignLines> CACHE = new WeakHashMap<>();
    private static final NonEmptyProbe PROBE = new NonEmptyProbe();
    private static long lastEpoch = PreparedTextEpoch.current();

    private SignTextLineCache() {}

    /**
     * Zero-allocation fast check that returns {@code true} when all 4 lines of {@code signText}
     * are provably blank plain-text/empty components (avoiding {@link SignText#hasMessage}'s
     * {@code Stream} allocation).
     */
    public static boolean isDefinitelyEmpty(SignText signText, boolean filtered) {
        if (signText == null || signText == SignText.EMPTY) {
            return true;
        }
        List<Component> messages = signText.getMessages(filtered);
        if (messages == null || messages.isEmpty()) {
            return true;
        }
        for (int i = 0, len = messages.size(); i < len; i++) {
            if (!isComponentDefinitelyEmpty(messages.get(i))) {
                return false;
            }
        }
        return true;
    }

    public static boolean isComponentDefinitelyEmpty(Component component) {
        if (component == null || component == CommonComponents.EMPTY) {
            return true;
        }
        if (!component.getSiblings().isEmpty()) {
            return false;
        }
        var contents = component.getContents();
        if (contents == PlainTextContents.EMPTY) {
            return true;
        }
        if (contents instanceof PlainTextContents plain) {
            return plain.text().isEmpty();
        }
        return false;
    }

    /**
     * Retrieves or builds the cached line layout for {@code signText} using the live {@link Font}.
     */
    public static CachedSignLines getOrCompute(
            SignText signText,
            boolean filtered,
            int maxLineWidth,
            Font font
    ) {
        if (signText == null || signText == SignText.EMPTY) {
            SignFastPathConfig.recordLineCacheHit();
            return CachedSignLines.EMPTY;
        }
        if (font == null) {
            return CachedSignLines.EMPTY;
        }
        long currentEpoch = PreparedTextEpoch.current();
        synchronized (CACHE) {
            if (currentEpoch != lastEpoch) {
                CACHE.clear();
                lastEpoch = currentEpoch;
            }
            CachedSignLines cached = CACHE.get(signText);
            if (cached != null && cached.filtered == filtered && cached.maxLineWidth == maxLineWidth) {
                SignFastPathConfig.recordLineCacheHit();
                return cached;
            }
        }

        // Compute outside lock to keep lock hold minimal, then publish.
        CachedSignLines built = buildWithFont(signText, filtered, maxLineWidth, font);
        return publish(signText, built, currentEpoch);
    }

    /**
     * Testable overload accepting a custom {@link LineLayouter}.
     */
    public static CachedSignLines getOrCompute(
            SignText signText,
            boolean filtered,
            int maxLineWidth,
            LineLayouter layouter
    ) {
        if (signText == null || signText == SignText.EMPTY) {
            SignFastPathConfig.recordLineCacheHit();
            return CachedSignLines.EMPTY;
        }
        long currentEpoch = PreparedTextEpoch.current();
        synchronized (CACHE) {
            if (currentEpoch != lastEpoch) {
                CACHE.clear();
                lastEpoch = currentEpoch;
            }
            CachedSignLines cached = CACHE.get(signText);
            if (cached != null && cached.filtered == filtered && cached.maxLineWidth == maxLineWidth) {
                SignFastPathConfig.recordLineCacheHit();
                return cached;
            }
        }

        CachedSignLines built = buildWithLayouter(signText, filtered, maxLineWidth, layouter);
        return publish(signText, built, currentEpoch);
    }

    private static CachedSignLines publish(SignText signText, CachedSignLines built, long epochAtStart) {
        SignFastPathConfig.recordLineCacheMiss();
        synchronized (CACHE) {
            long nowEpoch = PreparedTextEpoch.current();
            if (nowEpoch != lastEpoch) {
                CACHE.clear();
                lastEpoch = nowEpoch;
            }
            if (nowEpoch == epochAtStart) {
                if (CACHE.size() >= MAX_ENTRIES) {
                    CACHE.clear();
                }
                CACHE.put(signText, built);
            }
        }
        return built;
    }

    private static CachedSignLines buildWithFont(
            SignText signText,
            boolean filtered,
            int maxLineWidth,
            Font font
    ) {
        if (isDefinitelyEmpty(signText, filtered)) {
            return new CachedSignLines(
                    new FormattedCharSequence[0],
                    new float[0],
                    new boolean[0],
                    false,
                    0,
                    filtered,
                    maxLineWidth);
        }
        List<Component> messages = signText.getMessages(filtered);
        int count = messages.size();
        FormattedCharSequence[] lines = new FormattedCharSequence[count];
        float[] halfNegWidths = new float[count];
        boolean[] nonEmpty = new boolean[count];
        int nonEmptyCount = 0;

        for (int i = 0; i < count; i++) {
            Component comp = messages.get(i);
            if (isComponentDefinitelyEmpty(comp)) {
                lines[i] = FormattedCharSequence.EMPTY;
                continue;
            }
            List<FormattedCharSequence> split = font.split(comp, maxLineWidth);
            FormattedCharSequence first = split.isEmpty() ? FormattedCharSequence.EMPTY : split.get(0);
            lines[i] = first;
            if (hasAnyCodePoint(first)) {
                nonEmpty[i] = true;
                halfNegWidths[i] = -font.width(first) / 2.0f;
                nonEmptyCount++;
            }
        }
        return new CachedSignLines(
                lines,
                halfNegWidths,
                nonEmpty,
                nonEmptyCount > 0,
                nonEmptyCount,
                filtered,
                maxLineWidth);
    }

    private static CachedSignLines buildWithLayouter(
            SignText signText,
            boolean filtered,
            int maxLineWidth,
            LineLayouter layouter
    ) {
        if (isDefinitelyEmpty(signText, filtered)) {
            return new CachedSignLines(
                    new FormattedCharSequence[0],
                    new float[0],
                    new boolean[0],
                    false,
                    0,
                    filtered,
                    maxLineWidth);
        }
        List<Component> messages = signText.getMessages(filtered);
        int count = messages.size();
        FormattedCharSequence[] lines = new FormattedCharSequence[count];
        float[] halfNegWidths = new float[count];
        boolean[] nonEmpty = new boolean[count];
        int nonEmptyCount = 0;

        for (int i = 0; i < count; i++) {
            Component comp = messages.get(i);
            if (isComponentDefinitelyEmpty(comp)) {
                lines[i] = FormattedCharSequence.EMPTY;
                continue;
            }
            FormattedCharSequence first = layouter.splitFirstLine(comp, maxLineWidth);
            if (first == null) {
                first = FormattedCharSequence.EMPTY;
            }
            lines[i] = first;
            if (hasAnyCodePoint(first)) {
                nonEmpty[i] = true;
                halfNegWidths[i] = -layouter.width(first) / 2.0f;
                nonEmptyCount++;
            }
        }
        return new CachedSignLines(
                lines,
                halfNegWidths,
                nonEmpty,
                nonEmptyCount > 0,
                nonEmptyCount,
                filtered,
                maxLineWidth);
    }

    public static boolean hasAnyCodePoint(FormattedCharSequence sequence) {
        if (sequence == null || sequence == FormattedCharSequence.EMPTY) {
            return false;
        }
        synchronized (PROBE) {
            PROBE.found = false;
            sequence.accept(PROBE);
            return PROBE.found;
        }
    }

    public static void clearForTesting() {
        synchronized (CACHE) {
            CACHE.clear();
            lastEpoch = PreparedTextEpoch.current();
        }
    }

    public static int sizeForTesting() {
        synchronized (CACHE) {
            return CACHE.size();
        }
    }
}
