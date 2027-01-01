package org.aurora.borealium.mixin.p2sched;

import net.caffeinemc.mods.sodium.client.render.chunk.vertex.builder.ChunkMeshBufferBuilder;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.sched2.MeshSlabRetentionPolicy;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.foreign.MemorySegment;

/**
 * Eliminates Sodium's {@code 21x nmemRealloc(2.5 MiB)} per chunk in
 * {@link ChunkMeshBufferBuilder#start(int)} (which triggers {@code mremap} TLB shootdowns
 * onto the Render Thread) by using lazy {@code 80 KiB} initial allocation and high-water slab
 * retention with bounded cap + idle hysteresis shrink.
 */
@Mixin(value = ChunkMeshBufferBuilder.class, remap = false)
public abstract class ChunkMeshBufferBuilderSlabMixin {
    @Shadow
    private MemorySegment buffer;

    @Shadow
    private int vertexCount;

    @Shadow
    private int vertexCapacity;

    @Shadow
    private int sectionIndex;

    @Unique
    private int borealium$lowUsageStreak;

    @Invoker("reallocate")
    protected abstract void borealium$invokeReallocate(int capacity);

    @Inject(method = "start", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$retainSlabOnStart(int sectionIndex, CallbackInfo ci) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_P2_SCHED) == 0) {
            return;
        }

        int lastUsed = this.vertexCount;
        this.vertexCount = 0;
        this.sectionIndex = sectionIndex;

        int cap = this.vertexCapacity;
        if (this.buffer == null || cap <= 0) {
            this.borealium$lowUsageStreak = 0;
            this.vertexCapacity = 0;
            ci.cancel();
            return;
        }

        if (cap > MeshSlabRetentionPolicy.MAX_RETAINED_VERTICES) {
            this.borealium$lowUsageStreak = 0;
            this.borealium$invokeReallocate(MeshSlabRetentionPolicy.MAX_RETAINED_VERTICES);
            ci.cancel();
            return;
        }

        int nextStreak = (lastUsed <= MeshSlabRetentionPolicy.LOW_USAGE_THRESHOLD_VERTICES)
                ? Math.min(MeshSlabRetentionPolicy.IDLE_SHRINK_BUILDS, Math.max(0, this.borealium$lowUsageStreak) + 1)
                : 0;

        if (cap > MeshSlabRetentionPolicy.IDLE_TARGET_VERTICES
                && nextStreak >= MeshSlabRetentionPolicy.IDLE_SHRINK_BUILDS) {
            this.borealium$lowUsageStreak = 0;
            this.borealium$invokeReallocate(MeshSlabRetentionPolicy.IDLE_TARGET_VERTICES);
            ci.cancel();
            return;
        }

        this.borealium$lowUsageStreak = nextStreak;
        ci.cancel();
    }

    @Inject(method = "grow", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$lazyInitialGrow(int len, CallbackInfo ci) {
        if (this.buffer == null || this.vertexCapacity <= 0) {
            int target = MeshSlabRetentionPolicy.computeGrowCapacity(false, 0, this.vertexCount, len);
            this.borealium$invokeReallocate(target);
            ci.cancel();
        }
    }

    @Inject(method = "destroy", at = @At("TAIL"), require = 0)
    private void borealium$resetSlabStateOnDestroy(CallbackInfo ci) {
        this.vertexCapacity = 0;
        this.vertexCount = 0;
        this.borealium$lowUsageStreak = 0;
    }
}
