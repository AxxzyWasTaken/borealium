package org.aurora.borealium.shader;

import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.caffeinemc.mods.sodium.client.util.iterator.ByteIterator;

import java.util.Arrays;

/**
 * CPU-side shadow tracker mirroring Sodium/SGVulkanite's {@code u_SectionTimeInfo} buffer
 * to drive zero-popping TBDR HSR {@code NO_FADE} vs {@code FADE_BAYER} pipeline routing,
 * plus the per-vertex fog safety gate ({@code fogEnd - fogStart >= 64} and no dense camera fog).
 *
 * <p>All hot-path queries for settled regions run in O(1) with zero allocation.</p>
 */
public final class TerrainFadeTracker {
    /** SGVulkanite's {@code SodiumFade.NOT_YET} sentinel ({@code Integer.MAX_VALUE / 2}). */
    public static final int SGVK_NOT_YET = 1073741823;

    /** Minimum environmental fog span (and render fog end distance) in blocks required for per-vertex fog. */
    public static final float MIN_PER_VERTEX_FOG_SPAN = 64.0f;

    /**
     * Minimum render-distance border fog span in blocks required for per-vertex fog.
     * Minecraft 26.3's {@code FogRenderer} computes {@code renderSpan = clamp(rdBlocks / 10, 4, 64)},
     * which yields 12.8 blocks at RD=8, 19.2 at RD=12, 25.6 at RD=16, and 51.2 at RD=32.
     */
    public static final float MIN_PER_VERTEX_RENDER_FOG_SPAN = 12.0f;

    /**
     * Clock safety margin (ms) absorbing any small tick difference between CPU region partitioning
     * and Sodium's per-region {@code System.currentTimeMillis()} push-constant capture.
     */
    static final int SETTLE_CLOCK_MARGIN_MS = 4;

    private static final int SECTIONS_PER_REGION = 256;

    private static RegionFadeState[] regions = new RegionFadeState[64];
    private static int totalNonSettledSections = 0;
    private static volatile float currentFadePeriodInv = 0.0f;
    private static volatile boolean perVertexFogSafe = false;

    private TerrainFadeTracker() {}

    static final class RegionFadeState {
        final int[] times = new int[SECTIONS_PER_REGION];
        final long[] nonSettledMask = new long[4];
        int nonSettledCount;
        int activeFadeOutOrHiddenCount;
        int maxFadeInStartTime = Integer.MIN_VALUE;

        RegionFadeState() {
            Arrays.fill(times, -1);
        }

        int resetAllSettled() {
            int cleared = nonSettledCount;
            if (cleared == 0) {
                return 0;
            }
            Arrays.fill(times, -1);
            nonSettledMask[0] = 0L;
            nonSettledMask[1] = 0L;
            nonSettledMask[2] = 0L;
            nonSettledMask[3] = 0L;
            nonSettledCount = 0;
            activeFadeOutOrHiddenCount = 0;
            maxFadeInStartTime = Integer.MIN_VALUE;
            return cleared;
        }

        int write(int sectionIndex, int time) {
            int old = times[sectionIndex];
            if (old == time) {
                return 0;
            }
            times[sectionIndex] = time;

            int word = sectionIndex >>> 6;
            long bit = 1L << (sectionIndex & 63);
            boolean wasNonSettled = (nonSettledMask[word] & bit) != 0L;
            boolean wasSpecial = isFadeOutOrHidden(old);
            boolean nowSpecial = isFadeOutOrHidden(time);

            if (wasSpecial && !nowSpecial) {
                activeFadeOutOrHiddenCount = Math.max(0, activeFadeOutOrHiddenCount - 1);
            } else if (!wasSpecial && nowSpecial) {
                activeFadeOutOrHiddenCount++;
            }

            int delta = 0;
            if (time == -1) {
                if (wasNonSettled) {
                    nonSettledMask[word] &= ~bit;
                    nonSettledCount = Math.max(0, nonSettledCount - 1);
                    delta = -1;
                }
                if (nonSettledCount == 0) {
                    activeFadeOutOrHiddenCount = 0;
                    maxFadeInStartTime = Integer.MIN_VALUE;
                }
            } else {
                if (!wasNonSettled) {
                    nonSettledMask[word] |= bit;
                    nonSettledCount++;
                    delta = 1;
                }
                if (!nowSpecial && time > maxFadeInStartTime) {
                    maxFadeInStartTime = time;
                }
            }
            return delta;
        }
    }

    private static boolean isFadeOutOrHidden(int chunkFade) {
        return chunkFade < -1 || chunkFade >= SGVK_NOT_YET;
    }

