package org.aurora.borealium.vk2;

import org.aurora.borealium.compat.BorealiumMixinPlugin;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.compat.PolydiumCoexistPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.InputStream;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

final class WaylandPolydiumPresentSyncTest {
    @AfterEach
    void tearDown() {
        PolydiumPresentAsyncPolicy.resetForTesting();
        PolydiumPresentThreadBridge.resetForTesting();
        ModCompatMatrix.setInstanceForTesting(null);
        PolydiumCoexistPolicy.resetForTesting();
    }

    @Test
    void presentThreadBridgeNoOpsCleanlyWithoutPolydiumAndInvokesDrainHook() {
        ModCompatMatrix standalone = ModCompatMatrix.detect(probeOf(Set.of("sodium")), () -> false);
        ModCompatMatrix.setInstanceForTesting(standalone);
        assertFalse(PolydiumPresentThreadBridge.drainIfActive(),
                "Bridge must no-op when Polydium is absent");

        AtomicInteger drains = new AtomicInteger();
        PolydiumPresentThreadBridge.setDrainActionForTesting(drains::incrementAndGet);
        assertTrue(PolydiumPresentThreadBridge.drainIfActive());
        assertEquals(1, drains.get());

        // Fatal runtime failure from PresentThread.drain() must never be swallowed
        PolydiumPresentThreadBridge.setDrainActionForTesting(() -> {
            throw new IllegalStateException("simulated vulkan failure");
        });
        assertThrows(IllegalStateException.class, PolydiumPresentThreadBridge::drainIfActive);
    }

    @Test
    void steadyStateGameplayHasZeroDrainsAndZeroPauseOverhead() {
        AtomicInteger drains = new AtomicInteger();
        PolydiumPresentThreadBridge.setDrainActionForTesting(drains::incrementAndGet);

        for (int frame = 0; frame < 10_000; frame++) {
            assertFalse(PolydiumPresentAsyncPolicy.isAsyncPresentPaused());
            assertFalse(PolydiumPresentAsyncPolicy.shouldPauseAsyncPresentForBeginFrame());
        }
        assertEquals(0, drains.get(), "Steady-state gameplay must never drain PresentThread");
        assertEquals(0, PolydiumPresentAsyncPolicy.remainingInlineCooldownFrames());
        assertEquals(0, PolydiumPresentAsyncPolicy.disconnectDepth());
    }

    @Test
    void fullscreenTransitionDrainsAndPausesAsyncPresentForExactCooldownFrames() {
        AtomicInteger drains = new AtomicInteger();
        PolydiumPresentThreadBridge.setDrainActionForTesting(drains::incrementAndGet);

        PolydiumPresentAsyncPolicy.onBeforeFullscreenTransition();
        assertEquals(1, drains.get(), "Fullscreen transition must drain PresentThread immediately");
        assertEquals(PolydiumPresentAsyncPolicy.MODE_SWITCH_COOLDOWN_FRAMES,
                PolydiumPresentAsyncPolicy.remainingInlineCooldownFrames());

        // Side-effect-free peek does not consume cooldown frames
        assertTrue(PolydiumPresentAsyncPolicy.isAsyncPresentPaused());
        assertTrue(PolydiumPresentAsyncPolicy.isAsyncPresentPaused());
        assertEquals(PolydiumPresentAsyncPolicy.MODE_SWITCH_COOLDOWN_FRAMES,
                PolydiumPresentAsyncPolicy.remainingInlineCooldownFrames());

        // Exact MODE_SWITCH_COOLDOWN_FRAMES frames run inline
        for (int f = 0; f < PolydiumPresentAsyncPolicy.MODE_SWITCH_COOLDOWN_FRAMES; f++) {
            assertTrue(PolydiumPresentAsyncPolicy.shouldPauseAsyncPresentForBeginFrame(),
                    "Cooldown frame " + f + " must force inline present");
        }
        assertEquals(0, PolydiumPresentAsyncPolicy.remainingInlineCooldownFrames());
        assertFalse(PolydiumPresentAsyncPolicy.isAsyncPresentPaused());

        // Next frame immediately resumes full async present with zero additional drains
        assertFalse(PolydiumPresentAsyncPolicy.shouldPauseAsyncPresentForBeginFrame());
        assertEquals(1, drains.get());
    }

