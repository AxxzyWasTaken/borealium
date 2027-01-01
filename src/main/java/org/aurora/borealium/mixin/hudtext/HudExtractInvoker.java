package org.aurora.borealium.mixin.hudtext;

import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.Hud;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Invoker exposing {@code Hud.extractCameraOverlays} and {@code Hud.extractCrosshair} so
 * cache-hit HUD frames still render live scene-dependent blends ({@code CROSSHAIR} {@code INVERT},
 * {@code VIGNETTE}, {@code NAUSEA}, spyglass, attack indicator) every frame at full FPS.
 */
@Mixin(value = Hud.class, remap = false)
public interface HudExtractInvoker {
    @Invoker("extractCameraOverlays")
    void borealium$extractCameraOverlays(GuiGraphicsExtractor extractor, DeltaTracker deltaTracker);

    @Invoker("extractCrosshair")
    void borealium$extractCrosshair(GuiGraphicsExtractor extractor, DeltaTracker deltaTracker);
}
