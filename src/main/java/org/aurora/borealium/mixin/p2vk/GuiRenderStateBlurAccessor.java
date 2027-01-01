package org.aurora.borealium.mixin.p2vk;

import net.minecraft.client.renderer.state.gui.GuiRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** {@code Integer.MAX_VALUE} unless this frame's GUI blurs (and therefore samples) the main target. */
@Mixin(value = GuiRenderState.class, remap = false)
public interface GuiRenderStateBlurAccessor {
    @Accessor("firstStratumAfterBlur")
    int borealium$firstStratumAfterBlur();
}
