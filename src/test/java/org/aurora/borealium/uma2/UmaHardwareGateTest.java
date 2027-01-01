package org.aurora.borealium.uma2;

import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UmaHardwareGateTest {
    private static final int HONEYKRISP_TYPE0_WB =
            VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT
                    | VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT
                    | VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT
                    | VK10.VK_MEMORY_PROPERTY_HOST_CACHED_BIT;

    private static final int HONEYKRISP_TYPE1_WC =
            VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT
                    | VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT
                    | VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;

    @Test
    void acceptsAppleSiliconHoneykrispSingleHeapCoherentUma() {
        int[] types = {HONEYKRISP_TYPE0_WB, HONEYKRISP_TYPE1_WC};
        assertTrue(UmaHardwareGate.evaluate(
                VK10.VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU,
                1,
                VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT,
                types,
                true,
                false
        ));
        assertTrue(UmaHardwareGate.hasWriteCombinedCoherentType(types));
    }

    @Test
    void blocksStandardDiscreteGpu() {
        int[] discreteTypes = {
                VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
                VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT | VK10.VK_MEMORY_PROPERTY_HOST_CACHED_BIT
        };
        assertFalse(UmaHardwareGate.evaluate(
                VK10.VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU,
                2,
                VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT,
                discreteTypes,
                true,
                false
        ));
    }

    @Test
    void blocksRebarDiscreteGpuEvenWithCoherentDeviceLocalHostVisibleBar() {
        // Discrete GPU with Resizable BAR / Smart Access Memory exposes DEVICE_LOCAL|HOST_VISIBLE|HOST_COHERENT
        // over PCIe; must NEVER pass the UMA direct-write gate!
        int[] rebarTypes = {
                VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
                HONEYKRISP_TYPE1_WC,
                VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT | VK10.VK_MEMORY_PROPERTY_HOST_CACHED_BIT
        };
        assertFalse(UmaHardwareGate.evaluate(
                VK10.VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU,
                2,
                VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT,
                rebarTypes,
                true,
                false
        ));
        // Even with a single reported heap, DISCRETE_GPU must still be rejected.
        assertFalse(UmaHardwareGate.evaluate(
                VK10.VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU,
                1,
                VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT,
                rebarTypes,
                true,
                false
        ));
    }

    @Test
    void blocksMultiHeapHybridIntegratedGpu() {
        int[] types = {HONEYKRISP_TYPE0_WB, HONEYKRISP_TYPE1_WC};
        assertFalse(UmaHardwareGate.evaluate(
                VK10.VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU,
                2,
                VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT,
                types,
                true,
                false
        ));
    }

    @Test
    void blocksVirtualAndCpuDevices() {
        int[] types = {HONEYKRISP_TYPE0_WB, HONEYKRISP_TYPE1_WC};
        assertFalse(UmaHardwareGate.evaluate(
                VK10.VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU,
                1,
                VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT,
                types,
                true,
                false
        ));
        assertFalse(UmaHardwareGate.evaluate(
                VK10.VK_PHYSICAL_DEVICE_TYPE_CPU,
                1,
                VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT,
                types,
                true,
                false
        ));
    }

    @Test
    void blocksNonCoherentOrNonDeviceLocalHeap() {
        int[] nonCoherent = {
                VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT | VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT
        };
        assertFalse(UmaHardwareGate.evaluate(
                VK10.VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU,
                1,
                VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT,
                nonCoherent,
                true,
                false
        ));
        assertFalse(UmaHardwareGate.evaluate(
                VK10.VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU,
                1,
                0, // heap 0 missing DEVICE_LOCAL_BIT
                new int[]{HONEYKRISP_TYPE1_WC},
                true,
                false
        ));
    }

    @Test
    void blocksWhenPersistentMappingDisabledOrKillSwitched() {
        int[] types = {HONEYKRISP_TYPE0_WB, HONEYKRISP_TYPE1_WC};
        assertFalse(UmaHardwareGate.evaluate(
                VK10.VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU,
                1,
                VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT,
                types,
                false,
                false
        ));
        assertFalse(UmaHardwareGate.evaluate(
                VK10.VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU,
                1,
                VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT,
                types,
                true,
                true
        ));
    }
}
