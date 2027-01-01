package org.aurora.borealium.cpuopt;

import com.mojang.authlib.services.response.FriendData;
import com.mojang.authlib.services.response.FriendDto;
import net.minecraft.client.gui.screens.social.PlayerSocialManager;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.client.renderer.state.LightmapRenderState;
import net.minecraft.world.entity.player.PlayerModelType;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

final class RenderThreadMicroTaxCacheTest {

    // -------------------------------------------------------------------------
    // LightmapRenderStateCache invalidation edge cases
    // -------------------------------------------------------------------------

    @Test
    void lightmapCacheSkipsIdenticalAndInvalidatesOnEverySingleTrigger() {
        LightmapRenderStateCache cache = new LightmapRenderStateCache();
        Object overworld = new Object();
        Object nether = new Object();

        LightmapRenderState state = baseLightmapState();

        // Cold cache must render
        assertTrue(cache.shouldRender(state, overworld));
        cache.recordRendered(state, overworld);
        assertTrue(cache.isValid());

        // Identical state + same level -> skip
        assertFalse(cache.shouldRender(state, overworld));

        // 1. Sub-half-LSB torch flicker does not re-render, but cumulative drift DOES re-render
        state.blockFactor = 1.400f + 0.0008f;
        assertFalse(cache.shouldRender(state, overworld), "sub-half-LSB flicker delta should skip");
        state.blockFactor = 1.400f + 0.0014f;
        assertFalse(cache.shouldRender(state, overworld), "still within epsilon of last rendered value");
        state.blockFactor = 1.400f + 0.0016f;
        assertTrue(cache.shouldRender(state, overworld), "cumulative flicker past epsilon must re-render");
        cache.recordRendered(state, overworld);
        assertFalse(cache.shouldRender(state, overworld));

        // Zero boundary on blockFactor must re-render
        state.blockFactor = 0.0f;
        assertTrue(cache.shouldRender(state, overworld));
        cache.recordRendered(state, overworld);
        state.blockFactor = 0.0005f;
        assertTrue(cache.shouldRender(state, overworld), "crossing 0.0f boundary on blockFactor must re-render");
        state = baseLightmapState();
        cache.recordRendered(state, overworld);

        // 2. Gamma / brightness change
        state.brightness = 0.75f;
        assertTrue(cache.shouldRender(state, overworld));
        state.brightness = 0.5f;
        assertFalse(cache.shouldRender(state, overworld));

        // 3. Sky darkness / lightning / end flash (skyFactor)
        state.skyFactor = 0.85f;
        assertTrue(cache.shouldRender(state, overworld));
        state.skyFactor = 1.0f;
        assertFalse(cache.shouldRender(state, overworld));

        // 4. Night vision / conduit water vision intensity
        state.nightVisionEffectIntensity = 0.4f;
        assertTrue(cache.shouldRender(state, overworld));
        state.nightVisionEffectIntensity = 0.0f;
        assertFalse(cache.shouldRender(state, overworld));

        // 5. Darkness effect scale
        state.darknessEffectScale = 0.25f;
        assertTrue(cache.shouldRender(state, overworld));
        state.darknessEffectScale = 0.0f;
        assertFalse(cache.shouldRender(state, overworld));

        // 6. Boss overlay world darkening
        state.bossOverlayWorldDarkening = 0.5f;
        assertTrue(cache.shouldRender(state, overworld));
        state.bossOverlayWorldDarkening = 0.0f;
        assertFalse(cache.shouldRender(state, overworld));

        // 7. All 4 RGB vector tints (blockLightTint, skyLightColor, ambientColor, nightVisionColor)
        state.blockLightTint = new Vector3f(1.0f, 0.9f, 0.81f);
        assertTrue(cache.shouldRender(state, overworld));
        state.blockLightTint = new Vector3f(1.0f, 0.9f, 0.8f);

        state.skyLightColor = new Vector3f(0.8f, 0.85f, 0.99f);
        assertTrue(cache.shouldRender(state, overworld));
        state.skyLightColor = new Vector3f(0.8f, 0.85f, 1.0f);

        state.ambientColor = new Vector3f(0.11f, 0.1f, 0.1f);
        assertTrue(cache.shouldRender(state, overworld));
        state.ambientColor = new Vector3f(0.1f, 0.1f, 0.1f);

        state.nightVisionColor = new Vector3f(0.6f, 0.99f, 0.7f);
        assertTrue(cache.shouldRender(state, overworld));
        state.nightVisionColor = new Vector3f(0.6f, 1.0f, 0.7f);
        assertFalse(cache.shouldRender(state, overworld));

        // 8. Dimension / ClientLevel switch with IDENTICAL numeric state must re-render
        assertTrue(cache.shouldRender(state, nether));
        cache.recordRendered(state, nether);
        assertFalse(cache.shouldRender(state, nether));
        assertTrue(cache.shouldRender(state, overworld));

        // Null <-> non-null level transition
        assertTrue(cache.shouldRender(state, null));
        cache.recordRendered(state, null);
        assertFalse(cache.shouldRender(state, null));
        assertTrue(cache.shouldRender(state, overworld));

        // 9. NaN always renders and invalidates rather than poisoning cache
        cache.recordRendered(state, overworld);
        assertFalse(cache.shouldRender(state, overworld));
        state.brightness = Float.NaN;
        assertTrue(cache.shouldRender(state, overworld));
        cache.recordRendered(state, overworld);
        assertFalse(cache.isValid());

        // 10. Resource-pack / shader reload (F3+T) invalidates even with identical numeric state
        state = baseLightmapState();
        cache.recordRendered(state, overworld);
        assertFalse(cache.shouldRender(state, overworld));
        LightmapRenderStateCache.onResourceReload();
        assertTrue(cache.shouldRender(state, overworld), "F3+T shader/resource reload must invalidate lightmap cache");
        cache.recordRendered(state, overworld);
        assertFalse(cache.shouldRender(state, overworld));

        // 11. Explicit invalidate() (Lightmap.close() / master toggle OFF)
        cache.invalidate();
        assertTrue(cache.shouldRender(state, overworld));
    }

