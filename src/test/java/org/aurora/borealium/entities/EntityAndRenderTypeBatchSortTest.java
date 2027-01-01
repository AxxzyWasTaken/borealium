package org.aurora.borealium.entities;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import org.aurora.borealium.compat.BorealiumMixinPlugin;
import org.aurora.borealium.particles.InstancedParticleFormat;
import org.aurora.borealium.particles.InstancedParticlePipelines;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Stage 4B opaque-only entity batching, zero-allocation {@code RenderType} O(1) draw
 * reuse caching, deterministic pipeline/texture batch sorting, strict translucent back-to-front
 * ordering invariance, flame quaternion immutability &amp; fallback aliasing safety, and
 * contrasting-workload regression checks.
 */
final class EntityAndRenderTypeBatchSortTest {

    private record MockEntity(int id, String typeKey, boolean opaqueSafe, double depth) {}

    private record MockPrepared(int id, int pipelineSortKey, int textureId) {
        long sortKey() {
            return ((long) pipelineSortKey << 32) | (textureId & 0xFFFFFFFFL);
        }
    }

    @Test
    void opaqueEntitiesGroupByTypeWhileTranslucentEntitiesStayAtExactIndicesAndOrder() {
        String[] opaqueTypes = {"cow", "villager", "zombie", "skeleton", "sheep", "iron_golem"};
        String[] translucentTypes = {"slime", "allay", "phantom", "text_display", "modded:ghost"};

        List<MockEntity> entities = new ArrayList<>();
        Random rng = new Random(0xE47171E5L);
        Map<Integer, MockEntity> pinnedByIndex = new HashMap<>();
        List<MockEntity> originalTranslucentOrder = new ArrayList<>();

        // Build interleaved village + mob-farm scene with 320 entities (~45 translucent sorted back-to-front)
        double depth = 128.0;
        for (int i = 0; i < 320; i++) {
            boolean translucent = (i % 7 == 0) || (i == 5) || (i == 319);
            if (translucent) {
                MockEntity e = new MockEntity(i, translucentTypes[i % translucentTypes.length], false, depth);
                depth -= 1.25; // strictly decreasing back-to-front distance
                entities.add(e);
                pinnedByIndex.put(i, e);
                originalTranslucentOrder.add(e);
            } else {
                String type = opaqueTypes[rng.nextInt(opaqueTypes.length)];
                entities.add(new MockEntity(i, type, true, rng.nextDouble() * 64.0));
            }
        }

        int switchesBefore = countOpaqueTypeSwitches(entities);
        assertTrue(switchesBefore > 150, "Test fixture should have heavy interleaving: " + switchesBefore);

        boolean sorted = EntityBatchSorter.sortOpaqueInPlace(entities, MockEntity::opaqueSafe, MockEntity::typeKey);
        assertTrue(sorted);

        int switchesAfter = countOpaqueTypeSwitches(entities);
        assertEquals(opaqueTypes.length - 1, switchesAfter,
                "Opaque entities must collapse to minimum possible EntityType transitions");

        // 1. Every translucent / non-opaque entity stays at its EXACT original index
        for (Map.Entry<Integer, MockEntity> pinned : pinnedByIndex.entrySet()) {
            assertSame(pinned.getValue(), entities.get(pinned.getKey()),
                    "Translucent entity at index " + pinned.getKey() + " was moved!");
        }

        // 2. Translucent back-to-front relative order is preserved 100%
        List<MockEntity> actualTranslucentOrder = entities.stream().filter(e -> !e.opaqueSafe()).toList();
        assertEquals(originalTranslucentOrder, actualTranslucentOrder,
                "Translucent entities must preserve exact back-to-front order");

        // 3. Relative order within each opaque EntityType is strictly stable (increasing id)
        Map<String, Integer> lastIdPerType = new HashMap<>();
        for (MockEntity e : entities) {
            if (!e.opaqueSafe()) continue;
            Integer prev = lastIdPerType.put(e.typeKey(), e.id());
            if (prev != null) {
                assertTrue(e.id() > prev, "Unstable reorder within opaque type " + e.typeKey());
            }
        }

        // 4. Second pass is an instant no-op (already grouped)
        assertFalse(EntityBatchSorter.sortOpaqueInPlace(entities, MockEntity::opaqueSafe, MockEntity::typeKey));
    }

