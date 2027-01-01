package org.aurora.borealium.compat;

import net.fabricmc.loader.api.FabricLoader;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.gpudriven.GpuDrivenCaps;
import org.aurora.borealium.itemframe.ItemFrameFastPathConfig;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.service.MixinService;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Mixin configuration plugin for Borealium compatibility guards across all mixin configs
 * ({@code borealium.mixins.json} and {@code borealium.t1..t10.mixins.json}).
 *
 * <ul>
 *   <li>Under {@code polydium}: preserves 100% of Polydium's TBDR Vulkan core ({@code VulkanDeferral}
 *       render-pass merging + compressed attachment layouts, {@code PresentThread}, {@code VMA},
 *       {@code VulkanPassPool}, {@code MixinVulkanBindSkip}, {@code MixinVulkanPushConstantCall},
 *       {@code MixinVulkanDescriptorWrite}, {@code MixinSpirvCache}, and {@code OcclusionCuller}) by
 *       standing down Borealium's core {@code p2vk.*}, conflicting {@code p2uma.*}, {@code p2hiz.*},
 *       {@code gpudriven.*}, {@code p2sched.ClonedChunkSectionCacheMixin}, active {@code t6.*}, and
 *       duplicate non-Vulkan mixins, while unlocking ONLY the strictly-additive, bytecode-verified
 *       Borealium wins ({@code p2vk.VulkanGpuSurfaceVk2Mixin}, {@code t4.MappedStagingBufferMixin},
 *       {@code t7.VKIndirectContextMixin}, and conditional GPU-instanced {@code particles.*}) when
 *       surgical additive coexistence ({@link PolydiumCoexistPolicy}) is active on an audited
 *       Polydium release, alongside Borealium's {@code p2shader}, {@code renderopt}, {@code t1..t5},
 *       Polydium-safe {@code t7} draw coalescing, {@code p2sched} 10P+4E cluster scheduling,
 *       {@code hudtext}, {@code cpuopt}, {@code chunkload}, and {@code t8..t10}.</li>
 *   <li>Under {@code ixeris}: stands down {@code p2uma.SDLEventHandlerMixin} to prevent off-thread
 *       SDL event struct races.</li>
 *   <li>Under {@code sgvulkanite}: stands down {@code p2uma.SingleQuadParticleMixin}.</li>
 *   <li>Under {@code particle_core}: stands down {@code p2uma.SingleQuadParticleMixin} and
 *       {@code t8.QuadParticleGroupMixin}, while keeping GPU-instanced {@code particles.*} active
 *       at priority {@code 1100} so {@code particle_core}'s culling runs first.</li>
 *   <li>Under {@code asyncparticles}: stands down all GPU-instanced {@code particles.*} mixins.</li>
 *   <li>Under {@code immediatelyfast} or {@code blindspot}: stands down
 *       {@code p2uma.RenderTypeFeatureRendererMixin}, {@code entities.RenderTypeFeatureRendererGroupMixin},
 *       and {@code entities.RenderTypeFeatureRendererSortMixin}.</li>
 *   <li>Under {@code blur} or {@code polyblur}: stands down {@code p2vk.GameRendererGuiDepthMixin}
 *       and {@code p2vk.GuiRendererDepthMixin}.</li>
 *   <li>Under {@code gnetum} or {@code exordium}: stands down the offscreen HUD compositor mixins
 *       ({@code hudtext.GuiHudCompositorMixin}, {@code hudtext.HudHudCompositorMixin},
 *       {@code hudtext.HudExtractInvoker}, {@code hudtext.GuiRenderStateSplitMixin},
 *       {@code hudtext.GuiRendererHudCompositorMixin}, {@code hudtext.GameRendererHudResizeMixin},
 *       {@code hudtext.ChatComponentHudDirtyMixin}) so external HUD caching mods own offscreen HUD
 *       compositing without conflict, while keeping Borealium's Prepared-Text cache mixins
 *       ({@code hudtext.FontPreparedTextCacheMixin}, {@code hudtext.FontManagerCacheInvalidateMixin},
 *       {@code hudtext.MinecraftFontEpochMixin}) active unless {@code tekst} is also loaded.</li>
 *   <li>Under {@code tekst}: stands down {@code hudtext.FontPreparedTextCacheMixin} so Tekst's
 *       {@code TextCache} / {@code GuiTextRenderStateMixin} owns prepared-text caching without
 *       double-hashing or {@code @WrapMethod} overhead on {@code Font.prepareText}, while keeping
 *       {@code hudtext.FontManagerCacheInvalidateMixin} and {@code hudtext.MinecraftFontEpochMixin}
 *       active (they also drive lightmap/HUD reload invalidation).</li>
 *   <li>Under {@code c2me}: stands down {@code chunkload.LinuxCentralProcessorMixin} because C2ME
 *       loads OSHI's {@code LinuxCentralProcessor} during early bootstrap before Mixin application.</li>
 *   <li>Under {@code badoptimizations} or {@code blindspot}: stands down the render-thread
 *       {@code cpuopt.*} micro-tax mixins ({@code LightmapCacheMixin},
 *       {@code EntityRenderDispatcherCacheMixin}, {@code BlockEntityRenderDispatcherCacheMixin},
 *       {@code PlayerSocialManagerCacheMixin}, {@code QuadrupedModelLimbMixin},
 *       {@code DebugRendererFastPathMixin}, {@code ToastManagerFastPathMixin}) to guarantee
 *       zero double-mixin conflicts, while keeping Sodium/Fabric fluid allocation-cache mixins ({@code BlockRendererAllocCacheMixin},
 *       {@code FluidRendererImplAllocCacheMixin}, {@code FabricColorProvidersAllocCacheMixin},
 *       {@code FluidRenderingImplAllocCacheMixin}) active.</li>
 * </ul>
 */
