package org.aurora.borealium.renderopt;

import java.util.Arrays;
import java.util.List;

/**
 * Exact Apple Silicon AGX3B ({@code T6041} / {@code AGX_CHIP_G17P}) on-chip tile-SRAM
 * layout packer and budget evaluator mirroring Mesa Honeykrisp's
 * {@code src/asahi/lib/agx_tilebuffer.c} and {@code hk_cmd_draw.c}.
 *
 * <p>Hardware constants (AGX3B / G17P on M4 Max J616C 32-core GPU):
 * <ul>
 *   <li>On-chip color tilebuffer SRAM: {@value #AGX_NATIVE_TILE_BUFFER_BYTES} bytes (32 KiB)
 *       per tile. Depth/stencil ({@code D32_SFLOAT}) uses dedicated ZLS tile storage and
 *       consumes 0 color tilebuffer bytes.</li>
 *   <li>Maximum encodable per-sample tilebuffer stride: {@value #AGX_MAX_ENCODABLE_BYTES_PER_SAMPLE}
 *       bytes ({@code MIN2(128, MAX_ENCODABLE_BYTES_PER_SAMPLE = 120)} in Honeykrisp's
 *       {@code agx_build_tilebuffer_layout}).</li>
 *   <li>Tile dimensions: {@code 32x32} (1024 px, &le; 32 B/sample at 1x MSAA),
 *       {@code 32x16} (512 px, 33..64 B/sample at 1x MSAA),
 *       {@code 16x16} (256 px, 65..120 B/sample at 1x MSAA). Any attachment set exceeding
 *       {@code 120 B/sample} or {@code 32768 B / (256 * samples)} spills to DRAM.</li>
 *   <li>MSAA gating: tile-local OIT requires {@code sampleCount == 1}. Higher sample counts
 *       sharply shrink available bytes/sample ({@code 64 B/sample} at 2x, {@code 32 B/sample}
 *       at 4x) and trigger G17P's {@code AGX_G17P_MAX_UNCOVERED_TILE_BYTES_PER_SAMPLE = 8}
 *       hardware constraint.</li>
 * </ul>
 *
 * <p>For Borealium's merged {@code ACCUMULATE + OIT_COMPOSITE} dynamic render pass
 * ({@code [RGBA8_UNORM, RGBA16_FLOAT]} + {@code D32_SFLOAT} at 1x MSAA):
 * <ul>
 *   <li>{@code att[0]} ({@code mainColor}, {@code RGBA8_UNORM}): 4 B, align 4 &rarr; offset 0..4</li>
 *   <li>{@code att[1]} ({@code transientAccumulate}, {@code RGBA16_FLOAT}): 8 B, align 2 &rarr; offset 4..12</li>
 *   <li>Total: 12 B raw &rarr; 16 B/px aligned &rarr; {@code 32x32} tiles ({@code 16,384 B / 32,768 B}
 *       = 50% SRAM utilization, zero tile shrink, zero DRAM spill).</li>
 * </ul>
 */
public final class TileLocalOitBudget {
    /** Native AGX color tilebuffer SRAM capacity per tile (32 KiB). */
    public static final int AGX_NATIVE_TILE_BUFFER_BYTES = 32_768;

    /** Honeykrisp {@code hk_tilebuffer_layout} hard cap on encodable bytes per sample on G17P. */
    public static final int AGX_MAX_ENCODABLE_BYTES_PER_SAMPLE = 120;

    /** Minimum AGX tile area in pixels ({@code 16x16}). */
    public static final int AGX_MIN_TILE_SIZE_PX = 256;

    /** Maximum samples per tile ({@code 2048}). */
    public static final int AGX_MAX_SAMPLES_PER_TILE = 2048;

    /** Maximum simultaneous color attachments supported by Honeykrisp ({@code HK_MAX_RTS}). */
    public static final int AGX_MAX_COLOR_ATTACHMENTS = 8;

    /** Minimum aligned per-sample tilebuffer stride in AGX hardware (8 B). */
    public static final int AGX_MIN_SAMPLE_STRIDE_BYTES = 8;

    /** G17P hardware defect cap for uncovered MSAA samples ({@code AGX_G17P_MAX_UNCOVERED_TILE_BYTES_PER_SAMPLE}). */
    public static final int AGX_G17P_MAX_UNCOVERED_MSAA_BYTES_PER_SAMPLE = 8;

