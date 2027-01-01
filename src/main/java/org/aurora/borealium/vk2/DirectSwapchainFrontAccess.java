package org.aurora.borealium.vk2;

import com.mojang.renderpearl.backend.api.GpuSurfaceBackend;

/** Implemented by {@code FrontendGpuSurface} to reach the Vulkan surface behind it. */
public interface DirectSwapchainFrontAccess {
    GpuSurfaceBackend vk2$backend();
}
