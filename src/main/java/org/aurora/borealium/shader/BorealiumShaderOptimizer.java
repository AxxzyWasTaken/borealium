package org.aurora.borealium.shader;

import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import net.caffeinemc.mods.sodium.client.SodiumClientMod;
import net.caffeinemc.mods.sodium.client.gui.SodiumOptions;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.TextureFilteringMethod;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.client.renderer.oit.OitPipelineSet;
import net.minecraft.resources.Identifier;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.mixin.t2.PipelineCacheAccessor;
import org.aurora.borealium.mixin.t2.RenderSystemAccessor;
import org.aurora.borealium.renderopt.RegionTableConfig;
import org.aurora.borealium.renderopt.RenderOptConfig;
import org.aurora.borealium.shader2.ShaderPackCompatGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Coordinates Track 2 V3 Apple AGX3B TBDR shader specialization and {@code NO_FADE} HSR pipeline
 * splitting for Sodium terrain rendering, invalidating cached pipelines cleanly on config,
 * filter, fog-safety, or external shader-pack (Iris/Vitrail) transitions.
 */
public final class BorealiumShaderOptimizer {
    private static final Logger LOGGER = LoggerFactory.getLogger("Borealium/ShaderOpt");

    // Track 2 V3 specialization defines (BOREALIUM_EARLY_Z and terrain BOREALIUM_FP16_MATH removed)
    public static final String DEFINE_V3 = "BOREALIUM_V3";
    public static final String DEFINE_FADE_NONE = "BOREALIUM_FADE_NONE";
    public static final String DEFINE_FADE_BAYER = "BOREALIUM_FADE_BAYER";
    public static final String DEFINE_FADE_FOG = "BOREALIUM_FADE_FOG";
    public static final String DEFINE_SAMPLING_HW_FAST = "BOREALIUM_SAMPLING_HW_FAST";
    public static final String DEFINE_EXACT_NEAREST = "BOREALIUM_EXACT_NEAREST";
    public static final String DEFINE_USE_RGSS = "BOREALIUM_USE_RGSS";
    public static final String DEFINE_FOG_PER_VERTEX = "BOREALIUM_FOG_PER_VERTEX";
    public static final String DEFINE_FOG_DISABLED = "BOREALIUM_FOG_DISABLED";
    public static final String DEFINE_GREEDY_UNIFIED = "BOREALIUM_GREEDY_UNIFIED";
    public static final String DEFINE_VANILLA_ONLY = "BOREALIUM_VANILLA_ONLY";
    public static final String DEFINE_REGION_TABLE_UBO = "BOREALIUM_REGION_TABLE_UBO";
    public static final String DEFINE_GREEDY_TEXEL_UNPACK = "BOREALIUM_GREEDY_TEXEL_UNPACK";
    public static final String DEFINE_CUTOUT_RGB_COLOR = "BOREALIUM_CUTOUT_RGB_COLOR";
    public static final String DEFINE_GREEDY_VS_PREFLIP = "BOREALIUM_GREEDY_VS_PREFLIP";

    public static final String SYSPROP_TERRAIN_FOG_FADE_OPT = "borealium.terrainFogFadeOpt";
    public static final String SYSPROP_GREEDY_TEXEL_UNPACK = "borealium.greedyTexelUnpack";
    public static final String SYSPROP_GREEDY_VS_PREFLIP = "borealium.greedyVsPreFlip";
    public static final String SYSPROP_TERRAIN_FP16_COLOR_IO = "borealium.terrainFp16ColorIo";

    private static final boolean DEFAULT_PER_VERTEX_FOG_OPT_IN =
        Boolean.parseBoolean(System.getProperty("borealium.perVertexFog", "true"));
    private static final boolean DEFAULT_TERRAIN_FOG_FADE_OPT =
        Boolean.parseBoolean(System.getProperty(SYSPROP_TERRAIN_FOG_FADE_OPT, "true"));
    private static final boolean DEFAULT_GREEDY_TEXEL_UNPACK =
        Boolean.parseBoolean(System.getProperty(SYSPROP_GREEDY_TEXEL_UNPACK, "true"));
    private static final boolean DEFAULT_GREEDY_VS_PREFLIP =
        Boolean.parseBoolean(System.getProperty(SYSPROP_GREEDY_VS_PREFLIP, "true"));
    private static final boolean DEFAULT_TERRAIN_FP16_COLOR_IO =
        Boolean.parseBoolean(System.getProperty(SYSPROP_TERRAIN_FP16_COLOR_IO, "true"));

    private static final int SHADER_FEATURE_MASK =
        BorealiumServices.BIT_ENABLED
            | BorealiumServices.BIT_TBDR_SHADER_OPT
            | BorealiumServices.BIT_FAST_NEAREST
            | BorealiumServices.BIT_GREEDY_QUAD_MERGE
            | BorealiumServices.BIT_TERRAIN_SPIRV_OPT;

    private static final AtomicBoolean INVALIDATION_PENDING = new AtomicBoolean(false);
    private static final Map<RenderPipeline, RenderPipeline> NO_FADE_PIPELINES = new IdentityHashMap<>();
    private static final Map<RenderPipeline, RenderPipeline> SLIM_CUTOUT_PIPELINES = new IdentityHashMap<>();
    private static final Map<RenderPipeline, RenderPipeline> SLIM_NO_FADE_CUTOUT_PIPELINES = new IdentityHashMap<>();
    private static final ColorTargetState[] EMPTY_COLOR_TARGETS = new ColorTargetState[0];
    private static final VertexFormat[] EMPTY_VERTEX_FORMATS = new VertexFormat[0];

    private static final long SGVK_POLL_INTERVAL_MS = 50L;

