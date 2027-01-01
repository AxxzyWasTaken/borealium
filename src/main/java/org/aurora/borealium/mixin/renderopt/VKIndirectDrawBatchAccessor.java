package org.aurora.borealium.mixin.renderopt;

import net.caffeinemc.mods.sodium.client.gpu.device.batch.VKIndirectDrawBatch;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@code VKIndirectDrawBatch.offset} so Target #4 can patch {@code firstInstance}
 * directly inside {@code VKIndirectContext.mappedView} with zero reflection.
 */
@Mixin(value = VKIndirectDrawBatch.class, remap = false)
public interface VKIndirectDrawBatchAccessor {
    @Accessor("offset")
    long renderopt$getIndirectOffset();

    @Accessor("pCommands")
    long renderopt$getCommandsPtr();
}
