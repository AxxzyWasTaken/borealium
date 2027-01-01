package org.aurora.borealium.shader2;

import com.mojang.renderpearl.api.pipeline.ShaderType;

/**
 * Pure, stateless GLSL optimizer for Minecraft 26.3 Order-Independent Transparency (OIT /
 * Improved Transparency) shaders targeting Apple Silicon AGX3B (Honeykrisp).
 *
 * <p>Safety invariants:
 * <ul>
 *   <li>All OIT depth, transmittance, absorbance, and Haar wavelet math remains strictly FP32.</li>
 *   <li>All rank-2 Haar unrolls are strictly guarded by
 *       {@code #if OIT_WAVELET_RANK == 2 && OIT_COEFF_COUNT == 8}, falling back verbatim to vanilla.</li>
 *   <li>{@code oit_composite.fsh} empty-pixel early-out uses the additive-safe AND condition
 *       {@code c0.x < 1e-6 && dot(accumulatedColor.rgb, vec3(1.0)) < 1e-5} (never {@code c0.x == 0} alone).</li>
 *   <li>Never injects {@code layout(early_fragment_tests) in;} on any OIT shader.</li>
 *   <li>Only transforms sources matching exact vanilla MC 26.3 SHA-256 fingerprints.</li>
 * </ul>
 */
public final class OitShaderOptimizer {
    public static final String SHADER_OIT_COMPOSITE = "minecraft:core/oit_composite";
    public static final String SHADER_OIT_DEPTH_BOUNDS_CULL = "minecraft:core/oit_depth_bounds_cull";
    public static final String INCLUDE_OIT_ADD_TRANSMITTANCE = "minecraft:oit_add_transmittance.glsl";
    public static final String INCLUDE_OIT_SAMPLE = "minecraft:oit_sample.glsl";

    private OitShaderOptimizer() {}

    public static boolean isOitCoreShader(String rawName, ShaderType type) {
        if (type != ShaderType.FRAGMENT || rawName == null) {
            return false;
        }
        String id = VanillaShaderFingerprints.normalizeShaderId(rawName);
        return SHADER_OIT_COMPOSITE.equals(id) || SHADER_OIT_DEPTH_BOUNDS_CULL.equals(id);
    }

    public static boolean isOitInclude(String includeId) {
        if (includeId == null) {
            return false;
        }
        String trimmed = includeId.trim();
        return INCLUDE_OIT_ADD_TRANSMITTANCE.equals(trimmed) || INCLUDE_OIT_SAMPLE.equals(trimmed);
    }

    /**
     * Optimizes vanilla {@code minecraft:core/oit_composite.fsh} or
     * {@code minecraft:core/oit_depth_bounds_cull.fsh}. Returns {@code source} unchanged if not
     * a recognized unmodified vanilla OIT shader.
     */
    public static String transformCoreShader(String rawName, ShaderType type, String source) {
        if (source == null || type != ShaderType.FRAGMENT) {
            return source;
        }
        String id = VanillaShaderFingerprints.normalizeShaderId(rawName);
        if (!VanillaShaderFingerprints.isVanillaShader(id, ShaderType.FRAGMENT, source)) {
            return source;
        }
        if (SHADER_OIT_COMPOSITE.equals(id)) {
            return buildOitCompositeFastPath();
        }
        if (SHADER_OIT_DEPTH_BOUNDS_CULL.equals(id)) {
            return buildOitDepthBoundsCullFastPath();
        }
        return source;
    }

    /**
     * Optimizes vanilla {@code minecraft:oit_add_transmittance.glsl} or
     * {@code minecraft:oit_sample.glsl}. Returns {@code source} unchanged if the include source
     * diverges from vanilla MC 26.3.
     */
    public static String transformInclude(String includeId, String source) {
        if (includeId == null || source == null) {
            return source;
        }
        String trimmed = includeId.trim();
        if (!VanillaShaderFingerprints.isVanillaInclude(trimmed, source)) {
            return source;
        }
        if (INCLUDE_OIT_ADD_TRANSMITTANCE.equals(trimmed)) {
            return buildOitAddTransmittanceFastPath();
        }
        if (INCLUDE_OIT_SAMPLE.equals(trimmed)) {
            return buildOitSampleFastPath();
        }
        return source;
    }

