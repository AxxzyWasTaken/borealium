package org.aurora.borealium.compat;

import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import org.aurora.borealium.BorealiumMod;
import org.aurora.borealium.api.BorealiumMetrics;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * Modpack compatibility matrix detecting companion optimization, UI, and shader mods,
 * verifying Sodium >= 0.9.0, and dynamically reflecting Iris shader pack state into
 * {@link BorealiumMetrics#INSTANCE}.
 */
public final class ModCompatMatrix {
    public static final String MOD_SODIUM = "sodium";
    public static final String MOD_IRIS = "iris";
    public static final String MOD_POLYDIUM = "polydium";
    public static final String MOD_MIXIN_SQUARED = "mixinsquared";
    public static final String MOD_IMMEDIATELY_FAST = "immediatelyfast";
    public static final String MOD_SGVULKANITE = "sgvulkanite";
    public static final String MOD_GREEDY_MESHING = "greedy_meshing";
    public static final String MOD_BLINDSPOT = "blindspot";
    public static final String MOD_BADOPTIMIZATIONS = "badoptimizations";
    public static final String MOD_FABRIC_FLUIDS = "fabric-rendering-fluids-v1";
    public static final String MOD_ENTITY_CULLING = "entityculling";
    public static final String MOD_MORE_CULLING = "moreculling";
    public static final String MOD_OPTILEAVES = "optileaves";
    public static final String MOD_SODIUM_LEAF_CULLING = "sodiumleafculling";
    public static final String MOD_IXERIS = "ixeris";
    public static final String MOD_C2ME = "c2me";
    public static final String MOD_LITHIUM = "lithium";
    public static final String MOD_MODERNFIX = "modernfix";
    public static final String MOD_FERRITECORE = "ferritecore";
    public static final String MOD_DYNAMIC_FPS = "dynamic_fps";
    public static final String MOD_PARTICLE_CORE = "particle_core";
    public static final String MOD_ASYNC_PARTICLES = "asyncparticles";
    public static final String MOD_OVERFLOW_PARTICLES = "overflowparticles";
    public static final String MOD_BLUR = "blur";
    public static final String MOD_POLYBLUR = "polyblur";
    public static final String MOD_GNETUM = "gnetum";
    public static final String MOD_EXORDIUM = "exordium";
    public static final String MOD_TEKST = "tekst";
    public static final String MOD_CLOTH_CONFIG = "cloth-config";
    public static final String MOD_CLOTH_CONFIG_ALT = "cloth-config2";
    public static final String MOD_MODMENU = "modmenu";
    public static final String MOD_FAST_FRAMERATE = "fast-framerate";
    public static final String MOD_FAST_FRAMERATE_ALT = "fastframerate";
    public static final String MOD_FAST_FRAMERATE_SNAKE = "fast_framerate";
    public static final String MOD_FAST_IMAGE_FRAMES = "fastimageframes";
    // Wave 10C: external sign-text and block-entity meshing mods (auto-yield)
    public static final String MOD_SF_PLUS = "sf-plus";
    public static final String MOD_SIGNS_FASTER = "signs-faster";
    public static final String MOD_OBE = "obe";
    public static final String MOD_BETTER_BLOCK_ENTITIES = "betterblockentities";
    public static final String MOD_BBE = "bbe";
    public static final String MOD_ENHANCED_BLOCK_ENTITIES = "enhancedblockentities";
    public static final String MOD_EBE = "ebe";
    public static final String MOD_EBE_RELOADED = "ebe-reloaded";
    public static final String MOD_FASTCHEST = "fastchest";

    public static final int MIN_SODIUM_MAJOR = 0;
    public static final int MIN_SODIUM_MINOR = 9;
    public static final int MIN_SODIUM_PATCH = 0;

    private static final String IRIS_API_CLASS = "net.irisshaders.iris.api.v0.IrisApi";

    /**
     * Abstraction over {@link FabricLoader} so compatibility logic is 100% unit-testable.
     */
    public interface ModProbe {
        boolean isModLoaded(String modId);

        Optional<String> getModVersion(String modId);

        static ModProbe fabric() {
            FabricLoader loader = FabricLoader.getInstance();
            return new ModProbe() {
                @Override
                public boolean isModLoaded(String modId) {
                    return loader.isModLoaded(modId);
                }

                @Override
                public Optional<String> getModVersion(String modId) {
                    return loader.getModContainer(modId)
                            .map(ModContainer::getMetadata)
                            .map(meta -> meta.getVersion().getFriendlyString());
                }
            };
        }
    }

    private static volatile ModCompatMatrix instance;

    private final boolean sodium;
    private final String sodiumVersion;
    private final boolean sodiumVersionCompatible;
    private final boolean iris;
    private final boolean polydium;
    private final String polydiumVersion;
    private final Optional<String> polydiumVersionOpt;
    private final boolean mixinSquared;
    private final boolean immediatelyFast;
    private final boolean sgVulkanite;
    private final boolean greedyMeshing;
    private final boolean blindspot;
    private final boolean badOptimizations;
    private final boolean entityCulling;
    private final boolean moreCulling;
    private final boolean optiLeaves;
    private final boolean sodiumLeafCulling;
    private final boolean ixeris;
    private final boolean c2me;
    private final boolean lithium;
    private final boolean modernFix;
    private final boolean ferriteCore;
    private final boolean dynamicFps;
    private final boolean particleCore;
    private final boolean asyncParticles;
    private final boolean overflowParticles;
    private final boolean blur;
    private final boolean polyblur;
    private final boolean gnetum;
    private final boolean exordium;
    private final boolean tekst;
    private final boolean clothConfig;
    private final boolean modMenu;
    private final boolean fastFramerate;
    private final boolean sfPlus;
    private final boolean signsFaster;
    private final boolean obe;
    private final boolean betterBlockEntities;
    private final boolean bbe;
    private final boolean enhancedBlockEntities;
    private final boolean ebe;
    private final boolean ebeReloaded;
    private final boolean fastChest;
    private final List<String> detectedCompanionMods;
    private final BooleanSupplier irisShaderQuery;
    private final boolean polydiumAdditiveCoexistActive;
    private final boolean polydiumVulkanTakeoverActive;
    private final boolean polydiumLegacyVulkanActive;
    private final boolean polydiumOcclusionTakeoverActive;
    private final boolean polydiumSpirvCacheCancelled;
    private final boolean polydiumParticleTakeoverActive;

    private volatile boolean irisShaderActive;

    private ModCompatMatrix(ModProbe probe, BooleanSupplier irisQueryOverride) {
        this.sodium = probe.isModLoaded(MOD_SODIUM);
        this.sodiumVersion = this.sodium ? probe.getModVersion(MOD_SODIUM).orElse("unknown") : "absent";
        this.sodiumVersionCompatible = this.sodium && isSodiumVersionSupported(this.sodiumVersion);

        this.iris = probe.isModLoaded(MOD_IRIS);
        this.polydium = probe.isModLoaded(MOD_POLYDIUM);
        this.polydiumVersion = this.polydium ? probe.getModVersion(MOD_POLYDIUM).orElse("unknown") : "absent";
        this.polydiumVersionOpt = this.polydium ? Optional.of(this.polydiumVersion) : Optional.empty();
        this.mixinSquared = probe.isModLoaded(MOD_MIXIN_SQUARED);
        this.immediatelyFast = probe.isModLoaded(MOD_IMMEDIATELY_FAST);
        this.sgVulkanite = probe.isModLoaded(MOD_SGVULKANITE);
        this.greedyMeshing = probe.isModLoaded(MOD_GREEDY_MESHING);
        this.blindspot = probe.isModLoaded(MOD_BLINDSPOT);
        this.badOptimizations = probe.isModLoaded(MOD_BADOPTIMIZATIONS);
        this.entityCulling = probe.isModLoaded(MOD_ENTITY_CULLING);
        this.moreCulling = probe.isModLoaded(MOD_MORE_CULLING);
        this.optiLeaves = probe.isModLoaded(MOD_OPTILEAVES);
        this.sodiumLeafCulling = probe.isModLoaded(MOD_SODIUM_LEAF_CULLING);
        this.ixeris = probe.isModLoaded(MOD_IXERIS);
        this.c2me = probe.isModLoaded(MOD_C2ME);
        this.lithium = probe.isModLoaded(MOD_LITHIUM);
        this.modernFix = probe.isModLoaded(MOD_MODERNFIX);
        this.ferriteCore = probe.isModLoaded(MOD_FERRITECORE);
        this.dynamicFps = probe.isModLoaded(MOD_DYNAMIC_FPS);
        this.particleCore = probe.isModLoaded(MOD_PARTICLE_CORE);
        this.asyncParticles = probe.isModLoaded(MOD_ASYNC_PARTICLES);
        this.overflowParticles = probe.isModLoaded(MOD_OVERFLOW_PARTICLES);
        this.blur = probe.isModLoaded(MOD_BLUR);
        this.polyblur = probe.isModLoaded(MOD_POLYBLUR);
        this.gnetum = probe.isModLoaded(MOD_GNETUM);
        this.exordium = probe.isModLoaded(MOD_EXORDIUM);
        this.tekst = probe.isModLoaded(MOD_TEKST);
        this.clothConfig = probe.isModLoaded(MOD_CLOTH_CONFIG) || probe.isModLoaded(MOD_CLOTH_CONFIG_ALT);
        this.modMenu = probe.isModLoaded(MOD_MODMENU);
        this.fastFramerate = probe.isModLoaded(MOD_FAST_FRAMERATE)
                || probe.isModLoaded(MOD_FAST_FRAMERATE_ALT)
                || probe.isModLoaded(MOD_FAST_FRAMERATE_SNAKE)
                || probe.isModLoaded(MOD_FAST_IMAGE_FRAMES);
        this.sfPlus = probe.isModLoaded(MOD_SF_PLUS);
        this.signsFaster = probe.isModLoaded(MOD_SIGNS_FASTER);
        this.obe = probe.isModLoaded(MOD_OBE);
        this.betterBlockEntities = probe.isModLoaded(MOD_BETTER_BLOCK_ENTITIES);
        this.bbe = probe.isModLoaded(MOD_BBE);
        this.enhancedBlockEntities = probe.isModLoaded(MOD_ENHANCED_BLOCK_ENTITIES);
        this.ebe = probe.isModLoaded(MOD_EBE);
        this.ebeReloaded = probe.isModLoaded(MOD_EBE_RELOADED);
        this.fastChest = probe.isModLoaded(MOD_FASTCHEST);

        List<String> companions = new ArrayList<>();
        if (polydium) companions.add(MOD_POLYDIUM);
        if (immediatelyFast) companions.add(MOD_IMMEDIATELY_FAST);
        if (sgVulkanite) companions.add(MOD_SGVULKANITE);
        if (greedyMeshing) companions.add(MOD_GREEDY_MESHING);
        if (blindspot) companions.add(MOD_BLINDSPOT);
        if (badOptimizations) companions.add(MOD_BADOPTIMIZATIONS);
        if (entityCulling) companions.add(MOD_ENTITY_CULLING);
        if (moreCulling) companions.add(MOD_MORE_CULLING);
        if (optiLeaves) companions.add(MOD_OPTILEAVES);
        if (sodiumLeafCulling) companions.add(MOD_SODIUM_LEAF_CULLING);
        if (ixeris) companions.add(MOD_IXERIS);
        if (c2me) companions.add(MOD_C2ME);
        if (lithium) companions.add(MOD_LITHIUM);
        if (modernFix) companions.add(MOD_MODERNFIX);
        if (ferriteCore) companions.add(MOD_FERRITECORE);
        if (dynamicFps) companions.add(MOD_DYNAMIC_FPS);
        if (particleCore) companions.add(MOD_PARTICLE_CORE);
        if (asyncParticles) companions.add(MOD_ASYNC_PARTICLES);
        if (overflowParticles) companions.add(MOD_OVERFLOW_PARTICLES);
        if (blur) companions.add(MOD_BLUR);
        if (polyblur) companions.add(MOD_POLYBLUR);
        if (gnetum) companions.add(MOD_GNETUM);
        if (exordium) companions.add(MOD_EXORDIUM);
        if (tekst) companions.add(MOD_TEKST);
        if (fastFramerate) companions.add(MOD_FAST_FRAMERATE);
        if (sfPlus) companions.add(MOD_SF_PLUS);
        if (signsFaster) companions.add(MOD_SIGNS_FASTER);
        if (obe) companions.add(MOD_OBE);
        if (betterBlockEntities) companions.add(MOD_BETTER_BLOCK_ENTITIES);
        if (bbe) companions.add(MOD_BBE);
        if (enhancedBlockEntities) companions.add(MOD_ENHANCED_BLOCK_ENTITIES);
        if (ebe) companions.add(MOD_EBE);
        if (ebeReloaded) companions.add(MOD_EBE_RELOADED);
        if (fastChest) companions.add(MOD_FASTCHEST);
        this.detectedCompanionMods = Collections.unmodifiableList(companions);

        if (irisQueryOverride != null) {
            this.irisShaderQuery = irisQueryOverride;
        } else if (this.iris) {
            this.irisShaderQuery = createReflectiveIrisQuery();
        } else {
            this.irisShaderQuery = () -> false;
        }

        this.polydiumAdditiveCoexistActive = PolydiumCoexistPolicy.isAdditiveCoexistActive(
                this::isLoadedInSnapshot, this::versionInSnapshot);
        this.polydiumVulkanTakeoverActive = PolydiumCoexistPolicy.isVulkanTakeoverActive(
                this::isLoadedInSnapshot, this::versionInSnapshot);
        this.polydiumLegacyVulkanActive = this.polydium && !this.polydiumVulkanTakeoverActive;
        this.polydiumOcclusionTakeoverActive = PolydiumCoexistPolicy.isOcclusionTakeoverActive(
                this::isLoadedInSnapshot, this::versionInSnapshot);
        this.polydiumSpirvCacheCancelled = PolydiumCoexistPolicy.shouldCancelSpirvCache(
                this::isLoadedInSnapshot, this::versionInSnapshot);
        this.polydiumParticleTakeoverActive = this.polydiumAdditiveCoexistActive
                && PolydiumCoexistPolicy.shouldCancelParticleExtractMixins(this::isLoadedInSnapshot);

        refreshIrisStateInstance();
    }

    /**
     * Detects installed mods using {@link FabricLoader}, updates Iris state in
     * {@link BorealiumMetrics#INSTANCE}, and logs a crisp single-line summary.
     */
    public static synchronized ModCompatMatrix init() {
        ModCompatMatrix matrix = detect(ModProbe.fabric(), null);
        instance = matrix;
        BorealiumMod.LOGGER.info(matrix.formatSummaryLine());
        if (matrix.polydium) {
            BorealiumMod.LOGGER.info(PolydiumCoexistPolicy.formatStatusLine(
                    matrix.polydium,
                    matrix.mixinSquared,
                    matrix.polydiumVersion,
                    matrix::isLoadedInSnapshot));
            int plannedCancels = PolydiumCoexistPolicy.plannedCancelCount(
                    matrix::isLoadedInSnapshot,
                    id -> MOD_POLYDIUM.equals(id) ? Optional.of(matrix.polydiumVersion) : Optional.empty());
            if (plannedCancels > 0 && !PolydiumCoexistPolicy.isCancellerRegistered()) {
                BorealiumMod.LOGGER.warn(
                        "Polydium coexistence planned {} MixinSquared cancellations, but Borealium's "
                                + "MixinSquared canceller entrypoint was never instantiated!",
                        plannedCancels);
            }
        }
        if (matrix.sodium && !matrix.sodiumVersionCompatible) {
            BorealiumMod.LOGGER.warn("Detected Sodium {} (< 0.9.0); Borealium targets Sodium >= 0.9.0", matrix.sodiumVersion);
        }
        return matrix;
    }

    public static ModCompatMatrix detect(ModProbe probe, BooleanSupplier irisQueryOverride) {
        return new ModCompatMatrix(probe, irisQueryOverride);
    }

    public static ModCompatMatrix getInstance() {
        ModCompatMatrix current = instance;
        if (current != null) {
            return current;
        }
        synchronized (ModCompatMatrix.class) {
            if (instance == null) {
                instance = detect(ModProbe.fabric(), null);
            }
            return instance;
        }
    }

    /**
     * Installs a custom matrix instance (for testing or custom harnesses).
     */
    public static void setInstanceForTesting(ModCompatMatrix matrix) {
        instance = matrix;
    }

    /**
     * Parses a Sodium version string (e.g. "0.9.2+mc26.3", "0.9.0-beta.1", "1.0.0") and
     * verifies it is >= 0.9.0.
     */
    public static boolean isSodiumVersionSupported(String version) {
        if (version == null || version.isBlank()) {
            return false;
        }
        String core = version.trim();
        int plus = core.indexOf('+');
        if (plus >= 0) core = core.substring(0, plus);
        int dash = core.indexOf('-');
        if (dash >= 0) core = core.substring(0, dash);

        String[] parts = core.split("\\.");
        if (parts.length < 2) {
            return false;
        }
        try {
            int major = Integer.parseInt(parts[0]);
            int minor = Integer.parseInt(parts[1]);
            int patch = parts.length >= 3 ? Integer.parseInt(parts[2]) : 0;
            if (major != MIN_SODIUM_MAJOR) {
                return major > MIN_SODIUM_MAJOR;
            }
            if (minor != MIN_SODIUM_MINOR) {
                return minor > MIN_SODIUM_MINOR;
            }
            return patch >= MIN_SODIUM_PATCH;
        } catch (NumberFormatException e) {
            return false;
        }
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
                    Object result = isShaderPackInUseMethod.invoke(api);
                    return Boolean.TRUE.equals(result);
                } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
                    return false;
                }
            };
        } catch (ClassNotFoundException | NoSuchMethodException | LinkageError e) {
            BorealiumMod.LOGGER.warn("Iris detected but IrisApi reflection unavailable: {}", e.getMessage());
            return () -> false;
        }
    }

    // --- Instance accessors ---

    public boolean refreshIrisStateInstance() {
        boolean active = false;
        if (iris) {
            try {
                active = irisShaderQuery.getAsBoolean();
            } catch (RuntimeException | LinkageError e) {
                active = false;
            }
        }
        this.irisShaderActive = active;
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(active);
        return active;
    }

    public boolean sodiumDetected() { return sodium; }
    public String sodiumVersionString() { return sodiumVersion; }
    public boolean sodiumVersionOk() { return sodiumVersionCompatible; }
    public boolean irisDetected() { return iris; }
    public boolean irisShaderPackActive() { return irisShaderActive; }
    public boolean polydiumDetected() { return polydium; }
    public String polydiumVersionString() { return polydiumVersion; }
    public boolean mixinSquaredDetected() { return mixinSquared; }
    private boolean isLoadedInSnapshot(String modId) {
        if (modId == null) {
            return false;
        }
        return switch (modId) {
            case MOD_SODIUM -> sodium;
            case MOD_IRIS -> iris;
            case MOD_POLYDIUM -> polydium;
            case MOD_MIXIN_SQUARED -> mixinSquared;
            case MOD_SGVULKANITE -> sgVulkanite;
            case MOD_ASYNC_PARTICLES -> asyncParticles;
            case MOD_OVERFLOW_PARTICLES -> overflowParticles;
            case MOD_TEKST -> tekst;
            default -> false;
        };
    }
    private Optional<String> versionInSnapshot(String modId) {
        return MOD_POLYDIUM.equals(modId) ? this.polydiumVersionOpt : Optional.empty();
    }

    /**
     * Returns {@code true} iff audited Polydium coexistence (Mode 1 strictly additive or Mode 2
     * full Vulkan 1.4 TBDR takeover) is active.
     */
    public boolean isPolydiumAdditiveCoexistActive() {
        if (!PolydiumCoexistPolicy.hasTestOverrides()) {
            return this.polydiumAdditiveCoexistActive;
        }
        return PolydiumCoexistPolicy.isAdditiveCoexistActive(
                this::isLoadedInSnapshot, this::versionInSnapshot);
    }

    /**
     * Returns {@code true} iff Mode 2 full Vulkan 1.4 TBDR takeover
     * (default enabled unless {@code -Dborealium.polydiumVulkanTakeover=false}) is active on an
     * audited Polydium release.
     */
    public boolean isPolydiumVulkanTakeoverActive() {
        if (!PolydiumCoexistPolicy.hasTestOverrides()) {
            return this.polydiumVulkanTakeoverActive;
        }
        return PolydiumCoexistPolicy.isVulkanTakeoverActive(
                this::isLoadedInSnapshot, this::versionInSnapshot);
    }

    /**
     * Returns {@code true} when Polydium is loaded and Borealium is NOT in Mode 2 Vulkan takeover
     * (i.e. Polydium owns the RenderPearl Vulkan command-encoder / render-pass / deferral core).
     */
    public boolean isPolydiumLegacyVulkanActive() {
        if (!PolydiumCoexistPolicy.hasTestOverrides()) {
            return this.polydiumLegacyVulkanActive;
        }
        return polydium && !isPolydiumVulkanTakeoverActive();
    }

    /**
     * Returns {@code true} iff {@code -Dborealium.polydiumOcclusionTakeover=true} is active on an
     * audited Polydium release (cancelling Polydium's 13 {@code OcclusionCuller} mixins).
     */
    public boolean isPolydiumOcclusionTakeoverActive() {
        if (!PolydiumCoexistPolicy.hasTestOverrides()) {
            return this.polydiumOcclusionTakeoverActive;
        }
        return PolydiumCoexistPolicy.isOcclusionTakeoverActive(
                this::isLoadedInSnapshot, this::versionInSnapshot);
    }

    /**
     * Returns {@code true} iff Polydium's {@code MixinSpirvCache} was cancelled in favor of
     * Borealium's driver-keyed {@code SpirvDiskCache} (active in both Mode 1 and Mode 2).
     */
    public boolean isPolydiumSpirvCacheCancelled() {
        if (!PolydiumCoexistPolicy.hasTestOverrides()) {
            return this.polydiumSpirvCacheCancelled;
        }
        return PolydiumCoexistPolicy.shouldCancelSpirvCache(
                this::isLoadedInSnapshot, this::versionInSnapshot);
    }

    public boolean isPolydiumParticleTakeoverActive() {
        if (!PolydiumCoexistPolicy.hasTestOverrides()) {
            return this.polydiumParticleTakeoverActive;
        }
        return isPolydiumAdditiveCoexistActive()
                && PolydiumCoexistPolicy.shouldCancelParticleExtractMixins(this::isLoadedInSnapshot);
    }
    public boolean immediatelyFastDetected() { return immediatelyFast; }
    public boolean sgVulkaniteDetected() { return sgVulkanite; }
    public boolean greedyMeshingDetected() { return greedyMeshing; }
    public boolean blindspotDetected() { return blindspot; }
    public boolean badOptimizationsDetected() { return badOptimizations; }
    public boolean entityCullingDetected() { return entityCulling; }
    public boolean moreCullingDetected() { return moreCulling; }
    public boolean optiLeavesDetected() { return optiLeaves; }
    public boolean sodiumLeafCullingDetected() { return sodiumLeafCulling; }
    public boolean ixerisDetected() { return ixeris; }
    public boolean c2meDetected() { return c2me; }
    public boolean lithiumDetected() { return lithium; }
    public boolean modernFixDetected() { return modernFix; }
    public boolean ferriteCoreDetected() { return ferriteCore; }
    public boolean dynamicFpsDetected() { return dynamicFps; }
    public boolean particleCoreDetected() { return particleCore; }
    public boolean asyncParticlesDetected() { return asyncParticles; }
    public boolean overflowParticlesDetected() { return overflowParticles; }
    public boolean blurDetected() { return blur; }
    public boolean polyblurDetected() { return polyblur; }
    public boolean blurModDetected() { return blur || polyblur; }
    public boolean gnetumDetected() { return gnetum; }
    public boolean exordiumDetected() { return exordium; }
    public boolean tekstDetected() { return tekst; }
    public boolean externalHudModDetected() { return gnetum || exordium; }
    public boolean clothConfigDetected() { return clothConfig; }
    public boolean modMenuDetected() { return modMenu; }
    public boolean fastFramerateDetected() { return fastFramerate; }
    public boolean sfPlusDetected() { return sfPlus; }
    public boolean signsFasterDetected() { return signsFaster; }
    public boolean externalSignOptModDetected() { return sfPlus || signsFaster; }
    public boolean obeDetected() { return obe; }
    public boolean betterBlockEntitiesDetected() { return betterBlockEntities; }
    public boolean bbeDetected() { return bbe; }
    public boolean enhancedBlockEntitiesDetected() { return enhancedBlockEntities; }
    public boolean ebeDetected() { return ebe; }
    public boolean ebeReloadedDetected() { return ebeReloaded; }
    public boolean fastChestDetected() { return fastChest; }
    public boolean externalBlockEntityMeshModDetected() {
        return obe || betterBlockEntities || bbe || enhancedBlockEntities || ebe || ebeReloaded || fastChest;
    }
    public List<String> companionMods() { return detectedCompanionMods; }

    public Map<String, Boolean> snapshotMap() {
        Map<String, Boolean> map = new LinkedHashMap<>();
        map.put(MOD_SODIUM, sodium);
        map.put(MOD_IRIS, iris);
        map.put(MOD_POLYDIUM, polydium);
        map.put(MOD_IMMEDIATELY_FAST, immediatelyFast);
        map.put(MOD_SGVULKANITE, sgVulkanite);
        map.put(MOD_GREEDY_MESHING, greedyMeshing);
        map.put(MOD_BLINDSPOT, blindspot);
        map.put(MOD_BADOPTIMIZATIONS, badOptimizations);
        map.put(MOD_ENTITY_CULLING, entityCulling);
        map.put(MOD_MORE_CULLING, moreCulling);
        map.put(MOD_OPTILEAVES, optiLeaves);
        map.put(MOD_SODIUM_LEAF_CULLING, sodiumLeafCulling);
        map.put(MOD_IXERIS, ixeris);
        map.put(MOD_C2ME, c2me);
        map.put(MOD_LITHIUM, lithium);
        map.put(MOD_MODERNFIX, modernFix);
        map.put(MOD_FERRITECORE, ferriteCore);
        map.put(MOD_DYNAMIC_FPS, dynamicFps);
        map.put(MOD_PARTICLE_CORE, particleCore);
        map.put(MOD_ASYNC_PARTICLES, asyncParticles);
        map.put(MOD_OVERFLOW_PARTICLES, overflowParticles);
        map.put(MOD_BLUR, blur);
        map.put(MOD_POLYBLUR, polyblur);
        map.put(MOD_GNETUM, gnetum);
        map.put(MOD_EXORDIUM, exordium);
        map.put(MOD_TEKST, tekst);
        map.put(MOD_CLOTH_CONFIG, clothConfig);
        map.put(MOD_MODMENU, modMenu);
        map.put(MOD_FAST_FRAMERATE, fastFramerate);
        map.put(MOD_SF_PLUS, sfPlus);
        map.put(MOD_SIGNS_FASTER, signsFaster);
        map.put(MOD_OBE, obe);
        map.put(MOD_BETTER_BLOCK_ENTITIES, betterBlockEntities);
        map.put(MOD_BBE, bbe);
        map.put(MOD_ENHANCED_BLOCK_ENTITIES, enhancedBlockEntities);
        map.put(MOD_EBE, ebe);
        map.put(MOD_EBE_RELOADED, ebeReloaded);
        map.put(MOD_FASTCHEST, fastChest);
        return Collections.unmodifiableMap(map);
    }

    public String formatSummaryLine() {
        String sodiumStatus = sodium
                ? (sodiumVersion + (sodiumVersionCompatible ? " (ok)" : " (<0.9.0!)"))
                : "missing";
        String irisStatus = iris
                ? (irisShaderActive ? "yes (shaderpack=ACTIVE, deferring TBDR shaders)" : "yes (shaderpack=off)")
                : "no";
        String uiStatus = "cloth-config=" + (clothConfig ? "yes" : "no")
                + ", modmenu=" + (modMenu ? "yes" : "no");
        String companions = detectedCompanionMods.isEmpty()
                ? "none"
                : String.join(", ", detectedCompanionMods);
        return "Borealium compat: sodium=" + sodiumStatus
                + " | iris=" + irisStatus
                + " | ui=[" + uiStatus + "]"
                + " | pack=[" + companions + "]";
    }

    // --- Static convenience helpers (public Track 9 API for all other tracks) ---

    public static boolean isIrisShaderActive() {
        return getInstance().refreshIrisStateInstance();
    }

    public static boolean refreshIrisState() {
        return getInstance().refreshIrisStateInstance();
    }

    public static boolean hasSodium() { return getInstance().sodiumDetected(); }
    public static String sodiumVersion() { return getInstance().sodiumVersionString(); }
    public static boolean isSodiumVersionCompatible() { return getInstance().sodiumVersionOk(); }
    public static boolean hasIris() { return getInstance().irisDetected(); }
    public static boolean hasPolydium() { return getInstance().polydiumDetected(); }
    public static boolean hasImmediatelyFast() { return getInstance().immediatelyFastDetected(); }
    public static boolean hasSgVulkanite() { return getInstance().sgVulkaniteDetected(); }
    public static boolean hasGreedyMeshing() { return getInstance().greedyMeshingDetected(); }
    public static boolean hasBlindspot() { return getInstance().blindspotDetected(); }
    public static boolean hasBadOptimizations() { return getInstance().badOptimizationsDetected(); }
    public static boolean isSgVulkaniteLoaded() { return hasSgVulkanite(); }
    public static boolean isGreedyMeshingLoaded() { return hasGreedyMeshing(); }
    public static boolean isBlindspotLoaded() { return hasBlindspot(); }
    public static boolean hasEntityCulling() { return getInstance().entityCullingDetected(); }
    public static boolean hasMoreCulling() { return getInstance().moreCullingDetected(); }
    public static boolean hasOptiLeaves() { return getInstance().optiLeavesDetected(); }
    public static boolean hasSodiumLeafCulling() { return getInstance().sodiumLeafCullingDetected(); }
    public static boolean hasIxeris() { return getInstance().ixerisDetected(); }
    public static boolean hasC2me() { return getInstance().c2meDetected(); }
    public static boolean hasLithium() { return getInstance().lithiumDetected(); }
    public static boolean hasModernFix() { return getInstance().modernFixDetected(); }
    public static boolean hasFerriteCore() { return getInstance().ferriteCoreDetected(); }
    public static boolean hasDynamicFps() { return getInstance().dynamicFpsDetected(); }
    public static boolean hasParticleCore() { return getInstance().particleCoreDetected(); }
    public static boolean hasAsyncParticles() { return getInstance().asyncParticlesDetected(); }
    public static boolean hasOverflowParticles() { return getInstance().overflowParticlesDetected(); }
    public static boolean hasBlurMod() { return getInstance().blurModDetected(); }
    public static boolean hasGnetum() { return getInstance().gnetumDetected(); }
    public static boolean hasExordium() { return getInstance().exordiumDetected(); }
    public static boolean hasTekst() { return getInstance().tekstDetected(); }
    public static boolean hasExternalHudMod() { return getInstance().externalHudModDetected(); }
    public static boolean hasClothConfig() { return getInstance().clothConfigDetected(); }
    public static boolean hasModMenu() { return getInstance().modMenuDetected(); }
    public static boolean hasFastFramerate() { return getInstance().fastFramerateDetected(); }

    /**
     * Checks whether {@code fast-framerate} ({@code fastframerate} / {@code fast_framerate} /
     * {@code fastimageframes}) is loaded without failing in offline/unit-test environments.
     */
    public static boolean hasFastFramerateSafe() {
        ModCompatMatrix current = instance;
        if (current != null) {
            return current.fastFramerate;
        }
        return isModLoadedSafe(MOD_FAST_FRAMERATE)
                || isModLoadedSafe(MOD_FAST_FRAMERATE_ALT)
                || isModLoadedSafe(MOD_FAST_FRAMERATE_SNAKE)
                || isModLoadedSafe(MOD_FAST_IMAGE_FRAMES);
    }

    public static boolean hasExternalSignOptMod() { return getInstance().externalSignOptModDetected(); }
    public static boolean hasExternalBlockEntityMeshMod() { return getInstance().externalBlockEntityMeshModDetected(); }

    /**
     * Checks whether SGVulkanite was detected if {@link ModCompatMatrix} has already been
     * initialized, without touching {@link FabricLoader} in offline test environments.
     */
    public static boolean hasSgVulkaniteIfInitialized() {
        ModCompatMatrix current = instance;
        return current != null && current.sgVulkanite;
    }

    /**
     * Checks whether Polydium was detected if {@link ModCompatMatrix} has already been
     * initialized, without touching {@link FabricLoader} in offline test environments.
     */
    public static boolean hasPolydiumIfInitialized() {
        ModCompatMatrix current = instance;
        return current != null && current.polydium;
    }

    /**
     * Checks whether greedy_meshing was detected if {@link ModCompatMatrix} has already been
     * initialized, without touching {@link FabricLoader} in offline test environments.
     */
    public static boolean hasGreedyMeshingIfInitialized() {
        ModCompatMatrix current = instance;
        return current != null && current.greedyMeshing;
    }

    /**
     * Checks whether Polydium was detected without failing in offline/unit-test environments.
     * Uses the initialized {@link ModCompatMatrix} snapshot when present and falls back to a
     * guarded {@link FabricLoader} check otherwise.
     */
    public static boolean hasPolydiumSafe() {
        ModCompatMatrix current = instance;
        if (current != null) {
            return current.polydium;
        }
        return isModLoadedSafe(MOD_POLYDIUM);
    }

    /**
     * Returns {@code true} iff Polydium is loaded and Borealium's coexistence (Mode 1 or Mode 2)
     * is active.
     */
    public static boolean isPolydiumAdditiveCoexistActiveSafe() {
        ModCompatMatrix current = instance;
        if (current != null) {
            return current.isPolydiumAdditiveCoexistActive();
        }
        return PolydiumCoexistPolicy.isAdditiveCoexistActive(ModCompatMatrix::isModLoadedSafe);
    }

    /**
     * Returns {@code true} iff Mode 2 full Vulkan 1.4 TBDR takeover is active.
     */
    public static boolean isPolydiumVulkanTakeoverActiveSafe() {
        ModCompatMatrix current = instance;
        if (current != null) {
            return current.isPolydiumVulkanTakeoverActive();
        }
        return PolydiumCoexistPolicy.isVulkanTakeoverActive(ModCompatMatrix::isModLoadedSafe);
    }

    /**
     * Returns {@code true} when Polydium is loaded and Mode 2 Vulkan takeover is NOT active.
     */
    public static boolean isPolydiumLegacyVulkanActiveSafe() {
        ModCompatMatrix current = instance;
        if (current != null) {
            return current.isPolydiumLegacyVulkanActive();
        }
        return hasPolydiumSafe() && !isPolydiumVulkanTakeoverActiveSafe();
    }

    /**
     * Returns {@code true} iff opt-in Polydium occlusion takeover is active.
     */
    public static boolean isPolydiumOcclusionTakeoverActiveSafe() {
        ModCompatMatrix current = instance;
        if (current != null) {
            return current.isPolydiumOcclusionTakeoverActive();
        }
        return PolydiumCoexistPolicy.isOcclusionTakeoverActive(ModCompatMatrix::isModLoadedSafe);
    }

    /**
     * Returns {@code true} iff Polydium's {@code MixinSpirvCache} is cancelled (Mode 1 and Mode 2).
     */
    public static boolean isPolydiumSpirvCacheCancelledSafe() {
        ModCompatMatrix current = instance;
        if (current != null) {
            return current.isPolydiumSpirvCacheCancelled();
        }
        return PolydiumCoexistPolicy.shouldCancelSpirvCache(ModCompatMatrix::isModLoadedSafe);
    }

    /**
     * Checks whether {@code overflowparticles} is loaded without failing in offline/unit-test
     * environments.
     */
    public static boolean hasOverflowParticlesSafe() {
        ModCompatMatrix current = instance;
        if (current != null) {
            return current.overflowParticles;
        }
        return isModLoadedSafe(MOD_OVERFLOW_PARTICLES);
    }

    /**
     * Checks whether a blur post-process mod ({@code blur} or {@code polyblur}) is loaded
     * without failing in offline/unit-test environments.
     */
    public static boolean hasBlurModSafe() {
        ModCompatMatrix current = instance;
        if (current != null) {
            return current.blur || current.polyblur;
        }
        return isModLoadedSafe(MOD_BLUR) || isModLoadedSafe(MOD_POLYBLUR);
    }

    /**
     * Checks whether an external offscreen HUD caching mod ({@code gnetum} or {@code exordium})
     * is loaded without failing in offline/unit-test environments.
     */
    public static boolean hasExternalHudModSafe() {
        ModCompatMatrix current = instance;
        if (current != null) {
            return current.gnetum || current.exordium;
        }
        return isModLoadedSafe(MOD_GNETUM) || isModLoadedSafe(MOD_EXORDIUM);
    }

    /**
     * Checks whether {@code tekst} is loaded without failing in offline/unit-test environments.
     */
    public static boolean hasTekstSafe() {
        ModCompatMatrix current = instance;
        if (current != null) {
            return current.tekst;
        }
        return isModLoadedSafe(MOD_TEKST);
    }

    /**
     * Checks whether {@code ixeris} is loaded without failing in offline/unit-test environments.
     */
    public static boolean hasIxerisSafe() {
        ModCompatMatrix current = instance;
        if (current != null) {
            return current.ixeris;
        }
        return isModLoadedSafe(MOD_IXERIS);
    }

    /**
     * Checks whether {@code immediatelyfast} is loaded without failing in offline/unit-test environments.
     */
    public static boolean hasImmediatelyFastSafe() {
        ModCompatMatrix current = instance;
        if (current != null) {
            return current.immediatelyFast;
        }
        return isModLoadedSafe(MOD_IMMEDIATELY_FAST);
    }

    private static boolean isModLoadedSafe(String modId) {
        try {
            FabricLoader loader = FabricLoader.getInstance();
            return loader != null && loader.isModLoaded(modId);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Safe helper for meshing workers that checks {@link #shouldDeferGreedyMerge()} when
     * initialized and falls back to a guarded {@link FabricLoader} probe without failing in
     * headless/unit-test environments.
     */
    public static boolean shouldDeferGreedyMergeSafe() {
        ModCompatMatrix current = instance;
        if (current != null) {
            return current.greedyMeshing;
        }
        return isModLoadedSafe(MOD_GREEDY_MESHING);
    }

    public static boolean shouldDeferTbdrShaders() { return isIrisShaderActive(); }
    public static boolean shouldDeferEntityCulling() { return hasEntityCulling(); }
    public static boolean shouldDeferImmediateBatching() { return hasImmediatelyFast(); }
    public static boolean shouldDeferBlockFaceCulling() { return hasMoreCulling(); }
    public static boolean shouldDeferGreedyMerge() { return hasGreedyMeshing(); }
    public static boolean shouldDeferRenderPearlVulkanHooks() { return isPolydiumLegacyVulkanActiveSafe(); }
    public static boolean hasShaderDiscardMod() { return hasSgVulkanite(); }

    /**
     * Checks whether an external sign-text optimization mod ({@code sf-plus} or
     * {@code signs-faster}) is loaded without failing in offline/unit-test environments.
     */
    public static boolean hasExternalSignOptModSafe() {
        ModCompatMatrix current = instance;
        if (current != null) {
            return current.externalSignOptModDetected();
        }
        return isModLoadedSafe(MOD_SF_PLUS) || isModLoadedSafe(MOD_SIGNS_FASTER);
    }

    /**
     * Checks whether an external block-entity meshing mod ({@code obe},
     * {@code betterblockentities}, {@code bbe}, {@code enhancedblockentities}, {@code ebe},
     * {@code ebe-reloaded}, or {@code fastchest}) is loaded without failing in offline/unit-test
     * environments.
     */
    public static boolean hasExternalBlockEntityMeshModSafe() {
        ModCompatMatrix current = instance;
        if (current != null) {
            return current.externalBlockEntityMeshModDetected();
        }
        return isModLoadedSafe(MOD_OBE)
                || isModLoadedSafe(MOD_BETTER_BLOCK_ENTITIES)
                || isModLoadedSafe(MOD_BBE)
                || isModLoadedSafe(MOD_ENHANCED_BLOCK_ENTITIES)
                || isModLoadedSafe(MOD_EBE)
                || isModLoadedSafe(MOD_EBE_RELOADED)
                || isModLoadedSafe(MOD_FASTCHEST);
    }

    public static boolean shouldDeferSignFastPath() { return hasExternalSignOptModSafe(); }
    public static boolean shouldDeferBlockEntityFastPath() { return hasExternalBlockEntityMeshModSafe(); }
}
