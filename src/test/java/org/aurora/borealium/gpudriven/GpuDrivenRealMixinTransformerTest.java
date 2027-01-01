package org.aurora.borealium.gpudriven;

import com.llamalad7.mixinextras.MixinExtrasBootstrap;
import net.fabricmc.loader.impl.launch.FabricLauncherBase;
import net.fabricmc.loader.impl.launch.knot.MixinServiceKnot;
import net.fabricmc.loader.impl.launch.knot.MixinServiceKnotBootstrap;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.compat.BorealiumMixinPlugin;
import org.aurora.borealium.testutil.TestFabricLauncher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.launch.MixinBootstrap;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end SpongePowered Mixin 0.17.5 + MixinExtras 0.5.5 bytecode transformation test.
 *
 * <p>Boots the real {@link IMixinTransformer} with {@link BorealiumMixinPlugin} (simulating
 * Standalone Sodium: {@code sodium} loaded, {@code polydium} absent), transforms EVERY real
 * Minecraft 26.3, RenderPearl, and Sodium 0.9.4 target class targeted by {@code gpudriven.*}
 * alongside Borealium's other mixin configs, and verifies that:
 * <ul>
 *   <li>All 12 {@code gpudriven.*} mixins apply cleanly with zero Mixin/MixinExtras conflicts.</li>
 *   <li>{@link BorealiumMixinPlugin#postApply} verifies every required interface and woven call
 *       site at real {@code postApply} timing (catching late-injector timing regressions).</li>
 *   <li>{@link GpuDrivenCaps#areRequiredMixinsApplied()} and
 *       {@link GpuDrivenCaps#isGpuDrivenActive()} actually transition to {@code true}.</li>
 * </ul>
 * </p>
 */
final class GpuDrivenRealMixinTransformerTest {

    private static IMixinTransformer cachedTransformer;
    private static TestFabricLauncher cachedLauncher;

    private static final String[] GPUDRIVEN_TARGETS = {
            "com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder",
            "com.mojang.renderpearl.backend.vulkan.VulkanRenderPass",
            "com.mojang.renderpearl.frontend.FrontendRenderPass",
            "com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture",
            "net.caffeinemc.mods.sodium.client.render.chunk.DefaultChunkRenderer",
            "net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer",
            "net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion",
            "net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegionManager",
            "net.caffeinemc.mods.sodium.client.render.chunk.data.SectionRenderDataStorage",
            "net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList",
            "net.minecraft.client.renderer.LevelRenderer",
            "net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionMeshParts",
            "com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets",
            "com.mojang.renderpearl.backend.vulkan.VulkanDevice"
    };

    private static synchronized IMixinTransformer bootRealMixinTransformer() {
        if (cachedTransformer != null) {
            return cachedTransformer;
        }
        BorealiumMixinPlugin.setModLoadedOverrideForTesting(
                Set.of(BorealiumMixinPlugin.SODIUM_MOD_ID, BorealiumMixinPlugin.FABRIC_FLUIDS_MOD_ID)::contains);
        if (FabricLauncherBase.getLauncher() == null) {
            cachedLauncher = new TestFabricLauncher(GpuDrivenRealMixinTransformerTest.class.getClassLoader());
        }
        System.setProperty("fabric.log.file", "build/tmp/test-fabricloader.log");
        System.setProperty("mixin.bootstrapService", MixinServiceKnotBootstrap.class.getName());
        System.setProperty("mixin.service", MixinServiceKnot.class.getName());
        MixinBootstrap.init();
        MixinExtrasBootstrap.init();
        Mixins.addConfiguration("borealium.mixins.json");
        Mixins.addConfiguration("borealium.cpuopt.mixins.json");
        Mixins.addConfiguration("borealium.t2.mixins.json");
        Mixins.addConfiguration("borealium.t3.mixins.json");
        Mixins.addConfiguration("borealium.t4.mixins.json");
        Mixins.addConfiguration("borealium.t5.mixins.json");
        Mixins.addConfiguration("borealium.t7.mixins.json");
        Mixins.addConfiguration("borealium.t8.mixins.json");
        TestFabricLauncher.completeBootstrap();
        IMixinTransformer transformer = (IMixinTransformer) MixinEnvironment.getCurrentEnvironment().getActiveTransformer();
        assertNotNull(transformer, "Real SpongePowered IMixinTransformer must initialize");
        cachedTransformer = transformer;
        return transformer;
    }

    @AfterEach
    void cleanup() {
        BorealiumMixinPlugin.setModLoadedOverrideForTesting(null);
        GpuDrivenCaps.resetForTesting();
        GpuDrivenTerrainController.resetForTesting();
    }

    @Test
    void realMixinAndMixinExtrasTransformerActivatesGpuDrivenTerrainCleanly() throws IOException {
        int savedBits = BorealiumServices.featureBits;
        try {
            GpuDrivenCaps.resetForTesting();
            BorealiumMixinPlugin.setModLoadedOverrideForTesting(
                Set.of(BorealiumMixinPlugin.SODIUM_MOD_ID, BorealiumMixinPlugin.FABRIC_FLUIDS_MOD_ID)::contains);
            IMixinTransformer transformer = bootRealMixinTransformer();

            // Enable Mixin verification exactly as BorealiumMixinPlugin.onLoad() does in real Minecraft.
            GpuDrivenCaps.enableMixinVerification();
            GpuDrivenCaps.setStartupOptInForTesting(true);
            GpuDrivenCaps.setPolydiumOverrideForTesting(false);
            GpuDrivenCaps.setIrisActiveOverrideForTesting(false);
            GpuDrivenCaps.setDrawIndirectCountForTesting(true);
            BorealiumServices.featureBits = BorealiumServices.BIT_ENABLED | BorealiumServices.BIT_VULKAN_HIZ;

            assertFalse(GpuDrivenCaps.areRequiredMixinsApplied(),
                    "Before targets are transformed, required mixins must not be marked applied");
            assertFalse(GpuDrivenCaps.isGpuDrivenActive());

            Map<String, ClassNode> transformedNodes = new HashMap<>();
            ClassLoader cl = GpuDrivenRealMixinTransformerTest.class.getClassLoader();

            for (String targetName : GPUDRIVEN_TARGETS) {
                byte[] original = TestFabricLauncher.readClassBytes(cl, targetName);
                assertNotNull(original, "Target class bytes must exist on test classpath: " + targetName);

                byte[] transformed = transformer.transformClassBytes(targetName, targetName, original);
                assertNotNull(transformed, "Transformed bytes must not be null for " + targetName);
                assertFalse(Arrays.equals(original, transformed),
                        "Target class must actually be transformed by Mixin: " + targetName);

                ClassNode node = new ClassNode();
                new ClassReader(transformed).accept(node, 0);
                transformedNodes.put(targetName, node);
            }

            // All 11 required runtime mixins MUST have passed BorealiumMixinPlugin.postApply!
            assertEquals(List.of(), GpuDrivenCaps.missingRequiredMixins(),
                    "Every required gpudriven mixin must pass real postApply verification");
            assertTrue(GpuDrivenCaps.areRequiredMixinsApplied(),
                    "areRequiredMixinsApplied() must be true after real Mixin + MixinExtras transform");
            assertTrue(GpuDrivenCaps.isGpuDrivenActive(),
                    "isGpuDrivenActive() must actually become true after real Mixin transform");

            // Double-check the two previously-failing hooks (N1) are woven into their real target methods
            ClassNode defaultChunkRenderer = transformedNodes.get(
                    "net.caffeinemc.mods.sodium.client.render.chunk.DefaultChunkRenderer");
            assertTrue(hasCallInMethod(defaultChunkRenderer, "prepare", "gpudriven$skipCpuOpaquePrepare"),
                    "DefaultChunkRenderer.prepare must invoke gpudriven$skipCpuOpaquePrepare");
            assertTrue(hasCallInMethod(defaultChunkRenderer, "prepare", "gpudriven$prepareHead"),
                    "DefaultChunkRenderer.prepare must invoke gpudriven$prepareHead");
            assertTrue(hasCallInMethod(defaultChunkRenderer, "prepare", "gpudriven$restoreOpaqueShouldDraw"),
                    "DefaultChunkRenderer.prepare must invoke gpudriven$restoreOpaqueShouldDraw");
            assertTrue(hasCallInMethod(defaultChunkRenderer, "render", "gpudriven$renderIndirectCountPass"),
                    "DefaultChunkRenderer.render must invoke gpudriven$renderIndirectCountPass");
            // Confirm MixinExtras @WrapOperation from DefaultChunkRendererOptMixin also coexisted cleanly!
            assertTrue(hasCallInMethod(defaultChunkRenderer, "render", "renderopt$hoistCurrentTimeMillis"),
                    "MixinExtras late @WrapOperation from DefaultChunkRendererOptMixin must coexist cleanly");

            ClassNode regionManager = transformedNodes.get(
                    "net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegionManager");
            assertTrue(hasCallInMethod(regionManager, "uploadResults", "gpudriven$handoffPendingUploadMesh"),
                    "RenderRegionManager.uploadResults must invoke gpudriven$handoffPendingUploadMesh");
            assertTrue(hasCallInMethod(regionManager, "uploadResults", "gpudriven$clearPendingUploadMesh"),
                    "RenderRegionManager.uploadResults must invoke gpudriven$clearPendingUploadMesh");

            // Confirm BuiltSectionMeshParts interface & VulkanFeatureSets / VulkanDevice hooks also applied
            ClassNode meshParts = transformedNodes.get(
                    "net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionMeshParts");
            assertTrue(meshParts.interfaces.contains("org/aurora/borealium/gpudriven/MeshBoundsAccess"),
                    "BuiltSectionMeshParts must implement MeshBoundsAccess");
            ClassNode featureSets = transformedNodes.get(
                    "com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets");
            assertTrue(hasCallInMethod(featureSets, "optionalFeatureSets", "borealium$appendShaderFloat16FeatureSet"),
                    "VulkanFeatureSets.optionalFeatureSets must append drawIndirectCount feature set");

            // Cross-subsystem Wave 4 verification on VulkanRenderPass & VulkanCommandEncoder:
            ClassNode vulkanRenderPass = transformedNodes.get(
                    "com.mojang.renderpearl.backend.vulkan.VulkanRenderPass");
            assertTrue(vulkanRenderPass.interfaces.contains("org/aurora/borealium/vk2/VulkanRenderPassTileLocalAccess"),
                    "VulkanRenderPass must implement Tile-Local OIT VulkanRenderPassTileLocalAccess");
            assertTrue(vulkanRenderPass.interfaces.contains("org/aurora/borealium/gpudriven/GpuDrivenRenderPassAccess"),
                    "VulkanRenderPass must implement GPU-driven GpuDrivenRenderPassAccess");
            assertTrue(vulkanRenderPass.interfaces.contains("org/aurora/borealium/uma2/RenderPassInvalidationBridge"),
                    "VulkanRenderPass must implement p2uma RenderPassInvalidationBridge");
            assertTrue(hasCallInMethod(vulkanRenderPass, "borealium$drawIndexedIndirectCount", "encodeDrawIndexedIndirectCount"),
                    "GPU-driven drawIndexedIndirectCount must route through NativeCommandStreamEncoder");
            assertTrue(hasCallInMethod(vulkanRenderPass, "borealium$drawIndexedIndirectCount", "vk2$flushCommandStream"),
                    "GPU-driven drawIndexedIndirectCount must flush native command stream on fallback");
            assertTrue(hasCallInMethod(vulkanRenderPass, "borealium$restoreViewportScissorAndInvalidate", "vk2$flushCommandStream"),
                    "GPU-driven restoreViewportScissorAndInvalidate must flush native command stream before raw vkCmdSetViewport/Scissor");
            assertTrue(hasCallInMethod(vulkanRenderPass, "pushDescriptors", "borealium$pushDirtyDescriptorsFastPath"),
                    "p2uma pushDescriptors fast path must weave into VulkanRenderPass.pushDescriptors");
            assertTrue(hasCallInMethodContaining(vulkanRenderPass, "borealium$pushDirtyDescriptorsFastPath", "vk2$isTileLocalOitMode"),
                    "p2uma pushDescriptors external invalidation must respect Tile-Local OIT mode");
            assertTrue(hasCallInMethodContaining(vulkanRenderPass, "borealium$elidePipelineBind", "vk2$isTileLocalOitMode"),
                    "p2uma setPipeline elision must respect Tile-Local OIT mode");

            ClassNode vulkanCommandEncoder = transformedNodes.get(
                    "com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder");
            assertTrue(vulkanCommandEncoder.interfaces.contains("org/aurora/borealium/vk2/VulkanCommandEncoderVk2Access"),
                    "VulkanCommandEncoder must implement vk2 VulkanCommandEncoderVk2Access");
            assertTrue(vulkanCommandEncoder.interfaces.contains("org/aurora/borealium/gpudriven/VulkanCommandEncoderGpuDrivenAccess"),
                    "VulkanCommandEncoder must implement GPU-driven VulkanCommandEncoderGpuDrivenAccess");
            assertTrue(hasCallInMethod(vulkanCommandEncoder, "gpudriven$suspendDynamicRendering", "vk2$flushCommandStream"),
                    "GPU-driven suspendDynamicRendering must flush native command stream before vkCmdEndRendering");
            assertTrue(hasCallInMethod(vulkanCommandEncoder, "gpudriven$resumeDynamicRendering", "vk2$flushCommandStream"),
                    "GPU-driven resumeDynamicRendering must flush native command stream before barrier/beginRendering");
            assertTrue(hasCallInMethod(vulkanCommandEncoder, "submitRenderPass", "borealium$flushCommandStreamAndTileLocalOitCompositeBeforeEndRendering"),
                    "submitRenderPass must invoke Tile-Local OIT & command-stream flush handler");
            assertTrue(hasCallInMethodContaining(vulkanCommandEncoder, "borealium$flushCommandStreamAndTileLocalOitCompositeBeforeEndRendering", "vk2$flushCommandStream"),
                    "submitRenderPass handler must flush native command stream before Tile-Local OIT composite / endRendering");
        } finally {
            BorealiumServices.featureBits = savedBits;
        }
    }

    @Test
    void allRemainingWave4TargetsTransformCleanlyTogether() throws IOException {
        BorealiumMixinPlugin.setModLoadedOverrideForTesting(
                Set.of(BorealiumMixinPlugin.SODIUM_MOD_ID, BorealiumMixinPlugin.FABRIC_FLUIDS_MOD_ID)::contains);
        IMixinTransformer transformer = bootRealMixinTransformer();
        ClassLoader cl = GpuDrivenRealMixinTransformerTest.class.getClassLoader();

        String[] wave4ExtraTargets = {
                // Shaders (RGSS + terrain SPIR-V -O)
                "com.mojang.renderpearl.frontend.shaders.GlslCompiler",
                "com.mojang.renderpearl.frontend.shaders.PipelineBuilder",
                // CPU allocations / fluid caches
                "net.fabricmc.fabric.impl.client.rendering.fluid.FluidRenderingImpl",
                "net.caffeinemc.mods.sodium.fabric.render.FluidRendererImpl",
                // Leaves / render distance (inner leaf demotion + circular RD + remesh quiescence)
                "net.caffeinemc.mods.sodium.client.render.chunk.compile.pipeline.BlockRenderer",
                "net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager",
                // Tile-Local OIT
                "com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline",
                "net.minecraft.client.renderer.feature.FeatureRenderDispatcher$PreparedFrame",
                // HUD / text (HUD text LRU + dirty-tile HUD compositor)
                "net.minecraft.client.gui.Font",
                "net.minecraft.client.gui.font.FontManager",
                "net.minecraft.client.gui.render.GuiRenderer",
                // Particles & entities (GPU-instanced particles + entity batch sorting)
                "net.minecraft.client.renderer.state.level.QuadParticleRenderState",
                "net.minecraft.client.particle.SingleQuadParticle",
                "net.minecraft.client.renderer.feature.QuadParticleFeatureRenderer",
                "net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer",
                "net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer$Group",
                // Native Vulkan / present (FFM command stream + uncapped Wayland present + async present)
                "net.minecraft.client.Minecraft",
                "com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface",
                "com.mojang.renderpearl.backend.vulkan.VulkanQueue",
                "com.mojang.renderpearl.backend.vulkan.VulkanQueue$Submission"
        };

        for (String targetName : wave4ExtraTargets) {
            byte[] original = TestFabricLauncher.readClassBytes(cl, targetName);
            assertNotNull(original, "Wave 4 target class must exist on test classpath: " + targetName);
            byte[] transformed = transformer.transformClassBytes(targetName, targetName, original);
            assertNotNull(transformed, "Transformed bytes must not be null for " + targetName);
            assertFalse(Arrays.equals(original, transformed),
                    "Wave 4 target class must be transformed cleanly by Mixin: " + targetName);
        }
    }

    @Test
    void wave9cCutoutPerSectionSplitMixinsWeaveIntoSodiumCleanly() throws IOException {
        BorealiumMixinPlugin.setModLoadedOverrideForTesting(
                Set.of(BorealiumMixinPlugin.SODIUM_MOD_ID, BorealiumMixinPlugin.FABRIC_FLUIDS_MOD_ID)::contains);
        IMixinTransformer transformer = bootRealMixinTransformer();
        ClassLoader cl = GpuDrivenRealMixinTransformerTest.class.getClassLoader();

        // 1. RenderRegion must implement CutoutSplitRegionAccess and clear/free slimCutoutBatch cleanly
        String regionName = "net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion";
        byte[] regionBytes = transformer.transformClassBytes(
                regionName, regionName, TestFabricLauncher.readClassBytes(cl, regionName));
        ClassNode regionNode = new ClassNode();
        new ClassReader(regionBytes).accept(regionNode, 0);
        assertTrue(regionNode.interfaces.contains("org/aurora/borealium/renderopt/CutoutSplitRegionAccess"),
                "RenderRegion must implement CutoutSplitRegionAccess");
        assertTrue(hasCallInMethod(regionNode, "clearAllCachedBatches", "renderopt$onClearAllCachedBatches"),
                "RenderRegion.clearAllCachedBatches must clear slimCutoutBatch");
        assertTrue(hasCallInMethod(regionNode, "clearCachedBatchFor", "renderopt$onClearCachedBatchFor"),
                "RenderRegion.clearCachedBatchFor must clear slimCutoutBatch for CUTOUT");
        assertTrue(hasCallInMethod(regionNode, "delete", "renderopt$onRegionDelete"),
                "RenderRegion.delete must free slimCutoutBatch");

        // 2. DefaultChunkRenderer must weave both prepare() hooks and fillCommandBuffer() split routing
        String rendererName = "net.caffeinemc.mods.sodium.client.render.chunk.DefaultChunkRenderer";
        byte[] rendererBytes = transformer.transformClassBytes(
                rendererName, rendererName, TestFabricLauncher.readClassBytes(cl, rendererName));
        ClassNode rendererNode = new ClassNode();
        new ClassReader(rendererBytes).accept(rendererNode, 0);
        assertTrue(hasCallInMethod(rendererNode, "prepare", "renderopt$validateCutoutSplitCache"),
                "DefaultChunkRenderer.prepare must validate cached CUTOUT split epoch before fill");
        assertTrue(hasCallInMethod(rendererNode, "prepare", "renderopt$prepareSlimCutoutBatchIfSplit"),
                "DefaultChunkRenderer.prepare must prepare secondary slimCutoutBatch");
        assertTrue(hasCallInMethod(rendererNode, "fillCommandBuffer", "wrapFillCommandBuffer"),
                "DefaultChunkRenderer.fillCommandBuffer must be wrapped by borealium$wrapFillCommandBuffer");
        assertTrue(hasCallInMethodContaining(rendererNode, "wrapFillCommandBuffer", "beginFillForCutout"),
                "borealium$wrapFillCommandBuffer must invoke CutoutSectionSplitSupport.beginFillForCutout");
        assertTrue(hasCallInMethodContaining(rendererNode, "fillCommandBuffer", "coalesceSharedIndexedDraws"),
                "DefaultChunkRenderer.fillCommandBuffer must weave borealium$coalesceSharedIndexedDraws with @Local(index=12)");
        assertTrue(hasCallInMethodContaining(rendererNode, "coalesceSharedIndexedDraws", "isSplitActiveFor"),
                "borealium$coalesceSharedIndexedDraws must route clean sections via isSplitActiveFor");

        // 3. VKIndirectDrawBatch must expose renderopt$getCommandsPtr for opt-in telemetry
        String indirectBatchName = "net.caffeinemc.mods.sodium.client.gpu.device.batch.VKIndirectDrawBatch";
        byte[] batchBytes = transformer.transformClassBytes(
                indirectBatchName, indirectBatchName, TestFabricLauncher.readClassBytes(cl, indirectBatchName));
        ClassNode batchNode = new ClassNode();
        new ClassReader(batchBytes).accept(batchNode, 0);
        assertTrue(batchNode.interfaces.contains("org/aurora/borealium/mixin/renderopt/VKIndirectDrawBatchAccessor"),
                "VKIndirectDrawBatch must implement VKIndirectDrawBatchAccessor");
        assertTrue(batchNode.methods.stream().anyMatch(m -> "renderopt$getCommandsPtr".equals(m.name)),
                "VKIndirectDrawBatch must expose renderopt$getCommandsPtr");
    }

    private static boolean hasCallInMethod(ClassNode node, String targetMethodName, String callSubstring) {
        if (node == null || node.methods == null) {
            return false;
        }
        for (MethodNode method : node.methods) {
            if (!targetMethodName.equals(method.name) || method.instructions == null) {
                continue;
            }
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof MethodInsnNode call && call.name != null && call.name.contains(callSubstring)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasCallInMethodContaining(ClassNode node, String methodNameSubstring, String callSubstring) {
        if (node == null || node.methods == null) {
            return false;
        }
        for (MethodNode method : node.methods) {
            if (method.name == null || !method.name.contains(methodNameSubstring) || method.instructions == null) {
                continue;
            }
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof MethodInsnNode call && call.name != null && call.name.contains(callSubstring)) {
                    return true;
                }
            }
        }
        return false;
    }
}
