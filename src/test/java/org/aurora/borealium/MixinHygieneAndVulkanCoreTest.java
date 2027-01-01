package org.aurora.borealium;

import org.aurora.borealium.compat.BorealiumMixinPlugin;
import org.aurora.borealium.uma2.OneShotRunnable;
import org.aurora.borealium.vk2.ScopedBarrierTracker;
import org.aurora.borealium.vk2.VulkanCoreDispatch;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.FunctionProvider;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VKCapabilitiesDevice;
import org.lwjgl.vulkan.VKCapabilitiesInstance;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Permanent regression guards for:
 * <ol>
 *   <li>Sponge Mixin package hygiene: zero non-{@code @Mixin} classes, duck interfaces,
 *       or nested/anonymous helper {@code .class} files under {@code org.aurora.borealium.mixin.*},
 *       and 1:1 consistency with {@code borealium*.mixins.json}.</li>
 *   <li>Vulkan 1.2/1.3/1.4 core-first dispatch: zero unguarded {@code KHR*.vk*KHR} calls for
 *       promoted core commands anywhere in {@code src/main/java/}.</li>
 * </ol>
 */
class MixinHygieneAndVulkanCoreTest {

    private static final Path JAVA_SRC_ROOT = Path.of("src/main/java");
    private static final Path MIXIN_SRC_ROOT = JAVA_SRC_ROOT.resolve("org/aurora/borealium/mixin");
    private static final Path RESOURCES_ROOT = Path.of("src/main/resources");
    private static final Path MIXIN_CLASSES_ROOT = Path.of("build/classes/java/main/org/aurora/borealium/mixin");
    private static final Path CORE_DISPATCH_FILE =
            JAVA_SRC_ROOT.resolve("org/aurora/borealium/vk2/VulkanCoreDispatch.java");

    private static final List<String> FORBIDDEN_UNGUARDED_KHR_CALLS = List.of(
            "KHRSynchronization2.vkCmdPipelineBarrier2KHR",
            "KHRSynchronization2.vkQueueSubmit2KHR",
            "KHRDynamicRendering.vkCmdBeginRenderingKHR",
            "KHRDynamicRendering.vkCmdEndRenderingKHR",
            "KHRPushDescriptor.vkCmdPushDescriptorSetKHR",
            "KHRDrawIndirectCount.vkCmdDrawIndexedIndirectCountKHR",
            "KHRTimelineSemaphore.vkGetSemaphoreCounterValueKHR",
            "KHRTimelineSemaphore.vkWaitSemaphoresKHR",
            "KHRTimelineSemaphore.vkSignalSemaphoreKHR"
    );

    private static final Pattern MIXIN_JSON_PKG = Pattern.compile("\"package\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern MIXIN_JSON_ARRAY = Pattern.compile("\"(?:mixins|client|server)\"\\s*:\\s*\\[([^\\]]*)\\]", Pattern.DOTALL);
    private static final Pattern QUOTED_STRING = Pattern.compile("\"([^\"]+)\"");
    private static final Pattern MIXIN_REF = Pattern.compile("org\\.aurora\\.borealium\\.mixin\\.[A-Za-z0-9_$.]+");

    @Test
    void everyJavaFileInMixinPackageHasMixinAnnotationAndMatchesMixinsJson() throws IOException {
        assertTrue(Files.isDirectory(MIXIN_SRC_ROOT), "Mixin source root must exist");

        Map<String, Path> mixinSources = new HashMap<>();
        List<String> nonMixinFiles = new ArrayList<>();

        try (Stream<Path> walk = Files.walk(MIXIN_SRC_ROOT)) {
            for (Path file : walk.filter(p -> p.toString().endsWith(".java")).toList()) {
                String src = Files.readString(file);
                String rel = JAVA_SRC_ROOT.relativize(file).toString().replace('\\', '/');
                String fqcn = rel.substring(0, rel.length() - ".java".length()).replace('/', '.');
                mixinSources.put(fqcn, file);
                if (!src.contains("@Mixin(")) {
                    nonMixinFiles.add(rel);
                }
            }
        }

        assertFalse(mixinSources.isEmpty(), "Expected mixin source files under " + MIXIN_SRC_ROOT);
        assertTrue(
                nonMixinFiles.isEmpty(),
                "Non-@Mixin classes/interfaces found in mixin package (causes IllegalClassLoadError): " + nonMixinFiles
        );

        Set<String> declaredInJson = loadDeclaredMixinsFromJson();
        List<String> unlistedMixins = mixinSources.keySet().stream()
                .filter(fqcn -> !declaredInJson.contains(fqcn))
                .sorted()
                .toList();
        List<String> missingMixins = declaredInJson.stream()
                .filter(fqcn -> !mixinSources.containsKey(fqcn))
                .sorted()
                .toList();

        assertTrue(unlistedMixins.isEmpty(), "Mixin classes missing from borealium*.mixins.json: " + unlistedMixins);
        assertTrue(missingMixins.isEmpty(), "borealium*.mixins.json entries without source files: " + missingMixins);
    }

