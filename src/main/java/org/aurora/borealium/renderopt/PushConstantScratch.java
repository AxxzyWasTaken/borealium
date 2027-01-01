package org.aurora.borealium.renderopt;

import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

/**
 * Persistent off-heap 20-byte push-constant scratch buffer for {@code DefaultChunkRenderer}.
 *
 * <p>Replaces per-region {@code MemoryStack.stackPush() / malloc(20) / close()} calls.
 * Verified against RenderPearl's {@code VulkanRenderPass.pushConstants(ByteBuffer)}: it calls
 * {@code VK12.vkCmdPushConstants} synchronously (which immediately copies the 20 bytes into
 * the command buffer) and never retains the {@link ByteBuffer} reference across calls.</p>
 *
 * <p>Exact 20-byte layout (matches Sodium 0.9.4 {@code DefaultChunkRenderer.render()}):</p>
 * <ul>
 *   <li>offset {@code 0}: {@code float} regionOffsetX</li>
 *   <li>offset {@code 4}: {@code float} regionOffsetY</li>
 *   <li>offset {@code 8}: {@code float} regionOffsetZ</li>
 *   <li>offset {@code 12}: {@code int} elapsedMs ({@code Math.toIntExact(nowMs - creationTime)})</li>
 *   <li>offset {@code 16}: {@code int} regionId</li>
 * </ul>
 */
public final class PushConstantScratch implements AutoCloseable {
    public static final int SIZE_BYTES = 20;

    private ByteBuffer buffer;
    private long address;

    public PushConstantScratch() {
        allocate();
    }

    private void allocate() {
        ByteBuffer buf = MemoryUtil.memAlloc(SIZE_BYTES);
        this.buffer = buf;
        this.address = MemoryUtil.memAddress(buf);
    }

    /**
     * Returns the persistent 20-byte buffer reset to {@code position=0, limit=20},
     * re-allocating lazily if previously freed.
     */
    public ByteBuffer acquireBuffer() {
        if (this.buffer == null) {
            allocate();
        }
        this.buffer.clear();
        return this.buffer;
    }

    /**
     * Writes Sodium's 20-byte per-region push constants directly to native memory and returns
     * the ready-to-submit {@link ByteBuffer} ({@code position=0, limit=20}).
     */
    public ByteBuffer writeRegionConstants(
            float offsetX,
            float offsetY,
            float offsetZ,
            int elapsedMs,
            int regionId) {
        ByteBuffer buf = acquireBuffer();
        long addr = this.address;
        MemoryUtil.memPutFloat(addr, offsetX);
        MemoryUtil.memPutFloat(addr + 4L, offsetY);
        MemoryUtil.memPutFloat(addr + 8L, offsetZ);
        MemoryUtil.memPutInt(addr + 12L, elapsedMs);
        MemoryUtil.memPutInt(addr + 16L, regionId);
        return buf;
    }

    public boolean isAllocated() {
        return this.buffer != null;
    }

    /**
     * Frees the native 20-byte allocation. Idempotent and safe to call multiple times.
     */
    public void free() {
        ByteBuffer buf = this.buffer;
        if (buf != null) {
            this.buffer = null;
            this.address = 0L;
            MemoryUtil.memFree(buf);
        }
    }

    @Override
    public void close() {
        free();
    }
}
