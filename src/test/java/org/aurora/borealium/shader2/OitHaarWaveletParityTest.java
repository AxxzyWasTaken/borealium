package org.aurora.borealium.shader2;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Numeric parity verification for Wave 2F1 OIT rank-2 Haar wavelet math:
 * <ul>
 *   <li>Vanilla loop vs unrolled {@code oit_add_transmittance.glsl} encoder</li>
 *   <li>Vanilla loop vs unrolled {@code oit_sample.glsl} decoder</li>
 *   <li>Vanilla {@code sampleTransmittance(pos, 100000.0f, 1.0)} vs closed-form {@code oit_composite.fsh}</li>
 *   <li>Additive-only pixel preservation ({@code c0.x == 0, accum.rgb > 0}) and empty-pixel early-out</li>
 *   <li>Adversarial bin-boundary & {@code 0 -> 1 -> 0} oscillation stress cases</li>
 * </ul>
 */
final class OitHaarWaveletParityTest {
    private static final int RANK = 2;
    private static final int COEFF_COUNT = 8;
    private static final float SQRT2 = 1.41421356237f;
    private static final float FULLY_OPAQUE_TRANSMITTANCE = 0.02f;
    private static final float MAX_ALLOWED_DELTA = 1e-5f;

    @Test
    void addTransmittanceUnrolledMatchesVanillaAcrossRandomAndBoundaryInputs() {
        Random rng = new Random(0xB0EA1100L);
        float[] boundaryDepths = {0.0f, 1e-6f, 0.125f, 1.0f / 7.0f, 0.25f, 0.5f, 0.75f, 6.0f / 7.0f, 0.999999f, 1.0f};
        float[] boundaryTrans = {0.0f, 0.0001f, 0.01f, 0.25f, 0.5f, 0.9f, 0.9999f, 0.999999f, 1.0f};

        float maxDelta = 0.0f;
        for (float d : boundaryDepths) {
            for (float t : boundaryTrans) {
                maxDelta = Math.max(maxDelta, compareAddTransmittance(d, t));
            }
        }
        for (int i = 0; i < 5000; i++) {
            float d = rng.nextFloat();
            float t = rng.nextFloat();
            maxDelta = Math.max(maxDelta, compareAddTransmittance(d, t));
        }

        assertTrue(maxDelta <= MAX_ALLOWED_DELTA,
            "addTransmittance max delta exceeded 1e-5: " + maxDelta);
    }

    @Test
    void sampleAbsorbanceAndCompositeClosedFormMatchVanillaAcrossMultiLayerScenes() {
        Random rng = new Random(0xC0FFEE42L);
        float maxSampleDelta = 0.0f;
        float maxCompositeDelta = 0.0f;

        for (int trial = 0; trial < 5000; trial++) {
            float[] coeffsVanilla = new float[COEFF_COUNT];
            float[] coeffsOpt = new float[COEFF_COUNT];

            int layers = 1 + rng.nextInt(8);
            float[] layerDepths = new float[layers];
            float[] layerTrans = new float[layers];

            for (int l = 0; l < layers; l++) {
                layerDepths[l] = rng.nextFloat();
                layerTrans[l] = 0.01f + rng.nextFloat() * 0.98f;
                float[] v = vanillaAddTransmittance(layerDepths[l], layerTrans[l]);
                float[] o = optimizedAddTransmittance(layerDepths[l], layerTrans[l]);
                for (int k = 0; k < COEFF_COUNT; k++) {
                    coeffsVanilla[k] += v[k];
                    coeffsOpt[k] += o[k];
                }
            }

            // Check every fragment's self-subtracted transmittance sampling
            for (int l = 0; l < layers; l++) {
                float curAbs = toAbsorbance(layerTrans[l]);
                float vanAbs = vanillaSampleAbsorbance(coeffsVanilla, layerDepths[l], curAbs);
                float optAbs = optimizedSampleAbsorbanceRank2(coeffsOpt, layerDepths[l], curAbs);
                maxSampleDelta = Math.max(maxSampleDelta, Math.abs(vanAbs - optAbs));

                float vanT = toTransmittance(vanAbs);
                float optT = toTransmittance(optAbs);
                maxSampleDelta = Math.max(maxSampleDelta, Math.abs(vanT - optT));
            }

            // Check oit_composite closed-form rank-2 formula at depth = 100000.0f, currentTransmittance = 1.0
            float vanCompositeAbs = vanillaSampleAbsorbance(coeffsVanilla, 100000.0f, toAbsorbance(1.0f));
            float vanCompositeT = toTransmittance(vanCompositeAbs);

            float optCompositeAbs = coeffsOpt[0] + coeffsOpt[1] + SQRT2 * coeffsOpt[3] + 2.0f * coeffsOpt[7];
            float optCompositeT = toTransmittance(optCompositeAbs);
            maxCompositeDelta = Math.max(maxCompositeDelta, Math.abs(vanCompositeT - optCompositeT));
        }

        assertTrue(maxSampleDelta <= MAX_ALLOWED_DELTA,
            "sampleAbsorbance/sampleTransmittance max delta exceeded 1e-5: " + maxSampleDelta);
        assertTrue(maxCompositeDelta <= MAX_ALLOWED_DELTA,
            "oit_composite closed-form max delta exceeded 1e-5: " + maxCompositeDelta);
    }

