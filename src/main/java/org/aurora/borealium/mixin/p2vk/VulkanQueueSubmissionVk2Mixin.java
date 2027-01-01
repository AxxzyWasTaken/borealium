package org.aurora.borealium.mixin.p2vk;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import org.aurora.borealium.vk2.VulkanQueueSync;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSubmitInfo;
import org.lwjgl.vulkan.VkSubmitInfo2;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.concurrent.locks.ReentrantLock;

/**
 * Enforces Vulkan host external synchronization on {@code VulkanQueue$Submission.close()} whenever
 * an {@code AsyncPresentQueue} has been registered on the same {@code VkQueue} handle.
 *
 * <p>Stands down completely under Polydium (via {@code BorealiumMixinPlugin}), where Polydium's
 * lock-free {@code PresentThread} owns submit+present handoff; in standalone single-threaded / FIFO
 * mode, {@link VulkanQueueSync#requiresQueueExternalSync()} stays {@code false} so zero
 * {@link ReentrantLock} acquisitions occur.</p>
 */
@Mixin(targets = "com.mojang.renderpearl.backend.vulkan.VulkanQueue$Submission", remap = false)
public abstract class VulkanQueueSubmissionVk2Mixin {

    @WrapOperation(
            method = "close",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/KHRSynchronization2;vkQueueSubmit2KHR(Lorg/lwjgl/vulkan/VkQueue;Lorg/lwjgl/vulkan/VkSubmitInfo2$Buffer;J)I"
            ),
            require = 1
    )
    private int borealium$syncQueueSubmit2Khr(
            VkQueue queue,
            VkSubmitInfo2.Buffer submits,
            long fence,
            Operation<Integer> original) {
        if (queue == null || !VulkanQueueSync.requiresQueueExternalSync()) {
            return original.call(queue, submits, fence);
        }
        ReentrantLock lock = VulkanQueueSync.lockForQueue(queue.address());
        lock.lock();
        try {
            return original.call(queue, submits, fence);
        } finally {
            lock.unlock();
        }
    }

    @WrapOperation(
            method = "close",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK13;vkQueueSubmit2(Lorg/lwjgl/vulkan/VkQueue;Lorg/lwjgl/vulkan/VkSubmitInfo2$Buffer;J)I"
            ),
            require = 0
    )
    private int borealium$syncQueueSubmit2Core(
            VkQueue queue,
            VkSubmitInfo2.Buffer submits,
            long fence,
            Operation<Integer> original) {
        if (queue == null || !VulkanQueueSync.requiresQueueExternalSync()) {
            return original.call(queue, submits, fence);
        }
        ReentrantLock lock = VulkanQueueSync.lockForQueue(queue.address());
        lock.lock();
        try {
            return original.call(queue, submits, fence);
        } finally {
            lock.unlock();
        }
    }

    @WrapOperation(
            method = "close",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK10;vkQueueSubmit(Lorg/lwjgl/vulkan/VkQueue;Lorg/lwjgl/vulkan/VkSubmitInfo$Buffer;J)I"
            ),
            require = 0
    )
    private int borealium$syncQueueSubmitLegacy(
            VkQueue queue,
            VkSubmitInfo.Buffer submits,
            long fence,
            Operation<Integer> original) {
        if (queue == null || !VulkanQueueSync.requiresQueueExternalSync()) {
            return original.call(queue, submits, fence);
        }
        ReentrantLock lock = VulkanQueueSync.lockForQueue(queue.address());
        lock.lock();
        try {
            return original.call(queue, submits, fence);
        } finally {
            lock.unlock();
        }
    }
}
