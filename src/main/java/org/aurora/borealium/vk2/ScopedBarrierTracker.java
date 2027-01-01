package org.aurora.borealium.vk2;

import java.util.Arrays;

/**
 * Producer-to-consumer {@code VkMemoryBarrier2} dependency tracker and buffer-copy
 * interval overlap detector.
 *
 * <p>Eliminates global {@code ALL_COMMANDS -> ALL_COMMANDS} pipeline stalls by:
 * <ul>
 *   <li>Batching disjoint {@code writeToBuffer}/{@code copyToBuffer} calls with zero
 *       inter-copy barriers so Honeykrisp's {@code hk_copy_pending} 1 MiB batcher stays open.</li>
 *   <li>Detecting RAW, WAW, and WAR range overlaps within a copy batch and emitting only a
 *       narrow {@code COPY -> COPY} barrier on real overlap.</li>
 *   <li>Tracking buffers read by active render passes and emitting a lightweight execution-only
 *       WAR barrier before overwriting a previously read buffer in the same command buffer.</li>
 *   <li>Emitting {@code HK_M5_MERGE_DEP_LOCAL} ({@code BY_REGION_BIT}) attachment-local
 *       barriers between back-to-back render passes sharing attachments, and narrow
 *       attachment-to-shader barriers when an attachment transitions to sampled read.</li>
 *   <li>Always mapping {@code sgvulkanite}'s {@code 0x300} storage-usage buffers (and unknown
 *       usage bits) to include {@code SHADER_STORAGE_READ_BIT} and {@code MESH_SHADER_BIT_EXT}
 *       when mesh shaders are active.</li>
 * </ul>
 */
public final class ScopedBarrierTracker {
    // Vulkan Synchronization2 stage masks (KHRSynchronization2)
    public static final long STAGE_NONE = 0L;
    public static final long STAGE_DRAW_INDIRECT = 0x00000002L;
    public static final long STAGE_VERTEX_SHADER = 0x00000008L;
    public static final long STAGE_FRAGMENT_SHADER = 0x00000080L;
    public static final long STAGE_EARLY_FRAGMENT_TESTS = 0x00000100L;
    public static final long STAGE_LATE_FRAGMENT_TESTS = 0x00000200L;
    public static final long STAGE_COLOR_ATTACHMENT_OUTPUT = 0x00000400L;
    public static final long STAGE_COMPUTE_SHADER = 0x00000800L;
    public static final long STAGE_TRANSFER = 0x00001000L;
    public static final long STAGE_HOST = 0x00004000L;
    public static final long STAGE_ALL_GRAPHICS = 0x00008000L;
    public static final long STAGE_ALL_COMMANDS = 0x00010000L;
    public static final long STAGE_MESH_SHADER_EXT = 0x00100000L;
    public static final long STAGE_COPY = 0x100000000L;
    public static final long STAGE_BLIT = 0x400000000L;
    public static final long STAGE_CLEAR = 0x800000000L;
    public static final long STAGE_INDEX_INPUT = 0x1000000000L;
    public static final long STAGE_VERTEX_ATTRIBUTE_INPUT = 0x2000000000L;

    // Vulkan Synchronization2 access masks
    public static final long ACCESS_NONE = 0L;
    public static final long ACCESS_INDIRECT_COMMAND_READ = 0x00000001L;
    public static final long ACCESS_INDEX_READ = 0x00000002L;
    public static final long ACCESS_VERTEX_ATTRIBUTE_READ = 0x00000004L;
    public static final long ACCESS_UNIFORM_READ = 0x00000008L;
    public static final long ACCESS_SHADER_READ = 0x00000020L;
    public static final long ACCESS_COLOR_ATTACHMENT_READ = 0x00000080L;
    public static final long ACCESS_COLOR_ATTACHMENT_WRITE = 0x00000100L;
    public static final long ACCESS_DEPTH_STENCIL_ATTACHMENT_READ = 0x00000200L;
    public static final long ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE = 0x00000400L;
    public static final long ACCESS_TRANSFER_READ = 0x00000800L;
    public static final long ACCESS_TRANSFER_WRITE = 0x00001000L;
    public static final long ACCESS_HOST_READ = 0x00002000L;
    public static final long ACCESS_MEMORY_READ = 0x00008000L;
    public static final long ACCESS_MEMORY_WRITE = 0x00010000L;
    public static final long ACCESS_SHADER_SAMPLED_READ = 0x100000000L;
    public static final long ACCESS_SHADER_STORAGE_READ = 0x200000000L;

    // Dependency flags
    public static final int DEP_NONE = 0;
    public static final int DEP_BY_REGION_BIT = 0x00000001;

    // RenderPearl GpuBuffer usage bit constants
    public static final int USAGE_COPY_DST = 8;
    public static final int USAGE_COPY_SRC = 16;
    public static final int USAGE_VERTEX = 32;
    public static final int USAGE_INDEX = 64;
    public static final int USAGE_UNIFORM = 128;
    public static final int USAGE_UNIFORM_TEXEL_BUFFER = 256;
    public static final int USAGE_INDIRECT_PARAMETERS = 512;
    /** sgvulkanite VulkanConstMixin ORs VK_BUFFER_USAGE_STORAGE_BUFFER_BIT when (usage & 0x300) != 0. */
    public static final int SGVULKANITE_STORAGE_USAGE_MASK = 0x300;

    public static final long ATTACHMENT_STAGES =
            STAGE_COLOR_ATTACHMENT_OUTPUT | STAGE_EARLY_FRAGMENT_TESTS | STAGE_LATE_FRAGMENT_TESTS;
    public static final long ATTACHMENT_WRITE_ACCESS =
            ACCESS_COLOR_ATTACHMENT_WRITE | ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE;
    public static final long ATTACHMENT_RW_ACCESS =
            ACCESS_COLOR_ATTACHMENT_READ
                    | ACCESS_COLOR_ATTACHMENT_WRITE
                    | ACCESS_DEPTH_STENCIL_ATTACHMENT_READ
                    | ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE;

    public static final BarrierSpec GLOBAL_BARRIER = new BarrierSpec(
            STAGE_ALL_COMMANDS,
            ACCESS_MEMORY_READ | ACCESS_MEMORY_WRITE,
            STAGE_ALL_COMMANDS,
            ACCESS_MEMORY_READ | ACCESS_MEMORY_WRITE,
            DEP_NONE);

    public static final BarrierSpec LOCAL_ATTACHMENT_MERGE_BARRIER = new BarrierSpec(
            ATTACHMENT_STAGES,
            ATTACHMENT_WRITE_ACCESS,
            ATTACHMENT_STAGES,
            ATTACHMENT_RW_ACCESS,
            DEP_BY_REGION_BIT);

    private static final int MAX_TRACKED_COPY_RANGES = 64;
    private static final int MAX_TRACKED_READ_BUFFERS = 64;
    private static final int MAX_TRACKED_IMAGES = 32;

    // Narrow-consumer synchronization bitmasks so narrow barriers (copy / compute / blit)
    // never erase pending dirty state needed by other downstream consumers (e.g. graphics passes).
    private static final int CONSUMER_COPY = 1;
    private static final int CONSUMER_COMPUTE = 2;
    private static final int CONSUMER_BLIT = 4;