    /**
     * Closed-form rank-2 Haar reconstruction + additive-safe empty-pixel early-out for
     * {@code core/oit_composite.fsh}, issuing {@code Coeff1} and {@code DepthBoundsSampler}
     * back-to-back after the empty-pixel early-out to overlap memory latencies on AGX3B.
     * Strictly FP32.
     */
    static String buildOitCompositeFastPath() {
        return """
            #version 330
            #extension GL_ARB_separate_shader_objects : require

            #include <minecraft:oit.glsl>

            uniform sampler2D Sampler0;
            uniform sampler2D DepthBoundsSampler;

            layout(location = 0) in vec2 texCoord;

            layout(location = 0) out vec4 fragColor;

            void main() {
                ivec2 pixelCoords = ivec2(gl_FragCoord.xy);
                vec4 accumulatedColor = texelFetch(Sampler0, pixelCoords, 0);

            #if OIT_WAVELET_RANK == 2 && OIT_COEFF_COUNT == 8
                vec4 c0 = texelFetch(Coeff0, pixelCoords, 0);

                // Additive-safe empty-pixel early-out: skip Coeff1 + DepthBoundsSampler fetches and exp()
                // when neither translucent coverage nor additive light exists on this pixel.
                if (c0.x < 1e-6 && dot(accumulatedColor.rgb, vec3(1.0)) < 1e-5) {
                    discard;
                }

                // Issue Coeff1 and DepthBoundsSampler back-to-back so AGX3B overlaps both memory latencies.
                vec4 c1 = texelFetch(Coeff1, pixelCoords, 0);
                float closestBoundDeviceDepth = texelFetch(DepthBoundsSampler, pixelCoords, 0).b;

                // Closed-form rank-2 Haar evaluation at depth -> +inf (bin 7, lerpAlpha = 1.0, curAbs = 0.0).
                float totalAbsorbance = c0.x + c0.y + 1.41421356237 * c0.w + 2.0 * c1.w;
                float sampledTransmittance = c0.x > 0.0 ? toTransmittance(totalAbsorbance) : 1.0;

                float coverage = 1.0 - (sampledTransmittance < OIT_FULLY_OPAQUE_TOTAL_TRANSMITTANCE ? 0.0 : sampledTransmittance);

                if (coverage < 0.00001 && dot(accumulatedColor.rgb, vec3(1.0)) < 0.00001) {
                    discard;
                }

                float normalization = accumulatedColor.a > 0.00001 ? coverage / accumulatedColor.a : 1.0;
                fragColor = vec4(accumulatedColor.rgb * normalization, coverage);
                gl_FragDepth = closestBoundDeviceDepth;
            #else
                float sampledTransmittance = sampleTransmittance(pixelCoords, 100000.0f, 1.0);
                float coverage = 1.0 - (sampledTransmittance < OIT_FULLY_OPAQUE_TOTAL_TRANSMITTANCE ? 0.0 : sampledTransmittance);

                if (coverage < 0.00001 && dot(accumulatedColor.rgb, vec3(1.0)) < 0.00001) {
                    discard;
                }

                float normalization = accumulatedColor.a > 0.00001 ? coverage / accumulatedColor.a : 1.0;
                fragColor = vec4(accumulatedColor.rgb * normalization, coverage);

                float closestBoundDeviceDepth = texelFetch(DepthBoundsSampler, pixelCoords, 0).b;
                gl_FragDepth = closestBoundDeviceDepth;
            #endif
            }
            """;
    }

