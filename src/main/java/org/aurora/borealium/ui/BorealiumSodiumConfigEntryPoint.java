package org.aurora.borealium.ui;

import net.caffeinemc.mods.sodium.api.config.ConfigEntryPoint;
import net.caffeinemc.mods.sodium.api.config.StorageEventHandler;
import net.caffeinemc.mods.sodium.api.config.option.OptionFlag;
import net.caffeinemc.mods.sodium.api.config.option.OptionImpact;
import net.caffeinemc.mods.sodium.api.config.structure.ConfigBuilder;
import net.caffeinemc.mods.sodium.api.config.structure.ModOptionsBuilder;
import net.caffeinemc.mods.sodium.api.config.structure.OptionGroupBuilder;
import net.caffeinemc.mods.sodium.api.config.structure.OptionPageBuilder;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import org.aurora.borealium.BorealiumMod;
import org.aurora.borealium.compat.JvmFlagAdvisor;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.config.BorealiumConfig;
import org.aurora.borealium.config.BorealiumPreset;

/**
 * Native Sodium 0.9.2 Video Settings integration exposing Borealium's presets,
 * core toggles, and a link to the full Cloth Config screen when installed.
 */
public final class BorealiumSodiumConfigEntryPoint implements ConfigEntryPoint {
    private static final int AURORA_ACCENT_RGB = 0x5CE1E6;

