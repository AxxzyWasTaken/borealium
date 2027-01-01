package org.aurora.borealium.shader2;

import java.util.Set;

/**
 * Pure, stateless GLSL optimizer for shared Minecraft 26.3 and Sodium {@code #include} files
 * targeting Apple Silicon AGX3B (Honeykrisp).
 *
 * <p>Stays 100% GLSL 330 compatible (strictly FP32) so every {@code #version 330}, {@code #version 450},
 * and {@code #version 460} host shader (including OIT passes) compiles cleanly with zero errors.
 * Every rewrite is strictly gated on exact unmodified SHA-256 fingerprints.
 *
 * <p>Optimizations:
 * <ul>
 *   <li>{@code minecraft:fog.glsl} and {@code sodium:fog.glsl}: replaces branching + per-fragment
 *       division {@code linear_fog_value()} with a branchless, zero-NaN, preamble-hoistable
 *       reciprocal form ({@code span > 1e-30 ? clamp((d - start) * (1.0 / span), 0.0, 1.0) : ...}),
 *       eliminating 4 branches and 2 FP32 divisions per fragment across all world shaders while
 *       preserving exact degenerate ({@code fogStart >= fogEnd}) semantics.</li>
 *   <li>{@code minecraft:texture_sampling.glsl}: optimizes {@code sampleNearest()} with a
 *       preamble-hoistable {@code 1.0 / pixelSize} and single-SFU {@code inversesqrt(max(du*du + dv*dv, 1e-30))}
 *       (eliminating {@code sqrt} + {@code fdiv}), and upgrades {@code sampleRGSS()} from 9
 *       unconditional taps (8 manual-trilinear {@code textureLod} + {@code sampleNearest}) to a
 *       two-sided squared-derivative early-out with 4 hardware-trilinear {@code textureLod} taps
 *       and exact algebraic {@code 0.25 * log2(max(texelScreenSize2.x * texelScreenSize2.y, minPixelSize2 * minPixelSize2)) - log2(minPixelSize)}
 *       (eliminating 3 {@code sqrt}s, {@code min/max}, and {@code fdiv} while keeping {@code dFdx/dFdy}
 *       strictly in uniform control flow).</li>
 * </ul>
 */
public final class SharedIncludeOptimizer {
    public static final String INCLUDE_MC_FOG = "minecraft:fog.glsl";
    public static final String INCLUDE_MC_TEXTURE_SAMPLING = "minecraft:texture_sampling.glsl";
    public static final String INCLUDE_SODIUM_FOG = "sodium:fog.glsl";
    public static final String INCLUDE_SODIUM_FOG_ALT = "sodium:include/fog.glsl";

    /** Exact SHA-256 fingerprints of unmodified stock Sodium {@code fog.glsl} (0.9.2 / 0.9.4). */
    private static final Set<String> STOCK_SODIUM_FOG_SHA256 = Set.of(
        "227b3af21c134de0285c2b77a1e444a1c78c3f69de021c8dd0d7170e2c2bc0a6"
    );

    private SharedIncludeOptimizer() {}

    public static boolean isSupportedInclude(String includeId) {
        if (includeId == null) {
            return false;
        }
        String trimmed = includeId.trim();
        return INCLUDE_MC_FOG.equals(trimmed)
            || INCLUDE_MC_TEXTURE_SAMPLING.equals(trimmed)
            || INCLUDE_SODIUM_FOG.equals(trimmed)
            || INCLUDE_SODIUM_FOG_ALT.equals(trimmed);
    }

    public static boolean isStockSodiumFogInclude(String rawSource) {
        if (rawSource == null || rawSource.isEmpty()) {
            return false;
        }
        String sha = VanillaShaderFingerprints.sha256Hex(VanillaShaderFingerprints.normalizeLineEndings(rawSource));
        return STOCK_SODIUM_FOG_SHA256.contains(sha);
    }

    /**
     * Transforms a verified unmodified shared include file, or returns {@code rawSource} untouched
     * when the fingerprint does not match or the include is unrecognized.
     */
    public static String transformInclude(String includeId, String rawSource) {
        if (includeId == null || rawSource == null) {
            return rawSource;
        }
        String trimmed = includeId.trim();
        if (INCLUDE_SODIUM_FOG.equals(trimmed) || INCLUDE_SODIUM_FOG_ALT.equals(trimmed)) {
            return isStockSodiumFogInclude(rawSource) ? buildOptimizedSodiumFogInclude() : rawSource;
        }
        if (!VanillaShaderFingerprints.isVanillaInclude(trimmed, rawSource)) {
            return rawSource;
        }
        if (INCLUDE_MC_FOG.equals(trimmed)) {
            return buildOptimizedMinecraftFogInclude();
        }
        if (INCLUDE_MC_TEXTURE_SAMPLING.equals(trimmed)) {
            return buildOptimizedTextureSamplingInclude();
        }
        return rawSource;
    }

