package org.aurora.borealium.renderopt;

import org.aurora.borealium.vk2.VulkanCoreDispatch;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.vulkan.EXTDebugUtils;
import org.lwjgl.vulkan.EXTValidationFeatures;
import org.lwjgl.vulkan.KHRDynamicRendering;
import org.lwjgl.vulkan.KHRDynamicRenderingLocalRead;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkApplicationInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkDebugUtilsMessengerCallbackDataEXT;
import org.lwjgl.vulkan.VkDebugUtilsMessengerCallbackEXT;
import org.lwjgl.vulkan.VkDebugUtilsMessengerCreateInfoEXT;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkDeviceCreateInfo;
import org.lwjgl.vulkan.VkDeviceQueueCreateInfo;
import org.lwjgl.vulkan.VkGraphicsPipelineCreateInfo;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkInstance;
import org.lwjgl.vulkan.VkInstanceCreateInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceDynamicRenderingFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceDynamicRenderingLocalReadFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceSynchronization2FeaturesKHR;
import org.lwjgl.vulkan.VkPipelineColorBlendAttachmentState;
import org.lwjgl.vulkan.VkPipelineColorBlendStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineDepthStencilStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineDynamicStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineInputAssemblyStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineMultisampleStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineRasterizationStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineRenderingCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPipelineVertexInputStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineViewportStateCreateInfo;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkQueueFamilyProperties;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkRenderingAttachmentInfo;
import org.lwjgl.vulkan.VkRenderingAttachmentLocationInfo;
import org.lwjgl.vulkan.VkRenderingInfo;
import org.lwjgl.vulkan.VkRenderingInputAttachmentIndexInfo;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkSubmitInfo;
import org.lwjgl.vulkan.VkValidationFeaturesEXT;
import org.lwjgl.vulkan.VkViewport;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end Vulkan driver &amp; Khronos Validation / Synchronization-Validation harness
 * exercising Borealium's exact Tile-Local In-Pass Wavelet OIT shaders, pipeline pNext chains,
 * non-push descriptor set, transient image usage, {@code PRE_PASS_TRANSIENT_BARRIER},
 * {@code IN_PASS_LOCAL_READ_BARRIER} ({@code BY_REGION_BIT}), and {@link VulkanCoreDispatch}
 * across 2 consecutive passes.
 *
 * <p>Runs in an isolated child JVM so {@code LD_PRELOAD} / {@code VK_ICD_FILENAMES} /
 * {@code ASAHI_SHIM_CHIP} / {@code ASAHI_MESA_DEBUG=perf} are active cleanly before Vulkan
 * loader initialization. Gracefully skipped on hosts without the local Honeykrisp no-op shim
 * or Khronos validation layer.</p>
 */
final class TileLocalOitDriverValidationTest {

    private static final Path HONEYKRISP_ICD = resolvePath(
            "BOREALIUM_HONEYKRISP_ICD",
            Path.of(System.getProperty("user.home"),
                    ".cache/aurora-builds/mesa-host/src/aurora/vulkan/aurora_devenv_icd.x86_64.json"));
    private static final Path HONEYKRISP_SHIM = resolvePath(
            "BOREALIUM_HONEYKRISP_SHIM",
            Path.of(System.getProperty("user.home"),
                    ".cache/aurora-builds/mesa-host/src/aurora/drm-shim/libasahi_noop_drm_shim.so"));
    private static final Path KHRONOS_VVL = resolvePath(
            "BOREALIUM_KHRONOS_VVL",
            Path.of("/usr/share/vulkan/explicit_layer.d/VkLayer_khronos_validation.json"));

    private static Path resolvePath(String envVar, Path defaultPath) {
        String override = System.getenv(envVar);
        return (override != null && !override.isBlank()) ? Path.of(override) : defaultPath;
    }

    private static final String ACCUMULATE_VERT_GLSL = """
            #version 450
            void main() {
                vec2 uv = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2);
                gl_Position = vec4(uv * vec2(2.0, 2.0) + vec2(-1.0, -1.0), 0.5, 1.0);
            }
            """;

    private static final String ACCUMULATE_FRAG_GLSL = """
            #version 450
            layout(location = 0) out vec4 fragColor;
            void main() {
                fragColor = vec4(0.25, 0.50, 0.75, 0.60);
            }
            """;

    @Test
    void honeykrispAgx3KeepsMergedOitPassOnChipWithZeroRefusalOrSplit() throws Exception {
        Assumptions.assumeTrue(
                Files.isRegularFile(HONEYKRISP_ICD) && Files.isRegularFile(HONEYKRISP_SHIM),
                "Local Honeykrisp ICD/shim not present");

        for (String chip : List.of("t6041", "g17p", "g16s")) {
            ChildResult res = runChildHarness(chip, false);
            assertEquals(0, res.exitCode(),
                    "Honeykrisp " + chip + " driver harness failed:\n" + res.output());
            assertTrue(res.output().contains("DRIVER_TEST_OK"),
                    "Missing DRIVER_TEST_OK marker on " + chip + ":\n" + res.output());
            assertTrue(res.output().contains("Barrier renders: kept=2 splits=0"),
                    "Expected Honeykrisp " + chip + " to keep both merged OIT passes unsplit:\n" + res.output());
            assertFalse(res.output().contains("local_read refused"),
                    "Honeykrisp " + chip + " refused on-chip local_read:\n" + res.output());
            assertFalse(res.output().contains("local_read failed"),
                    "Honeykrisp " + chip + " failed on-chip local_read:\n" + res.output());
            assertFalse(res.output().contains("local_read backend refusal"),
                    "Honeykrisp " + chip + " backend refused on-chip local_read:\n" + res.output());
            assertFalse(res.output().contains("Splitting pass"),
                    "Honeykrisp " + chip + " split merged OIT pass to DRAM:\n" + res.output());
        }
    }