    /**
     * O(1) steady-state check: returns {@code true} iff ZERO tracked sections across all regions
     * are currently fading in, fading out, or awaiting fade ({@code NOT_YET}).
     */
    public static boolean areAllRegionsSettled() {
        return totalNonSettledSections == 0;
    }

    public static void recordWrite(int regionId, int sectionIndex, int time) {
        if (regionId < 0 || sectionIndex < 0 || sectionIndex >= SECTIONS_PER_REGION) {
            return;
        }
        RegionFadeState state = getOrCreateRegion(regionId);
        int delta = state.write(sectionIndex, time);
        if (delta != 0) {
            totalNonSettledSections = Math.max(0, totalNonSettledSections + delta);
        }
    }

    public static void recordRegionClear(int regionId) {
        if (regionId < 0) {
            return;
        }
        RegionFadeState[] arr = regions;
        if (regionId < arr.length) {
            RegionFadeState state = arr[regionId];
            if (state != null) {
                int cleared = state.resetAllSettled();
                if (cleared != 0) {
                    totalNonSettledSections = Math.max(0, totalNonSettledSections - cleared);
                }
            }
        }
    }

    public static void clearAll() {
        RegionFadeState[] arr = regions;
        for (int i = 0; i < arr.length; i++) {
            if (arr[i] != null) {
                arr[i].resetAllSettled();
            }
        }
        totalNonSettledSections = 0;
        currentFadePeriodInv = 0.0f;
        perVertexFogSafe = false;
    }

    public static void recordFadeInSeconds(double fadeSeconds) {
        float inv;
        if (Double.isNaN(fadeSeconds) || fadeSeconds < 0.0) {
            inv = 0.0f;
        } else if (fadeSeconds == 0.0) {
            inv = Float.POSITIVE_INFINITY;
        } else {
            inv = (float) (1.0 / (fadeSeconds * 1000.0));
        }
        boolean prevDisabled = Float.isInfinite(currentFadePeriodInv);
        currentFadePeriodInv = inv;
        boolean nowDisabled = Float.isInfinite(inv);
        if (nowDisabled != prevDisabled && BorealiumShaderOptimizer.isTerrainFogFadeOptEnabled()) {
            BorealiumShaderOptimizer.invalidatePipelines();
        }
    }

    public static void setFadePeriodInv(float fadePeriodInv) {
        currentFadePeriodInv = fadePeriodInv;
    }

    public static float getFadePeriodInv() {
        return currentFadePeriodInv;
    }

    /**
     * Returns {@code true} iff chunk fade-in is explicitly disabled ({@code fadeSeconds == 0.0},
     * encoded as {@code +Infinity} reciprocal).
     */
    public static boolean isFadeDisabled() {
        return Float.isInfinite(currentFadePeriodInv);
    }

    public static boolean isPerVertexFogSafe() {
        return perVertexFogSafe;
    }

    /**
     * Pure fog-safety predicate for optional {@code FOG_MODE=PER_VERTEX}.
     * Auto-disables under underwater, lava, blindness, darkness, powder-snow fog,
     * negative environmental fog start, non-finite parameters, or whenever
     * {@code fogEnd - fogStart < 64} blocks.
     */
    public static boolean isFogRangeSafeForPerVertex(
        float envStart,
        float envEnd,
        float renderStart,
        float renderEnd,
        boolean denseCameraFog
    ) {
        if (denseCameraFog) {
            return false;
        }
        if (!Float.isFinite(envStart) || !Float.isFinite(envEnd)
            || !Float.isFinite(renderStart) || !Float.isFinite(renderEnd)) {
            return false;
        }
        if (envStart < 0.0f || envEnd < MIN_PER_VERTEX_FOG_SPAN || renderEnd < MIN_PER_VERTEX_FOG_SPAN) {
            return false;
        }
        float envSpan = envEnd - envStart;
        float renderSpan = renderEnd - renderStart;
        return envSpan >= MIN_PER_VERTEX_FOG_SPAN && renderSpan >= MIN_PER_VERTEX_RENDER_FOG_SPAN;
    }

    public static boolean updateFogSafety(FogParameters fog, boolean denseCameraFog) {
        boolean safe = fog != null && isFogRangeSafeForPerVertex(
            fog.environmentalStart(),
            fog.environmentalEnd(),
            fog.renderStart(),
            fog.renderEnd(),
            denseCameraFog
        );
        boolean prev = perVertexFogSafe;
        if (safe != prev) {
            perVertexFogSafe = safe;
            if (BorealiumShaderOptimizer.isPerVertexFogOptIn()
                && BorealiumShaderOptimizer.isTerrainFogFadeOptEnabled()) {
                BorealiumShaderOptimizer.invalidatePipelines();
            }
        }
        return safe;
    }