    public record BarrierSpec(
            long srcStageMask,
            long srcAccessMask,
            long dstStageMask,
            long dstAccessMask,
            int dependencyFlags) {
        public static final BarrierSpec NONE = new BarrierSpec(0L, 0L, 0L, 0L, DEP_NONE);

        public boolean isEmpty() {
            return srcStageMask == 0L && dstStageMask == 0L;
        }
    }

    // Pending buffer copy/write batch (dst ranges written and src ranges read in this batch)
    private final long[] batchDstBufs = new long[MAX_TRACKED_COPY_RANGES];
    private final long[] batchDstStarts = new long[MAX_TRACKED_COPY_RANGES];
    private final long[] batchDstEnds = new long[MAX_TRACKED_COPY_RANGES];
    private final long[] batchSrcBufs = new long[MAX_TRACKED_COPY_RANGES];
    private final long[] batchSrcStarts = new long[MAX_TRACKED_COPY_RANGES];
    private final long[] batchSrcEnds = new long[MAX_TRACKED_COPY_RANGES];
    private int batchCopyCount = 0;
    private boolean pendingBufferTransfer = false;
    private int pendingDstBufferUsageMask = 0;
    private int pendingBufSyncedMask = 0;

    // Buffers read by graphics/compute passes since the last execution barrier into COPY
    private final long[] readBuffers = new long[MAX_TRACKED_READ_BUFFERS];
    private int readBufferCount = 0;
    private boolean readBuffersOverflowed = false;

    // Images written by prior render passes that have not yet been made visible to shader/transfer reads
    private final long[] dirtyAttachments = new long[MAX_TRACKED_IMAGES];
    private int dirtyAttachmentCount = 0;
    private boolean dirtyAttachmentsOverflowed = false;
    private int dirtyAttachmentsSyncedMask = 0;

    // Images written by transfer/clear ops that have not yet been made visible to shaders/attachments
    private boolean pendingTextureTransferWrite = false;
    private long pendingTextureTransferSrcStages = 0L;
    private final long[] pendingTexWriteImages = new long[MAX_TRACKED_IMAGES];
    private int pendingTexWriteImageCount = 0;
    private boolean pendingTexWriteImagesOverflowed = false;
    private int pendingTexSyncedMask = 0;

    // Images sampled by prior passes (for WAR before writeToTexture / copyToTexture)
    private final long[] sampledImages = new long[MAX_TRACKED_IMAGES];
    private int sampledImageCount = 0;
    private boolean sampledImagesOverflowed = false;

    // Reusable scratch output for zero-allocation hot-path barrier computation
    private final long[] tmpConsumer2 = new long[2];
    private long lastSrcStageMask;
    private long lastSrcAccessMask;
    private long lastDstStageMask;
    private long lastDstAccessMask;
    private int lastDependencyFlags;

    public long lastSrcStageMask() {
        return lastSrcStageMask;
    }

    public long lastSrcAccessMask() {
        return lastSrcAccessMask;
    }

    public long lastDstStageMask() {
        return lastDstStageMask;
    }

    public long lastDstAccessMask() {
        return lastDstAccessMask;
    }

    public int lastDependencyFlags() {
        return lastDependencyFlags;
    }

    private boolean setLastBarrier(
            long srcStageMask,
            long srcAccessMask,
            long dstStageMask,
            long dstAccessMask,
            int dependencyFlags) {
        this.lastSrcStageMask = srcStageMask;
        this.lastSrcAccessMask = srcAccessMask;
        this.lastDstStageMask = dstStageMask;
        this.lastDstAccessMask = dstAccessMask;
        this.lastDependencyFlags = dependencyFlags;
        return srcStageMask != 0L || dstStageMask != 0L;
    }

    private BarrierSpec toBarrierSpec(boolean hasBarrier) {
        if (!hasBarrier) {
            return BarrierSpec.NONE;
        }
        if (lastDependencyFlags == DEP_BY_REGION_BIT
                && lastSrcStageMask == ATTACHMENT_STAGES
                && lastSrcAccessMask == ATTACHMENT_WRITE_ACCESS
                && lastDstStageMask == ATTACHMENT_STAGES
                && lastDstAccessMask == ATTACHMENT_RW_ACCESS) {
            return LOCAL_ATTACHMENT_MERGE_BARRIER;
        }
        return new BarrierSpec(
                lastSrcStageMask,
                lastSrcAccessMask,
                lastDstStageMask,
                lastDstAccessMask,
                lastDependencyFlags);
    }

    public boolean hasPendingBufferTransfer() {
        return pendingBufferTransfer;
    }

    public int batchCopyCount() {
        return batchCopyCount;
    }

    public boolean hasDirtyAttachments() {
        return dirtyAttachmentCount > 0 || dirtyAttachmentsOverflowed;
    }

    public boolean isAttachmentDirtyForShaderRead(long vkImage) {
        if (dirtyAttachmentsOverflowed) {
            return true;
        }
        for (int i = 0; i < dirtyAttachmentCount; i++) {
            if (dirtyAttachments[i] == vkImage) {
                return true;
            }
        }
        return false;
    }

    public void recordBufferRead(long vkBuffer) {
        if (vkBuffer == 0L || readBuffersOverflowed) {
            return;
        }
        for (int i = 0; i < readBufferCount; i++) {
            if (readBuffers[i] == vkBuffer) {
                return;
            }
        }
        if (readBufferCount < MAX_TRACKED_READ_BUFFERS) {
            readBuffers[readBufferCount++] = vkBuffer;
        } else {
            readBuffersOverflowed = true;
        }
    }

    public void recordImageSampled(long vkImage) {
        if (vkImage == 0L || sampledImagesOverflowed) {
            return;
        }
        for (int i = 0; i < sampledImageCount; i++) {
            if (sampledImages[i] == vkImage) {
                return;
            }
        }
        if (sampledImageCount < MAX_TRACKED_IMAGES) {
            sampledImages[sampledImageCount++] = vkImage;
        } else {
            sampledImagesOverflowed = true;
        }
    }

