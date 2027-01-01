package org.aurora.borealium.vk2;

/**
 * Duck-interface implemented by {@code FrontendRenderPass} and {@code VulkanRenderPass} to emit
 * CPU-resident Sodium terrain draw batches directly as native {@code vkCmdDrawIndexed} calls
 * without touching {@code vkCmdDrawIndexedIndirect}.
 */
public interface DirectTerrainRenderPassAccess {
    /**
     * Emits {@code drawCount} indexed draws from a contiguous off-heap array of 20-byte
     * {@code VkDrawIndexedIndirectCommand} structs
     * ({@code indexCount, instanceCount, firstIndex, vertexOffset, firstInstance}).
     *
     * @return {@code true} if the draws were handled (including empty/suppressed passes), or
     *         {@code false} if the caller should fall back to Sodium's standard draw path.
     */
    boolean vk2$drawIndexedBatchFromIndirect(long pCommandsAddr, int drawCount);

    /**
     * Emits {@code drawCount} indexed draws from a contiguous off-heap array of 12-byte
     * {@code VkMultiDrawIndexedInfoEXT} structs
     * ({@code firstIndex, indexCount, vertexOffset}) with {@code instanceCount = 1} and
     * {@code firstInstance = 0}.
     *
     * @return {@code true} if the draws were handled (including empty/suppressed passes), or
     *         {@code false} if the caller should fall back to Sodium's standard draw path.
     */
    boolean vk2$drawIndexedBatchFromMultiDraw(long pCommandsAddr, int drawCount);
}
