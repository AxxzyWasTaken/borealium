package org.aurora.borealium.hudtext;

import java.lang.ref.WeakReference;
import java.util.Iterator;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Global epoch coordinator for {@link PreparedTextCache} instances.
 *
 * <p>Bumped on font resource pack reload ({@code FontManager.apply}), font option changes
 * ({@code FontManager.updateOptions}), font manager shutdown ({@code FontManager.close}),
 * GUI scale/display resize ({@code Minecraft.resizeGui}), and Borealium benchmark toggles.
 * Keeps only {@link WeakReference}s to live caches so discarded {@code Font} instances can
 * be garbage-collected freely.</p>
 */
public final class PreparedTextEpoch {
    private static final AtomicLong EPOCH = new AtomicLong(1L);
    private static final CopyOnWriteArrayList<WeakReference<PreparedTextCache>> CACHES =
            new CopyOnWriteArrayList<>();

    private PreparedTextEpoch() {}

    public static long current() {
        return EPOCH.get();
    }

    public static void register(PreparedTextCache cache) {
        if (cache == null) {
            return;
        }
        pruneDeadRefs();
        CACHES.add(new WeakReference<>(cache));
    }

    /**
     * Atomically advances the global font epoch and eagerly clears all live
     * {@link PreparedTextCache} instances so closed glyph atlas views are released immediately.
     */
    public static long invalidateAll(String reason) {
        long next = EPOCH.incrementAndGet();
        boolean sawDead = false;
        for (WeakReference<PreparedTextCache> ref : CACHES) {
            PreparedTextCache cache = ref.get();
            if (cache != null) {
                cache.clearForEpoch(next);
            } else {
                sawDead = true;
            }
        }
        if (sawDead) {
            pruneDeadRefs();
        }
        return next;
    }

    private static void pruneDeadRefs() {
        if (CACHES.isEmpty()) {
            return;
        }
        Iterator<WeakReference<PreparedTextCache>> it = CACHES.iterator();
        while (it.hasNext()) {
            WeakReference<PreparedTextCache> ref = it.next();
            if (ref.get() == null) {
                CACHES.remove(ref);
            }
        }
    }
}