    private static volatile int fastStateVersion = -1;
    private static volatile int lastAppliedKeyBits = -1;
    private static volatile int lastAppliedTerrainSpirvBit = -1;
    private static volatile Boolean sgVulkaniteOverrideForTest;
    private static volatile Boolean sgVulkaniteFadeActiveOverrideForTest;
    private static volatile Boolean greedyMeshingOverrideForTest;
    private static volatile Boolean perVertexFogOptInOverrideForTest;
    private static volatile Boolean terrainFogFadeOptOverrideForTest;
    private static volatile Boolean greedyTexelUnpackOverrideForTest;
    private static volatile Boolean greedyVsPreFlipOverrideForTest;
    private static volatile Boolean terrainFp16ColorIoOverrideForTest;
    private static volatile long sgvkNextPollMs;
    private static volatile boolean sgvkCachedFadeActive = true;
    private static int steadyPollCounter;
    private static volatile ShaderSpecializationKey lastAppliedKey;

    private static final class SgVulkaniteFadeProbe {
        private static final Method FADES_CHUNKS_METHOD;
        private static final Method CONFIG_METHOD;
        private static final Field ENABLED_FIELD;
        private static final Field BORDER_FADE_FIELD;

        static {
            Method fades = null;
            Method cfg = null;
            Field enabled = null;
            Field borderFade = null;
            try {
                Class<?> sgvkClass = Class.forName("mobius.sgvulkanite.SGVulkanite");
                try {
                    fades = sgvkClass.getMethod("fadesChunks");
                } catch (Throwable ignored) {
                }
                try {
                    cfg = sgvkClass.getMethod("config");
                    Class<?> cfgClass = Class.forName("mobius.sgvulkanite.SGVulkaniteConfig");
                    enabled = cfgClass.getField("enabled");
                    borderFade = cfgClass.getField("borderFade");
                } catch (Throwable ignored) {
                }
            } catch (Throwable ignored) {
            }
            FADES_CHUNKS_METHOD = fades;
            CONFIG_METHOD = cfg;
            ENABLED_FIELD = enabled;
            BORDER_FADE_FIELD = borderFade;
        }

        static boolean query() {
            try {
                if (FADES_CHUNKS_METHOD != null) {
                    return Boolean.TRUE.equals(FADES_CHUNKS_METHOD.invoke(null));
                }
                if (CONFIG_METHOD != null && ENABLED_FIELD != null) {
                    Object cfg = CONFIG_METHOD.invoke(null);
                    if (cfg == null) {
                        return false;
                    }
                    if (!ENABLED_FIELD.getBoolean(cfg)) {
                        return false;
                    }
                    return BORDER_FADE_FIELD == null || BORDER_FADE_FIELD.getBoolean(cfg);
                }
            } catch (Throwable ignored) {
            }
            return true;
        }
    }

    private static final class ModPresenceProbe {
        private static final boolean SGVULKANITE_LOADED;
        private static final boolean GREEDY_MESHING_LOADED;

        static {
            boolean sgvk = false;
            boolean greedy = false;
            try {
                FabricLoader loader = FabricLoader.getInstance();
                if (loader != null) {
                    sgvk = loader.isModLoaded(ModCompatMatrix.MOD_SGVULKANITE);
                    greedy = loader.isModLoaded(ModCompatMatrix.MOD_GREEDY_MESHING);
                }
            } catch (Throwable ignored) {
                sgvk = false;
                greedy = false;
            }
            SGVULKANITE_LOADED = sgvk;
            GREEDY_MESHING_LOADED = greedy;
        }
    }

    private BorealiumShaderOptimizer() {}

    /**
     * Marks cached Sodium terrain shader pipelines (including {@code NO_FADE} HSR twins) dirty
     * so they are cleanly rebuilt with updated specialization defines on the next chunk draw.
     */
    public static void invalidatePipelines() {
        INVALIDATION_PENDING.set(true);
    }

    /**
     * Returns {@code true} iff an external shader pack (Iris OR Vitrail) is currently active.
     */
    public static boolean isExternalShaderPackActive() {
        return ShaderPackCompatGuard.isExternalShaderPackActive();
    }

    /**
     * Kept for caller compatibility; delegates to the unified Iris + Vitrail guard.
     */
    public static boolean isIrisActive() {
        return isExternalShaderPackActive();
    }

    public static boolean isSgVulkaniteLoaded() {
        Boolean override = sgVulkaniteOverrideForTest;
        if (override != null) {
            return override;
        }
        return ModPresenceProbe.SGVULKANITE_LOADED || ModCompatMatrix.hasSgVulkaniteIfInitialized();
    }

    /**
     * Returns {@code true} iff SGVulkanite is both installed AND actively fading chunks
     * ({@code SGVulkanite.fadesChunks()} / {@code config().enabled && config().borderFade}).
     *
     * <p>When SGVulkanite is installed but disabled, its {@code ShaderSourceMixin} still injects
     * Bayer {@code discard;} into {@code block_layer_opaque.fsh}; returning {@code false} here
     * lets Borealium strip that dead {@code discard;} in a single pass with zero split overhead.</p>
     */
    public static boolean isSgVulkaniteFadeActive() {
        Boolean fadeOverride = sgVulkaniteFadeActiveOverrideForTest;
        if (fadeOverride != null) {
            return isSgVulkaniteLoaded() && fadeOverride;
        }
        Boolean loadedOverride = sgVulkaniteOverrideForTest;
        if (loadedOverride != null) {
            return loadedOverride;
        }
        if (!isSgVulkaniteLoaded()) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (now >= sgvkNextPollMs) {
            boolean active = SgVulkaniteFadeProbe.query();
            sgvkCachedFadeActive = active;
            sgvkNextPollMs = now + SGVK_POLL_INTERVAL_MS;
            return active;
        }
        return sgvkCachedFadeActive;
    }