    private static String buildOptimizedMinecraftFogInclude() {
        return """
            #ifndef MINECRAFT_FOG_GLSL
            #define MINECRAFT_FOG_GLSL

            layout(std140) uniform Fog {
                vec4 FogColor;
                float FogEnvironmentalStart;
                float FogEnvironmentalEnd;
                float FogRenderDistanceStart;
                float FogRenderDistanceEnd;
                float FogSkyEnd;
                float FogCloudsEnd;
            };

            float linear_fog_value(float vertexDistance, float fogStart, float fogEnd) {
                float span = fogEnd - fogStart;
                bool validSpan = span > 1e-30;
                float invSpan = validSpan ? (1.0 / span) : 0.0;
                float t = clamp((vertexDistance - fogStart) * invSpan, 0.0, 1.0);
                return validSpan ? t : ((vertexDistance <= fogStart) ? 0.0 : 1.0);
            }

            float total_fog_value(float sphericalVertexDistance, float cylindricalVertexDistance, float environmentalStart, float environmantalEnd, float renderDistanceStart, float renderDistanceEnd) {
                return max(
                    linear_fog_value(sphericalVertexDistance, environmentalStart, environmantalEnd),
                    linear_fog_value(cylindricalVertexDistance, renderDistanceStart, renderDistanceEnd)
                );
            }

            vec4 apply_fog(vec4 inColor, float sphericalVertexDistance, float cylindricalVertexDistance, float environmentalStart, float environmantalEnd, float renderDistanceStart, float renderDistanceEnd, vec4 fogColor) {
                float fogValue = total_fog_value(sphericalVertexDistance, cylindricalVertexDistance, environmentalStart, environmantalEnd, renderDistanceStart, renderDistanceEnd);
                return vec4(mix(inColor.rgb, fogColor.rgb, fogValue * fogColor.a), inColor.a);
            }

            float fog_spherical_distance(vec3 pos) {
                return length(pos);
            }

            float fog_cylindrical_distance(vec3 pos) {
                float distXZ = length(pos.xz);
                float distY = abs(pos.y);
                return max(distXZ, distY);
            }

            #endif
            """;
    }

    private static String buildOptimizedSodiumFogInclude() {
        return """
            float linear_fog_value(float vertexDistance, float fogStart, float fogEnd) {
                float span = fogEnd - fogStart;
                bool validSpan = span > 1e-30;
                float invSpan = validSpan ? (1.0 / span) : 0.0;
                float t = clamp((vertexDistance - fogStart) * invSpan, 0.0, 1.0);
                return validSpan ? t : ((vertexDistance <= fogStart) ? 0.0 : 1.0);
            }

            float total_fog_value(float sphericalVertexDistance, float cylindricalVertexDistance, float environmentalStart, float environmantalEnd, float renderDistanceStart, float renderDistanceEnd) {
                return max(
                    linear_fog_value(sphericalVertexDistance, environmentalStart, environmantalEnd),
                    linear_fog_value(cylindricalVertexDistance, renderDistanceStart, renderDistanceEnd)
                );
            }

            vec4 _linearFog(vec4 fragColor, vec2 fragDistance, vec4 fogColor, vec2 environmentFog, vec2 renderFog, float fadeFactor) {
                float fogValue = max(1.0 - fadeFactor, total_fog_value(fragDistance.y, fragDistance.x, environmentFog.x, environmentFog.y, renderFog.x, renderFog.y));
                return vec4(mix(fragColor.rgb, fogColor.rgb, fogValue * fogColor.a), fragColor.a);
            }

            vec2 getFragDistance(vec3 position) {
            #ifdef USE_SPHERICAL_FOG
                return vec2(length(position), length(position));
            #else
                return vec2(max(length(position.xz), abs(position.y)), length(position));
            #endif
            }
            """;
    }

