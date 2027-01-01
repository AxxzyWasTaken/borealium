package org.aurora.borealium.renderopt;

import net.minecraft.client.gui.navigation.ScreenRectangle;

import java.util.Arrays;
import java.util.List;

/**
 * Coarse 32x32 physical-pixel occupied-tile bitset and greedy 2D disjoint rectangle merger for
 * Gnetum's cached HUD FBOs.
 *
 * <p>32x32 physical pixels aligns with Apple AGX TBDR hardware tile granularity ({@code 108x67 =
 * 7,236} tiles = {@code 114} {@code long} words = {@code 912} bytes at {@code 3428x2124}). All
 * rasterized primitives are conservatively expanded by at least {@link #DEFAULT_PAD_PX} physical
 * pixels before clamping and snapping outward to tile boundaries so zero HUD pixels can ever be
 * clipped, while disjoint greedy merging guarantees zero overlapping quads (zero double-blending).</p>
 */
public final class GnetumTileGrid {
    /** Physical pixel edge length of each tile (matches Apple AGX 32x32 TBDR tile size). */
    public static final int TILE_SIZE_PX = 32;
    /** Minimum conservative guard band in physical pixels around every rasterized primitive. */
    public static final int DEFAULT_PAD_PX = 2;
    /** Coverage cutoff above which compositing falls back to Gnetum's original full-screen pass. */
    public static final float DEFAULT_MAX_OCCUPANCY_RATIO = 0.55f;
    /**
     * Upper bound on emitted merged quads per composite draw. If fragmented occupancy exceeds this
     * cap, the grid collapses to a single tight bounding quad when that tight AABB stays within
     * {@link #DEFAULT_MAX_OCCUPANCY_RATIO}, or otherwise signals full-screen fallback.
     */
    public static final int MAX_MERGED_QUADS = 64;

    private static final PixelRect[] EMPTY_RECTS = new PixelRect[0];

    /**
     * Exact integer physical-pixel rectangle {@code [x0, x1) x [y0, y1)} within an FBO.
     */
    public record PixelRect(int x0, int y0, int x1, int y1) {
        public float u0(int fbWidth) {
            return (float) x0 / (float) fbWidth;
        }

        public float u1(int fbWidth) {
            return (float) x1 / (float) fbWidth;
        }

        public float v0(int fbHeight) {
            return 1.0f - (float) y0 / (float) fbHeight;
        }

        public float v1(int fbHeight) {
            return 1.0f - (float) y1 / (float) fbHeight;
        }

        public float guiX0(int fbWidth, float orthoWidth) {
            return u0(fbWidth) * orthoWidth;
        }

        public float guiX1(int fbWidth, float orthoWidth) {
            return u1(fbWidth) * orthoWidth;
        }

        public float guiY0(int fbHeight, float orthoHeight) {
            return ((float) y0 / (float) fbHeight) * orthoHeight;
        }

        public float guiY1(int fbHeight, float orthoHeight) {
            return ((float) y1 / (float) fbHeight) * orthoHeight;
        }

        public long pixelArea() {
            return (long) (x1 - x0) * (long) (y1 - y0);
        }
    }

    private int fbWidth;
    private int fbHeight;
    private int cols;
    private int rows;
    private int totalTiles;
    private int wordCount;
    private long[] words = new long[0];
    private long[] scratchWords = new long[0];
    private int occupiedTiles;

    private boolean rectsDirty = true;
    private PixelRect[] cachedRects = EMPTY_RECTS;
    private int mergedRectCount;
    private long mergedPixelArea;
    private boolean collapsedToTightAabb;
    private boolean collapsedExceedsCutoff;

    private int[] tmpX0 = new int[MAX_MERGED_QUADS];
    private int[] tmpY0 = new int[MAX_MERGED_QUADS];
    private int[] tmpX1 = new int[MAX_MERGED_QUADS];
    private int[] tmpY1 = new int[MAX_MERGED_QUADS];