public final class BorealiumMixinPlugin implements IMixinConfigPlugin {
    public static final String SODIUM_MOD_ID = ModCompatMatrix.MOD_SODIUM;
    public static final String IRIS_MOD_ID = ModCompatMatrix.MOD_IRIS;
    public static final String POLYDIUM_MOD_ID = ModCompatMatrix.MOD_POLYDIUM;
    public static final String MIXIN_SQUARED_MOD_ID = ModCompatMatrix.MOD_MIXIN_SQUARED;
    public static final String SGVULKANITE_MOD_ID = ModCompatMatrix.MOD_SGVULKANITE;
    public static final String IXERIS_MOD_ID = ModCompatMatrix.MOD_IXERIS;
    public static final String PARTICLE_CORE_MOD_ID = ModCompatMatrix.MOD_PARTICLE_CORE;
    public static final String ASYNC_PARTICLES_MOD_ID = ModCompatMatrix.MOD_ASYNC_PARTICLES;
    public static final String OVERFLOW_PARTICLES_MOD_ID = ModCompatMatrix.MOD_OVERFLOW_PARTICLES;
    public static final String IMMEDIATELY_FAST_MOD_ID = ModCompatMatrix.MOD_IMMEDIATELY_FAST;
    public static final String BLINDSPOT_MOD_ID = ModCompatMatrix.MOD_BLINDSPOT;
    public static final String BADOPTIMIZATIONS_MOD_ID = ModCompatMatrix.MOD_BADOPTIMIZATIONS;
    public static final String FABRIC_FLUIDS_MOD_ID = ModCompatMatrix.MOD_FABRIC_FLUIDS;
    public static final String BLUR_MOD_ID = ModCompatMatrix.MOD_BLUR;
    public static final String POLYBLUR_MOD_ID = ModCompatMatrix.MOD_POLYBLUR;
    public static final String GNETUM_MOD_ID = ModCompatMatrix.MOD_GNETUM;
    public static final String EXORDIUM_MOD_ID = ModCompatMatrix.MOD_EXORDIUM;
    public static final String TEKST_MOD_ID = ModCompatMatrix.MOD_TEKST;
    public static final String ENTITY_CULLING_MOD_ID = ModCompatMatrix.MOD_ENTITY_CULLING;
    public static final String C2ME_MOD_ID = ModCompatMatrix.MOD_C2ME;
    public static final String SODIUM_LEAF_CULLING_MOD_ID = ModCompatMatrix.MOD_SODIUM_LEAF_CULLING;
    public static final String FAST_FRAMERATE_MOD_ID = ModCompatMatrix.MOD_FAST_FRAMERATE;
    public static final String FAST_FRAMERATE_ALT_MOD_ID = ModCompatMatrix.MOD_FAST_FRAMERATE_ALT;
    public static final String FAST_FRAMERATE_SNAKE_MOD_ID = ModCompatMatrix.MOD_FAST_FRAMERATE_SNAKE;
    public static final String FAST_IMAGE_FRAMES_MOD_ID = ModCompatMatrix.MOD_FAST_IMAGE_FRAMES;
    public static final String SF_PLUS_MOD_ID = ModCompatMatrix.MOD_SF_PLUS;
    public static final String SIGNS_FASTER_MOD_ID = ModCompatMatrix.MOD_SIGNS_FASTER;
    public static final String OBE_MOD_ID = ModCompatMatrix.MOD_OBE;
    public static final String BETTER_BLOCK_ENTITIES_MOD_ID = ModCompatMatrix.MOD_BETTER_BLOCK_ENTITIES;
    public static final String BBE_MOD_ID = ModCompatMatrix.MOD_BBE;
    public static final String ENHANCED_BLOCK_ENTITIES_MOD_ID = ModCompatMatrix.MOD_ENHANCED_BLOCK_ENTITIES;
    public static final String EBE_MOD_ID = ModCompatMatrix.MOD_EBE;
    public static final String EBE_RELOADED_MOD_ID = ModCompatMatrix.MOD_EBE_RELOADED;
    public static final String FASTCHEST_MOD_ID = ModCompatMatrix.MOD_FASTCHEST;

    private static final String SINGLE_QUAD_PARTICLE_SUFFIX = ".p2uma.SingleQuadParticleMixin";
    private static final String BLOCK_RENDERER_LEAF_DEMOTION_SUFFIX = ".t3.BlockRendererLeafDemotionMixin";
    private static final String SDL_EVENT_HANDLER_SUFFIX = ".p2uma.SDLEventHandlerMixin";
    private static final String RENDER_TYPE_FEATURE_SUFFIX = ".p2uma.RenderTypeFeatureRendererMixin";
    private static final String POLYDIUM_FRAME_PATH_ASYNC_SUFFIX = ".p2vk.PolydiumFramePathAsyncMixin";
    private static final String POLYDIUM_OCCLUSION_DEPTH_SUFFIX = ".p2vk.PolydiumOcclusionDepthDirectMixin";
    private static final String ENTITIES_RT_GROUP_SUFFIX = ".entities.RenderTypeFeatureRendererGroupMixin";
    private static final String ENTITIES_RT_SORT_SUFFIX = ".entities.RenderTypeFeatureRendererSortMixin";
    private static final String QUAD_PARTICLE_GROUP_SUFFIX = ".t8.QuadParticleGroupMixin";
    private static final String ENTITY_RENDERER_SUFFIX = ".t8.EntityRendererMixin";
    private static final String BLOCK_ENTITY_RENDER_DISPATCHER_SUFFIX = ".t8.BlockEntityRenderDispatcherMixin";
    private static final String GAME_RENDERER_GUI_DEPTH_SUFFIX = ".p2vk.GameRendererGuiDepthMixin";
    private static final String GUI_RENDERER_DEPTH_SUFFIX = ".p2vk.GuiRendererDepthMixin";
    private static final String CHUNK_UPLOAD_PACER_SUFFIX = ".chunkload.ChunkUploadPacerMixin";
    private static final String FONT_PREPARED_TEXT_CACHE_SUFFIX = ".hudtext.FontPreparedTextCacheMixin";
    private static final String LINUX_CENTRAL_PROCESSOR_SUFFIX = ".chunkload.LinuxCentralProcessorMixin";
    private static final String LINUX_CENTRAL_PROCESSOR_CLASS = "oshi.hardware.platform.linux.LinuxCentralProcessor";

