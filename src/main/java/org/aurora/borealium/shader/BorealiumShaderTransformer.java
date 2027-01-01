package org.aurora.borealium.shader;

import com.mojang.renderpearl.api.pipeline.ShaderType;
import net.minecraft.client.renderer.ShaderDefines;
import org.aurora.borealium.shader2.ShaderPackCompatGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure, thread-safe Track 2 V3 GLSL source specializer for Sodium's
 * {@code sodium:blocks/block_layer_opaque} shaders targeting Apple AGX3B TBDR under both
 * Vulkan (SPIR-V) and OpenGL (SPIRV-Cross) paths.
 *
 * <p>Key Track 2 V3 guarantees:
 * <ul>
 *   <li>NEVER emits {@code layout(early_fragment_tests) in;} on any terrain shader.</li>
 *   <li>On non-OIT terrain when {@code -Dborealium.terrainFp16ColorIo} is enabled (default),
 *       marks matched VS+FS color/fog varyings ({@code v_Color}, {@code v_FogFactor}) and RT0
 *       {@code fragColor} with {@code mediump} ({@code RelaxedPrecision}) while keeping positions,
 *       UVs, fog distances, greedy metadata, and all OIT passes strictly {@code highp} FP32.</li>
 *   <li>Unifies vanilla Sodium, SGVulkanite, and {@code greedy_meshing} into a compact 36 B user
 *       UVS layout (32 B with optional per-vertex fog; 28-32 B in {@code VANILLA_ONLY} mode;
 *       40 B on cutout/translucent/OIT preserving full {@code vec4 v_Color}).</li>
 *   <li>Hoists bit-exact integer 4x4 Bayer discard to line 1 of fragment {@code main()} in
 *       {@code BOREALIUM_FADE_BAYER} and emits ZERO {@code discard;} on SOLID in
 *       {@code BOREALIUM_FADE_NONE} to restore full Apple TBDR HSR.</li>
 *   <li>Defers cleanly whenever Iris OR Vitrail has an active shader pack.</li>
 * </ul></p>
 */
public final class BorealiumShaderTransformer {
    private static final Logger LOGGER = LoggerFactory.getLogger("Borealium/ShaderXform");

    public static final String SODIUM_TERRAIN_SHADER = "sodium:blocks/block_layer_opaque";
    private static final String TBDR_INCLUDE_RESOURCE = "/assets/borealium/shaders/include/borealium_tbdr.glsl";
    private static final String TBDR_INCLUDE_SOURCE = loadTbdrIncludeSource();

