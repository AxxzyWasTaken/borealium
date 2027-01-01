package org.aurora.borealium.vk2;

import org.aurora.borealium.compat.ModCompatMatrix;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Reflection bridge to Polydium's {@code PresentThread.drain()} for serializing Wayland
 * {@code wl_surface} mutations on the Render thread against Polydium's asynchronous
 * {@code "Polydium Present"} thread.
 *
 * <p>Kept outside {@code org.aurora.borealium.mixin.*} and lazily resolved via
 * {@link MethodHandles#publicLookup()} so standalone (non-Polydium) runs pay zero reflection cost
 * and never link against Polydium classes.</p>
 */
public final class PolydiumPresentThreadBridge {
    private static final String PRESENT_THREAD_CLASS =
            "org.polyfrost.polydium.client.perf.PresentThread";

    private static volatile Runnable drainActionOverrideForTesting;

    private PolydiumPresentThreadBridge() {}

    /**
     * Drains any in-flight job on Polydium's {@code PresentThread} if Polydium is loaded and
     * exposes {@code PresentThread.drain()}, returning {@code true} if a drain call was invoked
     * and {@code false} if Polydium's {@code PresentThread} is not active in this JVM.
     */
    public static boolean drainIfActive() {
        Runnable testHook = drainActionOverrideForTesting;
        if (testHook != null) {
            testHook.run();
            return true;
        }
        if (!ModCompatMatrix.hasPolydiumSafe()) {
            return false;
        }
        MethodHandle drain = Handles.DRAIN;
        if (drain == null) {
            return false;
        }
        try {
            drain.invokeExact();
            return true;
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Polydium PresentThread.drain() failed", t);
        }
    }

    private static final class Handles {
        static final MethodHandle DRAIN;

        static {
            MethodHandle mh = null;
            try {
                ClassLoader cl = PolydiumPresentThreadBridge.class.getClassLoader();
                Class<?> cls = Class.forName(PRESENT_THREAD_CLASS, false, cl);
                mh = MethodHandles.publicLookup().findStatic(
                        cls,
                        "drain",
                        MethodType.methodType(void.class));
            } catch (Throwable ignored) {
                mh = null;
            }
            DRAIN = mh;
        }
    }

    // --- Test hooks ---

    public static void setDrainActionForTesting(Runnable action) {
        drainActionOverrideForTesting = action;
    }

    public static void resetForTesting() {
        drainActionOverrideForTesting = null;
    }
}
