package org.aurora.borealium.mixin.renderopt;

import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import net.caffeinemc.mods.sodium.client.render.chunk.DeferMode;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.async.CullTask;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.executor.ChunkBuilder;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.DeferredTaskList;
import net.caffeinemc.mods.sodium.client.render.chunk.translucent_sorting.trigger.CameraMovement;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import org.aurora.borealium.renderopt.CameraTransformCache;
import org.aurora.borealium.renderopt.OitTranslucentSortBypass;
import org.aurora.borealium.sched2.SectionBuildIdleProbe;
import org.joml.Vector3dc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.EnumMap;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * Wins #4 &amp; #3 mixin on Sodium's {@link RenderSectionManager}:
 * <ul>
 *   <li><b>Win #4:</b> Reuses immutable {@link CameraTransform} in
 *       {@code prepareChunkRendering()} via {@link CameraTransformCache}.</li>
 *   <li><b>Win #3:</b> Short-circuits {@code processGFNIMovement()} and {@code scheduleSort()}
 *       when MC 26.3 Wavelet OIT is active (and Iris is not overriding transparency), recording
 *       the movement origin so GFNI can cleanly catch up if OIT is later toggled off.</li>
 * </ul>
 */
@Mixin(value = RenderSectionManager.class, remap = false)
public abstract class RenderSectionManagerOptMixin implements SectionBuildIdleProbe {

    @Shadow
    @Final
    private ChunkBuilder builder;

    @Shadow
    @Final
    private ConcurrentLinkedDeque<?> buildResults;

    @Shadow
    private DeferredTaskList taskLists;

    @Shadow
    @Final
    private EnumMap<DeferMode, ReferenceLinkedOpenHashSet<RenderSection>> importantTasks;

    @Shadow
    private int frame;

    @Shadow
    private boolean needsGraphUpdate;

    @Shadow
    private boolean needsRenderListUpdate;

    @Shadow
    private CullTask pendingTask;

    @Override
    public boolean borealium$isMeshRebuildIdle() {
        if (this.frame <= 0
                || this.needsGraphUpdate
                || this.needsRenderListUpdate
                || this.pendingTask != null) {
            return false;
        }
        if (this.taskLists != null && !this.taskLists.isEmpty()) {
            return false;
        }
        if (this.importantTasks != null) {
            for (ReferenceLinkedOpenHashSet<RenderSection> set : this.importantTasks.values()) {
                if (set != null && !set.isEmpty()) {
                    return false;
                }
            }
        }
        if (this.builder != null
                && (!this.builder.isBuildQueueEmpty() || this.builder.getBusyThreadCount() > 0)) {
            return false;
        }
        return this.buildResults == null || this.buildResults.isEmpty();
    }

    @Redirect(
            method = "prepareChunkRendering",
            at = @At(
                    value = "NEW",
                    target = "(DDD)Lnet/caffeinemc/mods/sodium/client/render/viewport/CameraTransform;"),
            require = 0)
    private CameraTransform renderopt$reuseCameraTransformInPrepare(double x, double y, double z) {
        return CameraTransformCache.getOrCreate(x, y, z);
    }

    @Inject(method = "processGFNIMovement", at = @At("HEAD"), cancellable = true, require = 0)
    private void renderopt$skipGfniWhenOitActive(CameraMovement movement, CallbackInfo ci) {
        OitTranslucentSortBypass bypass = OitTranslucentSortBypass.getInstance();
        if (OitTranslucentSortBypass.shouldSuppressTranslucentSorting()) {
            if (movement != null) {
                bypass.recordSuppressedMovementStart(movement.start());
            }
            ci.cancel();
            return;
        }
        if (movement != null) {
            Vector3dc end = movement.end();
            if (end != null) {
                bypass.recordActiveSortPosition(end.x(), end.y(), end.z());
            }
        }
    }

    @Inject(method = "scheduleSort", at = @At("HEAD"), cancellable = true, require = 0)
    private void renderopt$skipScheduleSortWhenOitActive(
            long sectionPos,
            boolean isDirectTrigger,
            CallbackInfo ci) {
        if (OitTranslucentSortBypass.shouldSuppressTranslucentSorting()) {
            ci.cancel();
        }
    }
}