    public static boolean isGreedyMeshingLoaded() {
        Boolean override = greedyMeshingOverrideForTest;
        if (override != null) {
            return override;
        }
        return ModPresenceProbe.GREEDY_MESHING_LOADED || ModCompatMatrix.hasGreedyMeshingIfInitialized();
    }

    public static boolean isPerVertexFogOptIn() {
        Boolean override = perVertexFogOptInOverrideForTest;
        return override != null ? override : DEFAULT_PER_VERTEX_FOG_OPT_IN;
    }

    /**
     * Master A/B toggle for Target #1B terrain fog/fade optimization ({@code FOG_PER_VERTEX} +
     * stock-Sodium settled {@code NO_FADE}), controlled via
     * {@code -Dborealium.terrainFogFadeOpt} (default {@code true}).
     */
    public static boolean isTerrainFogFadeOptEnabled() {
        Boolean override = terrainFogFadeOptOverrideForTest;
        return override != null ? override : DEFAULT_TERRAIN_FOG_FADE_OPT;
    }

    /**
     * Controls zero-extra-varying texel-space greedy UV packing/unpacking ({@code v_PackedOrigin}
     * integer texel origin + FP16 signed texel scale in {@code v_PackedMeta} under
     * {@code BOREALIUM_FADE_NONE}), gated by {@code -Dborealium.greedyTexelUnpack} (default
     * {@code true}; {@code false} restores the exact pre-Wave-7A V3 greedy unpack for A/B tests).
     */
    public static boolean isGreedyTexelUnpackEnabled() {
        Boolean override = greedyTexelUnpackOverrideForTest;
        return override != null ? override : DEFAULT_GREEDY_TEXEL_UNPACK;
    }

    /**
     * Controls vertex-shader pre-flipping of greedy local coordinates ({@code uvOrLocal} negated
     * on flipped face axes in VS, eliminating FS flip-sign unpack, {@code abs}, {@code max(-s, 0)},
     * and {@code unpackHalf2x16} in favor of zero-cost {@code uintBitsToFloat}), gated by
     * {@code -Dborealium.greedyVsPreFlip} (default {@code true}).
     */
    public static boolean isGreedyVsPreFlipEnabled() {
        Boolean override = greedyVsPreFlipOverrideForTest;
        return override != null ? override : DEFAULT_GREEDY_VS_PREFLIP;
    }

    /**
     * Controls {@code mediump} ({@code RelaxedPrecision}) terrain color/fog varyings
     * ({@code v_Color}, {@code v_FogFactor}) and non-OIT RT0 {@code mediump vec4 fragColor}
     * exports paired with FP16 {@code borealiumLightAndFog16}, gated by
     * {@code -Dborealium.terrainFp16ColorIo} (default {@code true}).
     */
    public static boolean isTerrainFp16ColorIoEnabled() {
        Boolean override = terrainFp16ColorIoOverrideForTest;
        return override != null ? override : DEFAULT_TERRAIN_FP16_COLOR_IO;
    }

    /**
     * Per-vertex fog is enabled by default (disable via {@code -Dborealium.terrainFogFadeOpt=false}
     * or {@code -Dborealium.perVertexFog=false}) and remains active ONLY when the current fog state
     * passes {@link TerrainFadeTracker#isPerVertexFogSafe()}.
     */
    public static boolean isPerVertexFogActive() {
        return isTerrainFogFadeOptEnabled()
            && isPerVertexFogOptIn()
            && TerrainFadeTracker.isPerVertexFogSafe();
    }

    /**
     * True iff the Track 2 V3 TBDR HSR {@code NO_FADE} SOLID terrain split should run.
     *
     * <p>Remains active alongside companion terrain patches (such as Polydium lobby-reveal) via
     * surgical {@code SGVK_FS_BAYER_BLOCK} stripping unless an unstrippable non-cutout
     * {@code discard;} remains ({@link BorealiumShaderTransformer#isCompanionNoFadeBlocked()}).
     * Automatically disabled when SGVulkanite is absent or installed-but-OFF (single-pass HSR),
     * when Borealium/Track 2 is disabled, or when Iris/Vitrail has an active shader pack.</p>
     */
    public static boolean isNoFadeSplitActive() {
        return BorealiumServices.hasFeature(BorealiumServices.BIT_TBDR_SHADER_OPT)
            && isSgVulkaniteFadeActive()
            && !isExternalShaderPackActive()
            && !BorealiumShaderTransformer.isCompanionNoFadeBlocked();
    }

    /**
     * True iff stock Sodium (non-SGVulkanite) settled chunks should be routed to the
     * {@code BOREALIUM_FADE_NONE} companion pipeline inside {@code DefaultChunkRendererOptMixin},
     * eliminating {@code texelFetch(u_SectionTimeInfo)}, {@code v_fadeFactor} varying traffic, and
     * per-pixel fade math on settled chunks while keeping fading chunks smooth.
     */
    public static boolean isStockNoFadeRoutingActive() {
        return BorealiumServices.hasFeature(BorealiumServices.BIT_TBDR_SHADER_OPT)
            && isTerrainFogFadeOptEnabled()
            && !isSgVulkaniteFadeActive()
            && !isExternalShaderPackActive()
            && !BorealiumShaderTransformer.isCompanionTerrainPatchDetected();
    }