    /**
     * Straight-line branchless {@code core/oit_depth_bounds_cull.fsh}. Strictly FP32.
     */
    static String buildOitDepthBoundsCullFastPath() {
        return """
            #version 330
            #extension GL_ARB_separate_shader_objects : require

            #include <minecraft:oit_common.glsl>

            uniform sampler2D DepthBoundsSampler;

            layout(location = 0) in vec2 texCoord;

            layout(location = 0) out vec4 fragColor;

            void main() {
                ivec2 pixelCoords = ivec2(gl_FragCoord.xy);
                vec4 depthBounds = texelFetch(DepthBoundsSampler, pixelCoords, 0);

                float closestBoundLinearDepthNegated = depthBounds.r;
                float furthestBoundLinearDepth = depthBounds.g;
                float closestBoundDeviceDepth = depthBounds.b;
                float opaqueOitDeviceDepth = depthBounds.a;

                float opaqueOitLinearDepth = deviceToLinearDepth(opaqueOitDeviceDepth);

                fragColor = vec4(closestBoundLinearDepthNegated, min(furthestBoundLinearDepth, opaqueOitLinearDepth), closestBoundDeviceDepth, opaqueOitDeviceDepth);
                gl_FragDepth = opaqueOitDeviceDepth;
            }
            """;
    }

    /**
     * Branchless unrolled rank-2 Haar wavelet encoder for {@code include/oit_add_transmittance.glsl}
     * eliminating {@code float[8]} dynamic indexing and runtime {@code exp2} calls. Strictly FP32.
     */
    static String buildOitAddTransmittanceFastPath() {
        return """
            #ifndef MINECRAFT_OIT_ADD_TRANSMITTANCE_GLSL
            #define MINECRAFT_OIT_ADD_TRANSMITTANCE_GLSL

            layout(location = 0) out vec4 coeff[OIT_COEFF_ATTACHMENT_COUNT];

            void addTransmittance(float transmittance) {
            #if OIT_WAVELET_RANK == 2 && OIT_COEFF_COUNT == 8 && OIT_COEFF_ATTACHMENT_COUNT == 2
                float absorbance = toAbsorbance(transmittance);
                float originalDepth = normalizeDepth(gl_FragCoord.z);
                float depth = originalDepth * 0.875;

                float averageAbsorbance = absorbance * (1.0 - depth);

                int depthBinIndex = clamp(int(floor(originalDepth * 7.0)), 0, 7);
                int pair = depthBinIndex >> 1;
                int isRight2 = depthBinIndex & 1;
                int halfIdx = depthBinIndex >> 2;
                int isRight1 = pair & 1;

                float d2 = (isRight2 != 0 ? (0.25 * float(pair + 1) - depth) : (depth - 0.25 * float(pair))) * (2.0 * absorbance);
                float d1 = (isRight1 != 0 ? (0.5 * float(halfIdx + 1) - depth) : (depth - 0.5 * float(halfIdx))) * (1.41421356237 * absorbance);
                float d0 = (halfIdx != 0 ? (1.0 - depth) : depth) * absorbance;

                coeff[0] = vec4(averageAbsorbance, d0, halfIdx == 0 ? d1 : 0.0, halfIdx != 0 ? d1 : 0.0);
                coeff[1] = vec4(
                    pair == 0 ? d2 : 0.0,
                    pair == 1 ? d2 : 0.0,
                    pair == 2 ? d2 : 0.0,
                    pair == 3 ? d2 : 0.0
                );
                #ifdef RENDERPEARL_EXPLICIT_DEPTH_INVARIANCE
                gl_FragDepth = gl_FragCoord.z;
                #endif
            #else
                float coefficients[OIT_COEFF_COUNT];
                for (int i = 0; i < OIT_COEFF_COUNT; i++) {
                    coefficients[i] = 0;
                }

                float absorbance = toAbsorbance(transmittance);

                float originalDepth = normalizeDepth(gl_FragCoord.z);
                float depth = originalDepth * float(OIT_NUMBER_OF_DEPTH_BINS - 1) / OIT_NUMBER_OF_DEPTH_BINS;

                float averageAbsorbance = absorbance * (1 - depth);
                coefficients[0] = averageAbsorbance;

                int depthBinIndex = int(floor(originalDepth * (OIT_NUMBER_OF_DEPTH_BINS - 1)));
                int treeIndex = depthBinIndex + OIT_COEFF_COUNT;

                for (int waveletLevel = 0; waveletLevel <= OIT_WAVELET_RANK; waveletLevel++) {
                    int power = OIT_WAVELET_RANK - waveletLevel;
                    int parentIndex = treeIndex >> 1;
                    float indexAtParentLevel = float(parentIndex & ((1 << power) - 1));

                    int isRightHalf = treeIndex & 1;
                    int waveletSign = 1 - (isRightHalf << 1);
                    float waveletWidth = exp2(-power);
                    float waveletHeightScale = exp2(power * 0.5);
                    float depthOffsetRelativeToWavelet = depth - waveletWidth * indexAtParentLevel;
                    float distanceFromWaveletEdge = isRightHalf * waveletWidth + waveletSign * depthOffsetRelativeToWavelet;
                    float differenceCoefficient = distanceFromWaveletEdge * waveletHeightScale * absorbance;
                    coefficients[parentIndex] = differenceCoefficient;

                    treeIndex = parentIndex;
                }

                for (int attachmentIndex = 0; attachmentIndex < OIT_COEFF_ATTACHMENT_COUNT; attachmentIndex++) {
                    for (int i = 0; i < 4; i++) {
                        coeff[attachmentIndex][i] = coefficients[attachmentIndex * 4 + i];
                    }
                }
                #ifdef RENDERPEARL_EXPLICIT_DEPTH_INVARIANCE
                gl_FragDepth = gl_FragCoord.z;
                #endif
            #endif
            }

            #endif
            """;
    }

