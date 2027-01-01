package org.aurora.borealium.mixin.renderopt;

import net.caffeinemc.mods.sodium.client.gpu.device.batch.VKMultiDrawBatch;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@code VKMultiDrawBatch.pCommands} so Target #4 can pass per-region
 * {@code firstInstance} directly to {@code RenderPass.multiDrawIndexed} with zero reflection.
 */
@Mixin(value = VKMultiDrawBatch.class, remap = false)
public interface VKMultiDrawBatchAccessor {
    @Accessor("pCommands")
    long renderopt$getCommandsPtr();
}