    @Test
    void khronosValidationAndSyncValidationPassCleanlyAcrossTwoConsecutivePasses() throws Exception {
        Assumptions.assumeTrue(
                Files.isRegularFile(HONEYKRISP_ICD)
                        && Files.isRegularFile(HONEYKRISP_SHIM)
                        && Files.isRegularFile(KHRONOS_VVL),
                "Local Honeykrisp ICD/shim or Khronos validation layer not present");

        ChildResult res = runChildHarness("t6041", true);
        assertEquals(0, res.exitCode(),
                "Khronos Validation + Sync Validation failed:\n" + res.output());
        assertTrue(res.output().contains("DRIVER_TEST_OK"),
                "Missing DRIVER_TEST_OK marker under VVL:\n" + res.output());
        assertTrue(res.output().contains("VVL_ERRORS=0"),
                "Expected zero Khronos Validation / Sync-Validation errors:\n" + res.output());
        assertTrue(res.output().contains("Barrier renders: kept=2 splits=0"),
                "Expected Honeykrisp under VVL to keep both merged OIT passes unsplit:\n" + res.output());
        assertFalse(res.output().contains("local_read refused"),
                "Honeykrisp refused on-chip local_read under VVL:\n" + res.output());
        assertFalse(res.output().contains("local_read backend refusal"),
                "Honeykrisp backend refused on-chip local_read under VVL:\n" + res.output());
        assertFalse(res.output().contains("Splitting pass"),
                "Honeykrisp split merged OIT pass to DRAM under VVL:\n" + res.output());
    }

    private record ChildResult(int exitCode, String output) {}

