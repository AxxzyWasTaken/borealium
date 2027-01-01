package org.aurora.borealium.mixin.renderopt;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.util.SodiumChunkSection;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.client.renderer.oit.OitStage;
import org.aurora.borealium.renderopt.ChunkRendererDrawQuery;
import org.aurora.borealium.renderopt.SodiumChunkSectionOitAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.lang.reflect.Field;

/**
 * Win #1 access mixin on Sodium's {@link SodiumChunkSection}:
 * <ul>
 *   <li>{@link #renderopt$hasTranslucentTerrain()}: queries {@link ChunkRendererDrawQuery} on
 *       Sodium's active {@code DefaultChunkRenderer} to determine in O(1) whether translucent
 *       chunk batches exist this frame.</li>
 *   <li>{@link #renderopt$drawTranslucentOitIntoPass}: dispatches translucent OIT terrain directly
 *       into an already-open {@link RenderPass} so Win #1B can merge Terrain + Features into a
 *       single RenderPass per OIT stage.</li>
 * </ul>
 */
@Mixin(value = SodiumChunkSection.class, remap = false)
public abstract class SodiumChunkSectionOitMixin implements SodiumChunkSectionOitAccess {

    private static volatile Field renderopt$rsmField;
    private static volatile boolean renderopt$rsmFieldLookedUp;

    @Shadow
    @Final
    private SodiumWorldRenderer renderer;

    @Shadow
    @Final
    private ChunkRenderMatrices matrices;

    @Shadow
    @Final
    private double x;

    @Shadow
    @Final
    private double y;

    @Shadow
    @Final
    private double z;

    @Override
    public boolean renderopt$hasTranslucentTerrain() {
        SodiumWorldRenderer swr = this.renderer;
        if (swr == null) {
            return false;
        }
        try {
            Field f = getRenderSectionManagerField();
            if (f == null) {
                return true;
            }
            Object mgrObj = f.get(swr);
            if (!(mgrObj instanceof RenderSectionManager mgr)) {
                return true;
            }
            ChunkRenderer chunkRenderer = mgr.getChunkRenderer();
            if (chunkRenderer instanceof ChunkRendererDrawQuery query) {
                return query.renderopt$shouldDrawTranslucent();
            }
        } catch (Throwable ignored) {
            // Conservative fallback: assume translucent terrain exists.
        }
        return true;
    }

    @Override
    public void renderopt$drawTranslucentOitIntoPass(
            RenderPass renderPass,
            GpuSampler chunkLayerSampler,
            OitStage stage) {
        this.renderer.drawChunkLayer(
                renderPass,
                ChunkSectionLayerGroup.TRANSLUCENT,
                this.matrices,
                this.x,
                this.y,
                this.z,
                chunkLayerSampler,
                stage);
    }

    private static Field getRenderSectionManagerField() {
        if (!renderopt$rsmFieldLookedUp) {
            try {
                Field f = SodiumWorldRenderer.class.getDeclaredField("renderSectionManager");
                f.setAccessible(true);
                renderopt$rsmField = f;
            } catch (Throwable ignored) {
                renderopt$rsmField = null;
            }
            renderopt$rsmFieldLookedUp = true;
        }
        return renderopt$rsmField;
    }
}