    private static final String CPUOPT_BLOCK_RENDERER_SUFFIX = ".cpuopt.BlockRendererAllocCacheMixin";
    private static final String CPUOPT_FLUID_RENDERER_IMPL_SUFFIX = ".cpuopt.FluidRendererImplAllocCacheMixin";
    private static final String CPUOPT_FABRIC_COLOR_PROVIDERS_SUFFIX = ".cpuopt.FabricColorProvidersAllocCacheMixin";
    private static final String CPUOPT_FLUID_RENDERING_IMPL_SUFFIX = ".cpuopt.FluidRenderingImplAllocCacheMixin";
    private static final String CPUOPT_ENTITY_RENDER_DISPATCHER_SUFFIX = ".cpuopt.EntityRenderDispatcherCacheMixin";
    private static final String CPUOPT_BLOCK_ENTITY_RENDER_DISPATCHER_SUFFIX = ".cpuopt.BlockEntityRenderDispatcherCacheMixin";

    /**
     * Standalone render-thread CPU micro-tax mixins that automatically stand down whenever
     * {@code badoptimizations} or {@code blindspot} is installed.
     */
    private static final Set<String> CPUOPT_MICROTAX_STANDDOWN_SUFFIXES = Set.of(
            ".cpuopt.LightmapCacheMixin",
            ".cpuopt.EntityRenderDispatcherCacheMixin",
            ".cpuopt.BlockEntityRenderDispatcherCacheMixin",
            ".cpuopt.PlayerSocialManagerCacheMixin",
            ".cpuopt.QuadrupedModelLimbMixin",
            ".cpuopt.DebugRendererFastPathMixin",
            ".cpuopt.ToastManagerFastPathMixin"
    );

    /**
     * Offscreen HUD compositor mixins that automatically stand down when {@code gnetum} or
     * {@code exordium} is installed. Borealium's Prepared-Text cache mixins remain active so text
     * shaping/layout inside Gnetum's HUD passes and 3D world signs/nametags still benefits.
     */
    private static final Set<String> EXTERNAL_HUD_MOD_CONFLICTING_SUFFIXES = Set.of(
            ".hudtext.GuiHudCompositorMixin",
            ".hudtext.HudHudCompositorMixin",
            ".hudtext.HudExtractInvoker",
            ".hudtext.GuiRenderStateSplitMixin",
            ".hudtext.GuiRendererHudCompositorMixin",
            ".hudtext.GameRendererHudResizeMixin",
            ".hudtext.ChatComponentHudDirtyMixin"
    );

    /**
     * Lane C {@code renderopt.*} mixins targeting Sodium classes; gated on Sodium presence
     * while remaining active on both OneClient (Polydium) and Standalone Sodium.
     */
    private static final Set<String> SODIUM_REQUIRED_RENDEROPT_SUFFIXES = Set.of(
            ".renderopt.BuiltSectionMeshPartsCutoutMixin",
            ".renderopt.ChunkBuilderMeshingTaskCutoutMixin",
            ".renderopt.DefaultChunkRendererOptMixin",
            ".renderopt.RenderRegionCutoutMixin",
            ".renderopt.RenderRegionManagerCutoutMixin",
            ".renderopt.RenderSectionManagerOptMixin",
            ".renderopt.SodiumChunkSectionOitMixin",
            ".renderopt.SodiumWorldRendererOptMixin",
            ".renderopt.VKIndirectDrawBatchAccessor",
            ".renderopt.VKMultiDrawBatchAccessor"
    );

    /**
     * Wave 9B-2 {@code renderopt.*} mixins optimizing Gnetum's HUD FBO compositing; gated strictly
     * on {@code gnetum} presence so non-Gnetum setups pay zero hook overhead while remaining active
     * across Polydium Mode 1, Mode 2, and Standalone Sodium whenever {@code gnetum} is loaded.
     */
    private static final Set<String> GNETUM_REQUIRED_RENDEROPT_SUFFIXES = Set.of(
            ".renderopt.GameRendererMainTargetFieldAccessor",
            ".renderopt.GnetumCommandEncoderMixin",
            ".renderopt.GnetumGuiRendererMixin"
    );

    /**
     * Mixin adding Sodium's {@code VertexBufferWriter} fast path to Gnetum 4.8.0's
     * {@code TileTrackingVertexConsumer}; gated on BOTH {@code gnetum} and {@code sodium}.
     */
    private static final String GNETUM_SODIUM_VERTEX_WRITER_SUFFIX =
            ".renderopt.GnetumTileTrackingVertexConsumerMixin";

    /**
     * {@code gpudriven.*} mixins targeting Sodium classes; gated on Sodium presence and disabled
     * under Polydium.
     */
    private static final Set<String> SODIUM_REQUIRED_GPUDRIVEN_SUFFIXES = Set.of(
            ".gpudriven.BuiltSectionMeshPartsGpuDrivenMixin",
            ".gpudriven.ChunkRenderListGpuDrivenMixin",
            ".gpudriven.DefaultChunkRendererGpuDrivenMixin",
            ".gpudriven.RenderRegionGpuDrivenMixin",
            ".gpudriven.RenderRegionManagerGpuDrivenMixin",
            ".gpudriven.SectionRenderDataStorageGpuDrivenMixin",
            ".gpudriven.SodiumWorldRendererGpuDrivenMixin"
    );

    /**
     * {@code p2sched.*} mixins targeting Sodium-internal classes ({@code NativeBuffer$BufferReference}
     * and Vulkan draw-batch implementations); gated on Sodium presence while remaining active on
     * both OneClient (Polydium) and Standalone Sodium.
     */
    private static final Set<String> SODIUM_REQUIRED_P2SCHED_SUFFIXES = Set.of(
            ".p2sched.ChunkJobQueueShutdownMixin",
            ".p2sched.ChunkBuilderShutdownMixin",
            ".p2sched.NativeBufferReferenceMixin",
            ".p2sched.VKIndirectDrawBatchDeleteMixin",
            ".p2sched.VKMultiDrawBatchDeleteMixin"
    );