    /**
     * Checks whether a {@code vkCmdCopyBuffer} ({@code writeToBuffer} / {@code copyToBuffer})
     * needs a barrier BEFORE recording the copy.
     *
     * <p>Returns {@link BarrierSpec#NONE} for disjoint copies in the same batch so Honeykrisp's
     * {@code hk_copy_pending} batcher stays open. Emits a narrow {@code COPY -> COPY} barrier
     * on RAW/WAW/WAR overlap within the batch, and an execution-only WAR barrier if {@code dstBuf}
     * was read by a prior render pass in the same command buffer.
     */
    public boolean computeBeforeBufferTransfer(
            long srcBuf,
            long srcOffset,
            long dstBuf,
            long dstOffset,
            long size,
            int dstUsageMask,
            boolean meshShaderEnabled) {
        if (!VulkanFastPathConfig.isScopedBarriersEnabled() || size <= 0L) {
            return false;
        }

        long srcEnd = safeEnd(srcOffset, size);
        long dstEnd = safeEnd(dstOffset, size);

        long srcStages = 0L;
        long srcAccess = 0L;
        long dstStages = 0L;
        long dstAccess = 0L;

        // 1. WAR against prior graphics/compute reads of dstBuf in this CB
        if (wasBufferRead(dstBuf)) {
            srcStages |= STAGE_VERTEX_ATTRIBUTE_INPUT
                    | STAGE_INDEX_INPUT
                    | STAGE_DRAW_INDIRECT
                    | STAGE_VERTEX_SHADER
                    | STAGE_FRAGMENT_SHADER
                    | STAGE_COMPUTE_SHADER;
            if (meshShaderEnabled) {
                srcStages |= STAGE_MESH_SHADER_EXT;
            }
            dstStages |= STAGE_COPY;
            // Pure execution dependency (srcAccess=0, dstAccess=0) satisfies WAR per Vulkan spec
            clearReadBuffers();
        }

        // 2. Intra-batch overlap check (RAW: new src overlaps prior dst; WAW: new dst overlaps prior dst;
        //    WAR: new dst overlaps prior src) or batch tracking table full
        boolean overlap = batchCopyCount >= MAX_TRACKED_COPY_RANGES;
        if (!overlap && batchCopyCount > 0) {
            for (int i = 0; i < batchCopyCount; i++) {
                boolean rawOverlap = srcBuf != 0L
                        && batchDstBufs[i] == srcBuf
                        && rangesOverlap(srcOffset, srcEnd, batchDstStarts[i], batchDstEnds[i]);
                boolean wawOverlap = dstBuf != 0L
                        && batchDstBufs[i] == dstBuf
                        && rangesOverlap(dstOffset, dstEnd, batchDstStarts[i], batchDstEnds[i]);
                boolean warOverlap = dstBuf != 0L
                        && batchSrcBufs[i] == dstBuf
                        && rangesOverlap(dstOffset, dstEnd, batchSrcStarts[i], batchSrcEnds[i]);
                if (rawOverlap || wawOverlap || warOverlap) {
                    overlap = true;
                    break;
                }
            }
        }

        if (overlap) {
            srcStages |= STAGE_COPY;
            srcAccess |= ACCESS_TRANSFER_WRITE;
            dstStages |= STAGE_COPY;
            dstAccess |= ACCESS_TRANSFER_READ | ACCESS_TRANSFER_WRITE;
            // Starting a fresh copy-batch wave; note pendingBufferTransfer stays true until graphics flush
            batchCopyCount = 0;
        }

        if (srcStages == 0L) {
            return false;
        }
        return setLastBarrier(srcStages, srcAccess, dstStages, dstAccess, DEP_NONE);
    }

    public BarrierSpec beforeBufferTransfer(
            long srcBuf,
            long srcOffset,
            long dstBuf,
            long dstOffset,
            long size,
            int dstUsageMask,
            boolean meshShaderEnabled) {
        return toBarrierSpec(computeBeforeBufferTransfer(
                srcBuf, srcOffset, dstBuf, dstOffset, size, dstUsageMask, meshShaderEnabled));
    }

    /**
     * Records a completed {@code vkCmdCopyBuffer} into the active batch instead of emitting a
     * post-copy global barrier.
     */
    public void afterBufferTransfer(
            long srcBuf,
            long srcOffset,
            long dstBuf,
            long dstOffset,
            long size,
            int dstUsageMask) {
        if (!VulkanFastPathConfig.isScopedBarriersEnabled()) {
            return;
        }
        if (size <= 0L) {
            return;
        }
        pendingBufferTransfer = true;
        pendingDstBufferUsageMask |= dstUsageMask;
        pendingBufSyncedMask = 0;
        if (batchCopyCount < MAX_TRACKED_COPY_RANGES) {
            batchSrcBufs[batchCopyCount] = srcBuf;
            batchSrcStarts[batchCopyCount] = srcOffset;
            batchSrcEnds[batchCopyCount] = safeEnd(srcOffset, size);
            batchDstBufs[batchCopyCount] = dstBuf;
            batchDstStarts[batchCopyCount] = dstOffset;
            batchDstEnds[batchCopyCount] = safeEnd(dstOffset, size);
            batchCopyCount++;
        }
        if (VulkanFastPathConfig.statsEnabled) {
            VulkanFastPathConfig.STAT_GLOBAL_BARRIERS_ELIMINATED.incrementAndGet();
        }
    }

    /**
     * Zero-allocation check for barrier required before {@code writeToTexture} or
     * {@code copyBufferToTexture}.
     */
    public boolean computeBeforeTextureUpload(
            long srcBuf,
            long srcOffset,
            long srcSize,
            long dstImage,
            boolean meshShaderEnabled) {
        if (!VulkanFastPathConfig.isScopedBarriersEnabled()) {
            return false;
        }
        long srcStages = 0L;
        long srcAccess = 0L;
        long dstStages = 0L;
        long dstAccess = 0L;

        // RAW if srcBuf was written in current pending buffer copy batch
        if (pendingBufferTransfer && srcBuf != 0L && overlapsAnyBatchDst(srcBuf, srcOffset, safeEnd(srcOffset, srcSize))) {
            srcStages |= STAGE_COPY;
            srcAccess |= ACCESS_TRANSFER_WRITE;
            dstStages |= STAGE_COPY;
            dstAccess |= ACCESS_TRANSFER_READ;
        }

        // WAW against dirty attachment write to dstImage
        if (isAttachmentDirtyForShaderRead(dstImage)) {
            srcStages |= ATTACHMENT_STAGES;
            srcAccess |= ATTACHMENT_WRITE_ACCESS;
            dstStages |= STAGE_COPY;
            dstAccess |= ACCESS_TRANSFER_WRITE;
        }

        // WAR against prior sampled read of dstImage
        if (wasImageSampled(dstImage)) {
            srcStages |= STAGE_VERTEX_SHADER | STAGE_FRAGMENT_SHADER | STAGE_COMPUTE_SHADER;
            if (meshShaderEnabled) {
                srcStages |= STAGE_MESH_SHADER_EXT;
            }
            dstStages |= STAGE_COPY;
            clearSampledImages();
        }

        // WAW against prior texture transfer write to this image (or overflowed tracker)
        if (isPendingTexWrite(dstImage)) {
            srcStages |= pendingTextureTransferSrcStages != 0L ? pendingTextureTransferSrcStages : STAGE_TRANSFER;
            srcAccess |= ACCESS_TRANSFER_WRITE;
            dstStages |= STAGE_COPY;
            dstAccess |= ACCESS_TRANSFER_WRITE;
        }

        if (srcStages == 0L) {
            return false;
        }
        return setLastBarrier(srcStages, srcAccess, dstStages, dstAccess, DEP_NONE);
    }

    /**
     * Barrier required before {@code writeToTexture} or {@code copyBufferToTexture}.
     */
    public BarrierSpec beforeTextureUpload(
            long srcBuf,
            long srcOffset,
            long srcSize,
            long dstImage,
            boolean meshShaderEnabled) {
        return toBarrierSpec(computeBeforeTextureUpload(srcBuf, srcOffset, srcSize, dstImage, meshShaderEnabled));
    }

    public void afterTextureUpload() {
        afterTextureUpload(0L);
    }

    public void afterTextureUpload(long dstImage) {
        if (!VulkanFastPathConfig.isScopedBarriersEnabled()) {
            return;
        }
        recordPendingTexWrite(dstImage, STAGE_COPY);
        if (VulkanFastPathConfig.statsEnabled) {
            VulkanFastPathConfig.STAT_GLOBAL_BARRIERS_ELIMINATED.incrementAndGet();
        }
    }

