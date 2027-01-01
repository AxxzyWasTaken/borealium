package org.aurora.borealium.shader2;

import com.mojang.renderpearl.api.pipeline.ShaderType;
import net.minecraft.client.renderer.ShaderDefines;
import org.aurora.borealium.shader.BorealiumShaderTransformer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * Terrain-only SPIR-V post-compile optimizer targeting Apple AGX3B / Vulkan 1.2.
 *
 * <p>Operates strictly on stock non-OIT terrain <strong>fragment</strong> shaders ONLY
 * ({@code sodium:blocks/block_layer_opaque} without companion terrain patches, and unmodified
 * vanilla {@code minecraft:core/terrain}):
 * <ul>
 *   <li>NEVER touches vertex shaders (guarantees bit-identical {@code gl_Position} across opaque,
 *       cutout, translucent, OIT, and block-break overlay passes with zero Z-fighting).</li>
 *   <li>NEVER touches OIT, shadow, explicit-depth, sky, clouds, post-process, GUI, entity/item,
 *       external shader-pack (Iris/Vitrail), or custom resource-pack terrain shaders.</li>
 *   <li><strong>Tier 1 (Pure-Java SPIR-V pass):</strong> validates header magic ({@code 0x07230203}),
 *       version, ID bound, instruction boundaries, and balanced function blocks, then strips
 *       {@code OpDecorate %id NoContraction} (opcode 71, decoration 42) while strictly preserving
 *       all other decorations ({@code Invariant}, {@code Location}, {@code Binding},
 *       {@code DescriptorSet}). Zero-copy fast path when zero {@code NoContraction} decorations
 *       are present.</li>
 *   <li><strong>Tier 2 ({@code spirv-opt -O} CLI pass):</strong> on Unix hosts where an absolute
 *       {@code spirv-opt} binary is resolved, runs {@code spirv-opt -O --target-env=vulkan1.2
 *       --preserve-bindings --preserve-interface} via deadlock-free virtual-thread pipes with a
 *       tight timeout (750 ms) and a one-strike session circuit breaker so a broken binary never
 *       stalls compilation. Results are keyed by mode and {@code spirv-opt --version} hash in
 *       {@link SpirvDiskCache} so warm launches pay zero compile cost and tool upgrades
 *       auto-invalidate stale entries.</li>
 * </ul>
 */
public final class TerrainSpirvOptimizer {
    private static final Logger LOGGER = LoggerFactory.getLogger("Borealium/TerrainSpirvOpt");

    /** Standard SPIR-V little-endian magic number. */
    public static final int SPIRV_MAGIC = 0x07230203;
    public static final int HEADER_WORDS = 5;
    public static final int HEADER_BYTES = HEADER_WORDS * 4;

    /** SPIR-V opcodes used during binary validation, inspection, and decoration filtering. */
    public static final int OP_NAME = 5;
    public static final int OP_EXECUTION_MODE = 16;
    public static final int OP_CAPABILITY = 17;
    public static final int OP_TYPE_FLOAT = 22;
    public static final int OP_FUNCTION = 54;
    public static final int OP_FUNCTION_END = 56;
    public static final int OP_DECORATE = 71;
    public static final int OP_KILL = 252;
    public static final int OP_DEMOTE_TO_HELPER_INVOCATION = 5380;

    /** SPIR-V literals for inspection and decoration filtering (SPIR-V spec §3). */
    public static final int CAPABILITY_FLOAT16 = 9;
    public static final int EXECUTION_MODE_EARLY_FRAGMENT_TESTS = 9;
    public static final int DECORATION_BUILTIN = 11;
    public static final int DECORATION_NO_CONTRACTION = 42;
    public static final int BUILTIN_FRAG_DEPTH = 22;

    /** Cache-key mode discriminators for {@link SpirvDiskCache}. */
    public static final int MODE_OFF = 0;
    public static final int MODE_RELAXED_FS = 1;
    public static final int MODE_RELAXED_AND_SPIRV_OPT_FS = 2;

    /** Hard cap on SPIR-V module size read from {@code spirv-opt} stdout (16 MiB). */
    private static final int MAX_SPIRV_BYTES = 16 * 1024 * 1024;
    /** Tight per-shader timeout (real terrain FS runs in ~7-10 ms). */
    private static final long DEFAULT_SPIRV_OPT_TIMEOUT_MS = 750L;
    private static final long PROBE_TIMEOUT_MS = 1_500L;

    /** Exact flags passed to spirv-opt (folded into version fingerprint so flag changes invalidate caches). */
    private static final String SPIRV_OPT_FLAGS_SIGNATURE =
        "-O --target-env=vulkan1.2 --preserve-bindings --preserve-interface";

    /** Trusted absolute Unix candidate locations checked before scanning absolute PATH entries. */
    private static final String[] TRUSTED_UNIX_CANDIDATES = {
        "/usr/bin/spirv-opt",
        "/usr/local/bin/spirv-opt",
        "/opt/homebrew/bin/spirv-opt"
    };

    private static final String SHADER_SODIUM_TERRAIN = "sodium:blocks/block_layer_opaque";
    private static final String SHADER_VANILLA_TERRAIN = "minecraft:core/terrain";

    /**
     * Strict allowlist for Tier-2 {@code spirv-opt -O} CLI execution (stock terrain fragments only;
     * every {@code minecraft:*} and {@code sodium:*} shader already runs in-process {@code shaderc -O}).
     */
    private static final Set<String> ALLOWED_TERRAIN_SHADERS = Set.of(
        SHADER_SODIUM_TERRAIN,
        SHADER_VANILLA_TERRAIN
    );

