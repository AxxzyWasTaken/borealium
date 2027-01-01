package org.aurora.borealium.mixin.renderopt;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import net.caffeinemc.mods.sodium.api.vertex.buffer.VertexBufferWriter;
import org.aurora.borealium.renderopt.GnetumVertexWriterBridge;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Restores Sodium's vectorized {@link VertexBufferWriter} fast path on Gnetum 4.8.0's
 * {@code TileTrackingVertexConsumer} while updating its exact {@code minX/minY/maxX/maxY} tile
 * bounds, eliminating Sodium's per-vertex slow-path fallback and startup warning.
 *
 * <p>Gated by {@code BorealiumMixinPlugin} to apply ONLY when both {@code gnetum} and
 * {@code sodium} are loaded.</p>
 */
@Pseudo
@Mixin(targets = "me.decce.gnetum.TileTrackingVertexConsumer", remap = false)
public abstract class GnetumTileTrackingVertexConsumerMixin implements VertexBufferWriter {
    @Shadow
    private VertexConsumer delegate;

    @Shadow
    private float minX;

    @Shadow
    private float minY;

    @Shadow
    private float maxX;

    @Shadow
    private float maxY;

    @Override
    public boolean sodium$canUseIntrinsics() {
        return this.delegate != null && VertexBufferWriter.sodium$tryOf(this.delegate) != null;
    }

    @Override
    public void sodium$push(MemoryStack stack, long ptr, int count, VertexFormat format) {
        VertexBufferWriter writer = VertexBufferWriter.sodium$of(this.delegate);
        if (count > 0) {
            int posOffset = GnetumVertexWriterBridge.findPositionOffset(format);
            if (ptr != 0L && posOffset >= 0) {
                int stride = format.getVertexSize();
                float lMinX = this.minX;
                float lMinY = this.minY;
                float lMaxX = this.maxX;
                float lMaxY = this.maxY;
                long cursor = ptr + posOffset;
                for (int i = 0; i < count; i++) {
                    float x = MemoryUtil.memGetFloat(cursor);
                    float y = MemoryUtil.memGetFloat(cursor + 4L);
                    if (x < lMinX) {
                        lMinX = x;
                    }
                    if (y < lMinY) {
                        lMinY = y;
                    }
                    if (x > lMaxX) {
                        lMaxX = x;
                    }
                    if (y > lMaxY) {
                        lMaxY = y;
                    }
                    cursor += stride;
                }
                this.minX = lMinX;
                this.minY = lMinY;
                this.maxX = lMaxX;
                this.maxY = lMaxY;
            } else {
                this.minX = Math.min(this.minX, 0.0f);
                this.minY = Math.min(this.minY, 0.0f);
                this.maxX = Math.max(this.maxX, GnetumVertexWriterBridge.FALLBACK_MAX_COORD);
                this.maxY = Math.max(this.maxY, GnetumVertexWriterBridge.FALLBACK_MAX_COORD);
            }
        }
        writer.sodium$push(stack, ptr, count, format);
    }
}
