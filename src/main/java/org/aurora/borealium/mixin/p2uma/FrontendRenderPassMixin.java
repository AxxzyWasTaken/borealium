package org.aurora.borealium.mixin.p2uma;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.frontend.FrontendRenderPass;
import com.mojang.renderpearl.frontend.FrontendRenderPipeline;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import org.aurora.borealium.uma2.RenderPassInvalidationBridge;
import org.aurora.borealium.uma2.UmaHardwareGate;
import org.aurora.borealium.vk2.DirectTerrainRenderPassAccess;
import org.aurora.borealium.vk2.DirectUmaUploads;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;

/**
 * RenderPearl {@link FrontendRenderPass} state-elision and allocation reduction:
 * <ul>
 *   <li>Skips redundant format validation, backend pipeline bind, and uniform replay when re-binding
 *       the already-bound {@link FrontendRenderPipeline}.</li>
 *   <li>Eliminates per-draw {@code new TextureViewAndSampler(view, sampler)} allocations when the
 *       same texture view + sampler identity is already bound under that uniform name.</li>
 *   <li>Skips redundant vertex-buffer and index-buffer validation + backend forwarding when the
 *       exact buffer slice / index type is already bound.</li>
 * </ul>
 *
 * <p>Uses a monotonic backend invalidation epoch plus per-resource dirty flags so an external raw
 * command-buffer hook (such as {@code sgvulkanite}) forces every resource category (pipeline,
 * uniforms, each VB slot, and IB) to re-sync to the backend before elision resumes for that resource.
 */
@Mixin(value = FrontendRenderPass.class, remap = false)
public abstract class FrontendRenderPassMixin implements DirectTerrainRenderPassAccess {
    @Shadow
    @Final
    private RenderPassBackend backend;

    @Shadow
    private boolean isClosed;

    @Shadow
    private FrontendRenderPipeline boundPipeline;

    @Shadow
    @Final
    private GpuBufferSlice[] vertexBuffers;

    @Shadow
    protected GpuBuffer indexBuffer;

    @Shadow
    @Final
    protected HashMap<String, Object> uniforms;

    @Shadow
    private void validateDraw(Collection<String> ignored, boolean isIndirect, boolean isIndexed) {
        throw new AssertionError();
    }

    @Unique
    private IndexType borealium$boundIndexType;

    @Unique
    private long borealium$syncedEpoch = -1L;

    @Unique
    private boolean borealium$pipelineNeedsSync = true;

    @Unique
    private int borealium$vbNeedsSyncMask = 0xFFFF;

    @Unique
    private boolean borealium$ibNeedsSync = true;

    @Unique
    private boolean borealium$uniformsNeedSync = true;

    @Unique
    private void borealium$markAllNeedsSync() {
        this.borealium$boundIndexType = null;
        this.borealium$pipelineNeedsSync = true;
        this.borealium$vbNeedsSyncMask = 0xFFFF;
        this.borealium$ibNeedsSync = true;
        this.borealium$uniformsNeedSync = true;
    }

    @Unique
    private boolean borealium$syncEpochAndCanElide() {
        if (!UmaHardwareGate.isPhase2UmaActive()
                || !(backend instanceof RenderPassInvalidationBridge bridge)) {
            borealium$markAllNeedsSync();
            return false;
        }
        long epoch = bridge.borealium$invalidationEpoch();
        if (epoch != this.borealium$syncedEpoch) {
            this.borealium$syncedEpoch = epoch;
            borealium$markAllNeedsSync();
        }
        return !bridge.borealium$hasExternalInvalidation();
    }

    @Inject(method = "setPipeline(Lcom/mojang/renderpearl/api/pipeline/CompiledRenderPipeline;)V", at = @At("HEAD"), cancellable = true)
    private void borealium$elideIdenticalPipeline(CompiledRenderPipeline pipeline, CallbackInfo ci) {
        boolean canElide = borealium$syncEpochAndCanElide();
        if (canElide
                && !this.borealium$pipelineNeedsSync
                && pipeline != null
                && pipeline == this.boundPipeline) {
            ci.cancel();
            return;
        }
        // Vanilla FrontendRenderPass.setPipeline forwards pipeline + replays all uniforms to backend.
        this.borealium$pipelineNeedsSync = false;
        this.borealium$uniformsNeedSync = false;
    }