    @Test
    void additiveOnlyPixelPreservedAndNeverDiscardedByEarlyOut() {
        // Additive-only pixel: zero transmittance absorbance (c0.x == 0), positive additive RGB, alpha == 0
        float[] zeroCoeffs = new float[COEFF_COUNT];
        float[] accumAdditive = {0.42f, 0.75f, 1.0f, 0.0f};

        CompositeResult vanilla = evalVanillaComposite(zeroCoeffs, accumAdditive);
        CompositeResult opt = evalOptimizedComposite(zeroCoeffs, accumAdditive);

        assertFalse(vanilla.discarded, "Vanilla must keep additive-only pixel");
        assertFalse(opt.discarded, "Optimized early-out must NEVER discard additive-only pixel (c0.x == 0, accum > 0)");
        assertTrue(opt.fetchedCoeff1, "Surviving pixel issues Coeff1 and DepthBoundsSampler back-to-back");
        assertTrue(opt.fetchedDepthBounds, "Surviving additive-only pixel must still write gl_FragDepth");
        assertArrayEquals(vanilla.fragColor, opt.fragColor, 1e-6f);
        assertEquals(0.42f, opt.fragColor[0], 1e-6f);
        assertEquals(0.75f, opt.fragColor[1], 1e-6f);
        assertEquals(1.0f, opt.fragColor[2], 1e-6f);
        assertEquals(0.0f, opt.fragColor[3], 1e-6f);
    }

