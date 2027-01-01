package org.aurora.borealium.uma;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.api.device.DeviceLimits;
import com.mojang.renderpearl.api.device.DeviceType;
import com.mojang.renderpearl.api.device.GpuDevice;
import org.aurora.borealium.api.BorealiumMetrics;

import java.util.Locale;

/**
 * Detects Apple Silicon Unified Memory Architecture (UMA) / Honeykrisp hosts from both
 * native OS/device-tree probes and RenderPearl's {@link DeviceInfo}.
 */
public final class UmaDetector {
    private static volatile Boolean cachedDeviceUma;
    private static volatile Boolean cachedHostUma;

    private UmaDetector() {}

    /**
     * Populates {@link BorealiumMetrics#activeGpuName()} from RenderPearl's active {@link GpuDevice}
     * once the render device is initialized. Safe no-op in headless/unit-test JVMs.
     */
    public static void refreshActiveGpuName() {
        String current = BorealiumMetrics.INSTANCE.activeGpuName();
        if (current != null && !current.isBlank() && !"detecting".equalsIgnoreCase(current)) {
            return;
        }
        try {
            GpuDevice device = RenderSystem.tryGetDevice();
            if (device != null) {
                DeviceInfo info = device.getDeviceInfo();
                if (info != null && info.name() != null && !info.name().isBlank()) {
                    BorealiumMetrics.INSTANCE.setActiveGpuName(info.name());
                }
            }
        } catch (Throwable ignored) {
            // RenderSystem not initialized yet or headless test JVM.
        }
    }

    public static boolean isCurrentDeviceUma() {
        Boolean cached = cachedDeviceUma;
        if (cached != null) {
            return cached;
        }
        int hostFlags = UmaNative.detectUmaHostFlags();
        try {
            GpuDevice device = RenderSystem.tryGetDevice();
            if (device != null) {
                DeviceInfo info = device.getDeviceInfo();
                if (info != null && info.name() != null && !info.name().isBlank()) {
                    BorealiumMetrics.INSTANCE.setActiveGpuName(info.name());
                }
                boolean detected = info != null
                        ? isAppleSiliconUma(hostFlags, info.name(), info.vendorName(), info.driverInfo(), info.type())
                        : isHostUma(hostFlags);
                cachedDeviceUma = detected;
                return detected;
            }
        } catch (Throwable ignored) {
            // RenderSystem not initialized yet (e.g., unit tests or pre-init); fall back to host probe.
        }
        return isHostUma(hostFlags);
    }

    public static long queryMaxMemoryAllocationSize() {
        try {
            GpuDevice device = RenderSystem.getDevice();
            if (device == null) {
                return 0L;
            }
            DeviceInfo info = device.getDeviceInfo();
            if (info == null) {
                return 0L;
            }
            DeviceLimits limits = info.limits();
            return limits != null ? limits.maxMemoryAllocationSize() : 0L;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    public static boolean isHostUma(int nativeHostFlags) {
        Boolean cached = cachedHostUma;
        if (nativeHostFlags == 0 && cached != null) {
            return cached;
        }
        boolean host = (nativeHostFlags & (UmaNative.HOST_APPLE_SILICON | UmaNative.HOST_UNIFIED_MEM)) != 0;
        if (nativeHostFlags == 0) {
            String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
            String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            host = (arch.contains("aarch64") || arch.contains("arm64")) && osName.contains("mac");
        }
        return host;
    }

    public static boolean isAppleSiliconUma(
            int nativeHostFlags,
            String gpuName,
            String vendorName,
            String driverInfo,
            DeviceType deviceType
    ) {
        if ((nativeHostFlags & (UmaNative.HOST_APPLE_SILICON | UmaNative.HOST_UNIFIED_MEM)) != 0) {
            return true;
        }
        String gpuLower = gpuName == null ? "" : gpuName.toLowerCase(Locale.ROOT);
        String vendorLower = vendorName == null ? "" : vendorName.toLowerCase(Locale.ROOT);
        String driverLower = driverInfo == null ? "" : driverInfo.toLowerCase(Locale.ROOT);

        if (driverLower.contains("honeykrisp")
                || gpuLower.contains("honeykrisp")
                || gpuLower.contains("apple")
                || vendorLower.contains("apple")) {
            return true;
        }

        if ((nativeHostFlags & UmaNative.HOST_ARM64) != 0 && deviceType == DeviceType.INTEGRATED) {
            return true;
        }
        return isHostUma(nativeHostFlags) && deviceType != DeviceType.DISCRETE;
    }

    static void resetCacheForTesting() {
        cachedDeviceUma = null;
        cachedHostUma = null;
    }
}
