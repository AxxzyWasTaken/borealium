package org.aurora.borealium.world;

import net.minecraft.util.Mth;

import java.nio.ByteBuffer;

/**
 * Fence-safe dirty tracker and zero-allocation Std140 writer for vanilla {@code CloudRenderer}'s
 * {@code MappableRingBuffer} UBO.
 *
 * <p>Eliminates three recurring Render-thread CPU costs in MC 26.3:
 * <ol>
 *   <li>Vanilla {@code CloudRenderer#endFrame()} calls {@code ubo.rotate()} (allocating and
 *       synchronizing a Vulkan {@code GpuFence}) on <em>every single frame</em> even when clouds
 *       are OFF, {@code quadCount == 0}, the game is paused, or menus are shown.</li>
 *   <li>When cloud uniforms are unchanged (e.g. paused world or stationary tick), skips
 *       {@code ubo.currentBuffer().map(false, true)}, unmap, and fence rotation completely.</li>
 *   <li>When cloud uniforms change, writes the exact 44/48-byte Std140 layout directly into the
 *       mapped {@link ByteBuffer} without allocating {@code ARGB.vector4fFromARGB32(color)}
 *       ({@code new Vector4f}) or {@code Std140Builder.intoBuffer(...)}.</li>
 * </ol>
 */
public final class CloudUboStateCache {
    public static final int ACTION_SKIP_UNCHANGED = 0;
    public static final int ACTION_WRITE_CURRENT = 1;
    public static final int ACTION_ROTATE_AND_WRITE = 2;

    /** Vanilla cloud cell dimension in world blocks (matches {@code CloudRenderer.CELL_SIZE_IN_BLOCKS}). */
    public static final float CELL_SIZE_IN_BLOCKS = 12.0f;
    public static final float CLOUD_THICKNESS_BLOCKS = 4.0f;

    /** Byte position after writing vec4 + vec3 + 4-byte align + vec3 via {@code Std140Builder}. */
    public static final int CLOUD_UBO_WRITTEN_POSITION = 44;

    private boolean populated;
    private boolean pinnedWithoutEndFrameRotate;

    private int colorArgb;
    private int offsetXBits;
    private int offsetYBits;
    private int offsetZBits;

    /**
     * Evaluates incoming cloud uniform parameters and returns whether to skip, write current slot,
     * or rotate-then-write (fencing the previously read slot before overwriting the next slot).
     */
    public int decideUpdate(int argbColor, float offsetX, float offsetY, float offsetZ) {
        if (Float.isNaN(offsetX) || Float.isNaN(offsetY) || Float.isNaN(offsetZ)) {
            boolean needRotate = this.pinnedWithoutEndFrameRotate;
            this.populated = false;
            this.pinnedWithoutEndFrameRotate = true;
            return needRotate ? ACTION_ROTATE_AND_WRITE : ACTION_WRITE_CURRENT;
        }

        int nx = Float.floatToRawIntBits(offsetX);
        int ny = Float.floatToRawIntBits(offsetY);
        int nz = Float.floatToRawIntBits(offsetZ);

        if (this.populated
                && argbColor == this.colorArgb
                && nx == this.offsetXBits
                && ny == this.offsetYBits
                && nz == this.offsetZBits) {
            return ACTION_SKIP_UNCHANGED;
        }

        boolean needRotate = this.pinnedWithoutEndFrameRotate;
        this.colorArgb = argbColor;
        this.offsetXBits = nx;
        this.offsetYBits = ny;
        this.offsetZBits = nz;
        this.populated = true;
        this.pinnedWithoutEndFrameRotate = true;
        return needRotate ? ACTION_ROTATE_AND_WRITE : ACTION_WRITE_CURRENT;
    }

    /**
     * Returns {@code true} when {@code CloudRenderer#endFrame()} should skip rotating {@code ubo}.
     */
    public boolean shouldSkipEndFrameRotate() {
        return true;
    }

    /**
     * Called when Borealium is disabled: clears cached state and returns {@code true} if the
     * previously-written slot needs one fence rotation before vanilla writes to {@code ubo}.
     */
    public boolean consumeRotateOnDisable() {
        boolean needRotate = this.pinnedWithoutEndFrameRotate;
        this.populated = false;
        this.pinnedWithoutEndFrameRotate = false;
        return needRotate;
    }