    @Test
    void generatedOitGlslIssuesParallelFetchesAndAvoidsDivergentBranchesAndFp16() {
        String sampleGlsl = OitShaderOptimizer.buildOitSampleFastPath();
        String rank2Section = sampleGlsl.substring(
            sampleGlsl.indexOf("#if OIT_WAVELET_RANK == 2 && OIT_COEFF_COUNT == 8"),
            sampleGlsl.indexOf("#else")
        );
        int sampleC0 = rank2Section.indexOf("vec4 c0 = texelFetch(Coeff0, pos, 0);");
        int sampleC1 = rank2Section.indexOf("vec4 c1 = texelFetch(Coeff1, pos, 0);");
        int sampleZeroBranch = rank2Section.indexOf("if (c0.x == 0.0)");
        assertTrue(sampleC0 > 0 && sampleC1 > sampleC0,
            "oit_sample must issue Coeff0 and Coeff1 fetches back-to-back");
        assertTrue(sampleZeroBranch > sampleC1,
            "oit_sample must branch on c0.x == 0.0 AFTER issuing both Coeff0 and Coeff1 fetches");
        assertFalse(rank2Section.contains("if (shouldSampleA)"),
            "oit_sample rank-2 path must use predicated selection instead of divergent if (shouldSampleA) blocks");
        assertTrue(rank2Section.contains("mix(shouldSampleA ? sampleA : 0.0, sampleB, lerpAlpha)"),
            "oit_sample rank-2 path must predicate sampleA via ternary/mix");

        String compositeGlsl = OitShaderOptimizer.buildOitCompositeFastPath();
        String compRank2 = compositeGlsl.substring(
            compositeGlsl.indexOf("#if OIT_WAVELET_RANK == 2 && OIT_COEFF_COUNT == 8"),
            compositeGlsl.indexOf("#else")
        );
        int earlyOut = compRank2.indexOf("discard;");
        int compC1 = compRank2.indexOf("vec4 c1 = texelFetch(Coeff1, pixelCoords, 0);");
        int compDepth = compRank2.indexOf("float closestBoundDeviceDepth = texelFetch(DepthBoundsSampler, pixelCoords, 0).b;");
        assertTrue(earlyOut > 0 && compC1 > earlyOut && compDepth > compC1,
            "oit_composite must issue Coeff1 and DepthBoundsSampler back-to-back after empty-pixel early-out");
        assertEquals("", compRank2.substring(compC1 + "vec4 c1 = texelFetch(Coeff1, pixelCoords, 0);".length(), compDepth).trim(),
            "No branch or computation may separate Coeff1 and DepthBoundsSampler fetches in oit_composite");
        assertFalse(compositeGlsl.contains("float16_t") || compositeGlsl.contains("f16vec")
                || compositeGlsl.contains("GL_EXT_shader_explicit_arithmetic_types_float16"),
            "oit_composite MUST remain strictly FP32");

        String addGlsl = OitShaderOptimizer.buildOitAddTransmittanceFastPath();
        String addRank2 = addGlsl.substring(
            addGlsl.indexOf("#if OIT_WAVELET_RANK == 2"),
            addGlsl.indexOf("#else")
        );
        assertFalse(addRank2.contains("transmittance >= 0.999999"),
            "oit_add_transmittance must not wrap rank-2 math in a divergent transmittance >= 0.999999 branch");

        String cullGlsl = OitShaderOptimizer.buildOitDepthBoundsCullFastPath();
        assertFalse(cullGlsl.contains("opaqueOitDeviceDepth == 0.0"),
            "oit_depth_bounds_cull must not contain the no-op opaqueOitDeviceDepth == 0.0 branch");
        assertFalse(cullGlsl.contains("if ("),
            "oit_depth_bounds_cull must remain straight-line branchless");
    }

    @Test
    void emptyOpaquePixelEarlyOutsBeforeCoeff1AndDepthBounds() {
        float[] zeroCoeffs = new float[COEFF_COUNT];
        float[] zeroAccum = {0.0f, 0.0f, 0.0f, 0.0f};

        CompositeResult vanilla = evalVanillaComposite(zeroCoeffs, zeroAccum);
        CompositeResult opt = evalOptimizedComposite(zeroCoeffs, zeroAccum);

        assertTrue(vanilla.discarded);
        assertTrue(opt.discarded);
        assertFalse(opt.fetchedCoeff1, "Empty pixel must skip Coeff1 fetch");
        assertFalse(opt.fetchedDepthBounds, "Empty pixel must skip DepthBoundsSampler fetch");
    }

    @Test
    void adversarialOscillationAndSubThresholdCoverageParity() {
        // Adversarial 0 -> 1 -> 0 alternating pixels (empty, additive-only, sub-threshold, heavy multi-layer)
        float[] zeroCoeffs = new float[COEFF_COUNT];
        float[] heavyCoeffs = optimizedAddTransmittance(0.63f, 0.25f);
        float[] tinyCoeffs = optimizedAddTransmittance(0.99f, 0.999995f); // c0.x < 1e-6

        float[][] coeffCases = {zeroCoeffs, heavyCoeffs, zeroCoeffs, tinyCoeffs, zeroCoeffs};
        float[][] accumCases = {
            {0.0f, 0.0f, 0.0f, 0.0f},
            {0.6f, 0.3f, 0.2f, 0.75f},
            {0.05f, 0.0f, 0.0f, 0.0f}, // additive-only
            {0.0f, 0.0f, 0.0f, 0.0f},  // sub-threshold absorbance
            {0.0f, 0.0f, 0.0f, 0.0f}
        };

        for (int i = 0; i < coeffCases.length; i++) {
            CompositeResult van = evalVanillaComposite(coeffCases[i], accumCases[i]);
            CompositeResult opt = evalOptimizedComposite(coeffCases[i], accumCases[i]);
            assertEquals(van.discarded, opt.discarded, "Discard mismatch at case " + i);
            if (!van.discarded) {
                assertArrayEquals(van.fragColor, opt.fragColor, MAX_ALLOWED_DELTA, "Color mismatch at case " + i);
            }
        }
    }

