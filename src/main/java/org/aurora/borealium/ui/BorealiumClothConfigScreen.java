package org.aurora.borealium.ui;

import me.shedaniel.clothconfig2.api.ConfigBuilder;
import me.shedaniel.clothconfig2.api.ConfigCategory;
import me.shedaniel.clothconfig2.api.ConfigEntryBuilder;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.compat.JvmFlagAdvisor;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.config.BorealiumConfig;
import org.aurora.borealium.config.BorealiumPreset;
import org.aurora.borealium.shader.BorealiumShaderOptimizer;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Cloth Config 26.3.159 screen builder for Borealium.
 * Must only be referenced behind {@link ModCompatMatrix#hasClothConfig()} via {@link BorealiumConfigScreenFactory}.
 */
final class BorealiumClothConfigScreen {
    private BorealiumClothConfigScreen() {}

    static Screen create(Screen parent) {
        BorealiumConfig config = BorealiumConfig.getInstance();
        BorealiumPreset initialPreset = config.preset();
        boolean initialEffectiveInnerLeaf = config.innerLeafSolidDemotion();
        AtomicReference<BorealiumPreset> selectedPreset = new AtomicReference<>(initialPreset);

        ConfigBuilder builder = ConfigBuilder.create()
                .setParentScreen(parent)
                .setTitle(Component.translatable("borealium.config.title"))
                .setTransparentBackground(true)
                .setAlwaysShowTabs(true);

        builder.setSavingRunnable(() -> {
            BorealiumPreset chosen = selectedPreset.get();
            if (chosen != null && chosen != initialPreset) {
                config.applyPreset(chosen);
            } else {
                config.validateAndClamp();
            }
            if (ModCompatMatrix.hasIris()) {
                ModCompatMatrix.refreshIrisState();
            }
            config.save();
            BorealiumServices.refreshFeatureBits();
            BorealiumShaderOptimizer.invalidatePipelines();
            SodiumWorldRenderer renderer = SodiumWorldRenderer.instanceNullable();
            if (renderer != null) {
                if (config.innerLeafSolidDemotion() != initialEffectiveInnerLeaf
                        || (chosen != null && chosen != initialPreset)) {
                    renderer.reload();
                } else {
                    renderer.scheduleTerrainUpdate();
                }
            }
        });

        ConfigEntryBuilder entryBuilder = builder.entryBuilder();

        buildGeneralCategory(builder, entryBuilder, config, selectedPreset);
        buildShadersCategory(builder, entryBuilder, config);
        buildCullingCategory(builder, entryBuilder, config);
        buildMemoryThreadingCategory(builder, entryBuilder, config);
        buildTelemetryCategory(builder, entryBuilder, config);

        return builder.build();
    }

    private static void buildGeneralCategory(
            ConfigBuilder builder,
            ConfigEntryBuilder eb,
            BorealiumConfig config,
            AtomicReference<BorealiumPreset> selectedPreset) {
        ConfigCategory general = builder.getOrCreateCategory(Component.translatable("borealium.category.general"));

        general.addEntry(eb.startBooleanToggle(
                        Component.translatable("borealium.option.enabled"),
                        config.enabled())
                .setDefaultValue(true)
                .setTooltip(Component.translatable("borealium.option.enabled.tooltip"))
                .setSaveConsumer(config::setEnabled)
                .build());

        general.addEntry(eb.startEnumSelector(
                        Component.translatable("borealium.option.preset"),
                        BorealiumPreset.class,
                        config.preset())
                .setDefaultValue(BorealiumPreset.BALANCED)
                .setEnumNameProvider(e -> ((BorealiumPreset) e).toComponent())
                .setTooltip(
                        Component.translatable("borealium.option.preset.tooltip"),
                        Component.translatable("borealium.preset.balanced.desc"),
                        Component.translatable("borealium.preset.max_fps.desc"),
                        Component.translatable("borealium.preset.ultra_safe.desc"),
                        Component.translatable("borealium.preset.disabled.desc"))
                .setSaveConsumer(selectedPreset::set)
                .build());

        general.addEntry(eb.startTextDescription(
                        Component.literal(ModCompatMatrix.getInstance().formatSummaryLine()))
                .setColor(0xA0D8FF)
                .build());

        JvmFlagAdvisor.Report jvmReport = JvmFlagAdvisor.analyze();
        general.addEntry(eb.startTextDescription(
                        Component.literal(jvmReport.formatStatusLine()))
                .setColor(jvmReport.isOptimal() ? 0xA8F0B4 : 0xFFD166)
                .build());
    }

    private static void buildShadersCategory(
            ConfigBuilder builder,
            ConfigEntryBuilder eb,
            BorealiumConfig config) {
        ConfigCategory shaders = builder.getOrCreateCategory(Component.translatable("borealium.category.shaders"));

        if (ModCompatMatrix.isIrisShaderActive()) {
            shaders.addEntry(eb.startTextDescription(
                            Component.translatable("borealium.compat.iris_active_notice"))
                    .setColor(0xFFD166)
                    .build());
        }

        shaders.addEntry(eb.startBooleanToggle(
                        Component.translatable("borealium.option.tbdr_shader_opt"),
                        config.rawTbdrShaderOpt())
                .setDefaultValue(true)
                .setTooltip(Component.translatable("borealium.option.tbdr_shader_opt.tooltip"))
                .setSaveConsumer(config::setTbdrShaderOpt)
                .build());

        shaders.addEntry(eb.startBooleanToggle(
                        Component.translatable("borealium.option.early_fragment_tests"),
                        config.rawEarlyFragmentTests())
                .setDefaultValue(true)
                .setTooltip(Component.translatable("borealium.option.early_fragment_tests.tooltip"))
                .setSaveConsumer(config::setEarlyFragmentTests)
                .build());

        shaders.addEntry(eb.startBooleanToggle(
                        Component.translatable("borealium.option.fp16_shader_math"),
                        config.rawFp16ShaderMath())
                .setDefaultValue(true)
                .setTooltip(Component.translatable("borealium.option.fp16_shader_math.tooltip"))
                .setSaveConsumer(config::setFp16ShaderMath)
                .build());

        shaders.addEntry(eb.startBooleanToggle(
                        Component.translatable("borealium.option.fast_nearest_sampling"),
                        config.rawFastNearestSampling())
                .setDefaultValue(false)
                .setTooltip(Component.translatable("borealium.option.fast_nearest_sampling.tooltip"))
                .setSaveConsumer(config::setFastNearestSampling)
                .build());
    }

    private static void buildCullingCategory(
            ConfigBuilder builder,
            ConfigEntryBuilder eb,
            BorealiumConfig config) {
        ConfigCategory culling = builder.getOrCreateCategory(Component.translatable("borealium.category.culling"));

        culling.addEntry(eb.startBooleanToggle(
                        Component.translatable("borealium.option.neon_quad_optimizer"),
                        config.rawNeonQuadOptimizer())
                .setDefaultValue(true)
                .setTooltip(Component.translatable("borealium.option.neon_quad_optimizer.tooltip"))
                .setSaveConsumer(config::setNeonQuadOptimizer)
                .build());

        culling.addEntry(eb.startBooleanToggle(
                        Component.translatable("borealium.option.greedy_quad_merging"),
                        config.rawGreedyQuadMerging())
                .setDefaultValue(false)
                .setTooltip(Component.translatable("borealium.option.greedy_quad_merging.tooltip"))
                .setSaveConsumer(config::setGreedyQuadMerging)
                .build());

        culling.addEntry(eb.startBooleanToggle(
                        Component.translatable("borealium.option.inner_leaf_solid_demotion"),
                        config.rawInnerLeafSolidDemotion())
                .setDefaultValue(true)
                .setTooltip(Component.translatable("borealium.option.inner_leaf_solid_demotion.tooltip"))
                .setSaveConsumer(config::setInnerLeafSolidDemotion)
                .build());

        culling.addEntry(eb.startBooleanToggle(
                        Component.translatable("borealium.option.circular_render_distance"),
                        config.rawCircularRenderDistance())
                .setDefaultValue(false)
                .setTooltip(Component.translatable("borealium.option.circular_render_distance.tooltip"))
                .setSaveConsumer(config::setCircularRenderDistance)
                .build());

        culling.addEntry(eb.startBooleanToggle(
                        Component.translatable("borealium.option.front_to_back_sorting"),
                        config.rawFrontToBackSorting())
                .setDefaultValue(true)
                .setTooltip(Component.translatable("borealium.option.front_to_back_sorting.tooltip"))
                .setSaveConsumer(config::setFrontToBackSorting)
                .build());

        culling.addEntry(eb.startBooleanToggle(
                        Component.translatable("borealium.option.tight_aabb_culling"),
                        config.rawTightAabbCulling())
                .setDefaultValue(true)
                .setTooltip(Component.translatable("borealium.option.tight_aabb_culling.tooltip"))
                .setSaveConsumer(config::setTightAabbCulling)
                .build());

        culling.addEntry(eb.startBooleanToggle(
                        Component.translatable("borealium.option.vulkan_hiz_culling"),
                        config.rawVulkanHiZCulling())
                .setDefaultValue(false)
                .setTooltip(Component.translatable("borealium.option.vulkan_hiz_culling.tooltip"))
                .setSaveConsumer(config::setVulkanHiZCulling)
                .build());

        culling.addEntry(eb.startBooleanToggle(
                        Component.translatable("borealium.option.entity_particle_opt"),
                        config.rawEntityParticleOpt())
                .setDefaultValue(true)
                .setTooltip(Component.translatable("borealium.option.entity_particle_opt.tooltip"))
                .setSaveConsumer(config::setEntityParticleOpt)
                .build());

        culling.addEntry(eb.startBooleanToggle(
                        Component.translatable("borealium.option.aggressive_particle_lod"),
                        config.rawAggressiveParticleLod())
                .setDefaultValue(false)
                .setTooltip(Component.translatable("borealium.option.aggressive_particle_lod.tooltip"))
                .setSaveConsumer(config::setAggressiveParticleLod)
                .build());
    }

    private static void buildMemoryThreadingCategory(
            ConfigBuilder builder,
            ConfigEntryBuilder eb,
            BorealiumConfig config) {
        ConfigCategory memory = builder.getOrCreateCategory(Component.translatable("borealium.category.memory"));

        memory.addEntry(eb.startBooleanToggle(
                        Component.translatable("borealium.option.uma_zero_copy_staging"),
                        config.rawUmaZeroCopyStaging())
                .setDefaultValue(true)
                .setTooltip(Component.translatable("borealium.option.uma_zero_copy_staging.tooltip"))
                .setSaveConsumer(config::setUmaZeroCopyStaging)
                .build());

        memory.addEntry(eb.startIntSlider(
                        Component.translatable("borealium.option.staging_ring_mib"),
                        config.stagingRingMiB(),
                        BorealiumConfig.MIN_STAGING_RING_MIB,
                        BorealiumConfig.MAX_STAGING_RING_MIB)
                .setDefaultValue(BorealiumConfig.DEFAULT_STAGING_RING_MIB)
                .setTextGetter(v -> Component.translatable("borealium.unit.mib", v))
                .setTooltip(Component.translatable("borealium.option.staging_ring_mib.tooltip"))
                .setSaveConsumer(config::setStagingRingMiB)
                .build());

        memory.addEntry(eb.startBooleanToggle(
                        Component.translatable("borealium.option.indirect_batch_consolidation"),
                        config.rawIndirectBatchConsolidation())
                .setDefaultValue(true)
                .setTooltip(Component.translatable("borealium.option.indirect_batch_consolidation.tooltip"))
                .setSaveConsumer(config::setIndirectBatchConsolidation)
                .build());

        memory.addEntry(eb.startBooleanToggle(
                        Component.translatable("borealium.option.pcore_thread_pinning"),
                        config.rawPCoreThreadPinning())
                .setDefaultValue(true)
                .setTooltip(Component.translatable("borealium.option.pcore_thread_pinning.tooltip"))
                .setSaveConsumer(config::setPCoreThreadPinning)
                .build());

        memory.addEntry(eb.startIntSlider(
                        Component.translatable("borealium.option.chunk_builder_threads"),
                        config.rawChunkBuilderThreadsOverride(),
                        BorealiumConfig.MIN_CHUNK_BUILDER_THREADS,
                        BorealiumConfig.MAX_CHUNK_BUILDER_THREADS)
                .setDefaultValue(BorealiumConfig.DEFAULT_CHUNK_BUILDER_THREADS)
                .setTextGetter(v -> v <= 0
                        ? Component.translatable("borealium.unit.auto")
                        : Component.translatable("borealium.unit.threads", v))
                .setTooltip(Component.translatable("borealium.option.chunk_builder_threads.tooltip"))
                .setSaveConsumer(config::setChunkBuilderThreadsOverride)
                .build());
    }

    private static void buildTelemetryCategory(
            ConfigBuilder builder,
            ConfigEntryBuilder eb,
            BorealiumConfig config) {
        ConfigCategory telemetry = builder.getOrCreateCategory(Component.translatable("borealium.category.telemetry"));

        telemetry.addEntry(eb.startBooleanToggle(
                        Component.translatable("borealium.option.f3_telemetry_overlay"),
                        config.f3TelemetryOverlay())
                .setDefaultValue(true)
                .setTooltip(Component.translatable("borealium.option.f3_telemetry_overlay.tooltip"))
                .setSaveConsumer(config::setF3TelemetryOverlay)
                .build());

        BorealiumMetrics m = BorealiumMetrics.INSTANCE;
        String hwSummary = String.format(
                "Hardware: %s | SoC: %s | Cores: %dP + %dE | Native lib: %s | Iris shaders: %s",
                m.activeGpuName(),
                m.activeSocName(),
                m.pCoreCount(),
                m.eCoreCount(),
                m.nativeLoaded() ? "loaded" : "fallback",
                m.irisShaderPackActive() ? "active" : "inactive");

        telemetry.addEntry(eb.startTextDescription(Component.literal(hwSummary))
                .setColor(0xC8E6C9)
                .build());

        JvmFlagAdvisor.Report jvmReport = JvmFlagAdvisor.analyze();
        telemetry.addEntry(eb.startTextDescription(
                        Component.literal("Recommended General JVM Flags: " + jvmReport.recommendedFlagsString()))
                .setColor(jvmReport.isOptimal() ? 0xA8F0B4 : 0xFFD166)
                .build());
    }
}