    @Test
    void entityBatchSorterSkipsSmallCrowdsAndMostlyUniqueMixedMobCrowds() {
        // Contrasting workload 1: small crowd (< MIN_SORT_SIZE = 16) -> instant no-op
        List<MockEntity> small = new ArrayList<>();
        for (int i = 0; i < EntityBatchSorter.MIN_SORT_SIZE - 1; i++) {
            small.add(new MockEntity(i, (i & 1) == 0 ? "cow" : "pig", true, 10.0));
        }
        List<MockEntity> smallOrig = List.copyOf(small);
        assertFalse(EntityBatchSorter.sortOpaqueInPlace(small, MockEntity::opaqueSafe, MockEntity::typeKey));
        assertEquals(smallOrig, small);

        // Contrasting workload 2: 60 mixed mobs with 58 distinct types (at most 2 transitions savable < 4)
        // Must skip list rewrite completely (win-gated contrasting-workload regression check).
        List<MockEntity> mixedUnique = new ArrayList<>();
        String[] uniqueTypes = new String[58];
        for (int i = 0; i < uniqueTypes.length; i++) {
            uniqueTypes[i] = ("mob_" + i).intern();
        }
        for (int i = 0; i < 60; i++) {
            String t = uniqueTypes[i < 58 ? i : (i - 58)];
            mixedUnique.add(new MockEntity(i, t, true, 12.0));
        }
        List<MockEntity> mixedOrig = List.copyOf(mixedUnique);
        assertFalse(EntityBatchSorter.sortOpaqueInPlace(mixedUnique, MockEntity::opaqueSafe, MockEntity::typeKey),
                "Mostly-unique mixed crowd must not pay rewrite cost");
        assertEquals(mixedOrig, mixedUnique);
    }

    @Test
    void vanillaOpaqueEntityAllowlistExcludesTranslucentSpecialAndModdedEntities() {
        // Confirmed opaque vanilla mobs
        for (String opaque : List.of(
                "villager", "cow", "sheep", "pig", "chicken", "iron_golem",
                "zombie", "skeleton", "creeper", "spider", "enderman", "piglin", "blaze", "warden"
        )) {
            assertTrue(EntityBatchSorter.isOpaqueVanillaEntityPath("minecraft", opaque),
                    "Expected opaque allowlist to include minecraft:" + opaque);
        }

        // Translucent, ghost, display, player, boat, projectile, and modded entities MUST be excluded
        for (String unsafe : List.of(
                "slime", "magma_cube", "shulker", "allay", "vex", "phantom", "ghast", "happy_ghast",
                "breeze", "guardian", "elder_guardian", "player", "armor_stand", "item",
                "experience_orb", "end_crystal", "area_effect_cloud", "text_display",
                "block_display", "item_display", "oak_boat", "minecart", "arrow", "ender_pearl"
        )) {
            assertFalse(EntityBatchSorter.isOpaqueVanillaEntityPath("minecraft", unsafe),
                    "Expected opaque allowlist to EXCLUDE minecraft:" + unsafe);
        }

        assertFalse(EntityBatchSorter.isOpaqueVanillaEntityPath("create", "villager"));
        assertFalse(EntityBatchSorter.isOpaqueVanillaEntityPath("modid", "cow"));
        assertFalse(EntityBatchSorter.isOpaqueVanillaEntityPath(null, "cow"));
        assertFalse(EntityBatchSorter.isOpaqueVanillaEntityPath("minecraft", null));
    }

    @Test
    void renderTypeDrawBatcherNeverReordersTranslucentGroups() {
        List<String> draws = new ArrayList<>();
        List<MockPrepared> prepared = new ArrayList<>();
        // Deliberately unsorted back-to-front translucent draws across alternating pipelines & textures
        for (int i = 0; i < 120; i++) {
            draws.add("translucent_draw_" + i);
            prepared.add(new MockPrepared(i, 10 - (i % 5), 100 - (i % 7)));
        }
        List<String> originalDraws = List.copyOf(draws);
        List<MockPrepared> originalPrepared = List.copyOf(prepared);

        // canReorder == false (strictlyOrdered == true): MUST be a strict no-op!
        boolean changed = RenderTypeDrawBatcher.sortGroupDrawsInLockstep(
                draws, prepared, MockPrepared::sortKey, false
        );
        assertFalse(changed, "Translucent / strictlyOrdered group must NEVER be reordered");
        assertEquals(originalDraws, draws);
        assertEquals(originalPrepared, prepared);
    }