    /**
     * True iff clean (zero greedy vertices, 100% opaque vertex alpha) {@code CUTOUT} regions
     * should be routed to a slim {@code BOREALIUM_VANILLA_ONLY + BOREALIUM_CUTOUT_RGB_COLOR}
     * companion pipeline (dropping greedy unpack, 2nd texture fetch, derivatives, and
     * {@code v_Color.a} varying traffic).
     */
    public static boolean isSplitNonGreedyCutoutActive() {
        return BorealiumServices.hasFeature(BorealiumServices.BIT_TBDR_SHADER_OPT)
            && RenderOptConfig.isSplitNonGreedyCutoutEnabled()
            && !isExternalShaderPackActive()
            && !BorealiumShaderTransformer.isCompanionTerrainPatchDetected();
    }

    private static boolean isDirectFadeDisabledActive() {
        return isTerrainFogFadeOptEnabled()
            && !isSgVulkaniteFadeActive()
            && TerrainFadeTracker.isFadeDisabled();
    }

    public static ShaderSpecializationKey captureSpecializationKey() {
        return ShaderSpecializationKey.from(
            BorealiumServices.config(),
            isSodiumPixelFilteringNearest(),
            isMinecraftRgssActive(),
            isExternalShaderPackActive() || BorealiumShaderTransformer.isCompanionTerrainPatchDetected(),
            isSgVulkaniteFadeActive(),
            isGreedyMeshingLoaded(),
            isPerVertexFogActive(),
            false,
            isDirectFadeDisabledActive()
        );
    }

    public static List<String> getExtraShaderConstants(TerrainRenderPass pass) {
        return getExtraShaderConstants(pass, false);
    }

    public static List<String> getExtraShaderConstants(TerrainRenderPass pass, boolean isOit) {
        if (pass == null) {
            return List.of();
        }
        ShaderSpecializationKey.PassKind passKind = ShaderSpecializationKey.PassKind.of(
            pass.isTranslucent(),
            pass.supportsFragmentDiscard(),
            isOit
        );
        if (BorealiumShaderTransformer.isCompanionTerrainPatchDetected()) {
            // Companion terrain patch (e.g. Polydium lobby-reveal) stands down full V3, but when
            // SGVulkanite is installed-but-OFF we still tag SOLID with DEFINE_FADE_NONE so the
            // surgical companion transformer strips SGVulkanite's dead Bayer discard in one pass.
            if (passKind == ShaderSpecializationKey.PassKind.SOLID
                && BorealiumServices.hasFeature(BorealiumServices.BIT_TBDR_SHADER_OPT)
                && !isExternalShaderPackActive()
                && !BorealiumShaderTransformer.isCompanionNoFadeBlocked()
                && isSgVulkaniteLoaded()
                && !isSgVulkaniteFadeActive()) {
                return List.of(DEFINE_FADE_NONE);
            }
            return List.of();
        }
        ShaderSpecializationKey key = captureSpecializationKey();
        List<String> defines = key.shaderDefinesForPass(passKind);
        if (!defines.isEmpty() && RegionTableConfig.isActiveForPipeline()) {
            List<String> withRegionTable = new ArrayList<>(defines.size() + 1);
            withRegionTable.addAll(defines);
            withRegionTable.add(DEFINE_REGION_TABLE_UBO);
            return List.copyOf(withRegionTable);
        }
        return defines;
    }

    /**
     * Returns (and lazily builds) the discard-free {@code BOREALIUM_FADE_NONE} companion pipeline
     * matching {@code basePipeline}, restoring full Apple TBDR HSR ({@code AGX_PASS_TYPE_OPAQUE})
     * for settled solid chunks.
     */
    public static RenderPipeline getOrCreateNoFadePipeline(RenderPipeline basePipeline) {
        if (basePipeline == null || (!isNoFadeSplitActive() && !isStockNoFadeRoutingActive())) {
            return null;
        }
        RenderPipeline cached = NO_FADE_PIPELINES.get(basePipeline);
        if (cached != null) {
            return cached;
        }
        RenderPipeline built = buildNoFadeVariant(basePipeline);
        if (built != null) {
            NO_FADE_PIPELINES.put(basePipeline, built);
        }
        return built;
    }

    /**
     * Returns {@code true} iff {@code pipeline} was specialized with {@link #DEFINE_FADE_NONE}
     * and neither {@link #DEFINE_FADE_BAYER} nor {@link #DEFINE_FADE_FOG}, meaning its shader
     * never reads {@code u_CurrentTime} / region elapsed milliseconds.
     */
    public static boolean isNoFadePipeline(RenderPipeline pipeline) {
        if (pipeline == null) {
            return false;
        }
        ShaderDefines defines = pipeline.getShaderDefines();
        return defines != null
            && defines.flags().contains(DEFINE_FADE_NONE)
            && !defines.flags().contains(DEFINE_FADE_BAYER)
            && !defines.flags().contains(DEFINE_FADE_FOG);
    }

    /**
     * Returns {@code true} iff {@code pipeline} is already specialized as a slim non-greedy
     * {@code CUTOUT} pipeline ({@link #DEFINE_VANILLA_ONLY} + {@link #DEFINE_CUTOUT_RGB_COLOR},
     * without {@link #DEFINE_GREEDY_UNIFIED}).
     */
    public static boolean isSlimCutoutPipeline(RenderPipeline pipeline) {
        if (pipeline == null) {
            return false;
        }
        ShaderDefines defines = pipeline.getShaderDefines();
        return defines != null
            && defines.flags().contains(DEFINE_VANILLA_ONLY)
            && defines.flags().contains(DEFINE_CUTOUT_RGB_COLOR)
            && !defines.flags().contains(DEFINE_GREEDY_UNIFIED);
    }

