package org.aurora.borealium.mixin.renderopt;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.translucent_sorting.trigger.CameraMovement;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.caffeinemc.mods.sodium.client.render.viewport.Viewport;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.minecraft.client.Camera;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.renderopt.CameraTransformCache;
import org.aurora.borealium.renderopt.OitTranslucentSortBypass;
import org.aurora.borealium.sched2.RenderBatchEpoch;
import org.aurora.borealium.sched2.SectionBuildIdleProbe;
import org.aurora.borealium.sched2.TerrainCacheInvalidator;
import org.joml.Matrix4f;
import org.joml.Vector3d;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Wins #4 &amp; #3 mixin on Sodium's {@link SodiumWorldRenderer}:
 * <ul>
 *   <li><b>Win #4:</b> Reuses immutable {@link CameraTransform} instances across
 *       {@code renderLayer()} calls in the same frame via {@link CameraTransformCache}.</li>
 *   <li><b>Win #3:</b> Suppresses {@code useTranslucencySorting} in {@code prepareChunkRendering()}
 *       and {@code renderLayer()} when MC 26.3 Wavelet OIT is active and Iris is not overriding
 *       transparency. Safely invalidates cached {@code TRANSLUCENT} batches and bumps
 *       {@link RenderBatchEpoch} on live toggle transitions, and replays a catch-up
 *       {@link CameraMovement} into GFNI when OIT is turned off.</li>
 * </ul>
 */
@Mixin(value = SodiumWorldRenderer.class, remap = false)
public abstract class SodiumWorldRendererOptMixin implements TerrainCacheInvalidator {

    @Shadow
    private RenderSectionManager renderSectionManager;

    @Shadow
    private Vector3d lastCameraPos;

    @Shadow
    public abstract boolean isTerrainRenderComplete();

    @Redirect(
            method = "renderLayer",
            at = @At(
                    value = "NEW",
                    target = "(DDD)Lnet/caffeinemc/mods/sodium/client/render/viewport/CameraTransform;"),
            require = 0)
    private CameraTransform renderopt$reuseCameraTransformInRenderLayer(double x, double y, double z) {
        return CameraTransformCache.getOrCreate(x, y, z);
    }

    @Inject(method = "prepareChunkRendering", at = @At("HEAD"), require = 0)
    private void renderopt$handleOitSortTransition(
            ChunkRenderMatrices matrices,
            double x,
            double y,
            double z,
            CallbackInfo ci) {
        boolean suppressed = OitTranslucentSortBypass.shouldSuppressTranslucentSorting();
        OitTranslucentSortBypass.TransitionAction action =
                OitTranslucentSortBypass.getInstance().observeState(suppressed);
        if (action != OitTranslucentSortBypass.TransitionAction.NONE
                && this.renderSectionManager != null) {
            for (RenderRegion region : this.renderSectionManager.regions.getLoadedRegions()) {
                region.clearCachedBatchFor(DefaultTerrainRenderPasses.TRANSLUCENT);
            }
            RenderBatchEpoch.bumpBatchEpoch();
        }
    }

    @WrapOperation(
            method = "prepareChunkRendering",
            at = @At(
                    value = "FIELD",
                    target = "Lnet/caffeinemc/mods/sodium/client/render/SodiumWorldRenderer;useTranslucencySorting:Z",
                    opcode = Opcodes.GETFIELD),
            require = 0)
    private boolean renderopt$suppressSortInPrepare(
            SodiumWorldRenderer instance,
            Operation<Boolean> original) {
        return original.call(instance)
                && !OitTranslucentSortBypass.shouldSuppressTranslucentSorting();
    }

    @WrapOperation(
            method = "renderLayer",
            at = @At(
                    value = "FIELD",
                    target = "Lnet/caffeinemc/mods/sodium/client/render/SodiumWorldRenderer;useTranslucencySorting:Z",
                    opcode = Opcodes.GETFIELD),
            require = 0)
    private boolean renderopt$suppressSortInRenderLayer(
            SodiumWorldRenderer instance,
            Operation<Boolean> original) {
        return original.call(instance)
                && !OitTranslucentSortBypass.shouldSuppressTranslucentSorting();
    }

    @Inject(method = "setupTerrain", at = @At("TAIL"), require = 0)
    private void renderopt$replayGfniCatchupOnOitDisable(
            Camera camera,
            Viewport viewport,
            FogParameters fogParameters,
            boolean spectator,
            boolean captureFrustum,
            Matrix4f cullMatrix,
            CallbackInfo ci) {
        if (OitTranslucentSortBypass.shouldSuppressTranslucentSorting()) {
            return;
        }
        OitTranslucentSortBypass bypass = OitTranslucentSortBypass.getInstance();
        if (!bypass.isPendingCatchup()
                || this.renderSectionManager == null
                || this.lastCameraPos == null) {
            return;
        }
        Vector3d start = bypass.consumeCatchupStartPosition();
        if (start != null) {
            this.renderSectionManager.processGFNIMovement(
                    new CameraMovement(start, this.lastCameraPos));
            bypass.recordActiveSortPosition(
                    this.lastCameraPos.x,
                    this.lastCameraPos.y,
                    this.lastCameraPos.z);
        }
    }

    @Override
    public void borealium$clearAllCachedBatches() {
        if (this.renderSectionManager != null) {
            for (RenderRegion region : this.renderSectionManager.regions.getLoadedRegions()) {
                region.clearAllCachedBatches();
            }
        }
    }

    @Override
    public boolean borealium$isMeshRebuildIdle() {
        RenderSectionManager mgr = this.renderSectionManager;
        if (mgr == null) {
            return true;
        }
        if (mgr instanceof SectionBuildIdleProbe probe) {
            return probe.borealium$isMeshRebuildIdle();
        }
        return this.isTerrainRenderComplete();
    }

    @Inject(method = "reload", at = @At("HEAD"), require = 0)
    private void renderopt$refreshIrisStateOnReload(CallbackInfo ci) {
        if (ModCompatMatrix.hasIris()) {
            ModCompatMatrix.refreshIrisState();
        }
    }

    @Inject(method = "initRenderer", at = @At("HEAD"), require = 0)
    private void renderopt$refreshIrisStateOnInitRenderer(CallbackInfo ci) {
        if (ModCompatMatrix.hasIris()) {
            ModCompatMatrix.refreshIrisState();
        }
    }

    @Inject(method = "unloadLevel", at = @At("HEAD"), require = 0)
    private void renderopt$resetOnUnloadLevel(CallbackInfo ci) {
        OitTranslucentSortBypass.getInstance().reset();
    }
}