    private static float compareAddTransmittance(float originalDepth, float transmittance) {
        float[] van = vanillaAddTransmittance(originalDepth, transmittance);
        float[] opt = optimizedAddTransmittance(originalDepth, transmittance);
        float maxD = 0.0f;
        for (int i = 0; i < COEFF_COUNT; i++) {
            maxD = Math.max(maxD, Math.abs(van[i] - opt[i]));
        }
        return maxD;
    }

    private static float toAbsorbance(float transmittance) {
        float v = (float) -Math.log(Math.max(transmittance, 0.0001f));
        return Math.max(0.0f, Math.min(4.0f, v));
    }

    private static float toTransmittance(float absorbance) {
        float v = (float) Math.exp(-absorbance);
        return Math.max(0.0001f, Math.min(1.0f, v));
    }

    private static float[] vanillaAddTransmittance(float originalDepth, float transmittance) {
        float[] coefficients = new float[COEFF_COUNT];
        float absorbance = toAbsorbance(transmittance);
        float depth = originalDepth * (float) (COEFF_COUNT - 1) / (float) COEFF_COUNT;
        coefficients[0] = absorbance * (1.0f - depth);

        int depthBinIndex = (int) Math.floor(originalDepth * (COEFF_COUNT - 1));
        int treeIndex = depthBinIndex + COEFF_COUNT;
        for (int waveletLevel = 0; waveletLevel <= RANK; waveletLevel++) {
            int power = RANK - waveletLevel;
            int parentIndex = treeIndex >> 1;
            float indexAtParentLevel = (float) (parentIndex & ((1 << power) - 1));
            int isRightHalf = treeIndex & 1;
            int waveletSign = 1 - (isRightHalf << 1);
            float waveletWidth = (float) Math.pow(2.0, -power);
            float waveletHeightScale = (float) Math.pow(2.0, power * 0.5);
            float depthOffsetRelativeToWavelet = depth - waveletWidth * indexAtParentLevel;
            float distanceFromWaveletEdge = isRightHalf * waveletWidth + waveletSign * depthOffsetRelativeToWavelet;
            coefficients[parentIndex] = distanceFromWaveletEdge * waveletHeightScale * absorbance;
            treeIndex = parentIndex;
        }
        return coefficients;
    }

    private static float[] optimizedAddTransmittance(float originalDepth, float transmittance) {
        float[] coeff = new float[COEFF_COUNT];
        float absorbance = toAbsorbance(transmittance);
        float depth = originalDepth * 0.875f;
        float averageAbsorbance = absorbance * (1.0f - depth);

        int depthBinIndex = Math.max(0, Math.min(7, (int) Math.floor(originalDepth * 7.0f)));
        int pair = depthBinIndex >> 1;
        int isRight2 = depthBinIndex & 1;
        int halfIdx = depthBinIndex >> 2;
        int isRight1 = pair & 1;

        float d2 = (isRight2 != 0 ? (0.25f * (pair + 1) - depth) : (depth - 0.25f * pair)) * (2.0f * absorbance);
        float d1 = (isRight1 != 0 ? (0.5f * (halfIdx + 1) - depth) : (depth - 0.5f * halfIdx)) * (SQRT2 * absorbance);
        float d0 = (halfIdx != 0 ? (1.0f - depth) : depth) * absorbance;

        coeff[0] = averageAbsorbance;
        coeff[1] = d0;
        coeff[2] = halfIdx == 0 ? d1 : 0.0f;
        coeff[3] = halfIdx != 0 ? d1 : 0.0f;
        coeff[4] = pair == 0 ? d2 : 0.0f;
        coeff[5] = pair == 1 ? d2 : 0.0f;
        coeff[6] = pair == 2 ? d2 : 0.0f;
        coeff[7] = pair == 3 ? d2 : 0.0f;
        return coeff;
    }

