package org.aurora.borealium.mixin.cpuopt;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.debug.DebugScreenEntries;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.debug.ChunkCullingDebugRenderer;
import net.minecraft.client.renderer.debug.DebugRenderer;
import org.aurora.borealium.api.BorealiumServices;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * Eliminates per-frame {@code createDebugValueAccess()}, {@code ArrayList$Itr} allocation, and
 * repeated {@code DebugScreenEntryList} map probes in {@link DebugRenderer#emitGizmos} when no
 * debug renderers are active (vanilla unconditionally registers {@link ChunkCullingDebugRenderer}
 * even when both {@code CHUNK_SECTION_PATHS} and {@code CHUNK_SECTION_VISIBILITY} are off).
 *
 * <p>Preserves captured-frustum rendering ({@code mainCamera().getCapturedFrustum() != null})
 * and automatically re-evaluates whenever {@code debugEntries.getCurrentlyEnabledVersion()}
 * advances or {@code renderers} changes. Automatically stands down in {@code BorealiumMixinPlugin}
 * when {@code badoptimizations} or {@code blindspot} is installed.</p>
 */
@Mixin(DebugRenderer.class)
public abstract class DebugRendererFastPathMixin {

    @Shadow
    @Final
    private List<DebugRenderer.SimpleDebugRenderer> renderers;

    @Shadow
    private long lastDebugEntriesVersion;

    @Unique
    private boolean borealium$fastEmpty;

    @Unique
    private int borealium$cachedRendererCount = -1;

    @Inject(method = "refreshRendererList()V", at = @At("TAIL"), require = 0)
    private void borealium$updateFastEmptyFlag(CallbackInfo ci) {
        int size = this.renderers.size();
        this.borealium$cachedRendererCount = size;
        if (size == 0) {
            this.borealium$fastEmpty = true;
            return;
        }
        if (size == 1 && this.renderers.get(0) instanceof ChunkCullingDebugRenderer) {
            Minecraft mc = Minecraft.getInstance();
            this.borealium$fastEmpty = mc != null
                    && mc.debugEntries != null
                    && !mc.debugEntries.isCurrentlyEnabled(DebugScreenEntries.CHUNK_SECTION_PATHS)
                    && !mc.debugEntries.isCurrentlyEnabled(DebugScreenEntries.CHUNK_SECTION_VISIBILITY);
            return;
        }
        this.borealium$fastEmpty = false;
    }

    @Inject(
            method = "emitGizmos(Lnet/minecraft/client/renderer/culling/Frustum;DDDF)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void borealium$skipEmptyDebugGizmos(
            Frustum frustum,
            double camX,
            double camY,
            double camZ,
            float partialTick,
            CallbackInfo ci) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENABLED) == 0) {
            return;
        }
        if (!this.borealium$fastEmpty) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.debugEntries == null) {
            return;
        }
        if (mc.debugEntries.getCurrentlyEnabledVersion() != this.lastDebugEntriesVersion) {
            return;
        }
        int size = this.renderers.size();
        if (size != this.borealium$cachedRendererCount) {
            return;
        }
        if (size == 1) {
            if (!(this.renderers.get(0) instanceof ChunkCullingDebugRenderer)) {
                return;
            }
            // ChunkCullingDebugRenderer also renders the captured debug frustum independently
            // of CHUNK_SECTION_PATHS and CHUNK_SECTION_VISIBILITY.
            if (mc.gameRenderer == null
                    || mc.gameRenderer.mainCamera() == null
                    || mc.gameRenderer.mainCamera().getCapturedFrustum() != null) {
                return;
            }
        }
        ci.cancel();
    }
}
