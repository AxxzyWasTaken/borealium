package org.aurora.borealium.compat;

import org.aurora.borealium.testutil.TestFabricLauncher;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Transforms the real Minecraft, RenderPearl and Polydium 1.5.3 classes with both mods' mixins, once
 * per Polydium profile, and checks that direct-to-swapchain rendering is woven into Mode 2 and
 * absent from Mode 1.
 */
final class DirectSwapchainPolydiumTransformTest {
    private static final Path REF_JAR = Path.of(System.getProperty(
            "borealium.polydiumRefJar",
            "/tmp/borealium-ref/polydium-1.5.3+26.3.jar"));

    private static final String VK = "com.mojang.renderpearl.backend.vulkan.";

    @TempDir
    Path out;

    private final Map<String, ClassNode> classes = new HashMap<>();

    @ParameterizedTest(name = "vulkanTakeover={0} occlusionTakeover={1}")
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void profileTransformsAndVerifies(boolean mode2, boolean occlusion) throws Exception {
        assumeTrue(Files.isRegularFile(REF_JAR), "Polydium reference JAR not present");
        runChild(mode2, occlusion);
        for (String target : PolydiumTransformMain.TARGETS) {
            ClassNode node = new ClassNode();
            new ClassReader(Files.readAllBytes(out.resolve(target + ".class"))).accept(node, 0);
            classes.put(target, node);
        }

        // Polydium's present thread stays in charge in every profile.
        List<String> polydium = Files.readAllLines(out.resolve("config/applied.txt"));
        assertTrue(polydium.stream().anyMatch(m -> m.endsWith("MixinGpuSurfaceDiscard")), polydium.toString());
        assertEquals(!mode2, polydium.stream().anyMatch(m -> m.endsWith("MixinVulkanDynamicState")));

        String renderPass = VK + "VulkanRenderPass";
        String encoder = VK + "VulkanCommandEncoder";
        String surface = VK + "VulkanGpuSurface";
        String frontSurface = "com.mojang.renderpearl.frontend.FrontendGpuSurface";
        String gameRenderer = "net.minecraft.client.renderer.GameRenderer";

        // {class, method, call that has to be reachable from it inside the same class}
        String[][] hooks = {
                {"net.minecraft.client.Minecraft", "renderFrame", "DirectSwapchainFrame.begin"},
                {"net.minecraft.client.Minecraft", "renderFrame", "DirectSwapchainFrame.afterRender"},
                {gameRenderer, "render", "DirectSwapchain.onRenderStart"},
                {"net.minecraft.client.Screenshot", "takeScreenshot", "DirectSwapchainScreenshots.defer"},
                {frontSurface, "acquireNextTexture", "DirectSwapchain.ignoresSurfaceCalls"},
                {frontSurface, "configure", "DirectSwapchain.noteReconfigureSkipped"},
                {frontSurface, "isSuboptimal", "DirectSwapchain.isReconfigurePending"},
                {frontSurface, "blitFromTexture", "DirectSwapchain.releaseSurface"},
                {encoder, "createRenderPass", "VulkanCommandEncoder.vk2$prepareDirectPass"},
                {encoder, "createRenderPass", "DirectSwapchain.attachmentView"},
                {encoder, "clearColorTexture", "DirectSwapchain.attachmentImage"},
                {encoder, "clearColorAndDepthTextures", "DirectSwapchain.attachmentImage"},
                {encoder, "clearColorTextureUnsynced", "DirectSwapchain.attachmentImage"},
                {encoder, "copyTextureToBuffer", "VulkanCommandEncoder.vk2$checkMainTransferRead"},
                {encoder, "copyTextureToTexture", "VulkanCommandEncoder.vk2$checkMainTransferRead"},
                {encoder, "copyTextureToTexture", "VulkanCommandEncoder.vk2$checkMainTransferWrite"},
                {encoder, "writeToTexture", "VulkanCommandEncoder.vk2$checkMainTransferWrite"},
                {encoder, "endCommandBuffer", "DeferredClearTracker.flushAllExcept"},
                {encoder, "<init>", "AdaptiveInFlightPolicy.startupEncoderRingDepth"},
                {encoder, "submit", "AdaptiveInFlightPolicy.selectInFlightLag"},
                {"net.minecraft.client.renderer.MappableRingBuffer", "<init>", "AdaptiveInFlightPolicy.startupMappableRingBufferSlots"},
                {"net.minecraft.client.renderer.MappableRingBuffer", "rotate", "AdaptiveInFlightPolicy.startupMappableRingBufferSlots"},
                {"net.minecraft.client.renderer.MappableRingBuffer", "close", "AdaptiveInFlightPolicy.startupMappableRingBufferSlots"},
                {renderPass, "setPipeline", "VulkanRenderPass.vk2$selectDirectPipeline"},
                {renderPass, "<init>", "DirectSwapchainFlip.viewportY"},
                {renderPass, "enableScissor", "DirectSwapchainFlip.rectY"},
                {renderPass, "disableScissor", "DirectSwapchainFlip.rectY"},
                {VK + "VulkanRenderPipeline", "compile", "DirectSwapchainFlip.invertFrontFace"},
                {VK + "VulkanRenderPipeline", "compile", "SpirvScreenSpaceScanner.scan"},
                {VK + "VulkanRenderPipeline", "compile", "CommandBufferStateCache.computeSet0CompatKey"},
        };
        for (String[] hook : hooks) {
            boolean woven = reaches(hook[0], hook[1], hook[2]);
            if (mode2) {
                assertTrue(woven, "Mode 2: " + String.join(" ", hook));
            } else {
                assertFalse(woven, "Mode 1 must not contain: " + String.join(" ", hook));
            }
        }

        // The surface mixin is shared by both modes; DirectSwapchain.isConfigured() decides there.
        assertTrue(reaches(surface, "<init>", "AdaptiveInFlightPolicy.startupAcquireSemaphoreCount"));
        assertTrue(reaches(surface, "configure", "DirectSwapchain.isConfigured"));
        assertTrue(reaches(surface, "configure", "AdaptiveInFlightPolicy.updateSurfaceState"));
        assertTrue(reaches(surface, "blitFromTexture", "VulkanCommandEncoderVk2Access.vk2$finishDirectFrame"));
        assertTrue(reaches(surface, "destroySwapchain", "VK10.vkDestroyImageView"));
        assertTrue(reaches(surface, "destroySwapchain", "AdaptiveInFlightPolicy.clearSurfaceState"));
        assertTrue(reaches(surface, "close", "AdaptiveInFlightPolicy.clearSurfaceState"));

        // Polydium's captured depth matrix is mirrored exactly where it copies it for the slot.
        assertEquals(mode2, reaches(
                "org.polyfrost.polydium.client.perf.OcclusionDepth", "capture", "DirectSwapchainFlip.negateClipY"));
        assertEquals(mode2, reaches(
                "org.polyfrost.polydium.client.perf.OcclusionDepth",
                "capture",
                "DirectSwapchain.setFlippedDepthReadAllowed"));

        // Polydium's FramePath async-present override is woven in both Mode 1 and Mode 2.
        String framePath = "org.polyfrost.polydium.client.perf.FramePath";
        assertTrue(reaches(framePath, "beginFrame", "PolydiumPresentAsyncPolicy.isEnabled"));
        assertTrue(reaches(framePath, "beginFrame", "PolydiumPresentAsyncPolicy.shouldPauseAsyncPresentForBeginFrame"));
        assertTrue(reaches(framePath, "nextFrameAcquiresEarly", "PolydiumPresentAsyncPolicy.isEnabled"));
        assertTrue(reaches(framePath, "nextFrameAcquiresEarly", "PolydiumPresentAsyncPolicy.isAsyncPresentPaused"));
        assertTrue(reaches(framePath, "frameSubmitted", "PolydiumPresentAsyncPolicy.isEnabled"));
        assertTrue(reaches(
                framePath,
                "frameSubmitted$org_polyfrost_polydium",
                "PolydiumPresentAsyncPolicy.isEnabled"));

        // Wayland PresentThread synchronization hooks are woven into Window & Minecraft in both modes.
        String window = "com.mojang.blaze3d.platform.Window";
        assertTrue(reaches(window, "updateFullscreenIfChanged", "PolydiumPresentAsyncPolicy.onBeforeFullscreenTransition"));
        assertTrue(reaches(window, "setMode", "PolydiumPresentAsyncPolicy.onBeforeFullscreenTransition"));
        String minecraft = "net.minecraft.client.Minecraft";
        assertTrue(reaches(minecraft, "disconnect", "PolydiumPresentAsyncPolicy.onEnterDisconnect"));
        assertTrue(reaches(minecraft, "disconnect", "PolydiumPresentAsyncPolicy.onExitDisconnect"));
        assertTrue(reaches(minecraft, "clearClientLevel", "PolydiumPresentAsyncPolicy.onEnterDisconnect"));
        assertTrue(reaches(minecraft, "clearClientLevel", "PolydiumPresentAsyncPolicy.onExitDisconnect"));
        assertTrue(reaches(minecraft, "updateLevelInEngines", "PolydiumPresentAsyncPolicy.onLevelTeardown"));

        if (mode2) {
            assertSamplingTrapRunsBeforeTheDescriptorFastPath(renderPass);
            assertFieldInitializersWereMerged("VulkanGpuSurfaceVk2Mixin", surface);
            assertFieldInitializersWereMerged("VulkanCommandEncoderVk2Mixin", encoder);
            assertFieldInitializersWereMerged("VulkanRenderPassVk2Mixin", renderPass);
            assertFieldInitializersWereMerged("VulkanRenderPipelineVk2Mixin", VK + "VulkanRenderPipeline");
        }
    }

