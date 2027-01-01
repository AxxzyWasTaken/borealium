package org.aurora.borealium.shader2;

import com.mojang.renderpearl.api.pipeline.BlendEquation;
import com.mojang.renderpearl.api.pipeline.BlendFactor;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.BlendOp;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;
import org.aurora.borealium.api.BorealiumServices;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.ShadercIncludeResult;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Coordinates Wave 2F1 shader rewrites across paired VS+FS pipeline builds, OIT {@code #include}
 * resolution, deterministic cache-key stamping ({@code BOREALIUM_CACHE_V1_<hex>}), and SPIR-V disk
 * cache key computation.
 *
 * <p>Guarantees that:
 * <ul>
 *   <li>All GLSL transforms toggle cleanly off when {@code !BorealiumServices.isActive()} or when
 *       Iris or Vitrail has an active shader pack.</li>
 *   <li>Paired VS+FS varying-packing transforms run strictly in lockstep and ONLY when BOTH stages
 *       of the active {@link RenderPipeline} match unmodified vanilla MC 26.3 SHA-256 hashes
 *       (including under Polydium: any Polydium-modified instancing shader fails the SHA-256 check
 *       and is skipped untouched).</li>
 *   <li>GUI discard stripping runs ONLY when depth writes are disabled AND every written color
 *       target uses a mathematically zero-alpha no-op blend equation.</li>
 *   <li>Downstream SPIR-V caches (including Polydium's {@code MixinSpirvCache}) see a deterministic
 *       {@code BOREALIUM_CACHE_V1_<hex>} define encoding active Borealium shader flags so warm
 *       caches never serve stale untransformed/{@code -O0}/{@code gl_FragDepth}-poisoned SPIR-V
 *       and A/B toggles never poison each other.</li>
 * </ul>
 */
public final class Shader2PipelineCoordinator {
    /** Prefix of the deterministic no-op preprocessor stamp appended to {@link ShaderDefines}. */
    public static final String CACHE_STAMP_PREFIX = "BOREALIUM_CACHE_V1_";

    public static final int STAMP_BIT_ENABLED = 1 << 0;
    public static final int STAMP_BIT_SHADERC_OPT = 1 << 1;
    public static final int STAMP_BIT_EXPLICIT_DEPTH_SUPPRESSED = 1 << 2;
    public static final int STAMP_BIT_FP16 = 1 << 3;
    public static final int STAMP_BIT_OIT_OPT = 1 << 4;
    public static final int STAMP_BIT_PAIRED_VARYING = 1 << 5;
    public static final int STAMP_BIT_GUI_DISCARD_STRIP = 1 << 6;
    public static final int STAMP_BIT_ENTITY_COLOR_PREMUL = 1 << 7;
    public static final int STAMP_BIT_TERRAIN_SPIRV_OPT = 1 << 8;
    public static final int STAMP_BIT_TERRAIN_SPIRV_CLI = 1 << 9;
    public static final int STAMP_BIT_SHARED_INCLUDE_OPT = 1 << 10;
    public static final int STAMP_BIT_TERRAIN_FP16 = 1 << 11;
    public static final int STAMP_BIT_GREEDY_TEXEL_UNPACK = 1 << 12;
    public static final int STAMP_BIT_TERRAIN_FP16_COLOR_IO = 1 << 13;
    public static final int STAMP_BIT_GREEDY_VS_PREFLIP = 1 << 14;

    private static final ThreadLocal<ArrayDeque<PairedPipelineContext>> PIPELINE_STACK =
        ThreadLocal.withInitial(ArrayDeque::new);

    public record PairedPipelineContext(
        String pairedShaderId,
        boolean pairedVaryingEligible,
        String guiDiscardShaderId,
        boolean guiDiscardStripEligible
    ) {
        public static final PairedPipelineContext NONE = new PairedPipelineContext("", false, "", false);

        public PairedPipelineContext(String pairedShaderId, boolean pairedVaryingEligible) {
            this(pairedShaderId, pairedVaryingEligible, "", false);
        }

        public boolean allowsPairedVaryingFor(String rawShaderName) {
            if (!pairedVaryingEligible || rawShaderName == null) {
                return false;
            }
            return pairedShaderId.equals(VanillaShaderFingerprints.normalizeShaderId(rawShaderName));
        }

        public boolean allowsGuiDiscardStripFor(String rawShaderName) {
            if (!guiDiscardStripEligible || rawShaderName == null) {
                return false;
            }
            return guiDiscardShaderId.equals(VanillaShaderFingerprints.normalizeShaderId(rawShaderName));
        }

        public boolean allowsEntityColorPremulFor(String rawShaderName, ShaderDefines defines) {
            if (!allowsPairedVaryingFor(rawShaderName)) {
                return false;
            }
            String normalized = VanillaShaderFingerprints.normalizeShaderId(rawShaderName);
            return NonTerrainShaderOptimizer.isEntityColorPremulActive(normalized, defines);
        }
    }

    private Shader2PipelineCoordinator() {}

    /**
     * Evaluates whether the incoming {@link RenderPipeline} has a matching pair of unmodified
     * vanilla VS+FS shaders eligible for lockstep varying packing and/or a depth-write-off
     * zero-alpha-no-op GUI fragment shader eligible for discard stripping, and pushes that
     * decision onto the thread-local pipeline stack.
     */
    public static void enterPipelineBuild(RenderPipeline pipeline, ShaderSource shaderSource) {
        PairedPipelineContext ctx = evaluatePairedContext(pipeline, shaderSource);
        PIPELINE_STACK.get().push(ctx);
    }

    public static void exitPipelineBuild() {
        ArrayDeque<PairedPipelineContext> stack = PIPELINE_STACK.get();
        if (!stack.isEmpty()) {
            stack.pop();
        }
        if (stack.isEmpty()) {
            PIPELINE_STACK.remove();
        }
    }

    public static PairedPipelineContext currentContext() {
        ArrayDeque<PairedPipelineContext> stack = PIPELINE_STACK.get();
        return stack.isEmpty() ? PairedPipelineContext.NONE : stack.peek();
    }

    static PairedPipelineContext evaluatePairedContext(RenderPipeline pipeline, ShaderSource shaderSource) {
        if (pipeline == null || shaderSource == null) {
            return PairedPipelineContext.NONE;
        }
        if (DeferredSkyShaderPatcher.hasFarPlaneDefine(pipeline.getShaderDefines())) {
            return PairedPipelineContext.NONE;
        }
        if (!Shader2Caps.isNonTerrainOptimizationEnabled()
            || ShaderPackCompatGuard.isExternalShaderPackActive()) {
            return PairedPipelineContext.NONE;
        }
        Map<ShaderType, Identifier> shaders = pipeline.getShaders();
        if (shaders == null) {
            return PairedPipelineContext.NONE;
        }

        Identifier vsId = shaders.get(ShaderType.VERTEX);
        Identifier fsId = shaders.get(ShaderType.FRAGMENT);

        String pairedId = "";
        boolean pairedEligible = false;
        if (vsId != null && fsId != null && vsId.equals(fsId)) {
            String normalized = VanillaShaderFingerprints.normalizeShaderId(vsId.toString());
            if (NonTerrainShaderOptimizer.supportsPairedVaryingPack(normalized)) {
                String vsSource = shaderSource.getShader(vsId, ShaderType.VERTEX);
                String fsSource = shaderSource.getShader(fsId, ShaderType.FRAGMENT);
                if (isPairedVanillaEligible(normalized, vsSource, fsSource)) {
                    pairedId = normalized;
                    pairedEligible = true;
                }
            }
        }

        String guiDiscardId = "";
        boolean guiDiscardEligible = false;
        if (fsId != null) {
            String fsNormalized = VanillaShaderFingerprints.normalizeShaderId(fsId.toString());
            if (NonTerrainShaderOptimizer.supportsGuiDiscardStrip(fsNormalized)
                && isGuiDiscardStripPipelineEligible(pipeline)) {
                String fsSource = shaderSource.getShader(fsId, ShaderType.FRAGMENT);
                if (VanillaShaderFingerprints.isVanillaShader(fsNormalized, ShaderType.FRAGMENT, fsSource)) {
                    guiDiscardId = fsNormalized;
                    guiDiscardEligible = true;
                }
            }
        }

        if (!pairedEligible && !guiDiscardEligible) {
            return PairedPipelineContext.NONE;
        }
        return new PairedPipelineContext(pairedId, pairedEligible, guiDiscardId, guiDiscardEligible);
    }

    /**
     * Returns {@code true} iff removing {@code if (color.a == 0.0) discard;} from a GUI fragment
     * shader is mathematically bit-equivalent for this {@link RenderPipeline}:
     * <ol>
     *   <li>Depth writes are strictly disabled ({@code depthStencilState == null || !writeDepth()}).</li>
     *   <li>At least one color target is written, and every written color target has a
     *       {@link BlendFunction} that is a strict identity on the destination when {@code src.a == 0}.</li>
     * </ol>
     */
    public static boolean isGuiDiscardStripPipelineEligible(RenderPipeline pipeline) {
        if (pipeline == null) {
            return false;
        }
        DepthStencilState depthState = pipeline.getDepthStencilState();
        if (depthState != null && depthState.writeDepth()) {
            return false;
        }
        List<ColorTargetState> colorTargets = pipeline.getColorTargetStates();
        if (colorTargets == null || colorTargets.isEmpty()) {
            return false;
        }
        boolean anyWrittenTarget = false;
        for (ColorTargetState target : colorTargets) {
            if (target == null || target.writeMask() == ColorTargetState.WRITE_NONE) {
                continue;
            }
            anyWrittenTarget = true;
            Optional<BlendFunction> blend = target.blendFunction();
            if (blend.isEmpty() || !isZeroAlphaNoOpBlend(blend.get())) {
                return false;
            }
        }
        return anyWrittenTarget;
    }

    /**
     * Checks whether {@code blend} leaves both destination RGB and destination A strictly unchanged
     * whenever the fragment outputs {@code fragColor.a == 0.0} (even if {@code fragColor.rgb != 0.0}).
     */
    public static boolean isZeroAlphaNoOpBlend(BlendFunction blend) {
        if (blend == null) {
            return false;
        }
        BlendEquation color = blend.color();
        BlendEquation alpha = blend.alpha();
        if (color == null || alpha == null) {
            return false;
        }
        boolean colorNoOp = color.op() == BlendOp.ADD
            && color.sourceFactor() == BlendFactor.SRC_ALPHA
            && (color.destFactor() == BlendFactor.ONE_MINUS_SRC_ALPHA || color.destFactor() == BlendFactor.ONE);
        if (!colorNoOp) {
            return false;
        }
        return alpha.op() == BlendOp.ADD
            && (alpha.sourceFactor() == BlendFactor.ONE
                || alpha.sourceFactor() == BlendFactor.SRC_ALPHA
                || alpha.sourceFactor() == BlendFactor.ZERO)
            && (alpha.destFactor() == BlendFactor.ONE_MINUS_SRC_ALPHA || alpha.destFactor() == BlendFactor.ONE);
    }

    /**
     * Pure helper verifying both VS and FS match unmodified vanilla MC 26.3 hashes.
     */
    public static boolean isPairedVanillaEligible(String shaderId, String vsSource, String fsSource) {
        String normalized = VanillaShaderFingerprints.normalizeShaderId(shaderId);
        if (!NonTerrainShaderOptimizer.supportsPairedVaryingPack(normalized)) {
            return false;
        }
        return VanillaShaderFingerprints.isVanillaShader(normalized, ShaderType.VERTEX, vsSource)
            && VanillaShaderFingerprints.isVanillaShader(normalized, ShaderType.FRAGMENT, fsSource);
    }

    /**
     * Computes the deterministic Borealium shader-flag bitmask used to key downstream SPIR-V caches
     * (such as Polydium's {@code MixinSpirvCache}) via {@code BOREALIUM_CACHE_V1_<hex>}.
     *
     * <p>Returns {@code 0} when Borealium Shader2 is inactive or an external shader pack
     * (Iris/Vitrail) is active, keeping pure-vanilla cache keys untouched.
     */
    public static int computeCacheStampMask(
        String name,
        ShaderType type,
        ShaderDefines defines,
        PairedPipelineContext pairedContext
    ) {
        if (!BorealiumServices.isActive()
            || !BorealiumServices.hasFeature(BorealiumServices.BIT_P2_SHADER)
            || ShaderPackCompatGuard.isExternalShaderPackActive()) {
            return 0;
        }
        int mask = STAMP_BIT_ENABLED;
        if (Shader2Caps.isShadercOptAllowedForShader(name)) {
            mask |= STAMP_BIT_SHADERC_OPT;
        }
        if (Shader2Caps.wasExplicitDepthSuppressed()) {
            mask |= STAMP_BIT_EXPLICIT_DEPTH_SUPPRESSED;
        }
        if (Shader2Caps.isExplicitFloat16Active()) {
            mask |= STAMP_BIT_FP16;
        }
        if (Shader2Caps.isOitOptimizationEnabled()) {
            mask |= STAMP_BIT_OIT_OPT;
        }
        if (pairedContext != null) {
            if (pairedContext.allowsPairedVaryingFor(name)) {
                mask |= STAMP_BIT_PAIRED_VARYING;
            }
            if (type == ShaderType.FRAGMENT && pairedContext.allowsGuiDiscardStripFor(name)) {
                mask |= STAMP_BIT_GUI_DISCARD_STRIP;
            }
            if (pairedContext.allowsEntityColorPremulFor(name, defines)) {
                mask |= STAMP_BIT_ENTITY_COLOR_PREMUL;
            }
        }
        if (Shader2Caps.isSharedIncludeOptEnabled()) {
            mask |= STAMP_BIT_SHARED_INCLUDE_OPT;
        }
        if (TerrainFp16Optimizer.isSodiumTerrainFragment(name, type)
            && Shader2Caps.isTerrainFp16Enabled()
            && !TerrainSpirvOptimizer.hasPrecisionSensitiveDefine(defines)) {
            mask |= STAMP_BIT_TERRAIN_FP16;
        }
        if (TerrainFp16Optimizer.SHADER_SODIUM_TERRAIN.equals(VanillaShaderFingerprints.normalizeShaderId(name))
            && org.aurora.borealium.shader.BorealiumShaderOptimizer.isGreedyTexelUnpackEnabled()) {
            mask |= STAMP_BIT_GREEDY_TEXEL_UNPACK;
        }
        if (TerrainFp16Optimizer.SHADER_SODIUM_TERRAIN.equals(VanillaShaderFingerprints.normalizeShaderId(name))
            && org.aurora.borealium.shader.BorealiumShaderOptimizer.isGreedyVsPreFlipEnabled()) {
            mask |= STAMP_BIT_GREEDY_VS_PREFLIP;
        }
        if (TerrainFp16Optimizer.SHADER_SODIUM_TERRAIN.equals(VanillaShaderFingerprints.normalizeShaderId(name))
            && org.aurora.borealium.shader.BorealiumShaderOptimizer.isTerrainFp16ColorIoEnabled()
            && !TerrainSpirvOptimizer.hasPrecisionSensitiveDefine(defines)) {
            mask |= STAMP_BIT_TERRAIN_FP16_COLOR_IO;
        }
        int terrainSpvMode = TerrainSpirvOptimizer.effectiveCacheMode(
            name, type, defines, null, Shader2Caps.isExplicitDepthRequiredForCurrentDevice()
        );
        if (terrainSpvMode != TerrainSpirvOptimizer.MODE_OFF) {
            mask |= STAMP_BIT_TERRAIN_SPIRV_OPT;
            if (terrainSpvMode == TerrainSpirvOptimizer.MODE_RELAXED_AND_SPIRV_OPT_FS) {
                mask |= STAMP_BIT_TERRAIN_SPIRV_CLI;
            }
        }
        return mask;
    }

    /**
     * Appends {@code BOREALIUM_CACHE_V1_<hex>} to {@code defines} using the current pipeline context
     * so downstream SPIR-V caches partition Borealium SPIR-V cleanly across A/B toggles and flag
     * combinations.
     */
    public static ShaderDefines stampCacheDefines(String name, ShaderType type, ShaderDefines defines) {
        return stampCacheDefines(name, type, defines, currentContext());
    }

    /**
     * Pure, testable entry point for appending {@code BOREALIUM_CACHE_V1_<hex>} to {@code defines}.
     */
    public static ShaderDefines stampCacheDefines(
        String name,
        ShaderType type,
        ShaderDefines defines,
        PairedPipelineContext pairedContext
    ) {
        if (hasCacheStamp(defines)) {
            return defines;
        }
        int mask = computeCacheStampMask(name, type, defines, pairedContext);
        if (mask == 0) {
            return defines;
        }
        String stamp = CACHE_STAMP_PREFIX + Integer.toHexString(mask);
        if ((mask & STAMP_BIT_TERRAIN_SPIRV_CLI) != 0) {
            String verTag = TerrainSpirvOptimizer.spirvOptVersionTag();
            if (verTag != null && !verTag.isEmpty()) {
                String sanitized = verTag.replaceAll("[^0-9A-Za-z_]", "_");
                if (!sanitized.isEmpty()) {
                    stamp = stamp + "_" + sanitized;
                }
            }
        }
        ShaderDefines extra = ShaderDefines.builder().define(stamp).build();
        return defines == null ? extra : defines.withOverrides(extra);
    }

    /**
     * Returns {@code true} iff {@code defines} already carries a {@code BOREALIUM_CACHE_V1_*} stamp.
     */
    public static boolean hasCacheStamp(ShaderDefines defines) {
        return extractCacheStampMask(defines) >= 0;
    }

    /**
     * Parses the hex bitmask from an existing {@code BOREALIUM_CACHE_V1_<hex>[_<tag>]} define,
     * or returns {@code -1} if no valid stamp is present.
     */
    public static int extractCacheStampMask(ShaderDefines defines) {
        if (defines == null) {
            return -1;
        }
        Set<String> flags = defines.flags();
        if (flags == null || flags.isEmpty()) {
            return -1;
        }
        for (String flag : flags) {
            if (flag != null && flag.startsWith(CACHE_STAMP_PREFIX)) {
                String rest = flag.substring(CACHE_STAMP_PREFIX.length());
                int sep = rest.indexOf('_');
                String hex = sep >= 0 ? rest.substring(0, sep) : rest;
                try {
                    return Integer.parseInt(hex, 16);
                } catch (NumberFormatException ignored) {
                    return 0;
                }
            }
        }
        return -1;
    }

    /**
     * Extracts the stamped terrain SPIR-V optimization mode from {@code BOREALIUM_CACHE_V1_*},
     * or returns {@code -1} when no stamp is present.
     */
    public static int extractStampedTerrainSpirvMode(ShaderDefines defines) {
        int mask = extractCacheStampMask(defines);
        if (mask < 0) {
            return -1;
        }
        if ((mask & STAMP_BIT_TERRAIN_SPIRV_OPT) == 0) {
            return TerrainSpirvOptimizer.MODE_OFF;
        }
        return (mask & STAMP_BIT_TERRAIN_SPIRV_CLI) != 0
            ? TerrainSpirvOptimizer.MODE_RELAXED_AND_SPIRV_OPT_FS
            : TerrainSpirvOptimizer.MODE_RELAXED_FS;
    }

    /**
     * Transforms a single shader stage using the current thread-local {@link PairedPipelineContext}.
     */
    public static String transformShader(
        String name,
        String source,
        ShaderType type,
        ShaderDefines defines
    ) {
        return transformShader(name, source, type, defines, currentContext());
    }

    /**
     * Pure, testable entry point for transforming a shader stage with explicit paired context.
     */
    public static String transformShader(
        String name,
        String source,
        ShaderType type,
        ShaderDefines defines,
        PairedPipelineContext pairedContext
    ) {
        if (name == null || source == null || type == null) {
            return source;
        }
        if (DeferredSkyShaderPatcher.isDeferredSkyVertexShader(name, type, defines)) {
            return DeferredSkyShaderPatcher.patchVertexShader(name, type, source, defines);
        }
        if (!BorealiumServices.hasFeature(BorealiumServices.BIT_P2_SHADER)
            || ShaderPackCompatGuard.isExternalShaderPackActive()) {
            return source;
        }

        if (OitShaderOptimizer.isOitCoreShader(name, type)) {
            if (!Shader2Caps.isOitOptimizationEnabled()) {
                return source;
            }
            return OitShaderOptimizer.transformCoreShader(name, type, source);
        }

        if (TerrainFp16Optimizer.isSodiumTerrainFragment(name, type)) {
            if (!Shader2Caps.isTerrainFp16Enabled()) {
                return source;
            }
            return TerrainFp16Optimizer.transform(name, type, source, defines);
        }

        if (!Shader2Caps.isNonTerrainOptimizationEnabled()) {
            return source;
        }

        boolean allowPaired = pairedContext != null && pairedContext.allowsPairedVaryingFor(name);
        boolean allowFloat16 = Shader2Caps.isExplicitFloat16Active();
        boolean allowGuiDiscardStrip = type == ShaderType.FRAGMENT
            && pairedContext != null
            && pairedContext.allowsGuiDiscardStripFor(name);
        return NonTerrainShaderOptimizer.transform(
            name,
            type,
            source,
            allowPaired,
            allowFloat16,
            allowGuiDiscardStrip
        );
    }

    /**
     * Pure, testable entry point for transforming a resolved {@code #include} source string
     * (both OIT wavelet includes and shared MC/Sodium fog &amp; texture-sampling includes).
     */
    public static String transformIncludeSource(String includeId, String rawIncludeSource) {
        if (includeId == null || rawIncludeSource == null) {
            return rawIncludeSource;
        }
        if (!BorealiumServices.hasFeature(BorealiumServices.BIT_P2_SHADER)
            || ShaderPackCompatGuard.isExternalShaderPackActive()) {
            return rawIncludeSource;
        }
        if (OitShaderOptimizer.isOitInclude(includeId)) {
            if (!Shader2Caps.isOitOptimizationEnabled()) {
                return rawIncludeSource;
            }
            return OitShaderOptimizer.transformInclude(includeId, rawIncludeSource);
        }
        if (SharedIncludeOptimizer.isSupportedInclude(includeId)) {
            if (!Shader2Caps.isSharedIncludeOptEnabled()) {
                return rawIncludeSource;
            }
            return SharedIncludeOptimizer.transformInclude(includeId, rawIncludeSource);
        }
        return rawIncludeSource;
    }

    /**
     * Reads UTF-8 text from RenderPearl's {@link ShaderSource.CachedIncludeSource} without
     * mutating or freeing it, strictly bounded by {@link ShadercIncludeResult#content_length()}.
     *
     * <p>RenderPearl allocates {@code content} with {@code MemoryUtil.memUTF8(text, false)}
     * (explicitly non-NUL-terminated), so {@code result.content()} ({@code memByteBufferNT1})
     * would scan past the allocation into adjacent glibc heap memory.
     */
    public static String readCachedIncludeContent(ShaderSource.CachedIncludeSource cached) {
        if (cached == null || cached.includeResultPtr() == 0L) {
            return null;
        }
        long ptr = cached.includeResultPtr();
        ShadercIncludeResult result = ShadercIncludeResult.create(ptr);
        long len = result.content_length();
        if (len <= 0L) {
            return "";
        }
        if (len > Integer.MAX_VALUE) {
            return null;
        }
        long contentPtr = MemoryUtil.memGetAddress(ptr + ShadercIncludeResult.CONTENT);
        if (contentPtr == 0L) {
            return null;
        }
        return MemoryUtil.memUTF8(contentPtr, (int) len);
    }

    /**
     * Reads {@code original}, applies Shader2 include rewrites (OIT or shared MC/Sodium includes),
     * and caches the resulting native {@link ShaderSource.CachedIncludeSource} inside {@code cache}.
     *
     * <p>Callers must hold the compiler's include {@code readLock()} and verify the compiler has
     * not been closed before invoking this method so no entry can be inserted concurrently with
     * or after {@link #drainTransformedIncludes(Map)}.
     *
     * @return the transformed cached include, or {@code null} if {@code original} should be kept
     */
    public static ShaderSource.CachedIncludeSource getOrCreateTransformedInclude(
        Map<String, ShaderSource.CachedIncludeSource> cache,
        String includeName,
        ShaderSource.CachedIncludeSource original
    ) {
        if (cache == null || includeName == null || original == null) {
            return null;
        }
        String raw = readCachedIncludeContent(original);
        if (raw == null) {
            return null;
        }
        String transformed = transformIncludeSource(includeName, raw);
        if (transformed == null || transformed == raw || transformed.equals(raw)) {
            return null;
        }
        Identifier id = Identifier.tryParse(includeName);
        if (id == null) {
            return null;
        }
        String key = includeName + "|" + VanillaShaderFingerprints.sha256Hex(transformed);
        return cache.computeIfAbsent(
            key,
            k -> ShaderSource.CachedIncludeSource.create(id, transformed)
        );
    }

    /**
     * Alias preserved for callers/tests targeting OIT include transformation.
     */
    public static ShaderSource.CachedIncludeSource getOrCreateTransformedOitInclude(
        Map<String, ShaderSource.CachedIncludeSource> cache,
        String includeName,
        ShaderSource.CachedIncludeSource original
    ) {
        return getOrCreateTransformedInclude(cache, includeName, original);
    }

    /**
     * Atomically drains {@code includes} via {@link Iterator#remove()} before closing each
     * {@link ShaderSource.CachedIncludeSource}, guaranteeing strict at-most-once native free
     * even under repeated {@code close()} calls or mid-drain exceptions.
     *
     * <p>Callers must hold exclusive synchronization (such as {@code writeLock()}) so no
     * concurrent insertions or native reads can race with the drain.
     */
    public static int drainTransformedIncludes(Map<String, ShaderSource.CachedIncludeSource> includes) {
        return drainCloseableEntries(includes);
    }

    /**
     * Generic remove-before-close drain for {@link AutoCloseable} include registries.
     * Removes each entry before invoking {@link AutoCloseable#close()} inside a {@code try/catch}
     * so neither repeated calls nor a throwing entry can double-close or leak remaining entries.
     */
    public static <T extends AutoCloseable> int drainCloseableEntries(Map<String, T> entries) {
        if (entries == null || entries.isEmpty()) {
            return 0;
        }
        int drained = 0;
        Iterator<Map.Entry<String, T>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            T entry = it.next().getValue();
            it.remove();
            if (entry != null) {
                drained++;
                try {
                    entry.close();
                } catch (Throwable ignored) {
                    // Entry is already removed (at-most-once close); continue draining the rest.
                }
            }
        }
        return drained;
    }

    /**
     * Resolves an include string via {@link ShaderSource} and applies Wave 2F1 include
     * transforms (used when computing {@link SpirvDiskCache} include fingerprints).
     */
    public static String resolveEffectiveIncludeText(ShaderSource shaderSource, String includeId) {
        if (shaderSource == null || includeId == null) {
            return null;
        }
        Identifier id = Identifier.tryParse(includeId);
        if (id == null) {
            return null;
        }
        ShaderSource.CachedIncludeSource cached = shaderSource.getInclude(id);
        if (cached == null) {
            return null;
        }
        String raw = readCachedIncludeContent(cached);
        return transformIncludeSource(includeId, raw);
    }
}
