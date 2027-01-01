package org.aurora.borealium.mixin.p2vk;

import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import org.aurora.borealium.vk2.VulkanSubmissionFrontAccess;
import org.aurora.borealium.vk2.VulkanSubmissionFrontHelper;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Adds stage-0 command-buffer prepending on {@code VulkanQueue$Submission} so lazily allocated
 * transient staging command buffers ({@link VulkanTransientMemoryVk2Mixin}) execute ahead of any
 * draw command buffers already recorded in the current submission, even while a render pass is
 * active. Separate from {@link VulkanQueueSubmissionVk2Mixin} so it composes cleanly alongside
 * Polydium's preserved {@code PresentThread} in Mode 2.
 */
@Mixin(targets = "com.mojang.renderpearl.backend.vulkan.VulkanQueue$Submission", remap = false)
public abstract class VulkanSubmissionFrontVk2Mixin implements VulkanSubmissionFrontAccess {
    @Shadow
    private boolean closed;

    @Shadow
    @Final
    private ReferenceArrayList<?> stages;

    @Shadow
    public abstract void executeCommands(VkCommandBuffer commandBuffer);

    @Override
    public boolean vk2$executeFirst(VkCommandBuffer cb) {
        if (this.closed || cb == null) {
            return false;
        }
        if (this.stages == null) {
            return false;
        }
        if (this.stages.isEmpty()) {
            this.executeCommands(cb);
            return true;
        }
        return VulkanSubmissionFrontHelper.prependToStages(this.stages, cb);
    }
}
