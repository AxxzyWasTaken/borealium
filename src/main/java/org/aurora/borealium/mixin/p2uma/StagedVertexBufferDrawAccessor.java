package org.aurora.borealium.mixin.p2uma;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.VertexSorting;
import com.mojang.renderpearl.api.pipeline.IndexType;
import net.minecraft.client.renderer.StagedVertexBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.List;

@Mixin(StagedVertexBuffer.Draw.class)
public interface StagedVertexBufferDrawAccessor {
    @Accessor("vertexOffset")
    int borealium$vertexOffset();

    @Accessor("indexOffset")
    int borealium$indexOffset();

    @Accessor("quadSorting")
    VertexSorting borealium$quadSorting();

    @Accessor("vertexBufferSlices")
    List<ByteBufferBuilder.Result> borealium$vertexBufferSlices();

    @Invoker("isEmpty")
    boolean borealium$isEmpty();

    @Invoker("indexType")
    IndexType borealium$indexType();

    @Invoker("freeVertexData")
    void borealium$freeVertexData();
}
