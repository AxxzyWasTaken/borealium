package org.aurora.borealium.mixin.cpuopt;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.caffeinemc.mods.sodium.client.model.color.ColorProvider;
import net.caffeinemc.mods.sodium.fabric.render.FabricColorProviders;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.world.level.material.FluidState;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.cpuopt.FluidTintAdapterCache;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Eliminates per-fluid-block {@code FabricFluidAdapter} allocations in Sodium's
 * {@code FabricColorProviders.adapt(BlockTintSource)} via a lock-free per-thread true-LRU cache
 * wrapping Sodium's own returned adapter (zero {@code CallbackInfoReturnable} allocation and
 * zero re-implementation of Sodium's adapter).
 */
@Mixin(value = FabricColorProviders.class, remap = false)
public abstract class FabricColorProvidersAllocCacheMixin {

    @WrapMethod(
            method = "adapt(Lnet/minecraft/client/color/block/BlockTintSource;)Lnet/caffeinemc/mods/sodium/client/model/color/ColorProvider;",
            require = 0
    )
    private static ColorProvider<FluidState> borealium$adaptCached(
            BlockTintSource tintSource,
            Operation<ColorProvider<FluidState>> original) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENABLED) == 0) {
            return original.call(tintSource);
        }
        ColorProvider<FluidState> cached = FluidTintAdapterCache.getIfPresent(tintSource);
        if (cached != null) {
            return cached;
        }
        return FluidTintAdapterCache.put(tintSource, original.call(tintSource));
    }
}