    /** The trap may end and restart the pass, so it has to run before any descriptor is pushed. */
    private void assertSamplingTrapRunsBeforeTheDescriptorFastPath(String renderPass) {
        List<String> calls = new ArrayList<>();
        for (MethodNode method : classes.get(renderPass).methods) {
            if (method.name.equals("pushDescriptors")) {
                calls.addAll(calls(method));
            }
        }
        int trap = -1;
        int fastPath = -1;
        for (int i = 0; i < calls.size(); i++) {
            String name = calls.get(i).substring(calls.get(i).indexOf('.') + 1);
            if (trap < 0 && reaches(renderPass, name, "VulkanCommandEncoderVk2Access.vk2$ensureSampledImageReadyInsidePass")) {
                trap = i;
            }
            if (fastPath < 0 && name.contains("borealium$pushDirtyDescriptorsFastPath")) {
                fastPath = i;
            }
        }
        assertTrue(trap >= 0, "sampling trap missing in " + calls);
        assertTrue(fastPath > trap, "trap must come first in " + calls);
    }

    /** Mixin drops field initializers without a word when it cannot place them in the constructor. */
    private void assertFieldInitializersWereMerged(String mixin, String target) throws IOException {
        ClassNode node = new ClassNode();
        new ClassReader(TestFabricLauncher.readClassBytes(
                getClass().getClassLoader(), "org.aurora.borealium.mixin.p2vk." + mixin)).accept(node, 0);
        Set<String> expected = new HashSet<>();
        for (MethodNode method : node.methods) {
            if (method.name.equals("<init>")) {
                for (AbstractInsnNode insn : method.instructions) {
                    boolean defaultValue = insn.getPrevious() != null
                            && (insn.getPrevious().getOpcode() == Opcodes.ACONST_NULL
                                    || insn.getPrevious().getOpcode() == Opcodes.ICONST_0
                                    || insn.getPrevious().getOpcode() == Opcodes.LCONST_0);
                    if (insn.getOpcode() == Opcodes.PUTFIELD && !defaultValue) {
                        expected.add(((FieldInsnNode) insn).name);
                    }
                }
            }
        }
        for (MethodNode method : classes.get(target).methods) {
            if (method.name.equals("<init>")) {
                for (AbstractInsnNode insn : method.instructions) {
                    if (insn.getOpcode() == Opcodes.PUTFIELD) {
                        expected.remove(((FieldInsnNode) insn).name);
                    }
                }
            }
        }
        assertEquals(Set.of(), expected, mixin + ": initializers missing in the merged constructor");
    }

