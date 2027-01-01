package org.aurora.borealium.shader2;

import com.mojang.renderpearl.api.pipeline.ShaderType;
import net.minecraft.client.renderer.ShaderDefines;
import org.aurora.borealium.shader.BorealiumShaderOptimizer;
import org.aurora.borealium.shader.BorealiumShaderTransformer;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Apple Silicon AGX3B ({@code G16C B1}) native {@code AGX3_TEX_W16} + RGSS FP16 fragment
 * optimizer for Sodium's {@code sodium:blocks/block_layer_opaque.fsh} (both Track 2 V3 and stock
 * Sodium 0.9.2/0.9.4).
 *
 * <p>Engineered specifically for Borealis Mesa AGX3B ISA characteristics:
 * <ul>
 *   <li>Wraps every non-OIT block atlas texture sample ({@code texture}, {@code textureGrad},
 *       {@code textureLod}) in an immediate {@code f16vec4(...)} so Borealis Mesa's
 *       {@code agx_nir_opt_16bit_tex_returns} narrows every hardware {@code smp} directly to
 *       {@code AGX3_TEX_W16} (halving texture return register footprint from 8 halves to 4 halves
 *       with zero {@code f2f16} conversion instructions).</li>
 *   <li>In RGSS mode, executes all 4 {@code textureLod} taps, {@code sampleNearest}, 4-tap
 *       accumulation, {@code * 0.25}, and {@code mix(nearest, rgss, blend)} natively in
 *       {@code f16vec4} (2x ALU throughput, half live GPR footprint across the 4-tap window),
 *       plus uses the exact algebraic {@code 0.25 * log2(max(texelScreenSize2.x * texelScreenSize2.y, minPixelSize2 * minPixelSize2)) - log2(minPixelSize)}
 *       identity to eliminate 3 {@code sqrt}s and 1 {@code fdiv}.</li>
 *   <li>On SOLID and CUTOUT passes, feeds {@code f16vec4 color} directly into FP32
 *       {@code vec3(color.rgb) * v_Color} so AGX3B's {@code agx_optimizer} folds the widening
 *       directly into mixed-width {@code agx3_alu_fmul_mixed} ({@code f32 = f16 * f32}) with zero
 *       {@code f2f16} conversions on {@code v_Color} and zero {@code f2f32} moves before
 *       {@code fltnorm} — avoiding the conversion overhead of naive full-FP16 terrain fog while
 *       delivering 100% of the {@code AGX3_TEX_W16} register savings.</li>
 *   <li>Leaves ALL OIT paths ({@code OIT}, {@code OIT_ACCUMULATE}, {@code OIT_ALPHA_ONLY}),
 *       vertex shaders, UVs, derivatives, cutout alpha comparison, and fog distances strictly FP32.</li>
 *   <li>Never emits {@code layout(early_fragment_tests) in;} on Honeykrisp.</li>
 * </ul>
 */
public final class TerrainFp16Optimizer {
    public static final String SHADER_SODIUM_TERRAIN = "sodium:blocks/block_layer_opaque";

    private static final String FP16_EXT_LINE =
        "#extension GL_EXT_shader_explicit_arithmetic_types_float16 : enable\n";

    private static final Pattern VERSION_LINE = Pattern.compile(
        "(?m)^(\\s*#\\s*version\\s+)(\\d+)([^\\n]*\\n)"
    );