    /**
     * Resets the grid to completely empty for the given physical framebuffer dimensions.
     */
    public void reset(int width, int height) {
        if (width <= 0 || height <= 0) {
            this.fbWidth = 0;
            this.fbHeight = 0;
            this.cols = 0;
            this.rows = 0;
            this.totalTiles = 0;
            this.wordCount = 0;
            this.occupiedTiles = 0;
            this.rectsDirty = false;
            this.cachedRects = EMPTY_RECTS;
            this.mergedRectCount = 0;
            this.mergedPixelArea = 0L;
            this.collapsedToTightAabb = false;
            this.collapsedExceedsCutoff = false;
            return;
        }

        int newCols = (width + TILE_SIZE_PX - 1) / TILE_SIZE_PX;
        int newRows = (height + TILE_SIZE_PX - 1) / TILE_SIZE_PX;
        int newTotal = newCols * newRows;
        int neededWords = (newTotal + 63) >>> 6;

        this.fbWidth = width;
        this.fbHeight = height;
        this.cols = newCols;
        this.rows = newRows;
        this.totalTiles = newTotal;
        this.wordCount = neededWords;

        if (this.words.length < neededWords) {
            this.words = new long[neededWords];
            this.scratchWords = new long[neededWords];
        } else {
            Arrays.fill(this.words, 0, neededWords, 0L);
        }

        this.occupiedTiles = 0;
        this.rectsDirty = true;
        this.cachedRects = EMPTY_RECTS;
        this.mergedRectCount = 0;
        this.mergedPixelArea = 0L;
        this.collapsedToTightAabb = false;
        this.collapsedExceedsCutoff = false;
    }

    public int fbWidth() {
        return fbWidth;
    }

    public int fbHeight() {
        return fbHeight;
    }

    public int cols() {
        return cols;
    }

    public int rows() {
        return rows;
    }

    public int totalTileCount() {
        return totalTiles;
    }

    public int occupiedTileCount() {
        return occupiedTiles;
    }

    public boolean isEmpty() {
        return occupiedTiles == 0;
    }

    /**
     * Returns whether tile {@code (col, row)} is marked occupied.
     */
    public boolean isTileOccupied(int col, int row) {
        if (col < 0 || col >= cols || row < 0 || row >= rows) {
            return false;
        }
        int bit = row * cols + col;
        return (words[bit >>> 6] & (1L << (bit & 63))) != 0L;
    }

    /**
     * Marks an integer physical-pixel rectangle {@code [px0, px1) x [py0, py1)} expanded by at
     * least {@link #DEFAULT_PAD_PX} physical pixels on each side.
     */
    public void markPixelRect(int px0, int py0, int px1, int py1, int padPx) {
        if (fbWidth <= 0 || fbHeight <= 0) {
            return;
        }
        int minX = Math.min(px0, px1);
        int maxX = Math.max(px0, px1);
        int minY = Math.min(py0, py1);
        int maxY = Math.max(py0, py1);

        int pad = Math.max(padPx, DEFAULT_PAD_PX);
        int x0 = Math.max(0, minX - pad);
        int y0 = Math.max(0, minY - pad);
        int x1 = Math.min(fbWidth, maxX + pad);
        int y1 = Math.min(fbHeight, maxY + pad);
        if (x0 >= x1 || y0 >= y1) {
            return;
        }

        int c0 = x0 / TILE_SIZE_PX;
        int c1 = (x1 - 1) / TILE_SIZE_PX;
        int r0 = y0 / TILE_SIZE_PX;
        int r1 = (y1 - 1) / TILE_SIZE_PX;
        markTileRange(c0, r0, c1, r1);
    }

