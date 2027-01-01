package org.aurora.borealium.vk2;

import java.util.Arrays;

/**
 * Tracks deferred whole-image color and depth clears so they can be fused directly
 * into {@code VkRenderingAttachmentInfo.loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR} when
 * the next compatible render pass opens, eliminating standalone clear passes and
 * tile-memory load/store round-trips.
 *
 * <p>Preserves exact IEEE-754 bit patterns for Reversed-Z ({@code 0.0}) depth clears
 * and OIT ({@code -Float.MAX_VALUE, 0, 0, 0}) color clears. Also manages one-shot
 * per-next-pass ephemeral depth {@code loadOp}/{@code storeOp} overrides.
 */
public final class DeferredClearTracker {
    public static final int VK_ATTACHMENT_LOAD_OP_LOAD = 0;
    public static final int VK_ATTACHMENT_LOAD_OP_CLEAR = 1;
    public static final int VK_ATTACHMENT_LOAD_OP_DONT_CARE = 2;

    public static final int VK_ATTACHMENT_STORE_OP_STORE = 0;
    public static final int VK_ATTACHMENT_STORE_OP_DONT_CARE = 1;

    private static final int INITIAL_CAPACITY = 16;

    public enum ClearAction {
        /** No pending clear existed for this image. */
        NONE,
        /** Fuse pending clear directly into {@code LOAD_OP_CLEAR} with the returned values. */
        FUSE_LOAD_OP_CLEAR,
        /** Pending clear was fully superseded by the pass's own full-extent explicit clear. */
        DROPPED_SUPERSEDED,
        /** Pending clear cannot be fused (e.g. partial render area or mip/layer mismatch); flush immediately before pass. */
        FLUSH_IMMEDIATELY
    }

    public record ColorClearResolution(
            ClearAction action,
            Object texture,
            float r,
            float g,
            float b,
            float a) {
        public static final ColorClearResolution NONE =
                new ColorClearResolution(ClearAction.NONE, null, 0f, 0f, 0f, 0f);
    }

    public record DepthClearResolution(
            ClearAction action,
            Object texture,
            double depth) {
        public static final DepthClearResolution NONE =
                new DepthClearResolution(ClearAction.NONE, null, 0.0);
    }

    @FunctionalInterface
    public interface ClearFlusher {
        void flush(long vkImage, Object texture, boolean isDepth, float r, float g, float b, float a, double depth);
    }

    private long[] imageHandles = new long[INITIAL_CAPACITY];
    private Object[] textures = new Object[INITIAL_CAPACITY];
    private boolean[] isDepthFlags = new boolean[INITIAL_CAPACITY];
    private float[] colorR = new float[INITIAL_CAPACITY];
    private float[] colorG = new float[INITIAL_CAPACITY];
    private float[] colorB = new float[INITIAL_CAPACITY];
    private float[] colorA = new float[INITIAL_CAPACITY];
    private double[] depthValues = new double[INITIAL_CAPACITY];
    private int size = 0;

    // One-shot ephemeral attachment overrides consumed by the immediately following createRenderPass()
    private int nextDepthLoadOpOverride = -1;
    private int nextDepthStoreOpOverride = -1;

    // Reusable scratch fields for zero-allocation hot-path clear consumption
    private Object lastConsumedTexture;
    private float lastConsumedR;
    private float lastConsumedG;
    private float lastConsumedB;
    private float lastConsumedA;
    private double lastConsumedDepth;

    public Object lastConsumedTexture() { return lastConsumedTexture; }
    public float lastConsumedR() { return lastConsumedR; }
    public float lastConsumedG() { return lastConsumedG; }
    public float lastConsumedB() { return lastConsumedB; }
    public float lastConsumedA() { return lastConsumedA; }
    public double lastConsumedDepth() { return lastConsumedDepth; }