    @Test
    void disconnectAndLevelTeardownPauseAcrossNestedScopeAndCooldownAfterExit() {
        AtomicInteger drains = new AtomicInteger();
        PolydiumPresentThreadBridge.setDrainActionForTesting(drains::incrementAndGet);

        PolydiumPresentAsyncPolicy.onEnterDisconnect();
        assertEquals(1, PolydiumPresentAsyncPolicy.disconnectDepth());
        assertEquals(1, drains.get());

        // Frames rendered during disconnect stay inline WITHOUT consuming the post-disconnect cooldown
        for (int f = 0; f < 10; f++) {
            assertTrue(PolydiumPresentAsyncPolicy.shouldPauseAsyncPresentForBeginFrame());
        }
        assertEquals(PolydiumPresentAsyncPolicy.MODE_SWITCH_COOLDOWN_FRAMES,
                PolydiumPresentAsyncPolicy.remainingInlineCooldownFrames());

        // Nested clearClientLevel + updateLevelInEngines(null)
        PolydiumPresentAsyncPolicy.onEnterDisconnect();
        assertEquals(2, PolydiumPresentAsyncPolicy.disconnectDepth());
        PolydiumPresentAsyncPolicy.onLevelTeardown();
        PolydiumPresentAsyncPolicy.onExitDisconnect();
        assertEquals(1, PolydiumPresentAsyncPolicy.disconnectDepth());
        assertTrue(PolydiumPresentAsyncPolicy.isAsyncPresentPaused());

        // Final exit leaves full cooldown active on title screen
        PolydiumPresentAsyncPolicy.onExitDisconnect();
        assertEquals(0, PolydiumPresentAsyncPolicy.disconnectDepth());
        assertEquals(PolydiumPresentAsyncPolicy.MODE_SWITCH_COOLDOWN_FRAMES,
                PolydiumPresentAsyncPolicy.remainingInlineCooldownFrames());
        assertEquals(5, drains.get());

        for (int f = 0; f < PolydiumPresentAsyncPolicy.MODE_SWITCH_COOLDOWN_FRAMES; f++) {
            assertTrue(PolydiumPresentAsyncPolicy.shouldPauseAsyncPresentForBeginFrame());
        }
        assertFalse(PolydiumPresentAsyncPolicy.shouldPauseAsyncPresentForBeginFrame());
        assertFalse(PolydiumPresentAsyncPolicy.isAsyncPresentPaused());
    }

    @Test
    void waylandDirectScanoutBridgeDrainsBeforeEveryNativeWaylandCall() throws Exception {
        String resource = "org/aurora/borealium/uma/WaylandDirectScanoutBridge.class";
        ClassNode node = new ClassNode();
        try (InputStream is = getClass().getClassLoader().getResourceAsStream(resource)) {
            assertNotNull(is);
            new ClassReader(is.readAllBytes()).accept(node, 0);
        }

        assertDrainPrecedesNativeCall(node, "attachGameWindow", "waylandAttachSurface");
        assertDrainPrecedesNativeCall(node, "updateGameWindow", "waylandUpdateSurface");
        assertDrainPrecedesNativeCall(node, "detachGameWindow", "waylandDetachSurface");
    }

    @Test
    void waylandPresentSyncMixinsStayActiveAcrossStandaloneMode1AndMode2() {
        PolydiumCoexistPolicy.setNativeAvailableOverrideForTesting(true);
        PolydiumCoexistPolicy.setStartupFlagsForTesting(PolydiumCoexistPolicy.StartupFlags.DEFAULTS);

        List<String> syncMixins = List.of(
                "org.aurora.borealium.mixin.p2uma.WaylandWindowContentTypeMixin",
                "org.aurora.borealium.mixin.p2uma.MinecraftWaylandPresentSyncMixin"
        );
        Predicate<String> standalone = Set.of("sodium")::contains;
        Predicate<String> polydiumPack = Set.of("sodium", "polydium", "mixinsquared")::contains;
        Function<String, Optional<String>> audited =
                id -> "polydium".equals(id) ? Optional.of("1.5.3+26.3") : Optional.empty();

        for (String m : syncMixins) {
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(m, standalone, audited),
                    "Must apply standalone: " + m);
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(m, polydiumPack, audited),
                    "Must apply in Mode 2: " + m);
            PolydiumCoexistPolicy.setTakeoverOverrideForTesting(false);
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(m, polydiumPack, audited),
                    "Must apply in Mode 1: " + m);
            PolydiumCoexistPolicy.setTakeoverOverrideForTesting(null);
        }
    }

    private static void assertDrainPrecedesNativeCall(
            ClassNode node,
            String methodName,
            String nativeMethodName
    ) {
        MethodNode target = null;
        for (MethodNode m : node.methods) {
            if (methodName.equals(m.name)) {
                target = m;
                break;
            }
        }
        assertNotNull(target, "Missing method " + methodName);

        int idx = 0;
        int drainIdx = -1;
        int nativeIdx = -1;
        for (AbstractInsnNode insn = target.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode mi) {
                if ("org/aurora/borealium/vk2/PolydiumPresentThreadBridge".equals(mi.owner)
                        && "drainIfActive".equals(mi.name)
                        && drainIdx < 0) {
                    drainIdx = idx;
                }
                if ("org/aurora/borealium/ffm/NativeFfmBridge".equals(mi.owner)
                        && nativeMethodName.equals(mi.name)
                        && nativeIdx < 0) {
                    nativeIdx = idx;
                }
            }
            idx++;
        }
        assertTrue(drainIdx >= 0, methodName + " must call PolydiumPresentThreadBridge.drainIfActive()");
        assertTrue(nativeIdx > drainIdx,
                methodName + " must drain Polydium PresentThread BEFORE calling " + nativeMethodName);
    }

    private static ModCompatMatrix.ModProbe probeOf(Set<String> loaded) {
        return new ModCompatMatrix.ModProbe() {
            @Override
            public boolean isModLoaded(String modId) {
                return loaded.contains(modId);
            }

            @Override
            public Optional<String> getModVersion(String modId) {
                return "sodium".equals(modId) && loaded.contains(modId)
                        ? Optional.of("0.9.4+mc26.3")
                        : Optional.empty();
            }
        };
    }
}
