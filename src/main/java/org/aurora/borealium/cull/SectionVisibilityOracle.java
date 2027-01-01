package org.aurora.borealium.cull;

import java.nio.ByteBuffer;

/**
 * Lock-free per-section occlusion visibility oracle for plugging Track 6's Vulkan Hi-Z
 * compute culler into Track 5 without circular compile dependencies.
 */
@FunctionalInterface
public interface SectionVisibilityOracle {
    /**
     * Default oracle treating every section as visible (Hi-Z culling inactive).
     */
    SectionVisibilityOracle ALWAYS_VISIBLE = (sectionX, sectionY, sectionZ) -> true;

    /**
     * Lock-free visibility query for chunk section {@code (sectionX, sectionY, sectionZ)}.
     *
     * @return {@code true} if visible or visibility is unknown; {@code false} only when
     *         conservatively proven occluded (e.g., against the previous frame's Hi-Z pyramid)
     */
    boolean isSectionVisible(int sectionX, int sectionY, int sectionZ);

    /**
     * Optional zero-allocation batch fill of a native-endian Hi-Z visibility bitset.
     * Bit {@code i} (word {@code i >>> 6}, bit {@code i & 63}) is {@code 1} for visible
     * and {@code 0} for occluded.
     *
     * @param count     number of sections
     * @param sectionX  section X coordinates (length >= count)
     * @param sectionY  section Y coordinates (length >= count)
     * @param sectionZ  section Z coordinates (length >= count)
     * @param outBitset native-order direct {@link ByteBuffer} of capacity >= {@code ((count + 63) >>> 6) * 8}
     * @return {@code true} if {@code outBitset} was populated; {@code false} to skip Hi-Z bitset testing
     */
    default boolean fillVisibilityBitset(
            int count,
            int[] sectionX,
            int[] sectionY,
            int[] sectionZ,
            ByteBuffer outBitset
    ) {
        if (this == ALWAYS_VISIBLE || count <= 0) {
            return false;
        }
        int wordCount = (count + 63) >>> 6;
        for (int w = 0; w < wordCount; w++) {
            long bits = 0L;
            int base = w << 6;
            int end = Math.min(base + 64, count);
            for (int i = base; i < end; i++) {
                if (isSectionVisible(sectionX[i], sectionY[i], sectionZ[i])) {
                    bits |= (1L << (i - base));
                }
            }
            outBitset.putLong(w << 3, bits);
        }
        return true;
    }
}
