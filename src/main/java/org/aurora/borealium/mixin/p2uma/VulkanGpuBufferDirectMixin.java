package org.aurora.borealium.mixin.p2uma;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import org.aurora.borealium.uma2.OneShotRunnable;
import org.aurora.borealium.uma2.PersistentMappedBufferAccess;
import org.aurora.borealium.uma2.UmaHardwareGate;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.util.vma.VmaAllocationInfo;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.LongBuffer;
import java.util.function.Supplier;

/**
 * UMA Layer 0: Persistently maps host-visible {@code VulkanGpuBuffer$Direct} allocations via
 * {@code VMA_ALLOCATION_CREATE_MAPPED_BIT} and caches {@code VmaAllocationInfo.pMappedData},
 * eliminating per-upload {@code vmaMapMemory}/{@code vmaUnmapMemory} syscalls and ARM64 TLB shootdowns.
 *
 * <p>Uses a static {@code @WrapOperation} with a ThreadLocal handoff to {@code @Inject(RETURN)} so
 * Java 25 flexible constructor bodies (where {@code vmaCreateBuffer} runs before {@code super(...)})
 * remain strictly JVM-verifier-clean.
 */
@Mixin(value = VulkanGpuBuffer.Direct.class, remap = false)
public abstract class VulkanGpuBufferDirectMixin implements PersistentMappedBufferAccess {
    @Unique
    private static final ThreadLocal<long[]> BOREALIUM_PENDING_ALLOC = ThreadLocal.withInitial(() -> new long[]{0L, -1L});

    @Unique
    private static final int BOREALIUM_HOST_COHERENT_MASK =
            VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;

    @Unique
    private static final int BOREALIUM_VMA_HOST_ACCESS_MASK =
            Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT
                    | Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_RANDOM_BIT;

    @Shadow
    private int mappingRefCount;

    @Unique
    private long borealium$persistentMappedPtr;

    @Unique
    private int borealium$memoryTypeIndex = -1;

    @WrapOperation(
            method = "<init>(Lcom/mojang/renderpearl/backend/vulkan/VulkanDevice;Ljava/util/function/Supplier;IJZ)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/util/vma/Vma;vmaCreateBuffer(JLorg/lwjgl/vulkan/VkBufferCreateInfo;Lorg/lwjgl/util/vma/VmaAllocationCreateInfo;Ljava/nio/LongBuffer;Lorg/lwjgl/PointerBuffer;Lorg/lwjgl/util/vma/VmaAllocationInfo;)I"
            )
    )
    private static int borealium$createPersistentlyMappedBuffer(
            long allocator,
            VkBufferCreateInfo pBufferCreateInfo,
            VmaAllocationCreateInfo pAllocationCreateInfo,
            LongBuffer pBuffer,
            PointerBuffer pAllocation,
            VmaAllocationInfo pAllocationInfo,
            Operation<Integer> original
    ) {
        long[] pending = BOREALIUM_PENDING_ALLOC.get();
        pending[0] = 0L;
        pending[1] = -1L;

        if (!UmaHardwareGate.isPersistentMappingActive()
                || (pAllocationCreateInfo.requiredFlags() & BOREALIUM_HOST_COHERENT_MASK) != BOREALIUM_HOST_COHERENT_MASK
                || (pAllocationCreateInfo.flags() & BOREALIUM_VMA_HOST_ACCESS_MASK) == 0) {
            return original.call(allocator, pBufferCreateInfo, pAllocationCreateInfo, pBuffer, pAllocation, pAllocationInfo);
        }

        pAllocationCreateInfo.flags(pAllocationCreateInfo.flags() | Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VmaAllocationInfo allocInfo = pAllocationInfo != null ? pAllocationInfo : VmaAllocationInfo.calloc(stack);
            int result = original.call(allocator, pBufferCreateInfo, pAllocationCreateInfo, pBuffer, pAllocation, allocInfo);
            if (result == VK10.VK_SUCCESS) {
                pending[0] = allocInfo.pMappedData();
                pending[1] = allocInfo.memoryType();
            }
            return result;
        }
    }

    @Inject(
            method = "<init>(Lcom/mojang/renderpearl/backend/vulkan/VulkanDevice;Ljava/util/function/Supplier;IJZ)V",
            at = @At("RETURN")
    )
    private void borealium$storePersistentMapping(
            VulkanDevice device,
            Supplier<String> label,
            int usage,
            long size,
            boolean forceHostVisible,
            CallbackInfo ci
    ) {
        long[] pending = BOREALIUM_PENDING_ALLOC.get();
        this.borealium$persistentMappedPtr = pending[0];
        this.borealium$memoryTypeIndex = (int) pending[1];
        pending[0] = 0L;
        pending[1] = -1L;
    }

    @Inject(
            method = "map(JJZZ)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice$MappedView;",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/system/MemoryStack;stackPush()Lorg/lwjgl/system/MemoryStack;"
            ),
            cancellable = true
    )
    private void borealium$mapPersistentFastPath(
            long offset,
            long length,
            boolean read,
            boolean write,
            CallbackInfoReturnable<GpuBufferSlice.MappedView> cir
    ) {
        long basePtr = this.borealium$persistentMappedPtr;
        if (basePtr == 0L || !UmaHardwareGate.isPhase2UmaActive()) {
            return;
        }
        // Vanilla validation and mappingRefCount++ have already executed before stackPush().
        VulkanGpuBuffer self = (VulkanGpuBuffer) (Object) this;
        GpuBufferSlice slice = self.slice(offset, length);
        java.nio.ByteBuffer view = MemoryUtil.memByteBuffer(basePtr + offset, (int) length);
        Runnable closeAction = new OneShotRunnable(this::borealium$releasePersistentMapRef);
        cir.setReturnValue(new GpuBufferSlice.MappedView(slice, view, closeAction));
    }

    @Unique
    private void borealium$releasePersistentMapRef() {
        this.mappingRefCount--;
    }

    @Inject(method = "destroy()V", at = @At("HEAD"))
    private void borealium$clearPersistentPtrOnDestroy(CallbackInfo ci) {
        this.borealium$persistentMappedPtr = 0L;
    }

    @Override
    public long borealium$persistentMappedPtr() {
        return this.borealium$persistentMappedPtr;
    }

    @Override
    public int borealium$memoryTypeIndex() {
        return this.borealium$memoryTypeIndex;
    }
}
