package org.aurora.borealium.shader2;

import net.fabricmc.loader.api.FabricLoader;
import org.aurora.borealium.api.BorealiumMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.function.BooleanSupplier;

/**
 * Dual shader-pack deferral guard checking BOTH Iris ({@code net.irisshaders.iris.api.v0.IrisApi})
 * and Vitrail ({@code dev.vitrail.render.PackChain.drawingPack()} + mod ID {@code "vitrail"}).
 *
 * <p>Whenever either Iris or Vitrail has an active shader pack, all Borealium Wave 2F1 GLSL
 * rewrites MUST be bypassed cleanly.
 */
public final class ShaderPackCompatGuard {
    private static final Logger LOGGER = LoggerFactory.getLogger("Borealium/Shader2Compat");

    public static final String MOD_IRIS = "iris";
    public static final String MOD_VITRAIL = "vitrail";

    private static final String IRIS_API_CLASS = "net.irisshaders.iris.api.v0.IrisApi";
    private static final String VITRAIL_PACK_CHAIN_CLASS = "dev.vitrail.render.PackChain";

    /**
     * Poll interval (ms) for reflective Iris/Vitrail shader-pack status queries in live Fabric
     * sessions. Avoids repeated reflective {@code Method.invoke} calls on every frame while still
     * noticing shader-pack toggles within one tick (~50 ms). Custom test {@link Probe}s bypass
     * this cache so unit tests observe state transitions immediately.
     */
    private static final long REFLECTIVE_POLL_INTERVAL_MS = 50L;

    public interface Probe {
        boolean isIrisLoaded();
        boolean isIrisPackActive();
        boolean isVitrailLoaded();
        boolean isVitrailPackActive();
    }

    private static final class CachedBooleanSupplier implements BooleanSupplier {
        private final BooleanSupplier delegate;
        private volatile long nextPollMs;
        private volatile boolean cachedValue;

        private CachedBooleanSupplier(BooleanSupplier delegate) {
            this.delegate = delegate;
        }

        @Override
        public boolean getAsBoolean() {
            long now = System.currentTimeMillis();
            if (now >= this.nextPollMs) {
                boolean value = this.delegate.getAsBoolean();
                this.cachedValue = value;
                this.nextPollMs = now + REFLECTIVE_POLL_INTERVAL_MS;
                return value;
            }
            return this.cachedValue;
        }
    }

    private static volatile Probe probe;

    private ShaderPackCompatGuard() {}

    /**
     * Returns {@code true} if EITHER Iris or Vitrail currently has an active shader pack.
     */
    public static boolean isExternalShaderPackActive() {
        return isIrisActive() || isVitrailActive();
    }

    public static boolean isIrisActive() {
        if (BorealiumMetrics.INSTANCE.irisShaderPackActive()) {
            return true;
        }
        Probe p = getProbe();
        if (!p.isIrisLoaded()) {
            return false;
        }
        try {
            return p.isIrisPackActive();
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isVitrailActive() {
        Probe p = getProbe();
        if (!p.isVitrailLoaded()) {
            return false;
        }
        try {
            return p.isVitrailPackActive();
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isIrisModLoaded() {
        return getProbe().isIrisLoaded();
    }

    public static boolean isVitrailModLoaded() {
        return getProbe().isVitrailLoaded();
    }

    private static Probe getProbe() {
        Probe current = probe;
        if (current != null) {
            return current;
        }
        synchronized (ShaderPackCompatGuard.class) {
            if (probe == null) {
                probe = createFabricProbe();
            }
            return probe;
        }
    }

    private static Probe createFabricProbe() {
        boolean irisLoaded = false;
        boolean vitrailLoaded = false;
        try {
            FabricLoader loader = FabricLoader.getInstance();
            irisLoaded = loader.isModLoaded(MOD_IRIS);
            vitrailLoaded = loader.isModLoaded(MOD_VITRAIL);
        } catch (Throwable ignored) {
            // FabricLoader unavailable in isolated JUnit runtime
        }

        BooleanSupplier irisQuery = irisLoaded
            ? new CachedBooleanSupplier(createReflectiveIrisQuery())
            : () -> false;
        BooleanSupplier vitrailQuery = vitrailLoaded
            ? new CachedBooleanSupplier(createReflectiveVitrailQuery())
            : () -> false;

        final boolean finalIrisLoaded = irisLoaded;
        final boolean finalVitrailLoaded = vitrailLoaded;

        return new Probe() {
            @Override public boolean isIrisLoaded() { return finalIrisLoaded; }
            @Override public boolean isIrisPackActive() { return irisQuery.getAsBoolean(); }
            @Override public boolean isVitrailLoaded() { return finalVitrailLoaded; }
            @Override public boolean isVitrailPackActive() { return vitrailQuery.getAsBoolean(); }
        };
    }

    private static BooleanSupplier createReflectiveIrisQuery() {
        try {
            Class<?> irisApiClass = Class.forName(IRIS_API_CLASS);
            Method getInstanceMethod = irisApiClass.getMethod("getInstance");
            Method isShaderPackInUseMethod = irisApiClass.getMethod("isShaderPackInUse");
            return () -> {
                try {
                    Object api = getInstanceMethod.invoke(null);
                    if (api == null) {
                        return false;
                    }
                    return Boolean.TRUE.equals(isShaderPackInUseMethod.invoke(api));
                } catch (Throwable t) {
                    return false;
                }
            };
        } catch (Throwable t) {
            LOGGER.warn("Iris detected but IrisApi reflection unavailable: {}", t.getMessage());
            return () -> false;
        }
    }

    private static BooleanSupplier createReflectiveVitrailQuery() {
        try {
            Class<?> packChainClass = Class.forName(VITRAIL_PACK_CHAIN_CLASS);
            Method drawingPackMethod = packChainClass.getMethod("drawingPack");
            return () -> {
                try {
                    return Boolean.TRUE.equals(drawingPackMethod.invoke(null));
                } catch (Throwable t) {
                    return false;
                }
            };
        } catch (Throwable t) {
            LOGGER.warn("Vitrail detected but PackChain.drawingPack() reflection unavailable: {}", t.getMessage());
            return () -> false;
        }
    }

    public static void setProbeForTesting(Probe customProbe) {
        probe = customProbe;
    }

    public static void resetForTesting() {
        probe = null;
    }
}
