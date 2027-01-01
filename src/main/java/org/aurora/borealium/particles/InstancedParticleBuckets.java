package org.aurora.borealium.particles;

import net.caffeinemc.mods.sodium.api.texture.SpriteUtil;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.joml.Quaternionf;
import org.joml.Quaternionfc;
import org.joml.Vector3f;

import java.util.Arrays;

/**
 * Per-{@code QuadParticleRenderState} compact CPU staging buckets for GPU-instanced billboard
 * particles, storing 10 packed 32-bit words (40 bytes) per particle with zero per-particle
 * heap allocations.
 *
 * <p>Preserves exact submission order within each {@link SingleQuadParticle.Layer} bucket
 * (including interleaved {@code LOOKAT_XYZ} and {@code LOOKAT_Y} particles). If a translucent
 * layer receives any vanilla fallback particle (for example a custom/modded particle subclass),
 * that entire translucent layer is seamlessly drained into vanilla {@link QuadParticleRenderState}
 * in exact original insertion order so non-OIT depth-writing translucent order matches vanilla
 * bit-for-bit. Similarly, sparse frames below {@link #MIN_INSTANCED_PARTICLES} drain into vanilla
 * before submission to avoid extra ring-buffer fences and pipeline switches for 1–7 particles.</p>
 */
public final class InstancedParticleBuckets {
    /**
     * Minimum total instanced particles in a frame required to engage the dedicated GPU-instanced
     * ring-buffer path. Frames with fewer particles (e.g. 1–7 torch/ambient particles) drain cleanly
     * into vanilla's shared {@code StagedVertexBuffer} with zero extra fence/UBO/pipeline overhead.
     */
    public static final int MIN_INSTANCED_PARTICLES = 8;

    private static final int INITIAL_BUCKET_CAPACITY = 256;
    private static final int INITIAL_LAYERS = 8;
    private static final float DEGENERATE_QUAT_NORM_SQ = 1.0e-12F;

    @FunctionalInterface
    public interface VanillaQuadSink {
        void accept(
                SingleQuadParticle.Layer layer,
                float x, float y, float z,
                float qx, float qy, float qz, float qw,
                float size,
                float u0, float u1, float v0, float v1,
                int argb,
                int packedLight
        );
    }

    private SingleQuadParticle.Layer[] layers = new SingleQuadParticle.Layer[INITIAL_LAYERS];
    private Bucket[] buckets = new Bucket[INITIAL_LAYERS];
    private int layerCount;
    private int totalParticles;

    // Translucent layers that received a vanilla fallback particle this frame; drained & routed
    // through vanilla for the remainder of the frame to preserve exact non-OIT translucent order.
    private SingleQuadParticle.Layer[] fallbackTaintedLayers = new SingleQuadParticle.Layer[4];
    private int fallbackTaintedCount;
    private boolean drainingToVanilla;

    // Cached per-frame camera rotation & basis (12 floats = 4 x vec3)
    private final float[] cameraBasis12 = new float[12];
    private final Quaternionf scratchQuat = new Quaternionf();
    private final Vector3f scratchVec = new Vector3f();
    private boolean hasCameraBasis;
    private float lastCamQx;
    private float lastCamQy;
    private float lastCamQz;
    private float lastCamQw;

    /**
     * Attempts to append one standard billboard particle to this frame's instanced buckets.
     *
     * @return {@code true} if accepted into instanced buckets; {@code false} if the caller must
     *         fall back to vanilla {@code QuadParticleRenderState} (for example, the translucent
     *         layer already received a fallback particle this frame, or a second distinct camera
     *         orientation was passed into the same render state).
     */
    public boolean tryAdd(
            SingleQuadParticle.Layer layer,
            Quaternionfc cameraRotation,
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
        if (layer == null || cameraRotation == null) {
            return false;
        }
        if (layer.translucent() && isLayerFallbackTainted(layer)) {
            return false;
        }
        if (!captureOrMatchCameraBasis(cameraRotation)) {
            return false;
        }
        Bucket bucket = getOrCreateBucket(layer);
        bucket.append(x, y, z, size, u0, u1, v0, v1, argb, packedLight, facingMode, rollRadians);
        totalParticles++;
        return true;
    }

