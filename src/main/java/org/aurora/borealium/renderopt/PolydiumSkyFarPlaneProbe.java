package org.aurora.borealium.renderopt;

import net.fabricmc.loader.api.FabricLoader;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Cached-reflection runtime probe for Polydium's {@code SkyFarPlane} and
 * {@code overflowanimations}'s {@code planarSkyFog} config option.
 *
 * <p>Carries zero compile-time dependency on Polydium or OverflowAnimations internals and safely
 * degrades whenever either mod is absent or has a different class layout.</p>
 */
public final class PolydiumSkyFarPlaneProbe {
    private static final String SKY_FAR_PLANE_CLASS = "org.polyfrost.polydium.client.perf.SkyFarPlane";
    private static final String POLYDIUM_TOGGLES_CLASS = "org.polyfrost.polydium.client.PolydiumToggles";
    private static final String POLYDIUM_MIXIN_PLUGIN_CLASS = "org.polyfrost.polydium.mixin.PolydiumMixinPlugin";
    private static final String OVERFLOW_CONFIG_CLASS =
            "org.polyfrost.overflowanimations.config.OverflowAnimationsConfig";

    public enum PlanarSkyFogState {
        NOT_LOADED,
        CONFIRMED_OFF,
        ENABLED_OR_UNKNOWN
    }

    public record Snapshot(
            boolean polydiumPresent,
            boolean polydiumHasDeferred,
            boolean polydiumToggleDeferredSky,
            boolean overflowFlag,
            boolean overflowReflectionFailed,
            boolean overflowSkyOverTerrain,
            boolean versefallSkyOverTerrain,
            boolean allPatched,
            boolean skyboxifyFarSky,
            boolean skyMod,
            PlanarSkyFogState overflowPlanarSkyFogState
    ) {
        public static final Snapshot ABSENT = new Snapshot(
                false, false, false, false, false, false, false, false, false, false,
                PlanarSkyFogState.NOT_LOADED);
    }

    private static boolean initialized;
    private static boolean polydiumAvailable;
    private static Method mHasDeferred;
    private static Method mOverflowSkyOverTerrain;
    private static Method mVersefallSkyOverTerrain;
    private static Method mAllPatched;
    private static Field fOverflow;
    private static Field fOverflowSkyOptions;
    private static Field fSkyMod;
    private static Field fToggleDeferredSky;
    private static Method mSkyboxifyFarSky;

    private static Boolean overflowModLoadedCached;
    private static boolean overflowAccessorsInitialized;
    private static Method mOverflowConfigInstance;
    private static Field fOverflowConfigInstance;
    private static Field fOverflowOther;
    private static Method mOverflowOther;
    private static Field fOverflowPlanarSkyFog;
    private static Method mOverflowPlanarSkyFog;
    private static Field fOverflowEnabled;
    private static Method mOverflowEnabled;
    private static Field fOverflowOtherEnabled;
    private static Method mOverflowOtherEnabled;
    private static boolean overflowPlanarDirectOnConfig;

    private static volatile Snapshot snapshotOverrideForTesting;
    private static volatile PlanarSkyFogState overflowStateOverrideForTesting;

    private PolydiumSkyFarPlaneProbe() {
    }

    private static void ensureInitialized() {
        if (initialized) {
            return;
        }
        initialized = true;
        ClassLoader cl = PolydiumSkyFarPlaneProbe.class.getClassLoader();
        try {
            Class<?> sfp = Class.forName(SKY_FAR_PLANE_CLASS, false, cl);
            polydiumAvailable = true;
            mHasDeferred = findMethod(sfp, "hasDeferred");
            mOverflowSkyOverTerrain = findMethod(sfp, "overflowSkyOverTerrain");
            mVersefallSkyOverTerrain = findMethod(sfp, "versefallSkyOverTerrain");
            mAllPatched = findMethod(sfp, "allPatched");
            fOverflow = findField(sfp, "OVERFLOW");
            fOverflowSkyOptions = findField(sfp, "OVERFLOW_SKY_OPTIONS");
            fSkyMod = findField(sfp, "SKY_MOD");
        } catch (Throwable ignored) {
            polydiumAvailable = false;
        }
        if (polydiumAvailable) {
            try {
                Class<?> toggles = Class.forName(POLYDIUM_TOGGLES_CLASS, false, cl);
                fToggleDeferredSky = findField(toggles, "deferredSky");
            } catch (Throwable ignored) {
                fToggleDeferredSky = null;
            }
            try {
                Class<?> plugin = Class.forName(POLYDIUM_MIXIN_PLUGIN_CLASS, false, cl);
                mSkyboxifyFarSky = findMethod(plugin, "skyboxifyFarSky");
            } catch (Throwable ignored) {
                mSkyboxifyFarSky = null;
            }
        }
    }

