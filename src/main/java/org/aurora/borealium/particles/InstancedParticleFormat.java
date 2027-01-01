package org.aurora.borealium.particles;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Compact 40-byte per-particle GPU instance layout ({@code stepRate = 1}) matching
 * {@code assets/borealium/shaders/core/instanced_particle.vsh}.
 *
 * <p>Memory layout (40 bytes, 10 x 32-bit little-endian words, all attributes 4-byte aligned):
 * <pre>
 *   offset  0 (12 B): vec3  InstPos       (RGB32_FLOAT)  - camera-relative (x, y, z)
 *   offset 12 ( 4 B): float InstSize      (R32_FLOAT)    - quad half-size
 *   offset 16 (16 B): vec4  InstUvRect    (RGBA32_FLOAT) - (u0, u1, v0, v1)
 *   offset 32 ( 4 B): u8x4  InstColor     (RGBA8_UNORM)  - [R, G, B, A] bytes matching BufferBuilder.setColor
 *   offset 36 ( 4 B): uint  InstLightRoll (R32_UINT)     - bits 0..7 blockLight, 8..15 skyLight,
 *                                                          bit 16 facingMode (0=XYZ, 1=Y),
 *                                                          bits 17..31 signed 15-bit roll in [-pi, +pi]
 * </pre>
 */
public final class InstancedParticleFormat {
    public static final int STRIDE_BYTES = 40;
    public static final int INTS_PER_INSTANCE = 10;

    public static final int FACING_LOOKAT_XYZ = 0;
    public static final int FACING_LOOKAT_Y = 1;

    private static final double TWO_PI = Math.PI * 2.0;
    private static final double ROLL_QUANT_SCALE = 16383.0 / Math.PI;
    public static final float ROLL_DEQUANT_SCALE = (float) (Math.PI / 16383.0);

    private static final boolean IS_LITTLE_ENDIAN = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;

    public static final VertexFormat FORMAT = VertexFormat.builder(1)
            .addAttribute("InstPos", GpuFormat.RGB32_FLOAT)
            .addAttribute("InstSize", GpuFormat.R32_FLOAT)
            .addAttribute("InstUvRect", GpuFormat.RGBA32_FLOAT)
            .addAttribute("InstColor", GpuFormat.RGBA8_UNORM)
            .addAttribute("InstLightRoll", GpuFormat.R32_UINT)
            .build();

    private InstancedParticleFormat() {}

    /**
     * Converts Minecraft's {@code ARGB} int ({@code 0xAARRGGBB}) to little-endian {@code ABGR}
     * ({@code 0xAABBGGRR}), matching {@code BufferBuilder.putRgba} byte order {@code [R, G, B, A]}
     * for {@link GpuFormat#RGBA8_UNORM}.
     */
    public static int packColorArgbToAbgr(int argb) {
        return (argb & 0xFF00FF00)
                | ((argb & 0x00FF0000) >>> 16)
                | ((argb & 0x000000FF) << 16);
    }

    /**
     * Converts normalized float RGBA channels to Minecraft's exact {@code ARGB} int,
     * matching {@code ARGB.colorFromFloat(alpha, r, g, b)}.
     */
    public static int packColorFloatArgb(float alpha, float r, float g, float b) {
        int a8 = floatChannelToByte(alpha);
        int r8 = floatChannelToByte(r);
        int g8 = floatChannelToByte(g);
        int b8 = floatChannelToByte(b);
        return (a8 << 24) | (r8 << 16) | (g8 << 8) | b8;
    }

    private static int floatChannelToByte(float value) {
        int v = (int) Math.floor(value * 255.0F);
        return Math.clamp(v, 0, 255);
    }

    /**
     * Packs block light, sky light, billboard facing mode, and Z-roll angle into one 32-bit word.
     *
     * <p>For {@code sample_lightmap(lightMap, uv)} which clamps {@code (uv / 256.0) + 0.5 / 16.0}
     * to {@code [0.5/16.0, 15.5/16.0]}, clamping signed 16-bit UV channels to {@code [0, 255]} is
     * mathematically lossless across all 2^32 {@code packedLight} values.</p>
     */
    public static int packLightAndRoll(int packedLight, int facingMode, float rollRadians) {
        int blockSigned = (short) (packedLight & 0xFFFF);
        int skySigned = (short) ((packedLight >>> 16) & 0xFFFF);
        int blockClamped = Math.clamp(blockSigned, 0, 255);
        int skyClamped = Math.clamp(skySigned, 0, 255);

        int modeBit = (facingMode == FACING_LOOKAT_Y) ? 1 : 0;
        int rollBits15 = packRollSnorm15(rollRadians);

        return (rollBits15 << 17) | (modeBit << 16) | (skyClamped << 8) | blockClamped;
    }