    /**
     * Convenience wrapper for single-camera callers/tests asserting acceptance.
     */
    public void add(
            SingleQuadParticle.Layer layer,
            Quaternionfc cameraRotation,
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
        if (!tryAdd(layer, cameraRotation, x, y, z, size, u0, u1, v0, v1, argb, packedLight, facingMode, rollRadians)) {
            throw new IllegalStateException("InstancedParticleBuckets rejected particle for layer " + layer);
        }
    }

    /**
     * Notifies Sodium's animated-sprite tracker so animated block/item particles (such as breaking
     * magma blocks or sea lanterns) continue animating even when vanilla {@code extractRotatedQuad}
     * is bypassed by GPU instancing.
     */
    public static void markSpriteActive(TextureAtlasSprite sprite) {
        if (sprite == null) {
            return;
        }
        SpriteUtil util = SpriteUtil.INSTANCE;
        if (util != null) {
            util.markSpriteActive(sprite);
        }
    }

    /**
     * Called when a vanilla fallback particle is about to be appended to {@code state} for
     * {@code layer}. If {@code layer} is translucent, marks it fallback-tainted for this frame and
     * drains any earlier instanced particles for that layer into {@code state} first so exact
     * vanilla insertion order is preserved even with OIT disabled.
     */
    public void onVanillaFallbackAdd(SingleQuadParticle.Layer layer, QuadParticleRenderState state) {
        if (drainingToVanilla || layer == null || !layer.translucent()) {
            return;
        }
        markTranslucentFallbackAndDrain(layer, state::add);
    }

    /**
     * Pure testable version of {@link #onVanillaFallbackAdd(SingleQuadParticle.Layer, QuadParticleRenderState)}.
     */
    public void markTranslucentFallbackAndDrain(SingleQuadParticle.Layer layer, VanillaQuadSink sink) {
        if (drainingToVanilla || layer == null || !layer.translucent()) {
            return;
        }
        markLayerFallbackTainted(layer);
        int idx = findLayerIndex(layer);
        if (idx < 0) {
            return;
        }
        Bucket bucket = buckets[idx];
        int count = bucket.count();
        if (count <= 0) {
            removeLayerSlot(idx);
            return;
        }
        // Snapshot words & remove layer slot BEFORE draining so recursive add() sees empty state.
        int wordCount = count * InstancedParticleFormat.INTS_PER_INSTANCE;
        int[] snapshot = Arrays.copyOf(bucket.words(), wordCount);
        removeLayerSlot(idx);
        totalParticles -= count;

        drainingToVanilla = true;
        try {
            emitPackedWordsToSink(layer, snapshot, count, sink);
        } finally {
            drainingToVanilla = false;
        }
    }

    /**
     * If total instanced particles in this frame are below {@link #MIN_INSTANCED_PARTICLES},
     * drains all buffered instanced particles into {@code state}'s vanilla storage so sparse
     * 1–7 particle frames avoid ring-buffer fences, UBO uploads, and extra pipeline switches.
     *
     * @return {@code true} if drained into vanilla; {@code false} if kept on the GPU-instanced path.
     */
    public boolean drainToStateIfBelowThreshold(QuadParticleRenderState state) {
        if (totalParticles <= 0 || totalParticles >= MIN_INSTANCED_PARTICLES) {
            return false;
        }
        drainAll(state::add);
        return true;
    }

    /**
     * Drains all buffered instanced particles across all layers into {@code sink} in exact
     * insertion order and clears all buckets.
     */
    public void drainAll(VanillaQuadSink sink) {
        if (totalParticles <= 0) {
            return;
        }
        drainingToVanilla = true;
        try {
            for (int i = 0; i < layerCount; i++) {
                SingleQuadParticle.Layer layer = layers[i];
                Bucket bucket = buckets[i];
                if (layer != null && bucket != null && bucket.count() > 0) {
                    emitPackedWordsToSink(layer, bucket.words(), bucket.count(), sink);
                }
            }
            for (int i = 0; i < layerCount; i++) {
                buckets[i].clear();
                layers[i] = null;
            }
            layerCount = 0;
            totalParticles = 0;
            hasCameraBasis = false;
        } finally {
            drainingToVanilla = false;
        }
    }

