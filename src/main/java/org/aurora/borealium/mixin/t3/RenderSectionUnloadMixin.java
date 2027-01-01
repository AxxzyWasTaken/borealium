package org.aurora.borealium.mixin.t3;

import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.minecraft.core.SectionPos;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.mesh.SectionBoundsRegistry;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Evicts tight AABB entries from {@link SectionBoundsRegistry#INSTANCE} when Sodium disposes a section.
 */
@Mixin(value = RenderSection.class, remap = false)
public abstract class RenderSectionUnloadMixin {

    @Shadow
    public abstract int getChunkX();

    @Shadow
    public abstract int getChunkY();

    @Shadow
    public abstract int getChunkZ();

    @Inject(method = "delete()V", at = @At("HEAD"))
    private void borealium$evictSectionBounds(CallbackInfo ci) {
        if ((BorealiumServices.featureBits
                & (BorealiumServices.BIT_NEON_QUAD_OPT | BorealiumServices.BIT_TIGHT_AABB_CULL)) == 0) {
            return;
        }
        SectionBoundsRegistry.INSTANCE.remove(
                SectionPos.asLong(this.getChunkX(), this.getChunkY(), this.getChunkZ())
        );
    }
}