    /**
     * Captures a one-shot diagnostic snapshot of Polydium's {@code SkyFarPlane} state right after
     * an Overworld sky pass executed. Never throws.
     */
    public static Snapshot capture() {
        Snapshot override = snapshotOverrideForTesting;
        if (override != null) {
            return override;
        }
        ensureInitialized();
        PlanarSkyFogState overflowState = probeOverflowPlanarSkyFog();
        if (!polydiumAvailable) {
            return new Snapshot(
                    false, false, false, false, false, false, false, false, false, false, overflowState);
        }
        boolean hasDeferred = invokeBool(mHasDeferred, false);
        boolean toggle = readBool(fToggleDeferredSky, true);
        boolean overflowFlag = readBool(fOverflow, false);
        Object overflowOpts = readObject(fOverflowSkyOptions);
        boolean overflowReflFailed = overflowFlag && overflowOpts == null;
        boolean overflowBlocked = invokeBool(mOverflowSkyOverTerrain, false);
        boolean versefallBlocked = invokeBool(mVersefallSkyOverTerrain, false);
        boolean allPatched = invokeBool(mAllPatched, false);
        boolean skyboxifyFarSky = invokeBool(mSkyboxifyFarSky, false);
        boolean skyMod = readBool(fSkyMod, false);
        return new Snapshot(
                true,
                hasDeferred,
                toggle,
                overflowFlag,
                overflowReflFailed,
                overflowBlocked,
                versefallBlocked,
                allPatched,
                skyboxifyFarSky,
                skyMod,
                overflowState);
    }

    /**
     * Returns whether Borealium can safely take over deferred Overworld sky from Polydium when
     * Polydium's {@code SkyFarPlane} was disabled strictly because of an
     * {@code overflowanimations} reflection failure while {@code planarSkyFog} is confirmed OFF.
     */
    public static boolean shouldBorealiumTakeOverFromPolydium(Snapshot snap) {
        if (snap == null || !snap.polydiumPresent()) {
            return false;
        }
        if (snap.polydiumHasDeferred()) {
            return false;
        }
        if (!snap.polydiumToggleDeferredSky()) {
            return false;
        }
        if (snap.skyMod() || snap.versefallSkyOverTerrain()) {
            return false;
        }
        if (!snap.overflowReflectionFailed() || !snap.overflowSkyOverTerrain()) {
            return false;
        }
        return snap.overflowPlanarSkyFogState() == PlanarSkyFogState.CONFIRMED_OFF;
    }

    /**
     * Conservatively probes {@code overflowanimations}'s {@code planarSkyFog} option. Returns
     * {@link PlanarSkyFogState#NOT_LOADED} if {@code overflowanimations} is not installed,
     * {@link PlanarSkyFogState#CONFIRMED_OFF} ONLY when the live config is positively read and
     * confirms {@code planarSkyFog == false} (or the mod config itself is disabled), and
     * {@link PlanarSkyFogState#ENABLED_OR_UNKNOWN} otherwise.
     */
    public static PlanarSkyFogState probeOverflowPlanarSkyFog() {
        PlanarSkyFogState override = overflowStateOverrideForTesting;
        if (override != null) {
            return override;
        }
        if (!isOverflowModLoaded()) {
            return PlanarSkyFogState.NOT_LOADED;
        }
        ensureOverflowAccessorsInitialized();
        try {
            Object cfg = readOverflowConfigInstance();
            if (cfg == null) {
                return PlanarSkyFogState.ENABLED_OR_UNKNOWN;
            }
            Boolean enabled = readCachedBool(cfg, fOverflowEnabled, mOverflowEnabled);
            if (Boolean.FALSE.equals(enabled)) {
                return PlanarSkyFogState.CONFIRMED_OFF;
            }
            if (overflowPlanarDirectOnConfig) {
                Boolean direct = readCachedBool(cfg, fOverflowPlanarSkyFog, mOverflowPlanarSkyFog);
                if (direct != null) {
                    return direct ? PlanarSkyFogState.ENABLED_OR_UNKNOWN : PlanarSkyFogState.CONFIRMED_OFF;
                }
                return PlanarSkyFogState.ENABLED_OR_UNKNOWN;
            }
            Object other = readCachedObject(cfg, fOverflowOther, mOverflowOther);
            if (other != null) {
                Boolean otherEnabled = readCachedBool(other, fOverflowOtherEnabled, mOverflowOtherEnabled);
                if (Boolean.FALSE.equals(otherEnabled)) {
                    return PlanarSkyFogState.CONFIRMED_OFF;
                }
                Boolean planar = readCachedBool(other, fOverflowPlanarSkyFog, mOverflowPlanarSkyFog);
                if (planar != null) {
                    return planar ? PlanarSkyFogState.ENABLED_OR_UNKNOWN : PlanarSkyFogState.CONFIRMED_OFF;
                }
            }
        } catch (Throwable ignored) {
            // Reflection failed: conservatively assume planarSkyFog may be enabled.
        }
        return PlanarSkyFogState.ENABLED_OR_UNKNOWN;
    }