    /**
     * Returns (and lazily builds) the slim non-greedy {@code CUTOUT} companion pipeline matching
     * {@code basePipeline}. When {@code stripFade} is {@code true}, also replaces
     * {@link #DEFINE_FADE_BAYER}/{@link #DEFINE_FADE_FOG} with {@link #DEFINE_FADE_NONE} so
     * settled non-greedy {@code CUTOUT} regions get both wins in a single pipeline.
     */
    public static RenderPipeline getOrCreateSlimCutoutPipeline(RenderPipeline basePipeline, boolean stripFade) {
        if (basePipeline == null || !isSplitNonGreedyCutoutActive()) {
            return null;
        }
        boolean effectiveStripFade = stripFade
            && (isNoFadeSplitActive() || isStockNoFadeRoutingActive() || isNoFadePipeline(basePipeline));
        Map<RenderPipeline, RenderPipeline> cache = effectiveStripFade
            ? SLIM_NO_FADE_CUTOUT_PIPELINES
            : SLIM_CUTOUT_PIPELINES;
        RenderPipeline cached = cache.get(basePipeline);
        if (cached != null) {
            return cached;
        }
        RenderPipeline built = buildSlimCutoutVariant(basePipeline, effectiveStripFade);
        if (built != null) {
            cache.put(basePipeline, built);
        }
        return built;
    }

    /**
     * Clones any non-OIT Sodium {@code ALPHA_CUTOUT} {@link RenderPipeline} into a slim companion
     * pipeline with {@link #DEFINE_VANILLA_ONLY} and {@link #DEFINE_CUTOUT_RGB_COLOR} (stripping
     * {@link #DEFINE_GREEDY_UNIFIED} and, when {@code stripFade} is {@code true}, also replacing
     * {@link #DEFINE_FADE_BAYER}/{@link #DEFINE_FADE_FOG} with {@link #DEFINE_FADE_NONE}).
     */
    public static RenderPipeline buildSlimCutoutVariant(RenderPipeline base, boolean stripFade) {
        if (base == null) {
            return null;
        }
        ShaderDefines baseDefines = base.getShaderDefines();
        if (!hasDefine(baseDefines, "ALPHA_CUTOUT")
            || hasDefine(baseDefines, "OIT")
            || hasDefine(baseDefines, "OIT_ALPHA_ONLY")
            || hasDefine(baseDefines, "OIT_ACCUMULATE")) {
            return null;
        }
        if (isSlimCutoutPipeline(base) && (!stripFade || isNoFadePipeline(base))) {
            return null;
        }
        String suffix = stripFade ? "_borealium_slim_cutout_nofade" : "_borealium_slim_cutout";
        RenderPipeline.Builder builder = cloneBasePipelineBuilder(base, suffix);

        ShaderDefines.Builder definesBuilder = ShaderDefines.builder()
            .define(DEFINE_V3)
            .define(DEFINE_VANILLA_ONLY)
            .define(DEFINE_CUTOUT_RGB_COLOR);
        if (stripFade) {
            definesBuilder.define(DEFINE_FADE_NONE);
        }
        if (baseDefines != null) {
            for (String flag : baseDefines.flags()) {
                if (DEFINE_GREEDY_UNIFIED.equals(flag)
                    || DEFINE_VANILLA_ONLY.equals(flag)
                    || DEFINE_CUTOUT_RGB_COLOR.equals(flag)
                    || DEFINE_V3.equals(flag)) {
                    continue;
                }
                if (stripFade
                    && (DEFINE_FADE_BAYER.equals(flag)
                        || DEFINE_FADE_FOG.equals(flag)
                        || DEFINE_FADE_NONE.equals(flag))) {
                    continue;
                }
                definesBuilder.define(flag);
            }
            for (Map.Entry<String, String> entry : baseDefines.values().entrySet()) {
                definesBuilder.define(entry.getKey(), entry.getValue());
            }
        }
        builder.withSnippet(new RenderPipeline.Snippet(
            Map.of(),
            Optional.of(definesBuilder.build()),
            Optional.empty(),
            EMPTY_COLOR_TARGETS,
            0,
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            EMPTY_VERTEX_FORMATS,
            Optional.empty(),
            0
        ));
        return builder.build();
    }

    private static boolean hasDefine(ShaderDefines defines, String name) {
        return defines != null
            && (defines.flags().contains(name) || defines.values().containsKey(name));
    }

    private static RenderPipeline.Builder cloneBasePipelineBuilder(RenderPipeline base, String locationSuffix) {
        RenderPipeline.Builder builder = RenderPipeline.builder();
        Identifier loc = base.getLocation();
        builder.withLocation(
            Identifier.fromNamespaceAndPath(loc.getNamespace(), loc.getPath() + locationSuffix)
        );

        Map<ShaderType, Identifier> shaders = base.getShaders();
        Identifier vert = shaders.get(ShaderType.VERTEX);
        Identifier frag = shaders.get(ShaderType.FRAGMENT);
        if (vert != null) {
            builder.withVertexShader(vert);
        }
        if (frag != null) {
            builder.withFragmentShader(frag);
        }

        for (BindGroupLayout layout : base.getBindGroupLayouts()) {
            builder.withBindGroupLayout(layout);
        }

        List<ColorTargetState> colorTargets = base.getColorTargetStates();
        for (int i = 0; i < colorTargets.size(); i++) {
            ColorTargetState state = colorTargets.get(i);
            if (state != null) {
                builder.withColorTargetState(i, state);
            } else {
                builder.withUnusedColorTargetState(i);
            }
        }

        if (base.getDepthStencilState() != null) {
            builder.withDepthStencilState(base.getDepthStencilState());
        }
        if (base.getPolygonMode() != null) {
            builder.withPolygonMode(base.getPolygonMode());
        }
        builder.withCull(base.isCull());

        List<VertexFormat> bindings = base.getVertexFormatBindings();
        for (int i = 0; i < bindings.size(); i++) {
            VertexFormat vf = bindings.get(i);
            if (vf != null) {
                builder.withVertexBinding(i, vf);
            }
        }

        if (base.getPrimitiveTopology() != null) {
            builder.withPrimitiveTopology(base.getPrimitiveTopology());
        }
        builder.withPushConstantSize(base.pushConstantSize());
        return builder;
    }

