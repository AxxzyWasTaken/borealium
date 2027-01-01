package org.aurora.borealium.renderopt;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import com.mojang.renderpearl.api.vertex.VertexFormatElement;
import org.lwjgl.system.MemoryUtil;

/**
 * Pure helper supporting Sodium {@code VertexBufferWriter} delegation on Gnetum's
 * {@code me.decce.gnetum.TileTrackingVertexConsumer} without placing inner classes inside any
 * mixin package.
 */
public final class GnetumVertexWriterBridge {
    /** Conservative fallback upper bound when a pushed vertex format has no float Position element. */
    public static final float FALLBACK_MAX_COORD = 16384.0f;

    private GnetumVertexWriterBridge() {
    }

    /**
     * Returns the byte offset of the float XY(Z) {@code Position} element in {@code format}, or
     * {@code -1} if absent or non-float.
     */
    public static int findPositionOffset(VertexFormat format) {
        if (format == null) {
            return -1;
        }
        VertexFormatElement pos = format.getElement(DefaultVertexFormat.POSITION_SEMANTIC_NAME);
        if (pos == null) {
            return -1;
        }
        GpuFormat fmt = pos.format();
        if (fmt != GpuFormat.RGB32_FLOAT && fmt != GpuFormat.RG32_FLOAT) {
            return -1;
        }
        int offset = pos.offset();
        int stride = format.getVertexSize();
        if (offset < 0 || stride < offset + 8) {
            return -1;
        }
        return offset;
    }

    /**
     * Scans {@code count} vertices from off-heap {@code ptr} and expands {@code bounds}
     * ({@code [minX, minY, maxX, maxY]}) identically to {@code TileTrackingVertexConsumer.addVertex}.
     *
     * @return {@code true} if valid float positions were scanned; {@code false} if conservative
     *         full-bounds fallback was applied.
     */
    public static boolean scanBounds(long ptr, int count, VertexFormat format, float[] bounds) {
        if (count <= 0 || bounds == null || bounds.length < 4) {
            return true;
        }
        int posOffset = findPositionOffset(format);
        if (ptr == 0L || posOffset < 0) {
            bounds[0] = Math.min(bounds[0], 0.0f);
            bounds[1] = Math.min(bounds[1], 0.0f);
            bounds[2] = Math.max(bounds[2], FALLBACK_MAX_COORD);
            bounds[3] = Math.max(bounds[3], FALLBACK_MAX_COORD);
            return false;
        }
        int stride = format.getVertexSize();
        float minX = bounds[0];
        float minY = bounds[1];
        float maxX = bounds[2];
        float maxY = bounds[3];
        long cursor = ptr + posOffset;
        for (int i = 0; i < count; i++) {
            float x = MemoryUtil.memGetFloat(cursor);
            float y = MemoryUtil.memGetFloat(cursor + 4L);
            if (x < minX) {
                minX = x;
            }
            if (y < minY) {
                minY = y;
            }
            if (x > maxX) {
                maxX = x;
            }
            if (y > maxY) {
                maxY = y;
            }
            cursor += stride;
        }
        bounds[0] = minX;
        bounds[1] = minY;
        bounds[2] = maxX;
        bounds[3] = maxY;
        return true;
    }
}
