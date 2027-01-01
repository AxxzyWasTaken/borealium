package org.aurora.borealium.mixin.renderopt;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import net.caffeinemc.mods.sodium.client.gpu.device.batch.MultiDrawBatch;
import net.caffeinemc.mods.sodium.client.gpu.device.batch.VKIndirectDrawBatch;
import net.caffeinemc.mods.sodium.client.gpu.device.batch.VKMultiDrawBatch;
import net.caffeinemc.mods.sodium.client.gpu.device.context.DrawContext;
import net.caffeinemc.mods.sodium.client.gpu.device.context.VKIndirectContext;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.chunk.DefaultChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.ShaderChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.SharedQuadIndexBuffer;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderListIterable;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexType;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.oit.OitStage;
import org.aurora.borealium.renderopt.ChunkRendererDrawQuery;
import org.aurora.borealium.renderopt.CutoutSectionSplitSupport;
import org.aurora.borealium.renderopt.CutoutSplitRegionAccess;
import org.aurora.borealium.renderopt.PreparedPassDraws;
import org.aurora.borealium.renderopt.PushConstantScratch;
import org.aurora.borealium.renderopt.RegionTableUbo;
import org.aurora.borealium.renderopt.RenderOptConfig;
import org.aurora.borealium.sched2.RenderBatchEpoch;
import org.aurora.borealium.shader.BorealiumShaderOptimizer;
import org.aurora.borealium.shader.CutoutGreedyTracker;
import org.aurora.borealium.shader.TerrainFadeTracker;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Win #4 + Win #1 query mixin for Sodium's {@link DefaultChunkRenderer}:
 * <ul>
 *   <li>Flattens active regions per {@link TerrainRenderPass} into a reusable struct-of-arrays
 *       ({@link PreparedPassDraws}), eliminating per-frame iterator/map lookups and per-region
 *       {@code GpuBuffer.slice()} allocations while staying 100% arena-resize safe.</li>
 *   <li>Hoists {@code System.currentTimeMillis()} once per {@code render()} call instead of
 *       executing a syscall per region.</li>
 *   <li>Replaces per-region {@code MemoryStack.stackPush() / malloc(20) / close()} with a single
 *       persistent off-heap 20-byte {@link PushConstantScratch} freed cleanly in {@code delete()}.</li>
 *   <li>Cooperates cleanly with Track 2 {@code DefaultChunkRendererNoFadeMixin} (priority 1050)
 *       and Polydium {@code VK_INDIRECT} (never elides binds when Polydium is present, and yields
 *       to {@code NO_FADE} split when active while still providing hoisted time + 20B scratch).</li>
 *   <li>Implements {@link ChunkRendererDrawQuery} so Win #1 OIT elision can query
 *       {@code shouldDraw[TRANSLUCENT]} in O(1).</li>
 * </ul>
 */
