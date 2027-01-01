package org.aurora.borealium.shader2;

import com.mojang.renderpearl.api.pipeline.ShaderType;
import net.minecraft.client.renderer.ShaderDefines;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pure, stateless GLSL optimizer for Minecraft 26.3 non-terrain core and post-processing shaders
 * targeting Apple Silicon AGX3B (Honeykrisp).
 *
 * <p>Safety invariants:
 * <ul>
 *   <li>Only transforms sources matching exact vanilla MC 26.3 SHA-256 fingerprints.</li>
 *   <li>Explicit {@code GL_EXT_shader_explicit_arithmetic_types_float16} ({@code float16_t}/{@code f16vec*})
 *       is emitted ONLY when {@code allowFloat16 == true} (verified against Vulkan 1.2 {@code shaderFloat16}).</li>
 *   <li>All vertex positions, clip coordinates, texture UVs, fog distances before clamp, and ALL OIT
 *       depth/transmittance math remain strictly FP32.</li>
 *   <li>Paired VS+FS varying-packing transforms are emitted ONLY when {@code allowPairedVaryingPack == true}
 *       (both stages verified vanilla and transformed in lockstep). Never emits {@code component} qualifiers.</li>
 *   <li>Never injects {@code layout(early_fragment_tests) in;} on Honeykrisp.</li>
 * </ul>
 */
public final class NonTerrainShaderOptimizer {
    public static final String SHADER_END_PORTAL = "minecraft:core/rendertype_end_portal";
    public static final String SHADER_BOX_BLUR = "minecraft:post/box_blur";
    public static final String SHADER_ENTITY_SOBEL = "minecraft:post/entity_sobel";
    public static final String SHADER_ENTITY_OUTLINE_BOX_BLUR = "minecraft:post/entity_outline_box_blur";
    public static final String SHADER_COLOR_CONVOLVE = "minecraft:post/color_convolve";
    public static final String SHADER_BITS = "minecraft:post/bits";

    public static final String SHADER_ENTITY = "minecraft:core/entity";
    public static final String SHADER_ITEM = "minecraft:core/item";
    public static final String SHADER_BLOCK = "minecraft:core/block";
    public static final String SHADER_CLOUDS = "minecraft:core/clouds";
    public static final String SHADER_SKY = "minecraft:core/sky";
    public static final String SHADER_PARTICLE = "minecraft:core/particle";
    public static final String SHADER_TEXT = "minecraft:core/text";
    public static final String SHADER_GUI = "minecraft:core/gui";
    public static final String SHADER_POSITION_TEX_COLOR = "minecraft:core/position_tex_color";
    public static final String SHADER_POSITION_TEX = "minecraft:core/position_tex";
    public static final String SHADER_POSITION_COLOR = "minecraft:core/position_color";
    public static final String SHADER_GLINT = "minecraft:core/glint";
    public static final String SHADER_TERRAIN = "minecraft:core/terrain";
    public static final String SHADER_POSITION = "minecraft:core/position";
    public static final String SHADER_BEACON_BEAM = "minecraft:core/rendertype_beacon_beam";
    public static final String SHADER_ENTITY_SHADOW = "minecraft:core/rendertype_entity_shadow";
    public static final String SHADER_CRUMBLING = "minecraft:core/rendertype_crumbling";
    public static final String SHADER_LEASH = "minecraft:core/rendertype_leash";
    public static final String SHADER_LIGHTNING = "minecraft:core/rendertype_lightning";
    public static final String SHADER_LINES = "minecraft:core/rendertype_lines";
    public static final String SHADER_WORLD_BORDER = "minecraft:core/world_border";

    private static final Set<String> PAIRED_VARYING_SHADERS = Set.of(
        SHADER_ENTITY,
        SHADER_ITEM,
        SHADER_BLOCK,
        SHADER_SKY,
        SHADER_PARTICLE,
        SHADER_TEXT,
        SHADER_TERRAIN,
        SHADER_POSITION,
        SHADER_ENTITY_SHADOW,
        SHADER_CRUMBLING,
        SHADER_LEASH,
        SHADER_LIGHTNING,
        SHADER_LINES
    );

    private static final Set<String> GUI_DISCARD_STRIP_SHADERS = Set.of(
        SHADER_GUI,
        SHADER_POSITION_TEX_COLOR,
        SHADER_POSITION_TEX,
        SHADER_POSITION_COLOR
    );

    private static final String FP16_EXTENSION =
        "#extension GL_EXT_shader_explicit_arithmetic_types_float16 : enable\n";

    private static final int MAX_TRUSTED_TRANSFORMED_HASHES = 256;
    private static final Set<String> TRUSTED_TRANSFORMED_FS_HASHES = ConcurrentHashMap.newKeySet();

    private static String glslHeader(boolean fp16) {
        return fp16
            ? "#version 450\n#extension GL_ARB_separate_shader_objects : require\n" + FP16_EXTENSION
            : "#version 330\n#extension GL_ARB_separate_shader_objects : require\n";
    }

    private NonTerrainShaderOptimizer() {}

    /**
     * Returns {@code true} iff {@code source} is a fragment shader produced by
     * {@link #transform} in this session for {@code rawName}.
     */
    public static boolean isTrustedTransformedFragment(String rawName, String source) {
        if (rawName == null || source == null || source.isEmpty() || TRUSTED_TRANSFORMED_FS_HASHES.isEmpty()) {
            return false;
        }
        String id = VanillaShaderFingerprints.normalizeShaderId(rawName);
        String key = id + "|" + VanillaShaderFingerprints.sha256Hex(VanillaShaderFingerprints.normalizeLineEndings(source));
        return TRUSTED_TRANSFORMED_FS_HASHES.contains(key);
    }

    private static String recordTransformedFragment(String id, String original, String result) {
        if (result != null && result != original && TRUSTED_TRANSFORMED_FS_HASHES.size() < MAX_TRUSTED_TRANSFORMED_HASHES) {
            TRUSTED_TRANSFORMED_FS_HASHES.add(
                id + "|" + VanillaShaderFingerprints.sha256Hex(VanillaShaderFingerprints.normalizeLineEndings(result))
            );
        }
        return result;
    }

    public static boolean supportsPairedVaryingPack(String rawName) {
        if (rawName == null) {
            return false;
        }
        return PAIRED_VARYING_SHADERS.contains(VanillaShaderFingerprints.normalizeShaderId(rawName));
    }

    public static boolean supportsGuiDiscardStrip(String rawName) {
        if (rawName == null) {
            return false;
        }
        return GUI_DISCARD_STRIP_SHADERS.contains(VanillaShaderFingerprints.normalizeShaderId(rawName));
    }

    /**
     * Returns {@code true} iff VS-side {@code vertexColor * lightMapColor} pre-multiplication
     * ({@code BOREALIUM_PREMUL_LIGHTMAP}) will be active for the given paired shader and defines.
     */
    public static boolean isEntityColorPremulActive(String rawName, ShaderDefines defines) {
        if (rawName == null) {
            return false;
        }
        String id = VanillaShaderFingerprints.normalizeShaderId(rawName);
        if (SHADER_ENTITY.equals(id)) {
            return !hasDefine(defines, "EMISSIVE")
                && !hasDefine(defines, "PER_FACE_LIGHTING")
                && !hasDefine(defines, "OIT_ALPHA_ONLY")
                && !hasDefine(defines, "DISSOLVE")
                && !hasDefine(defines, "GLINT");
        }
        if (SHADER_ITEM.equals(id)) {
            return !hasDefine(defines, "OIT_ALPHA_ONLY")
                && !hasDefine(defines, "GLINT");
        }
        return false;
    }

    private static boolean hasDefine(ShaderDefines defines, String name) {
        if (defines == null) {
            return false;
        }
        return defines.flags().contains(name) || defines.values().containsKey(name);
    }

    /**
     * Transforms a vanilla non-terrain core or post shader (without GUI discard stripping).
     */
    public static String transform(
        String rawName,
        ShaderType type,
        String source,
        boolean allowPairedVaryingPack,
        boolean allowFloat16
    ) {
        return transform(rawName, type, source, allowPairedVaryingPack, allowFloat16, false);
    }

    /**
     * Transforms a vanilla non-terrain core or post shader.
     *
     * @param rawName                shader identifier (e.g. {@code "minecraft:core/entity"})
     * @param type                   shader stage (vertex or fragment)
     * @param source                 raw GLSL source
     * @param allowPairedVaryingPack true ONLY when both paired VS and FS are verified unmodified vanilla
     * @param allowFloat16           true ONLY when Vulkan {@code shaderFloat16} is enabled and allowed
     * @param allowGuiDiscardStrip   true ONLY when depth-write is OFF and all color targets use a
     *                               zero-alpha no-op blend function
     */
    public static String transform(
        String rawName,
        ShaderType type,
        String source,
        boolean allowPairedVaryingPack,
        boolean allowFloat16,
        boolean allowGuiDiscardStrip
    ) {
        if (rawName == null || type == null || source == null) {
            return source;
        }
        String id = VanillaShaderFingerprints.normalizeShaderId(rawName);
        if (!VanillaShaderFingerprints.isVanillaShader(id, type, source)) {
            return source;
        }

        if (type == ShaderType.VERTEX) {
            if (!allowPairedVaryingPack) {
                return source;
            }
            return switch (id) {
                case SHADER_ENTITY -> buildEntityVshPaired();
                case SHADER_ITEM -> buildItemVshPaired();
                case SHADER_BLOCK -> buildBlockVshPaired();
                case SHADER_SKY -> buildSkyVshPaired();
                case SHADER_PARTICLE -> buildParticleVshPaired();
                case SHADER_TEXT -> buildTextVshPaired();
                case SHADER_TERRAIN -> buildTerrainVshPaired();
                case SHADER_POSITION -> buildPositionVshPaired();
                case SHADER_ENTITY_SHADOW -> buildEntityShadowVshPaired();
                case SHADER_CRUMBLING -> buildCrumblingVshPaired();
                case SHADER_LEASH -> buildLeashVshPaired();
                case SHADER_LIGHTNING -> buildLightningVshPaired();
                case SHADER_LINES -> buildLinesVshPaired();
                default -> source;
            };
        }

        String result = switch (id) {
            case SHADER_END_PORTAL -> buildEndPortalFsh(allowFloat16);
            // GUI, HUD, text, blur, and post-processing shaders stay strictly FP32 on Honeykrisp
            // to prevent AGX3B FP16 codegen/banding/overflow/subnormal discard hazards.
            case SHADER_BOX_BLUR -> buildBoxBlurFsh();
            case SHADER_ENTITY_OUTLINE_BOX_BLUR -> buildEntityOutlineBoxBlurFsh();
            case SHADER_ENTITY_SOBEL, SHADER_COLOR_CONVOLVE, SHADER_BITS -> source;
            case SHADER_SKY -> buildSkyFsh(allowPairedVaryingPack, allowFloat16);
            case SHADER_ENTITY -> (allowPairedVaryingPack || allowFloat16)
                ? buildEntityFsh(allowPairedVaryingPack, allowFloat16) : source;
            case SHADER_ITEM -> (allowPairedVaryingPack || allowFloat16)
                ? buildItemFsh(allowPairedVaryingPack, allowFloat16) : source;
            case SHADER_BLOCK -> (allowPairedVaryingPack || allowFloat16)
                ? buildBlockFsh(allowPairedVaryingPack, allowFloat16) : source;
            case SHADER_PARTICLE -> (allowPairedVaryingPack || allowFloat16)
                ? buildParticleFsh(allowPairedVaryingPack, allowFloat16) : source;
            case SHADER_TEXT -> allowPairedVaryingPack ? buildTextFsh(true) : source;
            case SHADER_TERRAIN -> (allowPairedVaryingPack || allowFloat16)
                ? buildTerrainFsh(allowPairedVaryingPack, allowFloat16) : source;
            case SHADER_POSITION -> (allowPairedVaryingPack || allowFloat16)
                ? buildPositionFsh(allowPairedVaryingPack, allowFloat16) : source;
            case SHADER_ENTITY_SHADOW -> (allowPairedVaryingPack || allowFloat16)
                ? buildEntityShadowFsh(allowPairedVaryingPack, allowFloat16) : source;
            case SHADER_CRUMBLING -> (allowPairedVaryingPack || allowFloat16)
                ? buildCrumblingFsh(allowPairedVaryingPack, allowFloat16) : source;
            case SHADER_LEASH -> (allowPairedVaryingPack || allowFloat16)
                ? buildLeashFsh(allowPairedVaryingPack, allowFloat16) : source;
            case SHADER_LIGHTNING -> (allowPairedVaryingPack || allowFloat16)
                ? buildLightningFsh(allowPairedVaryingPack, allowFloat16) : source;
            case SHADER_LINES -> (allowPairedVaryingPack || allowFloat16)
                ? buildLinesFsh(allowPairedVaryingPack, allowFloat16) : source;
            case SHADER_BEACON_BEAM -> allowFloat16 ? buildBeaconBeamFshFp16() : source;
            case SHADER_WORLD_BORDER -> allowFloat16 ? buildWorldBorderFshFp16() : source;
            case SHADER_CLOUDS -> allowFloat16 ? buildCloudsFshFp16() : source;
            case SHADER_GUI -> allowGuiDiscardStrip ? buildGuiFshNoDiscard() : source;
            case SHADER_POSITION_TEX_COLOR -> allowGuiDiscardStrip ? buildPositionTexColorFshNoDiscard() : source;
            case SHADER_POSITION_TEX -> allowGuiDiscardStrip ? buildPositionTexFshNoDiscard() : source;
            case SHADER_POSITION_COLOR -> allowGuiDiscardStrip ? buildPositionColorFshNoDiscard() : source;
            case SHADER_GLINT -> allowFloat16 ? buildGlintFshFp16() : source;
            default -> source;
        };
        return recordTransformedFragment(id, source, result);
    }