    /**
     * Bytecode-verified, strictly-additive Borealium Vulkan/UMA/indirect mixins that compose
     * cleanly ON TOP of Polydium's preserved TBDR Vulkan core ({@code VulkanDeferral} render-pass
     * merging + optimal compressed attachment layouts + {@code PresentThread} +
     * {@code OcclusionCuller}) when surgical additive coexistence ({@link PolydiumCoexistPolicy})
     * is active on an audited Polydium version:
     * <ul>
     *   <li>{@code .p2vk.VulkanGpuSurfaceVk2Mixin}: narrows Sync2 blit semaphore/barrier stages to
     *       {@code STAGE_BLIT} and strips RenderPearl's post-blit {@code VkMemoryBarrier2} access
     *       masks to a zero-flush WAR execution dependency (while keeping Polydium's
     *       {@code PresentThread} intact).</li>
     *   <li>{@code .t4.MappedStagingBufferMixin}: coalesces UMA chunk staging copies before they
     *       feed into Polydium's {@code VulkanDeferral} copy batching (Polydium has zero mixins on
     *       {@code MappedStagingBuffer}).</li>
     *   <li>{@code .t7.VKIndirectContextMixin}: pre-sizes Sodium's indirect ring buffer in
     *       {@code recreateRingBuffer(int)} (completely disjoint from Polydium's
     *       {@code MixinIndirectRingRotate.rotate()}).</li>
     * </ul>
     */
    private static final Set<String> POLYDIUM_ADDITIVE_VULKAN_SUFFIXES = Set.of(
            ".p2vk.PolydiumFramePathAsyncMixin",
            ".p2vk.VulkanGpuSurfaceVk2Mixin",
            ".t4.MappedStagingBufferMixin",
            ".t7.VKIndirectContextMixin"
    );

    /**
     * Borealium Vulkan/UMA mixins that ALWAYS stand down whenever Polydium is loaded (in BOTH
     * Mode 1 and Mode 2) because Polydium preserves its lock-free {@code PresentThread} and
     * {@code MixinStagedVertexDirectCopy} in both modes.
     */
    private static final Set<String> POLYDIUM_ALWAYS_STANDDOWN_VULKAN_SUFFIXES = Set.of(
            ".p2vk.MinecraftPresentOrderMixin",
            ".p2vk.VulkanQueueVk2Mixin",
            ".p2vk.VulkanQueueSubmissionVk2Mixin",
            ".p2uma.StagedVertexBufferMixin"
    );

    /**
     * Borealium Vulkan 1.4 TBDR + ABI v2 command-stream mixins that are active by default in
     * Mode 2 ({@code -Dborealium.polydiumVulkanTakeover=true}, default) and stand down cleanly
     * when opted out to Mode 1 ({@code -Dborealium.polydiumVulkanTakeover=false}, where Polydium
     * owns the Vulkan command-encoder / deferral core).
     */
    private static final Set<String> POLYDIUM_MODE2_VULKAN_SUFFIXES = Set.of(
            ".p2vk.DrawBackendMixin",
            ".p2vk.FrontendGpuSurfaceDirectMixin",
            ".p2vk.GameRendererDirectSwapchainMixin",
            ".p2vk.GuiRendererDrawVk2Mixin",
            ".p2vk.GuiRenderStateBlurAccessor",
            ".p2vk.LevelRendererHiZFlushMixin",
            ".p2vk.MappableRingBufferVk2Mixin",
            ".p2vk.MinecraftDirectSwapchainMixin",
            ".p2vk.PolydiumOcclusionDepthDirectMixin",
            ".p2vk.ScreenshotDirectSwapchainMixin",
            ".p2vk.VulkanCommandEncoderVk2Mixin",
            ".p2vk.VulkanDeviceVk2Mixin",
            ".p2vk.VulkanGpuBufferDirectVk2Mixin",
            ".p2vk.VulkanSubmissionFrontVk2Mixin",
            ".p2vk.VulkanRenderPassVk2Mixin",
            ".p2vk.VulkanRenderPipelineVk2Mixin",
            ".p2vk.VulkanTransientMemoryVk2Mixin",
            ".p2uma.VulkanGpuBufferDirectMixin",
            ".p2uma.FrontendRenderPassMixin",
            ".p2uma.VulkanRenderPassMixin"
    );

    /**
     * Non-Vulkan CPU/entity/model/GUI/section-cache/particle-cull mixins that always stand down
     * under Polydium so 100% of Polydium's preserved non-Vulkan optimizations run cleanly without
     * duplicate hooks or double-mixing.
     */
    private static final Set<String> POLYDIUM_NON_VULKAN_CONFLICTING_SUFFIXES = Set.of(
            ".p2uma.RenderTypeFeatureRendererMixin",
            ".p2uma.SingleQuadParticleMixin",
            ".p2uma.GlyphRenderStateMixin",
            ".p2sched.ClonedChunkSectionCacheMixin",
            ".t8.QuadParticleGroupMixin",
            ".t8.EntityRendererMixin",
            ".t8.BlockEntityRenderDispatcherMixin",
            ".entities.RenderTypeFeatureRendererGroupMixin",
            ".entities.RenderTypeFeatureRendererSortMixin"
    );

    private static volatile Predicate<String> modLoadedOverrideForTesting;

    private boolean sodiumLoaded;
    private boolean irisLoaded;
    private boolean polydiumLoaded;
    private String polydiumVersion;
    private boolean mixinSquaredLoaded;
    private boolean sgvulkaniteLoaded;
    private boolean ixerisLoaded;
    private boolean particleCoreLoaded;
    private boolean asyncParticlesLoaded;
    private boolean overflowParticlesLoaded;
    private boolean immediatelyFastLoaded;
    private boolean blindspotLoaded;
    private boolean badOptimizationsLoaded;
    private boolean fabricFluidsLoaded;
    private boolean blurLoaded;
    private boolean polyblurLoaded;
    private boolean gnetumLoaded;
    private boolean exordiumLoaded;
    private boolean tekstLoaded;
    private boolean entityCullingLoaded;
    private boolean c2meLoaded;
    private boolean sodiumLeafCullingLoaded;
    private boolean fastFramerateLoaded;
    private boolean sfPlusLoaded;
    private boolean signsFasterLoaded;
    private boolean obeLoaded;
    private boolean betterBlockEntitiesLoaded;
    private boolean bbeLoaded;
    private boolean enhancedBlockEntitiesLoaded;
    private boolean ebeLoaded;
    private boolean ebeReloadedLoaded;
    private boolean fastChestLoaded;

