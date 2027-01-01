package org.aurora.borealium.mixin.p2itemframe;

import net.minecraft.client.renderer.block.BlockModelResolver;
import net.minecraft.client.resources.model.ModelManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Accessor exposing {@link BlockModelResolver}'s {@link ModelManager} reference so
 * {@code ItemFrameModelCache} can detect resource-pack model reloads by {@code BlockModelSet}
 * object identity in O(1).
 */
@Mixin(BlockModelResolver.class)
public interface BlockModelResolverAccessor {
    @Accessor("modelManager")
    ModelManager borealium$getModelManager();
}
