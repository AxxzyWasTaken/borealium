package org.aurora.borealium.vk2;

import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;

/**
 * Reflection bridge for package-private {@code VulkanQueue$Submission$SubmitStage} so
 * {@code VulkanSubmissionFrontVk2Mixin} can prepend a lazily allocated transient staging command
 * buffer at stage 0 without touching package-private RenderPearl types directly from mixin code.
 */
public final class VulkanSubmissionFrontHelper {
    private static final String SUBMIT_STAGE_CLASS =
            "com.mojang.renderpearl.backend.vulkan.VulkanQueue$Submission$SubmitStage";

    private static final Constructor<?> STAGE_CTOR;
    private static final Method WAITS_METHOD;
    private static final Method COMMAND_BUFFERS_METHOD;

    static {
        Constructor<?> ctor = null;
        Method waits = null;
        Method cbs = null;
        try {
            Class<?> stageCls = Class.forName(SUBMIT_STAGE_CLASS);
            ctor = stageCls.getDeclaredConstructor();
            ctor.setAccessible(true);
            waits = stageCls.getDeclaredMethod("waits");
            waits.setAccessible(true);
            cbs = stageCls.getDeclaredMethod("commandBuffers");
            cbs.setAccessible(true);
        } catch (Throwable ignored) {
            ctor = null;
            waits = null;
            cbs = null;
        }
        STAGE_CTOR = ctor;
        WAITS_METHOD = waits;
        COMMAND_BUFFERS_METHOD = cbs;
    }

    private VulkanSubmissionFrontHelper() {
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public static boolean prependToStages(ReferenceArrayList stages, VkCommandBuffer cb) {
        if (stages == null || cb == null || STAGE_CTOR == null || WAITS_METHOD == null || COMMAND_BUFFERS_METHOD == null) {
            return false;
        }
        try {
            if (stages.isEmpty()) {
                Object stage = STAGE_CTOR.newInstance();
                List<VkCommandBuffer> cbs = (List<VkCommandBuffer>) COMMAND_BUFFERS_METHOD.invoke(stage);
                cbs.add(cb);
                stages.add(stage);
                return true;
            }
            Object stage0 = stages.get(0);
            List<?> waits = (List<?>) WAITS_METHOD.invoke(stage0);
            if (waits == null || waits.isEmpty()) {
                List<VkCommandBuffer> cbs = (List<VkCommandBuffer>) COMMAND_BUFFERS_METHOD.invoke(stage0);
                cbs.add(0, cb);
                return true;
            }
            Object frontStage = STAGE_CTOR.newInstance();
            List<VkCommandBuffer> frontCbs = (List<VkCommandBuffer>) COMMAND_BUFFERS_METHOD.invoke(frontStage);
            frontCbs.add(cb);
            stages.add(0, frontStage);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