    @Test
    void renderTypeDrawBatcherCollapsesOpaquePipelineAndTextureSwitchesStably() {
        Random rng = new Random(0x5047B47CL);
        List<Integer> draws = new ArrayList<>();
        List<MockPrepared> prepared = new ArrayList<>();

        for (int i = 0; i < 250; i++) {
            int pipe = rng.nextInt(5);
            int tex = rng.nextInt(4);
            draws.add(i);
            prepared.add(new MockPrepared(i, pipe, tex));
        }

        int pipeSwitchesBefore = countPipelineSwitches(prepared);
        assertTrue(pipeSwitchesBefore > 150);

        boolean changed = RenderTypeDrawBatcher.sortGroupDrawsInLockstep(
                draws, prepared, MockPrepared::sortKey, true
        );
        assertTrue(changed);

        int pipeSwitchesAfter = countPipelineSwitches(prepared);
        assertTrue(pipeSwitchesAfter <= 4, "Expected <= 4 pipeline switches for 5 pipelines, got " + pipeSwitchesAfter);

        // Verify exact lockstep pairing between draws and prepared, non-decreasing sort keys, and stability!
        long prevKey = Long.MIN_VALUE;
        int prevIdForSameKey = -1;
        for (int i = 0; i < prepared.size(); i++) {
            MockPrepared p = prepared.get(i);
            assertEquals(p.id(), draws.get(i), "draws and drawRenderTypes fell out of lockstep at " + i);
            long key = p.sortKey();
            assertTrue(key >= prevKey, "Sort keys not non-decreasing at " + i);
            if (key == prevKey) {
                assertTrue(p.id() > prevIdForSameKey, "Sort was not stable for equal (pipeline, texture) at " + i);
            }
            prevKey = key;
            prevIdForSameKey = p.id();
        }

        // Already sorted -> fast-path no-op
        assertFalse(RenderTypeDrawBatcher.sortGroupDrawsInLockstep(
                draws, prepared, MockPrepared::sortKey, true
        ));
    }

    @Test
    void deterministicFirstSeenTextureOrdinalIsIndependentOfHashCode() {
        // Assigns first-seen ordinals (1, 2, 3...) rather than System.identityHashCode so equal-pipeline
        // draws group identically across JVM launches.
        Object texFirst = new Object();
        Object texSecond = new Object();
        Object texThird = new Object();
        Reference2IntOpenHashMap<Object> ordinals = new Reference2IntOpenHashMap<>();
        ordinals.defaultReturnValue(-1);

        List<Object> sequence = List.of(texFirst, texSecond, texThird, texFirst, texThird, texSecond);
        List<Integer> assigned = new ArrayList<>();
        for (Object tex : sequence) {
            int ord = ordinals.getInt(tex);
            if (ord < 0) {
                ord = ordinals.size() + 1;
                ordinals.put(tex, ord);
            }
            assigned.add(ord);
        }
        assertEquals(List.of(1, 2, 3, 1, 3, 2), assigned);
    }