    /**
     * Converts a GUI-space bounding box into physical pixels, applies conservative padding and
     * optional scissor intersection, and marks all intersecting tiles.
     *
     * @return {@code true} if coordinates and scales were finite and processed cleanly;
     *         {@code false} if any input was non-finite or invalid (caller must fall back to full-screen).
     */
    public boolean markGuiRect(
            float minGx,
            float minGy,
            float maxGx,
            float maxGy,
            float scaleX,
            float scaleY,
            ScreenRectangle scissor,
            int padPx) {
        if (!Float.isFinite(minGx) || !Float.isFinite(minGy)
                || !Float.isFinite(maxGx) || !Float.isFinite(maxGy)
                || !Float.isFinite(scaleX) || !Float.isFinite(scaleY)
                || scaleX <= 0.0f || scaleY <= 0.0f) {
            return false;
        }
        if (fbWidth <= 0 || fbHeight <= 0) {
            return false;
        }

        int pad = Math.max(padPx, DEFAULT_PAD_PX);
        double dMinX = Math.floor(Math.min(minGx, maxGx) * (double) scaleX) - pad;
        double dMaxX = Math.ceil(Math.max(minGx, maxGx) * (double) scaleX) + pad;
        double dMinY = Math.floor(Math.min(minGy, maxGy) * (double) scaleY) - pad;
        double dMaxY = Math.ceil(Math.max(minGy, maxGy) * (double) scaleY) + pad;

        if (scissor != null) {
            if (scissor.width() <= 0 || scissor.height() <= 0) {
                return true;
            }
            double scMinX = Math.floor(scissor.left() * (double) scaleX) - pad;
            double scMaxX = Math.ceil(scissor.right() * (double) scaleX) + pad;
            double scMinY = Math.floor(scissor.top() * (double) scaleY) - pad;
            double scMaxY = Math.ceil(scissor.bottom() * (double) scaleY) + pad;
            dMinX = Math.max(dMinX, scMinX);
            dMaxX = Math.min(dMaxX, scMaxX);
            dMinY = Math.max(dMinY, scMinY);
            dMaxY = Math.min(dMaxY, scMaxY);
        }

        int x0 = clampToIntRange(dMinX, 0, fbWidth);
        int x1 = clampToIntRange(dMaxX, 0, fbWidth);
        int y0 = clampToIntRange(dMinY, 0, fbHeight);
        int y1 = clampToIntRange(dMaxY, 0, fbHeight);
        if (x0 >= x1 || y0 >= y1) {
            return true;
        }

        int c0 = x0 / TILE_SIZE_PX;
        int c1 = (x1 - 1) / TILE_SIZE_PX;
        int r0 = y0 / TILE_SIZE_PX;
        int r1 = (y1 - 1) / TILE_SIZE_PX;
        markTileRange(c0, r0, c1, r1);
        return true;
    }

    /**
     * Bitwise-ORs all occupied tiles from {@code other} into this grid (for multi-pass union).
     *
     * @return {@code true} if dimensions matched and union succeeded; {@code false} on dimension mismatch.
     */
    public boolean unionFrom(GnetumTileGrid other) {
        if (other == null || other.fbWidth != this.fbWidth || other.fbHeight != this.fbHeight) {
            return false;
        }
        int count = 0;
        boolean changed = false;
        for (int i = 0; i < wordCount; i++) {
            long before = this.words[i];
            long after = before | other.words[i];
            if (after != before) {
                this.words[i] = after;
                changed = true;
            }
            count += Long.bitCount(after);
        }
        this.occupiedTiles = count;
        if (changed) {
            this.rectsDirty = true;
        }
        return true;
    }

    private void markTileRange(int c0, int r0, int c1, int r1) {
        int clampedC0 = Math.max(0, c0);
        int clampedC1 = Math.min(cols - 1, c1);
        int clampedR0 = Math.max(0, r0);
        int clampedR1 = Math.min(rows - 1, r1);
        if (clampedC0 > clampedC1 || clampedR0 > clampedR1) {
            return;
        }

        int added = 0;
        for (int r = clampedR0; r <= clampedR1; r++) {
            int rowBase = r * cols;
            int bitStart = rowBase + clampedC0;
            int bitEnd = rowBase + clampedC1;
            int wStart = bitStart >>> 6;
            int wEnd = bitEnd >>> 6;

            if (wStart == wEnd) {
                long mask = rangeMask(bitStart & 63, bitEnd & 63);
                long before = words[wStart];
                long after = before | mask;
                if (after != before) {
                    words[wStart] = after;
                    added += Long.bitCount(after ^ before);
                }
            } else {
                long firstMask = ~0L << (bitStart & 63);
                long beforeFirst = words[wStart];
                long afterFirst = beforeFirst | firstMask;
                if (afterFirst != beforeFirst) {
                    words[wStart] = afterFirst;
                    added += Long.bitCount(afterFirst ^ beforeFirst);
                }
                for (int w = wStart + 1; w < wEnd; w++) {
                    long before = words[w];
                    if (before != ~0L) {
                        words[w] = ~0L;
                        added += 64 - Long.bitCount(before);
                    }
                }
                long lastMask = ~0L >>> (63 - (bitEnd & 63));
                long beforeLast = words[wEnd];
                long afterLast = beforeLast | lastMask;
                if (afterLast != beforeLast) {
                    words[wEnd] = afterLast;
                    added += Long.bitCount(afterLast ^ beforeLast);
                }
            }
        }

        if (added > 0) {
            occupiedTiles += added;
            rectsDirty = true;
        }
    }