    @Override
    public void registerConfigLate(ConfigBuilder builder) {
        BorealiumConfig config = BorealiumConfig.getInstance();
        StorageEventHandler storage = config::save;

        ModOptionsBuilder mod = builder.registerOwnModOptions()
                .setName("Borealium")
                .setColorTheme(builder.createColorTheme().setBaseThemeRGB(AURORA_ACCENT_RGB));

        // Page 1: General & Presets
        OptionGroupBuilder coreGroup = builder.createOptionGroup()
                .addOption(builder.createBooleanOption(id("enabled"))
                        .setName(Component.translatable("borealium.option.enabled"))
                        .setTooltip(Component.translatable("borealium.option.enabled.tooltip"))
                        .setDefaultValue(true)
                        .setImpact(OptionImpact.HIGH)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .setStorageHandler(storage)
                        .setBinding(config::setEnabled, config::enabled))
                .addOption(builder.createEnumOption(id("preset"), BorealiumPreset.class)
                        .setName(Component.translatable("borealium.option.preset"))
                        .setTooltip(Component.translatable("borealium.option.preset.tooltip"))
                        .setDefaultValue(BorealiumPreset.BALANCED)
                        .setElementNameProvider(BorealiumPreset::toComponent)
                        .setImpact(OptionImpact.HIGH)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .setStorageHandler(storage)
                        .setBinding(config::applyPreset, config::preset))
                .addOption(builder.createBooleanOption(id("f3_telemetry_overlay"))
                        .setName(Component.translatable("borealium.option.f3_telemetry_overlay"))
                        .setTooltip(Component.translatable("borealium.option.f3_telemetry_overlay.tooltip"))
                        .setDefaultValue(true)
                        .setImpact(OptionImpact.LOW)
                        .setStorageHandler(storage)
                        .setBinding(config::setF3TelemetryOverlay, config::f3TelemetryOverlay));

        OptionPageBuilder generalPage = builder.createOptionPage()
                .setName(Component.translatable("borealium.category.general"))
                .addOptionGroup(coreGroup);

        if (ModCompatMatrix.hasClothConfig()) {
            generalPage.addOptionGroup(builder.createOptionGroup()
                    .addOption(builder.createExternalButtonOption(id("open_cloth_config"))
                            .setName(Component.translatable("borealium.option.open_cloth_config"))
                            .setTooltip(Component.translatable("borealium.option.open_cloth_config.tooltip"))
                            .setEnabled(true)
                            .setScreenConsumer(parent -> Minecraft.getInstance().gui
                                    .setScreen(BorealiumConfigScreenFactory.create(parent)))));
        }

        JvmFlagAdvisor.Report jvmReport = JvmFlagAdvisor.analyze();
        generalPage.addOptionGroup(builder.createOptionGroup()
                .addOption(builder.createExternalButtonOption(id("copy_jvm_flags"))
                        .setName(Component.translatable(
                                jvmReport.isOptimal()
                                        ? "borealium.option.copy_jvm_flags.optimal"
                                        : "borealium.option.copy_jvm_flags.missing"))
                        .setTooltip(Component.literal(
                                jvmReport.formatStatusLine() + "\nRecommended: " + jvmReport.recommendedFlagsString()))
                        .setEnabled(true)
                        .setScreenConsumer(parent -> {
                            Minecraft mc = Minecraft.getInstance();
                            if (mc != null && mc.keyboardHandler != null) {
                                mc.keyboardHandler.setClipboard(jvmReport.recommendedFlagsString());
                            }
                            if (mc != null && mc.player != null) {
                                mc.player.sendOverlayMessage(Component.literal(
                                        "Copied JVM flags: " + jvmReport.recommendedFlagsString()));
                            }
                        })));

        // Page 2: Apple GPU & TBDR Shaders
        OptionPageBuilder shadersPage = builder.createOptionPage()
                .setName(Component.translatable("borealium.category.shaders"))
                .addOptionGroup(builder.createOptionGroup()
                        .addOption(builder.createBooleanOption(id("tbdr_shader_opt"))
                                .setName(Component.translatable("borealium.option.tbdr_shader_opt"))
                                .setTooltip(Component.translatable("borealium.option.tbdr_shader_opt.tooltip"))
                                .setDefaultValue(true)
                                .setImpact(OptionImpact.HIGH)
                                .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                                .setStorageHandler(storage)
                                .setBinding(config::setTbdrShaderOpt, config::rawTbdrShaderOpt))
                        .addOption(builder.createBooleanOption(id("early_fragment_tests"))
                                .setName(Component.translatable("borealium.option.early_fragment_tests"))
                                .setTooltip(Component.translatable("borealium.option.early_fragment_tests.tooltip"))
                                .setDefaultValue(true)
                                .setImpact(OptionImpact.MEDIUM)
                                .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                                .setStorageHandler(storage)
                                .setBinding(config::setEarlyFragmentTests, config::rawEarlyFragmentTests))
                        .addOption(builder.createBooleanOption(id("fp16_shader_math"))
                                .setName(Component.translatable("borealium.option.fp16_shader_math"))
                                .setTooltip(Component.translatable("borealium.option.fp16_shader_math.tooltip"))
                                .setDefaultValue(true)
                                .setImpact(OptionImpact.MEDIUM)
                                .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                                .setStorageHandler(storage)
                                .setBinding(config::setFp16ShaderMath, config::rawFp16ShaderMath))
                        .addOption(builder.createBooleanOption(id("fast_nearest_sampling"))
                                .setName(Component.translatable("borealium.option.fast_nearest_sampling"))
                                .setTooltip(Component.translatable("borealium.option.fast_nearest_sampling.tooltip"))
                                .setDefaultValue(false)
                                .setImpact(OptionImpact.MEDIUM)
                                .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                                .setStorageHandler(storage)
                                .setBinding(config::setFastNearestSampling, config::rawFastNearestSampling)));

        // Page 3: NEON Meshing & Culling
        OptionPageBuilder cullingPage = builder.createOptionPage()
                .setName(Component.translatable("borealium.category.culling"))
                .addOptionGroup(builder.createOptionGroup()
                        .addOption(builder.createBooleanOption(id("neon_quad_optimizer"))
                                .setName(Component.translatable("borealium.option.neon_quad_optimizer"))
                                .setTooltip(Component.translatable("borealium.option.neon_quad_optimizer.tooltip"))
                                .setDefaultValue(true)
                                .setImpact(OptionImpact.MEDIUM)
                                .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                                .setStorageHandler(storage)
                                .setBinding(config::setNeonQuadOptimizer, config::rawNeonQuadOptimizer))
                        .addOption(builder.createBooleanOption(id("greedy_quad_merging"))
                                .setName(Component.translatable("borealium.option.greedy_quad_merging"))
                                .setTooltip(Component.translatable("borealium.option.greedy_quad_merging.tooltip"))
                                .setDefaultValue(false)
                                .setImpact(OptionImpact.HIGH)
                                .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                                .setStorageHandler(storage)
                                .setBinding(config::setGreedyQuadMerging, config::rawGreedyQuadMerging))
                        .addOption(builder.createBooleanOption(id("inner_leaf_solid_demotion"))
                                .setName(Component.translatable("borealium.option.inner_leaf_solid_demotion"))
                                .setTooltip(Component.translatable("borealium.option.inner_leaf_solid_demotion.tooltip"))
                                .setDefaultValue(true)
                                .setImpact(OptionImpact.MEDIUM)
                                .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                                .setStorageHandler(storage)
                                .setBinding(config::setInnerLeafSolidDemotion, config::rawInnerLeafSolidDemotion))
                        .addOption(builder.createBooleanOption(id("circular_render_distance"))
                                .setName(Component.translatable("borealium.option.circular_render_distance"))
                                .setTooltip(Component.translatable("borealium.option.circular_render_distance.tooltip"))
                                .setDefaultValue(false)
                                .setImpact(OptionImpact.LOW)
                                .setFlags(OptionFlag.REQUIRES_RENDERER_UPDATE)
                                .setStorageHandler(storage)
                                .setBinding(config::setCircularRenderDistance, config::rawCircularRenderDistance))
                        .addOption(builder.createBooleanOption(id("front_to_back_sorting"))
                                .setName(Component.translatable("borealium.option.front_to_back_sorting"))
                                .setTooltip(Component.translatable("borealium.option.front_to_back_sorting.tooltip"))
                                .setDefaultValue(true)
                                .setImpact(OptionImpact.MEDIUM)
                                .setFlags(OptionFlag.REQUIRES_RENDERER_UPDATE)
                                .setStorageHandler(storage)
                                .setBinding(config::setFrontToBackSorting, config::rawFrontToBackSorting))
                        .addOption(builder.createBooleanOption(id("tight_aabb_culling"))
                                .setName(Component.translatable("borealium.option.tight_aabb_culling"))
                                .setTooltip(Component.translatable("borealium.option.tight_aabb_culling.tooltip"))
                                .setDefaultValue(true)
                                .setImpact(OptionImpact.MEDIUM)
                                .setFlags(OptionFlag.REQUIRES_RENDERER_UPDATE)
                                .setStorageHandler(storage)
                                .setBinding(config::setTightAabbCulling, config::rawTightAabbCulling))
                        .addOption(builder.createBooleanOption(id("vulkan_hiz_culling"))
                                .setName(Component.translatable("borealium.option.vulkan_hiz_culling"))
                                .setTooltip(Component.translatable("borealium.option.vulkan_hiz_culling.tooltip"))
                                .setDefaultValue(false)
                                .setImpact(OptionImpact.HIGH)
                                .setFlags(OptionFlag.REQUIRES_RENDERER_UPDATE)
                                .setStorageHandler(storage)
                                .setBinding(config::setVulkanHiZCulling, config::rawVulkanHiZCulling))
                        .addOption(builder.createBooleanOption(id("entity_particle_opt"))
                                .setName(Component.translatable("borealium.option.entity_particle_opt"))
                                .setTooltip(Component.translatable("borealium.option.entity_particle_opt.tooltip"))
                                .setDefaultValue(true)
                                .setImpact(OptionImpact.MEDIUM)
                                .setStorageHandler(storage)
                                .setBinding(config::setEntityParticleOpt, config::rawEntityParticleOpt))
                        .addOption(builder.createBooleanOption(id("aggressive_particle_lod"))
                                .setName(Component.translatable("borealium.option.aggressive_particle_lod"))
                                .setTooltip(Component.translatable("borealium.option.aggressive_particle_lod.tooltip"))
                                .setDefaultValue(false)
                                .setImpact(OptionImpact.MEDIUM)
                                .setStorageHandler(storage)
                                .setBinding(config::setAggressiveParticleLod, config::rawAggressiveParticleLod)));

        // Page 4: UMA Memory & P-Core Threading
        OptionPageBuilder memoryPage = builder.createOptionPage()
                .setName(Component.translatable("borealium.category.memory"))
                .addOptionGroup(builder.createOptionGroup()
                        .addOption(builder.createBooleanOption(id("uma_zero_copy_staging"))
                                .setName(Component.translatable("borealium.option.uma_zero_copy_staging"))
                                .setTooltip(Component.translatable("borealium.option.uma_zero_copy_staging.tooltip"))
                                .setDefaultValue(true)
                                .setImpact(OptionImpact.MEDIUM)
                                .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                                .setStorageHandler(storage)
                                .setBinding(config::setUmaZeroCopyStaging, config::rawUmaZeroCopyStaging))
                        .addOption(builder.createIntegerOption(id("staging_ring_mib"))
                                .setName(Component.translatable("borealium.option.staging_ring_mib"))
                                .setTooltip(Component.translatable("borealium.option.staging_ring_mib.tooltip"))
                                .setRange(BorealiumConfig.MIN_STAGING_RING_MIB, BorealiumConfig.MAX_STAGING_RING_MIB, 8)
                                .setValueFormatter(v -> Component.translatable("borealium.unit.mib", v))
                                .setDefaultValue(BorealiumConfig.DEFAULT_STAGING_RING_MIB)
                                .setImpact(OptionImpact.LOW)
                                .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                                .setStorageHandler(storage)
                                .setBinding(config::setStagingRingMiB, config::stagingRingMiB))
                        .addOption(builder.createBooleanOption(id("indirect_batch_consolidation"))
                                .setName(Component.translatable("borealium.option.indirect_batch_consolidation"))
                                .setTooltip(Component.translatable("borealium.option.indirect_batch_consolidation.tooltip"))
                                .setDefaultValue(true)
                                .setImpact(OptionImpact.HIGH)
                                .setFlags(OptionFlag.REQUIRES_RENDERER_UPDATE)
                                .setStorageHandler(storage)
                                .setBinding(config::setIndirectBatchConsolidation, config::rawIndirectBatchConsolidation))
                        .addOption(builder.createBooleanOption(id("pcore_thread_pinning"))
                                .setName(Component.translatable("borealium.option.pcore_thread_pinning"))
                                .setTooltip(Component.translatable("borealium.option.pcore_thread_pinning.tooltip"))
                                .setDefaultValue(true)
                                .setImpact(OptionImpact.MEDIUM)
                                .setStorageHandler(storage)
                                .setBinding(config::setPCoreThreadPinning, config::rawPCoreThreadPinning))
                        .addOption(builder.createIntegerOption(id("chunk_builder_threads"))
                                .setName(Component.translatable("borealium.option.chunk_builder_threads"))
                                .setTooltip(Component.translatable("borealium.option.chunk_builder_threads.tooltip"))
                                .setRange(BorealiumConfig.MIN_CHUNK_BUILDER_THREADS, BorealiumConfig.MAX_CHUNK_BUILDER_THREADS, 1)
                                .setValueFormatter(v -> v <= 0
                                        ? Component.translatable("borealium.unit.auto")
                                        : Component.translatable("borealium.unit.threads", v))
                                .setDefaultValue(BorealiumConfig.DEFAULT_CHUNK_BUILDER_THREADS)
                                .setImpact(OptionImpact.MEDIUM)
                                .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                                .setStorageHandler(storage)
                                .setBinding(config::setChunkBuilderThreadsOverride, config::rawChunkBuilderThreadsOverride)));

        mod.addPage(generalPage)
                .addPage(shadersPage)
                .addPage(cullingPage)
                .addPage(memoryPage);
    }

    private static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath(BorealiumMod.MOD_ID, path);
    }
}
