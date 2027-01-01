package org.aurora.borealium.cpuopt;

import net.minecraft.client.gui.components.toasts.ToastManager;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * One-time {@link MethodHandle} bridge to MC 26.3's package-private
 * {@code ToastManager.nowPlayingToast} field and {@code ToastManager$ToastInstance.update()}.
 *
 * <p>Degrades gracefully ({@link #isAvailable()} returns {@code false}) if a future Minecraft
 * version renames the field or inner class, so {@code ToastManagerFastPathMixin} falls back to
 * vanilla cleanly.</p>
 */
public final class ToastManagerCompat {
    private static final boolean AVAILABLE;
    private static final MethodHandle NOW_PLAYING_GETTER;
    private static final MethodHandle INSTANCE_UPDATE;

    static {
        boolean ok = false;
        MethodHandle getter = null;
        MethodHandle updater = null;
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            Field npField = ToastManager.class.getDeclaredField("nowPlayingToast");
            npField.setAccessible(true);
            Class<?> toastInstanceClass = npField.getType();
            Method updateMethod = toastInstanceClass.getDeclaredMethod("update");
            updateMethod.setAccessible(true);

            getter = lookup.unreflectGetter(npField)
                    .asType(MethodType.methodType(Object.class, ToastManager.class));
            updater = lookup.unreflect(updateMethod)
                    .asType(MethodType.methodType(void.class, Object.class));
            ok = true;
        } catch (Throwable ignored) {
            ok = false;
            getter = null;
            updater = null;
        }
        AVAILABLE = ok;
        NOW_PLAYING_GETTER = getter;
        INSTANCE_UPDATE = updater;
    }

    private ToastManagerCompat() {}

    public static boolean isAvailable() {
        return AVAILABLE;
    }

    public static Object getNowPlayingToast(ToastManager manager) {
        if (!AVAILABLE || manager == null) {
            return null;
        }
        try {
            return NOW_PLAYING_GETTER.invokeExact(manager);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new RuntimeException("Failed to read ToastManager.nowPlayingToast", t);
        }
    }

    public static void updateToastInstance(Object toastInstance) {
        if (!AVAILABLE || toastInstance == null) {
            return;
        }
        try {
            INSTANCE_UPDATE.invokeExact(toastInstance);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new RuntimeException("Failed to invoke ToastManager$ToastInstance.update()", t);
        }
    }
}
