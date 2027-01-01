package org.aurora.borealium.mixin.t5;

import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = ChunkRenderList.class, remap = false)
public interface ChunkRenderListAccessor {
    @Accessor("sectionsWithGeometry")
    byte[] borealium$getSectionsWithGeometry();

    @Accessor("sectionsWithGeometryMap")
    long[] borealium$getSectionsWithGeometryMap();

    @Accessor("sectionsWithGeometryCount")
    int borealium$getSectionsWithGeometryCount();

    @Accessor("sectionsWithGeometryCount")
    void borealium$setSectionsWithGeometryCount(int count);

    @Accessor("prevSectionsWithGeometryCount")
    int borealium$getPrevSectionsWithGeometryCount();

    @Accessor("prevSectionsWithGeometryCount")
    void borealium$setPrevSectionsWithGeometryCount(int count);

    @Accessor("prevSectionsWithGeometryMap")
    long[] borealium$getPrevSectionsWithGeometryMap();
}