    /**
     * Tile occupancy fraction in {@code [0, 1]}.
     */
    public float tileOccupancyRatio() {
        if (totalTiles <= 0) {
            return 1.0f;
        }
        return (float) occupiedTiles / (float) totalTiles;
    }

    /**
     * Exact merged-quad pixel coverage fraction in {@code [0, 1]}.
     */
    public float mergedPixelCoverageRatio() {
        long totalPixels = (long) fbWidth * (long) fbHeight;
        if (totalPixels <= 0L) {
            return 1.0f;
        }
        ensureMergedRects();
        return (float) ((double) mergedPixelArea / (double) totalPixels);
    }

    public boolean wasCollapsedToTightAabb() {
        ensureMergedRects();
        return collapsedToTightAabb;
    }

    /**
     * Returns {@code true} if occupied coverage exceeds {@code maxOccupancyRatio} (either raw tile
     * occupancy or tight-AABB collapse after exceeding {@link #MAX_MERGED_QUADS}).
     */
    public boolean exceedsFallbackThreshold(float maxOccupancyRatio) {
        if (totalTiles <= 0 || occupiedTiles <= 0) {
            return false;
        }
        if (tileOccupancyRatio() > maxOccupancyRatio) {
            return true;
        }
        ensureMergedRects();
        if (collapsedExceedsCutoff) {
            return true;
        }
        return mergedPixelCoverageRatio() > maxOccupancyRatio;
    }

    /**
     * Returns the cached array of disjoint merged pixel rectangles covering 100% of occupied tiles.
     * Recomputed only when the tile bitset changes.
     */
    public PixelRect[] getMergedRects() {
        ensureMergedRects();
        return cachedRects;
    }

    public int mergedRectCount() {
        ensureMergedRects();
        return mergedRectCount;
    }

    public long mergedPixelArea() {
        ensureMergedRects();
        return mergedPixelArea;
    }

    public List<PixelRect> mergedRectsList() {
        return List.of(getMergedRects());
    }

    private void ensureMergedRects() {
        if (!rectsDirty) {
            return;
        }
        rectsDirty = false;
        collapsedToTightAabb = false;
        collapsedExceedsCutoff = false;

        if (occupiedTiles <= 0 || fbWidth <= 0 || fbHeight <= 0) {
            cachedRects = EMPTY_RECTS;
            mergedRectCount = 0;
            mergedPixelArea = 0L;
            return;
        }

        System.arraycopy(words, 0, scratchWords, 0, wordCount);
        int count = 0;
        long totalArea = 0L;
        boolean overflowed = false;

        for (int r = 0; r < rows && !overflowed; r++) {
            int c = 0;
            while (c < cols) {
                if (!getScratchBit(c, r)) {
                    c++;
                    continue;
                }
                int c0 = c;
                while (c < cols && getScratchBit(c, r)) {
                    c++;
                }
                int c1 = c;

                int r1 = r + 1;
                while (r1 < rows && isScratchRowSegmentFull(c0, c1, r1)) {
                    r1++;
                }

                for (int rr = r; rr < r1; rr++) {
                    clearScratchRowSegment(c0, c1, rr);
                }

                int px0 = c0 * TILE_SIZE_PX;
                int py0 = r * TILE_SIZE_PX;
                int px1 = Math.min(c1 * TILE_SIZE_PX, fbWidth);
                int py1 = Math.min(r1 * TILE_SIZE_PX, fbHeight);

                if (count >= MAX_MERGED_QUADS) {
                    overflowed = true;
                    break;
                }
                tmpX0[count] = px0;
                tmpY0[count] = py0;
                tmpX1[count] = px1;
                tmpY1[count] = py1;
                totalArea += (long) (px1 - px0) * (long) (py1 - py0);
                count++;
            }
        }

        if (overflowed) {
            collapseToTightAabb();
            return;
        }

        PixelRect[] out = new PixelRect[count];
        for (int i = 0; i < count; i++) {
            out[i] = new PixelRect(tmpX0[i], tmpY0[i], tmpX1[i], tmpY1[i]);
        }
        cachedRects = out;
        mergedRectCount = count;
        mergedPixelArea = totalArea;
    }

