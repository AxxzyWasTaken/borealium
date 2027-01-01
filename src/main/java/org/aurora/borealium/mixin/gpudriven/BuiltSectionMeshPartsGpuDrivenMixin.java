package org.aurora.borealium.mixin.gpudriven;

import net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionMeshParts;
import org.aurora.borealium.gpudriven.MeshBoundsAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Carries verified shared non-translucent union tight local AABB bounds directly on Sodium's
 * {@link BuiltSectionMeshParts} from worker-thread mesh optimization to render-thread upload,
 * preventing concurrent-remesh AABB races and SOLID/CUTOUT two-phase split order reversals.
 */
@Mixin(value = BuiltSectionMeshParts.class, remap = false)
public abstract class BuiltSectionMeshPartsGpuDrivenMixin implements MeshBoundsAccess {
    @Unique
    private boolean gpudriven$hasBounds;

    @Unique
    private float gpudriven$minX;

    @Unique
    private float gpudriven$minY;

    @Unique
    private float gpudriven$minZ;

    @Unique
    private float gpudriven$maxX;

    @Unique
    private float gpudriven$maxY;

    @Unique
    private float gpudriven$maxZ;

    @Override
    public boolean gpudriven$hasBounds() {
        return this.gpudriven$hasBounds;
    }

    @Override
    public float gpudriven$minX() {
        return this.gpudriven$minX;
    }

    @Override
    public float gpudriven$minY() {
        return this.gpudriven$minY;
    }

    @Override
    public float gpudriven$minZ() {
        return this.gpudriven$minZ;
    }

    @Override
    public float gpudriven$maxX() {
        return this.gpudriven$maxX;
    }

    @Override
    public float gpudriven$maxY() {
        return this.gpudriven$maxY;
    }

    @Override
    public float gpudriven$maxZ() {
        return this.gpudriven$maxZ;
    }

    @Override
    public void gpudriven$setBounds(
            float minX,
            float minY,
            float minZ,
            float maxX,
            float maxY,
            float maxZ
    ) {
        this.gpudriven$minX = minX;
        this.gpudriven$minY = minY;
        this.gpudriven$minZ = minZ;
        this.gpudriven$maxX = maxX;
        this.gpudriven$maxY = maxY;
        this.gpudriven$maxZ = maxZ;
        this.gpudriven$hasBounds = true;
    }
}