    public int pendingCount() {
        return size;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    public boolean hasPendingClear(long vkImage) {
        return indexOf(vkImage) >= 0;
    }

    public void recordColorClear(long vkImage, Object texture, float r, float g, float b, float a) {
        int idx = indexOf(vkImage);
        if (idx >= 0) {
            textures[idx] = texture;
            isDepthFlags[idx] = false;
            colorR[idx] = r;
            colorG[idx] = g;
            colorB[idx] = b;
            colorA[idx] = a;
            if (VulkanFastPathConfig.statsEnabled) {
                VulkanFastPathConfig.STAT_DEFERRED_CLEARS_COALESCED.incrementAndGet();
            }
            return;
        }
        ensureCapacity(size + 1);
        imageHandles[size] = vkImage;
        textures[size] = texture;
        isDepthFlags[size] = false;
        colorR[size] = r;
        colorG[size] = g;
        colorB[size] = b;
        colorA[size] = a;
        depthValues[size] = 0.0;
        size++;
    }

    public void recordDepthClear(long vkImage, Object texture, double depth) {
        int idx = indexOf(vkImage);
        if (idx >= 0) {
            textures[idx] = texture;
            isDepthFlags[idx] = true;
            depthValues[idx] = depth;
            if (VulkanFastPathConfig.statsEnabled) {
                VulkanFastPathConfig.STAT_DEFERRED_CLEARS_COALESCED.incrementAndGet();
            }
            return;
        }
        ensureCapacity(size + 1);
        imageHandles[size] = vkImage;
        textures[size] = texture;
        isDepthFlags[size] = true;
        colorR[size] = 0f;
        colorG[size] = 0f;
        colorB[size] = 0f;
        colorA[size] = 0f;
        depthValues[size] = depth;
        size++;
    }

    /**
     * Checks whether a render-pass attachment covers the exact full image (all mips,
     * all array layers, full extent from (0,0)), which is required before fusing a
     * whole-image clear into {@code VK_ATTACHMENT_LOAD_OP_CLEAR}.
     */
    public static boolean isFullImageCoverage(
            int viewBaseMipLevel,
            int viewMipLevels,
            int texMipLevels,
            int texLayers,
            int renderAreaX,
            int renderAreaY,
            int renderAreaWidth,
            int renderAreaHeight,
            int texWidth,
            int texHeight) {
        return viewBaseMipLevel == 0
                && viewMipLevels == 1
                && texMipLevels == 1
                && texLayers == 1
                && renderAreaX == 0
                && renderAreaY == 0
                && renderAreaWidth == texWidth
                && renderAreaHeight == texHeight;
    }

    /**
     * Zero-allocation color clear consumption writing payload into {@code lastConsumed*} fields.
     */
    public ClearAction consumeColorClearAction(
            long vkImage,
            boolean fullImageCoverage,
            boolean passAlreadyHasExplicitClear) {
        int idx = indexOf(vkImage);
        if (idx < 0 || isDepthFlags[idx]) {
            this.lastConsumedTexture = null;
            return ClearAction.NONE;
        }
        this.lastConsumedTexture = textures[idx];
        this.lastConsumedR = colorR[idx];
        this.lastConsumedG = colorG[idx];
        this.lastConsumedB = colorB[idx];
        this.lastConsumedA = colorA[idx];
        removeAt(idx);

        if (passAlreadyHasExplicitClear) {
            if (fullImageCoverage) {
                if (VulkanFastPathConfig.statsEnabled) {
                    VulkanFastPathConfig.STAT_DEFERRED_CLEARS_COALESCED.incrementAndGet();
                }
                return ClearAction.DROPPED_SUPERSEDED;
            }
            if (VulkanFastPathConfig.statsEnabled) {
                VulkanFastPathConfig.STAT_DEFERRED_CLEARS_FLUSHED.incrementAndGet();
            }
            return ClearAction.FLUSH_IMMEDIATELY;
        }
        if (fullImageCoverage) {
            if (VulkanFastPathConfig.statsEnabled) {
                VulkanFastPathConfig.STAT_DEFERRED_CLEARS_FUSED.incrementAndGet();
            }
            return ClearAction.FUSE_LOAD_OP_CLEAR;
        }
        if (VulkanFastPathConfig.statsEnabled) {
            VulkanFastPathConfig.STAT_DEFERRED_CLEARS_FLUSHED.incrementAndGet();
        }
        return ClearAction.FLUSH_IMMEDIATELY;
    }

    public ColorClearResolution consumeColorClearForPass(
            long vkImage,
            boolean fullImageCoverage,
            boolean passAlreadyHasExplicitClear) {
        ClearAction action = consumeColorClearAction(vkImage, fullImageCoverage, passAlreadyHasExplicitClear);
        if (action == ClearAction.NONE) {
            return ColorClearResolution.NONE;
        }
        return new ColorClearResolution(
                action, lastConsumedTexture, lastConsumedR, lastConsumedG, lastConsumedB, lastConsumedA);
    }

    /**
     * Zero-allocation depth clear consumption writing payload into {@code lastConsumed*} fields.
     */
    public ClearAction consumeDepthClearAction(
            long vkImage,
            boolean fullImageCoverage,
            boolean passAlreadyHasExplicitClear) {
        int idx = indexOf(vkImage);
        if (idx < 0 || !isDepthFlags[idx]) {
            this.lastConsumedTexture = null;
            return ClearAction.NONE;
        }
        this.lastConsumedTexture = textures[idx];
        this.lastConsumedDepth = depthValues[idx];
        removeAt(idx);

        if (passAlreadyHasExplicitClear) {
            if (fullImageCoverage) {
                if (VulkanFastPathConfig.statsEnabled) {
                    VulkanFastPathConfig.STAT_DEFERRED_CLEARS_COALESCED.incrementAndGet();
                }
                return ClearAction.DROPPED_SUPERSEDED;
            }
            if (VulkanFastPathConfig.statsEnabled) {
                VulkanFastPathConfig.STAT_DEFERRED_CLEARS_FLUSHED.incrementAndGet();
            }
            return ClearAction.FLUSH_IMMEDIATELY;
        }
        if (fullImageCoverage) {
            if (VulkanFastPathConfig.statsEnabled) {
                VulkanFastPathConfig.STAT_DEFERRED_CLEARS_FUSED.incrementAndGet();
            }
            return ClearAction.FUSE_LOAD_OP_CLEAR;
        }
        if (VulkanFastPathConfig.statsEnabled) {
            VulkanFastPathConfig.STAT_DEFERRED_CLEARS_FLUSHED.incrementAndGet();
        }
        return ClearAction.FLUSH_IMMEDIATELY;
    }

    public DepthClearResolution consumeDepthClearForPass(
            long vkImage,
            boolean fullImageCoverage,
            boolean passAlreadyHasExplicitClear) {
        ClearAction action = consumeDepthClearAction(vkImage, fullImageCoverage, passAlreadyHasExplicitClear);
        if (action == ClearAction.NONE) {
            return DepthClearResolution.NONE;
        }
        return new DepthClearResolution(action, lastConsumedTexture, lastConsumedDepth);
    }

    /**
     * Flushes a single pending clear for {@code vkImage} if one exists.
     *
     * @return {@code true} if a pending clear was flushed.
     */
    public boolean flushImage(long vkImage, ClearFlusher flusher) {
        int idx = indexOf(vkImage);
        if (idx < 0) {
            return false;
        }
        long handle = imageHandles[idx];
        Object tex = textures[idx];
        boolean isDepth = isDepthFlags[idx];
        float r = colorR[idx];
        float g = colorG[idx];
        float b = colorB[idx];
        float a = colorA[idx];
        double depth = depthValues[idx];
        removeAt(idx);

        if (VulkanFastPathConfig.statsEnabled) {
            VulkanFastPathConfig.STAT_DEFERRED_CLEARS_FLUSHED.incrementAndGet();
        }
        flusher.flush(handle, tex, isDepth, r, g, b, a, depth);
        return true;
    }

    /**
     * Flushes all currently deferred clears in insertion order and empties the tracker.
     *
     * @return number of clears flushed.
     */
    public int flushAll(ClearFlusher flusher) {
        if (size == 0) {
            return 0;
        }
        int count = size;
        // Snapshot entries before invoking callbacks to stay re-entrancy safe
        long[] hCopy = Arrays.copyOf(imageHandles, count);
        Object[] tCopy = Arrays.copyOf(textures, count);
        boolean[] dFlagCopy = Arrays.copyOf(isDepthFlags, count);
        float[] rCopy = Arrays.copyOf(colorR, count);
        float[] gCopy = Arrays.copyOf(colorG, count);
        float[] bCopy = Arrays.copyOf(colorB, count);
        float[] aCopy = Arrays.copyOf(colorA, count);
        double[] dCopy = Arrays.copyOf(depthValues, count);

        Arrays.fill(textures, 0, count, null);
        size = 0;

        if (VulkanFastPathConfig.statsEnabled) {
            VulkanFastPathConfig.STAT_DEFERRED_CLEARS_FLUSHED.addAndGet(count);
        }
        for (int i = 0; i < count; i++) {
            flusher.flush(hCopy[i], tCopy[i], dFlagCopy[i], rCopy[i], gCopy[i], bCopy[i], aCopy[i], dCopy[i]);
        }
        return count;
    }

    /**
     * Flushes everything except the clears of two images, which stay pending.
     *
     * @return number of clears flushed.
     */
    public int flushAllExcept(long keepA, long keepB, ClearFlusher flusher) {
        int flushed = 0;
        int i = 0;
        while (i < size) {
            long handle = imageHandles[i];
            if (handle == keepA || handle == keepB) {
                i++;
                continue;
            }
            flushImage(handle, flusher);
            flushed++;
        }
        return flushed;
    }

    /** Moves a pending clear to the image that takes the place of {@code from}. */
    public void rekeyImage(long from, long to) {
        if (from == to) {
            return;
        }
        discardImage(to);
        int idx = indexOf(from);
        if (idx >= 0) {
            imageHandles[idx] = to;
        }
    }

    /** Drops any pending clear for an image that is being destroyed. */
    public void discardImage(long vkImage) {
        int idx = indexOf(vkImage);
        if (idx >= 0) {
            removeAt(idx);
        }
    }

    public void clearAllWithoutFlush() {
        Arrays.fill(textures, 0, size, null);
        size = 0;
        clearOverrides();
    }

    public void hintNextPassDepthLoadDontCare() {
        if (VulkanFastPathConfig.isEphemeralDepthStoreDontCareEnabled()) {
            this.nextDepthLoadOpOverride = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
        }
    }

    public void hintNextPassDepthStoreDontCare() {
        if (VulkanFastPathConfig.isEphemeralDepthStoreDontCareEnabled()) {
            this.nextDepthStoreOpOverride = VK_ATTACHMENT_STORE_OP_DONT_CARE;
        }
    }

    public boolean hasNextPassDepthStoreDontCare() {
        return nextDepthStoreOpOverride == VK_ATTACHMENT_STORE_OP_DONT_CARE;
    }

    /**
     * Consumes and resets the one-shot depth {@code loadOp} override.
     *
     * @return override value ({@link #VK_ATTACHMENT_LOAD_OP_DONT_CARE}) or {@code -1} if unset.
     */
    public int consumeNextPassDepthLoadOpOverride() {
        int v = this.nextDepthLoadOpOverride;
        this.nextDepthLoadOpOverride = -1;
        return v;
    }

    /**
     * Consumes and resets the one-shot depth {@code storeOp} override.
     *
     * @return override value ({@link #VK_ATTACHMENT_STORE_OP_DONT_CARE}) or {@code -1} if unset.
     */
    public int consumeNextPassDepthStoreOpOverride() {
        int v = this.nextDepthStoreOpOverride;
        this.nextDepthStoreOpOverride = -1;
        if (v == VK_ATTACHMENT_STORE_OP_DONT_CARE && VulkanFastPathConfig.statsEnabled) {
            VulkanFastPathConfig.STAT_EPHEMERAL_STORE_DONT_CARE.incrementAndGet();
        }
        return v;
    }

    public void clearOverrides() {
        this.nextDepthLoadOpOverride = -1;
        this.nextDepthStoreOpOverride = -1;
    }

    private int indexOf(long vkImage) {
        for (int i = 0; i < size; i++) {
            if (imageHandles[i] == vkImage) {
                return i;
            }
        }
        return -1;
    }

    private void removeAt(int idx) {
        int tail = size - 1;
        if (idx < tail) {
            System.arraycopy(imageHandles, idx + 1, imageHandles, idx, tail - idx);
            System.arraycopy(textures, idx + 1, textures, idx, tail - idx);
            System.arraycopy(isDepthFlags, idx + 1, isDepthFlags, idx, tail - idx);
            System.arraycopy(colorR, idx + 1, colorR, idx, tail - idx);
            System.arraycopy(colorG, idx + 1, colorG, idx, tail - idx);
            System.arraycopy(colorB, idx + 1, colorB, idx, tail - idx);
            System.arraycopy(colorA, idx + 1, colorA, idx, tail - idx);
            System.arraycopy(depthValues, idx + 1, depthValues, idx, tail - idx);
        }
        textures[tail] = null;
        size = tail;
    }

    private void ensureCapacity(int minCap) {
        if (minCap <= imageHandles.length) {
            return;
        }
        int newCap = imageHandles.length * 2;
        imageHandles = Arrays.copyOf(imageHandles, newCap);
        textures = Arrays.copyOf(textures, newCap);
        isDepthFlags = Arrays.copyOf(isDepthFlags, newCap);
        colorR = Arrays.copyOf(colorR, newCap);
        colorG = Arrays.copyOf(colorG, newCap);
        colorB = Arrays.copyOf(colorB, newCap);
        colorA = Arrays.copyOf(colorA, newCap);
        depthValues = Arrays.copyOf(depthValues, newCap);
    }
}
