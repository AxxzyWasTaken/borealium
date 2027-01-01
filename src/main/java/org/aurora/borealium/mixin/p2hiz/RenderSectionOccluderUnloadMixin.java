package org.aurora.borealium.mixin.p2hiz;

import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import org.aurora.borealium.hiz2.SectionOccluderRegistry;
import org.aurora.borealium.hiz2.SoftwareHiZController;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Removes unloaded chunk sections from {@link SectionOccluderRegistry} when Sodium disposes
 * a {@link RenderSection}, preventing stale occluder boxes and keeping the rebuild generation
 * counter accurate for static-camera reuse.
 */
@Mixin(value = RenderSection.class, remap = false)
public abstract class RenderSectionOccluderUnloadMixin {
    @Shadow
    public abstract int getChunkX();

    @Shadow
    public abstract int getChunkY();

    @Shadow
    public abstract int getChunkZ();

    @Inject(method = "delete", at = @At("HEAD"), require = 0)
    private void borealium$onSectionDeleteRemoveOccluders(CallbackInfo ci) {
        if (!SoftwareHiZController.isEnabled()) {
            return;
        }
        SectionOccluderRegistry.INSTANCE.remove(this.getChunkX(), this.getChunkY(), this.getChunkZ());
    }
}