    private static boolean isOverflowModLoaded() {
        Boolean cached = overflowModLoadedCached;
        if (cached != null) {
            return cached;
        }
        boolean loaded = false;
        try {
            FabricLoader loader = FabricLoader.getInstance();
            loaded = loader != null
                    && (loader.isModLoaded("overflowanimations") || loader.isModLoaded("overflow"));
        } catch (Throwable ignored) {
            loaded = false;
        }
        overflowModLoadedCached = loaded;
        return loaded;
    }

    private static void ensureOverflowAccessorsInitialized() {
        if (overflowAccessorsInitialized) {
            return;
        }
        overflowAccessorsInitialized = true;
        try {
            ClassLoader cl = PolydiumSkyFarPlaneProbe.class.getClassLoader();
            Class<?> cfgClass = Class.forName(OVERFLOW_CONFIG_CLASS, false, cl);
            for (String methodName : new String[] {"instance", "getInstance"}) {
                try {
                    mOverflowConfigInstance = cfgClass.getMethod(methodName);
                    break;
                } catch (Throwable ignored) {
                }
            }
            if (mOverflowConfigInstance == null) {
                for (String fieldName : new String[] {"INSTANCE", "instance"}) {
                    Field f = findField(cfgClass, fieldName);
                    if (f != null) {
                        fOverflowConfigInstance = f;
                        break;
                    }
                }
            }
            Object cfg = readOverflowConfigInstance();
            if (cfg == null) {
                return;
            }
            Class<?> liveCfgCls = cfg.getClass();
            fOverflowEnabled = findBoolField(liveCfgCls, "enabled");
            mOverflowEnabled = fOverflowEnabled == null ? findBoolMethod(liveCfgCls, "isEnabled") : null;

            fOverflowOther = findFieldHierarchy(liveCfgCls, "other");
            mOverflowOther = fOverflowOther == null ? findNoArgMethod(liveCfgCls, "getOther") : null;
            Object other = readCachedObject(cfg, fOverflowOther, mOverflowOther);
            if (other != null) {
                Class<?> otherCls = other.getClass();
                fOverflowOtherEnabled = findBoolField(otherCls, "enabled");
                mOverflowOtherEnabled = fOverflowOtherEnabled == null ? findBoolMethod(otherCls, "isEnabled") : null;
                fOverflowPlanarSkyFog = findBoolField(otherCls, "planarSkyFog");
                if (fOverflowPlanarSkyFog == null) {
                    mOverflowPlanarSkyFog = findBoolMethod(otherCls, "planarSkyFog", "isPlanarSkyFog", "getPlanarSkyFog");
                }
                if (fOverflowPlanarSkyFog != null || mOverflowPlanarSkyFog != null) {
                    overflowPlanarDirectOnConfig = false;
                    return;
                }
            }
            fOverflowPlanarSkyFog = findBoolField(liveCfgCls, "planarSkyFog");
            if (fOverflowPlanarSkyFog == null) {
                mOverflowPlanarSkyFog = findBoolMethod(liveCfgCls, "planarSkyFog", "isPlanarSkyFog", "getPlanarSkyFog");
            }
            overflowPlanarDirectOnConfig = (fOverflowPlanarSkyFog != null || mOverflowPlanarSkyFog != null);
        } catch (Throwable ignored) {
        }
    }