    /**
     * Zero-allocation check for barrier required immediately before issuing a standalone
     * {@code vkCmdClearColorImage} or {@code vkCmdClearDepthStencilImage} outside a render pass.
     */
    public boolean computeBeforeStandaloneClear(long dstImage, boolean meshShaderEnabled) {
        if (!VulkanFastPathConfig.isScopedBarriersEnabled()) {
            return false;
        }
        long srcStages = 0L;
        long srcAccess = 0L;
        long dstStages = 0L;
        long dstAccess = 0L;

        if (isAttachmentDirtyForShaderRead(dstImage)) {
            srcStages |= ATTACHMENT_STAGES;
            srcAccess |= ATTACHMENT_WRITE_ACCESS;
            dstStages |= STAGE_CLEAR;
            dstAccess |= ACCESS_TRANSFER_WRITE;
        }
        if (wasImageSampled(dstImage)) {
            srcStages |= STAGE_VERTEX_SHADER | STAGE_FRAGMENT_SHADER | STAGE_COMPUTE_SHADER;
            if (meshShaderEnabled) {
                srcStages |= STAGE_MESH_SHADER_EXT;
            }
            dstStages |= STAGE_CLEAR;
            clearSampledImages();
        }
        if (isPendingTexWrite(dstImage)) {
            srcStages |= pendingTextureTransferSrcStages != 0L ? pendingTextureTransferSrcStages : STAGE_TRANSFER;
            srcAccess |= ACCESS_TRANSFER_WRITE;
            dstStages |= STAGE_CLEAR;
            dstAccess |= ACCESS_TRANSFER_WRITE;
        }
        if (srcStages == 0L) {
            return false;
        }
        return setLastBarrier(srcStages, srcAccess, dstStages, dstAccess, DEP_NONE);
    }

    /**
     * Barrier required immediately before issuing a standalone {@code vkCmdClearColorImage}
     * or {@code vkCmdClearDepthStencilImage} outside a render pass.
     */
    public BarrierSpec beforeStandaloneClear(long dstImage, boolean meshShaderEnabled) {
        return toBarrierSpec(computeBeforeStandaloneClear(dstImage, meshShaderEnabled));
    }

    public void afterStandaloneClear() {
        afterStandaloneClear(0L);
    }

    public void afterStandaloneClear(long dstImage) {
        if (!VulkanFastPathConfig.isScopedBarriersEnabled()) {
            return;
        }
        recordPendingTexWrite(dstImage, STAGE_CLEAR);
    }

    /**
     * Zero-allocation check for barrier required before {@code copyTextureToTexture}.
     */
    public boolean computeBeforeTextureCopy(long srcImage, long dstImage, boolean meshShaderEnabled) {
        if (!VulkanFastPathConfig.isScopedBarriersEnabled()) {
            return false;
        }
        long srcStages = 0L;
        long srcAccess = 0L;
        long dstStages = 0L;
        long dstAccess = 0L;

        if (hasDirtyAttachments() && (dirtyAttachmentsSyncedMask & CONSUMER_COPY) == 0) {
            srcStages |= ATTACHMENT_STAGES;
            srcAccess |= ATTACHMENT_WRITE_ACCESS;
            dstStages |= STAGE_COPY;
            dstAccess |= ACCESS_TRANSFER_READ | ACCESS_TRANSFER_WRITE;
            dirtyAttachmentsSyncedMask |= CONSUMER_COPY;
        }
        if (isPendingTexWrite(srcImage) || isPendingTexWrite(dstImage)) {
            srcStages |= pendingTextureTransferSrcStages != 0L ? pendingTextureTransferSrcStages : STAGE_TRANSFER;
            srcAccess |= ACCESS_TRANSFER_WRITE;
            dstStages |= STAGE_COPY;
            dstAccess |= ACCESS_TRANSFER_READ | ACCESS_TRANSFER_WRITE;
        }
        if (wasImageSampled(dstImage)) {
            srcStages |= STAGE_VERTEX_SHADER | STAGE_FRAGMENT_SHADER | STAGE_COMPUTE_SHADER;
            if (meshShaderEnabled) {
                srcStages |= STAGE_MESH_SHADER_EXT;
            }
            dstStages |= STAGE_COPY;
            clearSampledImages();
        }
        if (srcStages == 0L) {
            return false;
        }
        return setLastBarrier(srcStages, srcAccess, dstStages, dstAccess, DEP_NONE);
    }

    /**
     * Barrier required before {@code copyTextureToTexture}.
     */
    public BarrierSpec beforeTextureCopy(long srcImage, long dstImage, boolean meshShaderEnabled) {
        return toBarrierSpec(computeBeforeTextureCopy(srcImage, dstImage, meshShaderEnabled));
    }

    public void afterTextureCopy() {
        afterTextureCopy(0L);
    }

    public void afterTextureCopy(long dstImage) {
        if (!VulkanFastPathConfig.isScopedBarriersEnabled()) {
            return;
        }
        recordPendingTexWrite(dstImage, STAGE_COPY);
        if (VulkanFastPathConfig.statsEnabled) {
            VulkanFastPathConfig.STAT_GLOBAL_BARRIERS_ELIMINATED.incrementAndGet();
        }
    }

    /**
     * Zero-allocation check for barrier required before {@code copyTextureToBuffer}.
     */
    public boolean computeBeforeTextureToBufferReadback(long srcImage) {
        if (!VulkanFastPathConfig.isScopedBarriersEnabled()) {
            return false;
        }
        long srcStages = 0L;
        long srcAccess = 0L;
        long dstStages = 0L;
        long dstAccess = 0L;

        if (hasDirtyAttachments() && (dirtyAttachmentsSyncedMask & CONSUMER_COPY) == 0) {
            srcStages |= ATTACHMENT_STAGES;
            srcAccess |= ATTACHMENT_WRITE_ACCESS;
            dstStages |= STAGE_COPY;
            dstAccess |= ACCESS_TRANSFER_READ;
            dirtyAttachmentsSyncedMask |= CONSUMER_COPY;
        }
        if (pendingTextureTransferWrite && (pendingTexSyncedMask & CONSUMER_COPY) == 0) {
            srcStages |= pendingTextureTransferSrcStages != 0L ? pendingTextureTransferSrcStages : STAGE_TRANSFER;
            srcAccess |= ACCESS_TRANSFER_WRITE;
            dstStages |= STAGE_COPY;
            dstAccess |= ACCESS_TRANSFER_READ;
            pendingTexSyncedMask |= CONSUMER_COPY;
        }
        if (srcStages == 0L) {
            return false;
        }
        return setLastBarrier(srcStages, srcAccess, dstStages, dstAccess, DEP_NONE);
    }

    /**
     * Barrier required before {@code copyTextureToBuffer} (e.g. F2 screenshot readback).
     */
    public BarrierSpec beforeTextureToBufferReadback(long srcImage) {
        return toBarrierSpec(computeBeforeTextureToBufferReadback(srcImage));
    }