    @Override
    public void onLoad(String mixinPackage) {
        this.sodiumLoaded = isModLoadedSafe(SODIUM_MOD_ID);
        this.irisLoaded = isModLoadedSafe(IRIS_MOD_ID);
        this.polydiumLoaded = isModLoadedSafe(POLYDIUM_MOD_ID);
        this.polydiumVersion = this.polydiumLoaded
                ? PolydiumCoexistPolicy.getModVersionSafe(POLYDIUM_MOD_ID).orElse("")
                : "";
        this.mixinSquaredLoaded = isModLoadedSafe(MIXIN_SQUARED_MOD_ID);
        this.sgvulkaniteLoaded = isModLoadedSafe(SGVULKANITE_MOD_ID);
        this.ixerisLoaded = isModLoadedSafe(IXERIS_MOD_ID);
        this.particleCoreLoaded = isModLoadedSafe(PARTICLE_CORE_MOD_ID);
        this.asyncParticlesLoaded = isModLoadedSafe(ASYNC_PARTICLES_MOD_ID);
        this.overflowParticlesLoaded = isModLoadedSafe(OVERFLOW_PARTICLES_MOD_ID);
        this.immediatelyFastLoaded = isModLoadedSafe(IMMEDIATELY_FAST_MOD_ID);
        this.blindspotLoaded = isModLoadedSafe(BLINDSPOT_MOD_ID);
        this.badOptimizationsLoaded = isModLoadedSafe(BADOPTIMIZATIONS_MOD_ID);
        this.fabricFluidsLoaded = isModLoadedSafe(FABRIC_FLUIDS_MOD_ID);
        this.blurLoaded = isModLoadedSafe(BLUR_MOD_ID);
        this.polyblurLoaded = isModLoadedSafe(POLYBLUR_MOD_ID);
        this.gnetumLoaded = isModLoadedSafe(GNETUM_MOD_ID);
        this.exordiumLoaded = isModLoadedSafe(EXORDIUM_MOD_ID);
        this.tekstLoaded = isModLoadedSafe(TEKST_MOD_ID);
        this.entityCullingLoaded = isModLoadedSafe(ENTITY_CULLING_MOD_ID);
        this.c2meLoaded = isModLoadedSafe(C2ME_MOD_ID);
        this.sodiumLeafCullingLoaded = isModLoadedSafe(SODIUM_LEAF_CULLING_MOD_ID);
        this.fastFramerateLoaded = isModLoadedSafe(FAST_FRAMERATE_MOD_ID)
                || isModLoadedSafe(FAST_FRAMERATE_ALT_MOD_ID)
                || isModLoadedSafe(FAST_FRAMERATE_SNAKE_MOD_ID)
                || isModLoadedSafe(FAST_IMAGE_FRAMES_MOD_ID);
        this.sfPlusLoaded = isModLoadedSafe(SF_PLUS_MOD_ID);
        this.signsFasterLoaded = isModLoadedSafe(SIGNS_FASTER_MOD_ID);
        this.obeLoaded = isModLoadedSafe(OBE_MOD_ID);
        this.betterBlockEntitiesLoaded = isModLoadedSafe(BETTER_BLOCK_ENTITIES_MOD_ID);
        this.bbeLoaded = isModLoadedSafe(BBE_MOD_ID);
        this.enhancedBlockEntitiesLoaded = isModLoadedSafe(ENHANCED_BLOCK_ENTITIES_MOD_ID);
        this.ebeLoaded = isModLoadedSafe(EBE_MOD_ID);
        this.ebeReloadedLoaded = isModLoadedSafe(EBE_RELOADED_MOD_ID);
        this.fastChestLoaded = isModLoadedSafe(FASTCHEST_MOD_ID);
        GpuDrivenCaps.enableMixinVerification();
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return shouldApplyMixin(mixinClassName, this::isCachedModLoaded, this::getCachedModVersion);
    }

    private Optional<String> getCachedModVersion(String id) {
        if (POLYDIUM_MOD_ID.equals(id) && this.polydiumVersion != null && !this.polydiumVersion.isEmpty()) {
            return Optional.of(this.polydiumVersion);
        }
        return Optional.empty();
    }

    private boolean isCachedModLoaded(String id) {
        return switch (id) {
            case SODIUM_MOD_ID -> this.sodiumLoaded;
            case IRIS_MOD_ID -> this.irisLoaded;
            case POLYDIUM_MOD_ID -> this.polydiumLoaded;
            case MIXIN_SQUARED_MOD_ID -> this.mixinSquaredLoaded;
            case SGVULKANITE_MOD_ID -> this.sgvulkaniteLoaded;
            case IXERIS_MOD_ID -> this.ixerisLoaded;
            case PARTICLE_CORE_MOD_ID -> this.particleCoreLoaded;
            case ASYNC_PARTICLES_MOD_ID -> this.asyncParticlesLoaded;
            case OVERFLOW_PARTICLES_MOD_ID -> this.overflowParticlesLoaded;
            case IMMEDIATELY_FAST_MOD_ID -> this.immediatelyFastLoaded;
            case BLINDSPOT_MOD_ID -> this.blindspotLoaded;
            case BADOPTIMIZATIONS_MOD_ID -> this.badOptimizationsLoaded;
            case FABRIC_FLUIDS_MOD_ID -> this.fabricFluidsLoaded;
            case BLUR_MOD_ID -> this.blurLoaded;
            case POLYBLUR_MOD_ID -> this.polyblurLoaded;
            case GNETUM_MOD_ID -> this.gnetumLoaded;
            case EXORDIUM_MOD_ID -> this.exordiumLoaded;
            case TEKST_MOD_ID -> this.tekstLoaded;
            case ENTITY_CULLING_MOD_ID -> this.entityCullingLoaded;
            case C2ME_MOD_ID -> this.c2meLoaded;
            case SODIUM_LEAF_CULLING_MOD_ID -> this.sodiumLeafCullingLoaded;
            case FAST_FRAMERATE_MOD_ID, FAST_FRAMERATE_ALT_MOD_ID, FAST_FRAMERATE_SNAKE_MOD_ID,
                 FAST_IMAGE_FRAMES_MOD_ID ->
                    this.fastFramerateLoaded;
            case SF_PLUS_MOD_ID -> this.sfPlusLoaded;
            case SIGNS_FASTER_MOD_ID -> this.signsFasterLoaded;
            case OBE_MOD_ID -> this.obeLoaded;
            case BETTER_BLOCK_ENTITIES_MOD_ID -> this.betterBlockEntitiesLoaded;
            case BBE_MOD_ID -> this.bbeLoaded;
            case ENHANCED_BLOCK_ENTITIES_MOD_ID -> this.enhancedBlockEntitiesLoaded;
            case EBE_MOD_ID -> this.ebeLoaded;
            case EBE_RELOADED_MOD_ID -> this.ebeReloadedLoaded;
            case FASTCHEST_MOD_ID -> this.fastChestLoaded;
            default -> false;
        };
    }