    /**
     * Exact DRAM bytes saved per pixel by merging {@code ACCUMULATE + OIT_COMPOSITE} in-tile:
     * {@code RGBA16F} write (8 B) + {@code RGBA16F} read (8 B) + {@code DepthBoundsSampler}
     * {@code RGBA32F} read eliminated (16 B) = 32 B/px.
     */
    public static final int DRAM_BYTES_SAVED_PER_PIXEL = 32;

    /** Attachment layout for Borealium's merged {@code ACCUMULATE + OIT_COMPOSITE} pass (16 B/px, 32x32). */
    public static final List<ColorAttachmentFormat> MERGED_ACCUMULATE_COMPOSITE_ATTACHMENTS = List.of(
            ColorAttachmentFormat.RGBA8_UNORM,
            ColorAttachmentFormat.RGBA16_FLOAT
    );

    /** Reference 4-attachment layout ({@code main + accumulate + Coeff0 + Coeff1} = 32 B/px, 32x32 exact fit). */
    public static final List<ColorAttachmentFormat> FOUR_ATTACHMENT_COEFF_LAYOUT = List.of(
            ColorAttachmentFormat.RGBA8_UNORM,
            ColorAttachmentFormat.RGBA16_FLOAT,
            ColorAttachmentFormat.RGBA16_FLOAT,
            ColorAttachmentFormat.RGBA16_FLOAT
    );

    /** Reference 6-attachment layout with {@code RG32F} {@code depth_bounds_culled} (56 B/px, 32x16). */
    public static final List<ColorAttachmentFormat> SIX_ATTACHMENT_RG32F_LAYOUT = List.of(
            ColorAttachmentFormat.RGBA8_UNORM,
            ColorAttachmentFormat.RGBA16_FLOAT,
            ColorAttachmentFormat.RGBA16_FLOAT,
            ColorAttachmentFormat.RGBA16_FLOAT,
            ColorAttachmentFormat.RGBA32_FLOAT,
            ColorAttachmentFormat.RG32_FLOAT
    );

    /** Reference 6-attachment layout with {@code RGBA32F} {@code depth_bounds_culled} (64 B/px, 32x16). */
    public static final List<ColorAttachmentFormat> SIX_ATTACHMENT_RGBA32F_LAYOUT = List.of(
            ColorAttachmentFormat.RGBA8_UNORM,
            ColorAttachmentFormat.RGBA16_FLOAT,
            ColorAttachmentFormat.RGBA16_FLOAT,
            ColorAttachmentFormat.RGBA16_FLOAT,
            ColorAttachmentFormat.RGBA32_FLOAT,
            ColorAttachmentFormat.RGBA32_FLOAT
    );

    /**
     * Color attachment formats with their exact AGX tilebuffer byte size and alignment
     * (from {@code agx_pixel_format} / {@code agx_tilebuffer.c}).
     */
    public enum ColorAttachmentFormat {
        R8_UNORM(1, 1),
        R16_FLOAT(2, 2),
        RG8_UNORM(2, 2),
        RGBA8_UNORM(4, 4),
        RGB10A2_UNORM(4, 4),
        R32_FLOAT(4, 4),
        RG16_FLOAT(4, 2),
        RGBA16_FLOAT(8, 2),
        RG32_FLOAT(8, 4),
        RGBA32_FLOAT(16, 4);

        private final int bytesPerSample;
        private final int alignBytes;

        ColorAttachmentFormat(int bytesPerSample, int alignBytes) {
            this.bytesPerSample = bytesPerSample;
            this.alignBytes = alignBytes;
        }

        public int bytesPerSample() {
            return bytesPerSample;
        }

        public int alignBytes() {
            return alignBytes;
        }
    }

    /** Hardware AGX tile dimensions selected by {@code agx_select_tile_size}. */
    public enum TileSize {
        TILE_32X32(32, 32),
        TILE_32X16(32, 16),
        TILE_16X16(16, 16),
        SPILL(0, 0);

        private final int width;
        private final int height;

        TileSize(int width, int height) {
            this.width = width;
            this.height = height;
        }

        public int width() {
            return width;
        }

        public int height() {
            return height;
        }

        public int pixels() {
            return width * height;
        }
    }