    /**
     * Zero-allocation post-barrier after {@code copyTextureToBuffer}.
     */
    public boolean computeAfterTextureToBufferReadback() {
        if (!VulkanFastPathConfig.isScopedBarriersEnabled()) {
            return setLastBarrier(
                    STAGE_ALL_COMMANDS,
                    ACCESS_MEMORY_READ | ACCESS_MEMORY_WRITE,
                    STAGE_ALL_COMMANDS,
                    ACCESS_MEMORY_READ | ACCESS_MEMORY_WRITE,
                    DEP_NONE);
        }
        return setLastBarrier(
                STAGE_COPY,
                ACCESS_TRANSFER_WRITE,
                STAGE_HOST | STAGE_COPY,
                ACCESS_HOST_READ | ACCESS_TRANSFER_READ,
                DEP_NONE);
    }

    /**
     * Post-barrier after {@code copyTextureToBuffer} ensuring CPU visibility for screenshots / readbacks.
     */
    public BarrierSpec afterTextureToBufferReadback() {
        if (!VulkanFastPathConfig.isScopedBarriersEnabled()) {
            return GLOBAL_BARRIER;
        }
        return toBarrierSpec(computeAfterTextureToBufferReadback());
    }

    /**
     * Zero-allocation computation of the exact scoped barrier required immediately before
     * {@code vkCmdBeginRenderingKHR}.
     */
    public boolean computeBeforeRenderPass(
            long[] colorImages,
            int colorCount,
            long depthImage,
            boolean meshShaderEnabled) {
        if (!VulkanFastPathConfig.isScopedBarriersEnabled()) {
            return false;
        }

        boolean hasBuf = pendingBufferTransfer;
        boolean hasTex = pendingTextureTransferWrite;
        boolean hasDirty = hasDirtyAttachments();

        if (!hasBuf && !hasTex && !hasDirty) {
            return false;
        }

        // Fast path: ONLY dirty attachments, and EVERY dirty attachment is also attached to this pass ->
        // emit Honeykrisp HK_M5_MERGE_DEP_LOCAL (BY_REGION_BIT) so TBDR merges the passes in tile memory!
        if (!hasBuf && !hasTex && !dirtyAttachmentsOverflowed && allDirtyAttachmentsInPass(colorImages, colorCount, depthImage)) {
            if (VulkanFastPathConfig.statsEnabled) {
                VulkanFastPathConfig.STAT_LOCAL_MERGE_BARRIERS.incrementAndGet();
            }
            return setLastBarrier(
                    ATTACHMENT_STAGES,
                    ATTACHMENT_WRITE_ACCESS,
                    ATTACHMENT_STAGES,
                    ATTACHMENT_RW_ACCESS,
                    DEP_BY_REGION_BIT);
        }

        long srcStages = 0L;
        long srcAccess = 0L;
        long dstStages = 0L;
        long dstAccess = 0L;

        if (hasBuf) {
            srcStages |= STAGE_COPY;
            srcAccess |= ACCESS_TRANSFER_WRITE;
            fillBufferUsageToConsumer(pendingDstBufferUsageMask, meshShaderEnabled, tmpConsumer2);
            dstStages |= tmpConsumer2[0];
            dstAccess |= tmpConsumer2[1];
            clearPendingBufferTransfers();
        }

        if (hasTex) {
            srcStages |= pendingTextureTransferSrcStages != 0L ? pendingTextureTransferSrcStages : STAGE_TRANSFER;
            srcAccess |= ACCESS_TRANSFER_WRITE;
            dstStages |= STAGE_VERTEX_SHADER | STAGE_FRAGMENT_SHADER | ATTACHMENT_STAGES;
            if (meshShaderEnabled) {
                dstStages |= STAGE_MESH_SHADER_EXT;
            }
            dstAccess |= ACCESS_SHADER_SAMPLED_READ | ATTACHMENT_RW_ACCESS;
            clearPendingTextureTransfers();
        }

        if (hasDirty) {
            srcStages |= ATTACHMENT_STAGES;
            srcAccess |= ATTACHMENT_WRITE_ACCESS;
            boolean nonPassDirty = dirtyAttachmentsOverflowed || !allDirtyAttachmentsInPass(colorImages, colorCount, depthImage);
            if (nonPassDirty) {
                // At least one previously rendered target is NOT an attachment here and may be sampled.
                dstStages |= STAGE_VERTEX_SHADER | STAGE_FRAGMENT_SHADER | ATTACHMENT_STAGES;
                if (meshShaderEnabled) {
                    dstStages |= STAGE_MESH_SHADER_EXT;
                }
                dstAccess |= ACCESS_SHADER_SAMPLED_READ | ATTACHMENT_RW_ACCESS;
                clearDirtyAttachments();
            } else {
                // Same attachments, combined with a buffer/texture transfer flush above.
                dstStages |= ATTACHMENT_STAGES;
                dstAccess |= ATTACHMENT_RW_ACCESS;
            }
        }

        return setLastBarrier(srcStages, srcAccess, dstStages, dstAccess, DEP_NONE);
    }

    /**
     * Computes the exact scoped barrier required immediately before {@code vkCmdBeginRenderingKHR}.
     */
    public BarrierSpec beforeRenderPass(
            long[] colorImages,
            int colorCount,
            long depthImage,
            boolean meshShaderEnabled) {
        return toBarrierSpec(computeBeforeRenderPass(colorImages, colorCount, depthImage, meshShaderEnabled));
    }

    /**
     * Records the attachments written by a render pass when {@code submitRenderPass()} finishes,
     * replacing RenderPearl's unconditional post-pass {@code ALL_COMMANDS} barrier.
     */
    public void afterRenderPass(long[] colorImages, int colorCount, long depthImage) {
        if (!VulkanFastPathConfig.isScopedBarriersEnabled()) {
            return;
        }
        for (int i = 0; i < colorCount; i++) {
            addDirtyAttachment(colorImages[i]);
        }
        if (depthImage != 0L) {
            addDirtyAttachment(depthImage);
        }
        if (VulkanFastPathConfig.statsEnabled) {
            VulkanFastPathConfig.STAT_GLOBAL_BARRIERS_ELIMINATED.incrementAndGet();
        }
    }

    /**
     * Zero-allocation computation of barrier emitted if a render pass unexpectedly binds an image
     * for sampling that still has an unflushed attachment write.
     */
    public boolean computeFlushDirtyAttachmentForSampledRead(boolean meshShaderEnabled) {
        long srcStages = ATTACHMENT_STAGES;
        long srcAccess = ATTACHMENT_WRITE_ACCESS;
        if (pendingTextureTransferWrite) {
            srcStages |= pendingTextureTransferSrcStages != 0L ? pendingTextureTransferSrcStages : STAGE_TRANSFER;
            srcAccess |= ACCESS_TRANSFER_WRITE;
            clearPendingTextureTransfers();
        }
        long dstStages = STAGE_VERTEX_SHADER | STAGE_FRAGMENT_SHADER | ATTACHMENT_STAGES;
        if (meshShaderEnabled) {
            dstStages |= STAGE_MESH_SHADER_EXT;
        }
        clearDirtyAttachments();
        return setLastBarrier(
                srcStages,
                srcAccess,
                dstStages,
                ACCESS_SHADER_SAMPLED_READ | ATTACHMENT_RW_ACCESS,
                DEP_NONE);
    }