    /**
     * Unrolled rank-2 Haar wavelet decoder for {@code include/oit_sample.glsl} eliminating
     * {@code float[8]} dynamic indexing, runtime {@code exp2} calls, serialized texture fetches,
     * and divergent {@code shouldSampleA} branch blocks. Strictly FP32.
     */
    static String buildOitSampleFastPath() {
        return """
            #ifndef MINECRAFT_OIT_SAMPLE_GLSL
            #define MINECRAFT_OIT_SAMPLE_GLSL

            uniform sampler2D Coeff0;
            #if OIT_COEFF_COUNT > 4
            uniform sampler2D Coeff1;
            #endif
            #if OIT_COEFF_COUNT > 8
            uniform sampler2D Coeff2;
            uniform sampler2D Coeff3;
            #endif

            #if OIT_WAVELET_RANK == 2 && OIT_COEFF_COUNT == 8
            float sampleAbsorbanceRank2(vec4 c0, vec4 c1, float originalDepth, float currentAbsorbance) {
                float averageAbsorbance = c0.x;
                if (averageAbsorbance == 0.0) {
                    return 0.0;
                }

                float depthMeasuredInBins = originalDepth * 7.0;
                float depth = depthMeasuredInBins * 0.125;

                averageAbsorbance -= currentAbsorbance * (1.0 - depth);

                int binB = clamp(int(floor(depthMeasuredInBins)), 0, 7);
                bool shouldSampleA = binB >= 1;
                int binA = shouldSampleA ? (binB - 1) : binB;

                int pairB = binB >> 1;
                int pairA = binA >> 1;
                int halfB = pairB >> 1;
                int halfA = pairA >> 1;

                float sampleB = averageAbsorbance;
                float sampleA = averageAbsorbance;

                // Level 0: power = 2, width = 0.25, heightScale = 2.0
                int isRightB0 = binB & 1;
                float signB0 = isRightB0 != 0 ? -1.0 : 1.0;
                float curDiff0 = (float(isRightB0) * 0.25 + signB0 * (depth - 0.25 * float(pairB))) * (2.0 * currentAbsorbance);
                float coeffB0 = (pairB < 2) ? (pairB == 0 ? c1.x : c1.y) : (pairB == 2 ? c1.z : c1.w);
                float diffB0 = coeffB0 - curDiff0;
                sampleB -= (2.0 * signB0) * diffB0;

                int isRightA0 = binA & 1;
                float signA0 = isRightA0 != 0 ? -1.0 : 1.0;
                float coeffA0 = (pairA < 2) ? (pairA == 0 ? c1.x : c1.y) : (pairA == 2 ? c1.z : c1.w);
                float diffA0 = (pairA == pairB) ? diffB0 : coeffA0;
                sampleA -= (2.0 * signA0) * diffA0;

                // Level 1: power = 1, width = 0.5, heightScale = sqrt(2)
                int isRightB1 = pairB & 1;
                float signB1 = isRightB1 != 0 ? -1.0 : 1.0;
                float curDiff1 = (float(isRightB1) * 0.5 + signB1 * (depth - 0.5 * float(halfB))) * (1.41421356237 * currentAbsorbance);
                float coeffB1 = (halfB == 0) ? c0.z : c0.w;
                float diffB1 = coeffB1 - curDiff1;
                sampleB -= (1.41421356237 * signB1) * diffB1;

                int isRightA1 = pairA & 1;
                float signA1 = isRightA1 != 0 ? -1.0 : 1.0;
                float coeffA1 = (halfA == 0) ? c0.z : c0.w;
                float diffA1 = (halfA == halfB) ? diffB1 : coeffA1;
                sampleA -= (1.41421356237 * signA1) * diffA1;

                // Level 2: power = 0, width = 1.0, heightScale = 1.0 (parentIndex == 1 for both A and B)
                float signB2 = (halfB != 0) ? -1.0 : 1.0;
                float curDiff2 = (float(halfB) + signB2 * depth) * currentAbsorbance;
                float diffB2 = c0.y - curDiff2;
                sampleB -= signB2 * diffB2;

                float signA2 = (halfA != 0) ? -1.0 : 1.0;
                sampleA -= signA2 * diffB2;

                float lerpAlpha = depthMeasuredInBins >= 8.0 ? 1.0 : fract(depthMeasuredInBins);
                return mix(shouldSampleA ? sampleA : 0.0, sampleB, lerpAlpha);
            }

            float sampleAbsorbance(float coefficients[OIT_COEFF_COUNT], float originalDepth, float currentAbsorbance) {
                vec4 c0 = vec4(coefficients[0], coefficients[1], coefficients[2], coefficients[3]);
                vec4 c1 = vec4(coefficients[4], coefficients[5], coefficients[6], coefficients[7]);
                return sampleAbsorbanceRank2(c0, c1, originalDepth, currentAbsorbance);
            }

            float sampleTransmittance(ivec2 pos, float depth, float currentTransmittance) {
                // Issue Coeff0 and Coeff1 back-to-back before branching so AGX3B overlaps both memory latencies.
                vec4 c0 = texelFetch(Coeff0, pos, 0);
                vec4 c1 = texelFetch(Coeff1, pos, 0);
                if (c0.x == 0.0) {
                    return 1.0;
                }
                return toTransmittance(sampleAbsorbanceRank2(c0, c1, depth, toAbsorbance(currentTransmittance)));
            }
            #else
            float sampleAbsorbance(float coefficients[OIT_COEFF_COUNT], float originalDepth, float currentAbsorbance) {
                float averageAbsorbance = coefficients[0];
                if (averageAbsorbance == 0) {
                    return 0.0;
                }

                float depthMeasuredInBins = originalDepth * (OIT_NUMBER_OF_DEPTH_BINS - 1);

                float depth = depthMeasuredInBins / OIT_NUMBER_OF_DEPTH_BINS;

                float currentAverageAbsorbanceContribution = currentAbsorbance * (1 - depth);
                averageAbsorbance -= currentAverageAbsorbanceContribution;

                int treeIndexB = clamp(int(floor(depthMeasuredInBins)), 0, OIT_NUMBER_OF_DEPTH_BINS - 1);
                bool shouldSampleA = treeIndexB >= 1;
                int treeIndexA = shouldSampleA ? (treeIndexB - 1) : treeIndexB;

                treeIndexB += OIT_COEFF_COUNT;
                treeIndexA += OIT_COEFF_COUNT;

                float sampleB = averageAbsorbance;
                float sampleA = shouldSampleA ? averageAbsorbance : 0;

                for (int waveletLevel = 0; waveletLevel <= OIT_WAVELET_RANK; waveletLevel++) {
                    int power = OIT_WAVELET_RANK - waveletLevel;
                    float waveletWidth = exp2(-power);
                    float waveletHeightScale = exp2(power * 0.5);

                    int parentIndexB = treeIndexB >> 1;
                    int isRightHalfB = treeIndexB & 1;
                    int waveletSignB = 1 - (isRightHalfB << 1);

                    float indexAtParentLevel = float(parentIndexB & ((1 << power) - 1));
                    float depthOffsetRelativeToWavelet = depth - waveletWidth * indexAtParentLevel;
                    float currentDifferenceCoefficient = (isRightHalfB * waveletWidth + waveletSignB * depthOffsetRelativeToWavelet) * waveletHeightScale * currentAbsorbance;

                    float differenceCoefficientB = coefficients[parentIndexB];
                    differenceCoefficientB -= currentDifferenceCoefficient;

                    sampleB -= waveletHeightScale * differenceCoefficientB * waveletSignB;
                    treeIndexB = parentIndexB;

                    if (shouldSampleA) {
                        int parentIndexA = treeIndexA >> 1;
                        float differenceCoefficientA = (parentIndexA == parentIndexB) ? differenceCoefficientB : coefficients[parentIndexA];
                        int isRightHalfA = treeIndexA & 1;
                        int waveletSignA = 1 - (isRightHalfA << 1);
                        sampleA -= waveletHeightScale * differenceCoefficientA * waveletSignA;
                        treeIndexA = parentIndexA;
                    }
                }

                float lerpAlpha = depthMeasuredInBins >= OIT_NUMBER_OF_DEPTH_BINS ? 1.0 : fract(depthMeasuredInBins);

                return mix(sampleA, sampleB, lerpAlpha);
            }

            float sampleTransmittance(ivec2 pos, float depth, float currentTransmittance) {
                float coefficients[OIT_COEFF_COUNT];
                const int targetCount = OIT_COEFF_COUNT / 4;
                vec4 coeffSamples[targetCount];
                coeffSamples[0] = texelFetch(Coeff0, pos, 0);
                #if OIT_COEFF_COUNT > 4
                coeffSamples[1] = texelFetch(Coeff1, pos, 0);
                #endif
                #if OIT_COEFF_COUNT > 8
                coeffSamples[2] = texelFetch(Coeff2, pos, 0);
                coeffSamples[3] = texelFetch(Coeff3, pos, 0);
                #endif
                for (int i = 0; i < targetCount; i++) {
                    for (int j = 0; j < 4; j++) {
                        coefficients[i * 4 + j] = coeffSamples[i][j];
                    }
                }
                return toTransmittance(sampleAbsorbance(coefficients, depth, toAbsorbance(currentTransmittance)));
            }
            #endif

            #ifdef OIT_ACCUMULATE
            vec4 sampleColorForAccumulation(vec4 color) {
                #ifdef OIT_ADDITIVE
                float transmittance = 1.0;
                float accumAlpha = 0.0;
                #else
                float transmittance = 1.0 - color.a;
                float accumAlpha = color.a;
                #endif
                #ifdef RENDERPEARL_EXPLICIT_DEPTH_INVARIANCE
                gl_FragDepth = gl_FragCoord.z;
                #endif
                float sampledTransmittance = sampleTransmittance(ivec2(gl_FragCoord.xy), normalizeDepth(gl_FragCoord.z), transmittance);
                return vec4(color.rgb * color.a, accumAlpha) * sampledTransmittance;
            }
            #endif

            #endif
            """;
    }
}