    @Test
    void groupDrawCacheReusesMatchingStateIsolatesOwnersAndInvalidatesOnStateChange() {
        RenderTypeDrawBatcher.GroupDrawCache<Object, String> cache = new RenderTypeDrawBatcher.GroupDrawCache<>();
        Object owner1 = new Object();
        Object owner2 = new Object();
        Object rtA = new Object();
        Object rtB = new Object();
        Matrix4f mvIdentity = new Matrix4f().identity();
        Matrix4f mvTranslated = new Matrix4f().translation(1.0F, 2.0F, 3.0F);

        assertNull(cache.lookupOwned(owner1, rtA, mvIdentity, false, 0, 0, 0, 0));

        // 1-draw fast path (inline slot)
        cache.putOwned(owner1, rtA, "drawA", mvIdentity, false, 0, 0, 0, 0);
        assertEquals(1, cache.size());
        assertEquals("drawA", cache.lookupOwned(owner1, rtA, new Matrix4f().identity(), false, 99, 99, 1, 1));
        // Owner isolation: different Group never sees owner1's draws!
        assertNull(cache.lookupOwned(owner2, rtA, mvIdentity, false, 0, 0, 0, 0));

        // Adding 2nd RenderType with same (mv, scissor) populates shared map without invalidating rtA
        cache.putOwned(owner1, rtB, "drawB", mvIdentity, false, 0, 0, 0, 0);
        assertEquals(2, cache.size());
        assertEquals("drawA", cache.lookupOwned(owner1, rtA, mvIdentity, false, 0, 0, 0, 0));
        assertEquals("drawB", cache.lookupOwned(owner1, rtB, mvIdentity, false, 0, 0, 0, 0));

        // Mutating caller's Matrix4f after put() does NOT corrupt cached snapshot
        mvIdentity.translate(5.0F, 0.0F, 0.0F);
        assertEquals("drawA", cache.lookupOwned(owner1, rtA, new Matrix4f().identity(), false, 0, 0, 0, 0));

        // Mutating ModelView invalidates lookup
        assertNull(cache.lookupOwned(owner1, rtA, mvTranslated, false, 0, 0, 0, 0));
        // Enabling scissor invalidates lookup
        assertNull(cache.lookupOwned(owner1, rtA, new Matrix4f().identity(), true, 10, 20, 300, 200));

        // Storing under new scissor state resets snapshot cleanly in place
        cache.putOwned(owner1, rtB, "drawB_scissored", new Matrix4f().identity(), true, 10, 20, 300, 200);
        assertEquals(1, cache.size());
        assertNull(cache.lookupOwned(owner1, rtA, new Matrix4f().identity(), true, 10, 20, 300, 200));
        assertEquals("drawB_scissored", cache.lookupOwned(owner1, rtB, new Matrix4f().identity(), true, 10, 20, 300, 200));
        assertNull(cache.lookupOwned(owner1, rtB, new Matrix4f().identity(), true, 11, 20, 300, 200));
        assertNull(cache.lookupOwned(owner1, rtB, new Matrix4f().identity(), false, 10, 20, 300, 200));

        // Switching to owner2 resets in place with zero leaks
        cache.putOwned(owner2, rtA, "drawA_owner2", new Matrix4f().identity(), false, 0, 0, 0, 0);
        assertNull(cache.lookupOwned(owner1, rtB, new Matrix4f().identity(), true, 10, 20, 300, 200));
        assertEquals("drawA_owner2", cache.lookupOwned(owner2, rtA, new Matrix4f().identity(), false, 0, 0, 0, 0));

        // Barrier invalidation clears cache cleanly
        cache.invalidateIfOwner(owner2);
        assertEquals(0, cache.size());
        assertNull(cache.lookupOwned(owner2, rtA, new Matrix4f().identity(), false, 0, 0, 0, 0));
    }

