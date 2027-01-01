package org.aurora.borealium.mixin.t4;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.GpuFence;
import it.unimi.dsi.fastutil.PriorityQueue;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import net.caffeinemc.mods.sodium.client.gpu.arena.staging.MappedStagingBuffer;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.uma.UmaCopyCoalescer;
import org.aurora.borealium.uma.UmaCopyCommandAccess;
import org.aurora.borealium.uma.UmaDetector;
import org.aurora.borealium.uma.UmaMappedBufferAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;

@Mixin(value = MappedStagingBuffer.class, remap = false)
public abstract class MappedStagingBufferMixin {
    @Unique
    private static final MethodHandle BOREALIUM_MAPPED_BUFFER_GETTER = borealium$findMappedBufferGetter();

    @Unique
    private static final MethodHandle BOREALIUM_FENCED_REGION_CTOR = borealium$findFencedRegionCtor();

    @Shadow
    @Final
    private PriorityQueue<Object> pendingCopies;

    @Shadow
    @Final
    private PriorityQueue<Object> fencedRegions;

    @Shadow
    private int start;

    @Shadow
    private int pos;

    @Shadow
    @Final
    private int capacity;

    @Shadow
    private int remaining;

    @Unique
    private final UmaCopyCoalescer.Scratch borealium$coalesceScratch = new UmaCopyCoalescer.Scratch();

    @Unique
    private final UmaCopyCoalescer.RingCursor borealium$ringCursor = new UmaCopyCoalescer.RingCursor();

    @Unique
    private final ReferenceArrayList<Object> borealium$drainedCopies = new ReferenceArrayList<>();

    @Unique
    private UmaMappedBufferAccess borealium$cachedMappedBuffer;

    @Inject(method = "flush", at = @At("HEAD"), cancellable = true)
    private void borealium$coalesceAndFlush(CallbackInfo ci) {
        int bits = BorealiumServices.featureBits;
        if ((bits & BorealiumServices.BIT_ENABLED) == 0
                || (bits & BorealiumServices.BIT_UMA_ZERO_COPY) == 0) {
            return;
        }
        if (this.borealium$coalesceAndFlushSlow((bits & BorealiumServices.BIT_F3_TELEMETRY) != 0)) {
            ci.cancel();
        }
    }

