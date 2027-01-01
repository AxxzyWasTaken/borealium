package org.aurora.borealium.cpuopt;

import net.caffeinemc.mods.sodium.fabric.render.FluidRendererImpl;
import net.fabricmc.fabric.api.client.render.fluid.v1.FluidRendering;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * One-time {@link MethodHandle} bridge to Sodium's package-private
 * {@code FluidRendererImpl.defaultContext} field and {@code DefaultRenderContext.clear()} method.
 *
 * <p>Degrades gracefully ({@link #isAvailable()} returns {@code false}) if a future Sodium
 * version changes field names or visibility, so Borealium never crashes on startup.</p>
 */
public final class FluidRendererCompat {
    private static final boolean AVAILABLE;
    private static final MethodHandle DEFAULT_CONTEXT_GETTER;
    private static final MethodHandle DEFAULT_CONTEXT_CLEAR;

    static {
        boolean ok = false;
        MethodHandle getter = null;
        MethodHandle clearer = null;
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            Field ctxField = FluidRendererImpl.class.getDeclaredField("defaultContext");
            ctxField.setAccessible(true);
            Class<?> ctxType = ctxField.getType();
            if (FluidRendering.DefaultRenderer.class.isAssignableFrom(ctxType)) {
                Method clearMethod = ctxType.getDeclaredMethod("clear");
                clearMethod.setAccessible(true);
                getter = lookup.unreflectGetter(ctxField)
                        .asType(MethodType.methodType(FluidRendering.DefaultRenderer.class, FluidRendererImpl.class));
                clearer = lookup.unreflect(clearMethod)
                        .asType(MethodType.methodType(void.class, FluidRendering.DefaultRenderer.class));
                ok = true;
            }
        } catch (Throwable ignored) {
            ok = false;
            getter = null;
            clearer = null;
        }
        AVAILABLE = ok;
        DEFAULT_CONTEXT_GETTER = getter;
        DEFAULT_CONTEXT_CLEAR = clearer;
    }

    private FluidRendererCompat() {}

    public static boolean isAvailable() {
        return AVAILABLE;
    }

    public static FluidRendering.DefaultRenderer getDefaultContext(FluidRendererImpl renderer) {
        if (!AVAILABLE || renderer == null) {
            return null;
        }
        try {
            return (FluidRendering.DefaultRenderer) DEFAULT_CONTEXT_GETTER.invokeExact(renderer);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new RuntimeException("Failed to read FluidRendererImpl.defaultContext", t);
        }
    }

    public static void clearDefaultContext(FluidRendering.DefaultRenderer context) {
        if (!AVAILABLE || context == null) {
            return;
        }
        try {
            DEFAULT_CONTEXT_CLEAR.invokeExact(context);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new RuntimeException("Failed to invoke DefaultRenderContext.clear()", t);
        }
    }
}