    private static final Pattern MAIN_HEADER =
        Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*\\)\\s*\\{");

    private static final Pattern VERSION_DIRECTIVE =
        Pattern.compile("(?m)^(\\s*#\\s*version\\s+)(\\d+)([^\\n]*\\n)");

    private static final Pattern PC_PUSH_CONSTANT_BLOCK =
        Pattern.compile("(?s)layout\\s*\\(\\s*push_constant\\s*\\)\\s*uniform\\s+PC\\s*\\{[^}]*\\}\\s*;");

    private static final Pattern FRAGMENT_SAMPLE_STMT = Pattern.compile(
        "vec4\\s+color\\s*=\\s*u_UseRGSS\\s*\\?\\s*sampleRGSS\\s*\\(\\s*u_BlockTex\\s*,\\s*([^,]+?)\\s*,\\s*u_TexelSize\\s*\\)\\s*:\\s*sampleNearest\\s*\\(\\s*u_BlockTex\\s*,\\s*([^,]+?)\\s*,\\s*u_TexelSize\\s*\\)\\s*;"
    );

    /**
     * Matches Polydium {@code MixinTerrainRgssSkip}'s stripped terrain sampling statement where the
     * {@code u_UseRGSS ? sampleRGSS(...) :} branch has already been removed.
     */
    private static final Pattern DIRECT_SAMPLE_NEAREST_STMT = Pattern.compile(
        "vec4\\s+color\\s*=\\s*sampleNearest\\s*\\(\\s*u_BlockTex\\s*,\\s*([^,]+?)\\s*,\\s*u_TexelSize\\s*\\)\\s*;"
    );

    private static final Pattern GREEDY_MESHING_SAMPLE_STMT = Pattern.compile(
        "vec4\\s+color\\s*=\\s*_gm_isGreedy\\s*\\?\\s*sampleNearest\\s*\\([^;]+?\\)\\s*:\\s*\\(\\s*u_UseRGSS\\s*\\?\\s*sampleRGSS\\s*\\(\\s*u_BlockTex\\s*,\\s*_gm_TexCoord\\s*,\\s*u_TexelSize\\s*\\)\\s*:\\s*sampleNearest\\s*\\(\\s*u_BlockTex\\s*,\\s*_gm_TexCoord\\s*,\\s*u_TexelSize\\s*\\)\\s*\\)\\s*;"
    );

    private static final Pattern GREEDY_DIRECT_SAMPLE_STMT = Pattern.compile(
        "vec4\\s+color\\s*=\\s*_gm_isGreedy\\s*\\?\\s*sampleNearest\\s*\\([^;]+?\\)\\s*:\\s*\\(?\\s*sampleNearest\\s*\\(\\s*u_BlockTex\\s*,\\s*_gm_TexCoord\\s*,\\s*u_TexelSize\\s*\\)\\s*\\)?\\s*;"
    );

    private static final Pattern GREEDY_VARYING_DECL = Pattern.compile(
        "(?m)^\\s*(?:layout\\s*\\(\\s*location\\s*=\\s*\\d+\\s*\\)\\s*)?(?:flat\\s+)?(?:in|out)\\s+(?:vec3\\s+v_BlockPos|int\\s+v_GreedyFaceId)\\s*;[^\\n]*\\n?"
    );

    private static final Pattern GREEDY_FS_BLOCK = Pattern.compile(
        "(?s)[ \\t]*// ---- Greedy Meshing UV tiling ----.*?// ---- End Greedy Meshing ----\\s*\\n?"
    );

    private static final Pattern SGVK_FS_BAYER_BLOCK = Pattern.compile(
        "(?s)\\{\\s*uvec2\\s+sgvkP\\s*=.*?discard\\s*;\\s*\\}\\s*\\n?"
    );

    private static final Pattern IN_VCOLOR_DECL = Pattern.compile(
        "(?m)^\\s*layout\\s*\\(\\s*location\\s*=\\s*0\\s*\\)\\s*in\\s+vec4\\s+v_Color\\s*;[^\\n]*\\n?"
    );
    private static final Pattern IN_VTEXCOORD_DECL = Pattern.compile(
        "(?m)^\\s*layout\\s*\\(\\s*location\\s*=\\s*1\\s*\\)\\s*in\\s+vec2\\s+v_TexCoord\\s*;[^\\n]*\\n?"
    );
    private static final Pattern IN_VFRAGDIST_DECL = Pattern.compile(
        "(?m)^\\s*layout\\s*\\(\\s*location\\s*=\\s*2\\s*\\)\\s*in\\s+vec2\\s+v_FragDistance\\s*;[^\\n]*\\n?"
    );
    private static final Pattern IN_FADE_DECL = Pattern.compile(
        "(?m)^\\s*layout\\s*\\(\\s*location\\s*=\\s*3\\s*\\)\\s*in\\s+float\\s+(v_fadeFactor|fadeFactor)\\s*;[^\\n]*\\n?"
    );
    private static final Pattern OUT_FRAGCOLOR_DECL = Pattern.compile(
        "(?m)^\\s*layout\\s*\\(\\s*location\\s*=\\s*0\\s*\\)\\s*out\\s+vec4\\s+fragColor\\s*;[^\\n]*\\n?"
    );

    private static final Pattern OUT_VCOLOR_DECL = Pattern.compile(
        "(?m)^\\s*layout\\s*\\(\\s*location\\s*=\\s*0\\s*\\)\\s*out\\s+vec4\\s+v_Color\\s*;[^\\n]*\\n?"
    );
    private static final Pattern OUT_VTEXCOORD_DECL = Pattern.compile(
        "(?m)^\\s*layout\\s*\\(\\s*location\\s*=\\s*1\\s*\\)\\s*out\\s+vec2\\s+v_TexCoord\\s*;[^\\n]*\\n?"
    );
    private static final Pattern OUT_FOG_BLOCK_092 = Pattern.compile(
        "(?m)^\\s*#ifdef\\s+USE_FOG\\s*\\n\\s*layout\\s*\\(\\s*location\\s*=\\s*2\\s*\\)\\s*out\\s+vec2\\s+v_FragDistance\\s*;[^\\n]*\\n\\s*layout\\s*\\(\\s*location\\s*=\\s*3\\s*\\)\\s*out\\s+float\\s+fadeFactor\\s*;[^\\n]*\\n\\s*#endif\\s*\\n?"
    );
    private static final Pattern OUT_VFRAGDIST_DECL = Pattern.compile(
        "(?m)^\\s*layout\\s*\\(\\s*location\\s*=\\s*2\\s*\\)\\s*out\\s+vec2\\s+v_FragDistance\\s*;[^\\n]*\\n?"
    );
    private static final Pattern OUT_FADE_DECL = Pattern.compile(
        "(?m)^\\s*layout\\s*\\(\\s*location\\s*=\\s*3\\s*\\)\\s*out\\s+float\\s+(v_fadeFactor|fadeFactor)\\s*;[^\\n]*\\n?"
    );

    private static final Pattern CALC_FINAL_COLOR_HEADER = Pattern.compile(
        "\\bvec4\\s+calculateFinalColor\\s*\\(\\s*vec4\\s+color\\s*\\)\\s*\\{"
    );

    private static final Pattern DISCARD_WORD = Pattern.compile("\\bdiscard\\b");
    private static final Pattern BLOCK_COMMENT = Pattern.compile("/\\*.*?\\*/", Pattern.DOTALL);
    private static final Pattern ALPHA_CUTOUT_IFDEF = Pattern.compile(
        "^\\s*#\\s*(?:ifdef\\s+ALPHA_CUTOUT\\b|if\\s+defined\\s*\\(\\s*ALPHA_CUTOUT\\s*\\))\\s*$"
    );

    private static final Pattern WORD_VTEXCOORD = Pattern.compile("(?<![a-zA-Z0-9_])v_TexCoord(?![a-zA-Z0-9_])");
    private static final Pattern WORD_VCOLOR = Pattern.compile("(?<![a-zA-Z0-9_])v_Color(?![a-zA-Z0-9_])");

    private static final Pattern INCLUDE_DIRECTIVE = Pattern.compile(
        "(?m)^\\s*#\\s*(?:include|moj_import)\\s*[<\"]([^>\"]+)[>\"]"
    );
    private static final Pattern UNIFORM_BLOCK_HEADER = Pattern.compile(
        "(?m)^\\s*(?:layout\\s*\\([^)]*\\)\\s*)?uniform\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*\\{"
    );
    private static final Pattern BLOCK_FIELD_DECL = Pattern.compile(
        "(?m)^\\s*(?:layout\\s*\\([^)]*\\)\\s*)?(?:(?:highp|mediump|lowp|flat|smooth|noperspective)\\s+)*[A-Za-z_][A-Za-z0-9_]*\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*(?:\\[[^\\]]*\\])?\\s*;"
    );
    private static final Pattern STANDALONE_UNIFORM_DECL = Pattern.compile(
        "(?m)^\\s*(?:layout\\s*\\([^)]*\\)\\s*)?uniform\\s+(?:(?:highp|mediump|lowp)\\s+)*[A-Za-z_][A-Za-z0-9_]*\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*(?:\\[[^\\]]*\\])?\\s*;"
    );
    private static final Pattern IO_VARYING_DECL = Pattern.compile(
        "(?m)^\\s*(?:layout\\s*\\([^)]*\\)\\s*)?(?:(?:flat|smooth|noperspective|centroid|sample|invariant|highp|mediump|lowp)\\s+)*(?:in|out)\\s+(?:(?:highp|mediump|lowp)\\s+)*[A-Za-z_][A-Za-z0-9_]*\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*(?:\\[[^\\]]*\\])?\\s*;"
    );
    private static final Pattern TOP_LEVEL_FUNC_DECL = Pattern.compile(
        "(?m)^\\s*(?:(?:highp|mediump|lowp)\\s+)?(?:void|bool|int|uint|float|double|[biud]?vec[234]|d?mat[234](?:x[234])?)\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*\\([^;{}]*\\)\\s*\\{"
    );

    private static final Set<String> KNOWN_TERRAIN_INCLUDES = Set.of(
        "sodium:globals.glsl",
        "sodium:fog.glsl",
        "sodium:chunk_vertex.glsl",
        "sodium:chunk_material.glsl",
        "minecraft:oit.glsl"
    );

    private static final Set<String> KNOWN_TERRAIN_UNIFORM_BLOCKS = Set.of(
        "PC"
    );

    private static final Set<String> KNOWN_TERRAIN_UNIFORMS = Set.of(
        "u_SectionTimeInfo",
        "u_RegionOffset",
        "u_CurrentTime",
        "u_RegionID",
        "u_LightTex",
        "u_BlockTex",
        "u_CameraOffset",
        "u_FadePeriodInv",
        "u_FogColor",
        "u_EnvironmentFog",
        "u_RenderFog",
        "u_UseRGSS",
        "u_TexelSize",
        "u_TexCoordShrink",
        "u_ProjectionMatrix",
        "u_ModelViewMatrix"
    );

    private static final Set<String> KNOWN_TERRAIN_VARYINGS = Set.of(
        "v_Color",
        "v_TexCoord",
        "v_FragDistance",
        "v_fadeFactor",
        "fadeFactor",
        "fragColor",
        "v_BlockPos",
        "v_GreedyFaceId"
    );

    private static final Set<String> KNOWN_TERRAIN_FUNCTIONS = Set.of(
        "_get_relative_chunk_coord",
        "_get_draw_translation",
        "main",
        "calculateFinalColor",
        "sampleNearest",
        "sampleRGSS",
        "getFragDistance",
        "_linearFog",
        "_vert_init"
    );

    private static volatile boolean companionTerrainPatchDetected = false;
    private static volatile boolean companionNoFadeBlocked = false;
    private static final AtomicBoolean COMPANION_PATCH_LOGGED = new AtomicBoolean(false);
    private static final AtomicBoolean COMPANION_NO_FADE_BLOCKED_LOGGED = new AtomicBoolean(false);
    private static final int MAX_TRUSTED_V3_HASHES = 64;
    private static final Set<String> TRUSTED_V3_STANDARD_TERRAIN_FS_HASHES = ConcurrentHashMap.newKeySet();

    private static final String VS_V3_VARYINGS =
        "#if (defined(ALPHA_CUTOUT) && !defined(BOREALIUM_CUTOUT_RGB_COLOR)) || defined(OIT) || defined(OIT_ALPHA_ONLY)\n" +
        "    #ifdef BOREALIUM_FP16_COLOR_IO\n" +
        "layout(location = 0) out mediump vec4 v_Color;\n" +
        "    #else\n" +
        "layout(location = 0) out vec4 v_Color;\n" +
        "    #endif\n" +
        "#else\n" +
        "    #ifdef BOREALIUM_FP16_COLOR_IO\n" +
        "layout(location = 0) out mediump vec3 v_Color;\n" +
        "    #else\n" +
        "layout(location = 0) out vec3 v_Color;\n" +
        "    #endif\n" +
        "#endif\n" +
        "layout(location = 1) out vec2 v_UVorLocal;\n" +
        "#if defined(BOREALIUM_FOG_DISABLED)\n" +
        "// location 2 omitted when fog disabled\n" +
        "#elif defined(BOREALIUM_FOG_PER_VERTEX) && !defined(OIT_ALPHA_ONLY)\n" +
        "    #ifdef BOREALIUM_FP16_COLOR_IO\n" +
        "layout(location = 2) out mediump float v_FogFactor;\n" +
        "    #else\n" +
        "layout(location = 2) out float v_FogFactor;\n" +
        "    #endif\n" +
        "#else\n" +
        "layout(location = 2) out vec2 v_FragDistance;\n" +
        "#endif\n" +
        "#if defined(BOREALIUM_GREEDY_UNIFIED) || defined(BOREALIUM_FADE_BAYER)\n" +
        "layout(location = 3) flat out uint v_PackedMeta;\n" +
        "#elif defined(BOREALIUM_FADE_FOG)\n" +
        "layout(location = 3) flat out float v_fadeFactor;\n" +
        "#endif\n" +
        "#ifdef BOREALIUM_GREEDY_UNIFIED\n" +
        "layout(location = 4) flat out uint v_PackedOrigin;\n" +
        "#endif\n";

    private static final String FS_V3_VARYINGS =
        "#if (defined(ALPHA_CUTOUT) && !defined(BOREALIUM_CUTOUT_RGB_COLOR)) || defined(OIT) || defined(OIT_ALPHA_ONLY)\n" +
        "    #ifdef BOREALIUM_FP16_COLOR_IO\n" +
        "layout(location = 0) in mediump vec4 v_Color;\n" +
        "    #else\n" +
        "layout(location = 0) in vec4 v_Color;\n" +
        "    #endif\n" +
        "#else\n" +
        "    #ifdef BOREALIUM_FP16_COLOR_IO\n" +
        "layout(location = 0) in mediump vec3 v_Color;\n" +
        "    #else\n" +
        "layout(location = 0) in vec3 v_Color;\n" +
        "    #endif\n" +
        "#endif\n" +
        "layout(location = 1) in vec2 v_UVorLocal;\n" +
        "#if defined(BOREALIUM_FOG_DISABLED)\n" +
        "// location 2 omitted when fog disabled\n" +
        "#elif defined(BOREALIUM_FOG_PER_VERTEX) && !defined(OIT_ALPHA_ONLY)\n" +
        "    #ifdef BOREALIUM_FP16_COLOR_IO\n" +
        "layout(location = 2) in mediump float v_FogFactor;\n" +
        "    #else\n" +
        "layout(location = 2) in float v_FogFactor;\n" +
        "    #endif\n" +
        "#else\n" +
        "layout(location = 2) in vec2 v_FragDistance;\n" +
        "#endif\n" +
        "#if defined(BOREALIUM_GREEDY_UNIFIED) || defined(BOREALIUM_FADE_BAYER)\n" +
        "layout(location = 3) flat in uint v_PackedMeta;\n" +
        "#elif defined(BOREALIUM_FADE_FOG)\n" +
        "layout(location = 3) flat in float v_fadeFactor;\n" +
        "#endif\n" +
        "#ifdef BOREALIUM_GREEDY_UNIFIED\n" +
        "layout(location = 4) flat in uint v_PackedOrigin;\n" +
        "#endif\n";

    private static final String FS_V3_OUT_FRAGCOLOR =
        "#ifdef BOREALIUM_FP16_COLOR_IO\n" +
        "layout(location = 0) out mediump vec4 fragColor;\n" +
        "#else\n" +
        "layout(location = 0) out vec4 fragColor;\n" +
        "#endif\n";

    private static final String FS_V3_CALC_FINAL_COLOR =
        "#ifndef OIT_ALPHA_ONLY\n" +
        "vec4 calculateFinalColor(vec4 color) {\n" +
        "    #ifdef OIT_ACCUMULATE\n" +
        "        color = sampleColorForAccumulation(color);\n" +
        "        vec4 fogColor = vec4(u_FogColor.rgb * color.a, u_FogColor.a);\n" +
        "    #else\n" +
        "        vec4 fogColor = u_FogColor;\n" +
        "    #endif\n" +
        "\n" +
        "    #if defined(BOREALIUM_FADE_FOG) && defined(BOREALIUM_GREEDY_UNIFIED)\n" +
        "        float factor = float((v_PackedMeta >> 5u) & 0xFFFFu) * (1.0 / 65535.0);\n" +
        "    #elif defined(BOREALIUM_FADE_FOG)\n" +
        "        float factor = v_fadeFactor;\n" +
        "    #else\n" +
        "        float factor = 1.0;\n" +
        "    #endif\n" +
        "\n" +
        "    #if defined(BOREALIUM_FOG_DISABLED)\n" +
        "        return borealiumBranchlessFogFromFactor(color, 0.0, fogColor, factor);\n" +
        "    #elif defined(BOREALIUM_FOG_PER_VERTEX)\n" +
        "        return borealiumBranchlessFogFromFactor(color, v_FogFactor, fogColor, factor);\n" +
        "    #else\n" +
        "        return borealiumBranchlessFog(color, v_FragDistance, fogColor, u_EnvironmentFog, u_RenderFog, factor);\n" +
        "    #endif\n" +
        "}\n" +
        "#endif\n";

    private static final String FS_V3_STANDARD_MAIN =
        "void main() {\n" +
        "#if defined(BOREALIUM_GREEDY_UNIFIED) || defined(BOREALIUM_FADE_BAYER)\n" +
        "    uint meta = v_PackedMeta;\n" +
        "#endif\n" +
        "#if defined(BOREALIUM_FADE_BAYER) && !defined(OIT_ALPHA_ONLY)\n" +
        "    BOREALIUM_BAYER_DISCARD(meta)\n" +
        "#endif\n" +
        "\n" +
        "    vec4 color;\n" +
        "#ifdef BOREALIUM_GREEDY_UNIFIED\n" +
        "    #ifdef BOREALIUM_GREEDY_TEXEL_UNPACK\n" +
        "        #ifdef BOREALIUM_EXACT_NEAREST\n" +
        "    vec2 uv = v_UVorLocal;\n" +
        "    vec2 du = dFdx(uv);\n" +
        "    vec2 dv = dFdy(uv);\n" +
        "        #endif\n" +
        "        #ifdef BOREALIUM_FADE_NONE\n" +
        "    bool _b_isGreedy = (meta != 0u);\n" +
        "        #else\n" +
        "    bool _b_isGreedy = ((meta & 1u) != 0u);\n" +
        "        #endif\n" +
        "        #if defined(BOREALIUM_EXACT_NEAREST) && defined(GL_EXT_control_flow_attributes)\n" +
        "    [[dont_flatten]]\n" +
        "        #endif\n" +
        "    if (_b_isGreedy) {\n" +
        "        #ifdef BOREALIUM_GREEDY_VS_PREFLIP\n" +
        "            #ifdef BOREALIUM_FADE_NONE\n" +
        "        float tilePx = uintBitsToFloat(meta);\n" +
        "            #else\n" +
        "        float tilePx = float(64u >> ((meta >> 1u) & 3u));\n" +
        "            #endif\n" +
        "        vec2 loc = fract(v_UVorLocal);\n" +
        "        vec2 originPx = vec2(uvec2(v_PackedOrigin & 0xFFFFu, v_PackedOrigin >> 16u));\n" +
        "        vec2 localPx = clamp(loc * tilePx, vec2(0.5), vec2(tilePx - 0.5));\n" +
        "        vec2 tileUV = (originPx + localPx) * u_TexelSize;\n" +
        "        vec2 gradScale = tilePx * u_TexelSize;\n" +
        "        #else\n" +
        "            #ifdef BOREALIUM_FADE_NONE\n" +
        "        vec2 signedPx = BOREALIUM_TILE_TEXELS(meta);\n" +
        "        float tilePx = abs(signedPx.x);\n" +
        "            #else\n" +
        "        float tilePx = float(64u >> ((meta >> 1u) & 3u));\n" +
        "        vec2 signedPx = mix(vec2(tilePx), vec2(-tilePx), bvec2((meta & 8u) != 0u, (meta & 16u) != 0u));\n" +
        "            #endif\n" +
        "        vec2 loc = fract(v_UVorLocal);\n" +
        "        vec2 originPx = vec2(uvec2(v_PackedOrigin & 0xFFFFu, v_PackedOrigin >> 16u));\n" +
        "        vec2 localPx = clamp(BOREALIUM_FMA(loc, signedPx, max(-signedPx, vec2(0.0))), vec2(0.5), vec2(tilePx - 0.5));\n" +
        "        vec2 tileUV = (originPx + localPx) * u_TexelSize;\n" +
        "        vec2 gradScale = signedPx * u_TexelSize;\n" +
        "        #endif\n" +
        "        #ifdef BOREALIUM_EXACT_NEAREST\n" +
        "        uv = tileUV;\n" +
        "        du *= gradScale;\n" +
        "        dv *= gradScale;\n" +
        "        #else\n" +
        "        color = textureGrad(u_BlockTex, tileUV, dFdx(v_UVorLocal) * gradScale, dFdy(v_UVorLocal) * gradScale);\n" +
        "        #endif\n" +
        "    }\n" +
        "        #ifdef BOREALIUM_EXACT_NEAREST\n" +
        "    color = sampleNearest(u_BlockTex, uv, u_TexelSize, du, dv, sqrt(du * du + dv * dv));\n" +
        "        #else\n" +
        "    else {\n" +
        "            #if defined(BOREALIUM_USE_RGSS)\n" +
        "        color = borealiumSampleRGSS_EarlyOut(u_BlockTex, v_UVorLocal, u_TexelSize);\n" +
        "            #else\n" +
        "        color = texture(u_BlockTex, v_UVorLocal);\n" +
        "            #endif\n" +
        "    }\n" +
        "        #endif\n" +
        "    #else\n" +
        "    if ((meta & 1u) != 0u) {\n" +
        "        vec2 tileSize = float(64u >> ((meta >> 1u) & 3u)) * u_TexelSize;\n" +
        "        vec2 shrinkBias = mix(vec2(-1.0), vec2(1.0), bvec2((v_PackedOrigin & 0x8000u) != 0u, (v_PackedOrigin & 0x80000000u) != 0u)) * u_TexCoordShrink;\n" +
        "        vec2 centerUV = BOREALIUM_FMA(vec2(v_PackedOrigin & 0x7FFFu, (v_PackedOrigin >> 16u) & 0x7FFFu), vec2(1.0 / 32768.0), shrinkBias);\n" +
        "        vec2 tileOrigin = BOREALIUM_FMA(tileSize, vec2(-0.5), centerUV);\n" +
        "        vec2 loc = fract(v_UVorLocal);\n" +
        "        #ifdef BOREALIUM_GREEDY_VS_PREFLIP\n" +
        "        vec2 halfTexel = 0.5 * u_TexelSize;\n" +
        "        vec2 uv = tileOrigin + clamp(loc * tileSize, halfTexel, tileSize - halfTexel);\n" +
        "        vec2 du = dFdx(v_UVorLocal) * tileSize;\n" +
        "        vec2 dv = dFdy(v_UVorLocal) * tileSize;\n" +
        "        #else\n" +
        "        bvec2 flips = bvec2((meta & 8u) != 0u, (meta & 16u) != 0u);\n" +
        "        loc = mix(loc, 1.0 - loc, flips);\n" +
        "        vec2 halfTexel = 0.5 * u_TexelSize;\n" +
        "        vec2 uv = tileOrigin + clamp(loc * tileSize, halfTexel, tileSize - halfTexel);\n" +
        "        vec2 sf = mix(vec2(1.0), vec2(-1.0), flips);\n" +
        "        vec2 du = dFdx(v_UVorLocal) * sf * tileSize;\n" +
        "        vec2 dv = dFdy(v_UVorLocal) * sf * tileSize;\n" +
        "        #endif\n" +
        "        #ifdef BOREALIUM_EXACT_NEAREST\n" +
        "        color = sampleNearest(u_BlockTex, uv, u_TexelSize, du, dv, sqrt(du * du + dv * dv));\n" +
        "        #else\n" +
        "        color = textureGrad(u_BlockTex, uv, du, dv);\n" +
        "        #endif\n" +
        "    } else {\n" +
        "        #if defined(BOREALIUM_USE_RGSS)\n" +
        "        color = borealiumSampleRGSS_EarlyOut(u_BlockTex, v_UVorLocal, u_TexelSize);\n" +
        "        #elif defined(BOREALIUM_EXACT_NEAREST)\n" +
        "        color = sampleNearest(u_BlockTex, v_UVorLocal, u_TexelSize);\n" +
        "        #else\n" +
        "        color = texture(u_BlockTex, v_UVorLocal);\n" +
        "        #endif\n" +
        "    }\n" +
        "    #endif\n" +
        "#else\n" +
        "    #if defined(BOREALIUM_USE_RGSS)\n" +
        "    color = borealiumSampleRGSS_EarlyOut(u_BlockTex, v_UVorLocal, u_TexelSize);\n" +
        "    #elif defined(BOREALIUM_EXACT_NEAREST)\n" +
        "    color = sampleNearest(u_BlockTex, v_UVorLocal, u_TexelSize);\n" +
        "    #else\n" +
        "    color = texture(u_BlockTex, v_UVorLocal);\n" +
        "    #endif\n" +
        "#endif\n" +
        "\n" +
        "#ifdef ALPHA_CUTOUT\n" +
        "    #if defined(BOREALIUM_CUTOUT_RGB_COLOR) && !defined(OIT) && !defined(OIT_ALPHA_ONLY) && !defined(OIT_ACCUMULATE)\n" +
        "    if (color.a < ALPHA_CUTOUT) {\n" +
        "        discard;\n" +
        "    }\n" +
        "    color.rgb *= v_Color;\n" +
        "    fragColor = calculateFinalColor(color);\n" +
        "    #else\n" +
        "    float outAlpha = color.a * v_Color.a;\n" +
        "    if (outAlpha < ALPHA_CUTOUT) {\n" +
        "        discard;\n" +
        "    }\n" +
        "    #ifdef OIT_ALPHA_ONLY\n" +
        "    executeAlphaOnlyPhase(gl_FragCoord.z, outAlpha);\n" +
        "    #else\n" +
        "    color = vec4(color.rgb * v_Color.rgb, outAlpha);\n" +
        "    fragColor = calculateFinalColor(color);\n" +
        "    #endif\n" +
        "    #endif\n" +
        "#elif defined(OIT_ALPHA_ONLY)\n" +
        "    executeAlphaOnlyPhase(gl_FragCoord.z, color.a * v_Color.a);\n" +
        "#elif defined(OIT)\n" +
        "    color *= v_Color;\n" +
        "    fragColor = calculateFinalColor(color);\n" +
        "#else\n" +
        "    color.rgb *= v_Color;\n" +
        "    fragColor = calculateFinalColor(color);\n" +
        "#endif\n" +
        "}\n";

    private BorealiumShaderTransformer() {}

    public static boolean isCompanionTerrainPatchDetected() {
        return companionTerrainPatchDetected;
    }

    public static boolean isCompanionNoFadeBlocked() {
        return companionNoFadeBlocked;
    }

    /**
     * Pure read-only check for unrecognized companion terrain shader patches in {@code source}
     * (safe to call even when Track 2 V3 shader optimization is disabled).
     */
    public static boolean hasUnrecognizedCompanionPatch(String source) {
        if (source == null || source.isEmpty()) {
            return false;
        }
        return findUnrecognizedCompanionPatch(normalizeLineEndings(source)) != null;
    }

    static void resetCompanionPatchDetectionForTesting() {
        companionTerrainPatchDetected = false;
        companionNoFadeBlocked = false;
        COMPANION_PATCH_LOGGED.set(false);
        COMPANION_NO_FADE_BLOCKED_LOGGED.set(false);
        TRUSTED_V3_STANDARD_TERRAIN_FS_HASHES.clear();
    }

    /**
     * Returns {@code true} iff {@code source} is an exact Track 2 V3 standard-main terrain
     * fragment shader produced by {@link #transform} from a verified stock/known Sodium shader
     * (never set for companion custom-main fallbacks or unrecognized patches).
     */
    public static boolean isTrustedV3StandardTerrainFragment(String source) {
        if (source == null || source.isEmpty() || TRUSTED_V3_STANDARD_TERRAIN_FS_HASHES.isEmpty()) {
            return false;
        }
        String sha = org.aurora.borealium.shader2.VanillaShaderFingerprints.sha256Hex(normalizeLineEndings(source));
        return TRUSTED_V3_STANDARD_TERRAIN_FS_HASHES.contains(sha);
    }

    public static String transform(String name, String source, ShaderType type, ShaderDefines defines) {
        if (source == null || type == null || !isSodiumTerrainShader(name)) {
            return source;
        }
        if (ShaderPackCompatGuard.isExternalShaderPackActive() || !hasAnyV3Define(defines)) {
            return source;
        }
        String normalized = normalizeLineEndings(source);
        if (companionTerrainPatchDetected) {
            return handleCompanionTerrainShader(source, normalized, type, defines);
        }
        String unrecognized = findUnrecognizedCompanionPatch(normalized);
        if (unrecognized != null) {
            companionTerrainPatchDetected = true;
            if (COMPANION_PATCH_LOGGED.compareAndSet(false, true)) {
                LOGGER.warn(
                    "Detected unrecognized companion terrain shader patch ({}) in {}; standing down Track 2 V3 varying rewrite while keeping surgical companion NO_FADE HSR available",
                    unrecognized, name
                );
            }
            BorealiumShaderOptimizer.invalidatePipelines();
            return handleCompanionTerrainShader(source, normalized, type, defines);
        }

        return transformUncheckedNormalized(normalized, type, defines);
    }

    private static String handleCompanionTerrainShader(
        String rawSource,
        String normalized,
        ShaderType type,
        ShaderDefines defines
    ) {
        if (type != ShaderType.FRAGMENT || companionNoFadeBlocked || defines == null) {
            return rawSource;
        }
        Set<String> flags = defines.flags();
        boolean wantStripBayer = flags.contains(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
            || (flags.contains(BorealiumShaderOptimizer.DEFINE_FADE_FOG)
                && BorealiumShaderOptimizer.isSgVulkaniteLoaded()
                && !BorealiumShaderOptimizer.isSgVulkaniteFadeActive());
        if (!wantStripBayer) {
            return rawSource;
        }
        return transformCompanionNoFadeFragment(rawSource, normalized, flags);
    }

    /**
     * Companion-safe surgical {@code NO_FADE} transform: preserves all companion-mod declarations,
     * varyings, and logic (e.g. Polydium lobby-reveal) 100% verbatim while stripping ONLY
     * SGVulkanite's injected Bayer {@code discard;} block so SOLID terrain has zero {@code discard;}
     * and regains {@code AGX_PASS_TYPE_OPAQUE} hardware TBDR HSR.
     *
     * <p>If an unstrippable non-cutout {@code discard;} remains after stripping
     * {@link #SGVK_FS_BAYER_BLOCK}, sets {@link #companionNoFadeBlocked} and returns the original
     * shader untouched.</p>
     */
    static String transformCompanionNoFadeFragment(String rawSource, String normalized, Set<String> defineFlags) {
        Matcher bayerMatcher = SGVK_FS_BAYER_BLOCK.matcher(normalized);
        boolean hadBayerBlock = bayerMatcher.find();
        String work = hadBayerBlock ? bayerMatcher.replaceAll("") : normalized;

        if (hasNonCutoutDiscard(work)) {
            companionNoFadeBlocked = true;
            if (COMPANION_NO_FADE_BLOCKED_LOGGED.compareAndSet(false, true)) {
                LOGGER.warn(
                    "Companion terrain fragment shader retains an unstrippable non-cutout discard; disabling NO_FADE split"
                );
            }
            BorealiumShaderOptimizer.invalidatePipelines();
            return rawSource;
        }

        boolean fastNearest = defineFlags != null
            && defineFlags.contains(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
            && !defineFlags.contains(BorealiumShaderOptimizer.DEFINE_EXACT_NEAREST)
            && !defineFlags.contains(BorealiumShaderOptimizer.DEFINE_USE_RGSS);
        if (fastNearest) {
            Matcher directNearest = DIRECT_SAMPLE_NEAREST_STMT.matcher(work);
            if (directNearest.find() && "v_TexCoord".equals(directNearest.group(1).trim())) {
                work = work.substring(0, directNearest.start())
                    + "vec4 color = texture(u_BlockTex, v_TexCoord);"
                    + work.substring(directNearest.end());
            }
        }

        return work.equals(normalized) ? rawSource : work;
    }

    public static String transformUnchecked(String source, ShaderType type) {
        return transformUnchecked(source, type, null);
    }

    public static String transformUnchecked(String source, ShaderType type, ShaderDefines defines) {
        return transformUncheckedNormalized(normalizeLineEndings(source), type, defines);
    }

    private static String transformUncheckedNormalized(String normalized, ShaderType type, ShaderDefines defines) {
        return switch (type) {
            case FRAGMENT -> transformFragment(normalized, defines);
            case VERTEX -> transformVertex(normalized, defines);
        };
    }

    /**
     * Scans top-level GLSL declarations (includes, uniform blocks &amp; fields, standalone uniforms,
     * in/out varyings, and helper functions) for companion-mod injections outside Sodium 0.9.2/0.9.4,
     * SGVulkanite, and greedy_meshing (e.g. Polydium lobby-reveal).
     *
     * @return description of the first unrecognized declaration, or {@code null} if clean
     */
    static String findUnrecognizedCompanionPatch(String src) {
        if (src == null || src.isEmpty()) {
            return null;
        }
        String cleaned = stripComments(src);

        // 1. Check #include / #moj_import directives
        Matcher inc = INCLUDE_DIRECTIVE.matcher(cleaned);
        while (inc.find()) {
            String target = inc.group(1).trim();
            if (!KNOWN_TERRAIN_INCLUDES.contains(target)) {
                return "include:" + target;
            }
        }

        // 2. Check uniform blocks and their member fields (e.g. PC { ... } or custom UBOs)
        Matcher ub = UNIFORM_BLOCK_HEADER.matcher(cleaned);
        while (ub.find()) {
            String blockName = ub.group(1);
            if (!KNOWN_TERRAIN_UNIFORM_BLOCKS.contains(blockName)) {
                return "uniform-block:" + blockName;
            }
            int openBrace = ub.end() - 1;
            int closeBrace = findMatchingBrace(cleaned, openBrace);
            if (closeBrace > openBrace) {
                String body = cleaned.substring(openBrace + 1, closeBrace);
                Matcher fieldMatcher = BLOCK_FIELD_DECL.matcher(body);
                while (fieldMatcher.find()) {
                    String fieldName = fieldMatcher.group(1);
                    if (!KNOWN_TERRAIN_UNIFORMS.contains(fieldName)) {
                        return "uniform-field:" + blockName + "." + fieldName;
                    }
                }
            }
        }

        // 3. Build top-level-only view (mask out brace-enclosed bodies so local vars inside functions are ignored)
        String topLevel = blankBraceBodies(cleaned);

        Matcher su = STANDALONE_UNIFORM_DECL.matcher(topLevel);
        while (su.find()) {
            String uName = su.group(1);
            if (!KNOWN_TERRAIN_UNIFORMS.contains(uName)) {
                return "uniform:" + uName;
            }
        }

        Matcher io = IO_VARYING_DECL.matcher(topLevel);
        while (io.find()) {
            String vName = io.group(1);
            if (!KNOWN_TERRAIN_VARYINGS.contains(vName)) {
                return "varying:" + vName;
            }
        }

        Matcher fn = TOP_LEVEL_FUNC_DECL.matcher(topLevel);
        while (fn.find()) {
            String fName = fn.group(1);
            if (!KNOWN_TERRAIN_FUNCTIONS.contains(fName)) {
                return "function:" + fName;
            }
        }

        return null;
    }

    private static String stripComments(String src) {
        String noBlock = BLOCK_COMMENT.matcher(src).replaceAll(" ");
        StringBuilder sb = new StringBuilder(noBlock.length());
        int len = noBlock.length();
        boolean inLine = false;
        for (int i = 0; i < len; i++) {
            char c = noBlock.charAt(i);
            if (inLine) {
                if (c == '\n') {
                    inLine = false;
                    sb.append('\n');
                }
                continue;
            }
            if (c == '/' && i + 1 < len && noBlock.charAt(i + 1) == '/') {
                inLine = true;
                i++;
                continue;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static String blankBraceBodies(String cleaned) {
        StringBuilder sb = new StringBuilder(cleaned.length());
        int depth = 0;
        for (int i = 0; i < cleaned.length(); i++) {
            char c = cleaned.charAt(i);
            if (c == '{') {
                if (depth == 0) {
                    sb.append('{');
                }
                depth++;
            } else if (c == '}') {
                if (depth > 0) {
                    depth--;
                }
                if (depth == 0) {
                    sb.append('}');
                }
            } else if (depth == 0 || c == '\n') {
                sb.append(c);
            } else {
                sb.append(' ');
            }
        }
        return sb.toString();
    }

    public static String getTbdrIncludeSource() {
        return TBDR_INCLUDE_SOURCE;
    }

    /**
     * Detects any {@code discard} statement outside Sodium's {@code #ifdef ALPHA_CUTOUT ... #endif}
     * block (such as SGVulkanite's Bayer-dithered chunk fade-in discard).
     */
    static boolean hasNonCutoutDiscard(String src) {
        if (src == null || !src.contains("discard")) {
            return false;
        }
        String withoutBlockComments = BLOCK_COMMENT.matcher(src).replaceAll(" ");
        String[] lines = withoutBlockComments.split("\n", -1);

        int depth = 0;
        int cutoutDepth = -1;
        boolean inCutoutThenBranch = false;

        for (String rawLine : lines) {
            int lineCommentIdx = rawLine.indexOf("//");
            String line = (lineCommentIdx >= 0) ? rawLine.substring(0, lineCommentIdx) : rawLine;
            String trimmed = line.trim();

            if (trimmed.startsWith("#")) {
                if (trimmed.matches("^#\\s*(if|ifdef|ifndef)\\b.*")) {
                    depth++;
                    if (!inCutoutThenBranch && ALPHA_CUTOUT_IFDEF.matcher(trimmed).matches()) {
                        cutoutDepth = depth;
                        inCutoutThenBranch = true;
                    }
                } else if (trimmed.matches("^#\\s*(else|elif)\\b.*")) {
                    if (inCutoutThenBranch && depth == cutoutDepth) {
                        inCutoutThenBranch = false;
                    }
                } else if (trimmed.matches("^#\\s*endif\\b.*")) {
                    if (inCutoutThenBranch && depth == cutoutDepth) {
                        inCutoutThenBranch = false;
                        cutoutDepth = -1;
                    }
                    if (depth > 0) {
                        depth--;
                    }
                }
                continue;
            }

            if (!inCutoutThenBranch && DISCARD_WORD.matcher(line).find()) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSodiumTerrainShader(String name) {
        return SODIUM_TERRAIN_SHADER.equals(name)
            || "sodium:blocks/block_layer_opaque.fsh".equals(name)
            || "sodium:blocks/block_layer_opaque.vsh".equals(name);
    }

    private static boolean hasAnyV3Define(ShaderDefines defines) {
        if (defines == null || defines.isEmpty()) {
            return false;
        }
        Set<String> flags = defines.flags();
        return flags.contains(BorealiumShaderOptimizer.DEFINE_V3)
            || flags.contains(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
            || flags.contains(BorealiumShaderOptimizer.DEFINE_FADE_BAYER)
            || flags.contains(BorealiumShaderOptimizer.DEFINE_FADE_FOG)
            || flags.contains(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
            || flags.contains(BorealiumShaderOptimizer.DEFINE_EXACT_NEAREST)
            || flags.contains(BorealiumShaderOptimizer.DEFINE_USE_RGSS)
            || flags.contains(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED)
            || flags.contains(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
            || flags.contains(BorealiumShaderOptimizer.DEFINE_CUTOUT_RGB_COLOR)
            || flags.contains(BorealiumShaderOptimizer.DEFINE_REGION_TABLE_UBO);
    }

    private static String transformVertex(String src, ShaderDefines defines) {
        String chunkVertexInclude = "#include <sodium:chunk_vertex.glsl>";
        if (!src.contains(chunkVertexInclude)) {
            return warnAndFallback(src, "chunk_vertex include");
        }
        if (!OUT_VCOLOR_DECL.matcher(src).find() || !OUT_VTEXCOORD_DECL.matcher(src).find()) {
            return warnAndFallback(src, "vertex out v_Color/v_TexCoord");
        }

        boolean sodium094Layout = src.contains("v_fadeFactor");
        boolean hasCameraOffset = src.contains("u_CameraOffset");
        boolean sourceHasGreedy = src.contains("v_GreedyFaceId");
        boolean explicitVanillaOnly = defines != null
            && defines.flags().contains(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
            && !defines.flags().contains(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED);
        boolean wantRegionTable = defines != null
            && defines.flags().contains(BorealiumShaderOptimizer.DEFINE_REGION_TABLE_UBO);

        StringBuilder preamble = new StringBuilder(256);
        preamble.append("#define BOREALIUM_VERTEX_SHADER 1\n");
        if (sodium094Layout) {
            preamble.append("#define BOREALIUM_ALWAYS_FOG 1\n");
        }
        if (BorealiumShaderOptimizer.isGreedyTexelUnpackEnabled()) {
            preamble.append("#define BOREALIUM_GREEDY_TEXEL_UNPACK 1\n");
        }
        if (BorealiumShaderOptimizer.isGreedyVsPreFlipEnabled()) {
            preamble.append("#define BOREALIUM_GREEDY_VS_PREFLIP 1\n");
        }
        if (BorealiumShaderOptimizer.isTerrainFp16ColorIoEnabled()) {
            preamble.append("#if !defined(OIT) && !defined(OIT_ALPHA_ONLY) && !defined(OIT_ACCUMULATE)\n");
            preamble.append("#define BOREALIUM_FP16_COLOR_IO 1\n");
            preamble.append("precision highp float;\n");
            preamble.append("precision highp int;\n");
            preamble.append("#endif\n");
        }
        if (sourceHasGreedy && !explicitVanillaOnly) {
            preamble.append("#undef BOREALIUM_VANILLA_ONLY\n");
            preamble.append("#ifndef BOREALIUM_GREEDY_UNIFIED\n");
            preamble.append("#define BOREALIUM_GREEDY_UNIFIED 1\n");
            preamble.append("#endif\n");
        }

        String work = insertAfterDirectiveBlock(src, preamble.toString());

        boolean regionTableRewritten = false;
        if (wantRegionTable) {
            Matcher pcMatcher = PC_PUSH_CONSTANT_BLOCK.matcher(work);
            if (pcMatcher.find()) {
                String originalPc = pcMatcher.group();
                String replacement =
                    "#ifdef BOREALIUM_REGION_TABLE_UBO\n" +
                    "struct BorealiumRegionEntry {\n" +
                    "    vec4 offset;\n" +
                    "    uvec4 timeAndId;\n" +
                    "};\n" +
                    "layout(std140) uniform u_RegionTable {\n" +
                    "    BorealiumRegionEntry u_Regions[256];\n" +
                    "};\n" +
                    "#else\n" +
                    originalPc + "\n" +
                    "#endif";
                work = work.substring(0, pcMatcher.start()) + replacement + work.substring(pcMatcher.end());
                work = upgradeVersionTo460(work);
                regionTableRewritten = true;
            }
        }

        int cvIdx = work.indexOf(chunkVertexInclude);
        int insertPos = cvIdx + chunkVertexInclude.length();
        work = work.substring(0, insertPos)
            + "\n\n"
            + TBDR_INCLUDE_SOURCE
            + "\n"
            + work.substring(insertPos);

        // Strip greedy_meshing's extra varyings (v_BlockPos, v_GreedyFaceId)
        work = GREEDY_VARYING_DECL.matcher(work).replaceAll("");

        // Remove Sodium's legacy outputs BEFORE inserting VS_V3_VARYINGS so regexes never match our own decls
        work = OUT_VTEXCOORD_DECL.matcher(work).replaceFirst("");
        Matcher fog092 = OUT_FOG_BLOCK_092.matcher(work);
        if (fog092.find()) {
            work = fog092.replaceFirst("");
        } else {
            work = OUT_VFRAGDIST_DECL.matcher(work).replaceFirst("");
            work = OUT_FADE_DECL.matcher(work).replaceFirst("");
        }
        work = OUT_VCOLOR_DECL.matcher(work).replaceFirst(Matcher.quoteReplacement(VS_V3_VARYINGS));

        // Replace void main() { ... } with Track 2 V3 vertex main
        Matcher mainMatcher = MAIN_HEADER.matcher(work);
        if (!mainMatcher.find()) {
            return warnAndFallback(src, "vertex main");
        }
        int mainStart = mainMatcher.start();
        int openBrace = mainMatcher.end() - 1;
        int closeBrace = findMatchingBrace(work, openBrace);
        if (closeBrace < 0) {
            return warnAndFallback(src, "vertex main closing brace");
        }

        String v3VertexMain = buildV3VertexMain(hasCameraOffset, regionTableRewritten);
        return work.substring(0, mainStart) + v3VertexMain + work.substring(closeBrace + 1);
    }

    private static String upgradeVersionTo460(String src) {
        Matcher m = VERSION_DIRECTIVE.matcher(src);
        if (!m.find()) {
            return src;
        }
        int ver = Integer.parseInt(m.group(2));
        if (ver >= 460) {
            return src;
        }
        return src.substring(0, m.start())
            + m.group(1) + "460 core\n"
            + src.substring(m.end());
    }

    private static String buildV3VertexMain(boolean hasCameraOffset, boolean regionTableRewritten) {
        String positionStmt = hasCameraOffset
            ? "    vec3 position = (_vert_position + translation) - u_CameraOffset;\n"
            : "    vec3 position = _vert_position + translation;\n";

        String regionHeaderLoad;
        String regionOffsetExpr;
        String currentTimeExpr;
        String regionIdExpr;
        if (regionTableRewritten) {
            regionHeaderLoad =
                "#if defined(BOREALIUM_REGION_TABLE_UBO) && defined(VULKAN)\n" +
                "    uint _b_regIdx = uint(gl_BaseInstance);\n" +
                "    vec3 _b_regionOffset = u_Regions[_b_regIdx].offset.xyz;\n" +
                "#if defined(BOREALIUM_FADE_BAYER) || defined(BOREALIUM_FADE_FOG)\n" +
                "    uvec2 _b_regTimeId = u_Regions[_b_regIdx].timeAndId.xy;\n" +
                "    int _b_currentTime = int(_b_regTimeId.x);\n" +
                "    uint _b_regionId = _b_regTimeId.y;\n" +
                "#endif\n" +
                "#else\n" +
                "    vec3 _b_regionOffset = u_RegionOffset;\n" +
                "#if defined(BOREALIUM_FADE_BAYER) || defined(BOREALIUM_FADE_FOG)\n" +
                "    int _b_currentTime = u_CurrentTime;\n" +
                "    uint _b_regionId = u_RegionID;\n" +
                "#endif\n" +
                "#endif\n";
            regionOffsetExpr = "_b_regionOffset";
            currentTimeExpr = "_b_currentTime";
            regionIdExpr = "_b_regionId";
        } else {
            regionHeaderLoad = "";
            regionOffsetExpr = "u_RegionOffset";
            currentTimeExpr = "u_CurrentTime";
            regionIdExpr = "u_RegionID";
        }

        return "void main() {\n" +
            "    _vert_init();\n" +
            "\n" +
            regionHeaderLoad +
            "    vec3 translation = " + regionOffsetExpr + " + _get_draw_translation(_draw_id);\n" +
            positionStmt +
            "\n" +
            "#if defined(BOREALIUM_FOG_DISABLED)\n" +
            "    // distance fog disabled\n" +
            "#elif defined(BOREALIUM_FOG_PER_VERTEX) && !defined(OIT_ALPHA_ONLY)\n" +
            "    #if defined(USE_FOG) || defined(BOREALIUM_ALWAYS_FOG)\n" +
            "    v_FogFactor = borealiumBranchlessFogFactor(getFragDistance(position), u_EnvironmentFog, u_RenderFog);\n" +
            "    #else\n" +
            "    v_FogFactor = 0.0;\n" +
            "    #endif\n" +
            "#else\n" +
            "    #if defined(USE_FOG) || defined(BOREALIUM_ALWAYS_FOG)\n" +
            "    v_FragDistance = getFragDistance(position);\n" +
            "    #else\n" +
            "    v_FragDistance = vec2(0.0);\n" +
            "    #endif\n" +
            "#endif\n" +
            "\n" +
            "    vec2 uvOrLocal = BOREALIUM_FMA(_vert_tex_diffuse_coord_bias, u_TexCoordShrink, _vert_tex_diffuse_coord);\n" +
            "#ifdef BOREALIUM_GREEDY_UNIFIED\n" +
            "    uint gmRaw = uint(round(_vert_color.a * 255.0));\n" +
            "    bool isGreedy = (gmRaw >= 234u && gmRaw <= 251u);\n" +
            "    uint meta = 0u;\n" +
            "    #ifdef BOREALIUM_GREEDY_TEXEL_UNPACK\n" +
            "    uint packedOrigin = 0u;\n" +
            "    #endif\n" +
            "    if (isGreedy) {\n" +
            "        uint gid = gmRaw - 234u;\n" +
            "        uint sc = gid / 6u;\n" +
            "        uint face = gid - sc * 6u;\n" +
            "        uint flipU = (face == 2u || face == 5u) ? 1u : 0u;\n" +
            "        uint flipV = (face != 1u) ? 1u : 0u;\n" +
            "    #ifdef BOREALIUM_GREEDY_TEXEL_UNPACK\n" +
            "        float tilePx = float(64u >> sc);\n" +
            "        vec2 tileOriginUV = BOREALIUM_FMA(tilePx * u_TexelSize, vec2(-0.5), uvOrLocal);\n" +
            "        uvec2 originPx = uvec2(clamp(round(tileOriginUV / u_TexelSize), vec2(0.0), vec2(65535.0)));\n" +
            "        packedOrigin = (originPx.x & 0xFFFFu) | (originPx.y << 16u);\n" +
            "        #ifdef BOREALIUM_FADE_NONE\n" +
            "            #ifdef BOREALIUM_GREEDY_VS_PREFLIP\n" +
            "        meta = floatBitsToUint(tilePx);\n" +
            "            #else\n" +
            "        meta = (0x54005400u - sc * 0x04000400u) | (flipU << 15u) | (flipV << 31u);\n" +
            "            #endif\n" +
            "        #else\n" +
            "            #ifdef BOREALIUM_GREEDY_VS_PREFLIP\n" +
            "        meta = 1u | (sc << 1u);\n" +
            "            #else\n" +
            "        meta = 1u | (sc << 1u) | (flipU << 3u) | (flipV << 4u);\n" +
            "            #endif\n" +
            "        #endif\n" +
            "    #else\n" +
            "        #ifdef BOREALIUM_GREEDY_VS_PREFLIP\n" +
            "        meta = 1u | (sc << 1u);\n" +
            "        #else\n" +
            "        meta = 1u | (sc << 1u) | (flipU << 3u) | (flipV << 4u);\n" +
            "        #endif\n" +
            "    #endif\n" +
            "        vec2 rawLocal = (face < 2u) ? _vert_position.xz : ((face < 4u) ? _vert_position.xy : _vert_position.zy);\n" +
            "    #ifdef BOREALIUM_GREEDY_VS_PREFLIP\n" +
            "        uvOrLocal = vec2((flipU != 0u) ? -rawLocal.x : rawLocal.x, (flipV != 0u) ? -rawLocal.y : rawLocal.y);\n" +
            "    #else\n" +
            "        uvOrLocal = rawLocal;\n" +
            "    #endif\n" +
            "    }\n" +
            "    #ifdef BOREALIUM_GREEDY_TEXEL_UNPACK\n" +
            "    v_PackedOrigin = packedOrigin;\n" +
            "    #else\n" +
            "    v_PackedOrigin = (a_TexCoord.x & 0xFFFFu) | ((a_TexCoord.y & 0xFFFFu) << 16u);\n" +
            "    #endif\n" +
            "#elif defined(BOREALIUM_FADE_BAYER)\n" +
            "    uint meta = 0u;\n" +
            "#endif\n" +
            "\n" +
            "#if defined(BOREALIUM_FADE_BAYER)\n" +
            "    int chunkFade = texelFetch(u_SectionTimeInfo, int((" + regionIdExpr + " * 256u) + _draw_id)).r;\n" +
            "    float fadeVal = borealiumComputeFadeVal(chunkFade, " + currentTimeExpr + ", u_FadePeriodInv);\n" +
            "    meta |= (borealiumBayerThreshold(fadeVal) << 5u);\n" +
            "    v_PackedMeta = meta;\n" +
            "#elif defined(BOREALIUM_FADE_FOG) && defined(BOREALIUM_GREEDY_UNIFIED)\n" +
            "    int chunkFade = texelFetch(u_SectionTimeInfo, int((" + regionIdExpr + " * 256u) + _draw_id)).r;\n" +
            "    float fadeVal = borealiumComputeFadeVal(chunkFade, " + currentTimeExpr + ", u_FadePeriodInv);\n" +
            "    uint fadeU16 = uint(clamp(round(fadeVal * 65535.0), 0.0, 65535.0));\n" +
            "    meta |= (fadeU16 << 5u);\n" +
            "    v_PackedMeta = meta;\n" +
            "#elif defined(BOREALIUM_GREEDY_UNIFIED)\n" +
            "    v_PackedMeta = meta;\n" +
            "#elif defined(BOREALIUM_FADE_FOG)\n" +
            "    int chunkFade = texelFetch(u_SectionTimeInfo, int((" + regionIdExpr + " * 256u) + _draw_id)).r;\n" +
            "    v_fadeFactor = borealiumComputeFadeVal(chunkFade, " + currentTimeExpr + ", u_FadePeriodInv);\n" +
            "#endif\n" +
            "\n" +
            "    gl_Position = u_ProjectionMatrix * u_ModelViewMatrix * vec4(position, 1.0);\n" +
            "\n" +
            "#ifndef OIT_ALPHA_ONLY\n" +
            "    vec4 vcol = _vert_color * texture(u_LightTex, _vert_tex_light_coord);\n" +
            "#else\n" +
            "    vec4 vcol = _vert_color;\n" +
            "#endif\n" +
            "#ifdef BOREALIUM_GREEDY_UNIFIED\n" +
            "    if (isGreedy) {\n" +
            "        vcol.a = 1.0;\n" +
            "    }\n" +
            "#endif\n" +
            "#if (defined(ALPHA_CUTOUT) && !defined(BOREALIUM_CUTOUT_RGB_COLOR)) || defined(OIT) || defined(OIT_ALPHA_ONLY)\n" +
            "    v_Color = vcol;\n" +
            "#else\n" +
            "    v_Color = vcol.rgb;\n" +
            "#endif\n" +
            "    v_UVorLocal = uvOrLocal;\n" +
            "}";
    }

    private static String transformFragment(String src, ShaderDefines defines) {
        Matcher fadeDeclMatcher = IN_FADE_DECL.matcher(src);
        if (!fadeDeclMatcher.find()) {
            return warnAndFallback(src, "fadeFactor in");
        }
        String fadeVarName = fadeDeclMatcher.group(1);
        boolean sodium094Layout = "v_fadeFactor".equals(fadeVarName);
        boolean sourceHasGreedy = src.contains("v_GreedyFaceId");
        boolean explicitVanillaOnly = defines != null
            && defines.flags().contains(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
            && !defines.flags().contains(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED);

        String oitInclude = "#include <minecraft:oit.glsl>";
        if (!src.contains(oitInclude)) {
            return warnAndFallback(src, oitInclude);
        }

        StringBuilder preamble = new StringBuilder(320);
        preamble.append("#ifdef BOREALIUM_EXACT_NEAREST\n");
        preamble.append("#extension GL_EXT_control_flow_attributes : enable\n");
        preamble.append("#endif\n");
        preamble.append("#define BOREALIUM_FRAGMENT_SHADER 1\n");
        if (sodium094Layout) {
            preamble.append("#define BOREALIUM_ALWAYS_FOG 1\n");
        }
        if (BorealiumShaderOptimizer.isGreedyTexelUnpackEnabled()) {
            preamble.append("#define BOREALIUM_GREEDY_TEXEL_UNPACK 1\n");
        }
        if (BorealiumShaderOptimizer.isGreedyVsPreFlipEnabled()) {
            preamble.append("#define BOREALIUM_GREEDY_VS_PREFLIP 1\n");
        }
        if (BorealiumShaderOptimizer.isTerrainFp16ColorIoEnabled()) {
            preamble.append("#if !defined(OIT) && !defined(OIT_ALPHA_ONLY) && !defined(OIT_ACCUMULATE)\n");
            preamble.append("#define BOREALIUM_FP16_COLOR_IO 1\n");
            preamble.append("precision highp float;\n");
            preamble.append("precision highp int;\n");
            preamble.append("#endif\n");
        }
        if (sourceHasGreedy && !explicitVanillaOnly) {
            preamble.append("#undef BOREALIUM_VANILLA_ONLY\n");
            preamble.append("#ifndef BOREALIUM_GREEDY_UNIFIED\n");
            preamble.append("#define BOREALIUM_GREEDY_UNIFIED 1\n");
            preamble.append("#endif\n");
        }

        String work = insertAfterDirectiveBlock(src, preamble.toString());

        int oitIdx = work.indexOf(oitInclude);
        int insertPos = oitIdx + oitInclude.length();
        work = work.substring(0, insertPos)
            + "\n\n"
            + TBDR_INCLUDE_SOURCE
            + "\n"
            + work.substring(insertPos);

        // Strip greedy_meshing's v_BlockPos and v_GreedyFaceId inputs
        work = GREEDY_VARYING_DECL.matcher(work).replaceAll("");

        // Remove Sodium's legacy inputs BEFORE inserting FS_V3_VARYINGS so regexes never match our own decls
        if (!IN_VCOLOR_DECL.matcher(work).find()
            || !IN_VTEXCOORD_DECL.matcher(work).find()
            || !IN_VFRAGDIST_DECL.matcher(work).find()) {
            return warnAndFallback(src, "fragment input varyings");
        }
        work = IN_VTEXCOORD_DECL.matcher(work).replaceFirst("");
        work = IN_VFRAGDIST_DECL.matcher(work).replaceFirst("");
        work = IN_FADE_DECL.matcher(work).replaceFirst("");
        work = IN_VCOLOR_DECL.matcher(work).replaceFirst(Matcher.quoteReplacement(FS_V3_VARYINGS));
        work = OUT_FRAGCOLOR_DECL.matcher(work).replaceFirst(Matcher.quoteReplacement(FS_V3_OUT_FRAGCOLOR));

        // Replace calculateFinalColor with Track 2 V3 branchless zero-NaN fog
        work = replaceCalculateFinalColor(work);
        if (work == null) {
            return warnAndFallback(src, "calculateFinalColor");
        }

        Matcher mainMatcher = MAIN_HEADER.matcher(work);
        if (!mainMatcher.find()) {
            return warnAndFallback(src, "fragment main");
        }
        int mainStart = mainMatcher.start();
        int mainOpenBrace = mainMatcher.end() - 1;
        int mainCloseBrace = findMatchingBrace(work, mainOpenBrace);
        if (mainCloseBrace < 0) {
            return warnAndFallback(src, "fragment main closing brace");
        }

        String beforeMain = work.substring(0, mainStart);
        String mainBody = work.substring(mainStart, mainCloseBrace + 1);
        String afterMain = work.substring(mainCloseBrace + 1);

        boolean isStandardMain = isStandardSodiumOrGreedyMain(mainBody);
        String oldSampleNearestDecl =
            "vec4 sampleNearest(sampler2D source, vec2 uv, vec2 pixelSize, vec2 du, vec2 dv, vec2 texelScreenSize) {";
        String oldRgssHeader =
            "// Rotated Grid Super-Sampling\nvec4 sampleRGSS(sampler2D source, vec2 uv, vec2 pixelSize) {";

        if (isStandardMain) {
            // Strip unused sampleNearest in HW_FAST mode; strip Sodium's old sampleRGSS always
            // (replaced by borealiumSampleRGSS_EarlyOut under BOREALIUM_USE_RGSS).
            if (beforeMain.contains(oldSampleNearestDecl) && beforeMain.contains(oldRgssHeader)) {
                beforeMain = replaceExactOrFail(
                    beforeMain,
                    oldSampleNearestDecl,
                    "#if defined(BOREALIUM_EXACT_NEAREST) || defined(BOREALIUM_USE_RGSS)\n" + oldSampleNearestDecl
                );
                beforeMain = replaceExactOrFail(
                    beforeMain,
                    oldRgssHeader,
                    "#endif // BOREALIUM_EXACT_NEAREST || BOREALIUM_USE_RGSS\n\n" + oldRgssHeader
                );
                beforeMain = removeFunctionBlock(beforeMain, oldRgssHeader);
            } else if (beforeMain.contains(oldSampleNearestDecl)) {
                // Polydium MixinTerrainRgssSkip may remove sampleRGSS while leaving sampleNearest.
                beforeMain = wrapSampleNearestFunctions(beforeMain, oldSampleNearestDecl);
            }
            String transformed = beforeMain + FS_V3_STANDARD_MAIN + afterMain;
            if (TRUSTED_V3_STANDARD_TERRAIN_FS_HASHES.size() < MAX_TRUSTED_V3_HASHES) {
                TRUSTED_V3_STANDARD_TERRAIN_FS_HASHES.add(
                    org.aurora.borealium.shader2.VanillaShaderFingerprints.sha256Hex(normalizeLineEndings(transformed))
                );
            }
            return transformed;
        }

        // Companion-mod custom fragment main fallback: keep V3 varying interface matched with VS,
        // hoist Bayer discard, remove any late sgvulkanite discard, keep sampleNearest available,
        // and adapt v_TexCoord / v_Color smoothly inside custom main().
        if (beforeMain.contains(oldRgssHeader)) {
            beforeMain = wrapOldRgssForCustomMain(beforeMain, oldRgssHeader);
        }
        String adaptedCustomMain = adaptCustomCompanionMain(mainBody);
        return beforeMain + adaptedCustomMain + afterMain;
    }

    private static String wrapSampleNearestFunctions(String beforeMain, String firstDecl) {
        int startIdx = beforeMain.indexOf(firstDecl);
        if (startIdx < 0) {
            return beforeMain;
        }
        int open1 = beforeMain.indexOf('{', startIdx);
        if (open1 < 0) {
            return beforeMain;
        }
        int close1 = findMatchingBrace(beforeMain, open1);
        if (close1 < 0) {
            return beforeMain;
        }
        int wrapEnd = close1 + 1;
        String secondDecl = "vec4 sampleNearest(sampler2D source, vec2 uv, vec2 pixelSize) {";
        int secondIdx = beforeMain.indexOf(secondDecl, wrapEnd);
        if (secondIdx >= 0) {
            int open2 = beforeMain.indexOf('{', secondIdx);
            if (open2 >= 0) {
                int close2 = findMatchingBrace(beforeMain, open2);
                if (close2 >= 0) {
                    wrapEnd = close2 + 1;
                }
            }
        }
        return beforeMain.substring(0, startIdx)
            + "#if defined(BOREALIUM_EXACT_NEAREST) || defined(BOREALIUM_USE_RGSS)\n"
            + beforeMain.substring(startIdx, wrapEnd)
            + "\n#endif // BOREALIUM_EXACT_NEAREST || BOREALIUM_USE_RGSS\n"
            + beforeMain.substring(wrapEnd);
    }

    private static boolean isStandardSodiumOrGreedyMain(String mainBody) {
        String stripped = GREEDY_FS_BLOCK.matcher(mainBody).replaceAll("");
        stripped = SGVK_FS_BAYER_BLOCK.matcher(stripped).replaceAll("");

        if (GREEDY_MESHING_SAMPLE_STMT.matcher(stripped).find()
            || GREEDY_DIRECT_SAMPLE_STMT.matcher(stripped).find()) {
            return true;
        }
        Matcher vanillaMatcher = FRAGMENT_SAMPLE_STMT.matcher(stripped);
        if (vanillaMatcher.find()) {
            String uvA = vanillaMatcher.group(1).trim();
            String uvB = vanillaMatcher.group(2).trim();
            return "v_TexCoord".equals(uvA) && "v_TexCoord".equals(uvB)
                && !stripped.contains("wrappedUv");
        }
        Matcher directNearestMatcher = DIRECT_SAMPLE_NEAREST_STMT.matcher(stripped);
        if (directNearestMatcher.find()) {
            String uv = directNearestMatcher.group(1).trim();
            return "v_TexCoord".equals(uv) && !stripped.contains("wrappedUv");
        }
        return false;
    }

    private static String adaptCustomCompanionMain(String mainBody) {
        int braceIdx = mainBody.indexOf('{');
        if (braceIdx < 0) {
            return mainBody;
        }
        String header = mainBody.substring(0, braceIdx + 1);
        String inner = mainBody.substring(braceIdx + 1);
        inner = SGVK_FS_BAYER_BLOCK.matcher(inner).replaceAll("");

        // Specialize vanilla RGSS/nearest ternary or Polydium MixinTerrainRgssSkip direct sampleNearest
        Matcher m = FRAGMENT_SAMPLE_STMT.matcher(inner);
        if (m.find()) {
            String uvA = m.group(1).trim();
            String uvB = m.group(2).trim();
            if (uvA.equals(uvB)) {
                String specialized =
                    "#if defined(BOREALIUM_USE_RGSS)\n" +
                    "    vec4 color = borealiumSampleRGSS_EarlyOut(u_BlockTex, " + uvA + ", u_TexelSize);\n" +
                    "#elif defined(BOREALIUM_EXACT_NEAREST)\n" +
                    "    vec4 color = sampleNearest(u_BlockTex, " + uvA + ", u_TexelSize);\n" +
                    "#else\n" +
                    "    vec4 color = texture(u_BlockTex, " + uvA + ");\n" +
                    "#endif";
                inner = inner.substring(0, m.start()) + specialized + inner.substring(m.end());
            }
        } else {
            Matcher dm = DIRECT_SAMPLE_NEAREST_STMT.matcher(inner);
            if (dm.find()) {
                String uv = dm.group(1).trim();
                String specialized =
                    "#if defined(BOREALIUM_USE_RGSS)\n" +
                    "    vec4 color = borealiumSampleRGSS_EarlyOut(u_BlockTex, " + uv + ", u_TexelSize);\n" +
                    "#elif defined(BOREALIUM_EXACT_NEAREST)\n" +
                    "    vec4 color = sampleNearest(u_BlockTex, " + uv + ", u_TexelSize);\n" +
                    "#else\n" +
                    "    vec4 color = texture(u_BlockTex, " + uv + ");\n" +
                    "#endif";
                inner = inner.substring(0, dm.start()) + specialized + inner.substring(dm.end());
            }
        }

        // Map legacy names inside companion main() onto V3 varyings safely
        inner = WORD_VTEXCOORD.matcher(inner).replaceAll("_b_TexCoord");
        inner = WORD_VCOLOR.matcher(inner).replaceAll("_b_Color");

        String adapterPrologue =
            "\n" +
            "#if defined(BOREALIUM_FADE_BAYER) && !defined(OIT_ALPHA_ONLY)\n" +
            "    BOREALIUM_BAYER_DISCARD(v_PackedMeta)\n" +
            "#endif\n" +
            "    vec2 _b_TexCoord = v_UVorLocal;\n" +
            "#if (defined(ALPHA_CUTOUT) && !defined(BOREALIUM_CUTOUT_RGB_COLOR)) || defined(OIT) || defined(OIT_ALPHA_ONLY)\n" +
            "    vec4 _b_Color = v_Color;\n" +
            "#else\n" +
            "    vec4 _b_Color = vec4(v_Color, 1.0);\n" +
            "#endif\n";

        return header + adapterPrologue + inner;
    }

    private static String replaceCalculateFinalColor(String src) {
        Matcher headerMatcher = CALC_FINAL_COLOR_HEADER.matcher(src);
        if (!headerMatcher.find()) {
            return null;
        }
        int fnStart = headerMatcher.start();
        int openBraceIdx = headerMatcher.end() - 1;
        int closeBraceIdx = findMatchingBrace(src, openBraceIdx);
        if (closeBraceIdx < 0) {
            return null;
        }
        return src.substring(0, fnStart) + FS_V3_CALC_FINAL_COLOR + src.substring(closeBraceIdx + 1);
    }

    private static String removeFunctionBlock(String src, String headerAnchor) {
        int headerIdx = src.indexOf(headerAnchor);
        if (headerIdx < 0) {
            return src;
        }
        int openBraceIdx = src.indexOf('{', headerIdx);
        if (openBraceIdx < 0) {
            return src;
        }
        int closeBraceIdx = findMatchingBrace(src, openBraceIdx);
        if (closeBraceIdx < 0) {
            return src;
        }
        return src.substring(0, headerIdx) + src.substring(closeBraceIdx + 1);
    }

    private static String wrapOldRgssForCustomMain(String src, String headerAnchor) {
        int headerIdx = src.indexOf(headerAnchor);
        if (headerIdx < 0) {
            return src;
        }
        int openBraceIdx = src.indexOf('{', headerIdx);
        if (openBraceIdx < 0) {
            return src;
        }
        int closeBraceIdx = findMatchingBrace(src, openBraceIdx);
        if (closeBraceIdx < 0) {
            return src;
        }
        return src.substring(0, headerIdx)
            + "#ifdef BOREALIUM_USE_RGSS\n"
            + src.substring(headerIdx, closeBraceIdx + 1)
            + "\n#endif // BOREALIUM_USE_RGSS\n"
            + src.substring(closeBraceIdx + 1);
    }

    private static int findMatchingBrace(String src, int openBraceIdx) {
        int depth = 0;
        int len = src.length();
        boolean inLineComment = false;
        boolean inBlockComment = false;
        for (int i = openBraceIdx; i < len; i++) {
            char c = src.charAt(i);
            char next = (i + 1 < len) ? src.charAt(i + 1) : '\0';
            if (inLineComment) {
                if (c == '\n') inLineComment = false;
                continue;
            }
            if (inBlockComment) {
                if (c == '*' && next == '/') {
                    inBlockComment = false;
                    i++;
                }
                continue;
            }
            if (c == '/' && next == '/') {
                inLineComment = true;
                i++;
                continue;
            }
            if (c == '/' && next == '*') {
                inBlockComment = true;
                i++;
                continue;
            }
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static String insertAfterDirectiveBlock(String src, String preamble) {
        String[] lines = src.split("\n", -1);
        int insertAfterIdx = -1;
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if (trimmed.startsWith("#version") || trimmed.startsWith("#extension")) {
                insertAfterIdx = i;
            } else if (!trimmed.isEmpty() && insertAfterIdx >= 0) {
                break;
            }
        }
        StringBuilder out = new StringBuilder(src.length() + preamble.length() + 16);
        if (insertAfterIdx < 0) {
            out.append(preamble).append(src);
            return out.toString();
        }
        for (int i = 0; i < lines.length; i++) {
            out.append(lines[i]);
            if (i < lines.length - 1) {
                out.append('\n');
            }
            if (i == insertAfterIdx) {
                out.append('\n').append(preamble);
            }
        }
        return out.toString();
    }

    private static String replaceExactOrFail(String haystack, String target, String replacement) {
        int idx = haystack.indexOf(target);
        if (idx < 0) {
            return haystack;
        }
        return haystack.substring(0, idx) + replacement + haystack.substring(idx + target.length());
    }

    private static String warnAndFallback(String originalSrc, String missingAnchor) {
        LOGGER.warn("Expected anchor '{}' not found in Sodium shader; leaving unmodified", missingAnchor);
        return originalSrc;
    }

    private static String normalizeLineEndings(String src) {
        return src.replace("\r\n", "\n").replace('\r', '\n');
    }

    private static String loadTbdrIncludeSource() {
        try (InputStream stream = BorealiumShaderTransformer.class.getResourceAsStream(TBDR_INCLUDE_RESOURCE)) {
            if (stream != null) {
                return normalizeLineEndings(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            LOGGER.warn("Failed reading {}; using embedded fallback", TBDR_INCLUDE_RESOURCE, e);
        }
        throw new IllegalStateException("Missing required shader resource: " + TBDR_INCLUDE_RESOURCE);
    }
}