    /**
     * Verified non-OIT world core fragment shaders eligible for Tier-1 pure-Java
     * {@code NoContraction} stripping (zero subprocess overhead, zero vertex shaders,
     * zero OIT/shadow/explicit-depth/GUI/HUD/text/post shaders).
     */
    private static final Set<String> ALLOWED_RELAXED_WORLD_FRAGMENT_SHADERS = Set.of(
        NonTerrainShaderOptimizer.SHADER_ENTITY,
        NonTerrainShaderOptimizer.SHADER_ITEM,
        NonTerrainShaderOptimizer.SHADER_BLOCK,
        NonTerrainShaderOptimizer.SHADER_PARTICLE,
        NonTerrainShaderOptimizer.SHADER_SKY,
        NonTerrainShaderOptimizer.SHADER_CLOUDS,
        NonTerrainShaderOptimizer.SHADER_GLINT,
        NonTerrainShaderOptimizer.SHADER_END_PORTAL,
        NonTerrainShaderOptimizer.SHADER_POSITION,
        NonTerrainShaderOptimizer.SHADER_BEACON_BEAM,
        NonTerrainShaderOptimizer.SHADER_ENTITY_SHADOW,
        NonTerrainShaderOptimizer.SHADER_CRUMBLING,
        NonTerrainShaderOptimizer.SHADER_LEASH,
        NonTerrainShaderOptimizer.SHADER_LIGHTNING,
        NonTerrainShaderOptimizer.SHADER_LINES,
        NonTerrainShaderOptimizer.SHADER_WORLD_BORDER
    );

    /**
     * Exact SHA-256 fingerprints of unmodified stock Sodium {@code block_layer_opaque.fsh}
     * (Sodium 0.9.2+mc26.3 and 0.9.4+mc26.3) used to reject custom resource-pack body overrides
     * when Track 2 V3 terrain transformation is disabled.
     */
    private static final Set<String> STOCK_SODIUM_TERRAIN_FSH_SHA256 = Set.of(
        "380c49c7463bed6382cb993e39a55e4a07e4c00462f8980fc020b66e29bd27a1", // sodium 0.9.2+mc26.3
        "06c1bd05a0ee34fdedd1fded1e73f57b08b20637b124a7c555d81eec26b5bdf3"  // sodium 0.9.4+mc26.3
    );

    private static final String POLYDIUM_RGSS_NEAREST_ONLY =
        "    if (blendFactor == 0.0) {\n"
            + "        return sampleNearest(source, uv, pixelSize, du, dv, texelScreenSize);\n    }\n";
    private static final String POLYDIUM_RGSS_ONLY =
        "    if (blendFactor == 1.0) {\n        return rgssColor;\n    }\n";

    /**
     * Precision- or depth-sensitive GLSL qualifiers/outputs that must never be subjected to
     * terrain-only relaxed math or SPIR-V rewriting. (OIT variants are excluded via
     * {@link #hasPrecisionSensitiveDefine(ShaderDefines)} since stock terrain shaders contain
     * OIT helper calls inside inactive {@code #ifdef OIT_*} blocks.)
     */
    private static final Pattern PRECISION_SENSITIVE_GLSL = Pattern.compile(
        "\\b(?:gl_FragDepth|precise|invariant)\\b"
    );

    private static final boolean DEFAULT_SPIRV_OPT_CLI =
        Boolean.parseBoolean(System.getProperty("borealium.terrainSpirvOptCli", "true"));
    private static final boolean DEFAULT_VALIDATE_CLI =
        Boolean.parseBoolean(System.getProperty("borealium.terrainSpirvValidate", "false"));

    private record ProbeResult(boolean available, String resolvedPath, String versionTag) {
        static final ProbeResult UNAVAILABLE = new ProbeResult(false, "", "");
    }

    private enum CliStatus { OK, INTERRUPTED, FAILED }

    private record CliRunResult(CliStatus status, byte[] bytes) {
        static final CliRunResult INTERRUPTED = new CliRunResult(CliStatus.INTERRUPTED, null);
        static final CliRunResult FAILED = new CliRunResult(CliStatus.FAILED, null);
    }

    private static volatile ProbeResult spirvOptProbeCache;
    private static volatile Boolean spirvOptCliOverrideForTest;
    private static volatile Boolean spirvValOverrideForTest;
    private static volatile String spirvOptBinaryOverrideForTest;
    private static volatile String spirvOptVersionTagOverrideForTest;
    private static volatile String spirvValBinary = "spirv-val";
    private static volatile long spirvOptTimeoutMs = DEFAULT_SPIRV_OPT_TIMEOUT_MS;

    /** One-strike session circuit breaker: trips on first CLI failure/timeout to prevent repeated stalls. */
    private static final AtomicBoolean CLI_CIRCUIT_BROKEN = new AtomicBoolean(false);

    private static final AtomicLong OPTIMIZED_MODULES = new AtomicLong();
    private static final AtomicLong NO_CONTRACTION_STRIPPED = new AtomicLong();
    private static final AtomicLong SPIRV_OPT_SUCCEEDED = new AtomicLong();
    private static final AtomicLong SPIRV_OPT_FALLBACKS = new AtomicLong();
    private static final AtomicBoolean LOGGED_CLI_FALLBACK = new AtomicBoolean();

    public record StripResult(byte[] bytes, int strippedCount, boolean valid) {}