    /**
     * Barrier emitted if a render pass unexpectedly binds an image for sampling that still has
     * an unflushed attachment write (after ending and before resuming dynamic rendering).
     */
    public BarrierSpec flushDirtyAttachmentForSampledRead(boolean meshShaderEnabled) {
        return toBarrierSpec(computeFlushDirtyAttachmentForSampledRead(meshShaderEnabled));
    }

    /**
     * Zero-allocation computation of barrier required before dispatching compute work.
     */
    public boolean computeBeforeCompute(boolean meshShaderEnabled) {
        if (!VulkanFastPathConfig.isScopedBarriersEnabled()) {
            return false;
        }
        long srcStages = 0L;
        long srcAccess = 0L;
        if (hasDirtyAttachments() && (dirtyAttachmentsSyncedMask & CONSUMER_COMPUTE) == 0) {
            srcStages |= ATTACHMENT_STAGES;
            srcAccess |= ATTACHMENT_WRITE_ACCESS;
            dirtyAttachmentsSyncedMask |= CONSUMER_COMPUTE;
        }
        if (pendingBufferTransfer && (pendingBufSyncedMask & CONSUMER_COMPUTE) == 0) {
            srcStages |= STAGE_COPY;
            srcAccess |= ACCESS_TRANSFER_WRITE;
            pendingBufSyncedMask |= CONSUMER_COMPUTE;
        }
        if (pendingTextureTransferWrite && (pendingTexSyncedMask & CONSUMER_COMPUTE) == 0) {
            srcStages |= pendingTextureTransferSrcStages != 0L ? pendingTextureTransferSrcStages : STAGE_TRANSFER;
            srcAccess |= ACCESS_TRANSFER_WRITE;
            pendingTexSyncedMask |= CONSUMER_COMPUTE;
        }
        if (srcStages == 0L) {
            return false;
        }
        return setLastBarrier(
                srcStages,
                srcAccess,
                STAGE_COMPUTE_SHADER,
                ACCESS_SHADER_READ | ACCESS_SHADER_SAMPLED_READ | ACCESS_SHADER_STORAGE_READ,
                DEP_NONE);
    }

    /**
     * Barrier required before dispatching compute work (e.g. T6 Hi-Z depth pyramid generation).
     * Narrow compute barriers never discard dirty state needed by subsequent graphics passes.
     */
    public BarrierSpec beforeCompute(boolean meshShaderEnabled) {
        return toBarrierSpec(computeBeforeCompute(meshShaderEnabled));
    }

    /**
     * Zero-allocation computation of barrier required before {@code VulkanGpuSurface.blitFromTexture()}.
     */
    public boolean computeBeforeSwapchainBlit() {
        if (!VulkanFastPathConfig.isScopedBarriersEnabled()) {
            return false;
        }
        long srcStages = 0L;
        long srcAccess = 0L;
        if (hasDirtyAttachments() && (dirtyAttachmentsSyncedMask & CONSUMER_BLIT) == 0) {
            srcStages |= ATTACHMENT_STAGES;
            srcAccess |= ATTACHMENT_WRITE_ACCESS;
            dirtyAttachmentsSyncedMask |= CONSUMER_BLIT;
        }
        if (pendingTextureTransferWrite && (pendingTexSyncedMask & CONSUMER_BLIT) == 0) {
            srcStages |= pendingTextureTransferSrcStages != 0L ? pendingTextureTransferSrcStages : STAGE_TRANSFER;
            srcAccess |= ACCESS_TRANSFER_WRITE;
            pendingTexSyncedMask |= CONSUMER_BLIT;
        }
        if (srcStages == 0L) {
            return false;
        }
        return setLastBarrier(
                srcStages,
                srcAccess,
                STAGE_BLIT,
                ACCESS_TRANSFER_READ,
                DEP_NONE);
    }

    /**
     * Barrier required in the main command buffer before {@code VulkanGpuSurface.blitFromTexture()}.
     * Narrow blit barriers never discard dirty state needed by subsequent graphics passes.
     */
    public BarrierSpec beforeSwapchainBlit() {
        return toBarrierSpec(computeBeforeSwapchainBlit());
    }

    /**
     * Returns {@code true} if any unsynchronized buffer or texture transfer writes are pending
     * in the current command buffer.
     */
    public boolean hasPendingTransfers() {
        return pendingBufferTransfer || pendingTextureTransferWrite;
    }

    /**
     * Returns {@code true} if {@code vkImage} has prior tracked reads or writes in the current
     * command buffer (dirty attachment, sampled image, or pending texture transfer). Used to
     * pick a zero-stall {@code STAGE_NONE} vs synchronized {@code srcStageMask} when promoting
     * an image from {@code VK_IMAGE_LAYOUT_UNDEFINED} to an optimal attachment layout.
     */
    public boolean hasPriorImageActivity(long vkImage) {
        if (vkImage == 0L) {
            return false;
        }
        return pendingTextureTransferWrite
                || isAttachmentDirtyForShaderRead(vkImage)
                || wasImageSampled(vkImage);
    }

    /**
     * Removes an already-presented swapchain image (which has just been transitioned to
     * {@code VK_IMAGE_LAYOUT_PRESENT_SRC_KHR} and handed off via {@code presentSemaphore}) from
     * per-CB dirty attachment, pending texture write, and sampled-image sets so
     * {@link #computeBeforeEndCommandBuffer} does not emit a redundant end-of-CB barrier for it.
     *
     * <p>Conservative on overflow: if a tracking table overflowed, its overflow flag is left set
     * so any untracked persistent images still receive their end-of-CB barrier.</p>
     *
     * @return {@code true} if {@code vkImage} was removed from at least one tracking set.
     */
    public boolean clearPresentedImage(long vkImage) {
        if (vkImage == 0L) {
            return false;
        }
        boolean removed = false;
        if (!dirtyAttachmentsOverflowed) {
            for (int i = dirtyAttachmentCount - 1; i >= 0; i--) {
                if (dirtyAttachments[i] == vkImage) {
                    int last = --dirtyAttachmentCount;
                    if (i != last) {
                        dirtyAttachments[i] = dirtyAttachments[last];
                    }
                    dirtyAttachments[last] = 0L;
                    removed = true;
                }
            }
            if (dirtyAttachmentCount == 0) {
                dirtyAttachmentsSyncedMask = 0;
            }
        }
        if (pendingTextureTransferWrite && !pendingTexWriteImagesOverflowed) {
            for (int i = pendingTexWriteImageCount - 1; i >= 0; i--) {
                if (pendingTexWriteImages[i] == vkImage) {
                    int last = --pendingTexWriteImageCount;
                    if (i != last) {
                        pendingTexWriteImages[i] = pendingTexWriteImages[last];
                    }
                    pendingTexWriteImages[last] = 0L;
                    removed = true;
                }
            }
            if (pendingTexWriteImageCount == 0) {
                pendingTextureTransferWrite = false;
                pendingTextureTransferSrcStages = 0L;
                pendingTexSyncedMask = 0;
            }
        }
        if (!sampledImagesOverflowed) {
            for (int i = sampledImageCount - 1; i >= 0; i--) {
                if (sampledImages[i] == vkImage) {
                    int last = --sampledImageCount;
                    if (i != last) {
                        sampledImages[i] = sampledImages[last];
                    }
                    sampledImages[last] = 0L;
                    removed = true;
                }
            }
        }
        if (removed && VulkanFastPathConfig.statsEnabled) {
            VulkanFastPathConfig.STAT_END_CB_BARRIERS_ELIDED.incrementAndGet();
        }
        return removed;
    }