    public static void setPerVertexFogSafeForTesting(boolean safe) {
        perVertexFogSafe = safe;
    }

    /**
     * Returns {@code true} iff a section with {@code chunkFade} is guaranteed 100% opaque
     * ({@code fadeVal == 1.0}, 0 Bayer pixels discarded) at {@code currentTime} and can be
     * routed to the discard-free {@code NO_FADE} pipeline with zero visual popping.
     */
    public static boolean isSectionSettled(int chunkFade, int currentTime, float fadePeriodInv) {
        if (chunkFade == -1) {
            return true;
        }
        if (chunkFade < -1 || chunkFade >= SGVK_NOT_YET) {
            // Active/completed fade-out (< -1) or hidden SGVulkanite NOT_YET sentinel (>= 1073741823):
            // NEVER draw with NO_FADE or invisible/fading-out chunks would pop back opaque.
            return false;
        }
        if (Float.isNaN(fadePeriodInv) || fadePeriodInv <= 0.0f) {
            return false;
        }
        if (Float.isInfinite(fadePeriodInv)) {
            return currentTime >= chunkFade;
        }
        long elapsed = (long) currentTime - (long) chunkFade - SETTLE_CLOCK_MARGIN_MS;
        if (elapsed < 0L) {
            return false;
        }
        return ((float) elapsed) * fadePeriodInv >= 1.0f;
    }

    /**
     * Fast region-wide settled check (used when no per-section {@link ChunkRenderList} is supplied).
     */
    public static boolean isRegionSettled(int regionId, int currentTime, float fadePeriodInv) {
        if (regionId < 0) {
            return false;
        }
        RegionFadeState[] arr = regions;
        if (regionId >= arr.length) {
            // Fresh region initialized to -1 in UniformBufferManager
            return true;
        }
        RegionFadeState state = arr[regionId];
        if (state == null || state.nonSettledCount == 0) {
            return true;
        }
        if (state.activeFadeOutOrHiddenCount == 0) {
            if (state.maxFadeInStartTime == Integer.MIN_VALUE
                || isSectionSettled(state.maxFadeInStartTime, currentTime, fadePeriodInv)) {
                // Every fade-in in this region has completed: promote region to O(1) settled state.
                clearCompletedFadeIns(state, currentTime, fadePeriodInv);
                if (state.nonSettledCount == 0) {
                    return true;
                }
            } else {
                return false;
            }
        }
        // Scan set bits in nonSettledMask
        for (int w = 0; w < 4; w++) {
            long bits = state.nonSettledMask[w];
            while (bits != 0L) {
                int tz = Long.numberOfTrailingZeros(bits);
                int idx = (w << 6) + tz;
                if (!isSectionSettled(state.times[idx], currentTime, fadePeriodInv)) {
                    return false;
                }
                bits &= bits - 1L;
            }
        }
        return true;
    }

    /**
     * Exact visible-section settled check for a region's {@link ChunkRenderList}.
     *
     * <p>Runs in O(1) for steady-state regions ({@code nonSettledCount == 0} or all fade-ins complete).
     * When a region contains a hidden ({@code NOT_YET}) or fade-out ({@code < -1}) slot, checks only
     * sections actually visible in {@code renderList} so an unloaded neighbor section can never
     * permanently keep a settled region out of the {@code NO_FADE} HSR path.</p>
     */
    public static boolean isRenderListSettled(
        int regionId,
        ChunkRenderList renderList,
        int currentTime,
        float fadePeriodInv
    ) {
        if (regionId < 0) {
            return false;
        }
        RegionFadeState[] arr = regions;
        if (regionId >= arr.length) {
            return true;
        }
        RegionFadeState state = arr[regionId];
        if (state == null || state.nonSettledCount == 0) {
            return true;
        }
        if (state.activeFadeOutOrHiddenCount == 0
            && (state.maxFadeInStartTime == Integer.MIN_VALUE
                || isSectionSettled(state.maxFadeInStartTime, currentTime, fadePeriodInv))) {
            clearCompletedFadeIns(state, currentTime, fadePeriodInv);
            if (state.nonSettledCount == 0) {
                return true;
            }
        }
        if (renderList == null) {
            return isRegionSettled(regionId, currentTime, fadePeriodInv);
        }
        ByteIterator it = renderList.sectionsWithGeometryIterator(false);
        if (it == null) {
            return true;
        }
        int[] times = state.times;
        while (it.hasNext()) {
            int sectionIdx = it.nextByteAsInt();
            if (!isSectionSettled(times[sectionIdx], currentTime, fadePeriodInv)) {
                return false;
            }
        }
        return true;
    }