    /**
     * Pure predicate helper for deterministic unit testing without FabricLoader bootstrap.
     */
    public static boolean shouldApplyMixin(String mixinClassName, Predicate<String> isModLoaded) {
        return shouldApplyMixin(mixinClassName, isModLoaded, PolydiumCoexistPolicy::getModVersionSafe);
    }

    /**
     * Pure predicate helper with explicit mod version lookup for deterministic unit testing.
     */
    public static boolean shouldApplyMixin(
            String mixinClassName,
            Predicate<String> isModLoaded,
            Function<String, Optional<String>> versionLookup
    ) {
        if (mixinClassName == null || isModLoaded == null) {
            return true;
        }
        // Unconditionally cut: unsafe/superseded mixins
        if (mixinClassName.endsWith(SDL_EVENT_HANDLER_SUFFIX)
                || mixinClassName.contains(".t6.")
                || mixinClassName.endsWith(GAME_RENDERER_GUI_DEPTH_SUFFIX)
                || mixinClassName.endsWith(GUI_RENDERER_DEPTH_SUFFIX)) {
            return false;
        }
        if (mixinClassName.endsWith(CHUNK_UPLOAD_PACER_SUFFIX)) {
            return isModLoaded.test(SODIUM_MOD_ID);
        }
        if (mixinClassName.contains(".p2itemframe.")) {
            return ItemFrameFastPathConfig.isEnabledBySystemProperty()
                    && !isModLoaded.test(FAST_FRAMERATE_MOD_ID)
                    && !isModLoaded.test(FAST_FRAMERATE_ALT_MOD_ID)
                    && !isModLoaded.test(FAST_FRAMERATE_SNAKE_MOD_ID)
                    && !isModLoaded.test(FAST_IMAGE_FRAMES_MOD_ID);
        }
        if (mixinClassName.contains(".cpuopt.")) {
            // Stand down the 4 redundant active-vs-active cpuopt mixins under Polydium so Polydium's
            // own BlockRenderer/FluidRenderer/EntityRenderDispatcher/BlockEntityRenderDispatcher
            // allocation caches run uncontested with zero double-mixin overhead.
            boolean poly = isModLoaded.test(POLYDIUM_MOD_ID);
            if (mixinClassName.endsWith(CPUOPT_BLOCK_RENDERER_SUFFIX)) {
                return !poly && isModLoaded.test(SODIUM_MOD_ID);
            }
            if (mixinClassName.endsWith(CPUOPT_FLUID_RENDERER_IMPL_SUFFIX)) {
                return !poly && isModLoaded.test(SODIUM_MOD_ID) && isModLoaded.test(FABRIC_FLUIDS_MOD_ID);
            }
            if (mixinClassName.endsWith(CPUOPT_FABRIC_COLOR_PROVIDERS_SUFFIX)) {
                return isModLoaded.test(SODIUM_MOD_ID) && isModLoaded.test(FABRIC_FLUIDS_MOD_ID);
            }
            if (mixinClassName.endsWith(CPUOPT_FLUID_RENDERING_IMPL_SUFFIX)) {
                return isModLoaded.test(FABRIC_FLUIDS_MOD_ID);
            }
            if (poly && (mixinClassName.endsWith(CPUOPT_ENTITY_RENDER_DISPATCHER_SUFFIX)
                    || mixinClassName.endsWith(CPUOPT_BLOCK_ENTITY_RENDER_DISPATCHER_SUFFIX))) {
                return false;
            }
            for (String suffix : CPUOPT_MICROTAX_STANDDOWN_SUFFIXES) {
                if (mixinClassName.endsWith(suffix)) {
                    return !isModLoaded.test(BADOPTIMIZATIONS_MOD_ID)
                            && !isModLoaded.test(BLINDSPOT_MOD_ID);
                }
            }
            // Fail-safe default for any future/unclassified cpuopt.* mixin: stand down under
            // badoptimizations or blindspot rather than silently double-mixing.
            return !isModLoaded.test(BADOPTIMIZATIONS_MOD_ID)
                    && !isModLoaded.test(BLINDSPOT_MOD_ID);
        }
        if (mixinClassName.endsWith(BLOCK_RENDERER_LEAF_DEMOTION_SUFFIX)) {
            return isModLoaded.test(SODIUM_MOD_ID) && !isModLoaded.test(SODIUM_LEAF_CULLING_MOD_ID);
        }
        if (mixinClassName.endsWith(LINUX_CENTRAL_PROCESSOR_SUFFIX)) {
            if (isModLoaded.test(C2ME_MOD_ID)) {
                return false;
            }
            return isLinuxHost() && !isClassAlreadyLoaded(LINUX_CENTRAL_PROCESSOR_CLASS);
        }
        if (mixinClassName.contains(".renderopt.")) {
            for (String suffix : SODIUM_REQUIRED_RENDEROPT_SUFFIXES) {
                if (mixinClassName.endsWith(suffix)) {
                    return isModLoaded.test(SODIUM_MOD_ID);
                }
            }
            if (mixinClassName.endsWith(GNETUM_SODIUM_VERTEX_WRITER_SUFFIX)) {
                return isModLoaded.test(GNETUM_MOD_ID) && isModLoaded.test(SODIUM_MOD_ID);
            }
            for (String suffix : GNETUM_REQUIRED_RENDEROPT_SUFFIXES) {
                if (mixinClassName.endsWith(suffix)) {
                    return isModLoaded.test(GNETUM_MOD_ID);
                }
            }
            return true;
        }
        boolean polydiumLoaded = isModLoaded.test(POLYDIUM_MOD_ID);
        boolean polydiumAdditive = polydiumLoaded
                && PolydiumCoexistPolicy.isAdditiveCoexistActive(isModLoaded, versionLookup);
        boolean polydiumMode2 = polydiumLoaded
                && PolydiumCoexistPolicy.isVulkanTakeoverActive(isModLoaded, versionLookup);
        boolean polydiumOccTakeover = polydiumLoaded
                && PolydiumCoexistPolicy.isOcclusionTakeoverActive(isModLoaded, versionLookup);
        boolean polydiumKeepParticles = polydiumLoaded
                && (!polydiumAdditive || !PolydiumCoexistPolicy.shouldCancelParticleExtractMixins(isModLoaded));
        if (mixinClassName.contains(".gpudriven.")) {
            if (polydiumLoaded && !(polydiumMode2 && polydiumOccTakeover)) {
                return false;
            }
            for (String suffix : SODIUM_REQUIRED_GPUDRIVEN_SUFFIXES) {
                if (mixinClassName.endsWith(suffix)) {
                    return isModLoaded.test(SODIUM_MOD_ID);
                }
            }
            return true;
        }
        if (mixinClassName.contains(".p2sched.")) {
            for (String suffix : SODIUM_REQUIRED_P2SCHED_SUFFIXES) {
                if (mixinClassName.endsWith(suffix)) {
                    return isModLoaded.test(SODIUM_MOD_ID);
                }
            }
        }
        if (!polydiumLoaded && (mixinClassName.endsWith(POLYDIUM_OCCLUSION_DEPTH_SUFFIX)
                || mixinClassName.endsWith(POLYDIUM_FRAME_PATH_ASYNC_SUFFIX))) {
            return false; // Targets a Polydium class.
        }
        if (polydiumLoaded) {
            for (String suffix : POLYDIUM_NON_VULKAN_CONFLICTING_SUFFIXES) {
                if (mixinClassName.endsWith(suffix)) {
                    return false;
                }
            }
            for (String suffix : POLYDIUM_ALWAYS_STANDDOWN_VULKAN_SUFFIXES) {
                if (mixinClassName.endsWith(suffix)) {
                    return false;
                }
            }
            if (mixinClassName.contains(".p2hiz.")) {
                return polydiumOccTakeover;
            }
            for (String suffix : POLYDIUM_MODE2_VULKAN_SUFFIXES) {
                if (mixinClassName.endsWith(suffix)) {
                    return polydiumMode2;
                }
            }
            // Allow the 3 bytecode-verified additive Vulkan/UMA/indirect mixins in both Mode 1 and
            // Mode 2; fail-safe stand down any unclassified .p2vk.* mixin and all 3 additive mixins
            // when coexistence is disabled or Polydium is unaudited.
            boolean isAdditiveVulkan = false;
            for (String suffix : POLYDIUM_ADDITIVE_VULKAN_SUFFIXES) {
                if (mixinClassName.endsWith(suffix)) {
                    isAdditiveVulkan = true;
                    break;
                }
            }
            if (isAdditiveVulkan) {
                if (!polydiumAdditive) {
                    return false;
                }
            } else if (mixinClassName.contains(".p2vk.")) {
                return false;
            }
        }
        if ((mixinClassName.endsWith(ENTITY_RENDERER_SUFFIX)
                || mixinClassName.endsWith(BLOCK_ENTITY_RENDER_DISPATCHER_SUFFIX))
                && isModLoaded.test(ENTITY_CULLING_MOD_ID)) {
            return false;
        }
        if (mixinClassName.endsWith(SINGLE_QUAD_PARTICLE_SUFFIX)
                && (isModLoaded.test(SGVULKANITE_MOD_ID)
                        || isModLoaded.test(PARTICLE_CORE_MOD_ID)
                        || isModLoaded.test(OVERFLOW_PARTICLES_MOD_ID))) {
            return false;
        }
        if (mixinClassName.endsWith(QUAD_PARTICLE_GROUP_SUFFIX)
                && isModLoaded.test(PARTICLE_CORE_MOD_ID)) {
            return false;
        }
        if (mixinClassName.contains(".particles.")) {
            if (isModLoaded.test(ASYNC_PARTICLES_MOD_ID)
                    || polydiumKeepParticles
                    || isModLoaded.test(SGVULKANITE_MOD_ID)) {
                return false;
            }
            return true;
        }
        if ((mixinClassName.endsWith(RENDER_TYPE_FEATURE_SUFFIX)
                || mixinClassName.endsWith(ENTITIES_RT_GROUP_SUFFIX)
                || mixinClassName.endsWith(ENTITIES_RT_SORT_SUFFIX))
                && (isModLoaded.test(IMMEDIATELY_FAST_MOD_ID) || isModLoaded.test(BLINDSPOT_MOD_ID))) {
            return false;
        }
        if (mixinClassName.endsWith(FONT_PREPARED_TEXT_CACHE_SUFFIX)
                && isModLoaded.test(TEKST_MOD_ID)) {
            return false;
        }
        if (mixinClassName.contains(".hudtext.")
                && (isModLoaded.test(GNETUM_MOD_ID) || isModLoaded.test(EXORDIUM_MOD_ID))) {
            for (String suffix : EXTERNAL_HUD_MOD_CONFLICTING_SUFFIXES) {
                if (mixinClassName.endsWith(suffix)) {
                    return false;
                }
            }
        }
        if (mixinClassName.contains(".p2signopt.")) {
            return !isModLoaded.test(SF_PLUS_MOD_ID)
                    && !isModLoaded.test(SIGNS_FASTER_MOD_ID);
        }
        if (mixinClassName.contains(".p2beopt.")) {
            return !isModLoaded.test(OBE_MOD_ID)
                    && !isModLoaded.test(BETTER_BLOCK_ENTITIES_MOD_ID)
                    && !isModLoaded.test(BBE_MOD_ID)
                    && !isModLoaded.test(ENHANCED_BLOCK_ENTITIES_MOD_ID)
                    && !isModLoaded.test(EBE_MOD_ID)
                    && !isModLoaded.test(EBE_RELOADED_MOD_ID)
                    && !isModLoaded.test(FASTCHEST_MOD_ID);
        }
        return true;
    }