    @Test
    void zeroNestedOrAnonymousClassesCompiledInsideMixinPackage() throws IOException {
        assertTrue(Files.isDirectory(MIXIN_CLASSES_ROOT), "Compiled mixin classes directory must exist");

        Set<String> declaredInJson = loadDeclaredMixinsFromJson();
        List<String> illegalInnerClasses = new ArrayList<>();
        List<String> undeclaredClasses = new ArrayList<>();

        try (Stream<Path> walk = Files.walk(MIXIN_CLASSES_ROOT)) {
            for (Path classFile : walk.filter(p -> p.toString().endsWith(".class")).toList()) {
                String fileName = classFile.getFileName().toString();
                String rel = Path.of("build/classes/java/main").relativize(classFile).toString().replace('\\', '/');
                if (fileName.contains("$")) {
                    illegalInnerClasses.add(rel);
                    continue;
                }
                String fqcn = rel.substring(0, rel.length() - ".class".length()).replace('/', '.');
                if (!declaredInJson.contains(fqcn)) {
                    undeclaredClasses.add(fqcn);
                }
            }
        }

        assertTrue(
                illegalInnerClasses.isEmpty(),
                "Nested/anonymous .class files inside mixin package cause IllegalClassLoadError at runtime: " + illegalInnerClasses
        );
        assertTrue(
                undeclaredClasses.isEmpty(),
                "Compiled .class files inside mixin package not registered in borealium*.mixins.json: " + undeclaredClasses
        );
    }

    @Test
    void nonMixinCodeOnlyReferencesMixinAccessorInterfaces() throws IOException {
        Map<String, Boolean> isAccessorInterface = new HashMap<>();
        try (Stream<Path> walk = Files.walk(MIXIN_SRC_ROOT)) {
            for (Path file : walk.filter(p -> p.toString().endsWith(".java")).toList()) {
                String src = Files.readString(file);
                String rel = JAVA_SRC_ROOT.relativize(file).toString().replace('\\', '/');
                String fqcn = rel.substring(0, rel.length() - ".java".length()).replace('/', '.');
                boolean accessorIface = src.contains("@Mixin(")
                        && src.contains("public interface ")
                        && (src.contains("@Accessor") || src.contains("@Invoker"));
                isAccessorInterface.put(fqcn, accessorIface);
            }
        }

        List<String> illegalRefs = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(JAVA_SRC_ROOT)) {
            for (Path file : walk.filter(p -> p.toString().endsWith(".java") && !p.startsWith(MIXIN_SRC_ROOT)).toList()) {
                String src = Files.readString(file);
                Matcher m = MIXIN_REF.matcher(src);
                while (m.find()) {
                    String ref = m.group();
                    if (!Boolean.TRUE.equals(isAccessorInterface.get(ref))) {
                        illegalRefs.add(JAVA_SRC_ROOT.relativize(file) + " -> " + ref);
                    }
                }
            }
        }

