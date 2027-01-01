package org.aurora.borealium.world;

import org.joml.Vector4fc;

import java.nio.ByteBuffer;

/**
 * Fence-safe dirty tracker and zero-allocation Std140 writer for vanilla {@code FogRenderer}'s
 * {@code MappableRingBuffer} UBO.
 *
 * <p>Vanilla {@code FogRenderer} maps {@code regularBuffer}, allocates a {@code Std140Builder},
 * writes 40 bytes, unmaps, and calls {@code regularBuffer.rotate()} (creating and waiting on a
 * Vulkan {@code GpuFence}) on <em>every single frame</em> even when all 10 fog uniforms are
 * bit-identical across thousands of consecutive frames.</p>
 *
 * <p>Fence-safety invariant for {@code MappableRingBuffer}:
 * <ul>
 *   <li>When fog parameters are unchanged, the GPU continues reading the already-populated current
 *       slot read-only across frames with zero map/unmap and zero {@code rotate()} calls.</li>
 *   <li>The moment any fog float changes, this state machine returns {@link #ACTION_ROTATE_AND_WRITE},
 *       instructing the caller to invoke {@code regularBuffer.rotate()} <em>before</em> mapping
 *       the next slot. That places a GPU fence on the previously-read slot and awaits any prior
 *       fence on the newly selected slot, preserving strict Vulkan read/write hazard safety.</li>
 *   <li>If Borealium is toggled off while a slot is pinned without a pending end-of-frame rotation,
 *       {@link #consumeRotateOnDisable()} returns {@code true} once so the caller rotates onto a
 *       fresh fenced slot before handing control back to vanilla.</li>
 * </ul>
 */
public final class FogUboStateCache {
    /** All 10 fog floats are bit-identical and finite; skip map, write, and endFrame rotation. */
    public static final int ACTION_SKIP_UNCHANGED = 0;
    /** Initial population into an unused current slot; map and write without rotating first. */
    public static final int ACTION_WRITE_CURRENT = 1;
    /** Fog parameters changed after GPU may have read current slot; rotate first, then map and write. */
    public static final int ACTION_ROTATE_AND_WRITE = 2;

    /** Exact Std140 byte length of vanilla {@code FogRenderer}'s fog UBO (vec4 + 6 floats). */
    public static final int FOG_UBO_STD140_BYTES = 40;

    private boolean populated;
    private boolean pinnedWithoutEndFrameRotate;

    private int rBits;
    private int gBits;
    private int bBits;
    private int aBits;
    private int envStartBits;
    private int envEndBits;
    private int rdStartBits;
    private int rdEndBits;
    private int skyEndBits;
    private int cloudEndBits;