    /**
     * Clones any Sodium terrain {@link RenderPipeline} into an identical companion pipeline with
     * {@link #DEFINE_FADE_NONE} replacing {@link #DEFINE_FADE_BAYER} / {@link #DEFINE_FADE_FOG}.
     * Pure RenderPearl API — works identically on Sodium 0.9.2 and 0.9.4+.
     */
    public static RenderPipeline buildNoFadeVariant(RenderPipeline base) {
        if (base == null) {
            return null;
        }
        if (isNoFadePipeline(base)) {
            return null;
        }
        ShaderDefines baseDefines = base.getShaderDefines();
        RenderPipeline.Builder builder = cloneBasePipelineBuilder(base, "_borealium_nofade");

        boolean companionMode = BorealiumShaderTransformer.isCompanionTerrainPatchDetected();
        ShaderDefines.Builder definesBuilder = ShaderDefines.builder()
            .define(DEFINE_FADE_NONE);
        if (!companionMode) {
            definesBuilder.define(DEFINE_V3);
        } else if (isSodiumPixelFilteringNearest()
            && !isMinecraftRgssActive()
            && ShaderSpecializationKey.isEffectiveFastNearest(BorealiumServices.config())) {
            definesBuilder.define(DEFINE_SAMPLING_HW_FAST);
        }
        if (baseDefines != null) {
            for (String flag : baseDefines.flags()) {
                if (DEFINE_FADE_BAYER.equals(flag) || DEFINE_FADE_FOG.equals(flag)
                    || DEFINE_FADE_NONE.equals(flag) || DEFINE_V3.equals(flag)) {
                    continue;
                }
                if (companionMode && DEFINE_SAMPLING_HW_FAST.equals(flag)) {
                    continue;
                }
                definesBuilder.define(flag);
            }
            for (Map.Entry<String, String> entry : baseDefines.values().entrySet()) {
                definesBuilder.define(entry.getKey(), entry.getValue());
            }
        }
        builder.withSnippet(new RenderPipeline.Snippet(
            Map.of(),
            Optional.of(definesBuilder.build()),
            Optional.empty(),
            EMPTY_COLOR_TARGETS,
            0,
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            EMPTY_VERTEX_FORMATS,
            Optional.empty(),
            0
        ));
        return builder.build();
    }

    /**
     * Evicts all cached {@code NO_FADE} companion pipelines (e.g. when Sodium clears its own
     * {@code programs} map on compilation parameter changes).
     */
    public static void clearNoFadePipelines() {
        if (NO_FADE_PIPELINES.isEmpty()
            && SLIM_CUTOUT_PIPELINES.isEmpty()
            && SLIM_NO_FADE_CUTOUT_PIPELINES.isEmpty()) {
            return;
        }
        List<RenderPipeline> evicted = new ArrayList<>(
            NO_FADE_PIPELINES.size() + SLIM_CUTOUT_PIPELINES.size() + SLIM_NO_FADE_CUTOUT_PIPELINES.size()
        );
        evicted.addAll(NO_FADE_PIPELINES.values());
        evicted.addAll(SLIM_CUTOUT_PIPELINES.values());
        evicted.addAll(SLIM_NO_FADE_CUTOUT_PIPELINES.values());
        NO_FADE_PIPELINES.clear();
        SLIM_CUTOUT_PIPELINES.clear();
        SLIM_NO_FADE_CUTOUT_PIPELINES.clear();
        evictFromRenderSystemCaches(evicted);
    }

    private static int captureSpecializationKeyBits(int featureBits, boolean externalPackActive) {
        int terrainSpirvBit = ((featureBits & BorealiumServices.BIT_TERRAIN_SPIRV_OPT) != 0) ? (1 << 12) : 0;
        boolean companionPatch = BorealiumShaderTransformer.isCompanionTerrainPatchDetected();
        boolean companionBlocked = BorealiumShaderTransformer.isCompanionNoFadeBlocked();
        boolean sgvkActive = isSgVulkaniteFadeActive();
        if ((featureBits & BorealiumServices.BIT_TBDR_SHADER_OPT) == 0 || externalPackActive) {
            return (externalPackActive ? (1 << 8) : 0) | terrainSpirvBit;
        }
        if (companionPatch) {
            int bits = (1 << 9) | terrainSpirvBit;
            if (companionBlocked) bits |= (1 << 10);
            if (sgvkActive) bits |= (1 << 1);
            if (isSgVulkaniteLoaded()) bits |= (1 << 11);
            return bits;
        }
        boolean pixelNearest = isSodiumPixelFilteringNearest();
        boolean mcRgss = isMinecraftRgssActive();
        boolean greedyMod = isGreedyMeshingLoaded();
        boolean greedyNative = (featureBits & BorealiumServices.BIT_GREEDY_QUAD_MERGE) != 0;
        boolean pvFog = isPerVertexFogActive();
        boolean fadeDisabled = isDirectFadeDisabledActive();
        boolean regionTable = RegionTableConfig.isActiveForPipeline();

        int bits = 1 | terrainSpirvBit; // active
        if (sgvkActive) bits |= (1 << 1);
        if (mcRgss) {
            bits |= (1 << 2);
        } else if (pixelNearest && ShaderSpecializationKey.isEffectiveFastNearest(BorealiumServices.config())) {
            bits |= (1 << 3);
        } else {
            bits |= (1 << 4);
        }
        if (greedyMod) bits |= (1 << 5);
        if (pvFog) bits |= (1 << 6);
        if (fadeDisabled) bits |= (1 << 7);
        if (regionTable) bits |= (1 << 13);
        if (isGreedyTexelUnpackEnabled()) bits |= (1 << 14);
        if (isTerrainFp16ColorIoEnabled()) bits |= (1 << 15);
        if (greedyNative) bits |= (1 << 16);
        if (isGreedyVsPreFlipEnabled()) bits |= (1 << 17);
        return bits;
    }

