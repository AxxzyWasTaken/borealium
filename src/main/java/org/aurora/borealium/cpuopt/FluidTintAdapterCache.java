package org.aurora.borealium.cpuopt;

import net.caffeinemc.mods.sodium.client.model.color.ColorProvider;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.world.level.material.FluidState;

import java.util.function.Function;

/**
 * Per-thread 4-slot true-LRU identity cache for {@code FabricColorProviders.adapt(BlockTintSource)}.
 *
 * <p>Caches the exact {@link ColorProvider} object returned by Sodium's {@code adapt(...)}
 * (preserving any upstream Sodium behavior or third-party mixins on {@code FabricFluidAdapter})
 * in a bounded 4-slot shift-register LRU per thread (zero locking, zero contention, zero
 * closure allocation on cache hits via {@link #getIfPresent(BlockTintSource)} /
 * {@link #put(BlockTintSource, ColorProvider)}, and never evicts slot 0 MRU).</p>
 */
public final class FluidTintAdapterCache {
    static final int CACHE_SLOTS = 4;

    private static volatile ColorProvider<FluidState> cachedNullProvider;

    private static final ThreadLocal<ThreadCache> THREAD_CACHE = ThreadLocal.withInitial(ThreadCache::new);

    private FluidTintAdapterCache() {}

    /**
     * Zero-allocation fast-path lookup for a cached adapter on the current thread.
     * Returns {@code null} on cache miss.
     */
    public static ColorProvider<FluidState> getIfPresent(BlockTintSource tintSource) {
        if (tintSource == null) {
            return cachedNullProvider;
        }
        return THREAD_CACHE.get().getIfPresent(tintSource);
    }

    /**
     * Inserts a newly created adapter into the current thread's MRU slot (or the static
     * null-tint cache slot when {@code tintSource == null}) and returns {@code provider}.
     */
    public static ColorProvider<FluidState> put(
            BlockTintSource tintSource,
            ColorProvider<FluidState> provider) {
        if (provider == null) {
            return null;
        }
        if (tintSource == null) {
            cachedNullProvider = provider;
            return provider;
        }
        THREAD_CACHE.get().put(tintSource, provider);
        return provider;
    }

    /**
     * Convenience lookup-or-compute helper for callers and unit tests.
     */
    public static ColorProvider<FluidState> getOrCreate(
            BlockTintSource tintSource,
            Function<BlockTintSource, ColorProvider<FluidState>> factory) {
        ColorProvider<FluidState> hit = getIfPresent(tintSource);
        if (hit != null) {
            return hit;
        }
        return put(tintSource, factory.apply(tintSource));
    }

    static void clearCurrentThread() {
        THREAD_CACHE.remove();
    }

    private static final class ThreadCache {
        private final BlockTintSource[] keys = new BlockTintSource[CACHE_SLOTS];
        private final ColorProvider<FluidState>[] values = createProviderArray();

        @SuppressWarnings("unchecked")
        private static ColorProvider<FluidState>[] createProviderArray() {
            return (ColorProvider<FluidState>[]) new ColorProvider<?>[CACHE_SLOTS];
        }

        ColorProvider<FluidState> getIfPresent(BlockTintSource source) {
            BlockTintSource[] k = this.keys;
            ColorProvider<FluidState>[] v = this.values;
            if (k[0] == source) {
                return v[0];
            }
            for (int i = 1; i < CACHE_SLOTS; i++) {
                if (k[i] == source) {
                    ColorProvider<FluidState> hit = v[i];
                    for (int j = i; j > 0; j--) {
                        k[j] = k[j - 1];
                        v[j] = v[j - 1];
                    }
                    k[0] = source;
                    v[0] = hit;
                    return hit;
                }
            }
            return null;
        }

        void put(BlockTintSource source, ColorProvider<FluidState> created) {
            BlockTintSource[] k = this.keys;
            ColorProvider<FluidState>[] v = this.values;
            for (int j = CACHE_SLOTS - 1; j > 0; j--) {
                k[j] = k[j - 1];
                v[j] = v[j - 1];
            }
            k[0] = source;
            v[0] = created;
        }
    }
}
