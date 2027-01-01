package org.aurora.borealium.particles;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.api.device.GpuDevice;
import org.lwjgl.system.MemoryUtil;

import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Persistent fence-synchronized frame-ring UMA buffer allocator for GPU-instanced billboard
 * particles and their per-frame camera basis UBO.
 *
 * <p>Guarantees:</p>
 * <ul>
 *   <li>Zero GPU write-after-read hazards across frames in flight: every active slot and overflow
 *       buffer is guarded by a GPU fence issued at {@link #endFrame()}, and slots are polled
 *       non-blockingly ({@code timeout = 0}) before reuse so they are never overwritten while
 *       in flight and NEVER wait on a fence from the current submit.</li>
 *   <li>Zero current-submit fence stalls or {@code IllegalStateException}: if all
 *       {@link #MAX_SLOTS} persistent slots are still busy (for example 7+ level renders inside a
 *       single submit such as panorama capture or portal/mirror mods), the frame transparently
 *       uses ephemeral per-frame overflow buffers retired through {@link #pendingRetirements}
 *       rather than blocking on an unsubmitted fence.</li>
 *   <li>Safe teardown in {@link #close()}: never blocks on in-flight or current-submit fences
 *       (both Vulkan's {@code queueForDestroy} and OpenGL's deferred {@code glDeleteBuffers}
 *       safely release closed buffers after GPU execution completes).</li>
 *   <li>Zero overflow at &gt;65,536 particles: slots dynamically grow up to
 *       {@link #MAX_SLOT_PARTICLES} when idle, and bursts beyond current slot capacity spill into
 *       chunked overflow buffers (&le; {@link #MAX_SLOT_PARTICLES} instances per draw chunk).</li>
 *   <li>OIT 3-pass safety: all slices returned during a frame remain immutable until
 *       {@link #endFrame()} so {@code DEPTH_BOUNDS}, {@code TRANSMITTANCE}, and
 *       {@code ACCUMULATE} passes read identical data.</li>
 *   <li>Sequential write-only mapping with {@link VarHandle#storeStoreFence()} (zero WC readbacks).</li>
 * </ul>
 */
public final class ParticleInstanceRingBuffer<B, F> implements AutoCloseable {
    public static final int INITIAL_SLOTS = 3;
    public static final int MAX_SLOTS = 6;
    public static final int INITIAL_SLOT_PARTICLES = 4096;
    public static final int MAX_SLOT_PARTICLES = 65536;
    public static final int CAMERA_UBO_PAYLOAD_BYTES = 64; // 4 x vec4 (std140)
    public static final int INITIAL_CAMERA_ENTRIES_PER_SLOT = 16;

    private static final int MIN_TAIL_FILL_PARTICLES = 256;

    public interface BufferWriter {
        void write(ByteBuffer dst);
    }

    public interface BufferBackend<B, F> {
        int minUniformOffsetAlignment();

        B createInstanceBuffer(String label, long byteSize);

        B createUniformBuffer(String label, long byteSize);

        void writeBuffer(B buffer, long byteOffset, long byteLength, BufferWriter writer);

        void closeBuffer(B buffer);

        F createFence();

        boolean awaitFence(F fence, long timeoutNanos);

        void closeFence(F fence);
    }

    public record BufferSlice<B>(B buffer, long byteOffset, long byteLength) {}

    public record InstanceChunk<B>(B buffer, long byteOffset, long byteLength, int instanceCount) {}

    private static final class SharedFence<F> {
        private final F fence;
        private boolean signaled;
        private boolean closed;
        private int refCount;

        SharedFence(F fence) {
            this.fence = fence;
        }

        void retain() {
            this.refCount++;
        }

        boolean isSignaled(BufferBackend<?, F> backend) {
            if (signaled) {
                return true;
            }
            if (backend.awaitFence(fence, 0L)) {
                signaled = true;
                return true;
            }
            return false;
        }

        void release(BufferBackend<?, F> backend) {
            this.refCount--;
            if (this.refCount <= 0 && !closed) {
                closed = true;
                backend.closeFence(fence);
            }
        }
    }

    private static final class PendingRetirement<B, F> {
        final B buffer;
        final SharedFence<F> fence;

        PendingRetirement(B buffer, SharedFence<F> fence) {
            this.buffer = buffer;
            this.fence = fence;
            this.fence.retain();
        }
    }

    private static final class FrameSlot<B, F> {
        final int id;
        B instanceBuffer;
        int instanceCapacity;
        int cursorParticles;

        B cameraBuffer;
        int cameraCapacity;
        int cameraCursor;

        final float[] lastCameraBasis12 = new float[12];
        boolean hasLastCamera;
        BufferSlice<B> lastCameraSlice;

        boolean touched;
        SharedFence<F> fence;

        FrameSlot(int id) {
            this.id = id;
        }
    }

    private final BufferBackend<B, F> backend;
    private final int alignedCameraStride;
    private final List<FrameSlot<B, F>> slots = new ArrayList<>(MAX_SLOTS);
    private final List<B> activeFrameOverflowBuffers = new ArrayList<>();
    private final List<PendingRetirement<B, F>> pendingRetirements = new ArrayList<>();

    // Camera deduplication scratch used when all MAX_SLOTS are busy (ephemeral overflow frame)
    private final float[] ephemeralLastCameraBasis12 = new float[12];
    private boolean ephemeralHasLastCamera;
    private BufferSlice<B> ephemeralLastCameraSlice;

    private int activeSlotIndex = -1;
    private FrameSlot<B, F> activeSlot;
    private boolean frameActive;
    private int highWaterParticles = INITIAL_SLOT_PARTICLES;
    private boolean closed;

    // Diagnostics / test observability counters
    private int totalEphemeralFrames;
    private int totalSlotExpansions;
    private int totalOverflowChunks;

    public ParticleInstanceRingBuffer(BufferBackend<B, F> backend) {
        this.backend = backend;
        int align = Math.max(1, backend.minUniformOffsetAlignment());
        this.alignedCameraStride = alignUp(CAMERA_UBO_PAYLOAD_BYTES, align);
    }

    public static ParticleInstanceRingBuffer<GpuBuffer, GpuFence> createRenderPearl() {
        return new ParticleInstanceRingBuffer<>(new RenderPearlBackend());
    }

    /**
     * Begins a frame, acquiring an idle ring slot via non-blocking fence polling (or entering
     * ephemeral overflow mode if all {@link #MAX_SLOTS} are still busy) and reclaiming any
     * completed retired overflow buffers.
     */
    public void beginFrame() {
        if (closed) {
            throw new IllegalStateException("ParticleInstanceRingBuffer is closed");
        }
        if (frameActive) {
            // Previous frame aborted before endFrame(); fence it safely before rotating.
            endFrame();
        }
        reclaimRetiredBuffers();

        FrameSlot<B, F> chosen = tryAcquireIdleSlot();
        if (chosen != null) {
            chosen.cursorParticles = 0;
            chosen.cameraCursor = 0;
            chosen.hasLastCamera = false;
            chosen.lastCameraSlice = null;
            chosen.touched = false;
            this.activeSlot = chosen;
        } else {
            // All MAX_SLOTS are still busy (e.g. >6 renders inside one submit): never block on a
            // fence that may belong to the current submit; allocate temporary fence-retired buffers.
            this.activeSlot = null;
            this.ephemeralHasLastCamera = false;
            this.ephemeralLastCameraSlice = null;
            this.totalEphemeralFrames++;
        }
        this.frameActive = true;
    }

    public boolean isFrameActive() {
        return frameActive;
    }

    /**
     * Uploads the 4x vec3 billboard camera basis (64 B std140) into the active slot's UBO
     * (or an ephemeral frame-retired UBO if all persistent slots are busy), deduplicating
     * consecutive identical bases within the same frame.
     */
    public BufferSlice<B> uploadCameraBasis(float[] basis12) {
        ensureFrameActive();
        FrameSlot<B, F> slot = this.activeSlot;
        if (slot == null) {
            if (ephemeralHasLastCamera && arraysEqual12(ephemeralLastCameraBasis12, basis12)) {
                return ephemeralLastCameraSlice;
            }
            B tempUbo = backend.createUniformBuffer(
                    "Borealium Instanced Particle Camera Ephemeral",
                    alignedCameraStride
            );
            activeFrameOverflowBuffers.add(tempUbo);
            backend.writeBuffer(tempUbo, 0L, CAMERA_UBO_PAYLOAD_BYTES, dst -> writeCameraBasis(dst, basis12));
            System.arraycopy(basis12, 0, ephemeralLastCameraBasis12, 0, 12);
            ephemeralHasLastCamera = true;
            ephemeralLastCameraSlice = new BufferSlice<>(tempUbo, 0L, CAMERA_UBO_PAYLOAD_BYTES);
            return ephemeralLastCameraSlice;
        }

        if (slot.hasLastCamera && arraysEqual12(slot.lastCameraBasis12, basis12)) {
            return slot.lastCameraSlice;
        }
        ensureCameraBuffer(slot);

        B targetBuffer;
        long offset;
        if (slot.cameraCursor < slot.cameraCapacity) {
            targetBuffer = slot.cameraBuffer;
            offset = (long) slot.cameraCursor * alignedCameraStride;
            slot.cameraCursor++;
        } else {
            // Overflow UBO for exotic multi-camera frames (>16 distinct cameras in one frame)
            targetBuffer = backend.createUniformBuffer(
                    "Borealium Instanced Particle Camera Overflow",
                    alignedCameraStride
            );
            activeFrameOverflowBuffers.add(targetBuffer);
            offset = 0L;
        }

        backend.writeBuffer(targetBuffer, offset, CAMERA_UBO_PAYLOAD_BYTES, dst -> writeCameraBasis(dst, basis12));
        slot.touched = true;

        System.arraycopy(basis12, 0, slot.lastCameraBasis12, 0, 12);
        slot.hasLastCamera = true;
        slot.lastCameraSlice = new BufferSlice<>(targetBuffer, offset, CAMERA_UBO_PAYLOAD_BYTES);
        return slot.lastCameraSlice;
    }

    /**
     * Uploads {@code instanceCount} packed 40-byte particle instances from {@code packedWords}
     * into the active ring slot (or chunked overflow buffers for bursts &gt; {@link #MAX_SLOT_PARTICLES}
     * or ephemeral frames), appending resulting immutable draw chunks into {@code outChunks}.
     */
    public void uploadBucket(int[] packedWords, int instanceCount, List<InstanceChunk<B>> outChunks) {
        ensureFrameActive();
        if (instanceCount <= 0) {
            return;
        }

        FrameSlot<B, F> slot = this.activeSlot;
        int srcOffset = 0;
        int remaining = instanceCount;

        if (slot != null) {
            int projectedFrameParticles = slot.cursorParticles + instanceCount;
            if (projectedFrameParticles > highWaterParticles) {
                highWaterParticles = Math.min(MAX_SLOT_PARTICLES, nextPowerOfTwo(projectedFrameParticles));
            }

            // Grow idle slot buffer cleanly before first write of the frame (slot fence already signaled).
            if (slot.cursorParticles == 0) {
                int desired = Math.min(MAX_SLOT_PARTICLES, Math.max(highWaterParticles, nextPowerOfTwo(instanceCount)));
                ensureSlotInstanceCapacity(slot, desired);
            } else if (slot.instanceBuffer == null) {
                ensureSlotInstanceCapacity(slot, highWaterParticles);
            }

            // First try to write into the active persistent slot buffer.
            int slotAvailable = slot.instanceCapacity - slot.cursorParticles;
            if (slotAvailable > 0 && (remaining <= slotAvailable || slotAvailable >= MIN_TAIL_FILL_PARTICLES)) {
                int toCopy = Math.min(remaining, slotAvailable);
                long byteOffset = (long) slot.cursorParticles * InstancedParticleFormat.STRIDE_BYTES;
                long byteLength = (long) toCopy * InstancedParticleFormat.STRIDE_BYTES;
                final int copySrcOffset = srcOffset;
                final int copyCount = toCopy;
                backend.writeBuffer(slot.instanceBuffer, byteOffset, byteLength,
                        dst -> InstancedParticleFormat.copyInstancesToBuffer(packedWords, copySrcOffset, copyCount, dst, 0));
                slot.cursorParticles += toCopy;
                slot.touched = true;
                outChunks.add(new InstanceChunk<>(slot.instanceBuffer, byteOffset, byteLength, toCopy));
                srcOffset += toCopy;
                remaining -= toCopy;
            }
        } else if (instanceCount > highWaterParticles) {
            highWaterParticles = Math.min(MAX_SLOT_PARTICLES, nextPowerOfTwo(instanceCount));
        }

        // Spill any excess (e.g. >65,536 particles, mid-frame burst, or ephemeral frame when all
        // MAX_SLOTS are busy) into chunked overflow buffers capped at MAX_SLOT_PARTICLES per chunk,
        // fence-retired at endFrame().
        while (remaining > 0) {
            int chunkCount = Math.min(remaining, MAX_SLOT_PARTICLES);
            long chunkBytes = (long) chunkCount * InstancedParticleFormat.STRIDE_BYTES;
            B overflow = backend.createInstanceBuffer(
                    "Borealium Instanced Particles Overflow (" + chunkCount + ")",
                    chunkBytes
            );
            activeFrameOverflowBuffers.add(overflow);
            totalOverflowChunks++;

            final int copySrcOffset = srcOffset;
            final int copyCount = chunkCount;
            backend.writeBuffer(overflow, 0L, chunkBytes,
                    dst -> InstancedParticleFormat.copyInstancesToBuffer(packedWords, copySrcOffset, copyCount, dst, 0));
            if (slot != null) {
                slot.touched = true;
            }
            outChunks.add(new InstanceChunk<>(overflow, 0L, chunkBytes, chunkCount));
            srcOffset += chunkCount;
            remaining -= chunkCount;
        }
    }

    /**
     * Marks the end of GPU draw submission for the current frame by attaching a GPU fence to the
     * active ring slot and any overflow buffers allocated during this frame.
     */
    public void endFrame() {
        if (!frameActive) {
            return;
        }
        FrameSlot<B, F> slot = this.activeSlot;
        boolean needsFence = (slot != null && slot.touched) || !activeFrameOverflowBuffers.isEmpty();
        if (needsFence) {
            SharedFence<F> sharedFence = new SharedFence<>(backend.createFence());
            if (slot != null && slot.touched) {
                if (slot.fence != null) {
                    slot.fence.release(backend);
                }
                sharedFence.retain();
                slot.fence = sharedFence;
            }
            if (!activeFrameOverflowBuffers.isEmpty()) {
                for (B overflow : activeFrameOverflowBuffers) {
                    pendingRetirements.add(new PendingRetirement<>(overflow, sharedFence));
                }
                activeFrameOverflowBuffers.clear();
            }
        }
        this.activeSlot = null;
        this.ephemeralHasLastCamera = false;
        this.ephemeralLastCameraSlice = null;
        this.frameActive = false;
    }

    /**
     * Releases all GPU buffers and fences without blocking on any fence.
     *
     * <p>RenderPearl's {@code VulkanGpuBuffer$Direct.close()} queues destruction via
     * {@code VulkanCommandEncoder.queueForDestroy} and {@code GlBuffer$Direct.close()} issues
     * deferred {@code glDeleteBuffers}, so closing buffers without awaiting a current-submit fence
     * is both hazard-free and immune to {@code IllegalStateException} during mid-frame teardown.</p>
     */
    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        frameActive = false;
        activeSlot = null;
        ephemeralHasLastCamera = false;
        ephemeralLastCameraSlice = null;

        for (B overflow : activeFrameOverflowBuffers) {
            backend.closeBuffer(overflow);
        }
        activeFrameOverflowBuffers.clear();

        for (PendingRetirement<B, F> pending : pendingRetirements) {
            backend.closeBuffer(pending.buffer);
            pending.fence.release(backend);
        }
        pendingRetirements.clear();

        for (FrameSlot<B, F> slot : slots) {
            if (slot.fence != null) {
                slot.fence.release(backend);
                slot.fence = null;
            }
            if (slot.instanceBuffer != null) {
                backend.closeBuffer(slot.instanceBuffer);
                slot.instanceBuffer = null;
            }
            if (slot.cameraBuffer != null) {
                backend.closeBuffer(slot.cameraBuffer);
                slot.cameraBuffer = null;
            }
        }
        slots.clear();
    }

    // --- Test / telemetry accessors ---

    public int slotCount() {
        return slots.size();
    }

    public int activeSlotIndex() {
        return activeSlotIndex;
    }

    public int pendingRetirementCount() {
        return pendingRetirements.size();
    }

    public int totalEphemeralFrames() {
        return totalEphemeralFrames;
    }

    public int totalSlotExpansions() {
        return totalSlotExpansions;
    }

    public int totalOverflowChunks() {
        return totalOverflowChunks;
    }

    public int alignedCameraStride() {
        return alignedCameraStride;
    }

    // --- Internals ---

    private void ensureFrameActive() {
        if (closed) {
            throw new IllegalStateException("ParticleInstanceRingBuffer is closed");
        }
        if (!frameActive) {
            beginFrame();
        }
    }

    /**
     * Polls existing slots non-blockingly ({@code timeout = 0}), expanding up to {@link #MAX_SLOTS}
     * if needed, or returns {@code null} to trigger ephemeral overflow mode when all slots are busy.
     */
    private FrameSlot<B, F> tryAcquireIdleSlot() {
        if (slots.size() < INITIAL_SLOTS) {
            int idx = slots.size();
            FrameSlot<B, F> fresh = new FrameSlot<>(idx);
            slots.add(fresh);
            activeSlotIndex = idx;
            return fresh;
        }

        // Round-robin non-blocking poll starting from next slot to preserve FIFO ordering.
        int count = slots.size();
        for (int step = 1; step <= count; step++) {
            int candidateIdx = (activeSlotIndex + step) % count;
            FrameSlot<B, F> candidate = slots.get(candidateIdx);
            if (candidate.fence == null || candidate.fence.isSignaled(backend)) {
                if (candidate.fence != null) {
                    candidate.fence.release(backend);
                    candidate.fence = null;
                }
                activeSlotIndex = candidateIdx;
                return candidate;
            }
        }

        // All existing slots are still busy on GPU: expand ring up to MAX_SLOTS.
        if (count < MAX_SLOTS) {
            FrameSlot<B, F> expanded = new FrameSlot<>(count);
            slots.add(expanded);
            totalSlotExpansions++;
            activeSlotIndex = count;
            return expanded;
        }

        // At MAX_SLOTS cap: never wait on a fence (which throws if created in the current submit).
        return null;
    }

    private void ensureSlotInstanceCapacity(FrameSlot<B, F> slot, int desiredParticles) {
        int clamped = Math.max(INITIAL_SLOT_PARTICLES, Math.min(MAX_SLOT_PARTICLES, desiredParticles));
        if (slot.instanceBuffer != null && slot.instanceCapacity >= clamped) {
            return;
        }
        // Safe to close immediately: tryAcquireIdleSlot already verified slot.fence is signaled and cursor==0.
        if (slot.instanceBuffer != null) {
            backend.closeBuffer(slot.instanceBuffer);
            slot.instanceBuffer = null;
            slot.instanceCapacity = 0;
        }
        long bytes = (long) clamped * InstancedParticleFormat.STRIDE_BYTES;
        slot.instanceBuffer = backend.createInstanceBuffer(
                "Borealium Instanced Particles Ring #" + slot.id + " (" + clamped + ")",
                bytes
        );
        slot.instanceCapacity = clamped;
    }

    private void ensureCameraBuffer(FrameSlot<B, F> slot) {
        if (slot.cameraBuffer != null) {
            return;
        }
        slot.cameraCapacity = INITIAL_CAMERA_ENTRIES_PER_SLOT;
        long bytes = (long) slot.cameraCapacity * alignedCameraStride;
        slot.cameraBuffer = backend.createUniformBuffer(
                "Borealium Instanced Particle Camera Ring #" + slot.id,
                bytes
        );
    }

    private void reclaimRetiredBuffers() {
        if (pendingRetirements.isEmpty()) {
            return;
        }
        Iterator<PendingRetirement<B, F>> it = pendingRetirements.iterator();
        while (it.hasNext()) {
            PendingRetirement<B, F> pending = it.next();
            if (pending.fence.isSignaled(backend)) {
                backend.closeBuffer(pending.buffer);
                pending.fence.release(backend);
                it.remove();
            }
        }
    }

    private static void writeCameraBasis(ByteBuffer dst, float[] basis12) {
        if (dst.isDirect() && ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN) {
            long addr = MemoryUtil.memAddress(dst);
            // vec4 BasisRightXYZ
            MemoryUtil.memPutFloat(addr + 0L, basis12[0]);
            MemoryUtil.memPutFloat(addr + 4L, basis12[1]);
            MemoryUtil.memPutFloat(addr + 8L, basis12[2]);
            MemoryUtil.memPutFloat(addr + 12L, 0.0F);
            // vec4 BasisUpXYZ
            MemoryUtil.memPutFloat(addr + 16L, basis12[3]);
            MemoryUtil.memPutFloat(addr + 20L, basis12[4]);
            MemoryUtil.memPutFloat(addr + 24L, basis12[5]);
            MemoryUtil.memPutFloat(addr + 28L, 0.0F);
            // vec4 BasisRightY
            MemoryUtil.memPutFloat(addr + 32L, basis12[6]);
            MemoryUtil.memPutFloat(addr + 36L, basis12[7]);
            MemoryUtil.memPutFloat(addr + 40L, basis12[8]);
            MemoryUtil.memPutFloat(addr + 44L, 0.0F);
            // vec4 BasisUpY
            MemoryUtil.memPutFloat(addr + 48L, basis12[9]);
            MemoryUtil.memPutFloat(addr + 52L, basis12[10]);
            MemoryUtil.memPutFloat(addr + 56L, basis12[11]);
            MemoryUtil.memPutFloat(addr + 60L, 0.0F);
            return;
        }
        ByteOrder prev = dst.order();
        dst.order(ByteOrder.LITTLE_ENDIAN);
        try {
            int p = dst.position();
            dst.putFloat(p + 0, basis12[0]);
            dst.putFloat(p + 4, basis12[1]);
            dst.putFloat(p + 8, basis12[2]);
            dst.putFloat(p + 12, 0.0F);
            dst.putFloat(p + 16, basis12[3]);
            dst.putFloat(p + 20, basis12[4]);
            dst.putFloat(p + 24, basis12[5]);
            dst.putFloat(p + 28, 0.0F);
            dst.putFloat(p + 32, basis12[6]);
            dst.putFloat(p + 36, basis12[7]);
            dst.putFloat(p + 40, basis12[8]);
            dst.putFloat(p + 44, 0.0F);
            dst.putFloat(p + 48, basis12[9]);
            dst.putFloat(p + 52, basis12[10]);
            dst.putFloat(p + 56, basis12[11]);
            dst.putFloat(p + 60, 0.0F);
        } finally {
            dst.order(prev);
        }
    }

    private static boolean arraysEqual12(float[] a, float[] b) {
        for (int i = 0; i < 12; i++) {
            if (Float.floatToRawIntBits(a[i]) != Float.floatToRawIntBits(b[i])) {
                return false;
            }
        }
        return true;
    }

    private static int alignUp(int value, int alignment) {
        return ((value + alignment - 1) / alignment) * alignment;
    }

    private static int nextPowerOfTwo(int value) {
        int v = Math.max(1, value - 1);
        v |= v >>> 1;
        v |= v >>> 2;
        v |= v >>> 4;
        v |= v >>> 8;
        v |= v >>> 16;
        return (v >= (1 << 30)) ? (1 << 30) : (v + 1);
    }

    private static final class RenderPearlBackend implements BufferBackend<GpuBuffer, GpuFence> {
        private static final int INSTANCE_USAGE =
                GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_DST;
        private static final int UNIFORM_USAGE =
                GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_DST;

        @Override
        public int minUniformOffsetAlignment() {
            GpuDevice device = RenderSystem.getDevice();
            return Math.max(1, device.getDeviceInfo().limits().minUniformOffsetAlignment());
        }

        @Override
        public GpuBuffer createInstanceBuffer(String label, long byteSize) {
            return RenderSystem.getDevice().createBuffer(() -> label, INSTANCE_USAGE, byteSize);
        }

        @Override
        public GpuBuffer createUniformBuffer(String label, long byteSize) {
            return RenderSystem.getDevice().createBuffer(() -> label, UNIFORM_USAGE, byteSize);
        }

        @Override
        public void writeBuffer(GpuBuffer buffer, long byteOffset, long byteLength, BufferWriter writer) {
            try (GpuBufferSlice.MappedView view = buffer.map(byteOffset, byteLength, false, true)) {
                writer.write(view.data());
                VarHandle.storeStoreFence();
            }
        }

        @Override
        public void closeBuffer(GpuBuffer buffer) {
            if (buffer != null && !buffer.isClosed()) {
                buffer.close();
            }
        }

        @Override
        public GpuFence createFence() {
            return RenderSystem.getDevice().createCommandEncoder().createFence();
        }

        @Override
        public boolean awaitFence(GpuFence fence, long timeoutNanos) {
            return fence.awaitCompletion(timeoutNanos);
        }

        @Override
        public void closeFence(GpuFence fence) {
            if (fence != null) {
                fence.close();
            }
        }
    }
}