    /**
     * Pure-Java SPIR-V binary inspection telemetry (zero external processes): verifies AGX3B
     * optimization properties directly from compiled SPIR-V words.
     */
    public record SpirvInspection(
        boolean valid,
        int wordCount,
        int idBound,
        boolean hasFloat16Capability,
        int float16TypeCount,
        int killOrDemoteCount,
        int fragDepthBuiltInCount,
        int earlyFragmentTestsCount,
        int noContractionCount,
        int opNameCount
    ) {
        public static final SpirvInspection INVALID =
            new SpirvInspection(false, 0, 0, false, 0, 0, 0, 0, 0, 0);
    }

    public record OptimizationResult(
        byte[] bytes,
        boolean modified,
        int noContractionStripped,
        boolean spirvOptApplied,
        boolean degraded
    ) {}

    private TerrainSpirvOptimizer() {}

    /**
     * Returns {@code true} iff {@code shaderName} is on the strict stock terrain allowlist.
     */
    public static boolean isAllowlistedTerrainShader(String shaderName) {
        if (shaderName == null || shaderName.isEmpty()) {
            return false;
        }
        String normalized = VanillaShaderFingerprints.normalizeShaderId(shaderName);
        return ALLOWED_TERRAIN_SHADERS.contains(normalized);
    }