    @Unique
    private boolean borealium$coalesceAndFlushSlow(boolean recordMetrics) {
        if (this.pendingCopies.size() <= 1
                || !UmaDetector.isCurrentDeviceUma()
                || BOREALIUM_MAPPED_BUFFER_GETTER == null
                || BOREALIUM_FENCED_REGION_CTOR == null) {
            return false;
        }

        UmaMappedBufferAccess mapped = borealium$getMappedBufferAccess();
        if (mapped == null) {
            return false;
        }

        GpuBuffer stagingGpuBuffer = mapped.borealium$buffer();
        long stagingMapAddr = mapped.borealium$mapAddr();
        if (stagingGpuBuffer == null || stagingMapAddr == 0L) {
            return false;
        }

        if (!(this.pendingCopies.first() instanceof UmaCopyCommandAccess)) {
            return false;
        }

        UmaCopyCoalescer.Scratch scratch = this.borealium$coalesceScratch;
        ReferenceArrayList<Object> drained = this.borealium$drainedCopies;
        scratch.reset();
        drained.clear();
        long originalQueuedBytes = 0L;
        int seq = 0;

        while (!this.pendingCopies.isEmpty()) {
            Object raw = this.pendingCopies.dequeue();
            drained.add(raw);
            if (!(raw instanceof UmaCopyCommandAccess cmd)) {
                /* Drain remaining elements and re-enqueue all items in exact original FIFO order. */
                while (!this.pendingCopies.isEmpty()) {
                    drained.add(this.pendingCopies.dequeue());
                }
                for (int i = 0, n = drained.size(); i < n; i++) {
                    this.pendingCopies.enqueue(drained.get(i));
                }
                drained.clear();
                scratch.reset();
                return false;
            }
            long cmdBytes = cmd.borealium$bytes();
            originalQueuedBytes += cmdBytes;
            scratch.add(
                    cmd.borealium$buffer(),
                    cmd.borealium$readOffset(),
                    cmd.borealium$writeOffset(),
                    cmdBytes,
                    seq++
            );
        }
        drained.clear();

        UmaCopyCoalescer.RingCursor ring = this.borealium$ringCursor;
        ring.reset(this.capacity, this.pos, this.remaining);

        // Zero gap for live shared Sodium arenas so neighboring allocations are never overwritten.
        int outCount = scratch.coalesce(
                0L,
                UmaCopyCoalescer.DEFAULT_MAX_REPACK_GROUP_BYTES,
                UmaCopyCoalescer.DEFAULT_MAX_BYTES_PER_SAVED_COPY,
                ring
        );

        this.pos = ring.pos;
        this.remaining = ring.remaining;

        CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
        for (int i = 0; i < outCount; i++) {
            if (scratch.outRepacked(i)) {
                scratch.materializeRepack(stagingMapAddr, i);
            }
            GpuBuffer dstBuffer = (GpuBuffer) scratch.outBuffer(i);
            encoder.copyToBuffer(
                    stagingGpuBuffer.slice(scratch.outReadOffset(i), scratch.outBytes(i)),
                    dstBuffer.slice(scratch.outWriteOffset(i), scratch.outBytes(i))
            );
        }

        if (recordMetrics) {
            int saved = scratch.copiesSaved();
            if (saved > 0) {
                BorealiumMetrics.INSTANCE.stagingCopiesCoalesced.addAndGet(saved);
            }
        }

        int fencedLength = (int) Math.min(Integer.MAX_VALUE, originalQueuedBytes + ring.extraBytes);
        Object region = borealium$newFencedRegion(encoder.createFence(), fencedLength);
        if (region != null) {
            this.fencedRegions.enqueue(region);
        }
        scratch.reset();
        this.start = this.pos;
        return true;
    }

    @Inject(method = "delete", at = @At("HEAD"))
    private void borealium$clearTrackingOnDelete(CallbackInfo ci) {
        this.borealium$drainedCopies.clear();
        this.borealium$coalesceScratch.reset();
        this.borealium$cachedMappedBuffer = null;
    }

    @Unique
    private UmaMappedBufferAccess borealium$getMappedBufferAccess() {
        UmaMappedBufferAccess cached = this.borealium$cachedMappedBuffer;
        if (cached != null) {
            return cached;
        }
        try {
            Object raw = BOREALIUM_MAPPED_BUFFER_GETTER.invokeExact((Object) this);
            if (raw instanceof UmaMappedBufferAccess access) {
                this.borealium$cachedMappedBuffer = access;
                return access;
            }
            return null;
        } catch (Throwable e) {
            return null;
        }
    }

    @Unique
    private static Object borealium$newFencedRegion(GpuFence fence, int length) {
        try {
            return BOREALIUM_FENCED_REGION_CTOR.invokeExact(fence, length);
        } catch (Throwable e) {
            return null;
        }
    }

    @Unique
    private static MethodHandle borealium$findMappedBufferGetter() {
        try {
            Field f = MappedStagingBuffer.class.getDeclaredField("mappedBuffer");
            f.setAccessible(true);
            return MethodHandles.lookup()
                    .unreflectGetter(f)
                    .asType(MethodType.methodType(Object.class, Object.class));
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    @Unique
    private static MethodHandle borealium$findFencedRegionCtor() {
        try {
            Class<?> cls = Class.forName(
                    "net.caffeinemc.mods.sodium.client.gpu.arena.staging.MappedStagingBuffer$FencedMemoryRegion",
                    false,
                    MappedStagingBuffer.class.getClassLoader()
            );
            Constructor<?> ctor = cls.getDeclaredConstructor(GpuFence.class, int.class);
            ctor.setAccessible(true);
            return MethodHandles.lookup()
                    .unreflectConstructor(ctor)
                    .asType(MethodType.methodType(Object.class, GpuFence.class, int.class));
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }
}
