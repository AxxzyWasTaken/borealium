package org.aurora.borealium.mixin.p2sched;

import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import net.caffeinemc.mods.sodium.client.render.chunk.DeferMode;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.UniformBufferManager;
import net.caffeinemc.mods.sodium.client.render.chunk.async.CullTask;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.BuilderTaskOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.executor.ChunkJobCollector;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.executor.ChunkJobResult;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.DeferredTaskList;
import net.caffeinemc.mods.sodium.client.render.chunk.occlusion.CullType;
import net.caffeinemc.mods.sodium.client.render.chunk.occlusion.SectionTree;
import net.caffeinemc.mods.sodium.client.render.viewport.Viewport;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.minecraft.core.SectionPos;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.sched2.ClusterThreadScheduler;
import org.aurora.borealium.sched2.RotationCullController;
import org.aurora.borealium.sched2.UploadPacingBudget;
import org.joml.Vector3dc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * Steady-camera fast paths, lazy Render Thread P0 pinning, upload duration-floor decoupling,
 * and rotation-only {@code CullTask} coalescing for {@link RenderSectionManager}
 * (compatible with both Sodium 0.9.4 and 0.9.2).
 *
 * <p>Animated sprite deduplication &amp; fog culling on {@code tickVisibleRenders} is owned
 * exclusively by {@code t8/RenderSectionManagerMixin} so both mixins never double-hook it.</p>
 */
@Mixin(value = RenderSectionManager.class, remap = false)
public abstract class RenderSectionManagerFastPathMixin {

    @Shadow
    private int frame;

    @Shadow
    private long averageFrameDuration;

    @Shadow
    private boolean cameraChanged;

    @Shadow
    private boolean needsGraphUpdate;

    @Shadow
    private DeferredTaskList taskLists;

    @Shadow
    @Final
    private EnumMap<DeferMode, ReferenceLinkedOpenHashSet<RenderSection>> importantTasks;

    @Shadow
    @Final
    private ConcurrentLinkedDeque<ChunkJobResult<? extends BuilderTaskOutput>> buildResults;

    @Shadow
    private ChunkJobCollector lastBlockingCollector;

    @Shadow
    private int thisFrameBlockingTasks;

    @Shadow
    private int nextFrameBlockingTasks;

    @Shadow
    private int deferredTasks;

    @Shadow
    private CullTask pendingTask;

    @Shadow
    @Final
    private Map<CullType, SectionTree> cullResults;

    @Shadow
    private float getSearchDistanceForCullType(CullType type, FogParameters fogParameters) {
        throw new AssertionError();
    }

    @Unique
    private final RotationCullController borealium$rotationCull = new RotationCullController();

    @Inject(method = "prepareFrame", at = @At("TAIL"), require = 0)
    private void borealium$lazyPinRenderThread(Vector3dc cameraPosition, CallbackInfo ci) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_P2_SCHED) != 0) {
            ClusterThreadScheduler.pinRenderThreadLazily(this.frame);
        }
    }

    @Inject(method = "destroy", at = @At("TAIL"), require = 0)
    private void borealium$restoreOnDestroy(CallbackInfo ci) {
        ClusterThreadScheduler.restoreRenderThreadAffinity();
        this.borealium$rotationCull.reset();
    }

    @Inject(method = "updateChunks", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$emptyQueueUpdateEarlyOut(Viewport viewport, boolean immediate, CallbackInfo ci) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_P2_SCHED) == 0 || immediate || this.lastBlockingCollector != null) {
            return;
        }
        if (this.taskLists != null && !this.taskLists.isEmpty()) {
            return;
        }
        for (ReferenceLinkedOpenHashSet<RenderSection> set : this.importantTasks.values()) {
            if (!set.isEmpty()) {
                return;
            }
        }
        this.thisFrameBlockingTasks = 0;
        this.nextFrameBlockingTasks = 0;
        this.deferredTasks = 0;
        ci.cancel();
    }

    @ModifyConstant(method = "updateChunks", constant = @Constant(longValue = 10_000_000L), require = 0)
    private long borealium$adaptiveUploadDurationFloor(long original) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_P2_SCHED) == 0) {
            return original;
        }
        return UploadPacingBudget.computeDurationFloorNs(this.averageFrameDuration);
    }

    @Inject(method = "processChunkBuilds", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$emptyBuildResultsEarlyOut(
            Viewport viewport,
            UniformBufferManager uniformBufferManager,
            CallbackInfo ci
    ) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_P2_SCHED) != 0 && this.buildResults.isEmpty()) {
            ci.cancel();
        }
    }

    @Inject(method = "scheduleAsyncWork", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$coalesceRotationOnlyCull(
            Viewport viewport,
            FogParameters fogParameters,
            boolean spectator,
            CallbackInfo ci
    ) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_P2_SCHED) == 0 || this.pendingTask != null || viewport == null) {
            return;
        }
        float regularDist = this.getSearchDistanceForCullType(CullType.REGULAR, fogParameters);
        SectionTree regularTree = this.cullResults.get(CullType.REGULAR);
        boolean hasValidRegular = regularTree != null && regularTree.isValidFor(viewport, regularDist);
        SectionPos sec = viewport.getChunkCoord();

        if (this.borealium$rotationCull.shouldSkipRotationCull(
                this.cameraChanged,
                this.needsGraphUpdate,
                hasValidRegular,
                sec.getX(),
                sec.getY(),
                sec.getZ(),
                spectator,
                regularDist
        )) {
            ci.cancel();
        }
    }
}