    private void emitPackedWordsToSink(
            SingleQuadParticle.Layer layer,
            int[] words,
            int count,
            VanillaQuadSink sink
    ) {
        Quaternionf q = this.scratchQuat;
        for (int i = 0; i < count; i++) {
            int base = i * InstancedParticleFormat.INTS_PER_INSTANCE;
            float x = Float.intBitsToFloat(words[base]);
            float y = Float.intBitsToFloat(words[base + 1]);
            float z = Float.intBitsToFloat(words[base + 2]);
            float size = Float.intBitsToFloat(words[base + 3]);
            float u0 = Float.intBitsToFloat(words[base + 4]);
            float u1 = Float.intBitsToFloat(words[base + 5]);
            float v0 = Float.intBitsToFloat(words[base + 6]);
            float v1 = Float.intBitsToFloat(words[base + 7]);
            int abgr = words[base + 8];
            int argb = InstancedParticleFormat.packColorArgbToAbgr(abgr);
            int lightRoll = words[base + 9];

            int lightU = InstancedParticleFormat.unpackLightU(lightRoll);
            int lightV = InstancedParticleFormat.unpackLightV(lightRoll);
            int packedLight = (lightV << 16) | lightU;

            if (InstancedParticleFormat.unpackFacingMode(lightRoll) == InstancedParticleFormat.FACING_LOOKAT_Y) {
                if (lastCamQy * lastCamQy + lastCamQw * lastCamQw < DEGENERATE_QUAT_NORM_SQ) {
                    q.identity();
                } else {
                    q.set(0.0F, lastCamQy, 0.0F, lastCamQw);
                }
            } else {
                q.set(lastCamQx, lastCamQy, lastCamQz, lastCamQw);
                if (q.lengthSquared() < DEGENERATE_QUAT_NORM_SQ) {
                    q.identity();
                }
            }
            float roll = InstancedParticleFormat.unpackRollRadians(lightRoll);
            if (roll != 0.0F) {
                q.rotateZ(roll);
            }

            sink.accept(layer, x, y, z, q.x, q.y, q.z, q.w, size, u0, u1, v0, v1, argb, packedLight);
        }
    }

    private boolean captureOrMatchCameraBasis(Quaternionfc camRot) {
        float qx = camRot.x();
        float qy = camRot.y();
        float qz = camRot.z();
        float qw = camRot.w();
        if (hasCameraBasis && totalParticles > 0) {
            return Float.floatToRawIntBits(qx) == Float.floatToRawIntBits(lastCamQx)
                    && Float.floatToRawIntBits(qy) == Float.floatToRawIntBits(lastCamQy)
                    && Float.floatToRawIntBits(qz) == Float.floatToRawIntBits(lastCamQz)
                    && Float.floatToRawIntBits(qw) == Float.floatToRawIntBits(lastCamQw);
        }
        lastCamQx = qx;
        lastCamQy = qy;
        lastCamQz = qz;
        lastCamQw = qw;
        BillboardBasisCalculator.computeCameraBasis(camRot, cameraBasis12, scratchQuat, scratchVec);
        hasCameraBasis = true;
        return true;
    }

    private boolean isLayerFallbackTainted(SingleQuadParticle.Layer layer) {
        for (int i = 0; i < fallbackTaintedCount; i++) {
            SingleQuadParticle.Layer tainted = fallbackTaintedLayers[i];
            if (tainted == layer || (tainted != null && tainted.equals(layer))) {
                return true;
            }
        }
        return false;
    }