    private void collapseToTightAabb() {
        int minC = cols;
        int maxC = -1;
        int minR = rows;
        int maxR = -1;
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                if (isTileOccupied(c, r)) {
                    if (c < minC) {
                        minC = c;
                    }
                    if (c > maxC) {
                        maxC = c;
                    }
                    if (r < minR) {
                        minR = r;
                    }
                    if (r > maxR) {
                        maxR = r;
                    }
                }
            }
        }
        if (maxC < minC || maxR < minR) {
            cachedRects = EMPTY_RECTS;
            mergedRectCount = 0;
            mergedPixelArea = 0L;
            return;
        }
        int px0 = minC * TILE_SIZE_PX;
        int py0 = minR * TILE_SIZE_PX;
        int px1 = Math.min((maxC + 1) * TILE_SIZE_PX, fbWidth);
        int py1 = Math.min((maxR + 1) * TILE_SIZE_PX, fbHeight);
        PixelRect tight = new PixelRect(px0, py0, px1, py1);
        long area = tight.pixelArea();
        long totalPixels = (long) fbWidth * (long) fbHeight;

        collapsedToTightAabb = true;
        cachedRects = new PixelRect[]{tight};
        mergedRectCount = 1;
        mergedPixelArea = area;
        collapsedExceedsCutoff = totalPixels <= 0L
                || ((double) area / (double) totalPixels) > DEFAULT_MAX_OCCUPANCY_RATIO;
    }

    private boolean getScratchBit(int col, int row) {
        int bit = row * cols + col;
        return (scratchWords[bit >>> 6] & (1L << (bit & 63))) != 0L;
    }

    private boolean isScratchRowSegmentFull(int c0, int c1, int row) {
        int rowBase = row * cols;
        int bitStart = rowBase + c0;
        int bitEnd = rowBase + c1 - 1;
        int wStart = bitStart >>> 6;
        int wEnd = bitEnd >>> 6;

        if (wStart == wEnd) {
            long mask = rangeMask(bitStart & 63, bitEnd & 63);
            return (scratchWords[wStart] & mask) == mask;
        }
        long firstMask = ~0L << (bitStart & 63);
        if ((scratchWords[wStart] & firstMask) != firstMask) {
            return false;
        }
        for (int w = wStart + 1; w < wEnd; w++) {
            if (scratchWords[w] != ~0L) {
                return false;
            }
        }
        long lastMask = ~0L >>> (63 - (bitEnd & 63));
        return (scratchWords[wEnd] & lastMask) == lastMask;
    }

    private void clearScratchRowSegment(int c0, int c1, int row) {
        int rowBase = row * cols;
        int bitStart = rowBase + c0;
        int bitEnd = rowBase + c1 - 1;
        int wStart = bitStart >>> 6;
        int wEnd = bitEnd >>> 6;

        if (wStart == wEnd) {
            scratchWords[wStart] &= ~rangeMask(bitStart & 63, bitEnd & 63);
            return;
        }
        scratchWords[wStart] &= ~(~0L << (bitStart & 63));
        for (int w = wStart + 1; w < wEnd; w++) {
            scratchWords[w] = 0L;
        }
        scratchWords[wEnd] &= ~(~0L >>> (63 - (bitEnd & 63)));
    }

    private static long rangeMask(int startBit, int endBit) {
        int len = endBit - startBit + 1;
        if (len >= 64) {
            return ~0L;
        }
        return ((1L << len) - 1L) << startBit;
    }

    private static int clampToIntRange(double value, int min, int max) {
        if (value <= min) {
            return min;
        }
        if (value >= max) {
            return max;
        }
        return (int) value;
    }
}
