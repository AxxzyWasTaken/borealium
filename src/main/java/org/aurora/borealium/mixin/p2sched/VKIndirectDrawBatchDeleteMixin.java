package org.aurora.borealium.mixin.p2sched;

import com.mojang.renderpearl.api.commands.RenderPass;
import net.caffeinemc.mods.sodium.client.gpu.device.batch.MultiDrawBatch;
import net.caffeinemc.mods.sodium.client.gpu.device.batch.VKIndirectDrawBatch;
import net.caffeinemc.mods.sodium.client.gpu.device.context.DrawContext;
import org.aurora.borealium.vk2.DirectTerrainDraws;
import org.aurora.borealium.vk2.DirectTerrainRenderPassAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Clears {@link MultiDrawBatch} state ({@code size = 0; isFilled = false; maxElementCount = 0})
 * at the head of {@link VKIndirectDrawBatch#delete()} before {@code pCommands} is freed so no
 * deleted batch can ever appear filled to cached draw-preparation paths, and routes
 * {@link VKIndirectDrawBatch#draw(DrawContext)} through native direct indexed draws when
 * {@link DirectTerrainDraws#isActive()} is enabled.
 */
@Mixin(value = VKIndirectDrawBatch.class, remap = false)
public abstract class VKIndirectDrawBatchDeleteMixin extends MultiDrawBatch {
    @Shadow
    @Final
    private long pCommands;

    @Inject(method = "draw", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$drawDirectIndexedBatch(DrawContext ctx, CallbackInfo ci) {
        if (!DirectTerrainDraws.isActive() || ctx == null) {
            return;
        }
        int count = this.size;
        if (count <= 0 || this.pCommands == 0L) {
            ci.cancel();
            return;
        }
        RenderPass pass = ctx.getPass();
        if (pass instanceof DirectTerrainRenderPassAccess directPass
                && directPass.vk2$drawIndexedBatchFromIndirect(this.pCommands, count)) {
            ci.cancel();
        }
    }

    @Inject(method = "delete", at = @At("HEAD"), require = 0)
    private void borealium$clearOnDelete(CallbackInfo ci) {
        this.clear();
    }
}
