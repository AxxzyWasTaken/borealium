package org.aurora.borealium.particles;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.QuadParticleFeatureRenderer;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.client.renderer.texture.AbstractTexture;
import org.aurora.borealium.compat.ModCompatMatrix;

import java.util.ArrayList;
import java.util.List;

/**
 * Per-{@link QuadParticleFeatureRenderer} GPU-instanced billboard renderer backed by
 * {@link ParticleInstanceRingBuffer}.
 *
 * <p>Stores prepared layer draws indexed in 1:1 lockstep with {@code QuadParticleFeatureRenderer.groups}
 * so multi-pass OIT ({@code DEPTH_BOUNDS}, {@code TRANSMITTANCE}, {@code ACCUMULATE}) reuses the
 * exact same immutable GPU vertex/UBO slices without re-uploading or releasing until
 * {@link #finishExecute()}.</p>
 */
public final class InstancedParticleRenderer implements AutoCloseable {
    private static final PreparedInstancedGroup EMPTY_GROUP = new PreparedInstancedGroup(List.of());

    private ParticleInstanceRingBuffer<GpuBuffer, GpuFence> ringBuffer;
    private final List<PreparedInstancedGroup> preparedGroups = new ArrayList<>();
    private boolean ringFrameOpen;

    public void beginPrepare() {
        // Recover cleanly if a prior frame skipped finishExecute().
        if (ringFrameOpen && ringBuffer != null) {
            ringBuffer.endFrame();
            ringFrameOpen = false;
        }
        preparedGroups.clear();
        ModCompatMatrix.refreshIrisState();
        if (InstancedParticlePipelines.isFeatureEnabled()) {
            InstancedParticlePipelines.ensureCompiledOnRenderThread();
        }
    }

    public void prepareGroup(FeatureFrameContext ctx, List<QuadParticleFeatureRenderer.Submit> submits) {
        if (submits == null || submits.isEmpty()) {
            return;
        }
        List<PreparedInstancedLayer> groupLayers = null;

        for (int i = 0; i < submits.size(); i++) {
            QuadParticleFeatureRenderer.Submit submit = submits.get(i);
            QuadParticleRenderState state = submit.particles();
            if (!(state instanceof InstancedQuadParticleStateAccess access) || !access.borealium$hasInstancedParticles()) {
                continue;
            }
            InstancedParticleBuckets buckets = access.borealium$instancedBuckets();
            if (buckets == null || buckets.isEmpty() || !buckets.hasCameraBasis()) {
                continue;
            }
            boolean wantTranslucent = submit.translucent();
            int layerCount = buckets.layerCount();
            ParticleInstanceRingBuffer.BufferSlice<GpuBuffer> cameraSlice = null;

            for (int l = 0; l < layerCount; l++) {
                SingleQuadParticle.Layer layer = buckets.layerAt(l);
                if (layer == null || layer.translucent() != wantTranslucent) {
                    continue;
                }
                InstancedParticleBuckets.Bucket bucket = buckets.bucketAt(l);
                if (bucket == null || bucket.count() <= 0) {
                    continue;
                }
                ParticleInstanceRingBuffer<GpuBuffer, GpuFence> ring = ensureRingFrameOpen();
                if (cameraSlice == null) {
                    cameraSlice = ring.uploadCameraBasis(buckets.cameraBasis12());
                }
                List<ParticleInstanceRingBuffer.InstanceChunk<GpuBuffer>> chunks = new ArrayList<>(1);
                ring.uploadBucket(bucket.words(), bucket.count(), chunks);
                if (chunks.isEmpty()) {
                    continue;
                }
                AbstractTexture texture = ctx.textureManager().getTexture(layer.textureAtlasLocation());
                if (groupLayers == null) {
                    groupLayers = new ArrayList<>(4);
                }
                groupLayers.add(new PreparedInstancedLayer(layer, texture, cameraSlice, chunks));
            }
        }

        preparedGroups.add(groupLayers == null ? EMPTY_GROUP : new PreparedInstancedGroup(groupLayers));
    }

    public void executeGroup(OitStage oitStage, RenderPass renderPass, int groupIndex) {
        if (groupIndex < 0 || groupIndex >= preparedGroups.size()) {
            return;
        }
        PreparedInstancedGroup group = preparedGroups.get(groupIndex);
        List<PreparedInstancedLayer> layers = group.layers;
        if (layers.isEmpty()) {
            return;
        }

        ParticleInstanceRingBuffer.BufferSlice<GpuBuffer> boundCameraSlice = null;
        CompiledRenderPipeline boundPipeline = null;

        for (int i = 0; i < layers.size(); i++) {
            PreparedInstancedLayer prepared = layers.get(i);
            RenderPipeline pipelineDesc = InstancedParticlePipelines.selectPipeline(oitStage, prepared.layer.translucent());
            CompiledRenderPipeline compiled = RenderSystem.getCompiledPipelineNullable(pipelineDesc);
            if (compiled == null) {
                InstancedParticlePipelines.markCompileFailed();
                continue;
            }
            if (compiled != boundPipeline) {
                renderPass.setPipeline(compiled);
                boundPipeline = compiled;
            }
            ParticleInstanceRingBuffer.BufferSlice<GpuBuffer> cam = prepared.cameraSlice;
            if (cam != boundCameraSlice) {
                GpuBufferSlice camGpuSlice = cam.buffer().slice(cam.byteOffset(), cam.byteLength());
                renderPass.setUniform(InstancedParticlePipelines.CAMERA_UNIFORM_NAME, camGpuSlice);
                boundCameraSlice = cam;
            }
            renderPass.setUniform("Sampler0", prepared.texture.getTextureView(), prepared.texture.getSampler());

            List<ParticleInstanceRingBuffer.InstanceChunk<GpuBuffer>> chunks = prepared.chunks;
            for (int c = 0; c < chunks.size(); c++) {
                ParticleInstanceRingBuffer.InstanceChunk<GpuBuffer> chunk = chunks.get(c);
                renderPass.setVertexBuffer(0, chunk.buffer().slice(chunk.byteOffset(), chunk.byteLength()));
                renderPass.draw(4, chunk.instanceCount(), 0, 0);
            }
        }
    }

    public void finishExecute() {
        preparedGroups.clear();
        if (ringFrameOpen && ringBuffer != null) {
            ringBuffer.endFrame();
            ringFrameOpen = false;
        }
    }

    @Override
    public void close() {
        preparedGroups.clear();
        ringFrameOpen = false;
        if (ringBuffer != null) {
            ringBuffer.close();
            ringBuffer = null;
        }
    }

    private ParticleInstanceRingBuffer<GpuBuffer, GpuFence> ensureRingFrameOpen() {
        if (ringBuffer == null) {
            ringBuffer = ParticleInstanceRingBuffer.createRenderPearl();
        }
        if (!ringFrameOpen) {
            ringBuffer.beginFrame();
            ringFrameOpen = true;
        }
        return ringBuffer;
    }

    private record PreparedInstancedGroup(List<PreparedInstancedLayer> layers) {}

    private record PreparedInstancedLayer(
            SingleQuadParticle.Layer layer,
            AbstractTexture texture,
            ParticleInstanceRingBuffer.BufferSlice<GpuBuffer> cameraSlice,
            List<ParticleInstanceRingBuffer.InstanceChunk<GpuBuffer>> chunks
    ) {}
}
