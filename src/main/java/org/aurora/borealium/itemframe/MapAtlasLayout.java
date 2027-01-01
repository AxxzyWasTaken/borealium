package org.aurora.borealium.itemframe;

/**
 * Pure-math layout and anti-bleed UV calculator for the client-side multi-map texture atlas.
 *
 * <p>Packs {@code 128 x 128} maps into power-of-two GPU atlas pages (default {@code 2048 x 2048}
 * = {@code 16 x 16 = 256} maps per page; fallback {@code 1024 x 1024} = {@code 8 x 8 = 64} maps
 * per page on constrained GPUs). Uses an exact {@code 1e-5f} UV inset (~0.02 texels at 2048px)
 * so {@code FilterMode.NEAREST} sampling hits bit-identical texels {@code 0..127} across the
 * entire quad while eliminating any possibility of edge texel bleed under float rounding.</p>
 */
public final class MapAtlasLayout {
    public static final int MAP_PIXEL_SIZE = 128;
    public static final int PREFERRED_PAGE_SIZE = 2048;
    public static final int FALLBACK_PAGE_SIZE = 1024;
    public static final int MAX_ATLAS_PAGES = 16;

    /**
     * 0.02 texels at 2048px (0.01 texels at 1024px): keeps all 128 pixel centers well inside their
     * exact nearest-neighbor texel bucket while guaranteeing {@code floor(uv * pageSize)} never
     * crosses a tile boundary due to interpolation ULP drift.
     */
    public static final float UV_INSET = 1.0e-5f;

    private final int pageSize;
    private final int tilesPerAxis;
    private final int tilesPerPage;
    private final float invTilesPerAxis;

    public MapAtlasLayout(int pageSize) {
        if (pageSize < MAP_PIXEL_SIZE || (pageSize % MAP_PIXEL_SIZE) != 0) {
            throw new IllegalArgumentException("Atlas page size must be a positive multiple of 128: " + pageSize);
        }
        this.pageSize = pageSize;
        this.tilesPerAxis = pageSize / MAP_PIXEL_SIZE;
        this.tilesPerPage = this.tilesPerAxis * this.tilesPerAxis;
        this.invTilesPerAxis = 1.0F / this.tilesPerAxis;
    }

    /**
     * Selects the optimal atlas page size for a device's {@code maxTextureSize}, or {@code 0} if
     * the GPU cannot host even the 1024px fallback page.
     */
    public static int selectPageSize(int maxTextureSize) {
        if (maxTextureSize >= PREFERRED_PAGE_SIZE) {
            return PREFERRED_PAGE_SIZE;
        }
        if (maxTextureSize >= FALLBACK_PAGE_SIZE) {
            return FALLBACK_PAGE_SIZE;
        }
        return 0;
    }

    public int pageSize() {
        return pageSize;
    }

    public int tilesPerAxis() {
        return tilesPerAxis;
    }

    public int tilesPerPage() {
        return tilesPerPage;
    }

    public int maxTotalTiles() {
        return tilesPerPage * MAX_ATLAS_PAGES;
    }

    public int pageIndexForSlot(int linearSlot) {
        return linearSlot / tilesPerPage;
    }

    public int localSlotForSlot(int linearSlot) {
        return linearSlot % tilesPerPage;
    }

    public int colForLocalSlot(int localSlot) {
        return localSlot % tilesPerAxis;
    }

    public int rowForLocalSlot(int localSlot) {
        return localSlot / tilesPerAxis;
    }

    public int destPixelX(int col) {
        return col * MAP_PIXEL_SIZE;
    }

    public int destPixelY(int row) {
        return row * MAP_PIXEL_SIZE;
    }

    public float u0(int col) {
        return col * invTilesPerAxis + UV_INSET;
    }

    public float u1(int col) {
        return (col + 1) * invTilesPerAxis - UV_INSET;
    }

    public float v0(int row) {
        return row * invTilesPerAxis + UV_INSET;
    }

    public float v1(int row) {
        return (row + 1) * invTilesPerAxis - UV_INSET;
    }
}