    private static final Pattern MAIN_HEADER = Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*\\)\\s*\\{");
    private static final Pattern OUT_FRAGCOLOR_DECL = Pattern.compile(
        "(?m)^\\s*layout\\s*\\(\\s*location\\s*=\\s*0\\s*\\)\\s*out\\s+vec4\\s+fragColor\\s*;[^\\n]*\\n?"
    );

    private static final int MAX_TRUSTED_HASHES = 128;
    private static final Set<String> TRUSTED_TERRAIN_FP16_FS_HASHES = ConcurrentHashMap.newKeySet();

    private static final String FP16_SAMPLING_HELPERS =
        """

        #if !defined(OIT) && !defined(OIT_ALPHA_ONLY) && !defined(OIT_ACCUMULATE)
        #if defined(BOREALIUM_EXACT_NEAREST) || defined(BOREALIUM_USE_RGSS) || !defined(BOREALIUM_V3)
        f16vec4 borealiumSampleNearest16Inv(
            sampler2D source,
            vec2 uv,
            vec2 pixelSize,
            vec2 invPixelSize,
            vec2 du,
            vec2 dv,
            vec2 invScreenSize
        ) {
            vec2 uvTexelCoords = uv * invPixelSize;
            vec2 nearestEdge = round(uvTexelCoords);
            vec2 delta = (uvTexelCoords - nearestEdge) * (pixelSize * invScreenSize);
            return f16vec4(textureGrad(source, (nearestEdge + clamp(delta, vec2(-0.5), vec2(0.5))) * pixelSize, du, dv));
        }

        f16vec4 borealiumSampleNearest16Inv(sampler2D source, vec2 uv, vec2 pixelSize, vec2 invPixelSize) {
            vec2 du = dFdx(uv);
            vec2 dv = dFdy(uv);
            vec2 invScreenSize = inversesqrt(max(du * du + dv * dv, vec2(1e-30)));
            return borealiumSampleNearest16Inv(source, uv, pixelSize, invPixelSize, du, dv, invScreenSize);
        }

        f16vec4 borealiumSampleNearest16(sampler2D source, vec2 uv, vec2 pixelSize, vec2 du, vec2 dv, vec2 invScreenSize) {
            return borealiumSampleNearest16Inv(source, uv, pixelSize, 1.0 / pixelSize, du, dv, invScreenSize);
        }

        f16vec4 borealiumSampleNearest16(sampler2D source, vec2 uv, vec2 pixelSize) {
            return borealiumSampleNearest16Inv(source, uv, pixelSize, 1.0 / pixelSize);
        }
        #endif

        #if defined(BOREALIUM_USE_RGSS) || !defined(BOREALIUM_V3)
        f16vec4 borealiumSampleRGSS16Inv(sampler2D source, vec2 uv, vec2 pixelSize, vec2 invPixelSize) {
            vec2 du = dFdx(uv);
            vec2 dv = dFdy(uv);

            vec2 texelScreenSize2 = du * du + dv * dv;
            float maxTexelSize2 = max(texelScreenSize2.x, texelScreenSize2.y);
            float minPixelSize = min(pixelSize.x, pixelSize.y);
            float minPixelSize2 = minPixelSize * minPixelSize;

            if (maxTexelSize2 <= minPixelSize2) {
                return borealiumSampleNearest16Inv(source, uv, pixelSize, invPixelSize, du, dv, inversesqrt(max(texelScreenSize2, vec2(1e-30))));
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
            f16vec4 nearestColor = borealiumSampleNearest16Inv(source, uv, pixelSize, invPixelSize, du, dv, inversesqrt(max(texelScreenSize2, vec2(1e-30))));
            return mix(nearestColor, rgssColor, blendFactor);
        }

        f16vec4 borealiumSampleRGSS16(sampler2D source, vec2 uv, vec2 pixelSize) {
            return borealiumSampleRGSS16Inv(source, uv, pixelSize, 1.0 / pixelSize);
        }
        #endif
        #endif

        """;

    private static final String V3_FP16_MAIN =
        """
        #if !defined(OIT) && !defined(OIT_ALPHA_ONLY) && !defined(OIT_ACCUMULATE)
        #ifdef BOREALIUM_FP16_COLOR_IO
        // Full FP16 color/fog lighting path paired with mediump (RelaxedPrecision) v_Color,
        // v_FogFactor, and fragColor so Honeykrisp narrows FS color/fog varying loads directly
        // to 16-bit and emits a native 16-bit RT0 export with zero f2f32/f2f16 conversions.
        f16vec3 borealiumLightAndFog16(f16vec3 texel, f16vec3 light) {
        #if (defined(BOREALIUM_FOG_DISABLED) && !defined(BOREALIUM_FADE_FOG)) || (!defined(BOREALIUM_FOG_DISABLED) && !defined(USE_FOG) && !defined(BOREALIUM_ALWAYS_FOG))
            return texel * light;
        #else
            #if defined(BOREALIUM_FOG_DISABLED)
            float16_t distFog = float16_t(0.0);
            #elif defined(BOREALIUM_FOG_PER_VERTEX)
            float16_t distFog = float16_t(v_FogFactor);
            #else
            float16_t distFog = float16_t(borealiumBranchlessFogFactor(v_FragDistance, u_EnvironmentFog, u_RenderFog));
            #endif
            #if defined(BOREALIUM_FADE_FOG) && defined(BOREALIUM_GREEDY_UNIFIED)
            float16_t fadeFactor = float16_t(float((v_PackedMeta >> 5u) & 0xFFFFu) * (1.0 / 65535.0));
            distFog = max(float16_t(1.0) - fadeFactor, distFog);
            #elif defined(BOREALIUM_FADE_FOG)
            distFog = max(float16_t(1.0) - float16_t(v_fadeFactor), distFog);
            #endif
            float16_t fogBlend = distFog * float16_t(u_FogColor.a);
            return texel * (light * (float16_t(1.0) - fogBlend)) + f16vec3(u_FogColor.rgb) * fogBlend;
        #endif
        }
        #else
        // Same result as calculateFinalColor(), rearranged from mix(texel * light, fog, t) so that the
        // half-precision texel is only ever a plain multiplicand. mix() fuses into fma(-texel, light, fog),
        // and AGX3B has no negated 16-bit source there, so it would widen every channel first.
        vec3 borealiumLightAndFog16(f16vec3 texel, vec3 light) {
        #if (defined(BOREALIUM_FOG_DISABLED) && !defined(BOREALIUM_FADE_FOG)) || (!defined(BOREALIUM_FOG_DISABLED) && !defined(USE_FOG) && !defined(BOREALIUM_ALWAYS_FOG))
            return vec3(texel) * light;
        #else
            #if defined(BOREALIUM_FOG_DISABLED)
            float distFog = 0.0;
            #elif defined(BOREALIUM_FOG_PER_VERTEX)
            float distFog = v_FogFactor;
            #else
            float distFog = borealiumBranchlessFogFactor(v_FragDistance, u_EnvironmentFog, u_RenderFog);
            #endif
            #if defined(BOREALIUM_FADE_FOG) && defined(BOREALIUM_GREEDY_UNIFIED)
            float fadeFactor = float((v_PackedMeta >> 5u) & 0xFFFFu) * (1.0 / 65535.0);
            distFog = max(1.0 - fadeFactor, distFog);
            #elif defined(BOREALIUM_FADE_FOG)
            distFog = max(1.0 - v_fadeFactor, distFog);
            #endif
            float fogBlend = distFog * u_FogColor.a;
            return vec3(texel) * (light * (1.0 - fogBlend)) + u_FogColor.rgb * fogBlend;
        #endif
        }
        #endif
        #endif

        void main() {
        #if !defined(OIT) && !defined(OIT_ALPHA_ONLY) && !defined(OIT_ACCUMULATE)
        #if defined(BOREALIUM_EXACT_NEAREST) || defined(BOREALIUM_USE_RGSS)
            vec2 invTexelSize = 1.0 / u_TexelSize;
        #endif
        #if defined(BOREALIUM_GREEDY_UNIFIED) || defined(BOREALIUM_FADE_BAYER)
            uint meta = v_PackedMeta;
        #endif
        #if defined(BOREALIUM_FADE_BAYER)
            BOREALIUM_BAYER_DISCARD(meta)
        #endif

            f16vec4 color;
        #ifdef BOREALIUM_GREEDY_UNIFIED
            #ifdef BOREALIUM_GREEDY_TEXEL_UNPACK
                #ifdef BOREALIUM_EXACT_NEAREST
            vec2 uv = v_UVorLocal;
            vec2 du = dFdx(uv);
            vec2 dv = dFdy(uv);
                #endif
                #ifdef BOREALIUM_FADE_NONE
            bool _b_isGreedy = (meta != 0u);
                #else
            bool _b_isGreedy = ((meta & 1u) != 0u);
                #endif
                #if defined(BOREALIUM_EXACT_NEAREST) && defined(GL_EXT_control_flow_attributes)
            [[dont_flatten]]
                #endif
            if (_b_isGreedy) {
                #ifdef BOREALIUM_GREEDY_VS_PREFLIP
                    #ifdef BOREALIUM_FADE_NONE
                float tilePx = uintBitsToFloat(meta);
                    #else
                float tilePx = float(64u >> ((meta >> 1u) & 3u));
                    #endif
                vec2 loc = fract(v_UVorLocal);
                vec2 originPx = vec2(uvec2(v_PackedOrigin & 0xFFFFu, v_PackedOrigin >> 16u));
                vec2 localPx = clamp(loc * tilePx, vec2(0.5), vec2(tilePx - 0.5));
                vec2 tileUV = (originPx + localPx) * u_TexelSize;
                vec2 gradScale = tilePx * u_TexelSize;
                #else
                    #ifdef BOREALIUM_FADE_NONE
                vec2 signedPx = BOREALIUM_TILE_TEXELS(meta);
                float tilePx = abs(signedPx.x);
                    #else
                float tilePx = float(64u >> ((meta >> 1u) & 3u));
                vec2 signedPx = mix(vec2(tilePx), vec2(-tilePx), bvec2((meta & 8u) != 0u, (meta & 16u) != 0u));
                    #endif
                vec2 loc = fract(v_UVorLocal);
                vec2 originPx = vec2(uvec2(v_PackedOrigin & 0xFFFFu, v_PackedOrigin >> 16u));
                vec2 localPx = clamp(BOREALIUM_FMA(loc, signedPx, max(-signedPx, vec2(0.0))), vec2(0.5), vec2(tilePx - 0.5));
                vec2 tileUV = (originPx + localPx) * u_TexelSize;
                vec2 gradScale = signedPx * u_TexelSize;
                #endif
                #ifdef BOREALIUM_EXACT_NEAREST
                uv = tileUV;
                du *= gradScale;
                dv *= gradScale;
                #else
                color = f16vec4(textureGrad(u_BlockTex, tileUV, dFdx(v_UVorLocal) * gradScale, dFdy(v_UVorLocal) * gradScale));
                #endif
            }
                #ifdef BOREALIUM_EXACT_NEAREST
            color = borealiumSampleNearest16Inv(u_BlockTex, uv, u_TexelSize, invTexelSize, du, dv, inversesqrt(max(du * du + dv * dv, vec2(1e-30))));
                #else
            else {
                    #if defined(BOREALIUM_USE_RGSS)
                color = borealiumSampleRGSS16Inv(u_BlockTex, v_UVorLocal, u_TexelSize, invTexelSize);
                    #else
                color = f16vec4(texture(u_BlockTex, v_UVorLocal));
                    #endif
            }
                #endif
            #else
            if ((meta & 1u) != 0u) {
                vec2 tileSize = float(64u >> ((meta >> 1u) & 3u)) * u_TexelSize;
                vec2 shrinkBias = mix(vec2(-1.0), vec2(1.0), bvec2((v_PackedOrigin & 0x8000u) != 0u, (v_PackedOrigin & 0x80000000u) != 0u)) * u_TexCoordShrink;
                vec2 centerUV = BOREALIUM_FMA(vec2(v_PackedOrigin & 0x7FFFu, (v_PackedOrigin >> 16u) & 0x7FFFu), vec2(1.0 / 32768.0), shrinkBias);
                vec2 tileOrigin = BOREALIUM_FMA(tileSize, vec2(-0.5), centerUV);
                vec2 loc = fract(v_UVorLocal);
                #ifdef BOREALIUM_GREEDY_VS_PREFLIP
                vec2 halfTexel = 0.5 * u_TexelSize;
                vec2 uv = tileOrigin + clamp(loc * tileSize, halfTexel, tileSize - halfTexel);
                vec2 du = dFdx(v_UVorLocal) * tileSize;
                vec2 dv = dFdy(v_UVorLocal) * tileSize;
                #else
                bvec2 flips = bvec2((meta & 8u) != 0u, (meta & 16u) != 0u);
                loc = mix(loc, 1.0 - loc, flips);
                vec2 halfTexel = 0.5 * u_TexelSize;
                vec2 uv = tileOrigin + clamp(loc * tileSize, halfTexel, tileSize - halfTexel);
                vec2 sf = mix(vec2(1.0), vec2(-1.0), flips);
                vec2 du = dFdx(v_UVorLocal) * sf * tileSize;
                vec2 dv = dFdy(v_UVorLocal) * sf * tileSize;
                #endif
                #ifdef BOREALIUM_EXACT_NEAREST
                color = borealiumSampleNearest16Inv(u_BlockTex, uv, u_TexelSize, invTexelSize, du, dv, inversesqrt(max(du * du + dv * dv, vec2(1e-30))));
                #else
                color = f16vec4(textureGrad(u_BlockTex, uv, du, dv));
                #endif
            } else {
                #if defined(BOREALIUM_USE_RGSS)
                color = borealiumSampleRGSS16Inv(u_BlockTex, v_UVorLocal, u_TexelSize, invTexelSize);
                #elif defined(BOREALIUM_EXACT_NEAREST)
                color = borealiumSampleNearest16Inv(u_BlockTex, v_UVorLocal, u_TexelSize, invTexelSize);
                #else
                color = f16vec4(texture(u_BlockTex, v_UVorLocal));
                #endif
            }
            #endif
        #else
            #if defined(BOREALIUM_USE_RGSS)
            color = borealiumSampleRGSS16Inv(u_BlockTex, v_UVorLocal, u_TexelSize, invTexelSize);
            #elif defined(BOREALIUM_EXACT_NEAREST)
            color = borealiumSampleNearest16Inv(u_BlockTex, v_UVorLocal, u_TexelSize, invTexelSize);
            #else
            color = f16vec4(texture(u_BlockTex, v_UVorLocal));
            #endif
        #endif

        #ifdef ALPHA_CUTOUT
            #ifdef BOREALIUM_CUTOUT_RGB_COLOR
                #ifdef BOREALIUM_FP16_COLOR_IO
            if (color.a < float16_t(ALPHA_CUTOUT)) {
                discard;
            }
            fragColor = vec4(f16vec4(borealiumLightAndFog16(color.rgb, f16vec3(v_Color)), color.a));
                #else
            if (float(color.a) < ALPHA_CUTOUT) {
                discard;
            }
            fragColor = vec4(borealiumLightAndFog16(color.rgb, v_Color), float(color.a));
                #endif
            #else
                #ifdef BOREALIUM_FP16_COLOR_IO
            f16vec4 vcol = f16vec4(v_Color);
            float16_t outAlpha = color.a * vcol.a;
            if (outAlpha < float16_t(ALPHA_CUTOUT)) {
                discard;
            }
            fragColor = vec4(f16vec4(borealiumLightAndFog16(color.rgb, vcol.rgb), outAlpha));
                #else
            float outAlpha = float(color.a) * v_Color.a;
            if (outAlpha < ALPHA_CUTOUT) {
                discard;
            }
            fragColor = vec4(borealiumLightAndFog16(color.rgb, v_Color.rgb), outAlpha);
                #endif
            #endif
        #else
            #ifdef BOREALIUM_FP16_COLOR_IO
            fragColor = vec4(f16vec4(borealiumLightAndFog16(color.rgb, f16vec3(v_Color)), color.a));
            #else
            fragColor = vec4(borealiumLightAndFog16(color.rgb, v_Color), float(color.a));
            #endif
        #endif
        #else
        """;

    private static final String STOCK_FP16_MAIN =
        """
        void main() {
        #if !defined(OIT) && !defined(OIT_ALPHA_ONLY) && !defined(OIT_ACCUMULATE)
            vec2 invTexelSize = 1.0 / u_TexelSize;
            f16vec4 sampled = u_UseRGSS
                ? borealiumSampleRGSS16Inv(u_BlockTex, v_TexCoord, u_TexelSize, invTexelSize)
                : borealiumSampleNearest16Inv(u_BlockTex, v_TexCoord, u_TexelSize, invTexelSize);
            vec4 color = vec4(vec3(sampled.rgb) * v_Color.rgb, float(sampled.a) * v_Color.a);

        #ifdef ALPHA_CUTOUT
            if (color.a < ALPHA_CUTOUT) {
                discard;
            }
        #endif

            fragColor = calculateFinalColor(color);
        #else
        """;

    private TerrainFp16Optimizer() {}

    public static boolean isSodiumTerrainFragment(String rawName, ShaderType type) {
        if (type != ShaderType.FRAGMENT || rawName == null) {
            return false;
        }
        return SHADER_SODIUM_TERRAIN.equals(VanillaShaderFingerprints.normalizeShaderId(rawName));
    }

    /**
     * Returns {@code true} iff {@code source} was produced by {@link #transform} in this session,
     * allowing {@link TerrainSpirvOptimizer} to trust FP16-rewritten terrain shaders while still
     * rejecting untrusted custom resource-pack terrain overrides.
     */
    public static boolean isTrustedTerrainFp16Fragment(String source) {
        if (source == null || source.isEmpty() || TRUSTED_TERRAIN_FP16_FS_HASHES.isEmpty()) {
            return false;
        }
        String sha = VanillaShaderFingerprints.sha256Hex(VanillaShaderFingerprints.normalizeLineEndings(source));
        return TRUSTED_TERRAIN_FP16_FS_HASHES.contains(sha);
    }

    /**
     * Transforms a verified Track 2 V3 or stock Sodium terrain fragment shader to emit native
     * {@code AGX3_TEX_W16} texture returns and FP16 RGSS accumulation on non-OIT passes.
     *
     * <p>Returns {@code source} untouched when disabled, on OIT/explicit-depth defines, on
     * unrecognized companion/resource-pack terrain shaders, or if already transformed.</p>
     */
    public static String transform(String rawName, ShaderType type, String source, ShaderDefines defines) {
        if (!isSodiumTerrainFragment(rawName, type) || source == null || source.isEmpty()) {
            return source;
        }
        if (source.contains("GL_EXT_shader_explicit_arithmetic_types_float16")) {
            return source;
        }
        if (TerrainSpirvOptimizer.hasPrecisionSensitiveDefine(defines) || hasOitDefine(defines)) {
            return source;
        }
        if (TerrainSpirvOptimizer.containsPrecisionSensitiveGlsl(source)) {
            return source;
        }
        if (BorealiumShaderTransformer.isCompanionTerrainPatchDetected()) {
            return source;
        }

        boolean trustedV3 = BorealiumShaderTransformer.isTrustedV3StandardTerrainFragment(source);
        boolean stockSodium = !trustedV3 && TerrainSpirvOptimizer.isStockSodiumTerrainFsh(source);
        if (!trustedV3 && !stockSodium) {
            return source;
        }

        boolean applyStockRt0Mediump = stockSodium
            && BorealiumShaderOptimizer.isTerrainFp16ColorIoEnabled();
        String withExt = injectVersionAndFp16Extension(source, applyStockRt0Mediump);
        if (withExt == null) {
            return source;
        }
        if (applyStockRt0Mediump) {
            withExt = OUT_FRAGCOLOR_DECL.matcher(withExt).replaceFirst(
                Matcher.quoteReplacement(
                    "#if !defined(OIT) && !defined(OIT_ALPHA_ONLY) && !defined(OIT_ACCUMULATE)\n"
                        + "layout(location = 0) out mediump vec4 fragColor;\n"
                        + "#else\n"
                        + "layout(location = 0) out vec4 fragColor;\n"
                        + "#endif\n"
                )
            );
        }

        Matcher mainMatcher = MAIN_HEADER.matcher(withExt);
        if (!mainMatcher.find()) {
            return source;
        }
        int mainStart = mainMatcher.start();
        int openBrace = mainMatcher.end() - 1;
        int closeBrace = findMatchingBrace(withExt, openBrace);
        if (closeBrace < 0) {
            return source;
        }

        String beforeMain = withExt.substring(0, mainStart);
        String originalMainInner = withExt.substring(openBrace + 1, closeBrace);
        String afterMain = withExt.substring(closeBrace + 1);

        String fp16MainPrefix = trustedV3 ? V3_FP16_MAIN : STOCK_FP16_MAIN;
        String transformed = beforeMain
            + FP16_SAMPLING_HELPERS
            + fp16MainPrefix
            + originalMainInner
            + "\n#endif\n}"
            + afterMain;

        if (TRUSTED_TERRAIN_FP16_FS_HASHES.size() < MAX_TRUSTED_HASHES) {
            TRUSTED_TERRAIN_FP16_FS_HASHES.add(
                VanillaShaderFingerprints.sha256Hex(VanillaShaderFingerprints.normalizeLineEndings(transformed))
            );
        }
        return transformed;
    }

    private static boolean hasOitDefine(ShaderDefines defines) {
        if (defines == null || defines.isEmpty()) {
            return false;
        }
        for (String flag : defines.flags()) {
            if ("OIT".equals(flag) || "OIT_ALPHA_ONLY".equals(flag) || "OIT_ACCUMULATE".equals(flag)) {
                return true;
            }
        }
        for (String key : defines.values().keySet()) {
            if ("OIT".equals(key) || "OIT_ALPHA_ONLY".equals(key) || "OIT_ACCUMULATE".equals(key)) {
                return true;
            }
        }
        return false;
    }

    private static String injectVersionAndFp16Extension(String source, boolean emitDefaultHighp) {
        String normalized = VanillaShaderFingerprints.normalizeLineEndings(source);
        Matcher m = VERSION_LINE.matcher(normalized);
        if (!m.find()) {
            return null;
        }
        int ver = Integer.parseInt(m.group(2));
        String verLine = ver >= 450
            ? m.group(1) + m.group(2) + m.group(3)
            : m.group(1) + "450 core\n";
        String defaultPrec = emitDefaultHighp
            ? "#if !defined(OIT) && !defined(OIT_ALPHA_ONLY) && !defined(OIT_ACCUMULATE)\n"
                + "precision highp float;\n"
                + "precision highp int;\n"
                + "#endif\n"
            : "";
        return normalized.substring(0, m.start())
            + verLine
            + FP16_EXT_LINE
            + defaultPrec
            + normalized.substring(m.end());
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
                if (c == '\n') {
                    inLineComment = false;
                }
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
}