    private static String buildOptimizedTextureSamplingInclude() {
        return """
            #ifndef MINECRAFT_TEXTURE_SAMPLING_GLSL
            #define MINECRAFT_TEXTURE_SAMPLING_GLSL

            vec4 sampleNearest(sampler2D source, vec2 uv, vec2 pixelSize, vec2 du, vec2 dv, vec2 texelScreenSize) {
                vec2 invPixelSize = 1.0 / pixelSize;
                vec2 uvTexelCoords = uv * invPixelSize;
                vec2 texelCenter = round(uvTexelCoords) - 0.5;
                vec2 texelOffset = uvTexelCoords - texelCenter;

                texelOffset = (texelOffset - 0.5) * pixelSize / texelScreenSize + 0.5;
                texelOffset = clamp(texelOffset, 0.0, 1.0);

                uv = (texelCenter + texelOffset) * pixelSize;
                return textureGrad(source, uv, du, dv);
            }

            vec4 sampleNearest(sampler2D source, vec2 uv, vec2 pixelSize) {
                vec2 du = dFdx(uv);
                vec2 dv = dFdy(uv);
                vec2 invPixelSize = 1.0 / pixelSize;
                vec2 uvTexelCoords = uv * invPixelSize;
                vec2 texelCenter = round(uvTexelCoords) - 0.5;
                vec2 texelOffset = uvTexelCoords - texelCenter;

                vec2 invScreenSize = inversesqrt(max(du * du + dv * dv, vec2(1e-30)));
                texelOffset = clamp((texelOffset - 0.5) * (pixelSize * invScreenSize) + 0.5, 0.0, 1.0);

                return textureGrad(source, (texelCenter + texelOffset) * pixelSize, du, dv);
            }

            // Two-sided squared-derivative early-out RGSS with hardware trilinear textureLod
            // and 3-sqrt-eliminated mip derivation (dFdx/dFdy kept strictly in uniform control flow).
            vec4 sampleRGSS(sampler2D source, vec2 uv, vec2 pixelSize) {
                vec2 du = dFdx(uv);
                vec2 dv = dFdy(uv);

                vec2 texelScreenSize2 = du * du + dv * dv;
                float maxTexelSize2 = max(texelScreenSize2.x, texelScreenSize2.y);
                float minPixelSize = min(pixelSize.x, pixelSize.y);
                float minPixelSize2 = minPixelSize * minPixelSize;

                if (maxTexelSize2 <= minPixelSize2) {
                    vec2 invPixelSize = 1.0 / pixelSize;
                    vec2 uvTexelCoords = uv * invPixelSize;
                    vec2 texelCenter = round(uvTexelCoords) - 0.5;
                    vec2 texelOffset = uvTexelCoords - texelCenter;
                    vec2 invScreenSize = inversesqrt(max(texelScreenSize2, vec2(1e-30)));
                    texelOffset = clamp((texelOffset - 0.5) * (pixelSize * invScreenSize) + 0.5, 0.0, 1.0);
                    return textureGrad(source, (texelCenter + texelOffset) * pixelSize, du, dv);
                }

                float mipArea2 = max(texelScreenSize2.x * texelScreenSize2.y, minPixelSize2 * minPixelSize2);
                float mipLevelExact = max(0.0, 0.25 * log2(mipArea2) - log2(minPixelSize));

                vec4 rgssColor = (
                    textureLod(source, uv + vec2(0.125, 0.375) * pixelSize, mipLevelExact) +
                    textureLod(source, uv + vec2(-0.125, -0.375) * pixelSize, mipLevelExact) +
                    textureLod(source, uv + vec2(0.375, -0.125) * pixelSize, mipLevelExact) +
                    textureLod(source, uv + vec2(-0.375, 0.125) * pixelSize, mipLevelExact)
                ) * 0.25;

                if (maxTexelSize2 >= 4.0 * minPixelSize2) {
                    return rgssColor;
                }

                float blendFactor = smoothstep(minPixelSize, minPixelSize * 2.0, sqrt(maxTexelSize2));
                vec2 invPixelSize = 1.0 / pixelSize;
                vec2 uvTexelCoords = uv * invPixelSize;
                vec2 texelCenter = round(uvTexelCoords) - 0.5;
                vec2 texelOffset = uvTexelCoords - texelCenter;
                vec2 invScreenSize = inversesqrt(max(texelScreenSize2, vec2(1e-30)));
                texelOffset = clamp((texelOffset - 0.5) * (pixelSize * invScreenSize) + 0.5, 0.0, 1.0);
                vec4 nearestColor = textureGrad(source, (texelCenter + texelOffset) * pixelSize, du, dv);

                return mix(nearestColor, rgssColor, blendFactor);
            }

            #endif
            """;
    }
}