    // -------------------------------------------------------------------------
    // End Portal: direct 2D affine projection (preamble-hoistable, 0 mat4 muls)
    // -------------------------------------------------------------------------

    private static String buildEndPortalFsh(boolean fp16) {
        String colorsDecl = fp16
            ? """
            const f16vec3[] COLORS = f16vec3[](
                f16vec3(0.022087, 0.098399, 0.110818),
                f16vec3(0.011892, 0.095924, 0.089485),
                f16vec3(0.027636, 0.101689, 0.100326),
                f16vec3(0.046564, 0.109883, 0.114838),
                f16vec3(0.064901, 0.117696, 0.097189),
                f16vec3(0.063761, 0.086895, 0.123646),
                f16vec3(0.084817, 0.111994, 0.166380),
                f16vec3(0.097489, 0.154120, 0.091064),
                f16vec3(0.106152, 0.131144, 0.195191),
                f16vec3(0.097721, 0.110188, 0.187229),
                f16vec3(0.133516, 0.138278, 0.148582),
                f16vec3(0.070006, 0.243332, 0.235792),
                f16vec3(0.196766, 0.142899, 0.214696),
                f16vec3(0.047281, 0.315338, 0.321970),
                f16vec3(0.204675, 0.390010, 0.302066),
                f16vec3(0.080955, 0.314821, 0.661491)
            );
            """
            : """
            const vec3[] COLORS = vec3[](
                vec3(0.022087, 0.098399, 0.110818),
                vec3(0.011892, 0.095924, 0.089485),
                vec3(0.027636, 0.101689, 0.100326),
                vec3(0.046564, 0.109883, 0.114838),
                vec3(0.064901, 0.117696, 0.097189),
                vec3(0.063761, 0.086895, 0.123646),
                vec3(0.084817, 0.111994, 0.166380),
                vec3(0.097489, 0.154120, 0.091064),
                vec3(0.106152, 0.131144, 0.195191),
                vec3(0.097721, 0.110188, 0.187229),
                vec3(0.133516, 0.138278, 0.148582),
                vec3(0.070006, 0.243332, 0.235792),
                vec3(0.196766, 0.142899, 0.214696),
                vec3(0.047281, 0.315338, 0.321970),
                vec3(0.204675, 0.390010, 0.302066),
                vec3(0.080955, 0.314821, 0.661491)
            );
            """;

        String colorBody = fp16
            ? """
                f16vec3 color = f16vec4(texture(Sampler0, baseUv)).rgb * COLORS[0];
                for (int i = 0; i < PORTAL_LAYERS; i++) {
                    float layer = float(i + 1);
                    float hs = 4.5 - 0.25 * layer;
                    float angle = radians((layer * layer * 4321.0 + layer * 9.0) * 2.0);
                    float c = cos(angle);
                    float s = sin(angle);
                    vec2 uv = vec2(
                        hs * (baseUv.x * c - baseUv.y * s) + (8.5 / layer + 0.25),
                        hs * (baseUv.x * s + baseUv.y * c) + ((1.5 + 0.5 * layer) * GameTime + 0.25)
                    );
                    color += f16vec4(texture(Sampler1, uv)).rgb * COLORS[i];
                }
                float fogValue = total_fog_value(sphericalVertexDistance, cylindricalVertexDistance, FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd);
                float16_t fogFactor = float16_t(fogValue * FogColor.a);
                fragColor = vec4(vec3(mix(color, f16vec3(FogColor.rgb), fogFactor)), 1.0);
            """
            : """
                vec3 color = texture(Sampler0, baseUv).rgb * COLORS[0];
                for (int i = 0; i < PORTAL_LAYERS; i++) {
                    float layer = float(i + 1);
                    float hs = 4.5 - 0.25 * layer;
                    float angle = radians((layer * layer * 4321.0 + layer * 9.0) * 2.0);
                    float c = cos(angle);
                    float s = sin(angle);
                    vec2 uv = vec2(
                        hs * (baseUv.x * c - baseUv.y * s) + (8.5 / layer + 0.25),
                        hs * (baseUv.x * s + baseUv.y * c) + ((1.5 + 0.5 * layer) * GameTime + 0.25)
                    );
                    color += texture(Sampler1, uv).rgb * COLORS[i];
                }
                fragColor = apply_fog(vec4(color, 1.0), sphericalVertexDistance, cylindricalVertexDistance, FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, FogColor);
            """;

        return glslHeader(fp16)
            + """

            #include <minecraft:fog.glsl>
            #include <minecraft:globals.glsl>

            uniform sampler2D Sampler0;
            uniform sampler2D Sampler1;

            layout(location = 0) in vec4 texProj0;
            layout(location = 1) in float sphericalVertexDistance;
            layout(location = 2) in float cylindricalVertexDistance;

            """
            + colorsDecl
            + """

            layout(location = 0) out vec4 fragColor;

            void main() {
                vec2 baseUv = texProj0.xy / texProj0.w;
            """
            + colorBody
            + "}\n";
    }

    // -------------------------------------------------------------------------
    // Post-processing shaders (strictly FP32: integer blur loop + unrolled 3-tap)
    // -------------------------------------------------------------------------

    private static String buildBoxBlurFsh() {
        return """
            #version 330
            #extension GL_ARB_separate_shader_objects : require

            #include <minecraft:globals.glsl>

            uniform sampler2D InSampler;

            layout(std140) uniform SamplerInfo {
                vec2 OutSize;
                vec2 InSize;
            };

            layout(std140) uniform BlurConfig {
                vec2 BlurDir;
                float Radius;
            };

            layout(location = 0) in vec2 texCoord;

            layout(location = 0) out vec4 fragColor;

            void main() {
                vec2 sampleStep = BlurDir / InSize;
                int tapCount = Radius >= 0.5 ? int(round(Radius)) : MenuBlurRadius;
                float actualRadius = float(tapCount);
                vec4 blurred = vec4(0.0);
                vec2 uv = texCoord + sampleStep * (-actualRadius + 0.5);
                vec2 step2 = sampleStep * 2.0;
                for (int i = 0; i < tapCount; i++) {
                    blurred += texture(InSampler, uv);
                    uv += step2;
                }
                blurred += texture(InSampler, texCoord + sampleStep * actualRadius) * 0.5;
                fragColor = blurred * (1.0 / (actualRadius + 0.5));
            }
            """;
    }

    private static String buildEntityOutlineBoxBlurFsh() {
        return """
            #version 330
            #extension GL_ARB_separate_shader_objects : require

            layout(std140) uniform SamplerInfo {
                vec2 OutSize;
                vec2 InSize;
            };

            layout(std140) uniform BlurConfig {
                vec2 BlurDir;
                float Radius;
            };

            uniform sampler2D InSampler;

            layout(location = 0) in vec2 texCoord;

            layout(location = 0) out vec4 fragColor;

            void main() {
                vec2 sampleStep = BlurDir / InSize;
                vec4 blurred = texture(InSampler, texCoord - sampleStep * 1.5)
                    + texture(InSampler, texCoord + sampleStep * 0.5)
                    + texture(InSampler, texCoord + sampleStep * 2.0) * 0.5;
                fragColor = vec4(blurred.rgb * 0.4, blurred.a);
            }
            """;
    }

    // -------------------------------------------------------------------------
    // Core Sky (paired fogDistances + degenerate FogSkyEnd step + optional FP16)
    // -------------------------------------------------------------------------

    private static String buildSkyVshPaired() {
        return """
            #version 330
            #extension GL_ARB_separate_shader_objects : require

            #include <minecraft:fog.glsl>
            #include <minecraft:dynamictransforms.glsl>
            #include <minecraft:projection.glsl>

            layout(location = 0) in vec3 Position;

            layout(location = 0) out vec2 bore_fogDistances;

            void main() {
                gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
                bore_fogDistances = vec2(fog_spherical_distance(Position), fog_cylindrical_distance(Position));
            }
            """;
    }

    private static String buildSkyFsh(boolean paired, boolean fp16) {
        String inputs = paired
            ? "layout(location = 0) in vec2 bore_fogDistances;\n"
            : "layout(location = 0) in float sphericalVertexDistance;\nlayout(location = 1) in float cylindricalVertexDistance;\n";
        String sph = paired ? "bore_fogDistances.x" : "sphericalVertexDistance";
        String cyl = paired ? "bore_fogDistances.y" : "cylindricalVertexDistance";

        String mixStmt = fp16
            ? """
                float16_t fogFactor = float16_t(fogValue * FogColor.a);
                f16vec4 modCol = f16vec4(ColorModulator);
                fragColor = vec4(vec3(mix(modCol.rgb, f16vec3(FogColor.rgb), fogFactor)), float(modCol.a));
            """
            : """
                fragColor = vec4(mix(ColorModulator.rgb, FogColor.rgb, fogValue * FogColor.a), ColorModulator.a);
            """;

        return glslHeader(fp16)
            + "\n#include <minecraft:fog.glsl>\n#include <minecraft:dynamictransforms.glsl>\n\n"
            + inputs
            + "\nlayout(location = 0) out vec4 fragColor;\n\n"
            + "void main() {\n"
            + "    float sphFog = linear_fog_value(" + sph + ", 0.0, FogSkyEnd);\n"
            + "    float cylFog = (" + cyl + " <= FogSkyEnd) ? 0.0 : 1.0;\n"
            + "    float fogValue = max(sphFog, cylFog);\n"
            + mixStmt
            + "}\n";
    }

    // -------------------------------------------------------------------------
    // Core Entity (paired fogDistances + VS lightMapColor pre-multiply + optional FP16)
    // -------------------------------------------------------------------------

