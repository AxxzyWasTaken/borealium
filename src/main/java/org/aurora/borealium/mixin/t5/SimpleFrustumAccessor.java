package org.aurora.borealium.mixin.t5;

import net.caffeinemc.mods.sodium.client.render.viewport.frustum.SimpleFrustum;
import org.joml.FrustumIntersection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = SimpleFrustum.class, remap = false)
public interface SimpleFrustumAccessor {
    @Accessor("frustum")
    FrustumIntersection borealium$getFrustumIntersection();
}