    private void runChild(boolean mode2, boolean occlusion) throws IOException, InterruptedException {
        Path log = out.resolve("child.log");
        Process child = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx1g",
                "-cp", System.getProperty("java.class.path"),
                PolydiumTransformMain.class.getName(),
                REF_JAR.toString(), out.toString(), Boolean.toString(mode2), Boolean.toString(occlusion))
                .directory(out.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();
        try {
            assertTrue(child.waitFor(120, TimeUnit.SECONDS), "transformer process timed out");
        } finally {
            child.destroyForcibly();
        }
        String text = Files.readString(log);
        assertEquals(0, child.exitValue(), text);
        assertTrue(Files.exists(out.resolve("verified")), text);
        assertFalse(text.contains("Mixin apply") && text.contains("failed"), text);
    }

    private static List<String> calls(MethodNode method) {
        List<String> calls = new ArrayList<>();
        for (AbstractInsnNode insn : method.instructions) {
            if (insn instanceof MethodInsnNode call) {
                calls.add(call.owner.substring(call.owner.lastIndexOf('/') + 1) + "." + call.name);
            } else if (insn instanceof org.objectweb.asm.tree.InvokeDynamicInsnNode indy) {
                for (Object arg : indy.bsmArgs) {
                    if (arg instanceof org.objectweb.asm.Handle handle) {
                        calls.add(handle.getOwner().substring(handle.getOwner().lastIndexOf('/') + 1)
                                + "." + handle.getName());
                    }
                }
            }
        }
        return calls;
    }

    /** Follows calls that stay inside {@code className}, starting at every overload of {@code from}. */
    private boolean reaches(String className, String from, String wanted) {
        ClassNode node = classes.get(className);
        String simpleName = className.substring(className.lastIndexOf('.') + 1) + ".";
        Map<String, List<String>> graph = new HashMap<>();
        for (MethodNode method : node.methods) {
            graph.computeIfAbsent(method.name, name -> new ArrayList<>()).addAll(calls(method));
        }
        ArrayDeque<String> queue = new ArrayDeque<>(List.of(from));
        Set<String> seen = new HashSet<>(queue);
        while (!queue.isEmpty()) {
            for (String call : graph.getOrDefault(queue.poll(), List.of())) {
                if (call.equals(wanted)) {
                    return true;
                }
                if (call.startsWith(simpleName)) {
                    String name = call.substring(simpleName.length());
                    if (seen.add(name)) {
                        queue.add(name);
                    }
                }
            }
        }
        return false;
    }
}
