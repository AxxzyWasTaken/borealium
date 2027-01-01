package org.aurora.borealium;

import com.mojang.blaze3d.systems.RenderSystem;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.fabricmc.api.ClientModInitializer;
import org.aurora.borealium.api.BorealiumNative;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.bench.BenchInvalidationHooks;
import org.aurora.borealium.bench.BorealiumBenchmark;
import org.aurora.borealium.compat.JvmFlagAdvisor;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.config.BorealiumConfig;
import org.aurora.borealium.config.BorealiumTrack9Bootstrap;
import org.aurora.borealium.cull.BorealiumCullHooks;
import org.aurora.borealium.hiz2.SoftwareHiZController;
import org.aurora.borealium.hudtext.OffscreenHudCompositor;
import org.aurora.borealium.hudtext.PreparedTextEpoch;
import org.aurora.borealium.hw.BorealiumTrack1Bootstrap;
import org.aurora.borealium.mesh.SectionBounds;
import org.aurora.borealium.mesh.SectionBoundsRegistry;
import org.aurora.borealium.particles.InstancedParticlePipelines;
import org.aurora.borealium.sched2.TerrainCacheInvalidator;
import org.aurora.borealium.telemetry.BorealiumTelemetryGate;
import org.aurora.borealium.vk.VulkanHiZController;
import org.aurora.borealium.vk2.VulkanCommandEncoderVk2Access;
import org.aurora.borealium.vk2.VulkanEncoderResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

public final class BorealiumMod implements ClientModInitializer {
    public static final String MOD_ID = "borealium";
    public static final Logger LOGGER = LoggerFactory.getLogger("Borealium");

    @Override
    public void onInitializeClient() {
        boolean nativeOk = BorealiumNative.ensureLoaded();
        LOGGER.info("Borealium initializing (native ARM64/x64 lib loaded: {})", nativeOk);

        // 0. Mirror BorealiumTelemetryGate transitions into BorealiumServices.featureBits
        BorealiumTelemetryGate.setStateChangeListener(BorealiumServices::refreshFeatureBits);

        // 1. Config, Modpack compat matrix, and F8 live toggle keybind (Track 9)
        BorealiumTrack9Bootstrap.init();

        // 1b. Register optional GPU-instanced particle pipelines for async ShaderManager precompilation
        ModCompatMatrix compat = ModCompatMatrix.getInstance();
        if (!compat.asyncParticlesDetected()
                && (!compat.polydiumDetected() || compat.isPolydiumParticleTakeoverActive())
                && !compat.sgVulkaniteDetected()
                && !compat.overflowParticlesDetected()) {
            InstancedParticlePipelines.registerOptionalPipelines();
        }

        // 2. Hardware topology detection & P-core render thread pinning (Track 1)
        BorealiumTrack1Bootstrap.init();

        // 3. Hardware-agnostic Java 21+/25 JVM flag startup advisory
        JvmFlagAdvisor.logStartupAdvice(LOGGER);

        // 4. Bridge Track 3 tight per-section AABBs into Track 5 NEON frustum culler
        BorealiumCullHooks.setTightBoundsProvider((sx, sy, sz, outLocalBounds6) -> {
            SectionBounds b = SectionBoundsRegistry.INSTANCE.get(sx, sy, sz);
            if (b == null) {
                return false;
            }
            outLocalBounds6[0] = b.minX();
            outLocalBounds6[1] = b.minY();
            outLocalBounds6[2] = b.minZ();
            outLocalBounds6[3] = b.maxX();
            outLocalBounds6[4] = b.maxY();
            outLocalBounds6[5] = b.maxZ();
            return true;
        });

        // 5. Bridge Track 6 Vulkan Hi-Z compute occlusion culler into Track 5 visibility oracle
        BorealiumCullHooks.setVisibilityOracle(new org.aurora.borealium.cull.SectionVisibilityOracle() {
            @Override
            public boolean isSectionVisible(int sx, int sy, int sz) {
                if (!VulkanHiZController.isActive()) {
                    return true;
                }
                VulkanHiZController.registerSection(sx, sy, sz);
                return VulkanHiZController.isSectionVisibleNoCount(sx, sy, sz);
            }

            @Override
            public boolean fillVisibilityBitset(
                    int count,
                    int[] sectionX,
                    int[] sectionY,
                    int[] sectionZ,
                    java.nio.ByteBuffer outBitset
            ) {
                if (count <= 0 || !VulkanHiZController.isActive()) {
                    return false;
                }
                int wordCount = (count + 63) >>> 6;
                for (int w = 0; w < wordCount; w++) {
                    long bits = 0L;
                    int base = w << 6;
                    int end = Math.min(base + 64, count);
                    for (int i = base; i < end; i++) {
                        int sx = sectionX[i];
                        int sy = sectionY[i];
                        int sz = sectionZ[i];
                        VulkanHiZController.registerSection(sx, sy, sz);
                        if (VulkanHiZController.isSectionVisibleNoCount(sx, sy, sz)) {
                            bits |= (1L << (i - base));
                        }
                    }
                    outBitset.putLong(w << 3, bits);
                }
                return true;
            }
        });

        // 6. Wire paired A/B/B/A benchmark invalidation and auto-disable hooks
        BorealiumBenchmark.INSTANCE.setInvalidationHooks(BenchInvalidationHooks.composite(
                BenchInvalidationHooks.DEFAULT,
                new BenchInvalidationHooks() {
                    @Override
                    public void resetTerrainAndBatchCaches(int prevBits, int nextBits) {
                        // RenderBatchEpoch.bumpAll() (run by DEFAULT) invalidates:
                        //   - RenderSectionManagerMixin (t5) lastProcessedLists via cullEpoch
                        //   - DefaultChunkRendererFastPrepMixin snapshotReady via batchEpoch
                        //   - DefaultChunkRendererOptMixin PreparedPassDraws via batchEpoch
                        //   - RenderSectionManagerMixin (t8) TranslucentSortGovernor & sprite cache
                        try {
                            SodiumWorldRenderer renderer = SodiumWorldRenderer.instanceNullable();
                            if (renderer instanceof TerrainCacheInvalidator invalidator) {
                                invalidator.borealium$clearAllCachedBatches();
                            }
                        } catch (Throwable ignored) {
                            // Headless or Sodium-absent environment.
                        }
                        SoftwareHiZController.resetForTrackTransition();
                        PreparedTextEpoch.invalidateAll("benchmarkTransition");
                        OffscreenHudCompositor.getInstance().invalidate("benchmarkTransition");
                    }

                    @Override
                    public void resetVulkanFastPathState(int prevBits, int nextBits) {
                        try {
                            var device = RenderSystem.getDevice();
                            if (device != null) {
                                VulkanCommandEncoderVk2Access access =
                                        VulkanEncoderResolver.unwrap(device.createCommandEncoder());
                                if (access != null) {
                                    access.vk2$resetFastPathTrackers();
                                }
                            }
                        } catch (Throwable ignored) {
                            // Headless, Polydium, or non-Vulkan environment.
                        }
                    }
                }
        ));

        BorealiumBenchmark.INSTANCE.setAutoDisableHandler(lossTracks ->
                disableLossTracksAndSave(BorealiumConfig.getInstance(), lossTracks));

        // 7. Run any additional registered init hooks
        BorealiumServices.runInitHooks();
    }

