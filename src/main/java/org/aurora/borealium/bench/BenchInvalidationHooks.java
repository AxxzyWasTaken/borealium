package org.aurora.borealium.bench;

import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.blaze3d.systems.RenderSystem;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.mixin.t2.RenderSystemAccessor;
import org.aurora.borealium.particles.InstancedParticlePipelines;
import org.aurora.borealium.sched2.RenderBatchEpoch;
import org.aurora.borealium.shader.BorealiumShaderOptimizer;

/**
 * Selective pre-leg cache and pipeline invalidation hooks for paired A/B/B/A benchmarking.
 *
 * <p>Prevents two critical benchmark measurement bugs:
 * <ol>
 *   <li>Steady-camera stale caches preventing {@code T5}, {@code T7}, {@code T8}, {@code P2SCHED},
 *       or {@code P2HIZ} from actually executing on a leg transition (or leaking mutated render
 *       lists into baseline {@code B} legs).</li>
 *   <li>Spurious shader pipeline invalidations during non-shader track transitions ({@code T4},
 *       {@code T5}, {@code T6}, {@code T7}, {@code T8}, {@code P2SCHED}, {@code P2HIZ},
 *       {@code P2VK}, {@code P2UMA}).</li>
 * </ol>
 *
 * <p>Integration wiring: call {@link BorealiumBenchmark#setInvalidationHooks(BenchInvalidationHooks)}
 * with a composite hook layering mixin-level resets ({@code RenderSectionManagerMixin}
 * {@code lastProcessedLists = null}, {@code DefaultChunkRendererFastPrepMixin}
 * {@code snapshotReady = false}, {@code RenderRegion.clearAllCachedBatches()},
 * {@code TranslucentSortGovernor} / T8 sprite cache clear, {@code SoftwareHiZController} FSM reset,
 * and {@code DeferredClearTracker}/{@code ScopedBarrierTracker} reset) on top of
 * {@link #DEFAULT}.</p>
 */
public interface BenchInvalidationHooks {
    /**
     * Feature bits whose transition requires shader pipeline invalidation ({@code T2} / {@code P2SHADER}).
     */
    int SHADER_FEATURE_MASK = BorealiumServices.BIT_TBDR_SHADER_OPT
            | BorealiumServices.BIT_FAST_NEAREST
            | BorealiumServices.BIT_FP16_SHADER_MATH
            | BorealiumServices.BIT_EARLY_FRAGMENT_TESTS
            | BorealiumServices.BIT_P2_SHADER
            | BorealiumServices.BIT_TERRAIN_SPIRV_OPT;

    /**
     * Feature bits whose transition requires rebuilding baked chunk meshes ({@code SodiumWorldRenderer.reload()}).
     */
    int MESH_REBUILD_MASK = BorealiumServices.BIT_INNER_LEAF_SOLID;

    /**
     * Feature bits whose transition requires invalidating render lists, cached draw batches,
     * steady-camera snapshots, sprite caches, Hi-Z state, or baked chunk meshes.
     */
    int TERRAIN_STATE_MASK = BorealiumServices.BIT_FRONT_TO_BACK
            | BorealiumServices.BIT_TIGHT_AABB_CULL
            | BorealiumServices.BIT_CIRCULAR_RD_CULL
            | BorealiumServices.BIT_VULKAN_HIZ
            | BorealiumServices.BIT_INDIRECT_BATCH
            | BorealiumServices.BIT_ENTITY_PARTICLE_OPT
            | BorealiumServices.BIT_P2_HIZ
            | BorealiumServices.BIT_P2_SCHED
            | MESH_REBUILD_MASK;

    /**
     * Feature bits whose transition requires flushing Phase 2A Vulkan fast-path trackers.
     */
    int VULKAN_STATE_MASK = BorealiumServices.BIT_P2_VULKAN;

    /** No-op hooks useful for pure unit tests. */
    BenchInvalidationHooks NOOP = new BenchInvalidationHooks() {};

    /**
     * Default safe implementation that bumps {@link RenderBatchEpoch}, schedules a Sodium terrain
     * update when a renderer is live, and invalidates shader pipelines ONLY when
     * {@link #SHADER_FEATURE_MASK} bits flip.
     */
    BenchInvalidationHooks DEFAULT = new BenchInvalidationHooks() {
        @Override
        public void resetTerrainAndBatchCaches(int prevBits, int nextBits) {
            RenderBatchEpoch.bumpAll();
            try {
                if (ModCompatMatrix.hasIris()) {
                    ModCompatMatrix.refreshIrisState();
                }
                SodiumWorldRenderer renderer = SodiumWorldRenderer.instanceNullable();
                if (renderer != null) {
                    if (meshRebuildBitsChanged(prevBits, nextBits)) {
                        renderer.reload();
                    } else {
                        renderer.scheduleTerrainUpdate();
                    }
                }
            } catch (Throwable ignored) {
                // Headless / unit-test environments without a live Sodium renderer.
            }
        }

        @Override
        public void invalidateShaderPipelines(int prevBits, int nextBits) {
            BorealiumShaderOptimizer.invalidatePipelines();
            flushRenderSystemPipelineCaches();
        }
    };