    @Inject(
            method = "setUniform(Ljava/lang/String;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Lcom/mojang/renderpearl/api/textures/GpuSampler;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void borealium$elideIdenticalTextureViewAndSampler(
            String name,
            GpuTextureView view,
            GpuSampler sampler,
            CallbackInfo ci
    ) {
        if (!borealium$syncEpochAndCanElide()
                || this.borealium$uniformsNeedSync
                || view == null
                || sampler == null) {
            return;
        }
        Object prev = this.uniforms.get(name);
        if (prev instanceof TextureViewAndSampler tvs && tvs.view() == view && tvs.sampler() == sampler) {
            // Identical view + sampler already recorded in uniforms map and forwarded on last pipeline bind.
            ci.cancel();
        }
    }

    @Inject(method = "setVertexBuffer(ILcom/mojang/renderpearl/api/buffers/GpuBufferSlice;)V", at = @At("HEAD"), cancellable = true)
    private void borealium$elideIdenticalVertexBuffer(int slot, GpuBufferSlice slice, CallbackInfo ci) {
        boolean canElide = borealium$syncEpochAndCanElide();
        if (slot < 0 || slot >= 16 || slice == null) {
            return;
        }
        int slotBit = 1 << slot;
        boolean needsSync = (this.borealium$vbNeedsSyncMask & slotBit) != 0;
        if (canElide && !needsSync && !DirectUmaUploads.hasActiveRing(slice.buffer())) {
            GpuBufferSlice prev = this.vertexBuffers[slot];
            if (prev != null
                    && prev.buffer() == slice.buffer()
                    && prev.offset() == slice.offset()
                    && prev.length() == slice.length()
                    && !slice.buffer().isClosed()) {
                ci.cancel();
                return;
            }
        }
        this.borealium$vbNeedsSyncMask &= ~slotBit;
    }

    @Inject(
            method = "setIndexBuffer(Lcom/mojang/renderpearl/api/buffers/GpuBuffer;Lcom/mojang/renderpearl/api/pipeline/IndexType;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void borealium$elideIdenticalIndexBuffer(GpuBuffer buffer, IndexType type, CallbackInfo ci) {
        boolean canElide = borealium$syncEpochAndCanElide();
        if (canElide
                && !this.borealium$ibNeedsSync
                && buffer != null
                && !DirectUmaUploads.hasActiveRing(buffer)
                && buffer == this.indexBuffer
                && type == this.borealium$boundIndexType) {
            ci.cancel();
            return;
        }
        this.borealium$boundIndexType = type;
        this.borealium$ibNeedsSync = false;
    }

    @Inject(method = "close()V", at = @At("HEAD"))
    private void borealium$invalidateBackendOnClose(CallbackInfo ci) {
        borealium$markAllNeedsSync();
        this.borealium$syncedEpoch = -1L;
        if (backend instanceof RenderPassInvalidationBridge bridge) {
            bridge.borealium$invalidateTrackedState();
        }
    }

    @Override
    public boolean vk2$drawIndexedBatchFromIndirect(long pCommandsAddr, int drawCount) {
        if (this.isClosed) {
            throw new IllegalStateException("Can't use a closed render pass");
        }
        if (drawCount <= 0 || pCommandsAddr == 0L) {
            return true;
        }
        this.validateDraw(List.of(), false, true);
        return this.backend instanceof DirectTerrainRenderPassAccess vkPass
                && vkPass.vk2$drawIndexedBatchFromIndirect(pCommandsAddr, drawCount);
    }

    @Override
    public boolean vk2$drawIndexedBatchFromMultiDraw(long pCommandsAddr, int drawCount) {
        if (this.isClosed) {
            throw new IllegalStateException("Can't use a closed render pass");
        }
        if (drawCount <= 0 || pCommandsAddr == 0L) {
            return true;
        }
        this.validateDraw(List.of(), false, true);
        return this.backend instanceof DirectTerrainRenderPassAccess vkPass
                && vkPass.vk2$drawIndexedBatchFromMultiDraw(pCommandsAddr, drawCount);
    }
}