    private static int computeFastState() {
        int bits = BorealiumServices.featureBits & SHADER_FEATURE_MASK;
        return bits
            | (isGreedyVsPreFlipEnabled() ? (1 << 19) : 0)
            | (isTerrainFp16ColorIoEnabled() ? (1 << 21) : 0)
            | (isGreedyTexelUnpackEnabled() ? (1 << 22) : 0)
            | (RegionTableConfig.isActiveForPipeline() ? (1 << 23) : 0)
            | (isDirectFadeDisabledActive() ? (1 << 24) : 0)
            | (isSgVulkaniteFadeActive() ? (1 << 25) : 0)
            | (BorealiumShaderTransformer.isCompanionNoFadeBlocked() ? (1 << 26) : 0)
            | (BorealiumShaderTransformer.isCompanionTerrainPatchDetected() ? (1 << 27) : 0)
            | (isPerVertexFogActive() ? (1 << 28) : 0)
            | (isExternalShaderPackActive() ? (1 << 29) : 0)
            | (INVALIDATION_PENDING.get() ? (1 << 30) : 0);
    }

    /**
     * Checks on the render thread whether specialization inputs changed (or an explicit
     * invalidation was requested) and purges stale Sodium terrain pipelines (including
     * {@code NO_FADE} HSR twins) cleanly.
     */
    public static void ensureUpToDate(
        Map<TerrainRenderPass, RenderPipeline> programs,
        Map<TerrainRenderPass, OitPipelineSet> oitPrograms
    ) {
        if (fastStateVersion == computeFastState() && ((++steadyPollCounter & 63) != 0)) {
            return;
        }
        ensureUpToDateSlow(programs, oitPrograms);
    }

    private static void ensureUpToDateSlow(
        Map<TerrainRenderPass, RenderPipeline> programs,
        Map<TerrainRenderPass, OitPipelineSet> oitPrograms
    ) {
        int featureBits = BorealiumServices.featureBits;
        boolean externalPack = isExternalShaderPackActive();
        int cleanFastState = (featureBits & SHADER_FEATURE_MASK)
            | (isGreedyVsPreFlipEnabled() ? (1 << 19) : 0)
            | (isTerrainFp16ColorIoEnabled() ? (1 << 21) : 0)
            | (isGreedyTexelUnpackEnabled() ? (1 << 22) : 0)
            | (RegionTableConfig.isActiveForPipeline() ? (1 << 23) : 0)
            | (isDirectFadeDisabledActive() ? (1 << 24) : 0)
            | (isSgVulkaniteFadeActive() ? (1 << 25) : 0)
            | (BorealiumShaderTransformer.isCompanionNoFadeBlocked() ? (1 << 26) : 0)
            | (BorealiumShaderTransformer.isCompanionTerrainPatchDetected() ? (1 << 27) : 0)
            | (isPerVertexFogActive() ? (1 << 28) : 0)
            | (externalPack ? (1 << 29) : 0);

        int currentBits = captureSpecializationKeyBits(featureBits, externalPack);
        if (!INVALIDATION_PENDING.get() && currentBits == lastAppliedKeyBits) {
            fastStateVersion = cleanFastState;
            return;
        }

        boolean requested = INVALIDATION_PENDING.getAndSet(false);
        ShaderSpecializationKey currentKey = captureSpecializationKey();
        ShaderSpecializationKey previousKey = lastAppliedKey;
        int terrainSpirvBit = featureBits & BorealiumServices.BIT_TERRAIN_SPIRV_OPT;
        boolean terrainSpirvChanged = lastAppliedTerrainSpirvBit != -1 && lastAppliedTerrainSpirvBit != terrainSpirvBit;
        boolean keyBitsChanged = lastAppliedKeyBits != -1 && lastAppliedKeyBits != currentBits;

        fastStateVersion = cleanFastState;
        if (!requested && !terrainSpirvChanged && !keyBitsChanged && currentKey.equals(previousKey)) {
            lastAppliedKeyBits = currentBits;
            lastAppliedTerrainSpirvBit = terrainSpirvBit;
            return;
        }

        lastAppliedKey = currentKey;
        lastAppliedKeyBits = currentBits;
        lastAppliedTerrainSpirvBit = terrainSpirvBit;
        if (previousKey == null
            && programs.isEmpty()
            && oitPrograms.isEmpty()
            && NO_FADE_PIPELINES.isEmpty()
            && SLIM_CUTOUT_PIPELINES.isEmpty()
            && SLIM_NO_FADE_CUTOUT_PIPELINES.isEmpty()) {
            return;
        }

        List<RenderPipeline> evicted = new ArrayList<>();
        if (!programs.isEmpty()) {
            evicted.addAll(programs.values());
            programs.clear();
        }
        if (!NO_FADE_PIPELINES.isEmpty()) {
            evicted.addAll(NO_FADE_PIPELINES.values());
            NO_FADE_PIPELINES.clear();
        }
        if (!SLIM_CUTOUT_PIPELINES.isEmpty()) {
            evicted.addAll(SLIM_CUTOUT_PIPELINES.values());
            SLIM_CUTOUT_PIPELINES.clear();
        }
        if (!SLIM_NO_FADE_CUTOUT_PIPELINES.isEmpty()) {
            evicted.addAll(SLIM_NO_FADE_CUTOUT_PIPELINES.values());
            SLIM_NO_FADE_CUTOUT_PIPELINES.clear();
        }
        if (!oitPrograms.isEmpty()) {
            for (OitPipelineSet set : oitPrograms.values()) {
                if (set != null) {
                    evicted.add(set.depthBoundsPipeline());
                    evicted.add(set.transmittancePipeline());
                    evicted.add(set.accumulatePipeline());
                }
            }
            oitPrograms.clear();
        }

        if (!evicted.isEmpty()) {
            evictFromRenderSystemCaches(evicted);
            LOGGER.debug(
                "Invalidated {} Sodium terrain shader pipelines (key={})",
                evicted.size(),
                currentKey
            );
        }
    }