    /** Result of packing a set of color attachments into AGX3B tile SRAM. */
    public record BudgetResult(
            boolean fitsOnChip,
            boolean spills,
            boolean tileShrunkFrom32x32,
            int attachmentCount,
            int sampleCount,
            int rawBytesPerSample,
            int alignedBytesPerSample,
            int maxBytesPerSampleForMsaa,
            TileSize tileSize,
            int tileBytesUsed,
            int tileSramCapacityBytes,
            int[] attachmentOffsets,
            String reason) {

        /**
         * Returns {@code true} iff this layout is safe and beneficial for Borealium's
         * tile-local OIT path (1x MSAA, zero spill, within device {@code maxColorAttachments},
         * and zero tile-size shrink below 32x32 when {@code requireFull32x32Tile} is set).
         */
        public boolean isEligibleForTileLocalOit(int deviceMaxColorAttachments, boolean requireFull32x32Tile) {
            if (!fitsOnChip || spills) {
                return false;
            }
            if (sampleCount != 1) {
                return false;
            }
            if (attachmentCount <= 0 || attachmentCount > Math.min(AGX_MAX_COLOR_ATTACHMENTS, deviceMaxColorAttachments)) {
                return false;
            }
            return !requireFull32x32Tile || !tileShrunkFrom32x32;
        }

        public double sramUtilizationRatio() {
            return tileSramCapacityBytes > 0 ? (double) tileBytesUsed / tileSramCapacityBytes : 0.0;
        }
    }

    /** Precomputed immutable 1x MSAA budget for the 2-attachment merged pass (zero per-frame allocation). */
    public static final BudgetResult MERGED_1X_BUDGET =
            evaluate(MERGED_ACCUMULATE_COMPOSITE_ATTACHMENTS, 1);

    private TileLocalOitBudget() {}

    /**
     * Evaluates AGX3B tile-SRAM packing for Borealium's standard 2-attachment merged
     * {@code ACCUMULATE + OIT_COMPOSITE} pass at the given sample count.
     */
    public static BudgetResult evaluateMergedAccumulateComposite(int sampleCount) {
        if (sampleCount == 1) {
            return MERGED_1X_BUDGET;
        }
        return evaluate(MERGED_ACCUMULATE_COMPOSITE_ATTACHMENTS, sampleCount);
    }

    /**
     * Packs {@code attachments} into AGX3B tile SRAM using Honeykrisp's exact descending-alignment
     * algorithm ({@code agx_build_tilebuffer_layout} + {@code agx_select_tile_size}).
     */
    public static BudgetResult evaluate(List<ColorAttachmentFormat> attachments, int sampleCount) {
        if (attachments == null || attachments.isEmpty()) {
            return new BudgetResult(
                    false, false, false, 0, sampleCount, 0, 0, 0,
                    TileSize.SPILL, 0, AGX_NATIVE_TILE_BUFFER_BYTES, new int[0],
                    "empty attachment list");
        }
        int count = attachments.size();
        if (count > AGX_MAX_COLOR_ATTACHMENTS) {
            return new BudgetResult(
                    false, true, true, count, sampleCount, 0, 0, 0,
                    TileSize.SPILL, 0, AGX_NATIVE_TILE_BUFFER_BYTES, new int[0],
                    "color attachment count " + count + " exceeds AGX max " + AGX_MAX_COLOR_ATTACHMENTS);
        }
        if (sampleCount != 1 && sampleCount != 2 && sampleCount != 4) {
            return new BudgetResult(
                    false, true, true, count, sampleCount, 0, 0, 0,
                    TileSize.SPILL, 0, AGX_NATIVE_TILE_BUFFER_BYTES, new int[0],
                    "unsupported sample count " + sampleCount);
        }

        // Honeykrisp: max_sample_size_B = MIN2(128, MAX_ENCODABLE_BYTES_PER_SAMPLE = 120)
        // and aligned_end_B * MIN_TILE_SIZE_PX * nr_samples <= AGX_NATIVE_TILE_BUFFER_BYTES
        int sramLimitPerSample = AGX_NATIVE_TILE_BUFFER_BYTES / (AGX_MIN_TILE_SIZE_PX * sampleCount);
        int maxBytesPerSample = Math.min(AGX_MAX_ENCODABLE_BYTES_PER_SAMPLE, sramLimitPerSample);

        int[] offsets = new int[count];
        Arrays.fill(offsets, -1);

        int offsetB = 0;
        int rawBytes = 0;
        boolean spilled = false;

        // Pack attachments in descending alignment order (8, 4, 2, 1), matching agx_tilebuffer.c
        for (int align = 8; align >= 1; align >>= 1) {
            for (int rt = 0; rt < count; rt++) {
                ColorAttachmentFormat fmt = attachments.get(rt);
                if (fmt == null || fmt.alignBytes() != align) {
                    continue;
                }
                int alignedOffset = alignUp(offsetB, align);
                int endB = alignedOffset + fmt.bytesPerSample();
                rawBytes += fmt.bytesPerSample();

                boolean fits = endB <= AGX_MAX_ENCODABLE_BYTES_PER_SAMPLE
                        && alignUp(endB, AGX_MIN_SAMPLE_STRIDE_BYTES) * AGX_MIN_TILE_SIZE_PX * sampleCount
                                <= AGX_NATIVE_TILE_BUFFER_BYTES;
                if (fits) {
                    offsets[rt] = alignedOffset;
                    offsetB = endB;
                } else {
                    spilled = true;
                }
            }
        }

        int alignedSampleStride = Math.max(AGX_MIN_SAMPLE_STRIDE_BYTES, alignUp(offsetB, AGX_MIN_SAMPLE_STRIDE_BYTES));
        if (spilled) {
            int spilledAlignedTotal = Math.max(AGX_MIN_SAMPLE_STRIDE_BYTES, alignUp(rawBytes, AGX_MIN_SAMPLE_STRIDE_BYTES));
            return new BudgetResult(
                    false,
                    true,
                    true,
                    count,
                    sampleCount,
                    rawBytes,
                    spilledAlignedTotal,
                    maxBytesPerSample,
                    TileSize.SPILL,
                    spilledAlignedTotal * AGX_MIN_TILE_SIZE_PX * sampleCount,
                    AGX_NATIVE_TILE_BUFFER_BYTES,
                    offsets,
                    "tilebuffer spill: " + spilledAlignedTotal + " B/sample at " + sampleCount
                            + "x MSAA exceeds AGX3B limit (" + maxBytesPerSample + " B/sample)");
        }

        TileSize selectedTile = selectTileSize(alignedSampleStride, sampleCount);
        int tileBytesUsed = alignedSampleStride * selectedTile.pixels() * sampleCount;
        boolean shrunk = selectedTile != TileSize.TILE_32X32;

        String reason = sampleCount > 1
                ? "MSAA " + sampleCount + "x disabled for tile-local OIT (G17P uncovered-sample / tile-budget constraint)"
                : (shrunk ? "fits on-chip with shrunk tile " + selectedTile : "fits on-chip in 32x32 tile SRAM");

        return new BudgetResult(
                true,
                false,
                shrunk,
                count,
                sampleCount,
                rawBytes,
                alignedSampleStride,
                maxBytesPerSample,
                selectedTile,
                tileBytesUsed,
                AGX_NATIVE_TILE_BUFFER_BYTES,
                offsets,
                reason);
    }

