package org.aurora.borealium.mixin.p2sched;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.objects.Reference2ReferenceMap;
import net.caffeinemc.mods.sodium.client.util.NativeBuffer;
import org.aurora.borealium.sched2.ConcurrentReference2ReferenceMap;
import org.aurora.borealium.sched2.NativeBufferDeallocGuard;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.ref.Reference;

/**
 * Replaces Sodium's global {@code Reference2ReferenceMaps.synchronize(...)} monitor on
 * {@code NativeBuffer.ACTIVE_BUFFERS} with a lock-free {@link ConcurrentReference2ReferenceMap}
 * (direct identity keys for {@code PhantomReference}), eliminating Render-Thread vs ChunkBuilder
 * worker lock contention during meshing bursts, while hardening {@code NativeBuffer} against
 * cross-thread ARM64 double-free races via atomic deallocation ownership, reachability fences, and
 * null-safe reclaim checks.
 */
@Mixin(value = NativeBuffer.class, remap = false)
public abstract class NativeBufferLockFreeMixin {
    @Shadow
    @Final
    @Mutable
    @SuppressWarnings("rawtypes")
    private static Reference2ReferenceMap ACTIVE_BUFFERS;

    @Inject(method = "<clinit>", at = @At("TAIL"), require = 0)
    private static void borealium$replaceActiveBuffersWithConcurrentMap(CallbackInfo ci) {
        ACTIVE_BUFFERS = new ConcurrentReference2ReferenceMap<>(256, true);
    }

    @Inject(method = "<init>(I)V", at = @At("RETURN"), require = 0)
    private void borealium$fenceConstructorReachability(int size, CallbackInfo ci) {
        Reference.reachabilityFence(this);
    }

    @WrapMethod(method = "free", require = 0)
    private void borealium$freeWithReachabilityFence(Operation<Void> original) {
        try {
            original.call();
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    @Inject(
        method = "deallocate(Lnet/caffeinemc/mods/sodium/client/util/NativeBuffer$BufferReference;)V",
        at = @At("HEAD"),
        cancellable = true,
        require = 0
    )
    private static void borealium$guardAtomicDeallocate(@Coerce Object ref, CallbackInfo ci) {
        if (!NativeBufferDeallocGuard.tryClaimDeallocation(ref)) {
            ci.cancel();
        }
    }

    @WrapOperation(
        method = "reclaim(Z)V",
        at = @At(
            value = "FIELD",
            target = "Lnet/caffeinemc/mods/sodium/client/util/NativeBuffer$BufferReference;freed:Z",
            opcode = Opcodes.GETFIELD
        ),
        require = 0
    )
    private static boolean borealium$guardReclaimFreedCheck(@Coerce Object buf, Operation<Boolean> original) {
        if (NativeBufferDeallocGuard.isAlreadyDeallocatedOrNull(buf)) {
            return true;
        }
        return original.call(buf);
    }
}
