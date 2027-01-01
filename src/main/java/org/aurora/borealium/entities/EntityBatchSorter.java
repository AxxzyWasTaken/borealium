package org.aurora.borealium.entities;

import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.EntityType;
import org.aurora.borealium.api.BorealiumServices;

import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Stable, zero-allocation (after warmup), win-gated, opaque-only entity batching sorter for
 * {@code LevelRenderer.submitEntities}.
 *
 * <p>Groups confirmed-opaque vanilla entities by {@link EntityType} in first-seen order so
 * {@code EntityRenderDispatcher.submit} processes identical entity types contiguously, keeping
 * {@code EntityRenderer} / {@code EntityModel} call sites and unbatched item/block submits hot in
 * cache. Skips small crowds (&lt; {@link #MIN_SORT_SIZE} entities) and skips list rewrites when
 * fewer than {@link #MIN_SAVED_TRANSITIONS} type transitions would be eliminated (for example,
 * mixed crowds of mostly distinct mob types).</p>
 *
 * <p><strong>Translucent &amp; Modded Safety Invariant:</strong> Every potentially translucent,
 * invisible, glowing, name-tagged, dying, or non-allowlisted/modded entity is <em>pinned at its
 * exact original index</em> and is NEVER reordered.</p>
 */
public final class EntityBatchSorter {
    public static final int MIN_SORT_SIZE = 16;
    public static final int MIN_SAVED_TRANSITIONS = 4;

    /**
     * Conservative allowlist of vanilla {@code minecraft:} entity types whose body rendering is
     * opaque/cutout (order-independent under depth testing). Any translucent, ghost, glass,
     * water-like, projectile, display, player, armor-stand, or modded entity type is excluded
     * and stays pinned at its exact original index.
     */
    private static final Set<String> OPAQUE_VANILLA_ENTITY_PATHS = Set.of(
            // Villagers & golems
            "villager", "wandering_trader", "iron_golem", "snow_golem",
            // Farm & passive animals
            "cow", "mooshroom", "sheep", "pig", "chicken",
            "horse", "donkey", "mule", "skeleton_horse", "zombie_horse",
            "llama", "trader_llama", "camel",
            "wolf", "cat", "ocelot", "fox", "rabbit", "panda", "polar_bear",
            "turtle", "sniffer", "armadillo", "goat", "frog", "tadpole",
            "axolotl", "bee", "parrot", "bat", "strider",
            // Fish & aquatic opaque mobs
            "cod", "salmon", "pufferfish", "tropical_fish", "squid", "glow_squid", "dolphin",
            // Overworld & Nether opaque hostile mobs
            "zombie", "zombie_villager", "husk", "drowned",
            "skeleton", "stray", "bogged", "wither_skeleton",
            "creeper", "spider", "cave_spider", "enderman", "endermite", "silverfish",
            "witch", "pillager", "vindicator", "evoker", "ravager",
            "piglin", "piglin_brute", "zombified_piglin", "hoglin", "zoglin",
            "blaze", "warden", "creaking"
    );

    // Render-thread identity cache: EntityType -> verified opaque vanilla allowlist bit
    private static final ThreadLocal<IdentityHashMap<EntityType<?>, Boolean>> TYPE_SAFE_CACHE =
            ThreadLocal.withInitial(() -> new IdentityHashMap<>(64));

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private EntityBatchSorter() {}

    /**
     * Groups confirmed-opaque entities in {@code states} stably by {@link EntityType} while
     * leaving all non-opaque, invisible, glowing, name-tagged, or modded entities pinned at
     * their exact original indices.
     */
    public static boolean sortOpaqueEntitiesInPlace(List<EntityRenderState> states) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENTITY_PARTICLE_OPT) == 0) {
            return false;
        }
        if (states == null || states.size() < MIN_SORT_SIZE) {
            return false;
        }
        return sortOpaqueInPlace(states, EntityBatchSorter::isOpaqueSortSafe, EntityBatchSorter::entityTypeKey);
    }

    /**
     * Conservative opaque-entity predicate. Returns {@code true} only when reordering this
     * entity relative to other opaque entities cannot affect translucent blending, outlines,
     * nametags, or modded custom depth ordering.
     */
    public static boolean isOpaqueSortSafe(EntityRenderState state) {
        if (state == null || state.entityType == null) {
            return false;
        }
        if (state.isInvisible || state.appearsGlowing()) {
            return false;
        }
        if (state.nameTag != null || state.scoreText != null) {
            return false;
        }
        if (state instanceof LivingEntityRenderState living) {
            if (living.isInvisibleToPlayer || living.deathTime > 0.0F) {
                return false;
            }
        }
        return isOpaqueVanillaEntityType(state.entityType);
    }

    public static boolean isOpaqueVanillaEntityPath(String namespace, String path) {
        return "minecraft".equals(namespace) && path != null && OPAQUE_VANILLA_ENTITY_PATHS.contains(path);
    }

    private static EntityType<?> entityTypeKey(EntityRenderState state) {
        return state.entityType;
    }

    private static boolean isOpaqueVanillaEntityType(EntityType<?> type) {
        IdentityHashMap<EntityType<?>, Boolean> cache = TYPE_SAFE_CACHE.get();
        Boolean cached = cache.get(type);
        if (cached != null) {
            return cached;
        }
        boolean safe = false;
        try {
            Identifier key = EntityType.getKey(type);
            if (key != null) {
                safe = isOpaqueVanillaEntityPath(key.getNamespace(), key.getPath());
            }
        } catch (Throwable ignored) {
            safe = false;
        }
        cache.put(type, safe);
        return safe;
    }

    /**
     * Pure generic O(N) stable, zero-boxing bucket grouping for opaque-safe items.
     *
     * <p>Keys returned by {@code groupKeyFn} are compared by reference identity ({@code ==},
     * matching singleton {@link EntityType} instances). Every item for which
     * {@code isOpaqueSafe.test(item)} returns {@code false} remains at its exact original index in
     * {@code items}. Opaque-safe items are grouped stably in first-seen key order and written back
     * strictly into the opaque-safe slot indices only when doing so eliminates at least
     * {@link #MIN_SAVED_TRANSITIONS} key transitions.</p>
     *
     * @return {@code true} if the list was actually reordered, {@code false} if already grouped,
     *         below {@link #MIN_SORT_SIZE}, or below {@link #MIN_SAVED_TRANSITIONS}.
     */
    @SuppressWarnings("unchecked")
    public static <T> boolean sortOpaqueInPlace(
            List<T> items,
            Predicate<T> isOpaqueSafe,
            Function<T, ?> groupKeyFn
    ) {
        if (items == null) {
            return false;
        }
        int n = items.size();
        if (n < MIN_SORT_SIZE) {
            return false;
        }

        Scratch s = SCRATCH.get();
        s.ensureCapacity(n);
        Reference2IntOpenHashMap<Object> keyToBucket = s.keyToBucket;
        keyToBucket.clear();

        int opaqueCount = 0;
        int bucketCount = 0;
        int runTransitions = 0;
        Object prevKey = null;

        for (int i = 0; i < n; i++) {
            T item = items.get(i);
            if (item == null || !isOpaqueSafe.test(item)) {
                continue;
            }
            Object key = groupKeyFn.apply(item);
            if (key == null) {
                continue;
            }
            int slot = opaqueCount++;
            s.opaqueIndices[slot] = i;
            s.opaqueItems[slot] = item;
            s.nextInBucket[slot] = -1;

            int bucket = keyToBucket.getInt(key);
            if (bucket < 0) {
                bucket = bucketCount++;
                keyToBucket.put(key, bucket);
                s.bucketHead[bucket] = slot;
                s.bucketTail[bucket] = slot;
            } else {
                s.nextInBucket[s.bucketTail[bucket]] = slot;
                s.bucketTail[bucket] = slot;
            }

            if (slot > 0 && key != prevKey) {
                runTransitions++;
            }
            prevKey = key;
        }

        // Win gate: require meaningful transition reduction before rewriting the list.
        int minPossibleTransitions = Math.max(0, bucketCount - 1);
        int savedTransitions = runTransitions - minPossibleTransitions;
        if (opaqueCount < 2 || bucketCount <= 1 || savedTransitions < MIN_SAVED_TRANSITIONS) {
            Arrays.fill(s.opaqueItems, 0, opaqueCount, null);
            keyToBucket.clear();
            return false;
        }

        // Write grouped opaque items back strictly into opaqueIndices[0..opaqueCount-1].
        int writePos = 0;
        for (int b = 0; b < bucketCount; b++) {
            int cur = s.bucketHead[b];
            while (cur != -1) {
                items.set(s.opaqueIndices[writePos++], (T) s.opaqueItems[cur]);
                cur = s.nextInBucket[cur];
            }
        }

        // Clear references so EntityRenderStates are never retained across frames.
        Arrays.fill(s.opaqueItems, 0, opaqueCount, null);
        keyToBucket.clear();
        return true;
    }

    private static final class Scratch {
        int[] opaqueIndices = new int[256];
        Object[] opaqueItems = new Object[256];
        int[] nextInBucket = new int[256];
        int[] bucketHead = new int[256];
        int[] bucketTail = new int[256];
        final Reference2IntOpenHashMap<Object> keyToBucket = new Reference2IntOpenHashMap<>(64);

        Scratch() {
            keyToBucket.defaultReturnValue(-1);
        }

        void ensureCapacity(int needed) {
            if (opaqueIndices.length >= needed) {
                return;
            }
            int cap = Math.max(needed, opaqueIndices.length * 2);
            opaqueIndices = new int[cap];
            opaqueItems = new Object[cap];
            nextInBucket = new int[cap];
            bucketHead = new int[cap];
            bucketTail = new int[cap];
        }
    }
}