    private static LightmapRenderState baseLightmapState() {
        LightmapRenderState s = new LightmapRenderState();
        s.needsUpdate = true;
        s.blockFactor = 1.400f;
        s.skyFactor = 1.0f;
        s.brightness = 0.5f;
        s.darknessEffectScale = 0.0f;
        s.nightVisionEffectIntensity = 0.0f;
        s.bossOverlayWorldDarkening = 0.0f;
        s.blockLightTint = new Vector3f(1.0f, 0.9f, 0.8f);
        s.skyLightColor = new Vector3f(0.8f, 0.85f, 1.0f);
        s.ambientColor = new Vector3f(0.1f, 0.1f, 0.1f);
        s.nightVisionColor = new Vector3f(0.6f, 1.0f, 0.7f);
        return s;
    }

    // -------------------------------------------------------------------------
    // RendererLookupCache & AvatarRendererCache resource-reload + concurrency
    // -------------------------------------------------------------------------

    @Test
    void rendererLookupCacheHandlesLookupsReloadsAndMapMutations() {
        RendererLookupCache<Object, String> cache = new RendererLookupCache<>();
        Object k1 = new Object();
        Object k2 = new Object();
        Object k3 = new Object();
        Object missing = new Object();

        Map<Object, String> initial = Map.of(k1, "r1", k2, "r2");
        assertEquals("r1", cache.get(initial, k1));
        assertEquals("r2", cache.get(initial, k2));
        assertNull(cache.get(initial, missing));

        // Resource pack reload replaces map with new renderer instances
        Map<Object, String> reloaded = Map.of(k1, "r1_v2", k2, "r2_v2", k3, "r3_v2");
        cache.rebuildFrom(reloaded);
        assertEquals("r1_v2", cache.get(reloaded, k1));
        assertEquals("r3_v2", cache.get(reloaded, k3));

        // Unannounced map replacement auto-invalidates without explicit rebuildFrom
        Map<Object, String> swapped = Map.of(k1, "r1_v3");
        assertEquals("r1_v3", cache.get(swapped, k1));
        assertNull(cache.get(swapped, k2));

        // Mutable map size change auto-invalidates
        Map<Object, String> mutable = new HashMap<>();
        mutable.put(k1, "m1");
        assertEquals("m1", cache.get(mutable, k1));
        mutable.put(k2, "m2");
        assertEquals("m2", cache.get(mutable, k2));
        assertNull(cache.get(mutable, null));

        // Empty map handled cleanly
        Map<Object, String> empty = Collections.emptyMap();
        assertNull(cache.get(empty, k1));
    }

