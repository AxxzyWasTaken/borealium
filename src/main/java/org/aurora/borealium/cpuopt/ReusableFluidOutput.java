package org.aurora.borealium.cpuopt;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.buffers.ChunkModelBuilder;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.material.DefaultMaterials;
import net.caffeinemc.mods.sodium.client.render.chunk.translucent_sorting.TranslucentGeometryCollector;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;

/**
 * Reusable per-worker {@link FluidRenderer.Output} implementation avoiding per-fluid-block
 * capturing lambda allocations in Sodium's {@code FluidRendererImpl.render(...)}.
 *
 * <p>Owned 1:1 by each chunk-meshing worker's {@code FluidRendererImpl} instance (strictly
 * single-threaded per worker). Supports save/restore for hypothetical re-entrant custom fluid
 * handlers and always clears references on unwind so chunk builders are never retained.</p>
 */
public final class ReusableFluidOutput implements FluidRenderer.Output {
    private ChunkModelBuilder meshBuilder;
    private TranslucentGeometryCollector collector;

    public void setUp(ChunkModelBuilder meshBuilder, TranslucentGeometryCollector collector) {
        this.meshBuilder = meshBuilder;
        this.collector = collector;
    }

    public void restore(ChunkModelBuilder prevBuilder, TranslucentGeometryCollector prevCollector) {
        this.meshBuilder = prevBuilder;
        this.collector = prevCollector;
    }

    public void clear() {
        this.meshBuilder = null;
        this.collector = null;
    }

    public ChunkModelBuilder currentMeshBuilder() {
        return this.meshBuilder;
    }

    public TranslucentGeometryCollector currentCollector() {
        return this.collector;
    }

    @Override
    public VertexConsumer getBuilder(ChunkSectionLayer layer) {
        ChunkModelBuilder builder = this.meshBuilder;
        if (builder == null) {
            throw new IllegalStateException("ReusableFluidOutput accessed outside active FluidRendererImpl.render");
        }
        return builder.asFallbackVertexConsumer(DefaultMaterials.forChunkLayer(layer), this.collector);
    }
}