    /**
     * Flushes Mojang's live {@link RenderSystem} {@link PipelineCache} instances (without closing
     * their underlying {@code ShaderSource}) so subsequent draws recompile core/OIT/non-terrain
     * pipelines with the updated shader-track feature bits.
     *
     * @return number of distinct {@link PipelineCache} instances cleared
     */
    static int flushRenderSystemPipelineCaches() {
        try {
            if (!RenderSystem.isOnRenderThread()) {
                return 0;
            }
            PipelineCache current = RenderSystemAccessor.borealium$getCurrentPipelineCache();
            PipelineCache fallback = RenderSystemAccessor.borealium$getFallbackPipelineCache();
            return flushPipelineCaches(current, fallback);
        } catch (Throwable ignored) {
            // Headless / unit-test environments without a live RenderSystem or Mixin runtime.
            return 0;
        }
    }

    /**
     * Clears up to two {@link PipelineCache} instances (deduplicating when {@code current == fallback})
     * without closing their {@code ShaderSource}.
     *
     * @return number of distinct caches cleared
     */
    static int flushPipelineCaches(PipelineCache current, PipelineCache fallback) {
        int cleared = 0;
        if (flushPipelineCache(current)) {
            cleared++;
        }
        if (fallback != null && fallback != current && flushPipelineCache(fallback)) {
            cleared++;
        }
        if (cleared > 0) {
            InstancedParticlePipelines.resetCompileStatus();
        }
        return cleared;
    }

    private static boolean flushPipelineCache(PipelineCache cache) {
        if (cache == null) {
            return false;
        }
        try {
            cache.clear();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Dispatches only the invalidations needed for the bit delta {@code prevBits ^ nextBits}.
     */
    default void onTrackTransition(int prevBits, int nextBits) {
        int changed = prevBits ^ nextBits;
        if (changed == 0) {
            return;
        }
        if ((changed & TERRAIN_STATE_MASK) != 0) {
            resetTerrainAndBatchCaches(prevBits, nextBits);
        }
        if ((changed & SHADER_FEATURE_MASK) != 0) {
            invalidateShaderPipelines(prevBits, nextBits);
        }
        if ((changed & VULKAN_STATE_MASK) != 0) {
            resetVulkanFastPathState(prevBits, nextBits);
        }
    }

    /**
     * Invoked when {@link #TERRAIN_STATE_MASK} flips between legs.
     */
    default void resetTerrainAndBatchCaches(int prevBits, int nextBits) {}

    /**
     * Invoked ONLY when {@link #SHADER_FEATURE_MASK} ({@code T2} / {@code P2SHADER}) flips.
     */
    default void invalidateShaderPipelines(int prevBits, int nextBits) {}

    /**
     * Invoked ONLY when {@link #VULKAN_STATE_MASK} ({@code P2VK}) flips.
     */
    default void resetVulkanFastPathState(int prevBits, int nextBits) {}

    /**
     * Returns {@code true} if any shader feature bit flipped between {@code prevBits} and {@code nextBits}.
     */
    static boolean shaderBitsChanged(int prevBits, int nextBits) {
        return ((prevBits ^ nextBits) & SHADER_FEATURE_MASK) != 0;
    }

    /**
     * Returns {@code true} if any baked-chunk-mesh feature bit flipped between {@code prevBits} and {@code nextBits}.
     */
    static boolean meshRebuildBitsChanged(int prevBits, int nextBits) {
        return ((prevBits ^ nextBits) & MESH_REBUILD_MASK) != 0;
    }

    /**
     * Returns {@code true} if any terrain/cull/batch/scheduling/Hi-Z bit flipped.
     */
    static boolean terrainStateBitsChanged(int prevBits, int nextBits) {
        return ((prevBits ^ nextBits) & TERRAIN_STATE_MASK) != 0;
    }

    /**
     * Chains two hook implementations in order (e.g. {@link #DEFAULT} followed by integration
     * mixin-level resets).
     */
    static BenchInvalidationHooks composite(BenchInvalidationHooks first, BenchInvalidationHooks second) {
        if (first == null) return (second != null) ? second : NOOP;
        if (second == null) return first;
        return new BenchInvalidationHooks() {
            @Override
            public void onTrackTransition(int prevBits, int nextBits) {
                first.onTrackTransition(prevBits, nextBits);
                second.onTrackTransition(prevBits, nextBits);
            }

            @Override
            public void resetTerrainAndBatchCaches(int prevBits, int nextBits) {
                first.resetTerrainAndBatchCaches(prevBits, nextBits);
                second.resetTerrainAndBatchCaches(prevBits, nextBits);
            }

            @Override
            public void invalidateShaderPipelines(int prevBits, int nextBits) {
                first.invalidateShaderPipelines(prevBits, nextBits);
                second.invalidateShaderPipelines(prevBits, nextBits);
            }

            @Override
            public void resetVulkanFastPathState(int prevBits, int nextBits) {
                first.resetVulkanFastPathState(prevBits, nextBits);
                second.resetVulkanFastPathState(prevBits, nextBits);
            }
        };
    }
}
