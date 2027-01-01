#ifndef BOREALIUM_TBDR_GLSL
#define BOREALIUM_TBDR_GLSL

#if __VERSION__ >= 400
    #define BOREALIUM_FMA(a, b, c) fma((a), (b), (c))
#else
    #define BOREALIUM_FMA(a, b, c) ((a) * (b) + (c))
#endif

// Branchless zero-NaN linear fog distance factor.
// Guards fogEnd <= fogStart (including fogStart == fogEnd and inverted ranges) with a
// finite reciprocal so Honeykrisp hoists both reciprocals into the CProg preamble with
// zero per-fragment divisions and zero NaN/Inf artifacts.
float borealiumBranchlessFogFactor(vec2 fragDistance, vec2 environmentFog, vec2 renderFog) {
    float eSpan = environmentFog.y - environmentFog.x;
    float invE = (eSpan > 1e-6) ? (1.0 / eSpan) : 1e30;
    float rSpan = renderFog.y - renderFog.x;
    float invR = (rSpan > 1e-6) ? (1.0 / rSpan) : 1e30;
    float envF = clamp((fragDistance.y - environmentFog.x) * invE, 0.0, 1.0);
    float renF = clamp((fragDistance.x - renderFog.x) * invR, 0.0, 1.0);
    return max(envF, renF);
}

#ifdef BOREALIUM_VERTEX_SHADER
// Computes SGVulkanite/Sodium chunk fade factor supporting settled (-1),
// fade-in (>= 0), and SGVulkanite fade-out (< -1).
float borealiumComputeFadeVal(int chunkFade, int currentTime, float fadePeriodInv) {
    if (chunkFade == -1) {
        return 1.0;
    }
    if (chunkFade < -1) {
        int elapsed = currentTime - (-chunkFade - 2);
        if (elapsed <= 0) {
            return 1.0;
        }
        return 1.0 - clamp(float(elapsed) * fadePeriodInv, 0.0, 1.0);
    }
    int elapsed = currentTime - chunkFade;
    if (elapsed < 0) {
        return 0.0;
    }
    if (elapsed == 0) {
        return (fadePeriodInv > 1e10) ? 1.0 : 0.0;
    }
    return clamp(float(elapsed) * fadePeriodInv, 0.0, 1.0);
}

// Bit-exact integer 4x4 Bayer discard threshold in [0..16].
// Fragment discards iff bayer >= threshold (threshold == 16 discards nothing; 0 discards all).
uint borealiumBayerThreshold(float fadeVal) {
    return uint(clamp(ceil(BOREALIUM_FMA(fadeVal, 16.0, -0.5)), 0.0, 16.0));
}
#endif

#ifdef BOREALIUM_FRAGMENT_SHADER
#ifdef BOREALIUM_GREEDY_UNIFIED
// v_PackedMeta (under BOREALIUM_FADE_NONE + BOREALIUM_GREEDY_TEXEL_UNPACK): sprite size in
// texels (16, 32 or 64) per axis as two half floats, negative on mirrored axes. Zero marks a
// non-greedy quad. AGX3B reads each half straight out of the flat 32-bit varying, so unpacking
// is free.
#if __VERSION__ >= 420
    #define BOREALIUM_TILE_TEXELS(scale) unpackHalf2x16(scale)
#else
    vec2 borealiumTileTexels(uint scale) {
        uvec2 h = uvec2(scale & 0xFFFFu, scale >> 16u);
        return uintBitsToFloat(((h & 0x8000u) << 16u) | (((h & 0x7FFFu) << 13u) + 0x38000000u));
    }
    #define BOREALIUM_TILE_TEXELS(scale) borealiumTileTexels(scale)
#endif
#endif

#if defined(BOREALIUM_FADE_BAYER) && !defined(OIT_ALPHA_ONLY)
// Hoisted inline to line 1 of fragment main() so dithered fragments kill before smooth varying
// interpolation and texture fetches on Apple TBDR (AGX3B), even prior to SPIR-V inlining.
// Single-line macro (no backslash line-continuation) for strict GLSL 330 compatibility in VS.
#define BOREALIUM_BAYER_DISCARD(meta) { uint _b_thresh = ((meta) >> 5u) & 31u; if (_b_thresh < 16u) { uvec2 _b_p = uvec2(gl_FragCoord.xy) & 3u; uint _b_v = _b_p.x ^ _b_p.y; uint _b_bayer = ((_b_v & 1u) << 3u) | ((_b_p.y & 1u) << 2u) | (_b_v & 2u) | ((_b_p.y & 2u) >> 1u); if (_b_bayer >= _b_thresh) { discard; } } }
#endif

