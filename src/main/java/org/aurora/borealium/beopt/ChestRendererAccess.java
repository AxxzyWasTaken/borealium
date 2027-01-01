package org.aurora.borealium.beopt;

/**
 * Accessor interface implemented on {@link net.minecraft.client.renderer.blockentity.ChestRenderer}
 * to read its {@code xmasTextures} flag without reflection.
 */
public interface ChestRendererAccess {
    boolean borealium$isXmasTextures();
}
