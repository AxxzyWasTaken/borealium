package org.aurora.borealium.mixin.p2vk;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.backend.vulkan.VulkanQueue;
import org.aurora.borealium.vk2.VulkanQueueSync;
import org.lwjgl.vulkan.VkQueue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.concurrent.locks.ReentrantLock;

/**
 * Enforces Vulkan host external synchronization on {@code VulkanQueue.waitIdle()} whenever an
 * {@code AsyncPresentQueue} shares the same {@code VkQueue} handle.
 *
 * <p>Always drains pending async presents BEFORE acquiring the per-queue lock unconditionally so
 * there is zero check-then-act race and zero lock-order deadlock against {@code waitIdle()}.</p>
 */
@Mixin(value = VulkanQueue.class, remap = false)
public abstract class VulkanQueueVk2Mixin {

    @WrapOperation(
            method = "waitIdle",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK12;vkQueueWaitIdle(Lorg/lwjgl/vulkan/VkQueue;)I"
            ),
            require = 1
    )
    private int borealium$synchronizeQueueWaitIdle(VkQueue queue, Operation<Integer> original) {
        if (queue == null || !VulkanQueueSync.requiresQueueExternalSync()) {
            return original.call(queue);
        }
        long handle = queue.address();
        VulkanQueueSync.drainPendingPresents(handle);
        ReentrantLock lock = VulkanQueueSync.lockForQueue(handle);
        lock.lock();
        try {
            return original.call(queue);
        } finally {
            lock.unlock();
        }
    }
}