@Mixin(value = DefaultChunkRenderer.class, remap = false, priority = 950)
public abstract class DefaultChunkRendererOptMixin extends ShaderChunkRenderer
        implements ChunkRendererDrawQuery {

    @Shadow
    @Final
    private SharedQuadIndexBuffer sharedIndexBuffer;

    @Shadow
    @Final
    private DrawContext drawContext;

    @Shadow
    @Final
    private boolean[] shouldDraw;

    @Shadow
    protected static float getCameraTranslation(int chunkBlockPos, int cameraBlockPos) {
        throw new AssertionError();
    }

    @Unique
    private final PreparedPassDraws[] renderopt$passDraws = createPassDrawSlots();

    @Unique
    private final PushConstantScratch renderopt$pushScratch = new PushConstantScratch();

    @Unique
    private final RegionTableUbo renderopt$regionTableUbo = new RegionTableUbo();

    @Unique
    private int[] renderopt$settledIndices = new int[64];

    @Unique
    private int[] renderopt$fadingIndices = new int[64];

    @Unique
    private int[] renderopt$slimSettledIndices = new int[64];

    @Unique
    private int[] renderopt$slimFadingIndices = new int[64];

    @Unique
    private long renderopt$prepareSeq;

    @Unique
    private long renderopt$passNowMs;

    @Unique
    private boolean renderopt$hoistActive;

    @Unique
    private boolean renderopt$hadSlimCutoutDraws;

    protected DefaultChunkRendererOptMixin(ChunkVertexType vertexType) {
        super(vertexType);
    }

    @Unique
    private static PreparedPassDraws[] createPassDrawSlots() {
        int count = DefaultTerrainRenderPasses.ALL.length;
        PreparedPassDraws[] slots = new PreparedPassDraws[count];
        for (int i = 0; i < count; i++) {
            slots[i] = new PreparedPassDraws();
        }
        return slots;
    }

    @Override
    public boolean renderopt$shouldDrawTranslucent() {
        int idx = DefaultTerrainRenderPasses.getPassIndex(DefaultTerrainRenderPasses.TRANSLUCENT);
        return idx >= 0 && idx < this.shouldDraw.length && this.shouldDraw[idx];
    }

    @Inject(method = "prepare", at = @At("HEAD"), require = 0)
    private void renderopt$onPrepareHead(
            ChunkRenderListIterable renderLists,
            CameraTransform camera,
            boolean useTranslucentSorting,
            CallbackInfo ci) {
        // Rotate u_RegionTable per-frame-in-flight ring at HEAD (priority 950) so steady-camera
        // HEAD cancellation in DefaultChunkRendererFastPrepMixin (priority 1100) still rotates safely.
        this.renderopt$regionTableUbo.beginFrame();
        this.renderopt$hadSlimCutoutDraws = false;
    }

    @WrapOperation(
            method = "prepare",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/region/RenderRegion;getCachedBatch(Lnet/caffeinemc/mods/sodium/client/render/chunk/terrain/TerrainRenderPass;)Lnet/caffeinemc/mods/sodium/client/gpu/device/batch/MultiDrawBatch;"
            ),
            require = 0)
    private MultiDrawBatch renderopt$validateCutoutSplitCache(
            RenderRegion region,
            TerrainRenderPass pass,
            Operation<MultiDrawBatch> original) {
        MultiDrawBatch batch = original.call(region, pass);
        if (pass != null && !pass.isTranslucent() && pass.supportsFragmentDiscard()) {
            CutoutSectionSplitSupport.validateCachedCutoutBatchBeforeFill(region, batch);
        }
        return batch;
    }

    @WrapOperation(
            method = "prepare",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/caffeinemc/mods/sodium/client/gpu/device/batch/MultiDrawBatch;isEmpty()Z"
            ),
            require = 0)
    private boolean renderopt$prepareSlimCutoutBatchIfSplit(
            MultiDrawBatch batch,
            Operation<Boolean> original,
            @Local TerrainRenderPass pass,
            @Local RenderRegion region) {
        if (pass != null
                && !pass.isTranslucent()
                && pass.supportsFragmentDiscard()
                && region instanceof CutoutSplitRegionAccess splitAccess
                && splitAccess.renderopt$isCutoutSplitActive()) {
            MultiDrawBatch slimBatch = splitAccess.renderopt$getSlimCutoutBatch();
            if (slimBatch != null && !slimBatch.isEmpty()) {
                this.sharedIndexBuffer.ensureCapacity(slimBatch.getMaxElementCount());
                slimBatch.prepare(this.drawContext);
                this.renderopt$hadSlimCutoutDraws = true;
            }
        }
        return original.call(batch);
    }

    @Inject(method = "prepare", at = @At("TAIL"), require = 0)
    private void renderopt$onPrepareTail(
            ChunkRenderListIterable renderLists,
            CameraTransform camera,
            boolean useTranslucentSorting,
            CallbackInfo ci) {
        if (this.renderopt$hadSlimCutoutDraws) {
            int cutoutIdx = DefaultTerrainRenderPasses.getPassIndex(DefaultTerrainRenderPasses.CUTOUT);
            if (cutoutIdx >= 0 && cutoutIdx < this.shouldDraw.length) {
                this.shouldDraw[cutoutIdx] = true;
            }
            this.renderopt$hadSlimCutoutDraws = false;
        }
        this.renderopt$prepareSeq++;
    }

    @Inject(method = "render", at = @At("HEAD"), cancellable = true, require = 0)
    private void renderopt$renderFlatFastPath(
            ChunkRenderMatrices matrices,
            ChunkRenderListIterable renderLists,
            TerrainRenderPass pass,
            CameraTransform camera,
            FogParameters fogParameters,
            boolean useTranslucentSorting,
            RenderPass renderPass,
            GpuSampler blockAtlasSampler,
            GpuBufferSlice globalsUniform,
            GpuBuffer sectionTimeInfo,
            OitStage oitStage,
            CallbackInfo ci) {
        if (!RenderOptConfig.isEnabled()) {
            this.renderopt$hoistActive = false;
            return;
        }

        int passIndex = DefaultTerrainRenderPasses.getPassIndex(pass);
        if (passIndex < 0 || passIndex >= this.shouldDraw.length || !this.shouldDraw[passIndex]) {
            this.renderopt$hoistActive = false;
            ci.cancel();
            return;
        }

        // Yield to Track 2 NO_FADE split ONLY for SOLID non-OIT passes (DefaultChunkRendererNoFadeMixin
        // explicitly skips CUTOUT passes because pass.supportsFragmentDiscard() is true). Keeping
        // CUTOUT inside the flat fast path lets clean/settled CUTOUT regions get BOTH slim non-greedy
        // shaders and NO_FADE in one pass.
        boolean noFadeSplit = oitStage == null
                && !pass.isTranslucent()
                && !pass.supportsFragmentDiscard()
                && BorealiumShaderOptimizer.isNoFadeSplitActive();
        if (noFadeSplit || passIndex >= this.renderopt$passDraws.length) {
            this.renderopt$passNowMs = System.currentTimeMillis();
            this.renderopt$hoistActive = true;
            return;
        }

        this.renderopt$hoistActive = false;

        boolean useLocalIndexBuffers = pass.isTranslucent() && useTranslucentSorting;
        boolean isCutoutPass = oitStage == null
                && !pass.isTranslucent()
                && pass.supportsFragmentDiscard();
        boolean splitNonGreedyCutout = isCutoutPass
                && BorealiumShaderOptimizer.isSplitNonGreedyCutoutActive();
        long cutoutEpoch = splitNonGreedyCutout ? CutoutGreedyTracker.epoch() : 0L;

        PreparedPassDraws flat = this.renderopt$passDraws[passIndex];
        long batchEpoch = RenderBatchEpoch.batchEpoch();
        if (!flat.isValidFor(renderLists, this.renderopt$prepareSeq, batchEpoch, cutoutEpoch, useLocalIndexBuffers)) {
            flat.rebuildFrom(
                    renderLists,
                    pass,
                    this.renderopt$prepareSeq,
                    batchEpoch,
                    cutoutEpoch,
                    splitNonGreedyCutout,
                    useLocalIndexBuffers);
        }

        int drawCount = flat.count();
        if (drawCount == 0) {
            ci.cancel();
            return;
        }

        if (CutoutSectionSplitSupport.BENCH_TELEMETRY && isCutoutPass) {
            CutoutSectionSplitSupport.maybeLogTelemetry(flat);
        }

        super.begin(pass, oitStage);
        RenderPipeline basePipeline = this.activeProgram;
        boolean canNoFade = oitStage == null
                && !pass.isTranslucent()
                && (isCutoutPass
                        ? (BorealiumShaderOptimizer.isNoFadeSplitActive()
                                || BorealiumShaderOptimizer.isStockNoFadeRoutingActive())
                        : BorealiumShaderOptimizer.isStockNoFadeRoutingActive());
        RenderPipeline noFadePipeline = canNoFade
                ? BorealiumShaderOptimizer.getOrCreateNoFadePipeline(basePipeline)
                : null;
        RenderPipeline slimFadingCutout = splitNonGreedyCutout
                ? BorealiumShaderOptimizer.getOrCreateSlimCutoutPipeline(basePipeline, false)
                : null;
        RenderPipeline slimSettledCutout = splitNonGreedyCutout
                ? BorealiumShaderOptimizer.getOrCreateSlimCutoutPipeline(
                        basePipeline,
                        canNoFade || BorealiumShaderOptimizer.isNoFadePipeline(basePipeline))
                : null;

        DrawContext ctx = this.drawContext;
        boolean useRegionTable = RegionTableUbo.isPipelineUsingRegionTable(basePipeline)
                && RegionTableUbo.supportsDrawContext(ctx);
        boolean elideRedundantBinds = !RenderOptConfig.isPolydiumLegacyVulkanActiveSafe();
        boolean stabilizeSettled = RenderOptConfig.isStabilizeSettledPushConstantsEnabled();

        int camIntX = camera.intX;
        int camIntY = camera.intY;
        int camIntZ = camera.intZ;

        // Resolve effective pipelines for settled/fading × (slim vs greedy) CUTOUT or SOLID.
        RenderPipeline effGreedyFading = basePipeline;
        RenderPipeline effGreedySettled = (noFadePipeline != null) ? noFadePipeline : basePipeline;
        RenderPipeline effSlimFading = (slimFadingCutout != null) ? slimFadingCutout : basePipeline;
        RenderPipeline effSlimSettled = (slimSettledCutout != null)
                ? slimSettledCutout
                : ((slimFadingCutout != null) ? slimFadingCutout : effGreedySettled);

        long nowMs = 0L;
        boolean hasNowMs = false;
        RenderPipeline singlePipeline = basePipeline;
        int slimSettledCount = 0;
        int slimFadingCount = 0;
        int settledCount = 0;
        int fadingCount = 0;

        boolean hasCutoutSplit = splitNonGreedyCutout
                && (effSlimSettled != effGreedySettled || effSlimFading != effGreedyFading);
        boolean hasFadeSplit = (effGreedySettled != effGreedyFading || effSlimSettled != effSlimFading);

        if (hasCutoutSplit) {
            boolean allSettled = !hasFadeSplit || TerrainFadeTracker.areAllRegionsSettled();
            if (allSettled) {
                if (flat.allCleanCutout()) {
                    singlePipeline = effSlimSettled;
                } else if (flat.noneCleanCutout() || effSlimSettled == effGreedySettled) {
                    singlePipeline = effGreedySettled;
                } else {
                    int[] slimSettled = this.renderopt$slimSettledIndices;
                    int[] greedySettled = this.renderopt$settledIndices;
                    if (slimSettled.length < drawCount) {
                        slimSettled = Arrays.copyOf(slimSettled, Math.max(drawCount, slimSettled.length * 2));
                        this.renderopt$slimSettledIndices = slimSettled;
                    }
                    if (greedySettled.length < drawCount) {
                        greedySettled = Arrays.copyOf(greedySettled, Math.max(drawCount, greedySettled.length * 2));
                        this.renderopt$settledIndices = greedySettled;
                    }
                    for (int i = 0; i < drawCount; i++) {
                        if (flat.isCleanCutoutAt(i)) {
                            slimSettled[slimSettledCount++] = i;
                        } else {
                            greedySettled[settledCount++] = i;
                        }
                    }
                    singlePipeline = null;
                }
            } else {
                nowMs = System.currentTimeMillis();
                this.renderopt$passNowMs = nowMs;
                hasNowMs = true;
                float fadePeriodInv = TerrainFadeTracker.getFadePeriodInv();
                int[] slimSettled = this.renderopt$slimSettledIndices;
                int[] slimFading = this.renderopt$slimFadingIndices;
                int[] greedySettled = this.renderopt$settledIndices;
                int[] greedyFading = this.renderopt$fadingIndices;
                if (slimSettled.length < drawCount) {
                    slimSettled = Arrays.copyOf(slimSettled, Math.max(drawCount, slimSettled.length * 2));
                    this.renderopt$slimSettledIndices = slimSettled;
                }
                if (slimFading.length < drawCount) {
                    slimFading = Arrays.copyOf(slimFading, Math.max(drawCount, slimFading.length * 2));
                    this.renderopt$slimFadingIndices = slimFading;
                }
                if (greedySettled.length < drawCount) {
                    greedySettled = Arrays.copyOf(greedySettled, Math.max(drawCount, greedySettled.length * 2));
                    this.renderopt$settledIndices = greedySettled;
                }
                if (greedyFading.length < drawCount) {
                    greedyFading = Arrays.copyOf(greedyFading, Math.max(drawCount, greedyFading.length * 2));
                    this.renderopt$fadingIndices = greedyFading;
                }
                for (int i = 0; i < drawCount; i++) {
                    int elapsedMs = Math.toIntExact(nowMs - flat.creationTimeAt(i));
                    boolean settled = TerrainFadeTracker.isRegionSettled(flat.regionIdAt(i), elapsedMs, fadePeriodInv);
                    boolean clean = flat.isCleanCutoutAt(i);
                    if (clean) {
                        if (settled || effSlimSettled == effSlimFading) {
                            slimSettled[slimSettledCount++] = i;
                        } else {
                            slimFading[slimFadingCount++] = i;
                        }
                    } else if (settled || effGreedySettled == effGreedyFading) {
                        greedySettled[settledCount++] = i;
                    } else {
                        greedyFading[fadingCount++] = i;
                    }
                }
                if (slimSettledCount == drawCount) {
                    singlePipeline = effSlimSettled;
                    slimSettledCount = 0;
                } else if (slimFadingCount == drawCount) {
                    singlePipeline = effSlimFading;
                    slimFadingCount = 0;
                } else if (settledCount == drawCount) {
                    singlePipeline = effGreedySettled;
                    settledCount = 0;
                } else if (fadingCount == drawCount) {
                    singlePipeline = effGreedyFading;
                    fadingCount = 0;
                } else {
                    singlePipeline = null;
                }
            }
        } else if (noFadePipeline != null) {
            if (TerrainFadeTracker.areAllRegionsSettled()) {
                singlePipeline = noFadePipeline;
            } else {
                nowMs = System.currentTimeMillis();
                this.renderopt$passNowMs = nowMs;
                hasNowMs = true;
                float fadePeriodInv = TerrainFadeTracker.getFadePeriodInv();
                int[] settled = this.renderopt$settledIndices;
                int[] fading = this.renderopt$fadingIndices;
                if (settled.length < drawCount) {
                    settled = Arrays.copyOf(settled, Math.max(drawCount, settled.length * 2));
                    this.renderopt$settledIndices = settled;
                }
                if (fading.length < drawCount) {
                    fading = Arrays.copyOf(fading, Math.max(drawCount, fading.length * 2));
                    this.renderopt$fadingIndices = fading;
                }
                for (int i = 0; i < drawCount; i++) {
                    int elapsedMs = Math.toIntExact(nowMs - flat.creationTimeAt(i));
                    if (TerrainFadeTracker.isRegionSettled(flat.regionIdAt(i), elapsedMs, fadePeriodInv)) {
                        settled[settledCount++] = i;
                    } else {
                        fading[fadingCount++] = i;
                    }
                }
                if (fadingCount == 0) {
                    singlePipeline = noFadePipeline;
                    settledCount = 0;
                } else if (settledCount == 0) {
                    singlePipeline = basePipeline;
                    fadingCount = 0;
                } else {
                    singlePipeline = null;
                }
            }
        }

        RenderPipeline initialPipeline;
        if (singlePipeline != null) {
            initialPipeline = singlePipeline;
        } else if (slimSettledCount > 0) {
            initialPipeline = effSlimSettled;
        } else if (slimFadingCount > 0) {
            initialPipeline = effSlimFading;
        } else if (settledCount > 0) {
            initialPipeline = effGreedySettled;
        } else {
            initialPipeline = effGreedyFading;
        }
        renderPass.setPipeline(RenderSystem.getCompiledPipeline(initialPipeline));
        ctx.setContext(renderPass, initialPipeline);

        GpuBuffer lastBoundIndex = null;
        if (!useLocalIndexBuffers) {
            GpuBuffer sharedIdx = this.sharedIndexBuffer.getBufferObject();
            if (sharedIdx != null) {
                renderPass.setIndexBuffer(sharedIdx, IndexType.INT);
                lastBoundIndex = sharedIdx;
            }
        }

        renderPass.setUniform("u_Globals", globalsUniform);
        renderPass.setUniform("u_SectionTimeInfo", sectionTimeInfo);
        renderPass.setUniform(
                "u_LightTex",
                Minecraft.getInstance().gameRenderer.lightmap(),
                RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
        renderPass.setUniform("u_BlockTex", pass.getAtlas(), blockAtlasSampler);

        if (singlePipeline != null) {
            boolean zeroElapsedMs = stabilizeSettled
                    && (singlePipeline == noFadePipeline
                            || BorealiumShaderOptimizer.isNoFadePipeline(singlePipeline));
            if (!zeroElapsedMs && !hasNowMs) {
                nowMs = System.currentTimeMillis();
                this.renderopt$passNowMs = nowMs;
            }
            renderopt$drawRegionRange(
                    flat, null, drawCount, useLocalIndexBuffers, elideRedundantBinds,
                    useRegionTable, renderPass, ctx, camIntX, camIntY, camIntZ, nowMs,
                    zeroElapsedMs, lastBoundIndex);
        } else {
            RenderPipeline boundPipeline = initialPipeline;
            GpuBuffer currentIdx = lastBoundIndex;
            if (slimSettledCount > 0) {
                boolean zeroElapsed = stabilizeSettled && BorealiumShaderOptimizer.isNoFadePipeline(effSlimSettled);
                if (!zeroElapsed && !hasNowMs) {
                    nowMs = System.currentTimeMillis();
                    this.renderopt$passNowMs = nowMs;
                    hasNowMs = true;
                }
                renderopt$drawRegionRange(
                        flat, this.renderopt$slimSettledIndices, slimSettledCount, useLocalIndexBuffers,
                        elideRedundantBinds, useRegionTable, renderPass, ctx, camIntX, camIntY, camIntZ, nowMs,
                        zeroElapsed, currentIdx);
                currentIdx = null;
            }
            if (slimFadingCount > 0) {
                if (boundPipeline != effSlimFading) {
                    renderPass.setPipeline(RenderSystem.getCompiledPipeline(effSlimFading));
                    ctx.setContext(renderPass, effSlimFading);
                    boundPipeline = effSlimFading;
                }
                boolean zeroElapsed = stabilizeSettled && BorealiumShaderOptimizer.isNoFadePipeline(effSlimFading);
                if (!zeroElapsed && !hasNowMs) {
                    nowMs = System.currentTimeMillis();
                    this.renderopt$passNowMs = nowMs;
                    hasNowMs = true;
                }
                renderopt$drawRegionRange(
                        flat, this.renderopt$slimFadingIndices, slimFadingCount, useLocalIndexBuffers,
                        elideRedundantBinds, useRegionTable, renderPass, ctx, camIntX, camIntY, camIntZ, nowMs,
                        zeroElapsed, currentIdx);
                currentIdx = null;
            }
            if (settledCount > 0) {
                if (boundPipeline != effGreedySettled) {
                    renderPass.setPipeline(RenderSystem.getCompiledPipeline(effGreedySettled));
                    ctx.setContext(renderPass, effGreedySettled);
                    boundPipeline = effGreedySettled;
                }
                boolean zeroElapsed = stabilizeSettled
                        && (effGreedySettled == noFadePipeline
                                || BorealiumShaderOptimizer.isNoFadePipeline(effGreedySettled));
                if (!zeroElapsed && !hasNowMs) {
                    nowMs = System.currentTimeMillis();
                    this.renderopt$passNowMs = nowMs;
                    hasNowMs = true;
                }
                renderopt$drawRegionRange(
                        flat, this.renderopt$settledIndices, settledCount, useLocalIndexBuffers,
                        elideRedundantBinds, useRegionTable, renderPass, ctx, camIntX, camIntY, camIntZ, nowMs,
                        zeroElapsed, currentIdx);
                currentIdx = null;
            }
            if (fadingCount > 0) {
                if (boundPipeline != effGreedyFading) {
                    renderPass.setPipeline(RenderSystem.getCompiledPipeline(effGreedyFading));
                    ctx.setContext(renderPass, effGreedyFading);
                }
                if (!hasNowMs) {
                    nowMs = System.currentTimeMillis();
                    this.renderopt$passNowMs = nowMs;
                }
                renderopt$drawRegionRange(
                        flat, this.renderopt$fadingIndices, fadingCount, useLocalIndexBuffers,
                        elideRedundantBinds, useRegionTable, renderPass, ctx, camIntX, camIntY, camIntZ, nowMs,
                        false, currentIdx);
            }
        }

        ctx.endDraw();
        super.end();
        ci.cancel();
    }

    @Unique
    private void renderopt$drawRegionRange(
            PreparedPassDraws flat,
            int[] indexMap,
            int count,
            boolean useLocalIndexBuffers,
            boolean elideRedundantBinds,
            boolean useRegionTable,
            RenderPass renderPass,
            DrawContext ctx,
            int camIntX,
            int camIntY,
            int camIntZ,
            long nowMs,
            boolean zeroElapsedMs,
            GpuBuffer lastBoundIndex) {
        GpuBuffer lastBoundVertexBuf = null;
        if (useRegionTable) {
            VKIndirectContext indirectCtx = (ctx instanceof VKIndirectContext ic) ? ic : null;
            long indirectBaseAddr = (indirectCtx != null && indirectCtx.mappedView != null)
                    ? MemoryUtil.memAddress(indirectCtx.mappedView.data())
                    : 0L;
            int offset = 0;
            while (offset < count) {
                int chunkLen = Math.min(RegionTableUbo.MAX_REGIONS_PER_SLICE, count - offset);
                RegionTableUbo.SliceHandle slice = this.renderopt$regionTableUbo.acquireSlice();
                long sliceAddr = slice.mappedAddress();
                for (int slot = 0; slot < chunkLen; slot++) {
                    int idx = (indexMap != null) ? indexMap[offset + slot] : (offset + slot);
                    float ox = getCameraTranslation(flat.originXAt(idx), camIntX);
                    float oy = getCameraTranslation(flat.originYAt(idx), camIntY);
                    float oz = getCameraTranslation(flat.originZAt(idx), camIntZ);
                    int elapsedMs = zeroElapsedMs ? 0 : Math.toIntExact(nowMs - flat.creationTimeAt(idx));
                    RegionTableUbo.writeEntry(sliceAddr, slot, ox, oy, oz, elapsedMs, flat.regionIdAt(idx));
                }
                renderPass.setUniform(RegionTableUbo.UNIFORM_NAME, slice.gpuSlice());

                for (int slot = 0; slot < chunkLen; slot++) {
                    int idx = (indexMap != null) ? indexMap[offset + slot] : (offset + slot);
                    RenderRegion.DeviceResources res = flat.resourcesAt(idx);
                    if (useLocalIndexBuffers) {
                        GpuBuffer idxBuf = res.getIndexBuffer();
                        if (!elideRedundantBinds || idxBuf != lastBoundIndex) {
                            renderPass.setIndexBuffer(idxBuf, IndexType.INT);
                            lastBoundIndex = idxBuf;
                        }
                    }

                    GpuBuffer geomBuf = res.getGeometryBuffer();
                    GpuBufferSlice geomSlice = flat.resolveGeometrySlice(idx, geomBuf);
                    if (!elideRedundantBinds || geomBuf != lastBoundVertexBuf) {
                        renderPass.setVertexBuffer(0, geomSlice);
                        lastBoundVertexBuf = geomBuf;
                    }

                    MultiDrawBatch batch = flat.batchAt(idx);
                    if (batch instanceof VKIndirectDrawBatch && indirectBaseAddr != 0L) {
                        RegionTableUbo.patchIndirectFirstInstance(
                                indirectBaseAddr,
                                ((VKIndirectDrawBatchAccessor) batch).renderopt$getIndirectOffset(),
                                batch.size,
                                slot);
                        batch.draw(ctx);
                    } else if (batch instanceof VKMultiDrawBatch) {
                        long cmdPtr = ((VKMultiDrawBatchAccessor) batch).renderopt$getCommandsPtr();
                        renderPass.multiDrawIndexed(
                                MemoryUtil.memIntBuffer(cmdPtr, batch.size * RegionTableUbo.VK_MULTIDRAW_INT_STRIDE),
                                1,
                                slot,
                                batch.size);
                    } else {
                        batch.draw(ctx);
                    }
                }
                offset += chunkLen;
            }
            return;
        }

        PushConstantScratch scratch = this.renderopt$pushScratch;
        for (int k = 0; k < count; k++) {
            int i = (indexMap != null) ? indexMap[k] : k;
            RenderRegion.DeviceResources res = flat.resourcesAt(i);
            if (useLocalIndexBuffers) {
                GpuBuffer idxBuf = res.getIndexBuffer();
                if (!elideRedundantBinds || idxBuf != lastBoundIndex) {
                    renderPass.setIndexBuffer(idxBuf, IndexType.INT);
                    lastBoundIndex = idxBuf;
                }
            }

            GpuBuffer geomBuf = res.getGeometryBuffer();
            GpuBufferSlice geomSlice = flat.resolveGeometrySlice(i, geomBuf);
            if (!elideRedundantBinds || geomBuf != lastBoundVertexBuf) {
                renderPass.setVertexBuffer(0, geomSlice);
                lastBoundVertexBuf = geomBuf;
            }

            float ox = getCameraTranslation(flat.originXAt(i), camIntX);
            float oy = getCameraTranslation(flat.originYAt(i), camIntY);
            float oz = getCameraTranslation(flat.originZAt(i), camIntZ);
            int elapsedMs = zeroElapsedMs ? 0 : Math.toIntExact(nowMs - flat.creationTimeAt(i));

            ByteBuffer pc = scratch.writeRegionConstants(ox, oy, oz, elapsedMs, flat.regionIdAt(i));
            renderPass.pushConstants(pc);

            MultiDrawBatch batch = flat.batchAt(i);
            batch.draw(ctx);
        }
    }

    @WrapOperation(
            method = "render",
            at = @At(value = "INVOKE", target = "Ljava/lang/System;currentTimeMillis()J"),
            require = 0)
    private long renderopt$hoistCurrentTimeMillis(Operation<Long> original) {
        if (this.renderopt$hoistActive && RenderOptConfig.isEnabled()) {
            return this.renderopt$passNowMs;
        }
        return original.call();
    }

    @WrapOperation(
            method = "render",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/system/MemoryStack;stackPush()Lorg/lwjgl/system/MemoryStack;"),
            require = 0)
    private MemoryStack renderopt$elidePushConstantStackPush(Operation<MemoryStack> original) {
        if (this.renderopt$hoistActive && RenderOptConfig.isEnabled()) {
            // Bytecode at bc 432 checks `ifnull` before calling `MemoryStack.close()`, so
            // returning null cleanly skips both push and pop while malloc(20) returns our scratch.
            return null;
        }
        return original.call();
    }

    @WrapOperation(
            method = "render",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/system/MemoryStack;malloc(I)Ljava/nio/ByteBuffer;"),
            require = 0)
    private ByteBuffer renderopt$reusePushConstantBuffer(
            MemoryStack stack,
            int size,
            Operation<ByteBuffer> original) {
        if (stack == null && size == PushConstantScratch.SIZE_BYTES) {
            return this.renderopt$pushScratch.acquireBuffer();
        }
        return original.call(stack, size);
    }

    @Inject(method = "delete", at = @At("HEAD"), require = 0)
    private void renderopt$onDelete(CallbackInfo ci) {
        this.renderopt$pushScratch.free();
        this.renderopt$regionTableUbo.close();
        for (PreparedPassDraws flat : this.renderopt$passDraws) {
            if (flat != null) {
                flat.invalidateAndClear();
            }
        }
    }
}