    private static String buildEntityVshPaired() {
        return """
            #version 330
            #extension GL_ARB_separate_shader_objects : require

            #if !defined(EMISSIVE) && !defined(PER_FACE_LIGHTING) && !defined(OIT_ALPHA_ONLY) && !defined(DISSOLVE) && !defined(GLINT)
            #define BOREALIUM_PREMUL_LIGHTMAP 1
            #endif

            #if defined(PER_FACE_LIGHTING) || !defined(NO_CARDINAL_LIGHTING)
            #include <minecraft:light.glsl>
            #endif
            #include <minecraft:fog.glsl>
            #include <minecraft:dynamictransforms.glsl>
            #include <minecraft:projection.glsl>
            #include <minecraft:sample_lightmap.glsl>

            layout(location = 0) in vec3 Position;
            layout(location = 1) in vec4 Color;
            layout(location = 2) in vec2 UV0;
            layout(location = 3) in ivec2 UV1;
            layout(location = 4) in ivec2 UV2;
            layout(location = 5) in vec3 Normal;

            #if !defined(NO_OVERLAY) && !defined(OIT_ALPHA_ONLY)
            uniform sampler2D Sampler1;
            #endif

            #if !defined(EMISSIVE) && !defined(OIT_ALPHA_ONLY)
            uniform sampler2D Sampler2;
            #endif

            layout(location = 0) out vec2 bore_fogDistances;

            #ifdef PER_FACE_LIGHTING
            layout(location = 2) out vec4 vertexPerFaceColorBack;
            layout(location = 3) out vec4 vertexPerFaceColorFront;
            #else
            layout(location = 2) out vec4 vertexColor;
            #endif

            #if !defined(EMISSIVE) && !defined(BOREALIUM_PREMUL_LIGHTMAP)
            layout(location = 4) out vec4 lightMapColor;
            #endif

            #ifndef NO_OVERLAY
            layout(location = 5) out vec4 overlayColor;
            #endif

            layout(location = 6) out vec2 texCoord0;
            #ifdef GLINT
            layout(location = 7) out vec2 texCoordGlint;
            #endif

            void main() {
                gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);

                bore_fogDistances = vec2(fog_spherical_distance(Position), fog_cylindrical_distance(Position));

            #ifdef PER_FACE_LIGHTING
                vec2 light = minecraft_compute_light(Light0_Direction, Light1_Direction, Normal);
                vertexPerFaceColorBack = minecraft_mix_light_separate(-light, Color);
                vertexPerFaceColorFront = minecraft_mix_light_separate(light, Color);
            #elif defined(NO_CARDINAL_LIGHTING)
                vertexColor = Color;
            #else
                vertexColor = minecraft_mix_light(Light0_Direction, Light1_Direction, Normal, Color);
            #endif

            #ifdef BOREALIUM_PREMUL_LIGHTMAP
                vec4 _b_lm = sample_lightmap(Sampler2, UV2);
                vertexColor *= _b_lm;
                #ifndef NO_OVERLAY
                vec4 _b_ov = texelFetch(Sampler1, UV1, 0);
                overlayColor = vec4(_b_ov.rgb * _b_lm.rgb, _b_ov.a);
                #endif
            #else
                #if !defined(EMISSIVE) && !defined(OIT_ALPHA_ONLY)
                lightMapColor = sample_lightmap(Sampler2, UV2);
                #endif

                #if !defined(NO_OVERLAY) && !defined(OIT_ALPHA_ONLY)
                overlayColor = texelFetch(Sampler1, UV1, 0);
                #endif
            #endif

                texCoord0 = UV0;

            #ifdef APPLY_TEXTURE_MATRIX
                texCoord0 = (TextureMat * vec4(UV0, 0.0, 1.0)).xy;
            #endif

            #ifdef GLINT
                texCoordGlint = (TextureMat * vec4(UV0, 0.0, 1.0)).xy;
            #endif
            }
            """;
    }