        assertTrue(
                illegalRefs.isEmpty(),
                "Non-mixin code must never reference non-accessor classes in org.aurora.borealium.mixin.*: " + illegalRefs
        );
    }

    @Test
    void zeroUnguardedPromotedKhrCallsInMainSources() throws IOException {
        assertTrue(Files.isRegularFile(CORE_DISPATCH_FILE), "VulkanCoreDispatch.java must exist");

        List<String> violations = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(JAVA_SRC_ROOT)) {
            for (Path file : walk.filter(p -> p.toString().endsWith(".java")).toList()) {
                if (file.normalize().equals(CORE_DISPATCH_FILE.normalize())) {
                    continue;
                }
                String src = Files.readString(file);
                for (String forbidden : FORBIDDEN_UNGUARDED_KHR_CALLS) {
                    if (src.contains(forbidden)) {
                        violations.add(JAVA_SRC_ROOT.relativize(file) + " contains unguarded " + forbidden);
                    }
                }
            }
        }

        assertTrue(
                violations.isEmpty(),
                "Found unguarded promoted KHR Vulkan calls (must dispatch core VK12/VK13/VK14 first via VulkanCoreDispatch): "
                        + violations
        );

        // Verify VulkanCoreDispatch itself checks core pointers and calls core VK12/VK13/VK14 entry points.
        String dispatchSrc = Files.readString(CORE_DISPATCH_FILE);
        assertTrue(dispatchSrc.contains("VK13.vkCmdPipelineBarrier2("));
        assertTrue(dispatchSrc.contains("VK13.vkCmdBeginRendering("));
        assertTrue(dispatchSrc.contains("VK13.vkCmdEndRendering("));
        assertTrue(dispatchSrc.contains("VK13.vkQueueSubmit2("));
        assertTrue(dispatchSrc.contains("VK14.vkCmdPushDescriptorSet("));
        assertTrue(dispatchSrc.contains("VK12.vkCmdDrawIndexedIndirectCount("));
        assertTrue(dispatchSrc.contains("VK12.vkGetSemaphoreCounterValue("));
        assertTrue(dispatchSrc.contains("caps.vkCmdPipelineBarrier2"));
        assertTrue(dispatchSrc.contains("caps.vkCmdBeginRendering"));
        assertTrue(dispatchSrc.contains("caps.vkCmdEndRendering"));
        assertTrue(dispatchSrc.contains("caps.vkCmdPushDescriptorSet"));
        assertTrue(dispatchSrc.contains("caps.vkCmdDrawIndexedIndirectCount"));
    }

    @Test
    void vulkanCoreDispatchSelectsCoreFirstThenGuardedKhrFallback() {
        assertEquals(VulkanCoreDispatch.DispatchPath.CORE, VulkanCoreDispatch.selectPath(0x1234L, 0x5678L));
        assertEquals(VulkanCoreDispatch.DispatchPath.CORE, VulkanCoreDispatch.selectPath(0x1234L, 0L));
        assertEquals(VulkanCoreDispatch.DispatchPath.KHR, VulkanCoreDispatch.selectPath(0L, 0x5678L));
        assertEquals(VulkanCoreDispatch.DispatchPath.UNAVAILABLE, VulkanCoreDispatch.selectPath(0L, 0L));
        assertEquals(
                VulkanCoreDispatch.BarrierDispatchPath.SYNC2_CORE,
                VulkanCoreDispatch.selectBarrierPath(0x1111L, 0x2222L, 0x3333L));
        assertEquals(
                VulkanCoreDispatch.BarrierDispatchPath.SYNC2_KHR,
                VulkanCoreDispatch.selectBarrierPath(0L, 0x2222L, 0x3333L));
        assertEquals(
                VulkanCoreDispatch.BarrierDispatchPath.VK10_FALLBACK,
                VulkanCoreDispatch.selectBarrierPath(0L, 0L, 0x3333L));
        assertEquals(
                VulkanCoreDispatch.BarrierDispatchPath.UNAVAILABLE,
                VulkanCoreDispatch.selectBarrierPath(0L, 0L, 0L));
        assertFalse(VulkanCoreDispatch.hasPushDescriptorSet((VkCommandBuffer) null));
        assertFalse(VulkanCoreDispatch.hasDrawIndirectCount((VkCommandBuffer) null));
        assertFalse(VulkanCoreDispatch.hasDrawIndirectCount((VkDevice) null));
        assertFalse(VulkanCoreDispatch.hasDrawIndirectCount((VKCapabilitiesDevice) null));
        assertFalse(VulkanCoreDispatch.hasDynamicRendering((VkCommandBuffer) null));
        assertFalse(VulkanCoreDispatch.hasSynchronization2((VkCommandBuffer) null));
        assertFalse(VulkanCoreDispatch.hasSynchronization2((VkDevice) null));
        assertFalse(VulkanCoreDispatch.hasSynchronization2((VKCapabilitiesDevice) null));
        assertFalse(VulkanCoreDispatch.hasQueueSubmit2(null));
        assertFalse(VulkanCoreDispatch.hasTimelineSemaphore((VkDevice) null));
    }

    @Test
    void vulkan12OnlyCapabilitySetFallsBackCleanlyWithZeroExceptions() throws Exception {
        // Exact live RenderPearl Vulkan 1.2 device profile (no VK13, no VK14, no KHR_sync2,
        // no KHR_dynamic_rendering, no KHR_push_descriptor).
        FunctionProvider mockProvider = new FunctionProvider() {
            @Override
            public long getFunctionAddress(ByteBuffer functionName) {
                return 0x1000L;
            }
        };

        Set<String> instanceExts = Set.of(
                "Vulkan10", "Vulkan11", "Vulkan12",
                "VK_KHR_surface", "VK_KHR_wayland_surface", "VK_EXT_debug_utils");
        Constructor<VKCapabilitiesInstance> instCtor = VKCapabilitiesInstance.class.getDeclaredConstructor(
                FunctionProvider.class, int.class, Set.class, Set.class);
        instCtor.setAccessible(true);
        VKCapabilitiesInstance instCaps = instCtor.newInstance(
                mockProvider, VK12.VK_API_VERSION_1_2, instanceExts, Set.of());

        Set<String> deviceExts = Set.of(
                "Vulkan10", "Vulkan11", "Vulkan12",
                "VK_EXT_calibrated_timestamps",
                "VK_EXT_subgroup_size_control",
                "VK_EXT_multi_draw",
                "VK_EXT_mesh_shader",
                "VK_EXT_vertex_attribute_divisor",
                "VK_KHR_swapchain");
        Constructor<VKCapabilitiesDevice> devCtor = VKCapabilitiesDevice.class.getDeclaredConstructor(
                FunctionProvider.class, VKCapabilitiesInstance.class, int.class, Set.class);
        devCtor.setAccessible(true);
        VKCapabilitiesDevice caps = devCtor.newInstance(
                mockProvider, instCaps, VK12.VK_API_VERSION_1_2, deviceExts);

        assertTrue(caps.Vulkan12);
        assertFalse(caps.Vulkan13);
        assertFalse(caps.Vulkan14);
        assertFalse(caps.VK_KHR_synchronization2);
        assertFalse(caps.VK_KHR_dynamic_rendering);
        assertFalse(caps.VK_KHR_push_descriptor);

        assertNotEquals(0L, caps.vkCmdPipelineBarrier);
        assertEquals(0L, caps.vkCmdPipelineBarrier2);
        assertEquals(0L, caps.vkCmdPipelineBarrier2KHR);
        assertEquals(
                VulkanCoreDispatch.BarrierDispatchPath.VK10_FALLBACK,
                VulkanCoreDispatch.selectBarrierPath(
                        caps.vkCmdPipelineBarrier2, caps.vkCmdPipelineBarrier2KHR, caps.vkCmdPipelineBarrier));
        assertEquals(
                VulkanCoreDispatch.BarrierDispatchPath.VK10_FALLBACK,
                VulkanCoreDispatch.selectBarrierPath(
                        caps.vkQueueSubmit2, caps.vkQueueSubmit2KHR, caps.vkQueueSubmit));

        assertFalse(VulkanCoreDispatch.hasDynamicRendering(caps));
        assertFalse(VulkanCoreDispatch.hasSynchronization2(caps));
        assertFalse(VulkanCoreDispatch.hasPushDescriptorSet(caps));
        assertTrue(VulkanCoreDispatch.hasDrawIndirectCount(caps));
        assertTrue(VulkanCoreDispatch.hasTimelineSemaphore(caps));

        // Verify null / unavailable dispatch paths never throw IllegalStateException.
        assertDoesNotThrow(() -> VulkanCoreDispatch.cmdPipelineBarrier2(null, null));
        assertDoesNotThrow(() -> VulkanCoreDispatch.cmdBeginRendering(null, null));
        assertDoesNotThrow(() -> VulkanCoreDispatch.cmdEndRendering(null));
        assertDoesNotThrow(() -> VulkanCoreDispatch.cmdPushDescriptorSet(null, 0, 0L, 0, null));
        assertDoesNotThrow(() -> VulkanCoreDispatch.cmdDrawIndexedIndirectCount(null, 0L, 0L, 0L, 0L, 0, 20));
        assertEquals(VK10.VK_ERROR_INITIALIZATION_FAILED, VulkanCoreDispatch.queueSubmit2(null, null, 0L));
        assertEquals(VK10.VK_ERROR_INITIALIZATION_FAILED, VulkanCoreDispatch.getSemaphoreCounterValue(null, 0L, null));
        assertEquals(VK10.VK_ERROR_INITIALIZATION_FAILED, VulkanCoreDispatch.waitSemaphores(null, null, 0L));
        assertEquals(VK10.VK_ERROR_INITIALIZATION_FAILED, VulkanCoreDispatch.signalSemaphore(null, null));

        // Also verify Sync2 -> VK10 stage/access mask translation covers every ScopedBarrierTracker flag.
        assertEquals(VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VulkanCoreDispatch.translateStageMask2To1(0L, true));
        assertEquals(VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, VulkanCoreDispatch.translateStageMask2To1(0L, false));
        assertEquals(
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VulkanCoreDispatch.translateStageMask2To1(ScopedBarrierTracker.STAGE_COPY, true));
        assertEquals(
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VulkanCoreDispatch.translateStageMask2To1(ScopedBarrierTracker.STAGE_BLIT, false));
        assertEquals(
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VulkanCoreDispatch.translateStageMask2To1(ScopedBarrierTracker.STAGE_CLEAR, false));
        assertEquals(
                VK10.VK_PIPELINE_STAGE_VERTEX_INPUT_BIT,
                VulkanCoreDispatch.translateStageMask2To1(
                        ScopedBarrierTracker.STAGE_INDEX_INPUT | ScopedBarrierTracker.STAGE_VERTEX_ATTRIBUTE_INPUT,
                        false));
        assertEquals(
                (int) ScopedBarrierTracker.STAGE_MESH_SHADER_EXT,
                VulkanCoreDispatch.translateStageMask2To1(ScopedBarrierTracker.STAGE_MESH_SHADER_EXT, false));
        assertEquals(
                VK10.VK_ACCESS_SHADER_READ_BIT,
                VulkanCoreDispatch.translateAccessMask2To1(
                        ScopedBarrierTracker.ACCESS_SHADER_SAMPLED_READ | ScopedBarrierTracker.ACCESS_SHADER_STORAGE_READ));
        assertEquals(0, VulkanCoreDispatch.translateAccessMask2To1(ScopedBarrierTracker.ACCESS_NONE));
    }

    @Test
    void mixinPluginSkipsSingleQuadParticleOnlyWhenSgvulkaniteLoaded() throws IOException {
        String singleQuadName = "org.aurora.borealium.mixin.p2uma.SingleQuadParticleMixin";
        String otherMixinName = "org.aurora.borealium.mixin.p2uma.RenderTypeFeatureRendererMixin";

        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(singleQuadName, "sgvulkanite"::equals));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(singleQuadName, id -> false));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(otherMixinName, "sgvulkanite"::equals));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(otherMixinName, id -> false));

        String json = Files.readString(RESOURCES_ROOT.resolve("borealium.mixins.json"));
        assertTrue(
                json.contains("\"plugin\": \"org.aurora.borealium.compat.BorealiumMixinPlugin\""),
                "borealium.mixins.json must register BorealiumMixinPlugin");
        assertFalse(json.contains("SubmitNodeCollectionMixin"), "Unsafe PoseCopyPool mixin must stay removed");
        assertFalse(json.contains("PreparedFramePosePoolMixin"), "Unsafe PoseCopyPool mixin must stay removed");
        assertFalse(json.contains("UmaArenaAggregatorMixin"), "UMA Layer 2 arena quarantine mixins must stay removed");
        assertFalse(json.contains("BufferSegmentInvoker"), "UMA Layer 2 arena quarantine mixins must stay removed");
        assertFalse(json.contains("BufferArenaQuarantineMixin"), "UMA Layer 2 arena quarantine mixins must stay removed");
        assertFalse(json.contains("DefragmentingBufferArenaQuarantineMixin"), "UMA Layer 2 arena quarantine mixins must stay removed");
        assertFalse(json.contains("SharedBufferArenaQuarantineMixin"), "UMA Layer 2 arena quarantine mixins must stay removed");
        assertFalse(json.contains("SingleOwnerBufferArenaQuarantineMixin"), "UMA Layer 2 arena quarantine mixins must stay removed");
        assertFalse(json.contains("GameRendererPostEffectMixin"), "Dead GameRendererPostEffectMixin must stay removed");
        assertFalse(json.contains("TraversableTreeTightAabbMixin"), "Dead TraversableTreeTightAabbMixin must stay removed");

        // Every borealium*.mixins.json file must register BorealiumMixinPlugin so Polydium/OneClient
        // stand-downs apply uniformly across t1..t10 and Phase 2 configs.
        try (Stream<Path> files = Files.list(RESOURCES_ROOT)) {
            for (Path jsonFile : files.filter(p -> p.getFileName().toString().endsWith(".mixins.json")).toList()) {
                String content = Files.readString(jsonFile);
                assertTrue(
                        content.contains("\"plugin\": \"org.aurora.borealium.compat.BorealiumMixinPlugin\""),
                        jsonFile.getFileName() + " must register BorealiumMixinPlugin");
            }
        }
        String t2Json = Files.readString(RESOURCES_ROOT.resolve("borealium.t2.mixins.json"));
        assertTrue(t2Json.contains("\"mixinextras\""), "borealium.t2.mixins.json must declare mixinextras minVersion");
    }

    @Test
    void mixinPluginStandsDownConflictingRenderPearlVulkanMixinsWhenPolydiumLoaded() {
        List<String> unconditionallyCut = List.of(
                "org.aurora.borealium.mixin.p2uma.SDLEventHandlerMixin",
                "org.aurora.borealium.mixin.p2vk.GameRendererGuiDepthMixin",
                "org.aurora.borealium.mixin.p2vk.GuiRendererDepthMixin",
                "org.aurora.borealium.mixin.t6.VulkanCommandEncoderMixin",
                "org.aurora.borealium.mixin.t6.VulkanDeviceMixin",
                "org.aurora.borealium.mixin.t6.LevelRendererMixin",
                "org.aurora.borealium.mixin.t6.DefaultChunkRendererMixin"
        );
        List<String> mustSkipUnderPolydiumOnly = List.of(
                // Remaining p2vk.* mixins
                "org.aurora.borealium.mixin.p2vk.DrawBackendMixin",
                "org.aurora.borealium.mixin.p2vk.FrontendGpuSurfaceDirectMixin",
                "org.aurora.borealium.mixin.p2vk.GameRendererDirectSwapchainMixin",
                "org.aurora.borealium.mixin.p2vk.GuiRendererDrawVk2Mixin",
                "org.aurora.borealium.mixin.p2vk.GuiRenderStateBlurAccessor",
                "org.aurora.borealium.mixin.p2vk.LevelRendererHiZFlushMixin",
                "org.aurora.borealium.mixin.p2vk.MappableRingBufferVk2Mixin",
                "org.aurora.borealium.mixin.p2vk.MinecraftDirectSwapchainMixin",
                "org.aurora.borealium.mixin.p2vk.MinecraftPresentOrderMixin",
                "org.aurora.borealium.mixin.p2vk.ScreenshotDirectSwapchainMixin",
                "org.aurora.borealium.mixin.p2vk.VulkanCommandEncoderVk2Mixin",
                "org.aurora.borealium.mixin.p2vk.VulkanDeviceVk2Mixin",
                "org.aurora.borealium.mixin.p2vk.VulkanGpuBufferDirectVk2Mixin",
                "org.aurora.borealium.mixin.p2vk.VulkanGpuSurfaceVk2Mixin",
                "org.aurora.borealium.mixin.p2vk.VulkanQueueVk2Mixin",
                "org.aurora.borealium.mixin.p2vk.VulkanQueueSubmissionVk2Mixin",
                "org.aurora.borealium.mixin.p2vk.VulkanSubmissionFrontVk2Mixin",
                "org.aurora.borealium.mixin.p2vk.VulkanRenderPassVk2Mixin",
                "org.aurora.borealium.mixin.p2vk.VulkanRenderPipelineVk2Mixin",
                "org.aurora.borealium.mixin.p2vk.VulkanTransientMemoryVk2Mixin",
                // Remaining 7 active p2uma.* mixins
                "org.aurora.borealium.mixin.p2uma.VulkanGpuBufferDirectMixin",
                "org.aurora.borealium.mixin.p2uma.StagedVertexBufferMixin",
                "org.aurora.borealium.mixin.p2uma.FrontendRenderPassMixin",
                "org.aurora.borealium.mixin.p2uma.VulkanRenderPassMixin",
                "org.aurora.borealium.mixin.p2uma.RenderTypeFeatureRendererMixin",
                "org.aurora.borealium.mixin.p2uma.SingleQuadParticleMixin",
                "org.aurora.borealium.mixin.p2uma.GlyphRenderStateMixin",
                // Colliding p2sched, p2hiz, t4, t7, t8 mixins
                "org.aurora.borealium.mixin.p2sched.ClonedChunkSectionCacheMixin",
                "org.aurora.borealium.mixin.p2hiz.DefaultChunkRendererP2HiZMixin",
                "org.aurora.borealium.mixin.t4.MappedStagingBufferMixin",
                "org.aurora.borealium.mixin.t7.VKIndirectContextMixin",
                "org.aurora.borealium.mixin.t8.QuadParticleGroupMixin",
                "org.aurora.borealium.mixin.t8.EntityRendererMixin",
                "org.aurora.borealium.mixin.t8.BlockEntityRenderDispatcherMixin"
        );
        List<String> mustKeepUnderPolydium = List.of(
                "org.aurora.borealium.mixin.p2shader.VulkanFeatureSetsMixin",
                "org.aurora.borealium.mixin.p2shader.VulkanDeviceShader2Mixin",
                "org.aurora.borealium.mixin.p2shader.PipelineBuilderShader2Mixin",
                "org.aurora.borealium.mixin.p2shader.GlslCompilerMixin",
                "org.aurora.borealium.mixin.p2sched.ChunkBuilderClusterMixin",
                "org.aurora.borealium.mixin.p2sched.NativeBufferLockFreeMixin",
                "org.aurora.borealium.mixin.p2uma.StagedVertexBufferDrawAccessor",
                "org.aurora.borealium.mixin.p2uma.WaylandWindowContentTypeMixin",
                "org.aurora.borealium.mixin.t2.ShaderChunkRendererMixin",
                "org.aurora.borealium.mixin.t7.DefaultChunkRendererMixin",
                "org.aurora.borealium.mixin.t8.RenderSectionManagerMixin"
        );
        List<String> p2SchedSodiumHardeningMixins = List.of(
                "org.aurora.borealium.mixin.p2sched.NativeBufferReferenceMixin",
                "org.aurora.borealium.mixin.p2sched.VKIndirectDrawBatchDeleteMixin",
                "org.aurora.borealium.mixin.p2sched.VKMultiDrawBatchDeleteMixin"
        );
        List<String> renderOptVanillaMixins = List.of(
                "org.aurora.borealium.mixin.renderopt.CloudRendererOitMixin",
                "org.aurora.borealium.mixin.renderopt.GameRendererGuiDepthOptMixin",
                "org.aurora.borealium.mixin.renderopt.GuiRendererDepthOptMixin",
                "org.aurora.borealium.mixin.renderopt.GuiRendererDrawAccessMixin",
                "org.aurora.borealium.mixin.renderopt.LevelRendererDeferredSkyMixin",
                "org.aurora.borealium.mixin.renderopt.LevelRendererOitOptMixin",
                "org.aurora.borealium.mixin.renderopt.PreparedFrameOitMixin",
                "org.aurora.borealium.mixin.renderopt.SkyRendererDeferredMixin"
        );
        List<String> renderOptSodiumMixins = List.of(
                "org.aurora.borealium.mixin.renderopt.DefaultChunkRendererOptMixin",
                "org.aurora.borealium.mixin.renderopt.RenderSectionManagerOptMixin",
                "org.aurora.borealium.mixin.renderopt.SodiumChunkSectionOitMixin",
                "org.aurora.borealium.mixin.renderopt.SodiumWorldRendererOptMixin",
                "org.aurora.borealium.mixin.renderopt.VKIndirectDrawBatchAccessor",
                "org.aurora.borealium.mixin.renderopt.VKMultiDrawBatchAccessor"
        );

        for (String mixin : unconditionallyCut) {
            assertFalse(
                    BorealiumMixinPlugin.shouldApplyMixin(mixin, "polydium"::equals),
                    "Unconditionally cut mixin must stay disabled under polydium: " + mixin);
            assertFalse(
                    BorealiumMixinPlugin.shouldApplyMixin(mixin, id -> false),
                    "Unconditionally cut mixin must stay disabled standalone: " + mixin);
        }

        for (String mixin : mustSkipUnderPolydiumOnly) {
            assertFalse(
                    BorealiumMixinPlugin.shouldApplyMixin(mixin, "polydium"::equals),
                    "Conflicting mixin must stand down when polydium is loaded: " + mixin);
            assertTrue(
                    BorealiumMixinPlugin.shouldApplyMixin(mixin, id -> false),
                    "Standalone mixin must stay active when polydium is absent: " + mixin);
        }

        for (String mixin : mustKeepUnderPolydium) {
            assertTrue(
                    BorealiumMixinPlugin.shouldApplyMixin(mixin, "polydium"::equals),
                    "Non-conflicting Borealium mixin must stay active alongside polydium: " + mixin);
        }

        // Lane C renderopt.* verification: 6 vanilla MC mixins work everywhere; 4 Sodium mixins gate on sodium
        Set<String> sodiumOnly = Set.of("sodium");
        Set<String> polydiumAndSodium = Set.of("polydium", "sodium");
        for (String mixin : renderOptVanillaMixins) {
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, id -> false),
                    "Vanilla renderopt mixin must apply without sodium/polydium: " + mixin);
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, sodiumOnly::contains),
                    "Vanilla renderopt mixin must apply standalone: " + mixin);
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, polydiumAndSodium::contains),
                    "Vanilla renderopt mixin must apply alongside polydium: " + mixin);
        }
        for (String mixin : p2SchedSodiumHardeningMixins) {
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, id -> false),
                    "Sodium p2sched hardening mixin must gate off when sodium is absent: " + mixin);
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, "polydium"::equals),
                    "Sodium p2sched hardening mixin must gate off when sodium is absent even with polydium: " + mixin);
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, sodiumOnly::contains),
                    "Sodium p2sched hardening mixin must apply standalone when sodium is present: " + mixin);
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, polydiumAndSodium::contains),
                    "Sodium p2sched hardening mixin must apply on OneClient (polydium + sodium): " + mixin);
        }
        for (String mixin : renderOptSodiumMixins) {
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, id -> false),
                    "Sodium renderopt mixin must gate off when sodium is absent: " + mixin);
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, "polydium"::equals),
                    "Sodium renderopt mixin must gate off when sodium is absent even with polydium: " + mixin);
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, sodiumOnly::contains),
                    "Sodium renderopt mixin must apply standalone when sodium is present: " + mixin);
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, polydiumAndSodium::contains),
                    "Sodium renderopt mixin must apply on OneClient (polydium + sodium): " + mixin);
        }

        // Individual OneClient mod stand-downs (even without polydium)
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.p2uma.SDLEventHandlerMixin", "ixeris"::equals));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.p2uma.SingleQuadParticleMixin", "particle_core"::equals));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.t8.QuadParticleGroupMixin", "particle_core"::equals));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.p2uma.RenderTypeFeatureRendererMixin", "immediatelyfast"::equals));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.p2uma.RenderTypeFeatureRendererMixin", "blindspot"::equals));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.p2vk.GameRendererGuiDepthMixin", "blur"::equals));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.p2vk.GuiRendererDepthMixin", "polyblur"::equals));

        // Combined OneClient pack (sodium + polydium + sgvulkanite + ixeris + immediatelyfast + particle_core)
        Set<String> oneClient = Set.of("sodium", "polydium", "sgvulkanite", "ixeris", "immediatelyfast", "particle_core");
        for (String mixin : unconditionallyCut) {
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, oneClient::contains));
        }
        for (String mixin : mustSkipUnderPolydiumOnly) {
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, oneClient::contains));
        }
        for (String mixin : mustKeepUnderPolydium) {
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, oneClient::contains));
        }
        for (String mixin : renderOptVanillaMixins) {
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, oneClient::contains));
        }
        for (String mixin : p2SchedSodiumHardeningMixins) {
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, oneClient::contains));
        }
        for (String mixin : renderOptSodiumMixins) {
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, oneClient::contains));
        }
    }

    @Test
    void renderPassFastPathUsesGeneralLayoutAndLegacySync2GatesAreEnforced() throws IOException {
        // RenderPearl keeps all Vulkan textures in VK_IMAGE_LAYOUT_GENERAL; pushing
        // VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL violates the image layout contract.
        String renderPassMixinSrc = Files.readString(
                MIXIN_SRC_ROOT.resolve("p2uma/VulkanRenderPassMixin.java"));
        assertTrue(
                renderPassMixinSrc.contains("VK10.VK_IMAGE_LAYOUT_GENERAL"),
                "VulkanRenderPassMixin push-descriptor fast path must use VK_IMAGE_LAYOUT_GENERAL");
        assertFalse(
                renderPassMixinSrc.contains("VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL"),
                "VulkanRenderPassMixin must not hardcode VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL");

        // Legacy Vulkan 1.2 devices without Sync2/dynamic rendering must never skip
        // RenderPearl memoryBarriers or inject 64-bit STAGE_BLIT into legacy submit/barrier hooks.
        String encoderMixinSrc = Files.readString(
                MIXIN_SRC_ROOT.resolve("p2vk/VulkanCommandEncoderVk2Mixin.java"));
        assertTrue(encoderMixinSrc.contains("vk2$canUseScopedBarriers()"));
        assertTrue(encoderMixinSrc.contains("VulkanCoreDispatch.hasSynchronization2("));
        assertTrue(encoderMixinSrc.contains("VulkanCoreDispatch.hasDynamicRendering("));

        String surfaceMixinSrc = Files.readString(
                MIXIN_SRC_ROOT.resolve("p2vk/VulkanGpuSurfaceVk2Mixin.java"));
        assertTrue(surfaceMixinSrc.contains("vk2$canUseSync2ScopedBarriers()"));
        assertTrue(surfaceMixinSrc.contains("VulkanCoreDispatch.hasSynchronization2("));
        assertTrue(surfaceMixinSrc.contains("VulkanCoreDispatch.hasDynamicRendering("));
    }

    @Test
    void oneShotRunnableExecutesDelegateExactlyOnce() {
        AtomicInteger count = new AtomicInteger();
        OneShotRunnable runnable = new OneShotRunnable(count::incrementAndGet);
        runnable.run();
        runnable.run();
        runnable.run();
        assertEquals(1, count.get());
    }

    private static Set<String> loadDeclaredMixinsFromJson() throws IOException {
        Set<String> declared = new HashSet<>();
        try (Stream<Path> files = Files.list(RESOURCES_ROOT)) {
            for (Path jsonFile : files.filter(p -> p.getFileName().toString().endsWith(".mixins.json")).toList()) {
                String json = Files.readString(jsonFile);
                Matcher pkgMatcher = MIXIN_JSON_PKG.matcher(json);
                assertTrue(pkgMatcher.find(), "Missing package field in " + jsonFile);
                String pkg = pkgMatcher.group(1);

                Matcher arrMatcher = MIXIN_JSON_ARRAY.matcher(json);
                while (arrMatcher.find()) {
                    Matcher entryMatcher = QUOTED_STRING.matcher(arrMatcher.group(1));
                    while (entryMatcher.find()) {
                        declared.add(pkg + "." + entryMatcher.group(1));
                    }
                }
            }
        }
        return declared;
    }
}