    private static Object readOverflowConfigInstance() {
        try {
            if (mOverflowConfigInstance != null) {
                return mOverflowConfigInstance.invoke(null);
            }
            if (fOverflowConfigInstance != null) {
                return fOverflowConfigInstance.get(null);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Object readCachedObject(Object target, Field f, Method m) {
        try {
            if (f != null) {
                return f.get(target);
            }
            if (m != null) {
                return m.invoke(target);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Boolean readCachedBool(Object target, Field f, Method m) {
        try {
            Object v = f != null ? f.get(target) : (m != null ? m.invoke(target) : null);
            return v instanceof Boolean b ? b : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field findFieldHierarchy(Class<?> cls, String name) {
        for (Class<?> cur = cls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Field findBoolField(Class<?> cls, String name) {
        Field f = findFieldHierarchy(cls, name);
        if (f != null && (f.getType() == boolean.class || f.getType() == Boolean.class)) {
            return f;
        }
        return null;
    }

    private static Method findNoArgMethod(Class<?> cls, String name) {
        try {
            return cls.getMethod(name);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findBoolMethod(Class<?> cls, String... names) {
        for (String name : names) {
            try {
                Method m = cls.getMethod(name);
                if (m.getReturnType() == boolean.class || m.getReturnType() == Boolean.class) {
                    return m;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Method findMethod(Class<?> cls, String name) {
        try {
            Method m = cls.getDeclaredMethod(name);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field findField(Class<?> cls, String name) {
        try {
            Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean invokeBool(Method m, boolean fallback) {
        if (m == null) {
            return fallback;
        }
        try {
            Object res = m.invoke(null);
            return res instanceof Boolean b ? b : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static boolean readBool(Field f, boolean fallback) {
        if (f == null) {
            return fallback;
        }
        try {
            Object res = f.get(null);
            return res instanceof Boolean b ? b : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static Object readObject(Field f) {
        if (f == null) {
            return null;
        }
        try {
            return f.get(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static String formatDiagnostic(Snapshot snap, boolean borealiumTakeover) {
        if (snap == null) {
            return "DeferredSky probe: snapshot=null";
        }
        return "DeferredSky probe: polydiumPresent=" + snap.polydiumPresent()
                + ", hasDeferred=" + snap.polydiumHasDeferred()
                + ", toggle=" + snap.polydiumToggleDeferredSky()
                + ", overflow=" + snap.overflowFlag()
                + ", overflowReflFailed=" + snap.overflowReflectionFailed()
                + ", overflowBlocked=" + snap.overflowSkyOverTerrain()
                + ", versefallBlocked=" + snap.versefallSkyOverTerrain()
                + ", allPatched=" + snap.allPatched()
                + ", skyboxifyFarSky=" + snap.skyboxifyFarSky()
                + ", skyMod=" + snap.skyMod()
                + ", overflowPlanarSkyFog=" + snap.overflowPlanarSkyFogState()
                + ", borealiumTakeover=" + borealiumTakeover;
    }

    public static void setSnapshotOverrideForTesting(Snapshot override) {
        snapshotOverrideForTesting = override;
    }

    public static void setOverflowStateOverrideForTesting(PlanarSkyFogState override) {
        overflowStateOverrideForTesting = override;
    }

    public static void resetForTesting() {
        snapshotOverrideForTesting = null;
        overflowStateOverrideForTesting = null;
        initialized = false;
        polydiumAvailable = false;
        mHasDeferred = null;
        mOverflowSkyOverTerrain = null;
        mVersefallSkyOverTerrain = null;
        mAllPatched = null;
        fOverflow = null;
        fOverflowSkyOptions = null;
        fSkyMod = null;
        fToggleDeferredSky = null;
        mSkyboxifyFarSky = null;
        overflowModLoadedCached = null;
        overflowAccessorsInitialized = false;
        mOverflowConfigInstance = null;
        fOverflowConfigInstance = null;
        fOverflowOther = null;
        mOverflowOther = null;
        fOverflowPlanarSkyFog = null;
        mOverflowPlanarSkyFog = null;
        fOverflowEnabled = null;
        mOverflowEnabled = null;
        fOverflowOtherEnabled = null;
        mOverflowOtherEnabled = null;
        overflowPlanarDirectOnConfig = false;
    }
}