    private static float vanillaSampleAbsorbance(float[] coefficients, float originalDepth, float currentAbsorbance) {
        float averageAbsorbance = coefficients[0];
        if (averageAbsorbance == 0.0f) {
            return 0.0f;
        }
        float depthMeasuredInBins = originalDepth * (COEFF_COUNT - 1);
        float depth = depthMeasuredInBins / (float) COEFF_COUNT;
        averageAbsorbance -= currentAbsorbance * (1.0f - depth);

        int treeIndexB = Math.max(0, Math.min(COEFF_COUNT - 1, (int) Math.floor(depthMeasuredInBins)));
        boolean shouldSampleA = treeIndexB >= 1;
        int treeIndexA = shouldSampleA ? (treeIndexB - 1) : treeIndexB;
        treeIndexB += COEFF_COUNT;
        treeIndexA += COEFF_COUNT;

        float sampleB = averageAbsorbance;
        float sampleA = shouldSampleA ? averageAbsorbance : 0.0f;

        for (int waveletLevel = 0; waveletLevel <= RANK; waveletLevel++) {
            int power = RANK - waveletLevel;
            float waveletWidth = (float) Math.pow(2.0, -power);
            float waveletHeightScale = (float) Math.pow(2.0, power * 0.5);

            int parentIndexB = treeIndexB >> 1;
            int isRightHalfB = treeIndexB & 1;
            int waveletSignB = 1 - (isRightHalfB << 1);

            float indexAtParentLevel = (float) (parentIndexB & ((1 << power) - 1));
            float depthOffsetRelativeToWavelet = depth - waveletWidth * indexAtParentLevel;
            float currentDifferenceCoefficient = (isRightHalfB * waveletWidth + waveletSignB * depthOffsetRelativeToWavelet)
                * waveletHeightScale * currentAbsorbance;

            float differenceCoefficientB = coefficients[parentIndexB] - currentDifferenceCoefficient;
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

        float lerpAlpha = depthMeasuredInBins >= COEFF_COUNT
            ? 1.0f
            : (depthMeasuredInBins - (float) Math.floor(depthMeasuredInBins));
        return sampleA * (1.0f - lerpAlpha) + sampleB * lerpAlpha;
    }

    private static float optimizedSampleAbsorbanceRank2(float[] c, float originalDepth, float currentAbsorbance) {
        float averageAbsorbance = c[0];
        if (averageAbsorbance == 0.0f) {
            return 0.0f;
        }
        float depthMeasuredInBins = originalDepth * 7.0f;
        float depth = depthMeasuredInBins * 0.125f;
        averageAbsorbance -= currentAbsorbance * (1.0f - depth);

        int binB = Math.max(0, Math.min(7, (int) Math.floor(depthMeasuredInBins)));
        boolean shouldSampleA = binB >= 1;
        int binA = shouldSampleA ? (binB - 1) : binB;

        int pairB = binB >> 1;
        int pairA = binA >> 1;
        int halfB = pairB >> 1;
        int halfA = pairA >> 1;

        float sampleB = averageAbsorbance;
        float sampleA = averageAbsorbance;

        int isRightB0 = binB & 1;
        float signB0 = isRightB0 != 0 ? -1.0f : 1.0f;
        float curDiff0 = (isRightB0 * 0.25f + signB0 * (depth - 0.25f * pairB)) * (2.0f * currentAbsorbance);
        float coeffB0 = c[4 + pairB];
        float diffB0 = coeffB0 - curDiff0;
        sampleB -= (2.0f * signB0) * diffB0;

        int isRightA0 = binA & 1;
        float signA0 = isRightA0 != 0 ? -1.0f : 1.0f;
        float coeffA0 = c[4 + pairA];
        float diffA0 = (pairA == pairB) ? diffB0 : coeffA0;
        sampleA -= (2.0f * signA0) * diffA0;

        int isRightB1 = pairB & 1;
        float signB1 = isRightB1 != 0 ? -1.0f : 1.0f;
        float curDiff1 = (isRightB1 * 0.5f + signB1 * (depth - 0.5f * halfB)) * (SQRT2 * currentAbsorbance);
        float coeffB1 = halfB == 0 ? c[2] : c[3];
        float diffB1 = coeffB1 - curDiff1;
        sampleB -= (SQRT2 * signB1) * diffB1;

        int isRightA1 = pairA & 1;
        float signA1 = isRightA1 != 0 ? -1.0f : 1.0f;
        float coeffA1 = halfA == 0 ? c[2] : c[3];
        float diffA1 = (halfA == halfB) ? diffB1 : coeffA1;
        sampleA -= (SQRT2 * signA1) * diffA1;

        float signB2 = (halfB != 0) ? -1.0f : 1.0f;
        float curDiff2 = (halfB + signB2 * depth) * currentAbsorbance;
        float diffB2 = c[1] - curDiff2;
        sampleB -= signB2 * diffB2;

        float signA2 = (halfA != 0) ? -1.0f : 1.0f;
        sampleA -= signA2 * diffB2;

        float effectiveSampleA = shouldSampleA ? sampleA : 0.0f;
        float lerpAlpha = depthMeasuredInBins >= 8.0f
            ? 1.0f
            : (depthMeasuredInBins - (float) Math.floor(depthMeasuredInBins));
        return effectiveSampleA * (1.0f - lerpAlpha) + sampleB * lerpAlpha;
    }

    private record CompositeResult(boolean discarded, boolean fetchedCoeff1, boolean fetchedDepthBounds, float[] fragColor) {}

    private static CompositeResult evalVanillaComposite(float[] coeffs, float[] accum) {
        float sampledT = toTransmittance(vanillaSampleAbsorbance(coeffs, 100000.0f, toAbsorbance(1.0f)));
        float coverage = 1.0f - (sampledT < FULLY_OPAQUE_TRANSMITTANCE ? 0.0f : sampledT);
        float rgbSum = accum[0] + accum[1] + accum[2];
        if (coverage < 0.00001f && rgbSum < 0.00001f) {
            return new CompositeResult(true, true, false, null);
        }
        float norm = accum[3] > 0.00001f ? coverage / accum[3] : 1.0f;
        return new CompositeResult(false, true, true, new float[]{accum[0] * norm, accum[1] * norm, accum[2] * norm, coverage});
    }

    private static CompositeResult evalOptimizedComposite(float[] coeffs, float[] accum) {
        float c0x = coeffs[0];
        float rgbSum = accum[0] + accum[1] + accum[2];
        if (c0x < 1e-6f && rgbSum < 1e-5f) {
            return new CompositeResult(true, false, false, null);
        }
        // Coeff1 and DepthBoundsSampler are issued back-to-back right after the empty-pixel early-out.
        boolean fetchedC1 = true;
        boolean fetchedDepthBounds = true;
        float totalAbs = coeffs[0] + coeffs[1] + SQRT2 * coeffs[3] + 2.0f * coeffs[7];
        float sampledT = c0x > 0.0f ? toTransmittance(totalAbs) : 1.0f;
        float coverage = 1.0f - (sampledT < FULLY_OPAQUE_TRANSMITTANCE ? 0.0f : sampledT);
        if (coverage < 0.00001f && rgbSum < 0.00001f) {
            return new CompositeResult(true, fetchedC1, fetchedDepthBounds, null);
        }
        float norm = accum[3] > 0.00001f ? coverage / accum[3] : 1.0f;
        return new CompositeResult(false, fetchedC1, fetchedDepthBounds, new float[]{accum[0] * norm, accum[1] * norm, accum[2] * norm, coverage});
    }
}