    private void markLayerFallbackTainted(SingleQuadParticle.Layer layer) {
        if (isLayerFallbackTainted(layer)) {
            return;
        }
        if (fallbackTaintedCount == fallbackTaintedLayers.length) {
            fallbackTaintedLayers = Arrays.copyOf(fallbackTaintedLayers, fallbackTaintedLayers.length * 2);
        }
        fallbackTaintedLayers[fallbackTaintedCount++] = layer;
    }

    private int findLayerIndex(SingleQuadParticle.Layer layer) {
        for (int i = 0; i < layerCount; i++) {
            if (layers[i] == layer) {
                return i;
            }
        }
        for (int i = 0; i < layerCount; i++) {
            if (layers[i] != null && layers[i].equals(layer)) {
                return i;
            }
        }
        return -1;
    }

    private void removeLayerSlot(int idx) {
        Bucket removedBucket = buckets[idx];
        removedBucket.clear();
        int last = layerCount - 1;
        if (idx < last) {
            System.arraycopy(layers, idx + 1, layers, idx, last - idx);
            System.arraycopy(buckets, idx + 1, buckets, idx, last - idx);
        }
        layers[last] = null;
        // Keep the cleared Bucket instance pooled in the vacated tail slot for reuse.
        buckets[last] = removedBucket;
        layerCount = last;
    }

    private Bucket getOrCreateBucket(SingleQuadParticle.Layer layer) {
        // Linear scan over at most ~6 vanilla particle layers beats HashMap lookup and avoids boxing.
        int existing = findLayerIndex(layer);
        if (existing >= 0) {
            return buckets[existing];
        }
        if (layerCount == layers.length) {
            int newCap = layers.length * 2;
            layers = Arrays.copyOf(layers, newCap);
            buckets = Arrays.copyOf(buckets, newCap);
        }
        Bucket bucket = buckets[layerCount];
        if (bucket == null) {
            bucket = new Bucket(INITIAL_BUCKET_CAPACITY);
            buckets[layerCount] = bucket;
        } else {
            bucket.clear();
        }
        layers[layerCount] = layer;
        layerCount++;
        return bucket;
    }

    public boolean isEmpty() {
        return totalParticles == 0;
    }

    public int totalParticles() {
        return totalParticles;
    }

    public int layerCount() {
        return layerCount;
    }

    public SingleQuadParticle.Layer layerAt(int index) {
        return layers[index];
    }

    public Bucket bucketAt(int index) {
        return buckets[index];
    }

    public boolean hasCameraBasis() {
        return hasCameraBasis;
    }

    public float[] cameraBasis12() {
        return cameraBasis12;
    }

    public void clear() {
        for (int i = 0; i < layerCount; i++) {
            buckets[i].clear();
            layers[i] = null;
        }
        layerCount = 0;
        totalParticles = 0;
        hasCameraBasis = false;
        for (int i = 0; i < fallbackTaintedCount; i++) {
            fallbackTaintedLayers[i] = null;
        }
        fallbackTaintedCount = 0;
        drainingToVanilla = false;
    }

    public static final class Bucket {
        private int[] words;
        private int count;

        Bucket(int initialInstances) {
            this.words = new int[initialInstances * InstancedParticleFormat.INTS_PER_INSTANCE];
        }

        void append(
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
            int wordOffset = count * InstancedParticleFormat.INTS_PER_INSTANCE;
            if (wordOffset + InstancedParticleFormat.INTS_PER_INSTANCE > words.length) {
                int newInstances = Math.max(count + 1, (words.length / InstancedParticleFormat.INTS_PER_INSTANCE) * 2);
                words = Arrays.copyOf(words, newInstances * InstancedParticleFormat.INTS_PER_INSTANCE);
            }
            InstancedParticleFormat.packToIntArray(
                    words, wordOffset,
                    x, y, z, size, u0, u1, v0, v1, argb, packedLight, facingMode, rollRadians
            );
            count++;
        }

        public int[] words() {
            return words;
        }

        public int count() {
            return count;
        }

        void clear() {
            count = 0;
        }
    }
}
