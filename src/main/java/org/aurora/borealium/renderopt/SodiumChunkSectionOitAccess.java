package org.aurora.borealium.renderopt;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import net.minecraft.client.renderer.oit.OitStage;

/**
 * Duck interface on Sodium's {@code SodiumChunkSection} exposing:
 * <ul>
 *   <li>Whether translucent chunk batches exist for this frame (for Win #1A empty-pass elision).</li>
 *   <li>Direct draw of translucent OIT terrain into an already-open {@link RenderPass}
 *       (for Win #1B merged Terrain + Features OIT RenderPass).</li>
 * </ul>
 */
public interface SodiumChunkSectionOitAccess {
    boolean renderopt$hasTranslucentTerrain();

    void renderopt$drawTranslucentOitIntoPass(
            RenderPass renderPass,
            GpuSampler chunkLayerSampler,
            OitStage stage);
}