    private static boolean isLinuxHost() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");
    }

    private static boolean isClassAlreadyLoaded(String className) {
        try {
            var service = MixinService.getService();
            var tracker = service != null ? service.getClassTracker() : null;
            return tracker != null && tracker.isClassLoaded(className);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Test-only hook allowing Mixin transformer integration tests to specify loaded mod IDs
     * without bootstrapping a full FabricLoader game environment.
     */
    public static void setModLoadedOverrideForTesting(Predicate<String> override) {
        modLoadedOverrideForTesting = override;
    }

    private static boolean isModLoadedSafe(String modId) {
        Predicate<String> override = modLoadedOverrideForTesting;
        if (override != null) {
            return override.test(modId);
        }
        try {
            FabricLoader loader = FabricLoader.getInstance();
            return loader != null && loader.isModLoaded(modId);
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}

    /**
     * Bytecode-verifies that a {@code gpudriven.*} mixin actually attached its required interface
     * and woven call sites for every required normal-pass {@code @Inject} / {@code @Redirect} hook
     * into {@code targetClass} (preventing silent partial wiring when a {@code require = 0}
     * injector misses a changed target signature).
     */
    public static boolean verifyGpuDrivenMixinApplied(String mixinClassName, ClassNode targetClass) {
        if (mixinClassName == null || targetClass == null) {
            return false;
        }
        int idx = mixinClassName.indexOf(".gpudriven.");
        if (idx < 0) {
            return false;
        }
        String suffix = mixinClassName.substring(idx);
        return switch (suffix) {
            case ".gpudriven.VulkanCommandEncoderGpuDrivenMixin" ->
                    hasInterface(targetClass, "org/aurora/borealium/gpudriven/VulkanCommandEncoderGpuDrivenAccess")
                    && hasHookCallSites(targetClass,
                            "gpudriven$recordSubmittedTimelineIndex",
                            "gpudriven$snapshotActiveAttachments",
                            "gpudriven$clearSnapshotOnSubmitRenderPass",
                            "gpudriven$clearSnapshotOnDestroy");
            case ".gpudriven.VulkanRenderPassGpuDrivenMixin" ->
                    hasInterface(targetClass, "org/aurora/borealium/gpudriven/GpuDrivenRenderPassAccess")
                    && hasHookCallSites(targetClass,
                            "gpudriven$initScissorState",
                            "gpudriven$trackEnableScissor",
                            "gpudriven$trackDisableScissor");
            case ".gpudriven.FrontendRenderPassGpuDrivenMixin" ->
                    hasInterface(targetClass, "org/aurora/borealium/gpudriven/GpuDrivenRenderPassAccess");
            case ".gpudriven.VulkanGpuTextureGpuDrivenMixin" ->
                    hasInterface(targetClass, "org/aurora/borealium/gpudriven/VulkanTextureGenAccess")
                    && hasHookCallSites(targetClass,
                            "gpudriven$onTextureClose",
                            "gpudriven$onTextureDestroy");
            case ".gpudriven.DefaultChunkRendererGpuDrivenMixin" ->
                    hasHookCallSites(targetClass,
                            "gpudriven$prepareHead",
                            "gpudriven$skipCpuOpaquePrepare",
                            "gpudriven$restoreOpaqueShouldDraw",
                            "gpudriven$renderIndirectCountPass",
                            "gpudriven$onDelete");
            case ".gpudriven.SodiumWorldRendererGpuDrivenMixin" ->
                    hasHookCallSites(targetClass,
                            "gpudriven$onSetupTerrain",
                            "gpudriven$onPrepareChunkRendering",
                            "gpudriven$onOpaqueLayerComplete",
                            "gpudriven$onUnloadLevel");
            case ".gpudriven.RenderRegionGpuDrivenMixin" ->
                    hasInterface(targetClass, "org/aurora/borealium/gpudriven/RegionSlotAccess")
                    && hasHookCallSites(targetClass,
                            "gpudriven$tagCreatedStorage",
                            "gpudriven$onRegionDelete");
            case ".gpudriven.RenderRegionManagerGpuDrivenMixin" ->
                    hasHookCallSites(targetClass,
                            "gpudriven$handoffPendingUploadMesh",
                            "gpudriven$clearPendingUploadMesh",
                            "gpudriven$onRegionManagerDelete");
            case ".gpudriven.SectionRenderDataStorageGpuDrivenMixin" ->
                    hasInterface(targetClass, "org/aurora/borealium/gpudriven/SectionStorageOwnerAccess")
                    && hasHookCallSites(targetClass,
                            "gpudriven$onSetVertexData",
                            "gpudriven$onRemoveData",
                            "gpudriven$onBufferResized",
                            "gpudriven$onVertexSegmentChanged",
                            "gpudriven$onDelete");
            case ".gpudriven.ChunkRenderListGpuDrivenMixin" ->
                    hasInterface(targetClass, "org/aurora/borealium/gpudriven/ChunkRenderListGpuDrivenAccess");
            case ".gpudriven.LevelRendererGpuDrivenMixin" ->
                    hasHookCallSites(targetClass, "gpudriven$onEndWorldRender");
            case ".gpudriven.BuiltSectionMeshPartsGpuDrivenMixin" ->
                    hasInterface(targetClass, "org/aurora/borealium/gpudriven/MeshBoundsAccess");
            default -> true;
        };
    }

    private static boolean hasInterface(ClassNode targetClass, String internalName) {
        return targetClass.interfaces != null && targetClass.interfaces.contains(internalName);
    }

    private static boolean hasHookCallSites(ClassNode targetClass, String... requiredHookSubstrings) {
        if (targetClass.methods == null || targetClass.methods.isEmpty()) {
            return false;
        }
        int needed = requiredHookSubstrings.length;
        boolean[] found = new boolean[needed];
        int remaining = needed;
        for (MethodNode method : targetClass.methods) {
            if (method == null || method.instructions == null) {
                continue;
            }
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof MethodInsnNode call && call.name != null) {
                    for (int i = 0; i < needed; i++) {
                        if (!found[i]
                                && call.name.contains(requiredHookSubstrings[i])
                                && (method.name == null || !method.name.contains(requiredHookSubstrings[i]))) {
                            found[i] = true;
                            if (--remaining == 0) {
                                return true;
                            }
                        }
                    }
                }
            }
        }
        return false;
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        if (mixinClassName == null) {
            return;
        }
        if (mixinClassName.contains(".t6.")) {
            BorealiumServices.markLegacyVulkanHiZMixinsApplied();
        } else if (mixinClassName.contains(".gpudriven.")
                && verifyGpuDrivenMixinApplied(mixinClassName, targetClass)) {
            GpuDrivenCaps.markMixinApplied(mixinClassName);
        }
    }
}