    private static String buildEntityFsh(boolean paired, boolean fp16) {
        String premulMacro = paired
            ? "\n#if !defined(EMISSIVE) && !defined(PER_FACE_LIGHTING) && !defined(OIT_ALPHA_ONLY) && !defined(DISSOLVE) && !defined(GLINT)\n"
              + "#define BOREALIUM_PREMUL_LIGHTMAP 1\n"
              + "#endif\n"
            : "";
        String fogIn = paired
            ? "layout(location = 0) in vec2 bore_fogDistances;\n"
            : "layout(location = 0) in float sphericalVertexDistance;\nlayout(location = 1) in float cylindricalVertexDistance;\n";
        String sph = paired ? "bore_fogDistances.x" : "sphericalVertexDistance";
        String cyl = paired ? "bore_fogDistances.y" : "cylindricalVertexDistance";

        String lmDecl = "#if !defined(EMISSIVE) && !defined(BOREALIUM_PREMUL_LIGHTMAP)\nlayout(location = 4) in vec4 lightMapColor;\n#endif\n";

        String body = fp16
            ? """
            #if defined(OIT) || defined(OIT_ALPHA_ONLY) || defined(OIT_ACCUMULATE)
            vec4 calculateFinalColor(vec4 color) {
                #ifndef NO_OVERLAY
                color.rgb = mix(overlayColor.rgb, color.rgb, overlayColor.a);
                #endif

                #if !defined(EMISSIVE) && !defined(BOREALIUM_PREMUL_LIGHTMAP)
                color *= lightMapColor;
                #endif

                #ifdef GLINT
                vec4 glintColor = GlintAlpha * texture(GlintSampler, texCoordGlint);
                color.rgb += glintColor.rgb * glintColor.rgb;
                #endif

                #ifdef OIT_ACCUMULATE
                color = sampleColorForAccumulation(color);
                vec4 fogColor = vec4(FogColor.rgb * color.a, FogColor.a);
                #else
                vec4 fogColor = FogColor;
                #endif

                return apply_fog(color, """ + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, fogColor);
            }

            void main() {
                vec4 color = texture(Sampler0, texCoord0);

                #ifdef OIT_ADDITIVE
                color.a = min(0.99, color.a);
                #endif

                #ifdef ALPHA_CUTOUT
                if (color.a < ALPHA_CUTOUT) {
                    discard;
                }
                #endif

                #ifdef PER_FACE_LIGHTING
                vec4 faceVertexColor = gl_FrontFacing ? vertexPerFaceColorFront : vertexPerFaceColorBack;
                #else
                vec4 faceVertexColor = vertexColor;
                #endif

                #ifdef DISSOLVE
                if (faceVertexColor.a < texture(DissolveMaskSampler, texCoord0).a) {
                    discard;
                }
                faceVertexColor.a = 1.0;
                #endif

                color *= faceVertexColor * ColorModulator;

                #ifdef GLINT
                color.a = max(color.a, GlintAlpha);
                #endif

                #ifdef OIT_ALPHA_ONLY
                executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
                #else
                fragColor = calculateFinalColor(color);
                #endif
            }
            #else
            void main() {
                f16vec4 color = f16vec4(texture(Sampler0, texCoord0));

                #ifdef OIT_ADDITIVE
                color.a = min(float16_t(0.99), color.a);
                #endif

                #ifdef ALPHA_CUTOUT
                if (color.a < float16_t(ALPHA_CUTOUT)) {
                    discard;
                }
                #endif

                #ifdef PER_FACE_LIGHTING
                f16vec4 faceVertexColor = f16vec4(gl_FrontFacing ? vertexPerFaceColorFront : vertexPerFaceColorBack);
                #else
                f16vec4 faceVertexColor = f16vec4(vertexColor);
                #endif

                #ifdef DISSOLVE
                if (faceVertexColor.a < f16vec4(texture(DissolveMaskSampler, texCoord0)).a) {
                    discard;
                }
                faceVertexColor.a = float16_t(1.0);
                #endif

                color *= faceVertexColor * f16vec4(ColorModulator);

                #ifdef GLINT
                color.a = max(color.a, float16_t(GlintAlpha));
                #endif

                #ifndef NO_OVERLAY
                f16vec4 ov16 = f16vec4(overlayColor);
                color.rgb = mix(ov16.rgb, color.rgb, ov16.a);
                #endif

                #if !defined(EMISSIVE) && !defined(BOREALIUM_PREMUL_LIGHTMAP)
                color *= f16vec4(lightMapColor);
                #endif

                #ifdef GLINT
                f16vec4 glintColor = float16_t(GlintAlpha) * f16vec4(texture(GlintSampler, texCoordGlint));
                color.rgb += glintColor.rgb * glintColor.rgb;
                #endif

                float fogVal = total_fog_value(""" + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd);
                float16_t fogFactor = float16_t(fogVal * FogColor.a);
                fragColor = vec4(vec3(mix(color.rgb, f16vec3(FogColor.rgb), fogFactor)), float(color.a));
            }
            #endif
            """
            : """
            vec4 calculateFinalColor(vec4 color) {
                #ifndef NO_OVERLAY
                color.rgb = mix(overlayColor.rgb, color.rgb, overlayColor.a);
                #endif

                #if !defined(EMISSIVE) && !defined(BOREALIUM_PREMUL_LIGHTMAP)
                color *= lightMapColor;
                #endif

                #ifdef GLINT
                vec4 glintColor = GlintAlpha * texture(GlintSampler, texCoordGlint);
                color.rgb += glintColor.rgb * glintColor.rgb;
                #endif

                #ifdef OIT_ACCUMULATE
                color = sampleColorForAccumulation(color);
                vec4 fogColor = vec4(FogColor.rgb * color.a, FogColor.a);
                #else
                vec4 fogColor = FogColor;
                #endif

                return apply_fog(color, """ + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, fogColor);
            }

            void main() {
                vec4 color = texture(Sampler0, texCoord0);

                #ifdef OIT_ADDITIVE
                color.a = min(0.99, color.a);
                #endif

                #ifdef ALPHA_CUTOUT
                if (color.a < ALPHA_CUTOUT) {
                    discard;
                }
                #endif

                #ifdef PER_FACE_LIGHTING
                vec4 faceVertexColor = gl_FrontFacing ? vertexPerFaceColorFront : vertexPerFaceColorBack;
                #else
                vec4 faceVertexColor = vertexColor;
                #endif

                #ifdef DISSOLVE
                if (faceVertexColor.a < texture(DissolveMaskSampler, texCoord0).a) {
                    discard;
                }
                faceVertexColor.a = 1.0;
                #endif

                color *= faceVertexColor * ColorModulator;

                #ifdef GLINT
                color.a = max(color.a, GlintAlpha);
                #endif

                #ifdef OIT_ALPHA_ONLY
                executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
                #else
                fragColor = calculateFinalColor(color);
                #endif
            }
            """;

        return glslHeader(fp16)
            + premulMacro
            + """

            #ifdef GLINT
            #include <minecraft:globals.glsl>
            #endif
            #include <minecraft:fog.glsl>
            #include <minecraft:dynamictransforms.glsl>
            #include <minecraft:oit.glsl>

            uniform sampler2D Sampler0;

            #ifdef DISSOLVE
            uniform sampler2D DissolveMaskSampler;
            #endif

            #ifdef GLINT
            uniform sampler2D GlintSampler;
            #endif

            """
            + fogIn
            + """
            #ifdef PER_FACE_LIGHTING
            layout(location = 2) in vec4 vertexPerFaceColorBack;
            layout(location = 3) in vec4 vertexPerFaceColorFront;
            #else
            layout(location = 2) in vec4 vertexColor;
            #endif

            """
            + lmDecl
            + """
            #ifndef NO_OVERLAY
            layout(location = 5) in vec4 overlayColor;
            #endif

            layout(location = 6) in vec2 texCoord0;
            #ifdef GLINT
            layout(location = 7) in vec2 texCoordGlint;
            #endif

            #ifndef OIT_ALPHA_ONLY
            layout(location = 0) out vec4 fragColor;
            #endif

            """
            + body;
    }

    // -------------------------------------------------------------------------
    // Core Item (paired fogDistances + VS lightMapColor pre-multiply + optional FP16)
    // -------------------------------------------------------------------------

    private static String buildItemVshPaired() {
        return """
            #version 330
            #extension GL_ARB_separate_shader_objects : require

            #if !defined(OIT_ALPHA_ONLY) && !defined(GLINT)
            #define BOREALIUM_PREMUL_LIGHTMAP 1
            #endif

            #include <minecraft:light.glsl>
            #include <minecraft:fog.glsl>
            #include <minecraft:dynamictransforms.glsl>
            #include <minecraft:projection.glsl>
            #include <minecraft:sample_lightmap.glsl>

            layout(location = 0) in vec3 Position;
            layout(location = 1) in vec4 Color;
            layout(location = 2) in vec2 UV0;
            layout(location = 3) in ivec2 UV1;
            layout(location = 4) in ivec2 UV2;
            #ifdef GLINT_SPECIAL
            layout(location = 5) in vec2 UV3;
            #endif
            layout(location = 6) in vec3 Normal;

            #ifndef OIT_ALPHA_ONLY
            uniform sampler2D Sampler1;
            uniform sampler2D Sampler2;

            layout(location = 0) out vec2 bore_fogDistances;
            #endif
            layout(location = 2) out vec4 vertexColor;
            #if !defined(OIT_ALPHA_ONLY) && !defined(BOREALIUM_PREMUL_LIGHTMAP)
            layout(location = 3) out vec4 lightMapColor;
            #endif
            #ifndef OIT_ALPHA_ONLY
            layout(location = 4) out vec4 overlayColor;
            #endif

            layout(location = 5) out vec2 texCoord0;
            #ifdef GLINT
            layout(location = 6) out vec2 texCoordGlint;
            #endif

            void main() {
                gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);

                #ifndef OIT_ALPHA_ONLY
                bore_fogDistances = vec2(fog_spherical_distance(Position), fog_cylindrical_distance(Position));
                #endif
                vertexColor = minecraft_mix_light(Light0_Direction, Light1_Direction, Normal, Color);
                #ifdef BOREALIUM_PREMUL_LIGHTMAP
                vec4 _b_lm = sample_lightmap(Sampler2, UV2);
                vertexColor *= _b_lm;
                vec4 _b_ov = texelFetch(Sampler1, UV1, 0);
                overlayColor = vec4(_b_ov.rgb * _b_lm.rgb, _b_ov.a);
                #elif !defined(OIT_ALPHA_ONLY)
                lightMapColor = sample_lightmap(Sampler2, UV2);
                overlayColor = texelFetch(Sampler1, UV1, 0);
                #endif

                texCoord0 = UV0;
                #ifdef GLINT
                #ifdef GLINT_SPECIAL
                texCoordGlint = (TextureMat * vec4(UV3, 0.0, 1.0)).xy;
                #else
                texCoordGlint = (TextureMat * vec4(UV0, 0.0, 1.0)).xy;
                #endif
                #endif
            }
            """;
    }

    private static String buildItemFsh(boolean paired, boolean fp16) {
        String premulMacro = paired
            ? "\n#if !defined(OIT_ALPHA_ONLY) && !defined(GLINT)\n"
              + "#define BOREALIUM_PREMUL_LIGHTMAP 1\n"
              + "#endif\n"
            : "";
        String fogIn = paired
            ? "layout(location = 0) in vec2 bore_fogDistances;\n"
            : "layout(location = 0) in float sphericalVertexDistance;\nlayout(location = 1) in float cylindricalVertexDistance;\n";
        String sph = paired ? "bore_fogDistances.x" : "sphericalVertexDistance";
        String cyl = paired ? "bore_fogDistances.y" : "cylindricalVertexDistance";

        String body = fp16
            ? """
            #if defined(OIT) || defined(OIT_ALPHA_ONLY) || defined(OIT_ACCUMULATE)
            #ifndef OIT_ALPHA_ONLY
            vec4 calculateFinalColor(vec4 color) {
                color.rgb = mix(overlayColor.rgb, color.rgb, overlayColor.a);
                #ifndef BOREALIUM_PREMUL_LIGHTMAP
                color *= lightMapColor;
                #endif

                #ifdef GLINT
                vec4 glintColor = GlintAlpha * texture(GlintSampler, texCoordGlint);
                color.rgb += glintColor.rgb * glintColor.rgb;
                #endif

                #ifdef OIT_ACCUMULATE
                color = sampleColorForAccumulation(color);
                vec4 fogColor = vec4(FogColor.rgb * color.a, FogColor.a);
                #else
                vec4 fogColor = FogColor;
                #endif

                return apply_fog(color, """ + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, fogColor);
            }
            #endif

            void main() {
                vec4 color = texture(Sampler0, texCoord0);
                #ifdef ALPHA_CUTOUT
                if (color.a < ALPHA_CUTOUT) {
                    discard;
                }
                #endif

                color *= vertexColor * ColorModulator;

                #ifdef GLINT
                color.a = max(color.a, GlintAlpha);
                #endif

                #ifdef OIT_ALPHA_ONLY
                executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
                #else
                fragColor = calculateFinalColor(color);
                #endif
            }
            #else
            void main() {
                f16vec4 color = f16vec4(texture(Sampler0, texCoord0));
                #ifdef ALPHA_CUTOUT
                if (color.a < float16_t(ALPHA_CUTOUT)) {
                    discard;
                }
                #endif

                color *= f16vec4(vertexColor) * f16vec4(ColorModulator);

                #ifdef GLINT
                color.a = max(color.a, float16_t(GlintAlpha));
                #endif

                f16vec4 ov16 = f16vec4(overlayColor);
                color.rgb = mix(ov16.rgb, color.rgb, ov16.a);
                #ifndef BOREALIUM_PREMUL_LIGHTMAP
                color *= f16vec4(lightMapColor);
                #endif

                #ifdef GLINT
                f16vec4 glintColor = float16_t(GlintAlpha) * f16vec4(texture(GlintSampler, texCoordGlint));
                color.rgb += glintColor.rgb * glintColor.rgb;
                #endif

                float fogVal = total_fog_value(""" + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd);
                float16_t fogFactor = float16_t(fogVal * FogColor.a);
                fragColor = vec4(vec3(mix(color.rgb, f16vec3(FogColor.rgb), fogFactor)), float(color.a));
            }
            #endif
            """
            : """
            #ifndef OIT_ALPHA_ONLY
            vec4 calculateFinalColor(vec4 color) {
                color.rgb = mix(overlayColor.rgb, color.rgb, overlayColor.a);
                #ifndef BOREALIUM_PREMUL_LIGHTMAP
                color *= lightMapColor;
                #endif

                #ifdef GLINT
                vec4 glintColor = GlintAlpha * texture(GlintSampler, texCoordGlint);
                color.rgb += glintColor.rgb * glintColor.rgb;
                #endif

                #ifdef OIT_ACCUMULATE
                color = sampleColorForAccumulation(color);
                vec4 fogColor = vec4(FogColor.rgb * color.a, FogColor.a);
                #else
                vec4 fogColor = FogColor;
                #endif

                return apply_fog(color, """ + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, fogColor);
            }
            #endif

            void main() {
                vec4 color = texture(Sampler0, texCoord0);
                #ifdef ALPHA_CUTOUT
                if (color.a < ALPHA_CUTOUT) {
                    discard;
                }
                #endif

                color *= vertexColor * ColorModulator;

                #ifdef GLINT
                color.a = max(color.a, GlintAlpha);
                #endif

                #ifdef OIT_ALPHA_ONLY
                executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
                #else
                fragColor = calculateFinalColor(color);
                #endif
            }
            """;

        return glslHeader(fp16)
            + premulMacro
            + """

            #ifdef GLINT
            #include <minecraft:globals.glsl>
            #endif
            #include <minecraft:fog.glsl>
            #include <minecraft:dynamictransforms.glsl>
            #include <minecraft:oit.glsl>

            uniform sampler2D Sampler0;

            #ifdef GLINT
            uniform sampler2D GlintSampler;
            #endif

            #ifndef OIT_ALPHA_ONLY
            """
            + fogIn
            + """
            #endif
            layout(location = 2) in vec4 vertexColor;
            #if !defined(OIT_ALPHA_ONLY) && !defined(BOREALIUM_PREMUL_LIGHTMAP)
            layout(location = 3) in vec4 lightMapColor;
            #endif
            #ifndef OIT_ALPHA_ONLY
            layout(location = 4) in vec4 overlayColor;
            #endif
            layout(location = 5) in vec2 texCoord0;
            #ifdef GLINT
            layout(location = 6) in vec2 texCoordGlint;
            #endif

            #ifndef OIT_ALPHA_ONLY
            layout(location = 0) out vec4 fragColor;
            #endif

            """
            + body;
    }

    // -------------------------------------------------------------------------
    // Core Block (paired fogDistances + optional FP16)
    // -------------------------------------------------------------------------

    private static String buildBlockVshPaired() {
        return """
            #version 330
            #extension GL_ARB_separate_shader_objects : require

            #include <minecraft:fog.glsl>
            #include <minecraft:dynamictransforms.glsl>
            #include <minecraft:projection.glsl>
            #include <minecraft:sample_lightmap.glsl>

            layout(location = 0) in vec3 Position;
            layout(location = 1) in vec4 Color;
            layout(location = 2) in vec2 UV0;
            layout(location = 3) in ivec2 UV2;

            #ifndef OIT_ALPHA_ONLY
            uniform sampler2D Sampler2;
            #endif

            layout(location = 0) out vec2 bore_fogDistances;
            layout(location = 2) out vec4 vertexColor;
            layout(location = 3) out vec2 texCoord0;

            void main() {
                vec3 pos = Position + ModelOffset;
                gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);

                bore_fogDistances = vec2(fog_spherical_distance(pos), fog_cylindrical_distance(pos));
                #ifndef OIT_ALPHA_ONLY
                vertexColor = Color * sample_lightmap(Sampler2, UV2);
                #else
                vertexColor = Color;
                #endif
                texCoord0 = UV0;
            }
            """;
    }

    private static String buildBlockFsh(boolean paired, boolean fp16) {
        String fogIn = paired
            ? "layout(location = 0) in vec2 bore_fogDistances;\n"
            : "layout(location = 0) in float sphericalVertexDistance;\nlayout(location = 1) in float cylindricalVertexDistance;\n";
        String sph = paired ? "bore_fogDistances.x" : "sphericalVertexDistance";
        String cyl = paired ? "bore_fogDistances.y" : "cylindricalVertexDistance";

        String body = fp16
            ? """
            #if defined(OIT) || defined(OIT_ALPHA_ONLY) || defined(OIT_ACCUMULATE)
            vec4 calculateFinalColor(vec4 color) {
                #ifdef OIT_ACCUMULATE
                color = sampleColorForAccumulation(color);
                vec4 fogColor = vec4(FogColor.rgb * color.a, FogColor.a);
                #else
                vec4 fogColor = FogColor;
                #endif

                return apply_fog(color, """ + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, fogColor);
            }

            void main() {
                vec4 color = texture(Sampler0, texCoord0) * vertexColor * ColorModulator;
                #ifdef ALPHA_CUTOUT
                if (color.a < ALPHA_CUTOUT) {
                    discard;
                }
                #endif

                #ifdef OIT_ALPHA_ONLY
                executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
                #else
                fragColor = calculateFinalColor(color);
                #endif
            }
            #else
            void main() {
                f16vec4 color = f16vec4(texture(Sampler0, texCoord0)) * f16vec4(vertexColor) * f16vec4(ColorModulator);
                #ifdef ALPHA_CUTOUT
                if (color.a < float16_t(ALPHA_CUTOUT)) {
                    discard;
                }
                #endif

                float fogVal = total_fog_value(""" + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd);
                float16_t fogFactor = float16_t(fogVal * FogColor.a);
                fragColor = vec4(vec3(mix(color.rgb, f16vec3(FogColor.rgb), fogFactor)), float(color.a));
            }
            #endif
            """
            : """
            vec4 calculateFinalColor(vec4 color) {
                #ifdef OIT_ACCUMULATE
                color = sampleColorForAccumulation(color);
                vec4 fogColor = vec4(FogColor.rgb * color.a, FogColor.a);
                #else
                vec4 fogColor = FogColor;
                #endif

                return apply_fog(color, """ + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, fogColor);
            }

            void main() {
                vec4 color = texture(Sampler0, texCoord0) * vertexColor * ColorModulator;
                #ifdef ALPHA_CUTOUT
                if (color.a < ALPHA_CUTOUT) {
                    discard;
                }
                #endif

                #ifdef OIT_ALPHA_ONLY
                executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
                #else
                fragColor = calculateFinalColor(color);
                #endif
            }
            """;

        return glslHeader(fp16)
            + """

            #include <minecraft:fog.glsl>
            #include <minecraft:dynamictransforms.glsl>
            #include <minecraft:oit.glsl>

            uniform sampler2D Sampler0;

            """
            + fogIn
            + """
            layout(location = 2) in vec4 vertexColor;
            layout(location = 3) in vec2 texCoord0;

            #ifndef OIT_ALPHA_ONLY
            layout(location = 0) out vec4 fragColor;
            #endif

            """
            + body;
    }

    // -------------------------------------------------------------------------
    // Core Particle (paired fogDistances + optional FP16)
    // -------------------------------------------------------------------------

    private static String buildParticleVshPaired() {
        return """
            #version 330
            #extension GL_ARB_separate_shader_objects : require

            #include <minecraft:fog.glsl>
            #include <minecraft:dynamictransforms.glsl>
            #include <minecraft:projection.glsl>
            #include <minecraft:sample_lightmap.glsl>

            layout(location = 0) in vec3 Position;
            layout(location = 1) in vec2 UV0;
            layout(location = 2) in vec4 Color;
            layout(location = 3) in ivec2 UV2;

            uniform sampler2D Sampler2;

            layout(location = 0) out vec2 bore_fogDistances;
            layout(location = 2) out vec2 texCoord0;
            layout(location = 3) out vec4 vertexColor;

            void main() {
                gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);

                bore_fogDistances = vec2(fog_spherical_distance(Position), fog_cylindrical_distance(Position));
                texCoord0 = UV0;
                vertexColor = Color * sample_lightmap(Sampler2, UV2);
            }
            """;
    }

    private static String buildParticleFsh(boolean paired, boolean fp16) {
        String fogIn = paired
            ? "layout(location = 0) in vec2 bore_fogDistances;\n"
            : "layout(location = 0) in float sphericalVertexDistance;\nlayout(location = 1) in float cylindricalVertexDistance;\n";
        String sph = paired ? "bore_fogDistances.x" : "sphericalVertexDistance";
        String cyl = paired ? "bore_fogDistances.y" : "cylindricalVertexDistance";

        String body = fp16
            ? """
            #if defined(OIT) || defined(OIT_ALPHA_ONLY) || defined(OIT_ACCUMULATE)
            vec4 calculateFinalColor(vec4 color) {
                #ifdef OIT_ACCUMULATE
                color = sampleColorForAccumulation(color);
                vec4 fogColor = vec4(FogColor.rgb * color.a, FogColor.a);
                #else
                vec4 fogColor = FogColor;
                #endif

                return apply_fog(color, """ + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, fogColor);
            }

            void main() {
                vec4 color = texture(Sampler0, texCoord0) * vertexColor * ColorModulator;
                if (color.a < 0.1) {
                    discard;
                }

                #ifdef OIT_ALPHA_ONLY
                executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
                #else
                fragColor = calculateFinalColor(color);
                #endif
            }
            #else
            void main() {
                f16vec4 color = f16vec4(texture(Sampler0, texCoord0)) * f16vec4(vertexColor) * f16vec4(ColorModulator);
                if (color.a < float16_t(0.1)) {
                    discard;
                }

                float fogVal = total_fog_value(""" + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd);
                float16_t fogFactor = float16_t(fogVal * FogColor.a);
                fragColor = vec4(vec3(mix(color.rgb, f16vec3(FogColor.rgb), fogFactor)), float(color.a));
            }
            #endif
            """
            : """
            vec4 calculateFinalColor(vec4 color) {
                #ifdef OIT_ACCUMULATE
                color = sampleColorForAccumulation(color);
                vec4 fogColor = vec4(FogColor.rgb * color.a, FogColor.a);
                #else
                vec4 fogColor = FogColor;
                #endif

                return apply_fog(color, """ + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, fogColor);
            }

            void main() {
                vec4 color = texture(Sampler0, texCoord0) * vertexColor * ColorModulator;
                if (color.a < 0.1) {
                    discard;
                }

                #ifdef OIT_ALPHA_ONLY
                executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
                #else
                fragColor = calculateFinalColor(color);
                #endif
            }
            """;

        return glslHeader(fp16)
            + """

            #include <minecraft:fog.glsl>
            #include <minecraft:dynamictransforms.glsl>
            #include <minecraft:oit.glsl>

            uniform sampler2D Sampler0;

            """
            + fogIn
            + """
            layout(location = 2) in vec2 texCoord0;
            layout(location = 3) in vec4 vertexColor;

            #ifndef OIT_ALPHA_ONLY
            layout(location = 0) out vec4 fragColor;
            #endif

            """
            + body;
    }

    // -------------------------------------------------------------------------
    // Core Text (paired fogDistances, strictly FP32)
    // -------------------------------------------------------------------------

    private static String buildTextVshPaired() {
        return """
            #version 330
            #extension GL_ARB_separate_shader_objects : require

            #if !defined(IS_GUI) && !defined(IS_SEE_THROUGH)
            #include <minecraft:fog.glsl>
            #include <minecraft:sample_lightmap.glsl>
            #endif

            #include <minecraft:dynamictransforms.glsl>
            #include <minecraft:projection.glsl>

            layout(location = 0) in vec3 Position;
            layout(location = 1) in vec4 Color;
            layout(location = 2) in vec2 UV0;
            #if !defined(IS_GUI) && !defined(IS_SEE_THROUGH)
            layout(location = 3) in ivec2 UV2;
            #endif

            #if !defined(IS_GUI) && !defined(IS_SEE_THROUGH)
            uniform sampler2D Sampler2;
            layout(location = 0) out vec2 bore_fogDistances;
            #endif

            layout(location = 2) out vec4 vertexColor;
            layout(location = 3) out vec2 texCoord0;

            void main() {
                gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);

            #if !defined(IS_GUI) && !defined(IS_SEE_THROUGH)
                bore_fogDistances = vec2(fog_spherical_distance(Position), fog_cylindrical_distance(Position));
                vertexColor = Color * sample_lightmap(Sampler2, UV2);
            #else
                vertexColor = Color;
            #endif
                texCoord0 = UV0;
            }
            """;
    }

    private static String buildTextFsh(boolean paired) {
        String fogIn = paired
            ? "layout(location = 0) in vec2 bore_fogDistances;\n"
            : "layout(location = 0) in float sphericalVertexDistance;\nlayout(location = 1) in float cylindricalVertexDistance;\n";
        String sph = paired ? "bore_fogDistances.x" : "sphericalVertexDistance";
        String cyl = paired ? "bore_fogDistances.y" : "cylindricalVertexDistance";

        String calcFinal = """
            vec4 calculateFinalColor(vec4 color) {
                #ifdef OIT_ACCUMULATE
                color = sampleColorForAccumulation(color);
                #endif

                #if !defined(IS_SEE_THROUGH) && !defined(IS_GUI)
                #ifdef OIT_ACCUMULATE
                vec4 fogColor = vec4(FogColor.rgb * color.a, FogColor.a);
                #else
                vec4 fogColor = FogColor;
                #endif
                color = apply_fog(color, """ + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, fogColor);
                #endif

                return color;
            }
            """;

        return glslHeader(false)
            + """

            #if !defined(IS_GUI) && !defined(IS_SEE_THROUGH)
            #include <minecraft:fog.glsl>
            #endif

            #include <minecraft:dynamictransforms.glsl>
            #include <minecraft:oit.glsl>

            uniform sampler2D Sampler0;

            #if !defined(IS_GUI) && !defined(IS_SEE_THROUGH)
            """
            + fogIn
            + """
            #endif

            layout(location = 2) in vec4 vertexColor;
            layout(location = 3) in vec2 texCoord0;

            #ifndef OIT_ALPHA_ONLY
            layout(location = 0) out vec4 fragColor;
            #endif

            """
            + calcFinal
            + """

            void main() {
                #ifdef IS_GRAYSCALE
                vec4 texColor = texture(Sampler0, texCoord0).rrrr;
                #else
                vec4 texColor = texture(Sampler0, texCoord0);
                #endif

                vec4 color = texColor * vertexColor * ColorModulator;

                if (color.a < 0.1) {
                    discard;
                }

                #ifdef OIT_ALPHA_ONLY
                executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
                #else
                fragColor = calculateFinalColor(color);
                #endif
            }
            """;
    }

    // -------------------------------------------------------------------------
    // Depth-write-off GUI shaders (strictly FP32, discard stripped for AGX3B HSR)
    // -------------------------------------------------------------------------

    private static String buildGuiFshNoDiscard() {
        return """
            #version 330
            #extension GL_ARB_separate_shader_objects : require

            layout(std140) uniform DynamicTransforms {
                mat4 ModelViewMat;
                mat4 TextureMat;
                vec4 ColorModulator;
                vec3 ModelOffset;
            };

            layout(location = 0) in vec4 vertexColor;

            layout(location = 0) out vec4 fragColor;

            void main() {
                fragColor = vertexColor * ColorModulator;
            }
            """;
    }

    private static String buildPositionTexColorFshNoDiscard() {
        return """
            #version 330
            #extension GL_ARB_separate_shader_objects : require

            layout(std140) uniform DynamicTransforms {
                mat4 ModelViewMat;
                mat4 TextureMat;
                vec4 ColorModulator;
                vec3 ModelOffset;
            };

            uniform sampler2D Sampler0;

            layout(location = 0) in vec2 texCoord0;
            layout(location = 1) in vec4 vertexColor;

            layout(location = 0) out vec4 fragColor;

            void main() {
                fragColor = texture(Sampler0, texCoord0) * vertexColor * ColorModulator;
            }
            """;
    }

    private static String buildPositionTexFshNoDiscard() {
        return """
            #version 330
            #extension GL_ARB_separate_shader_objects : require

            #include <minecraft:dynamictransforms.glsl>

            uniform sampler2D Sampler0;

            layout(location = 0) in vec2 texCoord0;

            layout(location = 0) out vec4 fragColor;

            void main() {
                fragColor = texture(Sampler0, texCoord0) * ColorModulator;
            }
            """;
    }

    private static String buildPositionColorFshNoDiscard() {
        return """
            #version 330
            #extension GL_ARB_separate_shader_objects : require

            #include <minecraft:dynamictransforms.glsl>
            #include <minecraft:oit.glsl>

            layout(location = 0) in vec4 vertexColor;

            #ifndef OIT_ALPHA_ONLY
            layout(location = 0) out vec4 fragColor;
            #endif

            vec4 calculateFinalColor(vec4 color) {
                #ifdef OIT_ACCUMULATE
                color = sampleColorForAccumulation(color);
                #endif
                return color;
            }

            void main() {
                vec4 color = vertexColor;
                #if defined(OIT) || defined(OIT_ALPHA_ONLY) || defined(OIT_ACCUMULATE)
                if (color.a == 0.0) {
                    discard;
                }
                #endif

                color *= ColorModulator;

                #ifdef OIT_ALPHA_ONLY
                executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
                #else
                fragColor = calculateFinalColor(color);
                #endif
            }
            """;
    }

    // -------------------------------------------------------------------------
    // Core Vanilla Terrain (paired fogDistances + AGX3_TEX_W16 RGSS/Nearest FP16)
    // -------------------------------------------------------------------------

    private static String buildTerrainVshPaired() {
        return """
            #version 330
            #extension GL_ARB_separate_shader_objects : require

            #include <minecraft:fog.glsl>
            #include <minecraft:globals.glsl>
            #include <minecraft:projection.glsl>
            #include <minecraft:sample_lightmap.glsl>
            #include <minecraft:terrainglobals.glsl>
            #ifndef MULTIDRAW_TERRAIN
                #include <minecraft:chunksection.glsl>
            #endif

            layout(location = 0) in vec3 Position;
            layout(location = 1) in vec4 Color;
            layout(location = 2) in vec2 UV0;
            layout(location = 3) in ivec2 UV2;
            #ifdef MULTIDRAW_TERRAIN
            layout(location = 4) in ivec3 ChunkPosition;
            layout(location = 5) in float ChunkVisibility;
            #endif

            #ifndef OIT_ALPHA_ONLY
            uniform sampler2D Sampler2;
            #endif

            layout(location = 0) out vec2 bore_fogDistances;
            layout(location = 2) out vec4 vertexColor;
            layout(location = 3) out vec2 texCoord0;
            layout(location = 4) out float chunkVisibility;

            void main() {
                vec3 pos = Position + (ChunkPosition - CameraBlockPos) + CameraOffset;
                gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);

                bore_fogDistances = vec2(fog_spherical_distance(pos), fog_cylindrical_distance(pos));
                #ifndef OIT_ALPHA_ONLY
                vertexColor = Color * sample_lightmap(Sampler2, UV2);
                #else
                vertexColor = Color;
                #endif
                texCoord0 = UV0;

                const float chunkFullyVisibleRange = 16.0;
                float dist = length(pos);
                chunkVisibility = mix(1.0, ChunkVisibility, clamp((dist - chunkFullyVisibleRange) / chunkFullyVisibleRange, 0.0, 1.0));
            }
            """;
    }

    private static String buildTerrainFsh(boolean paired, boolean fp16) {
        String fogIn = paired
            ? "layout(location = 0) in vec2 bore_fogDistances;\n"
            : "layout(location = 0) in float sphericalVertexDistance;\nlayout(location = 1) in float cylindricalVertexDistance;\n";
        String sph = paired ? "bore_fogDistances.x" : "sphericalVertexDistance";
        String cyl = paired ? "bore_fogDistances.y" : "cylindricalVertexDistance";

        String body = fp16
            ? """
            #if defined(OIT) || defined(OIT_ALPHA_ONLY) || defined(OIT_ACCUMULATE)
            #include <minecraft:texture_sampling.glsl>

            vec4 calculateFinalColor(vec4 color) {
                #ifdef OIT_ACCUMULATE
                color = sampleColorForAccumulation(color);
                vec4 fogColor = vec4(FogColor.rgb * color.a, FogColor.a);
                #else
                vec4 fogColor = FogColor;
                #endif
                return apply_fog(color, """ + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, fogColor);
            }

            void main() {
                vec4 color = (UseRgss == 1 ? sampleRGSS(Sampler0, texCoord0, 1.0f / TextureSize) : sampleNearest(Sampler0, texCoord0, 1.0f / TextureSize)) * vertexColor;
                #ifndef OIT_ALPHA_ONLY
                color = mix(FogColor * vec4(1, 1, 1, color.a), color, chunkVisibility);
                #endif
                #ifdef ALPHA_CUTOUT
                if (color.a < ALPHA_CUTOUT) {
                    discard;
                }
                #endif

                #ifdef OIT_ALPHA_ONLY
                executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
                #else
                fragColor = calculateFinalColor(color);
                #endif
            }
            #else
            f16vec4 bore_sampleNearest16(sampler2D source, vec2 uv, vec2 pixelSize, vec2 du, vec2 dv, vec2 invScreenSize) {
                vec2 invPixelSize = 1.0 / pixelSize;
                vec2 uvTexelCoords = uv * invPixelSize;
                vec2 texelCenter = round(uvTexelCoords) - 0.5;
                vec2 texelOffset = uvTexelCoords - texelCenter;
                texelOffset = clamp((texelOffset - 0.5) * (pixelSize * invScreenSize) + 0.5, 0.0, 1.0);
                return f16vec4(textureGrad(source, (texelCenter + texelOffset) * pixelSize, du, dv));
            }

            f16vec4 bore_sampleNearest16(sampler2D source, vec2 uv, vec2 pixelSize) {
                vec2 du = dFdx(uv);
                vec2 dv = dFdy(uv);
                vec2 invScreenSize = inversesqrt(max(du * du + dv * dv, vec2(1e-30)));
                return bore_sampleNearest16(source, uv, pixelSize, du, dv, invScreenSize);
            }

            f16vec4 bore_sampleRGSS16(sampler2D source, vec2 uv, vec2 pixelSize) {
                vec2 du = dFdx(uv);
                vec2 dv = dFdy(uv);

                vec2 texelScreenSize2 = du * du + dv * dv;
                float maxTexelSize2 = max(texelScreenSize2.x, texelScreenSize2.y);
                float minPixelSize = min(pixelSize.x, pixelSize.y);
                float minPixelSize2 = minPixelSize * minPixelSize;

                if (maxTexelSize2 <= minPixelSize2) {
                    return bore_sampleNearest16(source, uv, pixelSize, du, dv, inversesqrt(max(texelScreenSize2, vec2(1e-30))));
                }

                float mipArea2 = max(texelScreenSize2.x * texelScreenSize2.y, minPixelSize2 * minPixelSize2);
                float mipLevelExact = max(0.0, 0.25 * log2(mipArea2) - log2(minPixelSize));

                f16vec4 rgssColor = (
                    f16vec4(textureLod(source, uv + vec2(0.125, 0.375) * pixelSize, mipLevelExact)) +
                    f16vec4(textureLod(source, uv + vec2(-0.125, -0.375) * pixelSize, mipLevelExact)) +
                    f16vec4(textureLod(source, uv + vec2(0.375, -0.125) * pixelSize, mipLevelExact)) +
                    f16vec4(textureLod(source, uv + vec2(-0.375, 0.125) * pixelSize, mipLevelExact))
                ) * float16_t(0.25);

                if (maxTexelSize2 >= 4.0 * minPixelSize2) {
                    return rgssColor;
                }

                float16_t blendFactor = float16_t(smoothstep(minPixelSize, minPixelSize * 2.0, sqrt(maxTexelSize2)));
                f16vec4 nearestColor = bore_sampleNearest16(source, uv, pixelSize, du, dv, inversesqrt(max(texelScreenSize2, vec2(1e-30))));
                return mix(nearestColor, rgssColor, blendFactor);
            }

            void main() {
                vec2 pixelSize = 1.0 / TextureSize;
                f16vec4 color = (UseRgss == 1
                    ? bore_sampleRGSS16(Sampler0, texCoord0, pixelSize)
                    : bore_sampleNearest16(Sampler0, texCoord0, pixelSize)) * f16vec4(vertexColor);
                color = mix(f16vec4(f16vec3(FogColor.rgb), float16_t(FogColor.a) * color.a), color, float16_t(chunkVisibility));
                #ifdef ALPHA_CUTOUT
                if (color.a < float16_t(ALPHA_CUTOUT)) {
                    discard;
                }
                #endif

                float fogVal = total_fog_value(""" + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd);
                float16_t fogFactor = float16_t(fogVal * FogColor.a);
                fragColor = vec4(vec3(mix(color.rgb, f16vec3(FogColor.rgb), fogFactor)), float(color.a));
            }
            #endif
            """
            : """
            #include <minecraft:texture_sampling.glsl>

            vec4 calculateFinalColor(vec4 color) {
                #ifdef OIT_ACCUMULATE
                color = sampleColorForAccumulation(color);
                vec4 fogColor = vec4(FogColor.rgb * color.a, FogColor.a);
                #else
                vec4 fogColor = FogColor;
                #endif
                return apply_fog(color, """ + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, fogColor);
            }

            void main() {
                vec4 color = (UseRgss == 1 ? sampleRGSS(Sampler0, texCoord0, 1.0f / TextureSize) : sampleNearest(Sampler0, texCoord0, 1.0f / TextureSize)) * vertexColor;
                #ifndef OIT_ALPHA_ONLY
                color = mix(FogColor * vec4(1, 1, 1, color.a), color, chunkVisibility);
                #endif
                #ifdef ALPHA_CUTOUT
                if (color.a < ALPHA_CUTOUT) {
                    discard;
                }
                #endif

                #ifdef OIT_ALPHA_ONLY
                executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
                #else
                fragColor = calculateFinalColor(color);
                #endif
            }
            """;

        return glslHeader(fp16)
            + """

            #include <minecraft:fog.glsl>
            #include <minecraft:globals.glsl>
            #include <minecraft:oit.glsl>
            #include <minecraft:terrainglobals.glsl>
            #ifndef MULTIDRAW_TERRAIN
                #include <minecraft:chunksection.glsl>
            #endif

            uniform sampler2D Sampler0;

            """
            + fogIn
            + """
            layout(location = 2) in vec4 vertexColor;
            layout(location = 3) in vec2 texCoord0;
            layout(location = 4) in float chunkVisibility;

            #ifndef OIT_ALPHA_ONLY
            layout(location = 0) out vec4 fragColor;
            #endif

            """
            + body;
    }

    // -------------------------------------------------------------------------
    // Core Position (paired fogDistances + optional FP16)
    // -------------------------------------------------------------------------

    private static String buildPositionVshPaired() {
        return buildSkyVshPaired();
    }

    private static String buildPositionFsh(boolean paired, boolean fp16) {
        String inputs = paired
            ? "layout(location = 0) in vec2 bore_fogDistances;\n"
            : "layout(location = 0) in float sphericalVertexDistance;\nlayout(location = 1) in float cylindricalVertexDistance;\n";
        String sph = paired ? "bore_fogDistances.x" : "sphericalVertexDistance";
        String cyl = paired ? "bore_fogDistances.y" : "cylindricalVertexDistance";

        String mainBody = fp16
            ? """
            void main() {
                float fogVal = total_fog_value(""" + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd);
                float16_t fogFactor = float16_t(fogVal * FogColor.a);
                f16vec4 modCol = f16vec4(ColorModulator);
                fragColor = vec4(vec3(mix(modCol.rgb, f16vec3(FogColor.rgb), fogFactor)), float(modCol.a));
            }
            """
            : """
            void main() {
                fragColor = apply_fog(ColorModulator, """ + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, FogColor);
            }
            """;

        return glslHeader(fp16)
            + "\n#include <minecraft:fog.glsl>\n#include <minecraft:dynamictransforms.glsl>\n\n"
            + inputs
            + "\nlayout(location = 0) out vec4 fragColor;\n\n"
            + mainBody;
    }

    // -------------------------------------------------------------------------
    // Core Entity Shadow (paired fogDistances + AGX3_TEX_W16 FP16)
    // -------------------------------------------------------------------------

    private static String buildEntityShadowVshPaired() {
        return """
            #version 330
            #extension GL_ARB_separate_shader_objects : require

            #include <minecraft:fog.glsl>
            #include <minecraft:dynamictransforms.glsl>
            #include <minecraft:projection.glsl>

            layout(location = 0) in vec3 Position;
            layout(location = 1) in vec4 Color;
            layout(location = 2) in vec2 UV0;

            layout(location = 0) out vec2 bore_fogDistances;
            layout(location = 2) out vec4 vertexColor;
            layout(location = 3) out vec2 texCoord0;

            void main() {
                gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);

                bore_fogDistances = vec2(fog_spherical_distance(Position), fog_cylindrical_distance(Position));
                vertexColor = Color;
                texCoord0 = UV0;
            }
            """;
    }

    private static String buildEntityShadowFsh(boolean paired, boolean fp16) {
        String fogIn = paired
            ? "layout(location = 0) in vec2 bore_fogDistances;\n"
            : "layout(location = 0) in float sphericalVertexDistance;\nlayout(location = 1) in float cylindricalVertexDistance;\n";
        String sph = paired ? "bore_fogDistances.x" : "sphericalVertexDistance";
        String cyl = paired ? "bore_fogDistances.y" : "cylindricalVertexDistance";

        String body = fp16
            ? """
            #if defined(OIT) || defined(OIT_ALPHA_ONLY) || defined(OIT_ACCUMULATE)
            vec4 calculateFinalColor(vec4 color) {
                #ifdef OIT_ACCUMULATE
                color = sampleColorForAccumulation(color);
                vec4 fogColor = vec4(FogColor.rgb * color.a, FogColor.a);
                #else
                vec4 fogColor = FogColor;
                #endif
                return apply_fog(color, """ + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, fogColor);
            }

            void main() {
                vec4 color = texture(Sampler0, clamp(texCoord0, 0.0, 1.0));
                color *= vertexColor * ColorModulator;
                #ifdef OIT_ALPHA_ONLY
                executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
                #else
                fragColor = calculateFinalColor(color);
                #endif
            }
            #else
            void main() {
                f16vec4 color = f16vec4(texture(Sampler0, clamp(texCoord0, 0.0, 1.0))) * f16vec4(vertexColor) * f16vec4(ColorModulator);
                float fogVal = total_fog_value(""" + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd);
                float16_t fogFactor = float16_t(fogVal * FogColor.a);
                fragColor = vec4(vec3(mix(color.rgb, f16vec3(FogColor.rgb), fogFactor)), float(color.a));
            }
            #endif
            """
            : """
            vec4 calculateFinalColor(vec4 color) {
                #ifdef OIT_ACCUMULATE
                color = sampleColorForAccumulation(color);
                vec4 fogColor = vec4(FogColor.rgb * color.a, FogColor.a);
                #else
                vec4 fogColor = FogColor;
                #endif
                return apply_fog(color, """ + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, fogColor);
            }

            void main() {
                vec4 color = texture(Sampler0, clamp(texCoord0, 0.0, 1.0));
                color *= vertexColor * ColorModulator;
                #ifdef OIT_ALPHA_ONLY
                executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
                #else
                fragColor = calculateFinalColor(color);
                #endif
            }
            """;

        return glslHeader(fp16)
            + """

            #include <minecraft:fog.glsl>
            #include <minecraft:dynamictransforms.glsl>
            #include <minecraft:oit.glsl>

            uniform sampler2D Sampler0;

            """
            + fogIn
            + """
            layout(location = 2) in vec4 vertexColor;
            layout(location = 3) in vec2 texCoord0;

            #ifndef OIT_ALPHA_ONLY
            layout(location = 0) out vec4 fragColor;
            #endif

            """
            + body;
    }

    // -------------------------------------------------------------------------
    // Core Crumbling (paired fogDistances + AGX3_TEX_W16 FP16)
    // -------------------------------------------------------------------------

    private static String buildCrumblingVshPaired() {
        return """
            #version 330
            #extension GL_ARB_separate_shader_objects : require

            #include <minecraft:fog.glsl>
            #include <minecraft:dynamictransforms.glsl>
            #include <minecraft:projection.glsl>

            layout(location = 0) in vec3 Position;
            layout(location = 1) in vec4 Color;
            layout(location = 2) in vec2 UV0;
            layout(location = 3) in ivec2 UV2;

            layout(location = 0) out vec2 bore_fogDistances;
            layout(location = 2) out vec4 vertexColor;
            layout(location = 3) out vec2 texCoord0;

            void main() {
                gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);

                bore_fogDistances = vec2(fog_spherical_distance(Position), fog_cylindrical_distance(Position));
                vertexColor = Color;
                texCoord0 = UV0;
            }
            """;
    }

    private static String buildCrumblingFsh(boolean paired, boolean fp16) {
        String fogIn = paired
            ? "layout(location = 0) in vec2 bore_fogDistances;\n"
            : "layout(location = 0) in float sphericalVertexDistance;\nlayout(location = 1) in float cylindricalVertexDistance;\n";
        String sph = paired ? "bore_fogDistances.x" : "sphericalVertexDistance";
        String cyl = paired ? "bore_fogDistances.y" : "cylindricalVertexDistance";

        String body = fp16
            ? """
            #if defined(OIT) || defined(OIT_ALPHA_ONLY) || defined(OIT_ACCUMULATE)
            vec4 calculateFinalColor(vec4 color) {
                #ifdef OIT_ACCUMULATE
                color = sampleColorForAccumulation(color);
                vec4 fogColor = vec4(FogColor.rgb * color.a, FogColor.a);
                #else
                vec4 fogColor = FogColor;
                #endif
                return apply_fog(color, """ + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, fogColor);
            }

            void main() {
                vec4 color = texture(Sampler0, texCoord0) * vertexColor;
                if (color.a < 0.1) {
                    discard;
                }
                #ifndef OIT_DEPTH_BOUNDS
                color = color * ColorModulator;
                #endif

                #ifdef OIT_ALPHA_ONLY
                executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
                #else
                fragColor = calculateFinalColor(color);
                #endif
            }
            #else
            void main() {
                f16vec4 color = f16vec4(texture(Sampler0, texCoord0)) * f16vec4(vertexColor);
                if (color.a < float16_t(0.1)) {
                    discard;
                }
                #ifndef OIT_DEPTH_BOUNDS
                color *= f16vec4(ColorModulator);
                #endif

                float fogVal = total_fog_value(""" + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd);
                float16_t fogFactor = float16_t(fogVal * FogColor.a);
                fragColor = vec4(vec3(mix(color.rgb, f16vec3(FogColor.rgb), fogFactor)), float(color.a));
            }
            #endif
            """
            : """
            vec4 calculateFinalColor(vec4 color) {
                #ifdef OIT_ACCUMULATE
                color = sampleColorForAccumulation(color);
                vec4 fogColor = vec4(FogColor.rgb * color.a, FogColor.a);
                #else
                vec4 fogColor = FogColor;
                #endif
                return apply_fog(color, """ + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, fogColor);
            }

            void main() {
                vec4 color = texture(Sampler0, texCoord0) * vertexColor;
                if (color.a < 0.1) {
                    discard;
                }
                #ifndef OIT_DEPTH_BOUNDS
                color = color * ColorModulator;
                #endif

                #ifdef OIT_ALPHA_ONLY
                executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
                #else
                fragColor = calculateFinalColor(color);
                #endif
            }
            """;

        return glslHeader(fp16)
            + """

            #include <minecraft:fog.glsl>
            #include <minecraft:dynamictransforms.glsl>
            #include <minecraft:oit.glsl>

            uniform sampler2D Sampler0;

            """
            + fogIn
            + """
            layout(location = 2) in vec4 vertexColor;
            layout(location = 3) in vec2 texCoord0;

            #ifndef OIT_ALPHA_ONLY
            layout(location = 0) out vec4 fragColor;
            #endif

            """
            + body;
    }

    // -------------------------------------------------------------------------
    // Core Leash (paired fogDistances + flat vertexColor + optional FP16)
    // -------------------------------------------------------------------------

    private static String buildLeashVshPaired() {
        return """
            #version 330
            #extension GL_ARB_separate_shader_objects : require

            #include <minecraft:fog.glsl>
            #include <minecraft:dynamictransforms.glsl>
            #include <minecraft:projection.glsl>
            #include <minecraft:sample_lightmap.glsl>

            layout(location = 0) in vec3 Position;
            layout(location = 1) in vec4 Color;
            layout(location = 2) in ivec2 UV2;

            uniform sampler2D Sampler2;

            layout(location = 0) out vec2 bore_fogDistances;
            layout(location = 2) flat out vec4 vertexColor;

            void main() {
                gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);

                bore_fogDistances = vec2(fog_spherical_distance(Position), fog_cylindrical_distance(Position));
                vertexColor = Color * ColorModulator * sample_lightmap(Sampler2, UV2);
            }
            """;
    }

    private static String buildLeashFsh(boolean paired, boolean fp16) {
        String fogIn = paired
            ? "layout(location = 0) in vec2 bore_fogDistances;\n"
            : "layout(location = 0) in float sphericalVertexDistance;\nlayout(location = 1) in float cylindricalVertexDistance;\n";
        String sph = paired ? "bore_fogDistances.x" : "sphericalVertexDistance";
        String cyl = paired ? "bore_fogDistances.y" : "cylindricalVertexDistance";

        String mainBody = fp16
            ? """
            void main() {
                float fogVal = total_fog_value(""" + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd);
                float16_t fogFactor = float16_t(fogVal * FogColor.a);
                f16vec4 c16 = f16vec4(vertexColor);
                fragColor = vec4(vec3(mix(c16.rgb, f16vec3(FogColor.rgb), fogFactor)), float(c16.a));
            }
            """
            : """
            void main() {
                fragColor = apply_fog(vertexColor, """ + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, FogColor);
            }
            """;

        return glslHeader(fp16)
            + "\n#include <minecraft:fog.glsl>\n\n"
            + fogIn
            + "layout(location = 2) flat in vec4 vertexColor;\n\n"
            + "layout(location = 0) out vec4 fragColor;\n\n"
            + mainBody;
    }

    // -------------------------------------------------------------------------
    // Core Lightning (paired fogDistances + optional FP16)
    // -------------------------------------------------------------------------

    private static String buildLightningVshPaired() {
        return """
            #version 330
            #extension GL_ARB_separate_shader_objects : require

            #include <minecraft:fog.glsl>
            #include <minecraft:dynamictransforms.glsl>
            #include <minecraft:projection.glsl>

            layout(location = 0) in vec3 Position;
            layout(location = 1) in vec4 Color;

            layout(location = 0) out vec2 bore_fogDistances;
            layout(location = 2) out vec4 vertexColor;

            void main() {
                gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);

                bore_fogDistances = vec2(fog_spherical_distance(Position), fog_cylindrical_distance(Position));
                vertexColor = Color;
            }
            """;
    }

    private static String buildLightningFsh(boolean paired, boolean fp16) {
        String fogIn = paired
            ? "layout(location = 0) in vec2 bore_fogDistances;\n"
            : "layout(location = 0) in float sphericalVertexDistance;\nlayout(location = 1) in float cylindricalVertexDistance;\n";
        String sph = paired ? "bore_fogDistances.x" : "sphericalVertexDistance";
        String cyl = paired ? "bore_fogDistances.y" : "cylindricalVertexDistance";

        String body = fp16
            ? """
            #if defined(OIT) || defined(OIT_ALPHA_ONLY) || defined(OIT_ACCUMULATE)
            vec4 calculateFinalColor(vec4 color) {
                #ifdef OIT_ACCUMULATE
                color = sampleColorForAccumulation(color);
                #endif
                return color;
            }

            void main() {
                vec4 color = vertexColor * ColorModulator * (1.0f - total_fog_value(""" + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd));
                #ifdef OIT_ALPHA_ONLY
                executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
                #else
                fragColor = calculateFinalColor(color);
                #endif
            }
            #else
            void main() {
                float fogVal = total_fog_value(""" + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd);
                f16vec4 color = f16vec4(vertexColor) * f16vec4(ColorModulator) * float16_t(1.0 - fogVal);
                fragColor = vec4(color);
            }
            #endif
            """
            : """
            vec4 calculateFinalColor(vec4 color) {
                #ifdef OIT_ACCUMULATE
                color = sampleColorForAccumulation(color);
                #endif
                return color;
            }

            void main() {
                vec4 color = vertexColor * ColorModulator * (1.0f - total_fog_value(""" + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd));
                #ifdef OIT_ALPHA_ONLY
                executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
                #else
                fragColor = calculateFinalColor(color);
                #endif
            }
            """;

        return glslHeader(fp16)
            + """

            #include <minecraft:fog.glsl>
            #include <minecraft:dynamictransforms.glsl>
            #include <minecraft:oit.glsl>

            """
            + fogIn
            + """
            layout(location = 2) in vec4 vertexColor;

            #ifndef OIT_ALPHA_ONLY
            layout(location = 0) out vec4 fragColor;
            #endif

            """
            + body;
    }

    // -------------------------------------------------------------------------
    // Core Lines (paired fogDistances + optional FP16; VS geometry strictly FP32)
    // -------------------------------------------------------------------------

    private static String buildLinesVshPaired() {
        return """
            #version 330
            #extension GL_ARB_separate_shader_objects : require

            #include <minecraft:fog.glsl>
            #include <minecraft:globals.glsl>
            #include <minecraft:dynamictransforms.glsl>
            #include <minecraft:projection.glsl>

            layout(location = 0) in vec3 Position;
            layout(location = 1) in vec4 Color;
            layout(location = 2) in vec3 Normal;
            layout(location = 3) in float LineWidth;

            layout(location = 0) out vec2 bore_fogDistances;
            layout(location = 2) out vec4 vertexColor;

            const float VIEW_SHRINK = 1.0 - (1.0 / 256.0);
            const mat4 VIEW_SCALE = mat4(
                VIEW_SHRINK, 0.0, 0.0, 0.0,
                0.0, VIEW_SHRINK, 0.0, 0.0,
                0.0, 0.0, VIEW_SHRINK, 0.0,
                0.0, 0.0, 0.0, 1.0
            );

            void main() {
                vec4 linePosStart = ProjMat * VIEW_SCALE * ModelViewMat * vec4(Position, 1.0);
                vec4 linePosEnd = ProjMat * VIEW_SCALE * ModelViewMat * vec4(Position + Normal, 1.0);

                vec3 ndc1 = linePosStart.xyz / linePosStart.w;
                vec3 ndc2 = linePosEnd.xyz / linePosEnd.w;

                vec2 lineScreenDirection = normalize((ndc2.xy - ndc1.xy) * ScreenSize);
                vec2 lineOffset = vec2(-lineScreenDirection.y, lineScreenDirection.x) * LineWidth / ScreenSize;

                if (lineOffset.x < 0.0) {
                    lineOffset *= -1.0;
                }

                if (gl_VertexIndex % 2 == 0) {
                    gl_Position = vec4((ndc1 + vec3(lineOffset, 0.0)) * linePosStart.w, linePosStart.w);
                } else {
                    gl_Position = vec4((ndc1 - vec3(lineOffset, 0.0)) * linePosStart.w, linePosStart.w);
                }

                bore_fogDistances = vec2(fog_spherical_distance(Position), fog_cylindrical_distance(Position));
                vertexColor = Color;
            }
            """;
    }

    private static String buildLinesFsh(boolean paired, boolean fp16) {
        String fogIn = paired
            ? "layout(location = 0) in vec2 bore_fogDistances;\n"
            : "layout(location = 0) in float sphericalVertexDistance;\nlayout(location = 1) in float cylindricalVertexDistance;\n";
        String sph = paired ? "bore_fogDistances.x" : "sphericalVertexDistance";
        String cyl = paired ? "bore_fogDistances.y" : "cylindricalVertexDistance";

        String body = fp16
            ? """
            #if defined(OIT) || defined(OIT_ALPHA_ONLY) || defined(OIT_ACCUMULATE)
            vec4 calculateFinalColor(vec4 color) {
                #ifdef OIT_ACCUMULATE
                color = sampleColorForAccumulation(color);
                vec4 fogColor = vec4(FogColor.rgb * color.a, FogColor.a);
                #else
                vec4 fogColor = FogColor;
                #endif
                return apply_fog(color, """ + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, fogColor);
            }

            void main() {
                vec4 color = vertexColor * ColorModulator;
                #ifdef OIT_ALPHA_ONLY
                executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
                #else
                fragColor = calculateFinalColor(color);
                #endif
            }
            #else
            void main() {
                f16vec4 color = f16vec4(vertexColor) * f16vec4(ColorModulator);
                float fogVal = total_fog_value(""" + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd);
                float16_t fogFactor = float16_t(fogVal * FogColor.a);
                fragColor = vec4(vec3(mix(color.rgb, f16vec3(FogColor.rgb), fogFactor)), float(color.a));
            }
            #endif
            """
            : """
            vec4 calculateFinalColor(vec4 color) {
                #ifdef OIT_ACCUMULATE
                color = sampleColorForAccumulation(color);
                vec4 fogColor = vec4(FogColor.rgb * color.a, FogColor.a);
                #else
                vec4 fogColor = FogColor;
                #endif
                return apply_fog(color, """ + sph + ", " + cyl + """
            , FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, fogColor);
            }

            void main() {
                vec4 color = vertexColor * ColorModulator;
                #ifdef OIT_ALPHA_ONLY
                executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
                #else
                fragColor = calculateFinalColor(color);
                #endif
            }
            """;

        return glslHeader(fp16)
            + """

            #include <minecraft:fog.glsl>
            #include <minecraft:dynamictransforms.glsl>
            #include <minecraft:oit.glsl>

            """
            + fogIn
            + """
            layout(location = 2) in vec4 vertexColor;

            #ifndef OIT_ALPHA_ONLY
            layout(location = 0) out vec4 fragColor;
            #endif

            """
            + body;
    }

    // -------------------------------------------------------------------------
    // Fragment-only non-OIT FP16 world shaders (clouds, glint, beacon_beam, world_border)
    // -------------------------------------------------------------------------

    private static String buildBeaconBeamFshFp16() {
        return """
            #version 450
            #extension GL_ARB_separate_shader_objects : require
            #extension GL_EXT_shader_explicit_arithmetic_types_float16 : enable

            #include <minecraft:fog.glsl>
            #include <minecraft:dynamictransforms.glsl>
            #include <minecraft:oit.glsl>

            uniform sampler2D Sampler0;

            layout(location = 0) in vec4 vertexColor;
            layout(location = 1) in vec2 texCoord0;

            #ifndef OIT_ALPHA_ONLY
            layout(location = 0) out vec4 fragColor;
            #endif

            #if defined(OIT) || defined(OIT_ALPHA_ONLY) || defined(OIT_ACCUMULATE)
            vec4 calculateFinalColor(vec4 color) {
                #ifdef OIT_ACCUMULATE
                color = sampleColorForAccumulation(color);
                vec4 fogColor = vec4(FogColor.rgb * color.a, FogColor.a);
                #else
                vec4 fogColor = FogColor;
                #endif
                float fragmentDistance = 1.0 / gl_FragCoord.w;
                return apply_fog(color, fragmentDistance, fragmentDistance, FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, fogColor);
            }

            void main() {
                vec4 color = texture(Sampler0, texCoord0);
                color *= vertexColor * ColorModulator;
                #ifdef OIT_ALPHA_ONLY
                executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
                #else
                fragColor = calculateFinalColor(color);
                #endif
            }
            #else
            void main() {
                f16vec4 color = f16vec4(texture(Sampler0, texCoord0)) * f16vec4(vertexColor) * f16vec4(ColorModulator);
                float fragmentDistance = 1.0 / gl_FragCoord.w;
                float fogVal = total_fog_value(fragmentDistance, fragmentDistance, FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd);
                float16_t fogFactor = float16_t(fogVal * FogColor.a);
                fragColor = vec4(vec3(mix(color.rgb, f16vec3(FogColor.rgb), fogFactor)), float(color.a));
            }
            #endif
            """;
    }

    private static String buildWorldBorderFshFp16() {
        return """
            #version 450
            #extension GL_ARB_separate_shader_objects : require
            #extension GL_EXT_shader_explicit_arithmetic_types_float16 : enable

            #include <minecraft:dynamictransforms.glsl>
            #include <minecraft:oit.glsl>

            uniform sampler2D Sampler0;

            layout(location = 0) in vec2 texCoord0;

            #ifndef OIT_ALPHA_ONLY
            layout(location = 0) out vec4 fragColor;
            #endif

            #if defined(OIT) || defined(OIT_ALPHA_ONLY) || defined(OIT_ACCUMULATE)
            vec4 calculateFinalColor(vec4 color) {
                color *= ColorModulator;
                #ifdef OIT_ACCUMULATE
                color = sampleColorForAccumulation(color);
                #endif
                return color;
            }

            void main() {
                vec4 color = texture(Sampler0, texCoord0);
                if (color.a == 0.0) {
                    discard;
                }

                #ifdef OIT_ALPHA_ONLY
                executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
                #else
                fragColor = calculateFinalColor(color);
                #endif
            }
            #else
            void main() {
                f16vec4 color = f16vec4(texture(Sampler0, texCoord0));
                if (color.a == float16_t(0.0)) {
                    discard;
                }
                fragColor = vec4(color * f16vec4(ColorModulator));
            }
            #endif
            """;
    }

    private static String buildCloudsFshFp16() {
        return """
            #version 450
            #extension GL_ARB_separate_shader_objects : require
            #extension GL_EXT_shader_explicit_arithmetic_types_float16 : enable

            #include <minecraft:fog.glsl>
            #include <minecraft:oit.glsl>

            layout(location = 0) in float vertexDistance;
            layout(location = 1) in vec4 vertexColor;

            #ifndef OIT_ALPHA_ONLY
            layout(location = 0) out vec4 fragColor;
            #endif

            #if defined(OIT) || defined(OIT_ALPHA_ONLY) || defined(OIT_ACCUMULATE)
            vec4 calculateFinalColor(vec4 color) {
                #ifdef OIT_ACCUMULATE
                color = sampleColorForAccumulation(color);
                #endif
                return color;
            }

            void main() {
                vec4 color = vertexColor;
                #ifndef OIT_DEPTH_BOUNDS
                color.a *= 1.0 - linear_fog_value(vertexDistance, 0.0, FogCloudsEnd);
                #endif

                #ifdef OIT_ALPHA_ONLY
                executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
                #else
                fragColor = calculateFinalColor(color);
                #endif
            }
            #else
            void main() {
                f16vec4 color = f16vec4(vertexColor);
                #ifndef OIT_DEPTH_BOUNDS
                float16_t fade = float16_t(1.0 - linear_fog_value(vertexDistance, 0.0, FogCloudsEnd));
                color.a *= fade;
                #endif
                fragColor = vec4(color);
            }
            #endif
            """;
    }

    private static String buildGlintFshFp16() {
        return """
            #version 450
            #extension GL_ARB_separate_shader_objects : require
            #extension GL_EXT_shader_explicit_arithmetic_types_float16 : enable

            #include <minecraft:fog.glsl>
            #include <minecraft:globals.glsl>
            #include <minecraft:dynamictransforms.glsl>

            uniform sampler2D Sampler0;

            layout(location = 0) in float sphericalVertexDistance;
            layout(location = 1) in float cylindricalVertexDistance;
            layout(location = 2) in vec2 texCoord0;

            layout(location = 0) out vec4 fragColor;

            void main() {
                f16vec4 color = f16vec4(texture(Sampler0, texCoord0)) * f16vec4(ColorModulator);
                if (color.a < float16_t(0.1)) {
                    discard;
                }
                float fogVal = total_fog_value(sphericalVertexDistance, cylindricalVertexDistance, FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd);
                float16_t fade = float16_t((1.0 - fogVal) * GlintAlpha);
                fragColor = vec4(vec3(color.rgb * fade), float(color.a));
            }
            """;
    }
}
