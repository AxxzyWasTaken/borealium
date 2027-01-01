package org.aurora.borealium.mixin.p2itemframe;

import it.unimi.dsi.fastutil.ints.IntList;
import net.minecraft.client.renderer.block.BlockModelRenderState;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.special.SpecialModelRenderer;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

/**
 * Read-only accessor exposing resolved fields of {@link BlockModelRenderState} so
 * {@code ItemFrameModelCache} can snapshot the 4 static item-frame block models once per resource
 * reload and submit them without per-frame {@code ObjectArrayList} copying.
 */
@Mixin(BlockModelRenderState.class)
public interface BlockModelRenderStateAccessor {
    @Accessor("modelParts")
    List<BlockStateModelPart> borealium$getModelParts();

    @Accessor("transformation")
    Matrix4fc borealium$getTransformation();

    @Accessor("specialRenderer")
    SpecialModelRenderer<?> borealium$getSpecialRenderer();

    @Accessor("tintLayers")
    IntList borealium$getTintLayers();
}