    @Test
    void rendererLookupCacheIsThreadSafeDuringConcurrentReloads() throws Exception {
        RendererLookupCache<Object, Integer> cache = new RendererLookupCache<>();
        Object[] keys = new Object[64];
        Map<Object, Integer> mapA = new HashMap<>();
        Map<Object, Integer> mapB = new HashMap<>();
        for (int i = 0; i < keys.length; i++) {
            keys[i] = new Object();
            mapA.put(keys[i], i);
            mapB.put(keys[i], i + 1000);
        }
        Map<Object, Integer> immA = Map.copyOf(mapA);
        Map<Object, Integer> immB = Map.copyOf(mapB);
        cache.rebuildFrom(immA);

        AtomicBoolean running = new AtomicBoolean(true);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            Future<Void> reloader = pool.submit(() -> {
                for (int r = 0; r < 500; r++) {
                    cache.rebuildFrom((r & 1) == 0 ? immA : immB);
                }
                running.set(false);
                return null;
            });

            List<Future<Void>> readers = new ArrayList<>();
            for (int t = 0; t < 3; t++) {
                readers.add(pool.submit(() -> {
                    while (running.get()) {
                        for (int i = 0; i < keys.length; i++) {
                            Integer vA = cache.get(immA, keys[i]);
                            assertEquals(i, vA);
                            Integer vB = cache.get(immB, keys[i]);
                            assertEquals(i + 1000, vB);
                        }
                    }
                    return null;
                }));
            }
            reloader.get();
            for (Future<Void> r : readers) {
                r.get();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void avatarRendererCachePreservesSlimFallbackAndReloadInvalidation() {
        AvatarRendererCache<String> cache = new AvatarRendererCache<>();
        Map<PlayerModelType, String> full = Map.of(
                PlayerModelType.WIDE, "wide-v1",
                PlayerModelType.SLIM, "slim-v1");
        assertEquals("wide-v1", cache.get(full, PlayerModelType.WIDE));
        assertEquals("slim-v1", cache.get(full, PlayerModelType.SLIM));
        // Immutable JDK Map.of throws NPE on null key — preserve exact vanilla semantics
        assertThrows(NullPointerException.class, () -> cache.get(full, null));
        // Mutable HashMap allows null key -> falls back to WIDE
        Map<PlayerModelType, String> mutable = new HashMap<>(full);
        assertEquals("wide-v1", cache.get(mutable, null));

        // Resource pack reload replaces both WIDE and SLIM renderers
        Map<PlayerModelType, String> reloaded = Map.of(
                PlayerModelType.WIDE, "wide-v2",
                PlayerModelType.SLIM, "slim-v2");
        cache.rebuildFrom(reloaded);
        assertEquals("wide-v2", cache.get(reloaded, PlayerModelType.WIDE));
        assertEquals("slim-v2", cache.get(reloaded, PlayerModelType.SLIM));

        // Missing SLIM entry falls back to WIDE (exact vanilla semantics)
        Map<PlayerModelType, String> wideOnly = Map.of(PlayerModelType.WIDE, "wide-only");
        assertEquals("wide-only", cache.get(wideOnly, PlayerModelType.SLIM));

        // Empty / null map safety
        Map<PlayerModelType, String> empty = new EnumMap<>(PlayerModelType.class);
        assertNull(cache.get(empty, PlayerModelType.WIDE));
        assertNull(cache.get(empty, PlayerModelType.SLIM));
        assertNull(cache.get(null, PlayerModelType.WIDE));
    }

    // -------------------------------------------------------------------------
    // SocialFriendsCache mutation & invalidation edge cases
    // -------------------------------------------------------------------------

    @Test
    void socialFriendsCacheAvoidsReallocationAndInvalidatesOnAllMutations() {
        SocialFriendsCache cache = new SocialFriendsCache();
        UUID alice = UUID.randomUUID();
        UUID bob = UUID.randomUUID();
        UUID charlie = UUID.randomUUID();

        FriendData v1 = new FriendData(
                List.of(new FriendDto(alice, "Alice")),
                List.of(new FriendDto(bob, "Bob")),
                List.of());

        List<PlayerSocialManager.PlayerData> f1 = cache.getFriends(v1);
        List<PlayerSocialManager.PlayerData> f1Again = cache.getFriends(v1);
        assertSame(f1, f1Again, "Repeated getFriends() on unchanged FriendData must return cached list");
        assertEquals(1, f1.size());
        assertEquals(alice, f1.get(0).id());
        assertEquals("Alice", f1.get(0).name());
        assertTrue(cache.isFriend(v1, alice));
        assertFalse(cache.isFriend(v1, bob));
        assertFalse(cache.isFriend(v1, null));

        // Returned lists must be unmodifiable
        assertThrows(UnsupportedOperationException.class,
                () -> f1.add(new PlayerSocialManager.PlayerData(charlie, "Charlie")));

        List<PlayerSocialManager.PlayerData> in1 = cache.getIncomingRequests(v1);
        assertSame(in1, cache.getIncomingRequests(v1));
        assertEquals(1, in1.size());
        assertEquals(bob, in1.get(0).id());
        assertTrue(cache.getOutgoingRequests(v1).isEmpty());

        // Friend added / removed via new FriendData snapshot
        FriendData v2 = new FriendData(
                List.of(new FriendDto(alice, "Alice"), new FriendDto(bob, "Bob")),
                List.of(),
                List.of(new FriendDto(charlie, "Charlie")));
        List<PlayerSocialManager.PlayerData> f2 = cache.getFriends(v2);
        assertNotSame(f1, f2);
        assertEquals(2, f2.size());
        assertTrue(cache.isFriend(v2, bob));
        assertTrue(cache.getIncomingRequests(v2).isEmpty());
        assertEquals(1, cache.getOutgoingRequests(v2).size());
        assertEquals(charlie, cache.getOutgoingRequests(v2).get(0).id());

        // Backing mutable list size mutation auto-invalidates
        List<FriendDto> mutableFriends = new ArrayList<>();
        mutableFriends.add(new FriendDto(alice, "Alice"));
        FriendData mutableData = new FriendData(mutableFriends, List.of(), List.of());
        assertEquals(1, cache.getFriends(mutableData).size());
        mutableFriends.add(new FriendDto(charlie, "Charlie"));
        assertEquals(2, cache.getFriends(mutableData).size());
        assertTrue(cache.isFriend(mutableData, charlie));

        // Explicit invalidate() forces fresh remap (used by hide/show/remote listener)
        List<PlayerSocialManager.PlayerData> beforeInv = cache.getFriends(v2);
        cache.invalidate();
        List<PlayerSocialManager.PlayerData> afterInv = cache.getFriends(v2);
        assertNotSame(beforeInv, afterInv);
        assertEquals(beforeInv, afterInv);

        // Null FriendData handled safely
        assertTrue(cache.getFriends(null).isEmpty());
        assertFalse(cache.isFriend(null, alice));
    }

    // -------------------------------------------------------------------------
    // LimbAnimationFastPath & ToastManagerCompat
    // -------------------------------------------------------------------------

    @Test
    void limbAnimationFastPathElidesOnlyStationaryOrDistantBarelyMoving() {
        assertFalse(LimbAnimationFastPath.shouldElideLimbTrig(null));

        LivingEntityRenderState state = new LivingEntityRenderState();
        // Stationary (including GUI distanceToCameraSq == 0)
        state.walkAnimationSpeed = 0.0F;
        state.distanceToCameraSq = 0.0;
        assertTrue(LimbAnimationFastPath.shouldElideLimbTrig(state));

        state.walkAnimationSpeed = -1.0E-6F;
        assertTrue(LimbAnimationFastPath.shouldElideLimbTrig(state));

        // Moving close -> never elide
        state.walkAnimationSpeed = 0.02F;
        state.distanceToCameraSq = 100.0;
        assertFalse(LimbAnimationFastPath.shouldElideLimbTrig(state));

        // Exact boundary distance (48^2 = 2304) -> do not elide
        state.distanceToCameraSq = LimbAnimationFastPath.DISTANT_SQ_THRESHOLD;
        assertFalse(LimbAnimationFastPath.shouldElideLimbTrig(state));

        // Distant (> 48 blocks) and barely moving -> elide
        state.distanceToCameraSq = 2500.0;
        assertTrue(LimbAnimationFastPath.shouldElideLimbTrig(state));

        // Distant but actively walking -> never elide
        state.walkAnimationSpeed = 0.15F;
        assertFalse(LimbAnimationFastPath.shouldElideLimbTrig(state));

        // NaN safety -> never elide
        state.walkAnimationSpeed = Float.NaN;
        state.distanceToCameraSq = 10_000.0;
        assertFalse(LimbAnimationFastPath.shouldElideLimbTrig(state));

        state.walkAnimationSpeed = 0.02F;
        state.distanceToCameraSq = Double.NaN;
        assertFalse(LimbAnimationFastPath.shouldElideLimbTrig(state));
    }

    @Test
    void toastManagerCompatResolvesRealMinecraftFields() {
        assertTrue(ToastManagerCompat.isAvailable(),
                "ToastManagerCompat must resolve nowPlayingToast and ToastInstance.update() on MC 26.3");
    }
}
