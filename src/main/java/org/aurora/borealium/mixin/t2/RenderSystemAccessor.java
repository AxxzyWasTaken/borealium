package org.aurora.borealium.mixin.t2;

import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.blaze3d.systems.RenderSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = RenderSystem.class, remap = false)
public interface RenderSystemAccessor {
    @Accessor("fallbackPipelineCache")
    static PipelineCache borealium$getFallbackPipelineCache() {
        throw new AssertionError();
    }

    @Accessor("currentPipelineCache")
    static PipelineCache borealium$getCurrentPipelineCache() {
        throw new AssertionError();
    }
}