vec4 borealiumBranchlessFogFromFactor(vec4 fragColor, float distFog, vec4 fogColor, float fadeFactor) {
#if defined(BOREALIUM_FOG_DISABLED)
    #ifdef BOREALIUM_FADE_NONE
    return fragColor;
    #else
    float fogValue = 1.0 - fadeFactor;
    return vec4(mix(fragColor.rgb, fogColor.rgb, fogValue * fogColor.a), fragColor.a);
    #endif
#elif defined(USE_FOG) || defined(BOREALIUM_ALWAYS_FOG)
    #ifdef BOREALIUM_FADE_NONE
    float fogValue = distFog;
    #else
    float fogValue = max(1.0 - fadeFactor, distFog);
    #endif
    return vec4(mix(fragColor.rgb, fogColor.rgb, fogValue * fogColor.a), fragColor.a);
#else
    return fragColor;
#endif
}

vec4 borealiumBranchlessFog(
    vec4 fragColor,
    vec2 fragDistance,
    vec4 fogColor,
    vec2 environmentFog,
    vec2 renderFog,
    float fadeFactor
) {
#if defined(BOREALIUM_FOG_DISABLED)
    #ifdef BOREALIUM_FADE_NONE
    return fragColor;
    #else
    float fogValue = 1.0 - fadeFactor;
    return vec4(mix(fragColor.rgb, fogColor.rgb, fogValue * fogColor.a), fragColor.a);
    #endif
#elif defined(USE_FOG) || defined(BOREALIUM_ALWAYS_FOG)
    float distFog = borealiumBranchlessFogFactor(fragDistance, environmentFog, renderFog);
    #ifdef BOREALIUM_FADE_NONE
    float fogValue = distFog;
    #else
    float fogValue = max(1.0 - fadeFactor, distFog);
    #endif
    return vec4(mix(fragColor.rgb, fogColor.rgb, fogValue * fogColor.a), fragColor.a);
#else
    return fragColor;
#endif
}

#ifdef BOREALIUM_USE_RGSS
vec4 sampleNearest(sampler2D source, vec2 uv, vec2 pixelSize, vec2 du, vec2 dv, vec2 texelScreenSize);

// Rotated Grid Super-Sampling with two-sided squared-derivative early-out:
// - Close-up (maxTexelSize^2 <= minPixelSize^2): returns sampleNearest directly, skipping
//   smoothstep, length/log2, and all 4 RGSS textureLod taps.
// - Far-side (maxTexelSize^2 >= 4 * minPixelSize^2): returns rgssColor directly, skipping
//   sqrt(texelScreenSize2), smoothstep, sampleNearest (5th texture tap), and mix.
// - Transition band (1 < maxTexelSize^2 / minPixelSize^2 < 4): bit-identical smoothstep mix.
vec4 borealiumSampleRGSS_EarlyOut(sampler2D source, vec2 uv, vec2 pixelSize) {
    vec2 du = dFdx(uv);
    vec2 dv = dFdy(uv);

    vec2 texelScreenSize2 = du * du + dv * dv;
    float maxTexelSize2 = max(texelScreenSize2.x, texelScreenSize2.y);
    float minPixelSize = min(pixelSize.x, pixelSize.y);
    float minPixelSize2 = minPixelSize * minPixelSize;

    if (maxTexelSize2 <= minPixelSize2) {
        return sampleNearest(source, uv, pixelSize, du, dv, sqrt(texelScreenSize2));
    }

    float duLength = length(du);
    float dvLength = length(dv);
    float minDerivative = min(duLength, dvLength);
    float maxDerivative = max(duLength, dvLength);
    float effectiveDerivative = sqrt(minDerivative * maxDerivative);
    float mipLevelExact = max(0.0, log2(effectiveDerivative / minPixelSize));

    const vec2 offsets[4] = vec2[](
        vec2(0.125, 0.375),
        vec2(-0.125, -0.375),
        vec2(0.375, -0.125),
        vec2(-0.375, 0.125)
    );

    vec4 rgssColor = vec4(0.0);
    for (int i = 0; i < 4; ++i) {
        vec2 sampleUV = uv + offsets[i] * pixelSize;
        rgssColor += textureLod(source, sampleUV, mipLevelExact);
    }
    rgssColor *= 0.25;

    if (maxTexelSize2 >= 4.0 * minPixelSize2) {
        return rgssColor;
    }

    vec2 texelScreenSize = sqrt(texelScreenSize2);
    float maxTexelSize = max(texelScreenSize.x, texelScreenSize.y);
    float transitionStart = minPixelSize * 1.0;
    float transitionEnd = minPixelSize * 2.0;
    float blendFactor = smoothstep(transitionStart, transitionEnd, maxTexelSize);

    vec4 nearestColor = sampleNearest(source, uv, pixelSize, du, dv, texelScreenSize);
    return mix(nearestColor, rgssColor, blendFactor);
}
#endif
#endif

#endif