    private static void evictFromRenderSystemCaches(List<RenderPipeline> pipelines) {
        try {
            if (!RenderSystem.isOnRenderThread()) {
                return;
            }
            evictFromCache(RenderSystemAccessor.borealium$getCurrentPipelineCache(), pipelines);
            evictFromCache(RenderSystemAccessor.borealium$getFallbackPipelineCache(), pipelines);
        } catch (Throwable t) {
            LOGGER.debug("Skipping RenderSystem pipeline cache eviction", t);
        }
    }

    private static void evictFromCache(PipelineCache pipelineCache, List<RenderPipeline> pipelines) {
        if (pipelineCache == null) {
            return;
        }
        Map<RenderPipeline, CompiledRenderPipeline> map =
            ((PipelineCacheAccessor) pipelineCache).borealium$getCache();
        for (RenderPipeline pipeline : pipelines) {
            if (pipeline == null) {
                continue;
            }
            CompiledRenderPipeline compiled = map.remove(pipeline);
            if (compiled != null && !compiled.isClosed()) {
                try {
                    compiled.close();
                } catch (Throwable t) {
                    LOGGER.debug("Ignoring error closing evicted compiled pipeline", t);
                }
            }
        }
    }

    private static boolean isSodiumPixelFilteringNearest() {
        try {
            SodiumOptions options = SodiumClientMod.options();
            if (options != null && options.quality != null && options.quality.pixelFilteringMode != null) {
                return options.quality.pixelFilteringMode == FilterMode.NEAREST;
            }
        } catch (Throwable ignored) {
        }
        return true;
    }

    private static boolean isMinecraftRgssActive() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.options != null) {
                return mc.options.textureFiltering().get() == TextureFilteringMethod.RGSS;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // Package-private test helpers
    static void setSgVulkaniteForTesting(Boolean loadedOverride) {
        sgVulkaniteOverrideForTest = loadedOverride;
        fastStateVersion = -1;
    }

    static void setSgVulkaniteFadeActiveForTesting(Boolean activeOverride) {
        sgVulkaniteFadeActiveOverrideForTest = activeOverride;
        fastStateVersion = -1;
    }

    static void setGreedyMeshingForTesting(Boolean loadedOverride) {
        greedyMeshingOverrideForTest = loadedOverride;
        fastStateVersion = -1;
    }

    static void setPerVertexFogOptInForTesting(Boolean optInOverride) {
        perVertexFogOptInOverrideForTest = optInOverride;
        fastStateVersion = -1;
    }

    public static void setTerrainFogFadeOptForTesting(Boolean enabledOverride) {
        terrainFogFadeOptOverrideForTest = enabledOverride;
        fastStateVersion = -1;
    }

    public static void setGreedyTexelUnpackForTesting(Boolean enabledOverride) {
        greedyTexelUnpackOverrideForTest = enabledOverride;
        fastStateVersion = -1;
    }

    public static void setGreedyVsPreFlipForTesting(Boolean enabledOverride) {
        greedyVsPreFlipOverrideForTest = enabledOverride;
        fastStateVersion = -1;
    }

    public static void setTerrainFp16ColorIoForTesting(Boolean enabledOverride) {
        terrainFp16ColorIoOverrideForTest = enabledOverride;
        fastStateVersion = -1;
    }

    static int cachedNoFadePipelineCountForTesting() {
        return NO_FADE_PIPELINES.size();
    }

    static int cachedSlimCutoutPipelineCountForTesting() {
        return SLIM_CUTOUT_PIPELINES.size() + SLIM_NO_FADE_CUTOUT_PIPELINES.size();
    }

    static void resetForTesting() {
        lastAppliedKey = null;
        lastAppliedKeyBits = -1;
        lastAppliedTerrainSpirvBit = -1;
        fastStateVersion = -1;
        sgVulkaniteOverrideForTest = null;
        sgVulkaniteFadeActiveOverrideForTest = null;
        greedyMeshingOverrideForTest = null;
        perVertexFogOptInOverrideForTest = null;
        terrainFogFadeOptOverrideForTest = null;
        greedyTexelUnpackOverrideForTest = null;
        greedyVsPreFlipOverrideForTest = null;
        terrainFp16ColorIoOverrideForTest = null;
        sgvkNextPollMs = 0L;
        sgvkCachedFadeActive = true;
        steadyPollCounter = 0;
        INVALIDATION_PENDING.set(false);
        NO_FADE_PIPELINES.clear();
        SLIM_CUTOUT_PIPELINES.clear();
        SLIM_NO_FADE_CUTOUT_PIPELINES.clear();
        TerrainFadeTracker.clearAll();
        CutoutGreedyTracker.clearAll();
        RegionTableConfig.resetForTesting();
        BorealiumShaderTransformer.resetCompanionPatchDetectionForTesting();
    }
}
