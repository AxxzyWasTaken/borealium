package org.aurora.borealium.mixin.particles;

import com.mojang.renderpearl.api.commands.RenderPass;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.FeatureRenderer;
import net.minecraft.client.renderer.feature.QuadParticleFeatureRenderer;
import net.minecraft.client.renderer.oit.OitStage;
import org.aurora.borealium.particles.InstancedParticleRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * Integrates {@link InstancedParticleRenderer} into {@link QuadParticleFeatureRenderer}'s
 * prepare/execute/finish/close lifecycle while preserving vanilla fallback rendering and
 * Sodium's {@code executeGroup} uniform setup.
 */
@Mixin(QuadParticleFeatureRenderer.class)
public abstract class QuadParticleFeatureRendererInstancedMixin
        implements FeatureRenderer<QuadParticleFeatureRenderer.Submit> {
    @Unique
    private final InstancedParticleRenderer borealium$instancedRenderer = new InstancedParticleRenderer();

    @Override
    public void beginPrepare(FeatureFrameContext ctx) {
        this.borealium$instancedRenderer.beginPrepare();
    }

    @Inject(
            method = "prepareGroup(Lnet/minecraft/client/renderer/feature/FeatureFrameContext;Ljava/util/List;Z)V",
            at = @At("TAIL")
    )
    private void borealium$prepareInstancedGroup(
            FeatureFrameContext ctx,
            List<QuadParticleFeatureRenderer.Submit> submits,
            boolean strictlyOrdered,
            CallbackInfo ci
    ) {
        this.borealium$instancedRenderer.prepareGroup(ctx, submits);
    }

    @Inject(
            method = "executeGroup(Lnet/minecraft/client/renderer/feature/FeatureFrameContext;Lnet/minecraft/client/renderer/oit/OitStage;Lcom/mojang/renderpearl/api/commands/RenderPass;ILjava/util/List;Z)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/feature/QuadParticleFeatureRenderer;drawLayers(Lnet/minecraft/client/renderer/StagedVertexBuffer;Lnet/minecraft/client/renderer/feature/QuadParticleFeatureRenderer$PreparedGroup;Lcom/mojang/renderpearl/api/commands/RenderPass;Lnet/minecraft/client/renderer/oit/OitStage;)V",
                    shift = At.Shift.AFTER
            )
    )
    private void borealium$executeInstancedGroup(
            FeatureFrameContext ctx,
            OitStage oitStage,
            RenderPass renderPass,
            int groupIndex,
            List<QuadParticleFeatureRenderer.Submit> submits,
            boolean strictlyOrdered,
            CallbackInfo ci
    ) {
        this.borealium$instancedRenderer.executeGroup(oitStage, renderPass, groupIndex);
    }

    @Inject(
            method = "finishExecute(Lnet/minecraft/client/renderer/feature/FeatureFrameContext;)V",
            at = @At("TAIL")
    )
    private void borealium$finishExecuteInstanced(FeatureFrameContext ctx, CallbackInfo ci) {
        this.borealium$instancedRenderer.finishExecute();
    }

    @Override
    public void close() {
        this.borealium$instancedRenderer.close();
    }
}