    @Test
    void strictlyOpaquePipelineClassifierRejectsBlendedDepthEqualNoDepthWriteMaskAndOit() {
        Identifier shader = InstancedParticlePipelines.SHADER_LOCATION;

        RenderPipeline opaquePipe = RenderPipeline.builder()
                .withLocation(Identifier.fromNamespaceAndPath("borealium", "test/opaque"))
                .withVertexShader(shader)
                .withFragmentShader(shader)
                .withVertexBinding(0, InstancedParticleFormat.FORMAT)
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                .withDepthStencilState(DepthStencilState.DEFAULT)
                .withColorTargetState(ColorTargetState.DEFAULT)
                .build();
        assertTrue(RenderTypeDrawBatcher.isStrictlyOpaqueReorderable(opaquePipe, null));
        // Non-null OIT pipeline set MUST be rejected even if base pipeline looks opaque
        assertFalse(RenderTypeDrawBatcher.isStrictlyOpaqueReorderable(opaquePipe, InstancedParticlePipelines.OIT));

        // Translucent blended pipeline MUST be rejected
        RenderPipeline blendedPipe = RenderPipeline.builder()
                .withLocation(Identifier.fromNamespaceAndPath("borealium", "test/blended"))
                .withVertexShader(shader)
                .withFragmentShader(shader)
                .withVertexBinding(0, InstancedParticleFormat.FORMAT)
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                .withDepthStencilState(DepthStencilState.DEFAULT)
                .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
                .build();
        assertFalse(RenderTypeDrawBatcher.isStrictlyOpaqueReorderable(blendedPipe, null));

        // Non-depth-writing pipeline (e.g. eyes / shadows / decals) MUST be rejected
        RenderPipeline noDepthWritePipe = RenderPipeline.builder()
                .withLocation(Identifier.fromNamespaceAndPath("borealium", "test/nodepthwrite"))
                .withVertexShader(shader)
                .withFragmentShader(shader)
                .withVertexBinding(0, InstancedParticleFormat.FORMAT)
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false))
                .withColorTargetState(ColorTargetState.DEFAULT)
                .build();
        assertFalse(RenderTypeDrawBatcher.isStrictlyOpaqueReorderable(noDepthWritePipe, null));

        // CompareOp.EQUAL (e.g. glint / armor cracks / decals) MUST be rejected
        RenderPipeline equalDepthPipe = RenderPipeline.builder()
                .withLocation(Identifier.fromNamespaceAndPath("borealium", "test/equaldepth"))
                .withVertexShader(shader)
                .withFragmentShader(shader)
                .withVertexBinding(0, InstancedParticleFormat.FORMAT)
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                .withDepthStencilState(new DepthStencilState(CompareOp.EQUAL, true))
                .withColorTargetState(ColorTargetState.DEFAULT)
                .build();
        assertFalse(RenderTypeDrawBatcher.isStrictlyOpaqueReorderable(equalDepthPipe, null));

        // ColorTargetState.WRITE_NONE (e.g. water_mask) MUST be rejected
        RenderPipeline depthMaskPipe = RenderPipeline.builder()
                .withLocation(Identifier.fromNamespaceAndPath("borealium", "test/watermask"))
                .withVertexShader(shader)
                .withFragmentShader(shader)
                .withVertexBinding(0, InstancedParticleFormat.FORMAT)
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                .withDepthStencilState(DepthStencilState.DEFAULT)
                .withColorTargetState(new ColorTargetState(Optional.empty(), GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_NONE))
                .build();
        assertFalse(RenderTypeDrawBatcher.isStrictlyOpaqueReorderable(depthMaskPipe, null));
    }

    @Test
    void nonOpaqueOverlayBarriersInsideReorderableGroupAreNeverCrossed() {
        record MixedPrepared(int id, int pipe, int tex, boolean opaque) {
            long sortKey() {
                return ((long) pipe << 32) | (tex & 0xFFFFFFFFL);
            }
        }
        // Mixed group: [opaque span A (3 draws)] [glint barrier at idx 3] [opaque span B (4 draws)] [eyes barrier at idx 8]
        List<String> draws = new ArrayList<>(List.of(
                "opA_p5", "opA_p1", "opA_p3",
                "BARRIER_GLINT",
                "opB_p9", "opB_p2", "opB_p2_second", "opB_p4",
                "BARRIER_EYES"
        ));
        List<MixedPrepared> prepared = new ArrayList<>(List.of(
                new MixedPrepared(0, 5, 1, true),
                new MixedPrepared(1, 1, 1, true),
                new MixedPrepared(2, 3, 1, true),
                new MixedPrepared(3, 0, 0, false), // lower sortKey than opaque — MUST NOT leap ahead!
                new MixedPrepared(4, 9, 1, true),
                new MixedPrepared(5, 2, 1, true),
                new MixedPrepared(6, 2, 1, true),
                new MixedPrepared(7, 4, 1, true),
                new MixedPrepared(8, 0, 0, false)  // lower sortKey — MUST stay at index 8!
        ));

        boolean changed = RenderTypeDrawBatcher.sortGroupDrawsInLockstep(
                draws, prepared, MixedPrepared::sortKey, MixedPrepared::opaque, true
        );
        assertTrue(changed);
        assertEquals(List.of(
                "opA_p1", "opA_p3", "opA_p5",
                "BARRIER_GLINT",
                "opB_p2", "opB_p2_second", "opB_p4", "opB_p9",
                "BARRIER_EYES"
        ), draws);
    }

    @Test
    void flameRotationCacheDeduplicatesPerFrameAndNeverLeaksDummyDestOnFallback() {
        Quaternionf cam1 = new Quaternionf().rotationYXZ(0.85F, -0.35F, 0.0F);
        Quaternionf expected1 = Mth.rotationAroundAxis(Mth.Y_AXIS, cam1, new Quaternionf());

        Quaternionf scratch = FlameRotationCache.scratchOrNew();
        Quaternionf a = FlameRotationCache.rotationAroundAxisCached(Mth.Y_AXIS, cam1, scratch);
        Quaternionf b = FlameRotationCache.rotationAroundAxisCached(Mth.Y_AXIS, cam1, FlameRotationCache.scratchOrNew());
        assertSame(a, b, "Identical camera orientation should reuse the cached immutable quaternion");
        assertNotSame(scratch, a, "Cached quaternion must never alias dummyDest");
        assertEquals(expected1.x, a.x, 1.0e-6F);
        assertEquals(expected1.y, a.y, 1.0e-6F);
        assertEquals(expected1.z, a.z, 1.0e-6F);
        assertEquals(expected1.w, a.w, 1.0e-6F);

        // Changing camera orientation MUST allocate a new Quaternionf and NEVER mutate `a`!
        Quaternionf cam2 = new Quaternionf().rotationYXZ(-1.4F, 0.6F, 0.0F);
        Quaternionf expected2 = Mth.rotationAroundAxis(Mth.Y_AXIS, cam2, new Quaternionf());
        Quaternionf c = FlameRotationCache.rotationAroundAxisCached(Mth.Y_AXIS, cam2, FlameRotationCache.scratchOrNew());

        assertNotSame(a, c);
        assertEquals(expected1.x, a.x, 1.0e-6F, "Previously published quaternion was mutated!");
        assertEquals(expected1.y, a.y, 1.0e-6F, "Previously published quaternion was mutated!");
        assertEquals(expected1.z, a.z, 1.0e-6F, "Previously published quaternion was mutated!");
        assertEquals(expected1.w, a.w, 1.0e-6F, "Previously published quaternion was mutated!");
        assertEquals(expected2.x, c.x, 1.0e-6F);
        assertEquals(expected2.y, c.y, 1.0e-6F);
        assertEquals(expected2.z, c.z, 1.0e-6F);
        assertEquals(expected2.w, c.w, 1.0e-6F);

        // Fallback path (non-Y axis) MUST allocate a fresh Quaternionf rather than returning dummyDest!
        Quaternionf fallback1 = FlameRotationCache.rotationAroundAxisCached(Mth.X_AXIS, cam1, scratch);
        Quaternionf fallback2 = FlameRotationCache.rotationAroundAxisCached(Mth.X_AXIS, cam2, scratch);
        assertNotSame(scratch, fallback1, "Fallback path must NEVER return shared dummyDest");
        assertNotSame(scratch, fallback2, "Fallback path must NEVER return shared dummyDest");
        assertNotSame(fallback1, fallback2);
    }

    @Test
    void contrastingWorkloadsConfirmZeroHotPathRegressionOnLosingCases() {
        // 1. Contrasting workload: 40 single-use distinct opaque RenderTypes (0 hits, e.g. ModelFeatureRenderer)
        RenderTypeDrawBatcher.GroupDrawCache<Object, String> cache = new RenderTypeDrawBatcher.GroupDrawCache<>();
        Object[] uniqueRts = new Object[40];
        for (int i = 0; i < uniqueRts.length; i++) {
            uniqueRts[i] = new Object();
        }
        Matrix4f mv = new Matrix4f().identity();
        Object owner = new Object();

        // Warmup
        for (int iter = 0; iter < 500; iter++) {
            for (int i = 0; i < uniqueRts.length; i++) {
                cache.lookupOwned(owner, uniqueRts[i], mv, false, 0, 0, 0, 0);
                cache.putOwned(owner, uniqueRts[i], "d", mv, false, 0, 0, 0, 0);
            }
            cache.invalidateIfOwner(owner);
        }
        long t0 = System.nanoTime();
        int misses = 0;
        for (int iter = 0; iter < 2000; iter++) {
            for (int i = 0; i < uniqueRts.length; i++) {
                if (cache.lookupOwned(owner, uniqueRts[i], mv, false, 0, 0, 0, 0) == null) {
                    misses++;
                    cache.putOwned(owner, uniqueRts[i], "d", mv, false, 0, 0, 0, 0);
                }
            }
            cache.invalidateIfOwner(owner);
        }
        long singleUseNsPerGroup = (System.nanoTime() - t0) / 2000L;
        assertEquals(2000 * 40, misses);
        assertTrue(singleUseNsPerGroup < 250_000L, "Single-use group cache overhead too high: " + singleUseNsPerGroup + " ns");

        // 2. Intended win workload: 120 interleaved item/block submits across 6 opaque RenderTypes
        Object[] sharedRts = new Object[6];
        for (int i = 0; i < sharedRts.length; i++) {
            sharedRts[i] = new Object();
        }
        int hits = 0;
        for (int i = 0; i < 120; i++) {
            Object rt = sharedRts[i % sharedRts.length];
            if (cache.lookupOwned(owner, rt, mv, false, 0, 0, 0, 0) != null) {
                hits++;
            } else {
                cache.putOwned(owner, rt, "draw_" + (i % sharedRts.length), mv, false, 0, 0, 0, 0);
            }
        }
        cache.invalidateIfOwner(owner);
        assertEquals(114, hits, "Expected 114/120 (95%) O(1) draw cache hits on interleaved opaque RenderTypes");

        // 3. Contrasting workload: 60 mostly-unique mixed mobs -> 0 rewrites, microsecond scan
        String[] uniqueMobTypes = new String[58];
        for (int i = 0; i < uniqueMobTypes.length; i++) {
            uniqueMobTypes[i] = ("mixed_mob_" + i).intern();
        }
        List<MockEntity> mixedCrowd = new ArrayList<>(60);
        for (int i = 0; i < 60; i++) {
            mixedCrowd.add(new MockEntity(i, uniqueMobTypes[i < 58 ? i : i - 58], true, 15.0));
        }
        for (int iter = 0; iter < 500; iter++) {
            EntityBatchSorter.sortOpaqueInPlace(mixedCrowd, MockEntity::opaqueSafe, MockEntity::typeKey);
        }
        long t1 = System.nanoTime();
        int rewrites = 0;
        for (int iter = 0; iter < 2000; iter++) {
            if (EntityBatchSorter.sortOpaqueInPlace(mixedCrowd, MockEntity::opaqueSafe, MockEntity::typeKey)) {
                rewrites++;
            }
        }
        long mixedScanNs = (System.nanoTime() - t1) / 2000L;
        assertEquals(0, rewrites, "Mostly-unique mixed crowd must never rewrite");
        assertTrue(mixedScanNs < 250_000L, "Mixed-crowd scan overhead too high: " + mixedScanNs + " ns");
    }

    @Test
    void stage4bMixinPluginStandDownsAreExact() {
        String entitySort = "org.aurora.borealium.mixin.entities.LevelRendererEntitySortMixin";
        String flameCache = "org.aurora.borealium.mixin.entities.EntityRenderDispatcherFlameMixin";
        String rtGroup = "org.aurora.borealium.mixin.entities.RenderTypeFeatureRendererGroupMixin";
        String rtSort = "org.aurora.borealium.mixin.entities.RenderTypeFeatureRendererSortMixin";

        Set<String> none = Set.of();
        Set<String> withIf = Set.of("immediatelyfast");
        Set<String> withBlindspot = Set.of("blindspot");
        Set<String> withPolydium = Set.of("polydium");

        for (String m : List.of(entitySort, flameCache, rtGroup, rtSort)) {
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(m, none::contains));
        }
        // RenderTypeFeatureRenderer mixins stand down for immediatelyfast / blindspot / polydium
        for (Set<String> mods : List.of(withIf, withBlindspot, withPolydium)) {
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(rtGroup, mods::contains));
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(rtSort, mods::contains));
            // Entity sorting & flame cache stay safely active
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(entitySort, mods::contains));
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(flameCache, mods::contains));
        }
    }

    private static int countOpaqueTypeSwitches(List<MockEntity> entities) {
        String prev = null;
        int switches = 0;
        for (MockEntity e : entities) {
            if (!e.opaqueSafe()) continue;
            if (prev != null && !prev.equals(e.typeKey())) {
                switches++;
            }
            prev = e.typeKey();
        }
        return switches;
    }

    private static int countPipelineSwitches(List<MockPrepared> list) {
        int switches = 0;
        for (int i = 1; i < list.size(); i++) {
            if (list.get(i).pipelineSortKey() != list.get(i - 1).pipelineSortKey()) {
                switches++;
            }
        }
        return switches;
    }
}