    /**
     * Resets all cached state (e.g. on {@code CloudRenderer#close()} or exception rollback).
     */
    public void reset() {
        this.populated = false;
        this.pinnedWithoutEndFrameRotate = false;
    }

    public boolean isPopulated() {
        return this.populated;
    }

    public boolean isPinnedWithoutEndFrameRotate() {
        return this.pinnedWithoutEndFrameRotate;
    }

    /**
     * Computes exact vanilla cloud X shader offset ({@code -fracX}) matching MC 26.3
     * {@code CloudRenderer#prepare} instruction-for-instruction.
     */
    public static float computeCloudOffsetX(double camX, int textureWidth, long ticks, float partialTick) {
        float cloudTicks = (float) (ticks % ((long) textureWidth * 400L)) + partialTick;
        double cloudX = camX + (double) (cloudTicks * 0.030000001f);
        double texW = (double) textureWidth * 12.0d;
        cloudX -= (double) Mth.floor(cloudX / texW) * texW;
        int cellX = Mth.floor(cloudX / 12.0d);
        float fracX = (float) (cloudX - (double) ((float) cellX * 12.0f));
        return -fracX;
    }

    /**
     * Computes exact vanilla cloud Y shader offset matching MC 26.3 {@code CloudRenderer#prepare}.
     */
    public static float computeCloudOffsetY(float cloudHeight, double camY) {
        return (float) ((double) cloudHeight - camY);
    }

    /**
     * Computes exact vanilla cloud Z shader offset ({@code -fracZ}) matching MC 26.3
     * {@code CloudRenderer#prepare} instruction-for-instruction.
     */
    public static float computeCloudOffsetZ(double camZ, int textureHeight) {
        double cloudZ = camZ + 3.9600000381469727d;
        double texH = (double) textureHeight * 12.0d;
        cloudZ -= (double) Mth.floor(cloudZ / texH) * texH;
        int cellZ = Mth.floor(cloudZ / 12.0d);
        float fracZ = (float) (cloudZ - (double) ((float) cellZ * 12.0f));
        return -fracZ;
    }

    /**
     * Writes the exact Std140 cloud UBO payload directly into {@code buffer} without allocating
     * {@code Vector4f} or {@code Std140Builder}, matching vanilla {@code CloudRenderer#prepare}
     * byte-for-byte:
     * <ul>
     *   <li>bytes {@code 0..15}: {@code vec4 color} (RGBA unpacked from ARGB32)</li>
     *   <li>bytes {@code 16..27}: {@code vec3 offset} ({@code -fracX, yOffset, -fracZ})</li>
     *   <li>bytes {@code 28..31}: 4-byte std140 vec3 alignment padding</li>
     *   <li>bytes {@code 32..43}: {@code vec3 cellSize} ({@code 12.0f, 4.0f, 12.0f})</li>
     * </ul>
     */
    public static void writeStd140(
            ByteBuffer buffer,
            int argbColor,
            float offsetX,
            float offsetY,
            float offsetZ
    ) {
        int start = buffer.position();
        float r = ((argbColor >>> 16) & 0xFF) / 255.0f;
        float g = ((argbColor >>> 8) & 0xFF) / 255.0f;
        float b = (argbColor & 0xFF) / 255.0f;
        float a = ((argbColor >>> 24) & 0xFF) / 255.0f;
        buffer.putFloat(r);
        buffer.putFloat(g);
        buffer.putFloat(b);
        buffer.putFloat(a);
        buffer.putFloat(offsetX);
        buffer.putFloat(offsetY);
        buffer.putFloat(offsetZ);
        // Align to 16-byte std140 boundary for the second vec3 (matches Std140Builder.align(16)).
        buffer.position(start + 32);
        buffer.putFloat(CELL_SIZE_IN_BLOCKS);
        buffer.putFloat(CLOUD_THICKNESS_BLOCKS);
        buffer.putFloat(CELL_SIZE_IN_BLOCKS);
    }
}
