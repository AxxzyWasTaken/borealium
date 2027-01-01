package org.aurora.borealium.mixin.t2;

import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Map;

@Mixin(value = PipelineCache.class, remap = false)
public interface PipelineCacheAccessor {
    @Accessor("cache")
    Map<RenderPipeline, CompiledRenderPipeline> borealium$getCache();
}