    /**
     * Zero-allocation computation of final barrier before ending the primary command buffer.
     */
    public boolean computeBeforeEndCommandBuffer(boolean meshShaderEnabled) {
        return computeBeforeEndCommandBuffer(meshShaderEnabled, false, false);
    }

    /**
     * Zero-allocation computation of final barrier before ending the primary command buffer.
     *
     * <p>On non-serialized queues (such as Honeykrisp on Apple M4 / G16C), signaling a timeline
     * semaphore at {@code vkQueueSubmit2} only orders work that waits on that semaphore; frame N+1
     * does not GPU-wait on frame N's signal. Therefore every CB end — whether mid-submit,
     * post-swapchain-blit, or at a submit boundary — must emit the scoped barrier covering all
     * pending writes (RAW/WAW) and tracked reads (execution-only WAR) before resetting per-CB state.
     */
    public boolean computeBeforeEndCommandBuffer(
            boolean meshShaderEnabled,
            boolean submitBoundary,
            boolean postSwapchainBlitOnly) {
        if (!VulkanFastPathConfig.isScopedBarriersEnabled()) {
            reset();
            return false;
        }

        long srcStages = 0L;
        long srcAccess = 0L;
        long dstStages = 0L;
        long dstAccess = 0L;

        if (pendingBufferTransfer) {
            srcStages |= STAGE_COPY;
            srcAccess |= ACCESS_TRANSFER_WRITE;
            fillBufferUsageToConsumer(pendingDstBufferUsageMask, meshShaderEnabled, tmpConsumer2);
            dstStages |= tmpConsumer2[0] | STAGE_COMPUTE_SHADER | STAGE_TRANSFER;
            dstAccess |= tmpConsumer2[1]
                    | ACCESS_TRANSFER_READ
                    | ACCESS_TRANSFER_WRITE
                    | ACCESS_SHADER_STORAGE_READ;
        }
        if (pendingTextureTransferWrite) {
            srcStages |= pendingTextureTransferSrcStages != 0L ? pendingTextureTransferSrcStages : STAGE_TRANSFER;
            srcAccess |= ACCESS_TRANSFER_WRITE;
            dstStages |= STAGE_VERTEX_SHADER | STAGE_FRAGMENT_SHADER | STAGE_COMPUTE_SHADER | STAGE_TRANSFER | ATTACHMENT_STAGES;
            if (meshShaderEnabled) {
                dstStages |= STAGE_MESH_SHADER_EXT;
            }
            dstAccess |= ACCESS_SHADER_SAMPLED_READ
                    | ACCESS_TRANSFER_READ
                    | ACCESS_TRANSFER_WRITE
                    | ATTACHMENT_RW_ACCESS;
        }
        if (hasDirtyAttachments()) {
            srcStages |= ATTACHMENT_STAGES;
            srcAccess |= ATTACHMENT_WRITE_ACCESS;
            dstStages |= STAGE_VERTEX_SHADER | STAGE_FRAGMENT_SHADER | STAGE_COMPUTE_SHADER | STAGE_TRANSFER | ATTACHMENT_STAGES;
            if (meshShaderEnabled) {
                dstStages |= STAGE_MESH_SHADER_EXT;
            }
            dstAccess |= ACCESS_SHADER_SAMPLED_READ
                    | ACCESS_TRANSFER_READ
                    | ACCESS_TRANSFER_WRITE
                    | ATTACHMENT_RW_ACCESS;
        }
        if (readBufferCount > 0 || readBuffersOverflowed) {
            // Execution-only cross-submit WAR barrier for buffers read by passes in this CB
            // before subsequent submits overwrite them via COPY/TRANSFER/COMPUTE.
            srcStages |= STAGE_DRAW_INDIRECT
                    | STAGE_VERTEX_ATTRIBUTE_INPUT
                    | STAGE_INDEX_INPUT
                    | STAGE_VERTEX_SHADER
                    | STAGE_FRAGMENT_SHADER
                    | STAGE_COMPUTE_SHADER;
            if (meshShaderEnabled) {
                srcStages |= STAGE_MESH_SHADER_EXT;
            }
            dstStages |= STAGE_TRANSFER | STAGE_COMPUTE_SHADER;
        }
        if (sampledImageCount > 0 || sampledImagesOverflowed) {
            // Execution-only cross-submit WAR barrier for images sampled in this CB before
            // subsequent submits clear/copy/render into them.
            srcStages |= STAGE_VERTEX_SHADER
                    | STAGE_FRAGMENT_SHADER
                    | STAGE_COMPUTE_SHADER;
            if (meshShaderEnabled) {
                srcStages |= STAGE_MESH_SHADER_EXT;
            }
            dstStages |= STAGE_TRANSFER | ATTACHMENT_STAGES | STAGE_COMPUTE_SHADER;
        }

        reset();
        if (srcStages == 0L) {
            return false;
        }
        return setLastBarrier(srcStages, srcAccess, dstStages, dstAccess, DEP_NONE);
    }

    /**
     * Flushes any pending writes before ending the primary command buffer (e.g. before
     * {@code execute(externalCb)} or {@code submit()}) and resets per-CB tracking state.
     */
    public BarrierSpec beforeEndCommandBuffer(boolean meshShaderEnabled) {
        return toBarrierSpec(computeBeforeEndCommandBuffer(meshShaderEnabled));
    }

    public BarrierSpec beforeEndCommandBuffer(
            boolean meshShaderEnabled,
            boolean submitBoundary,
            boolean postSwapchainBlitOnly) {
        return toBarrierSpec(computeBeforeEndCommandBuffer(
                meshShaderEnabled, submitBoundary, postSwapchainBlitOnly));
    }

    public void reset() {
        clearPendingBufferTransfers();
        clearReadBuffers();
        clearDirtyAttachments();
        clearPendingTextureTransfers();
        clearSampledImages();
    }

    /**
     * Maps accumulated RenderPearl {@code GpuBuffer.usage()} flags to exact Vulkan Sync2
     * consumer stage and access masks.
     */
    public static long[] mapBufferUsageToConsumer(int usageMask, boolean meshShaderEnabled) {
        long[] out = new long[2];
        fillBufferUsageToConsumer(usageMask, meshShaderEnabled, out);
        return out;
    }

