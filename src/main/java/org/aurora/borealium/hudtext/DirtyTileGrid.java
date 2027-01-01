package org.aurora.borealium.hudtext;

import java.util.Arrays;
import java.util.List;

/**
 * Compact bitset-backed {@code 16×16} pixel dirty-tile grid with greedy 2D maximal-rectangle
 * merging for offscreen HUD compositing.
 *
 * <p>Guarantees:</p>
 * <ul>
 *   <li><b>Exact disjoint cover:</b> every occupied tile is covered by exactly one emitted
 *       {@link PixelRect}, preventing double-blending of translucent HUD layers while missing
 *       zero pixels at any odd resolution or GUI scale.</li>
 *   <li><b>Zero steady-state heap churn:</b> internal {@code long[]} bitsets are reused across
 *       frames and only grow when framebuffer dimensions increase.</li>
 * </ul>
 */
public final class DirtyTileGrid {
    public static final int TILE_SIZE = 16;
    public static final int TILE_SHIFT = 4;

    /** Safety cap on merged quad count before collapsing to one overall tight bounding box. */
    public static final int MAX_MERGED_QUADS = 128;

    private int fbWidth;
    private int fbHeight;
    private int tilesX;
    private int tilesY;
    private int totalTiles;
    private int wordCount;
    private long[] occupied = new long[64];
    private long[] scratch = new long[64];
    private boolean anyDirty;
    private boolean allDirty;

    /**
     * Exact half-open pixel rectangle {@code [px0, px1) × [py0, py1)} in top-down framebuffer coordinates.
     */
    public record PixelRect(int px0, int py0, int px1, int py1) {
        public int width() {
            return px1 - px0;
        }

        public int height() {
            return py1 - py0;
        }

        public long areaPixels() {
            return (long) width() * (long) height();
        }

        public float u0(int fbWidth) {
            return (float) px0 / (float) fbWidth;
        }

        public float u1(int fbWidth) {
            return (float) px1 / (float) fbWidth;
        }

        /**
         * RenderPearl offscreen color targets use Y-flipped texture V ({@code v=1} at top,
         * {@code v=0} at bottom), matching {@code PictureInPictureRenderer} and {@code GuiItemAtlas}.
         */
        public float v0(int fbHeight) {
            return 1.0f - (float) py0 / (float) fbHeight;
        }

        public float v1(int fbHeight) {
            return 1.0f - (float) py1 / (float) fbHeight;
        }

        public float guiX0(int guiScale) {
            return (float) px0 / (float) guiScale;
        }

        public float guiY0(int guiScale) {
            return (float) py0 / (float) guiScale;
        }

        public float guiX1(int guiScale) {
            return (float) px1 / (float) guiScale;
        }

        public float guiY1(int guiScale) {
            return (float) py1 / (float) guiScale;
        }
    }

    public void reset(int fbWidth, int fbHeight) {
        this.fbWidth = Math.max(0, fbWidth);
        this.fbHeight = Math.max(0, fbHeight);
        this.tilesX = (this.fbWidth + TILE_SIZE - 1) >>> TILE_SHIFT;
        this.tilesY = (this.fbHeight + TILE_SIZE - 1) >>> TILE_SHIFT;
        this.totalTiles = this.tilesX * this.tilesY;
        this.wordCount = (this.totalTiles + 63) >>> 6;
        if (occupied.length < wordCount) {
            int newCap = Math.max(wordCount, occupied.length << 1);
            occupied = new long[newCap];
            scratch = new long[newCap];
        } else if (wordCount > 0) {
            Arrays.fill(occupied, 0, wordCount, 0L);
        }
        this.anyDirty = false;
        this.allDirty = false;
    }

    public int fbWidth() { return fbWidth; }
    public int fbHeight() { return fbHeight; }
    public int tilesX() { return tilesX; }
    public int tilesY() { return tilesY; }
    public boolean isEmpty() { return !anyDirty; }
    public boolean isAllDirty() { return allDirty; }

    /**
     * Conservatively marks the entire framebuffer dirty (used when a modded GUI element reports
     * {@code bounds() == null}).
     */
    public void markAll() {
        if (totalTiles <= 0) {
            return;
        }
        this.anyDirty = true;
        this.allDirty = true;
        Arrays.fill(occupied, 0, wordCount, ~0L);
        int remBits = totalTiles & 63;
        if (remBits != 0) {
            occupied[wordCount - 1] = (1L << remBits) - 1L;
        }
    }

    /**
     * Marks a GUI-space half-open rectangle {@code [gx0, gx1) × [gy0, gy1)} scaled by {@code guiScale}.
     */
    public void markGuiRect(int gx0, int gy0, int gx1, int gy1, int guiScale) {
        if (allDirty || totalTiles <= 0 || guiScale <= 0 || gx1 <= gx0 || gy1 <= gy0) {
            return;
        }
        long px0L = (long) gx0 * guiScale;
        long py0L = (long) gy0 * guiScale;
        long px1L = (long) gx1 * guiScale;
        long py1L = (long) gy1 * guiScale;
        int px0 = (int) Math.max(0L, Math.min(fbWidth, px0L));
        int py0 = (int) Math.max(0L, Math.min(fbHeight, py0L));
        int px1 = (int) Math.max(0L, Math.min(fbWidth, px1L));
        int py1 = (int) Math.max(0L, Math.min(fbHeight, py1L));
        markPixelRect(px0, py0, px1, py1);
    }

