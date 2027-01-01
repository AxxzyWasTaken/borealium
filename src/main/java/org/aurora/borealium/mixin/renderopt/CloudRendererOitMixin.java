package org.aurora.borealium.mixin.renderopt;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.minecraft.client.renderer.CloudRenderer;
import org.aurora.borealium.renderopt.CloudRendererOitAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Win #1 query and direct-draw mixin on {@link CloudRenderer} exposing whether prepared cloud
 * geometry has any quads to draw ({@code texture != null && quadCount > 0}) and delegating
 * pipeline draws to vanilla {@code CloudRenderer.render(RenderPass, RenderPipeline)}.
 */
@Mixin(value = CloudRenderer.class, remap = false)
public abstract class CloudRendererOitMixin implements CloudRendererOitAccess {

    @Shadow
    private CloudRenderer.TextureData texture;

    @Shadow
    private int quadCount;

    @Shadow
    private void render(RenderPass pass, RenderPipeline pipeline) {
        throw new AssertionError();
    }

    @Override
    public boolean renderopt$hasRenderableClouds() {
        return this.texture != null && this.quadCount > 0;
    }

    @Override
    public void renderopt$drawWithPipeline(RenderPass pass, RenderPipeline pipeline) {
        this.render(pass, pipeline);
    }
}
