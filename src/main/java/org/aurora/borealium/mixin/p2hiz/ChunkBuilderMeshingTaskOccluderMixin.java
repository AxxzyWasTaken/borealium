package org.aurora.borealium.mixin.p2hiz;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.tasks.ChunkBuilderMeshingTask;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.tasks.ChunkBuilderTask;
import net.caffeinemc.mods.sodium.client.render.chunk.occlusion.DirectionalVisGraph;
import net.caffeinemc.mods.sodium.client.util.collections.BitArray;
import net.minecraft.client.renderer.chunk.VisibilitySet;
import org.aurora.borealium.hiz2.SectionOccluderRegistry;
import org.aurora.borealium.hiz2.SoftwareHiZController;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Hooks Sodium's {@link ChunkBuilderMeshingTask} on background meshing workers immediately before
 * {@link DirectionalVisGraph#resolve()}, extracting up to 3 conservative inscribed solid boxes
 * directly from Sodium's already-warm {@code BlockState.isSolidRender()} 512-byte bitmask.
 */
@Mixin(value = ChunkBuilderMeshingTask.class, remap = false)
public abstract class ChunkBuilderMeshingTaskOccluderMixin {

    @WrapOperation(
            method = "execute(Lnet/caffeinemc/mods/sodium/client/render/chunk/compile/ChunkBuildContext;Lnet/caffeinemc/mods/sodium/client/util/task/CancellationToken;)Lnet/caffeinemc/mods/sodium/client/render/chunk/compile/ChunkBuildOutput;",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/occlusion/DirectionalVisGraph;resolve()[Lnet/minecraft/client/renderer/chunk/VisibilitySet;"
            ),
            require = 0
    )
    private VisibilitySet[] borealium$extractInscribedOccluders(
            DirectionalVisGraph visGraph,
            Operation<VisibilitySet[]> original
    ) {
        if (SoftwareHiZController.isEnabled()) {
            RenderSection section = ((ChunkBuilderTask<?>) (Object) this).getRenderSection();
            if (section != null && visGraph instanceof DirectionalVisGraphAccessor visAcc) {
                int filled = visAcc.borealium$getFilled();
                BitArray blocks = visAcc.borealium$getBlocks();
                if (blocks instanceof BitArrayAccessor bitAcc) {
                    SectionOccluderRegistry.INSTANCE.extractAndPut(
                            section.getChunkX(),
                            section.getChunkY(),
                            section.getChunkZ(),
                            bitAcc.borealium$getWords(),
                            filled);
                }
            }
        }
        return original.call(visGraph);
    }
}