    /**
     * Returns {@code true} iff {@code defines} contains any OIT, shadow, or explicit-depth
     * macro that requires strict IEEE precision and MUST NOT receive relaxed math or
     * terrain-only SPIR-V rewriting.
     */
    public static boolean hasPrecisionSensitiveDefine(ShaderDefines defines) {
        if (defines == null || defines.isEmpty()) {
            return false;
        }
        Set<String> flags = defines.flags();
        if (flags != null) {
            for (String flag : flags) {
                if (isPrecisionSensitiveKey(flag)) {
                    return true;
                }
            }
        }
        Map<String, String> values = defines.values();
        if (values != null) {
            for (String key : values.keySet()) {
                if (isPrecisionSensitiveKey(key)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isPrecisionSensitiveKey(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        String upper = key.toUpperCase(Locale.ROOT);
        return upper.equals("OIT")
            || upper.startsWith("OIT_")
            || upper.contains("SHADOW")
            || upper.equals("RENDERPEARL_EXPLICIT_DEPTH_INVARIANCE");
    }

    /**
     * Returns {@code true} iff this shader compilation is eligible for terrain-only SPIR-V
     * optimization under current runtime toggles, external shader-pack guards, allowlist,
     * fragment-only stage check, and non-OIT define checks.
     */
    public static boolean isEligible(String shaderName, ShaderType type, ShaderDefines defines) {
        return isEligible(shaderName, type, defines, null, false);
    }

    /**
     * Content-aware eligibility check that verifies unmodified vanilla source for
     * {@code minecraft:core/terrain}, stock or Borealium-V3-transformed source without
     * companion patches for {@code sodium:blocks/block_layer_opaque}, and absence of
     * precision-sensitive GLSL constructs ({@code gl_FragDepth}, {@code precise},
     * {@code invariant}, OIT helpers).
     */
    public static boolean isEligible(String shaderName, ShaderType type, ShaderDefines defines, String source) {
        return isEligible(shaderName, type, defines, source, false);
    }

    /**
     * Full eligibility check including device-level {@code explicitDepthRequired} (macOS/MoltenVK).
     */
    public static boolean isEligible(
        String shaderName,
        ShaderType type,
        ShaderDefines defines,
        String source,
        boolean explicitDepthRequired
    ) {
        // Strictly FRAGMENT-only: never touch vertex shaders so gl_Position stays bit-invariant across passes.
        if (type != ShaderType.FRAGMENT || explicitDepthRequired) {
            return false;
        }
        if (!Shader2Caps.isTerrainSpirvOptEnabled()
            || ShaderPackCompatGuard.isExternalShaderPackActive()) {
            return false;
        }
        if (shaderName == null || shaderName.isEmpty()) {
            return false;
        }
        String normalized = VanillaShaderFingerprints.normalizeShaderId(shaderName);
        if (!ALLOWED_TERRAIN_SHADERS.contains(normalized)) {
            return false;
        }
        if (hasPrecisionSensitiveDefine(defines)) {
            return false;
        }
        if (source != null && containsPrecisionSensitiveGlsl(source)) {
            return false;
        }
        if (SHADER_SODIUM_TERRAIN.equals(normalized)) {
            if (BorealiumShaderTransformer.isCompanionTerrainPatchDetected()) {
                return false;
            }
            if (source != null) {
                boolean trustedV3 = BorealiumShaderTransformer.isTrustedV3StandardTerrainFragment(source);
                boolean trustedFp16 = !trustedV3 && TerrainFp16Optimizer.isTrustedTerrainFp16Fragment(source);
                if (!trustedV3 && !trustedFp16) {
                    if (BorealiumShaderTransformer.hasUnrecognizedCompanionPatch(source)
                        || !isStockSodiumTerrainFsh(source)) {
                        return false;
                    }
                }
            }
        }
        if (SHADER_VANILLA_TERRAIN.equals(normalized)
            && source != null
            && !VanillaShaderFingerprints.isVanillaShader(SHADER_VANILLA_TERRAIN, ShaderType.FRAGMENT, source)
            && !NonTerrainShaderOptimizer.isTrustedTransformedFragment(SHADER_VANILLA_TERRAIN, source)) {
            return false;
        }
        return true;
    }

    public static boolean containsPrecisionSensitiveGlsl(String source) {
        return source != null && PRECISION_SENSITIVE_GLSL.matcher(source).find();
    }

    public static boolean isStockSodiumTerrainFsh(String source) {
        if (source == null || source.isEmpty()) {
            return false;
        }
        String normalized = VanillaShaderFingerprints.normalizeLineEndings(source);
        if (STOCK_SODIUM_TERRAIN_FSH_SHA256.contains(VanillaShaderFingerprints.sha256Hex(normalized))) {
            return true;
        }
        String unpatched = removePolydiumRgssEarlyOuts(normalized);
        return unpatched != null
            && STOCK_SODIUM_TERRAIN_FSH_SHA256.contains(VanillaShaderFingerprints.sha256Hex(unpatched));
    }

    /**
     * Undoes Polydium 1.5.3's {@code TerrainRgss.patch}, which inserts two early returns into
     * Sodium's {@code sampleRGSS}. Both return exactly what the final {@code mix} would, so the
     * patched shader is still stock for our purposes. Returns {@code null} if {@code source} does
     * not contain both insertions. The caller must still hash the result.
     */
    private static String removePolydiumRgssEarlyOuts(String source) {
        int nearest = source.indexOf(POLYDIUM_RGSS_NEAREST_ONLY);
        int rgss = source.indexOf(POLYDIUM_RGSS_ONLY);
        if (nearest < 0 || rgss < nearest) {
            return null;
        }
        return source.substring(0, nearest)
            + source.substring(nearest + POLYDIUM_RGSS_NEAREST_ONLY.length(), rgss)
            + source.substring(rgss + POLYDIUM_RGSS_ONLY.length());
    }

    /**
     * Returns {@code true} iff {@code shaderName} is on the verified non-OIT world core fragment
     * allowlist eligible for Tier-1 pure-Java {@code NoContraction} stripping.
     */
    public static boolean isAllowlistedWorldFragmentShader(String shaderName) {
        if (shaderName == null || shaderName.isEmpty()) {
            return false;
        }
        String normalized = VanillaShaderFingerprints.normalizeShaderId(shaderName);
        return ALLOWED_RELAXED_WORLD_FRAGMENT_SHADERS.contains(normalized);
    }

    /**
     * Returns {@code true} iff this verified non-OIT world core fragment shader is eligible for
     * Tier-1 pure-Java {@code NoContraction} stripping (never triggers external {@code spirv-opt}
     * CLI, never touches vertex shaders, OIT, shadow, explicit-depth, GUI/HUD/text/post, or
     * custom resource-pack overrides).
     */
    public static boolean isEligibleWorldFragment(
        String shaderName,
        ShaderType type,
        ShaderDefines defines,
        String source,
        boolean explicitDepthRequired
    ) {
        if (type != ShaderType.FRAGMENT || explicitDepthRequired) {
            return false;
        }
        if (!Shader2Caps.isTerrainSpirvOptEnabled()
            || ShaderPackCompatGuard.isExternalShaderPackActive()) {
            return false;
        }
        if (shaderName == null || shaderName.isEmpty()) {
            return false;
        }
        String normalized = VanillaShaderFingerprints.normalizeShaderId(shaderName);
        if (!ALLOWED_RELAXED_WORLD_FRAGMENT_SHADERS.contains(normalized)) {
            return false;
        }
        if (hasPrecisionSensitiveDefine(defines)) {
            return false;
        }
        if (source != null) {
            if (containsPrecisionSensitiveGlsl(source)) {
                return false;
            }
            if (!VanillaShaderFingerprints.isVanillaShader(normalized, ShaderType.FRAGMENT, source)
                && !NonTerrainShaderOptimizer.isTrustedTransformedFragment(normalized, source)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Computes the deterministic mode tag folded into {@link SpirvDiskCache} keys so toggling
     * {@code terrainSpirvOpt} or installing/removing {@code spirv-opt} auto-invalidates cache keys.
     */
    public static int effectiveCacheMode(String shaderName, ShaderType type, ShaderDefines defines) {
        return effectiveCacheMode(shaderName, type, defines, null, false);
    }

    public static int effectiveCacheMode(String shaderName, ShaderType type, ShaderDefines defines, String source) {
        return effectiveCacheMode(shaderName, type, defines, source, false);
    }

    public static int effectiveCacheMode(
        String shaderName,
        ShaderType type,
        ShaderDefines defines,
        String source,
        boolean explicitDepthRequired
    ) {
        if (isEligible(shaderName, type, defines, source, explicitDepthRequired)) {
            return isSpirvOptCliAvailable() ? MODE_RELAXED_AND_SPIRV_OPT_FS : MODE_RELAXED_FS;
        }
        return MODE_OFF;
    }

    /**
     * Full post-compile SPIR-V mode used by {@code GlslCompilerMixin} after compilation:
     * terrain fragments receive Tier-1 + Tier-2 ({@code spirv-opt -O}), while verified non-OIT
     * world core fragments receive zero-overhead Tier-1 pure-Java {@code NoContraction} stripping
     * (in addition to in-process {@code shaderc -O}).
     */
    public static int effectivePostCompileMode(
        String shaderName,
        ShaderType type,
        ShaderDefines defines,
        String source,
        boolean explicitDepthRequired
    ) {
        int terrainMode = effectiveCacheMode(shaderName, type, defines, source, explicitDepthRequired);
        if (terrainMode != MODE_OFF) {
            return terrainMode;
        }
        if (isEligibleWorldFragment(shaderName, type, defines, source, explicitDepthRequired)) {
            return MODE_RELAXED_FS;
        }
        return MODE_OFF;
    }

    /**
     * Returns {@code true} iff {@code spirv-opt} CLI execution is enabled, its circuit breaker
     * has not tripped, and a trusted absolute executable responds to {@code --version}.
     */
    public static boolean isSpirvOptCliAvailable() {
        if (CLI_CIRCUIT_BROKEN.get()) {
            return false;
        }
        Boolean override = spirvOptCliOverrideForTest;
        if (override != null) {
            return override;
        }
        if (!DEFAULT_SPIRV_OPT_CLI) {
            return false;
        }
        return resolveProbe().available();
    }

    /**
     * Returns a short deterministic SHA-256 fingerprint of {@code spirv-opt --version} and
     * optimizer flags, or {@code ""} when CLI optimization is inactive. Folded into disk-cache
     * keys and downstream cache stamps so upgrading {@code spirv-opt} invalidates stale entries.
     */
    public static String spirvOptVersionTag() {
        String overrideTag = spirvOptVersionTagOverrideForTest;
        if (overrideTag != null) {
            return overrideTag;
        }
        if (!isSpirvOptCliAvailable()) {
            return "";
        }
        ProbeResult probe = resolveProbe();
        if (probe.available() && !probe.versionTag().isEmpty()) {
            return probe.versionTag();
        }
        return "clitest";
    }

    public static boolean isCliCircuitBroken() {
        return CLI_CIRCUIT_BROKEN.get();
    }

    private static ProbeResult resolveProbe() {
        ProbeResult cached = spirvOptProbeCache;
        if (cached != null) {
            return cached;
        }
        synchronized (TerrainSpirvOptimizer.class) {
            if (spirvOptProbeCache != null) {
                return spirvOptProbeCache;
            }
            String resolvedPath = resolveTrustedSpirvOptPath();
            if (resolvedPath == null) {
                spirvOptProbeCache = ProbeResult.UNAVAILABLE;
                return spirvOptProbeCache;
            }
            ProbeResult probed = probeBinaryVersion(resolvedPath);
            if (probed == null) {
                // Interrupted during probe: do NOT permanently cache unavailable for the session.
                return ProbeResult.UNAVAILABLE;
            }
            spirvOptProbeCache = probed;
            return spirvOptProbeCache;
        }
    }

    private static String resolveTrustedSpirvOptPath() {
        String override = spirvOptBinaryOverrideForTest;
        if (override != null && !override.isBlank()) {
            return override;
        }
        // Restrict auto-discovery to non-Windows OSes to prevent current-directory binary hijacking.
        String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (osName.contains("win")) {
            return null;
        }
        for (String candidate : TRUSTED_UNIX_CANDIDATES) {
            Path p = Path.of(candidate);
            if (Files.isRegularFile(p) && Files.isExecutable(p)) {
                return p.toAbsolutePath().toString();
            }
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null && !pathEnv.isEmpty()) {
            for (String dir : pathEnv.split(File.pathSeparator)) {
                if (dir == null || dir.isEmpty()) {
                    continue;
                }
                Path dirPath = Path.of(dir);
                if (!dirPath.isAbsolute()) {
                    continue;
                }
                Path bin = dirPath.resolve("spirv-opt");
                if (Files.isRegularFile(bin) && Files.isExecutable(bin)) {
                    return bin.toAbsolutePath().toString();
                }
            }
        }
        return null;
    }

    private static boolean isSpirvValVerificationEnabled() {
        Boolean override = spirvValOverrideForTest;
        return override != null ? override : DEFAULT_VALIDATE_CLI;
    }

    /**
     * Applies terrain-only SPIR-V optimizations to {@code spvBytes} if eligible.
     */
    public static OptimizationResult optimize(
        String shaderName,
        ShaderType type,
        ShaderDefines defines,
        byte[] spvBytes
    ) {
        return optimize(shaderName, type, defines, null, spvBytes);
    }

    public static OptimizationResult optimize(
        String shaderName,
        ShaderType type,
        ShaderDefines defines,
        String source,
        byte[] spvBytes
    ) {
        int mode = effectiveCacheMode(shaderName, type, defines, source);
        return optimizeWithMode(mode, spvBytes);
    }

    /**
     * Executes the exact optimization {@code mode} captured prior to compilation so lookup cache
     * keys and stored SPIR-V bytes can never diverge across mid-compile config toggles.
     *
     * <p>Never throws: any unexpected error falls back safely to the last verified valid SPIR-V.</p>
     */
    public static OptimizationResult optimizeWithMode(int mode, byte[] spvBytes) {
        if (spvBytes == null || mode == MODE_OFF) {
            return new OptimizationResult(spvBytes, false, 0, false, false);
        }
        try {
            StripResult stripResult = stripNoContraction(spvBytes);
            if (!stripResult.valid()) {
                return new OptimizationResult(spvBytes, false, 0, false, true);
            }
            byte[] current = stripResult.bytes();
            int stripped = stripResult.strippedCount();
            if (stripped > 0) {
                NO_CONTRACTION_STRIPPED.addAndGet(stripped);
            }

            boolean spirvOptApplied = false;
            boolean degraded = false;
            if (mode == MODE_RELAXED_AND_SPIRV_OPT_FS) {
                if (CLI_CIRCUIT_BROKEN.get()) {
                    degraded = true;
                } else {
                    CliRunResult cli = runSpirvOptCliDetailed(current);
                    if (cli.status() == CliStatus.OK && cli.bytes() != null) {
                        current = cli.bytes();
                        spirvOptApplied = true;
                        SPIRV_OPT_SUCCEEDED.incrementAndGet();
                    } else if (cli.status() == CliStatus.INTERRUPTED) {
                        // Thread interrupt (e.g., resource reload cancellation): degrade this call
                        // so disk cache is not poisoned, but do NOT permanently trip the breaker.
                        degraded = true;
                    } else {
                        degraded = true;
                        CLI_CIRCUIT_BROKEN.set(true);
                        SPIRV_OPT_FALLBACKS.incrementAndGet();
                    }
                }
            }

            boolean modified = (current != spvBytes);
            if (modified) {
                OPTIMIZED_MODULES.incrementAndGet();
            }
            return new OptimizationResult(current, modified, stripped, spirvOptApplied, degraded);
        } catch (Throwable t) {
            logCliFallbackOnce("unexpected optimizer error: " + t.getClass().getSimpleName());
            return new OptimizationResult(spvBytes, false, 0, false, true);
        }
    }

    /**
     * Pure-Java SPIR-V binary inspector that validates module structure and counts AGX3B-critical
     * capabilities, FP16 types, discard/demote instructions, FragDepth writes, EarlyFragmentTests
     * modes, {@code NoContraction} decorations, and reflection {@code OpName} entries.
     */
    public static SpirvInspection inspectSpirv(byte[] spvBytes) {
        if (scanAndCountNoContraction(spvBytes) < 0) {
            return SpirvInspection.INVALID;
        }
        int totalWords = spvBytes.length >>> 2;
        int bound = readWordLE(spvBytes, 3);
        boolean hasFloat16Cap = false;
        int float16Types = 0;
        int killOrDemote = 0;
        int fragDepthBuiltIns = 0;
        int earlyFragTests = 0;
        int noContraction = 0;
        int opNames = 0;

        int wordPos = HEADER_WORDS;
        while (wordPos < totalWords) {
            int w0 = readWordLE(spvBytes, wordPos);
            int wc = w0 >>> 16;
            int op = w0 & 0xFFFF;
            if (op == OP_CAPABILITY && wc >= 2 && readWordLE(spvBytes, wordPos + 1) == CAPABILITY_FLOAT16) {
                hasFloat16Cap = true;
            } else if (op == OP_TYPE_FLOAT && wc >= 3 && readWordLE(spvBytes, wordPos + 2) == 16) {
                float16Types++;
            } else if (op == OP_KILL || op == OP_DEMOTE_TO_HELPER_INVOCATION) {
                killOrDemote++;
            } else if (op == OP_EXECUTION_MODE && wc >= 3
                && readWordLE(spvBytes, wordPos + 2) == EXECUTION_MODE_EARLY_FRAGMENT_TESTS) {
                earlyFragTests++;
            } else if (op == OP_DECORATE && wc >= 3) {
                int deco = readWordLE(spvBytes, wordPos + 2);
                if (deco == DECORATION_NO_CONTRACTION) {
                    noContraction++;
                } else if (deco == DECORATION_BUILTIN && wc >= 4
                    && readWordLE(spvBytes, wordPos + 3) == BUILTIN_FRAG_DEPTH) {
                    fragDepthBuiltIns++;
                }
            } else if (op == OP_NAME) {
                opNames++;
            }
            wordPos += wc;
        }

        return new SpirvInspection(
            true,
            totalWords,
            bound,
            hasFloat16Cap,
            float16Types,
            killOrDemote,
            fragDepthBuiltIns,
            earlyFragTests,
            noContraction,
            opNames
        );
    }

    /**
     * Pure-Java SPIR-V binary structural validator.
     *
     * <p>Verifies little-endian magic ({@code 0x07230203}), version layout, non-zero ID bound,
     * zero schema, exact instruction boundary walking (rejecting zero-word or truncated
     * instructions), balanced {@code OpFunction}/{@code OpFunctionEnd} blocks, and valid
     * pre-function {@code OpDecorate} targets within {@code (0, bound)}.</p>
     */
    public static boolean isStructurallyValidSpirv(byte[] spvBytes) {
        return scanAndCountNoContraction(spvBytes) >= 0;
    }

    /**
     * Strips {@code OpDecorate %id NoContraction} (opcode 71, wordCount 3, decoration 42) from
     * a validated SPIR-V binary module without altering IDs, ID bound, or any other decoration
     * (including {@code Invariant}, {@code Location}, {@code Binding}, and {@code DescriptorSet}).
     *
     * <p>Returns the exact input reference untouched when the module has zero {@code NoContraction}
     * decorations or fails structural validation.</p>
     */
    public static StripResult stripNoContraction(byte[] spvBytes) {
        int removable = scanAndCountNoContraction(spvBytes);
        if (removable < 0) {
            return new StripResult(spvBytes, 0, false);
        }
        if (removable == 0) {
            return new StripResult(spvBytes, 0, true);
        }

        int totalWords = spvBytes.length >>> 2;
        int outBytesLen = spvBytes.length - (removable * 12);
        byte[] out = new byte[outBytesLen];
        // Copy 5-word SPIR-V header verbatim (magic, version, generator, bound, schema).
        System.arraycopy(spvBytes, 0, out, 0, HEADER_BYTES);

        int outPos = HEADER_BYTES;
        int wordPos = HEADER_WORDS;
        while (wordPos < totalWords) {
            int w0 = readWordLE(spvBytes, wordPos);
            int wc = w0 >>> 16;
            int op = w0 & 0xFFFF;
            if (op == OP_DECORATE && wc == 3 && readWordLE(spvBytes, wordPos + 2) == DECORATION_NO_CONTRACTION) {
                wordPos += wc;
                continue;
            }
            int byteLen = wc << 2;
            System.arraycopy(spvBytes, wordPos << 2, out, outPos, byteLen);
            outPos += byteLen;
            wordPos += wc;
        }

        if (outPos != outBytesLen) {
            return new StripResult(spvBytes, 0, false);
        }
        return new StripResult(out, removable, true);
    }

    /**
     * Validates SPIR-V binary structure and returns the number of removable
     * {@code OpDecorate %id NoContraction} instructions, or {@code -1} if invalid.
     */
    private static int scanAndCountNoContraction(byte[] spvBytes) {
        if (spvBytes == null || spvBytes.length < HEADER_BYTES || (spvBytes.length & 3) != 0) {
            return -1;
        }
        int magic = readWordLE(spvBytes, 0);
        if (magic != SPIRV_MAGIC) {
            return -1;
        }
        int version = readWordLE(spvBytes, 1);
        int major = (version >>> 16) & 0xFF;
        if ((version & 0xFF0000FF) != 0 || major < 1) {
            return -1;
        }
        int bound = readWordLE(spvBytes, 3);
        if (bound == 0) {
            return -1;
        }
        int schema = readWordLE(spvBytes, 4);
        if (schema != 0) {
            return -1;
        }

        int totalWords = spvBytes.length >>> 2;
        int wordPos = HEADER_WORDS;
        int removable = 0;
        int funcDepth = 0;
        boolean seenFunction = false;

        while (wordPos < totalWords) {
            int w0 = readWordLE(spvBytes, wordPos);
            int wc = w0 >>> 16;
            int op = w0 & 0xFFFF;
            if (wc < 1 || wc > totalWords - wordPos) {
                return -1;
            }

            if (op == OP_FUNCTION) {
                if (funcDepth != 0 || wc != 5) {
                    return -1;
                }
                funcDepth = 1;
                seenFunction = true;
            } else if (op == OP_FUNCTION_END) {
                if (funcDepth != 1 || wc != 1) {
                    return -1;
                }
                funcDepth = 0;
            } else if (op == OP_DECORATE) {
                if (seenFunction || wc < 3) {
                    return -1;
                }
                int targetId = readWordLE(spvBytes, wordPos + 1);
                if (targetId == 0 || Integer.compareUnsigned(targetId, bound) >= 0) {
                    return -1;
                }
                int decoration = readWordLE(spvBytes, wordPos + 2);
                if (decoration == DECORATION_NO_CONTRACTION) {
                    if (wc != 3) {
                        return -1;
                    }
                    removable++;
                }
            }
            wordPos += wc;
        }

        return funcDepth == 0 && seenFunction ? removable : -1;
    }

    private static int readWordLE(byte[] bytes, int wordIndex) {
        int off = wordIndex << 2;
        return (bytes[off] & 0xFF)
            | ((bytes[off + 1] & 0xFF) << 8)
            | ((bytes[off + 2] & 0xFF) << 16)
            | ((bytes[off + 3] & 0xFF) << 24);
    }

    /**
     * Runs {@code spirv-opt -O --target-env=vulkan1.2 --preserve-bindings --preserve-interface}
     * via stdin/stdout pipes with concurrent virtual-thread I/O and bounded timeout.
     */
    static byte[] runSpirvOptCli(byte[] inputSpv) {
        CliRunResult res = runSpirvOptCliDetailed(inputSpv);
        return res.status() == CliStatus.OK ? res.bytes() : null;
    }

    private static CliRunResult runSpirvOptCliDetailed(byte[] inputSpv) {
        if (inputSpv == null || inputSpv.length < HEADER_BYTES) {
            return CliRunResult.FAILED;
        }
        if (Thread.currentThread().isInterrupted()) {
            return CliRunResult.INTERRUPTED;
        }
        String binary = spirvOptBinaryOverrideForTest;
        if (binary == null || binary.isBlank()) {
            ProbeResult probe = resolveProbe();
            if (!probe.available() || probe.resolvedPath().isEmpty()) {
                return CliRunResult.FAILED;
            }
            binary = probe.resolvedPath();
        }
        Process proc = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(
                binary,
                "-O",
                "--target-env=vulkan1.2",
                "--preserve-bindings",
                "--preserve-interface",
                "-",
                "-o",
                "-"
            );
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            proc = pb.start();

            Process started = proc;
            AtomicReference<byte[]> outRef = new AtomicReference<>();
            AtomicBoolean overflow = new AtomicBoolean(false);

            Thread writer = Thread.ofVirtual().start(() -> {
                try (OutputStream os = started.getOutputStream()) {
                    os.write(inputSpv);
                    os.flush();
                } catch (IOException ignored) {
                }
            });

            Thread reader = Thread.ofVirtual().start(() -> {
                try (InputStream is = started.getInputStream()) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream(inputSpv.length);
                    byte[] buf = new byte[8192];
                    int total = 0;
                    int read;
                    while ((read = is.read(buf)) >= 0) {
                        total += read;
                        if (total > MAX_SPIRV_BYTES) {
                            overflow.set(true);
                            started.destroyForcibly();
                            return;
                        }
                        baos.write(buf, 0, read);
                    }
                    outRef.set(baos.toByteArray());
                } catch (IOException ignored) {
                }
            });

            boolean finished = proc.waitFor(spirvOptTimeoutMs, TimeUnit.MILLISECONDS);
            if (!finished) {
                proc.destroyForcibly();
                logCliFallbackOnce("spirv-opt timed out after " + spirvOptTimeoutMs + " ms; disabling CLI for session");
                return CliRunResult.FAILED;
            }

            writer.join(500L);
            reader.join(1_000L);

            if (proc.exitValue() != 0 || overflow.get()) {
                logCliFallbackOnce("spirv-opt exited with code " + proc.exitValue() + "; disabling CLI for session");
                return CliRunResult.FAILED;
            }

            byte[] optimized = outRef.get();
            if (optimized == null || !isStructurallyValidSpirv(optimized)) {
                logCliFallbackOnce("spirv-opt produced structurally invalid SPIR-V; disabling CLI for session");
                return CliRunResult.FAILED;
            }
            if (isSpirvValVerificationEnabled() && !validateWithSpirvVal(optimized)) {
                if (Thread.currentThread().isInterrupted()) {
                    return CliRunResult.INTERRUPTED;
                }
                logCliFallbackOnce("spirv-opt output failed spirv-val; disabling CLI for session");
                return CliRunResult.FAILED;
            }
            return new CliRunResult(CliStatus.OK, optimized);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return CliRunResult.INTERRUPTED;
        } catch (Throwable t) {
            logCliFallbackOnce("spirv-opt exec failed: " + t.getMessage());
            return CliRunResult.FAILED;
        } finally {
            if (proc != null && proc.isAlive()) {
                proc.destroyForcibly();
            }
        }
    }

    /**
     * Optionally validates a SPIR-V binary using {@code spirv-val --target-env vulkan1.2 -}.
     */
    public static boolean validateWithSpirvVal(byte[] spvBytes) {
        if (spvBytes == null || !isStructurallyValidSpirv(spvBytes)) {
            return false;
        }
        Process proc = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(spirvValBinary, "--target-env", "vulkan1.2", "-");
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            proc = pb.start();
            Process started = proc;
            Thread writer = Thread.ofVirtual().start(() -> {
                try (OutputStream os = started.getOutputStream()) {
                    os.write(spvBytes);
                    os.flush();
                } catch (IOException ignored) {
                }
            });
            boolean finished = proc.waitFor(spirvOptTimeoutMs, TimeUnit.MILLISECONDS);
            if (!finished) {
                proc.destroyForcibly();
                return false;
            }
            writer.join(500L);
            return proc.exitValue() == 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Throwable t) {
            return false;
        } finally {
            if (proc != null && proc.isAlive()) {
                proc.destroyForcibly();
            }
        }
    }

    /**
     * Probes {@code binary --version} and hashes its version string + CLI flags into an 8-hex-char tag.
     * Returns {@code null} on {@link InterruptedException} so callers do not permanently cache unavailability.
     */
    private static ProbeResult probeBinaryVersion(String binary) {
        Process proc = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(binary, "--version");
            pb.redirectErrorStream(true);
            proc = pb.start();
            Process started = proc;
            AtomicReference<String> versionOut = new AtomicReference<>("");
            Thread reader = Thread.ofVirtual().start(() -> {
                try (InputStream is = started.getInputStream()) {
                    byte[] raw = is.readNBytes(4096);
                    versionOut.set(new String(raw, StandardCharsets.UTF_8).trim());
                } catch (IOException ignored) {
                }
            });
            boolean finished = proc.waitFor(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            if (!finished) {
                proc.destroyForcibly();
                return ProbeResult.UNAVAILABLE;
            }
            reader.join(500L);
            if (proc.exitValue() != 0) {
                return ProbeResult.UNAVAILABLE;
            }
            String fingerprintInput = versionOut.get() + "|" + SPIRV_OPT_FLAGS_SIGNATURE;
            String tag = VanillaShaderFingerprints.sha256Hex(fingerprintInput).substring(0, 8);
            return new ProbeResult(true, binary, tag);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Throwable t) {
            return ProbeResult.UNAVAILABLE;
        } finally {
            if (proc != null && proc.isAlive()) {
                proc.destroyForcibly();
            }
        }
    }

    private static void logCliFallbackOnce(String reason) {
        if (LOGGED_CLI_FALLBACK.compareAndSet(false, true)) {
            LOGGER.warn("Terrain SPIR-V CLI pass fell back to safe bytecode: {}", reason);
        }
    }

    // --- Telemetry & test hooks ---

    public static long optimizedModules() { return OPTIMIZED_MODULES.get(); }
    public static long noContractionStripped() { return NO_CONTRACTION_STRIPPED.get(); }
    public static long spirvOptSucceeded() { return SPIRV_OPT_SUCCEEDED.get(); }
    public static long spirvOptFallbacks() { return SPIRV_OPT_FALLBACKS.get(); }

    public static void setSpirvOptCliAvailableForTesting(Boolean available) {
        spirvOptCliOverrideForTest = available;
    }

    public static void setSpirvOptBinaryForTesting(String binary) {
        spirvOptBinaryOverrideForTest = (binary != null && !binary.isBlank()) ? binary : null;
        spirvOptProbeCache = null;
    }

    public static void setSpirvOptVersionTagForTesting(String tag) {
        spirvOptVersionTagOverrideForTest = tag;
    }

    public static void setSpirvValEnabledForTesting(Boolean enabled) {
        spirvValOverrideForTest = enabled;
    }

    public static void setSpirvOptTimeoutMsForTesting(long timeoutMs) {
        spirvOptTimeoutMs = Math.max(50L, timeoutMs);
    }

    public static void resetForTesting() {
        spirvOptProbeCache = null;
        spirvOptCliOverrideForTest = null;
        spirvValOverrideForTest = null;
        spirvOptBinaryOverrideForTest = null;
        spirvOptVersionTagOverrideForTest = null;
        spirvValBinary = "spirv-val";
        spirvOptTimeoutMs = DEFAULT_SPIRV_OPT_TIMEOUT_MS;
        CLI_CIRCUIT_BROKEN.set(false);
        OPTIMIZED_MODULES.set(0L);
        NO_CONTRACTION_STRIPPED.set(0L);
        SPIRV_OPT_SUCCEEDED.set(0L);
        SPIRV_OPT_FALLBACKS.set(0L);
        LOGGED_CLI_FALLBACK.set(false);
    }
}