    private static ChildResult runChildHarness(String chip, boolean enableValidation) throws Exception {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("java.class.path");

        List<String> cmd = new ArrayList<>();
        cmd.add(javaBin);
        cmd.add("-cp");
        cmd.add(classpath);
        cmd.add(ChildDriverRunner.class.getName());
        cmd.add(chip);
        cmd.add(Boolean.toString(enableValidation));

        Path outFile = Files.createTempFile("borealium-tile-oit-driver-", ".log");
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            pb.redirectOutput(outFile.toFile());
            Map<String, String> env = pb.environment();
            env.put("VK_ICD_FILENAMES", HONEYKRISP_ICD.toString());
            env.put("VK_DRIVER_FILES", HONEYKRISP_ICD.toString());
            env.put("LD_PRELOAD", HONEYKRISP_SHIM.toString());
            env.put("ASAHI_SHIM_CHIP", chip);
            env.put("ASAHI_MESA_DEBUG", "perf");

            Process proc = pb.start();
            boolean finished = proc.waitFor(60, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                proc.waitFor(5, TimeUnit.SECONDS);
                String partial = Files.readString(outFile, StandardCharsets.UTF_8);
                fail("Child Vulkan driver harness timed out for chip=" + chip
                        + " validation=" + enableValidation + "\n" + partial);
            }
            String output = Files.readString(outFile, StandardCharsets.UTF_8);
            return new ChildResult(proc.exitValue(), output);
        } finally {
            Files.deleteIfExists(outFile);
        }
    }

    /** Standalone child entry point invoked inside an isolated JVM with Honeykrisp shim loaded. */
    public static final class ChildDriverRunner {
        private static final int WIDTH = 64;
        private static final int HEIGHT = 64;

        private record ImageBundle(long image, long memory, long view) {}

        public static void main(String[] args) {
            String chip = args.length > 0 ? args[0] : "t6041";
            boolean enableValidation = args.length > 1 && Boolean.parseBoolean(args[1]);
            try {
                run(chip, enableValidation);
            } catch (Throwable t) {
                t.printStackTrace(System.err);
                System.exit(2);
            }
        }

        private static void run(String chip, boolean enableValidation) {
            AtomicInteger vvlErrors = new AtomicInteger(0);
            VkDebugUtilsMessengerCallbackEXT debugCallback = null;
            VkInstance instance = null;
            long debugMessenger = 0L;
            VkDevice device = null;
            long commandPool = 0L;
            long descriptorPool = 0L;
            long descriptorSetLayout = 0L;
            long accumPipelineLayout = 0L;
            long compPipelineLayout = 0L;
            long accumPipeline = 0L;
            long compPipeline = 0L;
            long sampler = 0L;
            ImageBundle mainColor = null;
            ImageBundle mainDepth = null;
            ImageBundle coeff0 = null;
            ImageBundle coeff1 = null;
            ImageBundle transientAccum = null;

            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkApplicationInfo appInfo = VkApplicationInfo.calloc(stack)
                        .sType$Default()
                        .pApplicationName(stack.UTF8("BorealiumTileLocalOitTest"))
                        .applicationVersion(VK10.VK_MAKE_VERSION(1, 0, 0))
                        .pEngineName(stack.UTF8("Borealium"))
                        .engineVersion(VK10.VK_MAKE_VERSION(1, 0, 0))
                        .apiVersion(VK12.VK_API_VERSION_1_2);

                VkInstanceCreateInfo instInfo = VkInstanceCreateInfo.calloc(stack)
                        .sType$Default()
                        .pApplicationInfo(appInfo);

                if (enableValidation) {
                    instInfo.ppEnabledLayerNames(stack.pointers(stack.UTF8("VK_LAYER_KHRONOS_validation")));
                    instInfo.ppEnabledExtensionNames(stack.pointers(
                            stack.UTF8(EXTDebugUtils.VK_EXT_DEBUG_UTILS_EXTENSION_NAME),
                            stack.UTF8(EXTValidationFeatures.VK_EXT_VALIDATION_FEATURES_EXTENSION_NAME)));

                    debugCallback = VkDebugUtilsMessengerCallbackEXT.create(
                            (severity, type, pCallbackData, pUserData) -> {
                                VkDebugUtilsMessengerCallbackDataEXT data =
                                        VkDebugUtilsMessengerCallbackDataEXT.create(pCallbackData);
                                String msg = data.pMessageString();
                                System.err.println("[VVL sev=" + severity + "] " + msg);
                                if ((severity & EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT) != 0) {
                                    vvlErrors.incrementAndGet();
                                }
                                return VK10.VK_FALSE;
                            });

                    VkDebugUtilsMessengerCreateInfoEXT dbgInfo = VkDebugUtilsMessengerCreateInfoEXT.calloc(stack)
                            .sType$Default()
                            .messageSeverity(
                                    EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT
                                            | EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_WARNING_BIT_EXT)
                            .messageType(
                                    EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT
                                            | EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT
                                            | EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_PERFORMANCE_BIT_EXT)
                            .pfnUserCallback(debugCallback);

                    VkValidationFeaturesEXT valFeatures = VkValidationFeaturesEXT.calloc(stack)
                            .sType$Default()
                            .pNext(dbgInfo.address())
                            .pEnabledValidationFeatures(stack.ints(
                                    EXTValidationFeatures.VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT));

                    instInfo.pNext(valFeatures.address());
                }

                PointerBuffer pInst = stack.mallocPointer(1);
                checkVk(VK10.vkCreateInstance(instInfo, null, pInst), "vkCreateInstance");
                instance = new VkInstance(pInst.get(0), instInfo);

                if (enableValidation && debugCallback != null) {
                    VkDebugUtilsMessengerCreateInfoEXT dbgInfo = VkDebugUtilsMessengerCreateInfoEXT.calloc(stack)
                            .sType$Default()
                            .messageSeverity(
                                    EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT
                                            | EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_WARNING_BIT_EXT)
                            .messageType(
                                    EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT
                                            | EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT
                                            | EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_PERFORMANCE_BIT_EXT)
                            .pfnUserCallback(debugCallback);
                    LongBuffer pMsg = stack.mallocLong(1);
                    checkVk(EXTDebugUtils.vkCreateDebugUtilsMessengerEXT(instance, dbgInfo, null, pMsg),
                            "vkCreateDebugUtilsMessengerEXT");
                    debugMessenger = pMsg.get(0);
                }

                // Pick physical device & graphics queue family
                IntBuffer pCount = stack.mallocInt(1);
                checkVk(VK10.vkEnumeratePhysicalDevices(instance, pCount, null), "vkEnumeratePhysicalDevices(count)");
                if (pCount.get(0) == 0) {
                    throw new IllegalStateException("No Vulkan physical devices available for chip=" + chip);
                }
                PointerBuffer pDevs = stack.mallocPointer(pCount.get(0));
                checkVk(VK10.vkEnumeratePhysicalDevices(instance, pCount, pDevs), "vkEnumeratePhysicalDevices");
                VkPhysicalDevice physDev = new VkPhysicalDevice(pDevs.get(0), instance);

                // Query features
                VkPhysicalDeviceDynamicRenderingLocalReadFeaturesKHR localReadFeat =
                        VkPhysicalDeviceDynamicRenderingLocalReadFeaturesKHR.calloc(stack).sType$Default();
                VkPhysicalDeviceDynamicRenderingFeaturesKHR dynRendFeat =
                        VkPhysicalDeviceDynamicRenderingFeaturesKHR.calloc(stack)
                                .sType$Default()
                                .pNext(localReadFeat.address());
                VkPhysicalDeviceSynchronization2FeaturesKHR sync2Feat =
                        VkPhysicalDeviceSynchronization2FeaturesKHR.calloc(stack)
                                .sType$Default()
                                .pNext(dynRendFeat.address());
                VkPhysicalDeviceFeatures2 feats2 = VkPhysicalDeviceFeatures2.calloc(stack)
                        .sType$Default()
                        .pNext(sync2Feat.address());
                VK12.vkGetPhysicalDeviceFeatures2(physDev, feats2);
                if (!localReadFeat.dynamicRenderingLocalRead()
                        || !dynRendFeat.dynamicRendering()
                        || !sync2Feat.synchronization2()) {
                    throw new IllegalStateException("Device missing required features: localRead="
                            + localReadFeat.dynamicRenderingLocalRead()
                            + " dynRend=" + dynRendFeat.dynamicRendering()
                            + " sync2=" + sync2Feat.synchronization2());
                }

                IntBuffer qCount = stack.mallocInt(1);
                VK10.vkGetPhysicalDeviceQueueFamilyProperties(physDev, qCount, null);
                VkQueueFamilyProperties.Buffer qProps = VkQueueFamilyProperties.calloc(qCount.get(0), stack);
                VK10.vkGetPhysicalDeviceQueueFamilyProperties(physDev, qCount, qProps);
                int gfxQueueFamily = -1;
                for (int i = 0; i < qCount.get(0); i++) {
                    if ((qProps.get(i).queueFlags() & VK10.VK_QUEUE_GRAPHICS_BIT) != 0) {
                        gfxQueueFamily = i;
                        break;
                    }
                }
                if (gfxQueueFamily < 0) {
                    throw new IllegalStateException("No graphics queue family");
                }

                // Create logical VkDevice enabling KHR_dynamic_rendering, KHR_synchronization2, KHR_dynamic_rendering_local_read
                VkDeviceQueueCreateInfo.Buffer qCreate = VkDeviceQueueCreateInfo.calloc(1, stack);
                qCreate.get(0)
                        .sType$Default()
                        .queueFamilyIndex(gfxQueueFamily)
                        .pQueuePriorities(stack.floats(1.0f));

                VkPhysicalDeviceDynamicRenderingLocalReadFeaturesKHR enableLocalRead =
                        VkPhysicalDeviceDynamicRenderingLocalReadFeaturesKHR.calloc(stack)
                                .sType$Default()
                                .dynamicRenderingLocalRead(true);
                VkPhysicalDeviceDynamicRenderingFeaturesKHR enableDynRend =
                        VkPhysicalDeviceDynamicRenderingFeaturesKHR.calloc(stack)
                                .sType$Default()
                                .pNext(enableLocalRead.address())
                                .dynamicRendering(true);
                VkPhysicalDeviceSynchronization2FeaturesKHR enableSync2 =
                        VkPhysicalDeviceSynchronization2FeaturesKHR.calloc(stack)
                                .sType$Default()
                                .pNext(enableDynRend.address())
                                .synchronization2(true);

                PointerBuffer exts = stack.pointers(
                        stack.UTF8(KHRDynamicRendering.VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME),
                        stack.UTF8(KHRSynchronization2.VK_KHR_SYNCHRONIZATION_2_EXTENSION_NAME),
                        stack.UTF8(KHRDynamicRenderingLocalRead.VK_KHR_DYNAMIC_RENDERING_LOCAL_READ_EXTENSION_NAME));

                VkDeviceCreateInfo devInfo = VkDeviceCreateInfo.calloc(stack)
                        .sType$Default()
                        .pNext(enableSync2.address())
                        .pQueueCreateInfos(qCreate)
                        .ppEnabledExtensionNames(exts);

                PointerBuffer pDev = stack.mallocPointer(1);
                checkVk(VK10.vkCreateDevice(physDev, devInfo, null, pDev), "vkCreateDevice");
                device = new VkDevice(pDev.get(0), physDev, devInfo);

                if (!VulkanCoreDispatch.hasDynamicRendering(device)
                        || !VulkanCoreDispatch.hasSynchronization2(device)
                        || !VulkanCoreDispatch.hasDynamicRenderingLocalRead(device)) {
                    throw new IllegalStateException("VulkanCoreDispatch missing required entry points");
                }

                PointerBuffer pQueue = stack.mallocPointer(1);
                VK10.vkGetDeviceQueue(device, gfxQueueFamily, 0, pQueue);
                VkQueue queue = new VkQueue(pQueue.get(0), device);

                VkPhysicalDeviceMemoryProperties memProps = VkPhysicalDeviceMemoryProperties.calloc(stack);
                VK10.vkGetPhysicalDeviceMemoryProperties(physDev, memProps);

                // Create images matching Borealium's exact formats & usages
                mainColor = createImage(device, memProps, VK10.VK_FORMAT_R8G8B8A8_UNORM,
                        VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
                        VK10.VK_IMAGE_ASPECT_COLOR_BIT, false);
                mainDepth = createImage(device, memProps, VK10.VK_FORMAT_D32_SFLOAT,
                        VK10.VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
                        VK10.VK_IMAGE_ASPECT_DEPTH_BIT, false);
                coeff0 = createImage(device, memProps, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                        VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
                        VK10.VK_IMAGE_ASPECT_COLOR_BIT, false);
                coeff1 = createImage(device, memProps, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                        VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
                        VK10.VK_IMAGE_ASPECT_COLOR_BIT, false);
                transientAccum = createImage(device, memProps, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                        TileLocalOitMapping.TRANSIENT_IMAGE_USAGE,
                        VK10.VK_IMAGE_ASPECT_COLOR_BIT, true);

                // Nearest-clamp sampler matching RenderPearl OIT sampler
                VkSamplerCreateInfo sampInfo = VkSamplerCreateInfo.calloc(stack)
                        .sType$Default()
                        .magFilter(VK10.VK_FILTER_NEAREST)
                        .minFilter(VK10.VK_FILTER_NEAREST)
                        .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
                        .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                        .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                        .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                        .maxLod(0.0f);
                LongBuffer pSamp = stack.mallocLong(1);
                checkVk(VK10.vkCreateSampler(device, sampInfo, null, pSamp), "vkCreateSampler");
                sampler = pSamp.get(0);

                // Non-push descriptor set layout & pool (mirrors TileLocalOitRuntime)
                VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(3, stack);
                bindings.get(0).binding(0).descriptorType(VK10.VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT)
                        .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_FRAGMENT_BIT);
                bindings.get(1).binding(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                        .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_FRAGMENT_BIT);
                bindings.get(2).binding(2).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                        .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_FRAGMENT_BIT);

                VkDescriptorSetLayoutCreateInfo dslInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                        .sType$Default().flags(0).pBindings(bindings);
                LongBuffer pDsl = stack.mallocLong(1);
                checkVk(VK10.vkCreateDescriptorSetLayout(device, dslInfo, null, pDsl), "vkCreateDescriptorSetLayout");
                descriptorSetLayout = pDsl.get(0);

                VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(2, stack);
                poolSizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT).descriptorCount(1);
                poolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(2);
                VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack)
                        .sType$Default().flags(0).maxSets(1).pPoolSizes(poolSizes);
                LongBuffer pPool = stack.mallocLong(1);
                checkVk(VK10.vkCreateDescriptorPool(device, poolInfo, null, pPool), "vkCreateDescriptorPool");
                descriptorPool = pPool.get(0);

                VkDescriptorSetAllocateInfo dsAlloc = VkDescriptorSetAllocateInfo.calloc(stack)
                        .sType$Default().descriptorPool(descriptorPool)
                        .pSetLayouts(stack.longs(descriptorSetLayout));
                LongBuffer pDs = stack.mallocLong(1);
                checkVk(VK10.vkAllocateDescriptorSets(device, dsAlloc, pDs), "vkAllocateDescriptorSets");
                long descriptorSet = pDs.get(0);

                VkDescriptorImageInfo.Buffer accumImgInfo = VkDescriptorImageInfo.calloc(1, stack);
                accumImgInfo.get(0).sampler(0L).imageView(transientAccum.view())
                        .imageLayout(TileLocalOitMapping.LAYOUT_RENDERING_LOCAL_READ);
                VkDescriptorImageInfo.Buffer c0ImgInfo = VkDescriptorImageInfo.calloc(1, stack);
                c0ImgInfo.get(0).sampler(sampler).imageView(coeff0.view())
                        .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                VkDescriptorImageInfo.Buffer c1ImgInfo = VkDescriptorImageInfo.calloc(1, stack);
                c1ImgInfo.get(0).sampler(sampler).imageView(coeff1.view())
                        .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);

                VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(3, stack);
                writes.get(0).sType$Default().dstSet(descriptorSet).dstBinding(0)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT)
                        .descriptorCount(1).pImageInfo(accumImgInfo);
                writes.get(1).sType$Default().dstSet(descriptorSet).dstBinding(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                        .descriptorCount(1).pImageInfo(c0ImgInfo);
                writes.get(2).sType$Default().dstSet(descriptorSet).dstBinding(2)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                        .descriptorCount(1).pImageInfo(c1ImgInfo);
                VK10.vkUpdateDescriptorSets(device, writes, null);

                // Pipeline layouts
                VkPipelineLayoutCreateInfo emptyPl = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default();
                LongBuffer pPl = stack.mallocLong(1);
                checkVk(VK10.vkCreatePipelineLayout(device, emptyPl, null, pPl), "vkCreatePipelineLayout(accum)");
                accumPipelineLayout = pPl.get(0);

                VkPipelineLayoutCreateInfo compPl = VkPipelineLayoutCreateInfo.calloc(stack)
                        .sType$Default().pSetLayouts(stack.longs(descriptorSetLayout));
                checkVk(VK10.vkCreatePipelineLayout(device, compPl, null, pPl), "vkCreatePipelineLayout(comp)");
                compPipelineLayout = pPl.get(0);

                // Pipelines: Sub-phase 1 (ACCUMULATE) + Sub-phase 2 (OIT_COMPOSITE_LOCAL_READ)
                accumPipeline = createPipeline(
                        device, accumPipelineLayout,
                        ACCUMULATE_VERT_GLSL, ACCUMULATE_FRAG_GLSL,
                        TileLocalOitMapping.ACCUMULATE_MAPPING, true);
                compPipeline = createPipeline(
                        device, compPipelineLayout,
                        TileLocalOitShaderSource.VERTEX_GLSL_450,
                        TileLocalOitShaderSource.FRAGMENT_GLSL_450,
                        TileLocalOitMapping.COMPOSITE_MAPPING, false);

                // Command pool & command buffer
                VkCommandPoolCreateInfo cpInfo = VkCommandPoolCreateInfo.calloc(stack)
                        .sType$Default().queueFamilyIndex(gfxQueueFamily);
                LongBuffer pCp = stack.mallocLong(1);
                checkVk(VK10.vkCreateCommandPool(device, cpInfo, null, pCp), "vkCreateCommandPool");
                commandPool = pCp.get(0);

                VkCommandBufferAllocateInfo cbAlloc = VkCommandBufferAllocateInfo.calloc(stack)
                        .sType$Default().commandPool(commandPool)
                        .level(VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1);
                PointerBuffer pCb = stack.mallocPointer(1);
                checkVk(VK10.vkAllocateCommandBuffers(device, cbAlloc, pCb), "vkAllocateCommandBuffers");
                VkCommandBuffer cb = new VkCommandBuffer(pCb.get(0), device);

                VkCommandBufferBeginInfo beginInfo = VkCommandBufferBeginInfo.calloc(stack)
                        .sType$Default().flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
                checkVk(VK10.vkBeginCommandBuffer(cb, beginInfo), "vkBeginCommandBuffer");

                // Initial transitions for persistent RenderPearl textures: UNDEFINED -> GENERAL
                VkImageMemoryBarrier2.Buffer initBarriers = VkImageMemoryBarrier2.calloc(4, stack);
                fillInitGeneralBarrier(initBarriers.get(0), mainColor.image(), VK10.VK_IMAGE_ASPECT_COLOR_BIT,
                        VK13.VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT,
                        VK13.VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT | VK13.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT);
                fillInitGeneralBarrier(initBarriers.get(1), mainDepth.image(), VK10.VK_IMAGE_ASPECT_DEPTH_BIT,
                        VK13.VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT | VK13.VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT,
                        VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
                fillInitGeneralBarrier(initBarriers.get(2), coeff0.image(), VK10.VK_IMAGE_ASPECT_COLOR_BIT,
                        VK13.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT, VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
                fillInitGeneralBarrier(initBarriers.get(3), coeff1.image(), VK10.VK_IMAGE_ASPECT_COLOR_BIT,
                        VK13.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT, VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
                VulkanCoreDispatch.cmdPipelineBarrier2(cb, VkDependencyInfo.calloc(stack)
                        .sType$Default().pImageMemoryBarriers(initBarriers));

                // Record 2 consecutive merged tile-local OIT passes to stress both
                // IN_PASS_LOCAL_READ_BARRIER (BY_REGION_BIT) and PRE_PASS_TRANSIENT_BARRIER (WAW/WAR)
                for (int pass = 0; pass < 2; pass++) {
                    if (pass > 0) {
                        // Inter-pass barrier for persistent mainColor & mainDepth (mirrors ScopedBarrierTracker)
                        VkMemoryBarrier2.Buffer interPass = VkMemoryBarrier2.calloc(1, stack);
                        interPass.get(0).sType$Default()
                                .srcStageMask(VK13.VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT
                                        | VK13.VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT)
                                .srcAccessMask(VK13.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT
                                        | VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT)
                                .dstStageMask(VK13.VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT
                                        | VK13.VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT
                                        | VK13.VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT)
                                .dstAccessMask(VK13.VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT
                                        | VK13.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT
                                        | VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT
                                        | VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
                        VulkanCoreDispatch.cmdPipelineBarrier2(cb, VkDependencyInfo.calloc(stack)
                                .sType$Default().pMemoryBarriers(interPass));
                    }

                    // Exact PRE_PASS_TRANSIENT_BARRIER for transientAccumulate: UNDEFINED -> RENDERING_LOCAL_READ_KHR
                    TileLocalOitMapping.BarrierSpec pre = TileLocalOitMapping.PRE_PASS_TRANSIENT_BARRIER;
                    VkImageMemoryBarrier2.Buffer preBarrier = VkImageMemoryBarrier2.calloc(1, stack);
                    preBarrier.get(0).sType$Default()
                            .srcStageMask(pre.srcStageMask())
                            .srcAccessMask(pre.srcAccessMask())
                            .dstStageMask(pre.dstStageMask())
                            .dstAccessMask(pre.dstAccessMask())
                            .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
                            .newLayout(TileLocalOitMapping.LAYOUT_RENDERING_LOCAL_READ)
                            .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                            .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                            .image(transientAccum.image());
                    preBarrier.get(0).subresourceRange()
                            .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                            .baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
                    VulkanCoreDispatch.cmdPipelineBarrier2(cb, VkDependencyInfo.calloc(stack)
                            .sType$Default().pImageMemoryBarriers(preBarrier));

                    // Single 2-color-attachment + depth dynamic render pass
                    VkRect2D renderArea = VkRect2D.calloc(stack);
                    renderArea.offset().set(0, 0);
                    renderArea.extent().set(WIDTH, HEIGHT);

                    VkRenderingAttachmentInfo.Buffer colorAtts = VkRenderingAttachmentInfo.calloc(2, stack);
                    colorAtts.get(0).sType$Default()
                            .imageView(mainColor.view())
                            .imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL)
                            .loadOp(VK10.VK_ATTACHMENT_LOAD_OP_LOAD)
                            .storeOp(VK10.VK_ATTACHMENT_STORE_OP_STORE);
                    colorAtts.get(1).sType$Default()
                            .imageView(transientAccum.view())
                            .imageLayout(TileLocalOitMapping.LAYOUT_RENDERING_LOCAL_READ)
                            .loadOp(VK10.VK_ATTACHMENT_LOAD_OP_CLEAR)
                            .storeOp(VK10.VK_ATTACHMENT_STORE_OP_DONT_CARE);
                    colorAtts.get(1).clearValue().color()
                            .float32(0, 0f).float32(1, 0f).float32(2, 0f).float32(3, 0f);

                    VkRenderingAttachmentInfo depthAtt = VkRenderingAttachmentInfo.calloc(stack)
                            .sType$Default()
                            .imageView(mainDepth.view())
                            .imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL)
                            .loadOp(VK10.VK_ATTACHMENT_LOAD_OP_LOAD)
                            .storeOp(VK10.VK_ATTACHMENT_STORE_OP_STORE);

                    VkRenderingInfo rendInfo = VkRenderingInfo.calloc(stack)
                            .sType$Default()
                            .renderArea(renderArea)
                            .layerCount(1)
                            .viewMask(0)
                            .pColorAttachments(colorAtts)
                            .pDepthAttachment(depthAtt);
                    VulkanCoreDispatch.cmdBeginRendering(cb, rendInfo);

                    // Viewport + scissor
                    VkViewport.Buffer vp = VkViewport.calloc(1, stack);
                    vp.get(0).x(0f).y(0f).width(WIDTH).height(HEIGHT).minDepth(0f).maxDepth(1f);
                    VK10.vkCmdSetViewport(cb, 0, vp);
                    VkRect2D.Buffer sc = VkRect2D.calloc(1, stack);
                    sc.get(0).offset().set(0, 0);
                    sc.get(0).extent().set(WIDTH, HEIGHT);
                    VK10.vkCmdSetScissor(cb, 0, sc);

                    // Sub-phase 1: ACCUMULATE
                    emitMapping(cb, stack, TileLocalOitMapping.ACCUMULATE_MAPPING);
                    VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, accumPipeline);
                    VK10.vkCmdDraw(cb, 3, 1, 0, 0);

                    // Exact IN_PASS_LOCAL_READ_BARRIER (BY_REGION_BIT)
                    TileLocalOitMapping.BarrierSpec localB = TileLocalOitMapping.IN_PASS_LOCAL_READ_BARRIER;
                    VkMemoryBarrier2.Buffer memB = VkMemoryBarrier2.calloc(1, stack);
                    memB.get(0).sType$Default()
                            .srcStageMask(localB.srcStageMask())
                            .srcAccessMask(localB.srcAccessMask())
                            .dstStageMask(localB.dstStageMask())
                            .dstAccessMask(localB.dstAccessMask());
                    VulkanCoreDispatch.cmdPipelineBarrier2(cb, VkDependencyInfo.calloc(stack)
                            .sType$Default()
                            .dependencyFlags(localB.dependencyFlags())
                            .pMemoryBarriers(memB));

                    // Sub-phase 2: OIT_COMPOSITE_LOCAL_READ
                    emitMapping(cb, stack, TileLocalOitMapping.COMPOSITE_MAPPING);
                    VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, compPipeline);
                    VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS,
                            compPipelineLayout, 0, stack.longs(descriptorSet), null);
                    VK10.vkCmdDraw(cb, 3, 1, 0, 0);

                    VulkanCoreDispatch.cmdEndRendering(cb);
                }

                checkVk(VK10.vkEndCommandBuffer(cb), "vkEndCommandBuffer");

                VkSubmitInfo submit = VkSubmitInfo.calloc(stack)
                        .sType$Default()
                        .pCommandBuffers(stack.pointers(cb));
                checkVk(VK10.vkQueueSubmit(queue, submit, 0L), "vkQueueSubmit");
                checkVk(VK10.vkQueueWaitIdle(queue), "vkQueueWaitIdle");

                System.out.println("DRIVER_TEST_OK chip=" + chip + " validation=" + enableValidation);
                System.out.println("VVL_ERRORS=" + vvlErrors.get());
            } finally {
                if (device != null) {
                    VK10.vkDeviceWaitIdle(device);
                    if (commandPool != 0L) VK10.vkDestroyCommandPool(device, commandPool, null);
                    if (accumPipeline != 0L) VK10.vkDestroyPipeline(device, accumPipeline, null);
                    if (compPipeline != 0L) VK10.vkDestroyPipeline(device, compPipeline, null);
                    if (accumPipelineLayout != 0L) VK10.vkDestroyPipelineLayout(device, accumPipelineLayout, null);
                    if (compPipelineLayout != 0L) VK10.vkDestroyPipelineLayout(device, compPipelineLayout, null);
                    if (descriptorPool != 0L) VK10.vkDestroyDescriptorPool(device, descriptorPool, null);
                    if (descriptorSetLayout != 0L) VK10.vkDestroyDescriptorSetLayout(device, descriptorSetLayout, null);
                    if (sampler != 0L) VK10.vkDestroySampler(device, sampler, null);
                    destroyImage(device, transientAccum);
                    destroyImage(device, coeff1);
                    destroyImage(device, coeff0);
                    destroyImage(device, mainDepth);
                    destroyImage(device, mainColor);
                    VK10.vkDestroyDevice(device, null);
                }
                if (instance != null) {
                    if (debugMessenger != 0L) {
                        EXTDebugUtils.vkDestroyDebugUtilsMessengerEXT(instance, debugMessenger, null);
                    }
                    VK10.vkDestroyInstance(instance, null);
                }
                if (debugCallback != null) {
                    debugCallback.free();
                }
            }

            if (enableValidation && vvlErrors.get() > 0) {
                System.exit(3);
            }
        }

        private static void fillInitGeneralBarrier(
                VkImageMemoryBarrier2 b,
                long image,
                int aspectMask,
                long dstStage,
                long dstAccess) {
            b.sType$Default()
                    .srcStageMask(VK13.VK_PIPELINE_STAGE_2_NONE)
                    .srcAccessMask(VK13.VK_ACCESS_2_NONE)
                    .dstStageMask(dstStage)
                    .dstAccessMask(dstAccess)
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
                    .newLayout(VK12.VK_IMAGE_LAYOUT_GENERAL)
                    .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .image(image);
            b.subresourceRange()
                    .aspectMask(aspectMask)
                    .baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
        }

        private static void emitMapping(
                VkCommandBuffer cb,
                MemoryStack stack,
                TileLocalOitMapping.SubphaseMapping mapping) {
            VkRenderingAttachmentLocationInfo locInfo = VkRenderingAttachmentLocationInfo.calloc(stack)
                    .sType$Default()
                    .pColorAttachmentLocations(stack.ints(mapping.locationAt(0), mapping.locationAt(1)));
            VulkanCoreDispatch.cmdSetRenderingAttachmentLocations(cb, locInfo);

            VkRenderingInputAttachmentIndexInfo idxInfo = VkRenderingInputAttachmentIndexInfo.calloc(stack)
                    .sType$Default()
                    .pColorAttachmentInputIndices(stack.ints(mapping.inputIndexAt(0), mapping.inputIndexAt(1)))
                    .pDepthInputAttachmentIndex(stack.ints(mapping.depthInputAttachmentIndex()))
                    .pStencilInputAttachmentIndex(stack.ints(mapping.stencilInputAttachmentIndex()));
            VulkanCoreDispatch.cmdSetRenderingInputAttachmentIndices(cb, idxInfo);
        }

        private static ImageBundle createImage(
                VkDevice device,
                VkPhysicalDeviceMemoryProperties memProps,
                int format,
                int usage,
                int aspectMask,
                boolean preferLazy) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkImageCreateInfo imgInfo = VkImageCreateInfo.calloc(stack)
                        .sType$Default()
                        .imageType(VK10.VK_IMAGE_TYPE_2D)
                        .format(format)
                        .mipLevels(1)
                        .arrayLayers(1)
                        .samples(VK10.VK_SAMPLE_COUNT_1_BIT)
                        .tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
                        .usage(usage)
                        .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
                        .initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
                imgInfo.extent().set(WIDTH, HEIGHT, 1);

                LongBuffer pImg = stack.mallocLong(1);
                checkVk(VK10.vkCreateImage(device, imgInfo, null, pImg), "vkCreateImage");
                long image = pImg.get(0);

                VkMemoryRequirements memReq = VkMemoryRequirements.calloc(stack);
                VK10.vkGetImageMemoryRequirements(device, image, memReq);
                int memTypeIdx = findMemoryType(memProps, memReq.memoryTypeBits(), preferLazy);

                VkMemoryAllocateInfo allocInfo = VkMemoryAllocateInfo.calloc(stack)
                        .sType$Default()
                        .allocationSize(memReq.size())
                        .memoryTypeIndex(memTypeIdx);
                LongBuffer pMem = stack.mallocLong(1);
                checkVk(VK10.vkAllocateMemory(device, allocInfo, null, pMem), "vkAllocateMemory");
                long memory = pMem.get(0);
                checkVk(VK10.vkBindImageMemory(device, image, memory, 0L), "vkBindImageMemory");

                VkImageViewCreateInfo viewInfo = VkImageViewCreateInfo.calloc(stack)
                        .sType$Default()
                        .image(image)
                        .viewType(VK10.VK_IMAGE_VIEW_TYPE_2D)
                        .format(format);
                viewInfo.components().set(
                        VK10.VK_COMPONENT_SWIZZLE_IDENTITY,
                        VK10.VK_COMPONENT_SWIZZLE_IDENTITY,
                        VK10.VK_COMPONENT_SWIZZLE_IDENTITY,
                        VK10.VK_COMPONENT_SWIZZLE_IDENTITY);
                viewInfo.subresourceRange()
                        .aspectMask(aspectMask)
                        .baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);

                LongBuffer pView = stack.mallocLong(1);
                checkVk(VK10.vkCreateImageView(device, viewInfo, null, pView), "vkCreateImageView");
                return new ImageBundle(image, memory, pView.get(0));
            }
        }

        private static int findMemoryType(
                VkPhysicalDeviceMemoryProperties memProps,
                int typeBits,
                boolean preferLazy) {
            if (preferLazy) {
                for (int i = 0; i < memProps.memoryTypeCount(); i++) {
                    if ((typeBits & (1 << i)) != 0
                            && (memProps.memoryTypes(i).propertyFlags()
                                    & VK10.VK_MEMORY_PROPERTY_LAZILY_ALLOCATED_BIT) != 0) {
                        return i;
                    }
                }
            }
            for (int i = 0; i < memProps.memoryTypeCount(); i++) {
                if ((typeBits & (1 << i)) != 0
                        && (memProps.memoryTypes(i).propertyFlags()
                                & VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0) {
                    return i;
                }
            }
            for (int i = 0; i < memProps.memoryTypeCount(); i++) {
                if ((typeBits & (1 << i)) != 0) {
                    return i;
                }
            }
            throw new IllegalStateException("No matching Vulkan memory type");
        }

        private static void destroyImage(VkDevice device, ImageBundle b) {
            if (b == null) {
                return;
            }
            if (b.view() != 0L) VK10.vkDestroyImageView(device, b.view(), null);
            if (b.image() != 0L) VK10.vkDestroyImage(device, b.image(), null);
            if (b.memory() != 0L) VK10.vkFreeMemory(device, b.memory(), null);
        }

        private static long createPipeline(
                VkDevice device,
                long layout,
                String vertGlsl,
                String fragGlsl,
                TileLocalOitMapping.SubphaseMapping mapping,
                boolean accumulatePhase) {
            byte[] vsSpv = TileLocalOitShaderSource.compileGlslToSpirv(
                    vertGlsl, Shaderc.shaderc_glsl_vertex_shader, mapping.name() + ".vert");
            byte[] fsSpv = TileLocalOitShaderSource.compileGlslToSpirv(
                    fragGlsl, Shaderc.shaderc_glsl_fragment_shader, mapping.name() + ".frag");

            long vsMod = createShaderModule(device, vsSpv);
            long fsMod = createShaderModule(device, fsSpv);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                ByteBuffer mainName = stack.UTF8("main");
                VkPipelineShaderStageCreateInfo.Buffer stages = VkPipelineShaderStageCreateInfo.calloc(2, stack);
                stages.get(0).sType$Default().stage(VK10.VK_SHADER_STAGE_VERTEX_BIT).module(vsMod).pName(mainName);
                stages.get(1).sType$Default().stage(VK10.VK_SHADER_STAGE_FRAGMENT_BIT).module(fsMod).pName(mainName);

                VkPipelineVertexInputStateCreateInfo vertexInput =
                        VkPipelineVertexInputStateCreateInfo.calloc(stack).sType$Default();
                VkPipelineInputAssemblyStateCreateInfo inputAssembly =
                        VkPipelineInputAssemblyStateCreateInfo.calloc(stack)
                                .sType$Default()
                                .topology(VK10.VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST);
                VkPipelineViewportStateCreateInfo viewportState =
                        VkPipelineViewportStateCreateInfo.calloc(stack)
                                .sType$Default().viewportCount(1).scissorCount(1);
                VkPipelineRasterizationStateCreateInfo rasterizer =
                        VkPipelineRasterizationStateCreateInfo.calloc(stack)
                                .sType$Default()
                                .polygonMode(VK10.VK_POLYGON_MODE_FILL)
                                .cullMode(VK10.VK_CULL_MODE_NONE)
                                .frontFace(VK10.VK_FRONT_FACE_COUNTER_CLOCKWISE)
                                .lineWidth(1.0f);
                VkPipelineMultisampleStateCreateInfo multisample =
                        VkPipelineMultisampleStateCreateInfo.calloc(stack)
                                .sType$Default()
                                .rasterizationSamples(VK10.VK_SAMPLE_COUNT_1_BIT);
                VkPipelineDepthStencilStateCreateInfo depthStencil =
                        VkPipelineDepthStencilStateCreateInfo.calloc(stack)
                                .sType$Default()
                                .depthTestEnable(accumulatePhase)
                                .depthWriteEnable(false)
                                .depthCompareOp(accumulatePhase
                                        ? VK10.VK_COMPARE_OP_GREATER_OR_EQUAL
                                        : VK10.VK_COMPARE_OP_ALWAYS);

                VkPipelineColorBlendAttachmentState.Buffer blendAtts =
                        VkPipelineColorBlendAttachmentState.calloc(2, stack);
                int allRgba = VK10.VK_COLOR_COMPONENT_R_BIT | VK10.VK_COLOR_COMPONENT_G_BIT
                        | VK10.VK_COLOR_COMPONENT_B_BIT | VK10.VK_COLOR_COMPONENT_A_BIT;
                // Identical attachment blend states on both slots (satisfies
                // VUID-VkPipelineColorBlendStateCreateInfo-pAttachments-00605 without independentBlend;
                // inactive slot is mapped to VK_ATTACHMENT_UNUSED via VkRenderingAttachmentLocationInfo).
                if (accumulatePhase) {
                    blendAtts.get(0).blendEnable(true)
                            .srcColorBlendFactor(VK10.VK_BLEND_FACTOR_ONE)
                            .dstColorBlendFactor(VK10.VK_BLEND_FACTOR_ONE)
                            .colorBlendOp(VK10.VK_BLEND_OP_ADD)
                            .srcAlphaBlendFactor(VK10.VK_BLEND_FACTOR_ONE)
                            .dstAlphaBlendFactor(VK10.VK_BLEND_FACTOR_ONE)
                            .alphaBlendOp(VK10.VK_BLEND_OP_ADD)
                            .colorWriteMask(allRgba);
                    blendAtts.get(1).set(blendAtts.get(0));
                } else {
                    blendAtts.get(0).blendEnable(true)
                            .srcColorBlendFactor(VK10.VK_BLEND_FACTOR_ONE)
                            .dstColorBlendFactor(VK10.VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
                            .colorBlendOp(VK10.VK_BLEND_OP_ADD)
                            .srcAlphaBlendFactor(VK10.VK_BLEND_FACTOR_ONE)
                            .dstAlphaBlendFactor(VK10.VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
                            .alphaBlendOp(VK10.VK_BLEND_OP_ADD)
                            .colorWriteMask(allRgba);
                    blendAtts.get(1).set(blendAtts.get(0));
                }

                VkPipelineColorBlendStateCreateInfo colorBlend =
                        VkPipelineColorBlendStateCreateInfo.calloc(stack)
                                .sType$Default().pAttachments(blendAtts);
                VkPipelineDynamicStateCreateInfo dynamicState =
                        VkPipelineDynamicStateCreateInfo.calloc(stack)
                                .sType$Default()
                                .pDynamicStates(stack.ints(
                                        VK10.VK_DYNAMIC_STATE_VIEWPORT,
                                        VK10.VK_DYNAMIC_STATE_SCISSOR));

                VkRenderingInputAttachmentIndexInfo idxInfo = VkRenderingInputAttachmentIndexInfo.calloc(stack)
                        .sType$Default()
                        .pColorAttachmentInputIndices(stack.ints(mapping.inputIndexAt(0), mapping.inputIndexAt(1)))
                        .pDepthInputAttachmentIndex(stack.ints(mapping.depthInputAttachmentIndex()))
                        .pStencilInputAttachmentIndex(stack.ints(mapping.stencilInputAttachmentIndex()));
                VkRenderingAttachmentLocationInfo locInfo = VkRenderingAttachmentLocationInfo.calloc(stack)
                        .sType$Default()
                        .pNext(idxInfo.address())
                        .pColorAttachmentLocations(stack.ints(mapping.locationAt(0), mapping.locationAt(1)));
                VkPipelineRenderingCreateInfo rendInfo = VkPipelineRenderingCreateInfo.calloc(stack)
                        .sType$Default()
                        .pNext(locInfo.address())
                        .viewMask(0)
                        .pColorAttachmentFormats(stack.ints(
                                VK10.VK_FORMAT_R8G8B8A8_UNORM,
                                VK10.VK_FORMAT_R16G16B16A16_SFLOAT))
                        .depthAttachmentFormat(VK10.VK_FORMAT_D32_SFLOAT)
                        .stencilAttachmentFormat(VK10.VK_FORMAT_UNDEFINED);

                VkGraphicsPipelineCreateInfo.Buffer gpci = VkGraphicsPipelineCreateInfo.calloc(1, stack);
                gpci.get(0).sType$Default()
                        .pNext(rendInfo.address())
                        .pStages(stages)
                        .pVertexInputState(vertexInput)
                        .pInputAssemblyState(inputAssembly)
                        .pViewportState(viewportState)
                        .pRasterizationState(rasterizer)
                        .pMultisampleState(multisample)
                        .pDepthStencilState(depthStencil)
                        .pColorBlendState(colorBlend)
                        .pDynamicState(dynamicState)
                        .layout(layout);

                LongBuffer pPipe = stack.mallocLong(1);
                checkVk(VK10.vkCreateGraphicsPipelines(device, 0L, gpci, null, pPipe),
                        "vkCreateGraphicsPipelines(" + mapping.name() + ")");
                return pPipe.get(0);
            } finally {
                VK10.vkDestroyShaderModule(device, fsMod, null);
                VK10.vkDestroyShaderModule(device, vsMod, null);
            }
        }

        private static long createShaderModule(VkDevice device, byte[] spirv) {
            ByteBuffer code = MemoryUtil.memAlloc(spirv.length);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                code.put(spirv).flip();
                VkShaderModuleCreateInfo info = VkShaderModuleCreateInfo.calloc(stack)
                        .sType$Default().pCode(code);
                LongBuffer pMod = stack.mallocLong(1);
                checkVk(VK10.vkCreateShaderModule(device, info, null, pMod), "vkCreateShaderModule");
                return pMod.get(0);
            } finally {
                MemoryUtil.memFree(code);
            }
        }

        private static void checkVk(int res, String op) {
            if (res != VK10.VK_SUCCESS) {
                throw new IllegalStateException(op + " failed with VkResult=" + res);
            }
        }
    }
}