    private static void fillBufferUsageToConsumer(int usageMask, boolean meshShaderEnabled, long[] out2) {
        long dstStages = 0L;
        long dstAccess = 0L;

        if ((usageMask & USAGE_VERTEX) != 0) {
            dstStages |= STAGE_VERTEX_ATTRIBUTE_INPUT;
            dstAccess |= ACCESS_VERTEX_ATTRIBUTE_READ;
        }
        if ((usageMask & USAGE_INDEX) != 0) {
            dstStages |= STAGE_INDEX_INPUT;
            dstAccess |= ACCESS_INDEX_READ;
        }
        if ((usageMask & USAGE_INDIRECT_PARAMETERS) != 0) {
            dstStages |= STAGE_DRAW_INDIRECT;
            dstAccess |= ACCESS_INDIRECT_COMMAND_READ;
        }
        if ((usageMask & USAGE_UNIFORM) != 0) {
            dstStages |= STAGE_VERTEX_SHADER | STAGE_FRAGMENT_SHADER;
            if (meshShaderEnabled) {
                dstStages |= STAGE_MESH_SHADER_EXT;
            }
            dstAccess |= ACCESS_UNIFORM_READ;
        }
        if ((usageMask & USAGE_UNIFORM_TEXEL_BUFFER) != 0) {
            dstStages |= STAGE_VERTEX_SHADER | STAGE_FRAGMENT_SHADER;
            if (meshShaderEnabled) {
                dstStages |= STAGE_MESH_SHADER_EXT;
            }
            dstAccess |= ACCESS_SHADER_SAMPLED_READ;
        }
        // sgvulkanite VulkanConstMixin ORs VK_BUFFER_USAGE_STORAGE_BUFFER_BIT for any buffer with (usage & 0x300) != 0
        if ((usageMask & SGVULKANITE_STORAGE_USAGE_MASK) != 0) {
            dstStages |= STAGE_VERTEX_SHADER | STAGE_FRAGMENT_SHADER | STAGE_COMPUTE_SHADER;
            if (meshShaderEnabled) {
                dstStages |= STAGE_MESH_SHADER_EXT;
            }
            dstAccess |= ACCESS_SHADER_STORAGE_READ;
        }

        // Conservative fallback if usageMask had no known consumer bits (e.g. copy-only or custom buffer)
        if (dstStages == 0L) {
            dstStages = STAGE_VERTEX_ATTRIBUTE_INPUT
                    | STAGE_INDEX_INPUT
                    | STAGE_DRAW_INDIRECT
                    | STAGE_VERTEX_SHADER
                    | STAGE_FRAGMENT_SHADER
                    | STAGE_COMPUTE_SHADER;
            if (meshShaderEnabled) {
                dstStages |= STAGE_MESH_SHADER_EXT;
            }
            dstAccess = ACCESS_VERTEX_ATTRIBUTE_READ
                    | ACCESS_INDEX_READ
                    | ACCESS_INDIRECT_COMMAND_READ
                    | ACCESS_UNIFORM_READ
                    | ACCESS_SHADER_SAMPLED_READ
                    | ACCESS_SHADER_STORAGE_READ;
        }

        out2[0] = dstStages;
        out2[1] = dstAccess;
    }

    private boolean wasBufferRead(long vkBuffer) {
        if (vkBuffer == 0L) {
            return false;
        }
        if (readBuffersOverflowed) {
            return true;
        }
        for (int i = 0; i < readBufferCount; i++) {
            if (readBuffers[i] == vkBuffer) {
                return true;
            }
        }
        return false;
    }

    private boolean wasImageSampled(long vkImage) {
        if (vkImage == 0L) {
            return false;
        }
        if (sampledImagesOverflowed) {
            return true;
        }
        for (int i = 0; i < sampledImageCount; i++) {
            if (sampledImages[i] == vkImage) {
                return true;
            }
        }
        return false;
    }

    private boolean overlapsAnyBatchDst(long buf, long start, long end) {
        if (batchCopyCount >= MAX_TRACKED_COPY_RANGES) {
            return true;
        }
        for (int i = 0; i < batchCopyCount; i++) {
            if (batchDstBufs[i] == buf && rangesOverlap(start, end, batchDstStarts[i], batchDstEnds[i])) {
                return true;
            }
        }
        return false;
    }

    private boolean allDirtyAttachmentsInPass(long[] colorImages, int colorCount, long depthImage) {
        if (dirtyAttachmentsOverflowed) {
            return false;
        }
        for (int i = 0; i < dirtyAttachmentCount; i++) {
            long dirty = dirtyAttachments[i];
            boolean found = (depthImage != 0L && dirty == depthImage);
            if (!found) {
                for (int c = 0; c < colorCount; c++) {
                    if (colorImages[c] == dirty) {
                        found = true;
                        break;
                    }
                }
            }
            if (!found) {
                return false;
            }
        }
        return true;
    }

    private void addDirtyAttachment(long vkImage) {
        if (vkImage == 0L) {
            return;
        }
        // Any new write invalidates prior narrow-consumer synchronizations
        dirtyAttachmentsSyncedMask = 0;
        if (dirtyAttachmentsOverflowed) {
            return;
        }
        for (int i = 0; i < dirtyAttachmentCount; i++) {
            if (dirtyAttachments[i] == vkImage) {
                return;
            }
        }
        if (dirtyAttachmentCount < MAX_TRACKED_IMAGES) {
            dirtyAttachments[dirtyAttachmentCount++] = vkImage;
        } else {
            dirtyAttachmentsOverflowed = true;
        }
    }

    private void recordPendingTexWrite(long dstImage, long srcStageBit) {
        pendingTextureTransferWrite = true;
        pendingTextureTransferSrcStages |= srcStageBit;
        pendingTexSyncedMask = 0;
        if (dstImage == 0L) {
            pendingTexWriteImagesOverflowed = true;
            return;
        }
        if (pendingTexWriteImagesOverflowed) {
            return;
        }
        for (int i = 0; i < pendingTexWriteImageCount; i++) {
            if (pendingTexWriteImages[i] == dstImage) {
                return;
            }
        }
        if (pendingTexWriteImageCount < MAX_TRACKED_IMAGES) {
            pendingTexWriteImages[pendingTexWriteImageCount++] = dstImage;
        } else {
            pendingTexWriteImagesOverflowed = true;
        }
    }

    private boolean isPendingTexWrite(long vkImage) {
        if (!pendingTextureTransferWrite) {
            return false;
        }
        if (vkImage == 0L || pendingTexWriteImagesOverflowed) {
            return true;
        }
        for (int i = 0; i < pendingTexWriteImageCount; i++) {
            if (pendingTexWriteImages[i] == vkImage) {
                return true;
            }
        }
        return false;
    }

    private void clearPendingBufferTransfers() {
        pendingBufferTransfer = false;
        pendingDstBufferUsageMask = 0;
        batchCopyCount = 0;
        pendingBufSyncedMask = 0;
    }

    private void clearPendingTextureTransfers() {
        pendingTextureTransferWrite = false;
        pendingTextureTransferSrcStages = 0L;
        pendingTexWriteImageCount = 0;
        pendingTexWriteImagesOverflowed = false;
        pendingTexSyncedMask = 0;
    }

    private void clearDirtyAttachments() {
        dirtyAttachmentCount = 0;
        dirtyAttachmentsOverflowed = false;
        dirtyAttachmentsSyncedMask = 0;
    }

    private void clearReadBuffers() {
        readBufferCount = 0;
        readBuffersOverflowed = false;
    }

    private void clearSampledImages() {
        sampledImageCount = 0;
        sampledImagesOverflowed = false;
    }

    private static long safeEnd(long start, long size) {
        long end = start + size;
        return end < start ? Long.MAX_VALUE : end;
    }

    public static boolean rangesOverlap(long startA, long endA, long startB, long endB) {
        return startA < endB && startB < endA;
    }
}