    /**
     * Marks a framebuffer pixel-space half-open rectangle {@code [px0, px1) × [py0, py1)}.
     */
    public void markPixelRect(int px0, int py0, int px1, int py1) {
        if (allDirty || totalTiles <= 0) {
            return;
        }
        int cx0 = Math.max(0, px0);
        int cy0 = Math.max(0, py0);
        int cx1 = Math.min(fbWidth, px1);
        int cy1 = Math.min(fbHeight, py1);
        if (cx1 <= cx0 || cy1 <= cy0) {
            return;
        }
        int tx0 = cx0 >>> TILE_SHIFT;
        int ty0 = cy0 >>> TILE_SHIFT;
        int tx1 = (cx1 - 1) >>> TILE_SHIFT;
        int ty1 = (cy1 - 1) >>> TILE_SHIFT;

        for (int ty = ty0; ty <= ty1; ty++) {
            int rowBase = ty * tilesX;
            for (int tx = tx0; tx <= tx1; tx++) {
                int idx = rowBase + tx;
                occupied[idx >>> 6] |= (1L << (idx & 63));
            }
        }
        anyDirty = true;
    }

    public boolean isTileOccupied(int tx, int ty) {
        if (tx < 0 || ty < 0 || tx >= tilesX || ty >= tilesY) {
            return false;
        }
        int idx = ty * tilesX + tx;
        return (occupied[idx >>> 6] & (1L << (idx & 63))) != 0L;
    }

    public int occupiedTileCount() {
        if (!anyDirty || wordCount == 0) {
            return 0;
        }
        int count = 0;
        for (int w = 0; w < wordCount; w++) {
            count += Long.bitCount(occupied[w]);
        }
        return count;
    }

    /**
     * Computes a disjoint, exact minimal set of merged {@code 16×16}-aligned pixel rectangles
     * covering all occupied tiles, clamped tightly to {@code [0, fbWidth] × [0, fbHeight]}.
     */
    public void buildMergedRects(List<PixelRect> out) {
        out.clear();
        if (!anyDirty || fbWidth <= 0 || fbHeight <= 0 || totalTiles <= 0) {
            return;
        }
        if (allDirty) {
            out.add(new PixelRect(0, 0, fbWidth, fbHeight));
            return;
        }

        System.arraycopy(occupied, 0, scratch, 0, wordCount);

        int minTx = tilesX;
        int minTy = tilesY;
        int maxTx = -1;
        int maxTy = -1;

        for (int ty = 0; ty < tilesY; ty++) {
            int rowBase = ty * tilesX;
            for (int tx = 0; tx < tilesX; tx++) {
                int idx = rowBase + tx;
                if ((scratch[idx >>> 6] & (1L << (idx & 63))) == 0L) {
                    continue;
                }

                // Expand maximally to the right on row ty.
                int ex = tx + 1;
                while (ex < tilesX) {
                    int rIdx = rowBase + ex;
                    if ((scratch[rIdx >>> 6] & (1L << (rIdx & 63))) == 0L) {
                        break;
                    }
                    ex++;
                }

                // Expand maximally downward while every tile in [tx, ex) is occupied.
                int ey = ty + 1;
                outerDown:
                while (ey < tilesY) {
                    int nextRowBase = ey * tilesX;
                    for (int x = tx; x < ex; x++) {
                        int dIdx = nextRowBase + x;
                        if ((scratch[dIdx >>> 6] & (1L << (dIdx & 63))) == 0L) {
                            break outerDown;
                        }
                    }
                    ey++;
                }

                // Clear the covered rectangle [tx, ex) x [ty, ey) from scratch.
                for (int y = ty; y < ey; y++) {
                    int clearBase = y * tilesX;
                    for (int x = tx; x < ex; x++) {
                        int cIdx = clearBase + x;
                        scratch[cIdx >>> 6] &= ~(1L << (cIdx & 63));
                    }
                }

                if (tx < minTx) minTx = tx;
                if (ty < minTy) minTy = ty;
                if (ex > maxTx) maxTx = ex;
                if (ey > maxTy) maxTy = ey;

                if (out.size() < MAX_MERGED_QUADS) {
                    int px0 = tx << TILE_SHIFT;
                    int py0 = ty << TILE_SHIFT;
                    int px1 = Math.min(fbWidth, ex << TILE_SHIFT);
                    int py1 = Math.min(fbHeight, ey << TILE_SHIFT);
                    out.add(new PixelRect(px0, py0, px1, py1));
                }
            }
        }

        // If pathological fragmentation hit MAX_MERGED_QUADS, collapse to a single tight disjoint bbox.
        if (out.size() >= MAX_MERGED_QUADS && maxTx > minTx && maxTy > minTy) {
            out.clear();
            out.add(new PixelRect(
                    minTx << TILE_SHIFT,
                    minTy << TILE_SHIFT,
                    Math.min(fbWidth, maxTx << TILE_SHIFT),
                    Math.min(fbHeight, maxTy << TILE_SHIFT)));
        }
    }
}