    private static void clearCompletedFadeIns(RegionFadeState state, int currentTime, float fadePeriodInv) {
        int[] times = state.times;
        int remainingMax = Integer.MIN_VALUE;
        int cleared = 0;
        for (int w = 0; w < 4; w++) {
            long bits = state.nonSettledMask[w];
            while (bits != 0L) {
                int tz = Long.numberOfTrailingZeros(bits);
                long maskBit = 1L << tz;
                int idx = (w << 6) + tz;
                int t = times[idx];
                if (t == -1 || (!isFadeOutOrHidden(t) && isSectionSettled(t, currentTime, fadePeriodInv))) {
                    times[idx] = -1;
                    state.nonSettledMask[w] &= ~maskBit;
                    state.nonSettledCount = Math.max(0, state.nonSettledCount - 1);
                    cleared++;
                } else if (!isFadeOutOrHidden(t) && t > remainingMax) {
                    remainingMax = t;
                }
                bits &= bits - 1L;
            }
        }
        if (cleared != 0) {
            totalNonSettledSections = Math.max(0, totalNonSettledSections - cleared);
        }
        state.maxFadeInStartTime = remainingMax;
    }

    private static RegionFadeState getOrCreateRegion(int regionId) {
        RegionFadeState[] arr = regions;
        if (regionId >= arr.length) {
            int newLen = Math.max(regionId + 1, arr.length * 2);
            arr = Arrays.copyOf(arr, newLen);
            regions = arr;
        }
        RegionFadeState state = arr[regionId];
        if (state == null) {
            state = new RegionFadeState();
            arr[regionId] = state;
        }
        return state;
    }

    // --- Pure reference formulas for unit verification (exact GLSL counterparts) ---

    public static float computeVertexFadeVal(int chunkFade, int currentTime, float fadePeriodInv) {
        if (chunkFade == -1) {
            return 1.0f;
        }
        if (chunkFade < -1) {
            int elapsed = currentTime - (-chunkFade - 2);
            if (elapsed <= 0) {
                return 1.0f;
            }
            return 1.0f - clamp01(((float) elapsed) * fadePeriodInv);
        }
        int elapsed = currentTime - chunkFade;
        if (elapsed < 0) {
            return 0.0f;
        }
        if (elapsed == 0) {
            return fadePeriodInv > 1e10f ? 1.0f : 0.0f;
        }
        return clamp01(((float) elapsed) * fadePeriodInv);
    }

    public static int computeBayerMatrixValue(int fragX, int fragY) {
        int px = fragX & 3;
        int py = fragY & 3;
        int v = px ^ py;
        return ((v & 1) << 3) | ((py & 1) << 2) | (v & 2) | ((py & 2) >> 1);
    }

    /** Exact SGVulkanite fragment Bayer discard formula. */
    public static boolean sgVulkaniteBayerDiscard(float fadeVal, int fragX, int fragY) {
        int bayer = computeBayerMatrixValue(fragX, fragY);
        return fadeVal < 1.0f && (((float) bayer + 0.5f) / 16.0f) >= fadeVal;
    }

    /** Exact Borealium Track 2 V3 integer Bayer threshold + fragment discard formula. */
    public static int computeV3BayerThreshold(float fadeVal) {
        float fmaVal = Math.fma(fadeVal, 16.0f, -0.5f);
        float c = (float) Math.ceil(fmaVal);
        if (c < 0.0f) c = 0.0f;
        if (c > 16.0f) c = 16.0f;
        return (int) c;
    }

    public static boolean v3BayerDiscard(float fadeVal, int fragX, int fragY) {
        int thresh = computeV3BayerThreshold(fadeVal);
        if (thresh >= 16) {
            return false;
        }
        return computeBayerMatrixValue(fragX, fragY) >= thresh;
    }

    /** Exact Borealium Track 2 V3 branchless zero-NaN linear fog formula. */
    public static float computeBranchlessLinearFog(float vertexDistance, float fogStart, float fogEnd) {
        float span = fogEnd - fogStart;
        float invSpan = (span > 1e-6f) ? (1.0f / span) : 1e30f;
        return clamp01((vertexDistance - fogStart) * invSpan);
    }

    private static float clamp01(float v) {
        if (v <= 0.0f) return 0.0f;
        if (v >= 1.0f) return 1.0f;
        return v;
    }
}