    /**
     * Quantizes an arbitrary radian roll angle to a symmetric 15-bit signed integer in
     * {@code [-16383, +16383]}, returning the low 15 two's-complement bits. Zero maps to exact 0.
     */
    public static int packRollSnorm15(float rollRadians) {
        if (rollRadians == 0.0F || !Float.isFinite(rollRadians)) {
            return 0;
        }
        double wrapped = Math.IEEEremainder(rollRadians, TWO_PI);
        int quantized = Math.clamp(Math.round((float) (wrapped * ROLL_QUANT_SCALE)), -16383, 16383);
        return quantized & 0x7FFF;
    }

    /**
     * Unpacks block light UV coordinate identically to {@code instanced_particle.vsh}.
     */
    public static int unpackLightU(int packedLightRoll) {
        return packedLightRoll & 0xFF;
    }

    /**
     * Unpacks sky light UV coordinate identically to {@code instanced_particle.vsh}.
     */
    public static int unpackLightV(int packedLightRoll) {
        return (packedLightRoll >>> 8) & 0xFF;
    }

    /**
     * Unpacks facing mode identically to {@code instanced_particle.vsh}.
     */
    public static int unpackFacingMode(int packedLightRoll) {
        return ((packedLightRoll & 0x10000) != 0) ? FACING_LOOKAT_Y : FACING_LOOKAT_XYZ;
    }

    /**
     * Unpacks Z-roll angle in radians identically to {@code instanced_particle.vsh}.
     */
    public static float unpackRollRadians(int packedLightRoll) {
        int rollU = packedLightRoll >>> 17;
        if (rollU == 0) {
            return 0.0F;
        }
        int rollSigned = (rollU >= 16384) ? (rollU - 32768) : rollU;
        return rollSigned * ROLL_DEQUANT_SCALE;
    }

    /**
     * Packs one particle instance into 10 consecutive ints in {@code dst} starting at {@code wordOffset}.
     */
    public static void packToIntArray(
            int[] dst,
            int wordOffset,
            float x,
            float y,
            float z,
            float size,
            float u0,
            float u1,
            float v0,
            float v1,
            int argb,
            int packedLight,
            int facingMode,
            float rollRadians
    ) {
        dst[wordOffset]     = Float.floatToRawIntBits(x);
        dst[wordOffset + 1] = Float.floatToRawIntBits(y);
        dst[wordOffset + 2] = Float.floatToRawIntBits(z);
        dst[wordOffset + 3] = Float.floatToRawIntBits(size);
        dst[wordOffset + 4] = Float.floatToRawIntBits(u0);
        dst[wordOffset + 5] = Float.floatToRawIntBits(u1);
        dst[wordOffset + 6] = Float.floatToRawIntBits(v0);
        dst[wordOffset + 7] = Float.floatToRawIntBits(v1);
        dst[wordOffset + 8] = packColorArgbToAbgr(argb);
        dst[wordOffset + 9] = packLightAndRoll(packedLight, facingMode, rollRadians);
    }

    /**
     * Sequentially copies {@code instanceCount} packed instances from {@code srcWords}
     * (starting at {@code srcInstanceOffset}) into {@code dst} (at {@code dstByteOffset}).
     * Write-only sequential access suitable for write-combined (WC) UMA memory.
     */
    public static void copyInstancesToBuffer(
            int[] srcWords,
            int srcInstanceOffset,
            int instanceCount,
            ByteBuffer dst,
            int dstByteOffset
    ) {
        if (instanceCount <= 0) {
            return;
        }
        int wordStart = srcInstanceOffset * INTS_PER_INSTANCE;
        int totalWords = instanceCount * INTS_PER_INSTANCE;
        if (dst.isDirect() && IS_LITTLE_ENDIAN) {
            long baseAddr = MemoryUtil.memAddress(dst) + dstByteOffset;
            for (int i = 0; i < totalWords; i++) {
                MemoryUtil.memPutInt(baseAddr + ((long) i << 2), srcWords[wordStart + i]);
            }
            return;
        }
        ByteOrder prevOrder = dst.order();
        dst.order(ByteOrder.LITTLE_ENDIAN);
        try {
            int pos = dst.position() + dstByteOffset;
            for (int i = 0; i < totalWords; i++) {
                dst.putInt(pos, srcWords[wordStart + i]);
                pos += 4;
            }
        } finally {
            dst.order(prevOrder);
        }
    }
}