    /**
     * Selects AGX tile dimensions matching {@code agx_select_tile_size} in Mesa's
     * {@code src/asahi/lib/agx_tilebuffer.c}.
     */
    public static TileSize selectTileSize(int alignedBytesPerSample, int sampleCount) {
        if (alignedBytesPerSample <= 0 || sampleCount <= 0) {
            return TileSize.SPILL;
        }
        int totalPerPixel = alignedBytesPerSample * sampleCount;
        if (totalPerPixel * TileSize.TILE_32X32.pixels() <= AGX_NATIVE_TILE_BUFFER_BYTES
                && TileSize.TILE_32X32.pixels() * sampleCount <= AGX_MAX_SAMPLES_PER_TILE) {
            return TileSize.TILE_32X32;
        }
        if (totalPerPixel * TileSize.TILE_32X16.pixels() <= AGX_NATIVE_TILE_BUFFER_BYTES
                && TileSize.TILE_32X16.pixels() * sampleCount <= AGX_MAX_SAMPLES_PER_TILE) {
            return TileSize.TILE_32X16;
        }
        if (totalPerPixel * TileSize.TILE_16X16.pixels() <= AGX_NATIVE_TILE_BUFFER_BYTES
                && TileSize.TILE_16X16.pixels() * sampleCount <= AGX_MAX_SAMPLES_PER_TILE) {
            return TileSize.TILE_16X16;
        }
        return TileSize.SPILL;
    }

    /**
     * Estimates LPDDR5X DRAM traffic eliminated per frame at {@code width x height} by keeping
     * {@code accumulate} in tile SRAM and omitting {@code DepthBoundsSampler} in composite.
     */
    public static long estimateDramBytesSavedPerFrame(int width, int height) {
        if (width <= 0 || height <= 0) {
            return 0L;
        }
        return (long) width * (long) height * DRAM_BYTES_SAVED_PER_PIXEL;
    }

    private static int alignUp(int value, int alignment) {
        int mask = alignment - 1;
        return (value + mask) & ~mask;
    }
}