    /**
     * Evaluates incoming fog parameters and returns the exact buffer-update action to take.
     * Any {@code NaN} input forces a fresh write and refuses caching so edge states never stick.
     */
    public int decideUpdate(
            float r,
            float g,
            float b,
            float a,
            float envStart,
            float envEnd,
            float rdStart,
            float rdEnd,
            float skyEnd,
            float cloudEnd
    ) {
        if (Float.isNaN(r) || Float.isNaN(g) || Float.isNaN(b) || Float.isNaN(a)
                || Float.isNaN(envStart) || Float.isNaN(envEnd)
                || Float.isNaN(rdStart) || Float.isNaN(rdEnd)
                || Float.isNaN(skyEnd) || Float.isNaN(cloudEnd)) {
            boolean needRotate = this.pinnedWithoutEndFrameRotate;
            this.populated = false;
            this.pinnedWithoutEndFrameRotate = true;
            return needRotate ? ACTION_ROTATE_AND_WRITE : ACTION_WRITE_CURRENT;
        }

        int nR = Float.floatToRawIntBits(r);
        int nG = Float.floatToRawIntBits(g);
        int nB = Float.floatToRawIntBits(b);
        int nA = Float.floatToRawIntBits(a);
        int nEnvStart = Float.floatToRawIntBits(envStart);
        int nEnvEnd = Float.floatToRawIntBits(envEnd);
        int nRdStart = Float.floatToRawIntBits(rdStart);
        int nRdEnd = Float.floatToRawIntBits(rdEnd);
        int nSkyEnd = Float.floatToRawIntBits(skyEnd);
        int nCloudEnd = Float.floatToRawIntBits(cloudEnd);

        if (this.populated
                && nR == this.rBits
                && nG == this.gBits
                && nB == this.bBits
                && nA == this.aBits
                && nEnvStart == this.envStartBits
                && nEnvEnd == this.envEndBits
                && nRdStart == this.rdStartBits
                && nRdEnd == this.rdEndBits
                && nSkyEnd == this.skyEndBits
                && nCloudEnd == this.cloudEndBits) {
            return ACTION_SKIP_UNCHANGED;
        }

        boolean needRotate = this.pinnedWithoutEndFrameRotate;
        this.rBits = nR;
        this.gBits = nG;
        this.bBits = nB;
        this.aBits = nA;
        this.envStartBits = nEnvStart;
        this.envEndBits = nEnvEnd;
        this.rdStartBits = nRdStart;
        this.rdEndBits = nRdEnd;
        this.skyEndBits = nSkyEnd;
        this.cloudEndBits = nCloudEnd;
        this.populated = true;
        this.pinnedWithoutEndFrameRotate = true;
        return needRotate ? ACTION_ROTATE_AND_WRITE : ACTION_WRITE_CURRENT;
    }

    /**
     * Returns {@code true} when {@code FogRenderer#endFrame()} should skip rotating
     * {@code regularBuffer}. Because dirty updates rotate <em>before</em> writing, skipping
     * end-of-frame rotation eliminates per-frame fence creation both when steady in-world and
     * on menu frames where {@code updateBuffer} is not called.
     */
    public boolean shouldSkipEndFrameRotate() {
        return true;
    }

    /**
     * Called when Borealium is disabled (or falls back to vanilla): clears cached state and
     * returns {@code true} if the current ring slot was left pinned without a fence and must be
     * rotated once before vanilla writes to it.
     */
    public boolean consumeRotateOnDisable() {
        boolean needRotate = this.pinnedWithoutEndFrameRotate;
        this.populated = false;
        this.pinnedWithoutEndFrameRotate = false;
        return needRotate;
    }

    /**
     * Clears all cached state (e.g., on {@code FogRenderer#close()} or exception rollback).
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
     * Writes the exact 40-byte Std140 fog uniform payload directly into {@code buffer} at offset
     * {@code 0} without allocating a {@code Std140Builder}, matching vanilla
     * {@code FogRenderer#updateBuffer(ByteBuffer, int, Vector4f, float...)} byte-for-byte.
     */
    public static void writeStd140(
            ByteBuffer buffer,
            Vector4fc color,
            float envStart,
            float envEnd,
            float rdStart,
            float rdEnd,
            float skyEnd,
            float cloudEnd
    ) {
        writeStd140(buffer, color.x(), color.y(), color.z(), color.w(),
                envStart, envEnd, rdStart, rdEnd, skyEnd, cloudEnd);
    }

    public static void writeStd140(
            ByteBuffer buffer,
            float r,
            float g,
            float b,
            float a,
            float envStart,
            float envEnd,
            float rdStart,
            float rdEnd,
            float skyEnd,
            float cloudEnd
    ) {
        buffer.position(0);
        buffer.putFloat(r);
        buffer.putFloat(g);
        buffer.putFloat(b);
        buffer.putFloat(a);
        buffer.putFloat(envStart);
        buffer.putFloat(envEnd);
        buffer.putFloat(rdStart);
        buffer.putFloat(rdEnd);
        buffer.putFloat(skyEnd);
        buffer.putFloat(cloudEnd);
    }
}
