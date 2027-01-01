package org.aurora.borealium.mixin.chunkload;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.UniformBufferManager;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.BuilderTaskOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.executor.ChunkJobResult;
import net.caffeinemc.mods.sodium.client.render.viewport.Viewport;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.chunkload.ChunkUploadPacer;
import org.joml.Vector3dc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * Adaptive microsecond-budgeted chunk-upload pacer hook on Sodium's {@link RenderSectionManager}.
 *
 * <p>Uses only non-conflicting {@code @Inject} and MixinExtras {@code @WrapOperation} (zero
 * {@code @Overwrite}, zero nested classes) so it composes cleanly alongside Polydium 1.5.3 and
 * {@code RenderSectionManagerFastPathMixin}.</p>
 */
@Mixin(value = RenderSectionManager.class, remap = false)
public abstract class ChunkUploadPacerMixin {

    @Shadow
    @Final
    private ConcurrentLinkedDeque<ChunkJobResult<? extends BuilderTaskOutput>> buildResults;

    @Shadow
    private Vector3dc cameraPosition;

    @Shadow
    private long averageFrameDuration;

    @Unique
    private final ChunkUploadPacer borealium$uploadPacer = new ChunkUploadPacer();

    @Unique
    private boolean borealium$immediateUpdate;

    @Inject(method = "updateChunks", at = @At("HEAD"), require = 0)
    private void borealium$trackImmediateUpdate(Viewport viewport, boolean immediate, CallbackInfo ci) {
        this.borealium$immediateUpdate = immediate;
    }

    @WrapOperation(
            method = "processChunkBuilds",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/RenderSectionManager;processChunkBuildResults(Ljava/util/ArrayList;Lnet/caffeinemc/mods/sodium/client/render/viewport/Viewport;Lnet/caffeinemc/mods/sodium/client/render/chunk/UniformBufferManager;)I"
            ),
            require = 0
    )
    private int borealium$paceChunkBuildUploads(
            RenderSectionManager instance,
            ArrayList<BuilderTaskOutput> results,
            Viewport viewport,
            UniformBufferManager uniformBufferManager,
            Operation<Integer> original
    ) {
        boolean immediateFrame = this.borealium$immediateUpdate;
        this.borealium$immediateUpdate = false;
        ChunkUploadPacer pacer = this.borealium$uploadPacer;

        if (!BorealiumServices.isActive() || immediateFrame) {
            pacer.drainAllInto(results);
            return original.call(instance, results, viewport, uniformBufferManager);
        }
        if (results.size() <= 1 && !pacer.hasPending()) {
            return original.call(instance, results, viewport, uniformBufferManager);
        }

        int combinedFlags = 0;
        long frameStartNs = pacer.beginPacedFrame(results, this.cameraPosition, this.averageFrameDuration);
        int uploaded = 0;
        try {
            ArrayList<BuilderTaskOutput> immediateBatch = pacer.takeImmediateBatch();
            if (immediateBatch != null) {
                try {
                    combinedFlags |= original.call(instance, immediateBatch, viewport, uniformBufferManager);
                    uploaded += immediateBatch.size();
                } finally {
                    results.addAll(immediateBatch);
                }
            }

            while (true) {
                ArrayList<BuilderTaskOutput> slice = pacer.pollNextBudgetedSlice(frameStartNs, uploaded);
                if (slice == null) {
                    break;
                }
                long sliceStartNs = pacer.nanoTime();
                try {
                    combinedFlags |= original.call(instance, slice, viewport, uniformBufferManager);
                    uploaded += slice.size();
                } finally {
                    long sliceDurNs = pacer.nanoTime() - sliceStartNs;
                    pacer.recordObservedSlice(slice, sliceDurNs);
                    results.addAll(slice);
                }
            }
        } finally {
            BuilderTaskOutput nextWake = pacer.finishPacedFrame();
            if (nextWake != null) {
                this.buildResults.addFirst(ChunkJobResult.successfully(nextWake));
            }
        }
        return combinedFlags;
    }

    @Inject(method = "destroy", at = @At("HEAD"), require = 0)
    private void borealium$destroyDeferredChunkOutputs(CallbackInfo ci) {
        this.borealium$uploadPacer.destroyAll();
    }
}
