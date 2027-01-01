package org.aurora.borealium.vk2;

import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.frontend.FrontendCommandEncoder;

/**
 * Safely unwraps RenderPearl's {@link CommandEncoder} frontend wrapper to our
 * {@link VulkanCommandEncoderVk2Access} backend duck interface.
 */
public final class VulkanEncoderResolver {
    private VulkanEncoderResolver() {
    }

    public static VulkanCommandEncoderVk2Access unwrap(CommandEncoder encoder) {
        if (encoder instanceof VulkanCommandEncoderVk2Access direct) {
            return direct;
        }
        if (encoder instanceof FrontendCommandEncoder frontend) {
            CommandEncoderBackend backend = frontend.backend();
            if (backend instanceof VulkanCommandEncoderVk2Access vkBackend) {
                return vkBackend;
            }
        }
        return null;
    }

    public static VulkanCommandEncoderVk2Access unwrapBackend(CommandEncoderBackend backend) {
        if (backend instanceof VulkanCommandEncoderVk2Access vkBackend) {
            return vkBackend;
        }
        return null;
    }
}