    /**
     * Persistently disables statistically verified {@code LOSS} tracks in {@code config},
     * refreshes {@link BorealiumServices#featureBits}, and saves {@code borealium.json}.
     */
    public static List<BorealiumBenchmark.Track> disableLossTracksAndSave(
            BorealiumConfig config,
            List<BorealiumBenchmark.Track> lossTracks
    ) {
        if (config == null || lossTracks == null || lossTracks.isEmpty()) {
            return List.of();
        }
        List<BorealiumBenchmark.Track> disabled = new ArrayList<>(lossTracks.size());
        for (BorealiumBenchmark.Track track : lossTracks) {
            if (track == null) {
                continue;
            }
            switch (track) {
                case T1 -> config.setPCoreThreadPinning(false);
                case T2 -> {
                    config.setTbdrShaderOpt(false);
                    config.setFastNearestSampling(false);
                    config.setEarlyFragmentTests(false);
                }
                case T3 -> {
                    config.setNeonQuadOptimizer(false);
                    config.setGreedyQuadMerging(false);
                    config.setInnerLeafSolidDemotion(false);
                }
                case T4 -> config.setUmaZeroCopyStaging(false);
                case T5 -> {
                    config.setFrontToBackSorting(false);
                    config.setTightAabbCulling(false);
                    config.setCircularRenderDistance(false);
                }
                case T6 -> config.setVulkanHiZCulling(false);
                case T7 -> config.setIndirectBatchConsolidation(false);
                case T8 -> {
                    config.setEntityParticleOpt(false);
                    config.setAggressiveParticleLod(false);
                }
                case P2VK -> config.setPhase2VulkanOpt(false);
                case P2UMA -> config.setPhase2UmaOpt(false);
                case P2SCHED -> config.setPhase2SchedOpt(false);
                case P2HIZ -> config.setPhase2SoftwareHiZ(false);
                case P2SHADER -> config.setPhase2ShaderOpt(false);
            }
            disabled.add(track);
        }
        if (!disabled.isEmpty()) {
            BorealiumServices.refreshFeatureBits();
            config.save();
        }
        return List.copyOf(disabled);
    }
}
