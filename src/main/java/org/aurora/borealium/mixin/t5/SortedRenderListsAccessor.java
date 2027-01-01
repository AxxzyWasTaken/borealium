package org.aurora.borealium.mixin.t5;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.SortedRenderLists;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = SortedRenderLists.class, remap = false)
public interface SortedRenderListsAccessor {
    @Accessor("lists")
    ObjectArrayList<ChunkRenderList> borealium$getLists();
}
