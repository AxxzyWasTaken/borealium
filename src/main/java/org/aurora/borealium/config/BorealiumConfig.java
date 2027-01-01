package org.aurora.borealium.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import net.fabricmc.loader.api.FabricLoader;
import org.aurora.borealium.BorealiumMod;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumServices;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

/**
 * Persistent JSON configuration for Borealium with built-in presets, strict bounds clamping,
 * corrupt-JSON recovery, atomic saves, and lock-free reads through {@link BorealiumConfigView}.
 */
public final class BorealiumConfig implements BorealiumConfigView {
    public static final int SCHEMA_VERSION = 1;
    public static final int MIN_STAGING_RING_MIB = 16;
    public static final int MAX_STAGING_RING_MIB = 256;
    public static final int DEFAULT_STAGING_RING_MIB = 64;
    public static final int MAX_FPS_STAGING_RING_MIB = 96;

    public static final int MIN_CHUNK_BUILDER_THREADS = 0;
    public static final int MAX_CHUNK_BUILDER_THREADS = 32;
    public static final int DEFAULT_CHUNK_BUILDER_THREADS = 0;

    public static final String CONFIG_FILE_NAME = "borealium.json";

    private static final Gson GSON = new GsonBuilder()
            .setPrettyPrinting()
            .disableHtmlEscaping()
            .create();

    private static volatile BorealiumConfig instance;
    private static volatile Path activeConfigPath;

    private volatile int schemaVersion = SCHEMA_VERSION;
    private volatile BorealiumPreset preset = BorealiumPreset.BALANCED;
    private volatile BorealiumPreset lastActivePreset = BorealiumPreset.BALANCED;

    private volatile boolean enabled;
    private volatile boolean tbdrShaderOpt;
    private volatile boolean fastNearestSampling;
    private volatile boolean fp16ShaderMath;
    private volatile boolean earlyFragmentTests;
    private volatile boolean neonQuadOptimizer;
    private volatile boolean greedyQuadMerging;
    private volatile boolean umaZeroCopyStaging;
    private volatile int stagingRingMiB;
    private volatile boolean frontToBackSorting;
    private volatile boolean tightAabbCulling;
    private volatile boolean vulkanHiZCulling;
    private volatile boolean indirectBatchConsolidation;
    private volatile boolean pCoreThreadPinning;
    private volatile int chunkBuilderThreadsOverride;
    private volatile boolean entityParticleOpt;
    private volatile boolean aggressiveParticleLod;
    private volatile boolean f3TelemetryOverlay;
    private volatile boolean phase2VulkanOpt;
    private volatile boolean phase2UmaOpt;
    private volatile boolean phase2SchedOpt;
    private volatile boolean phase2SoftwareHiZ;
    private volatile boolean phase2ShaderOpt;
    private volatile boolean terrainSpirvOpt;
    private volatile boolean innerLeafSolidDemotion;
    private volatile boolean circularRenderDistance;
    private volatile boolean nativeCommandStream;
    private volatile boolean uncappedWaylandPresent;
    private volatile boolean asyncSwapchainPresent;

    public BorealiumConfig() {
        applyPreset(BorealiumPreset.BALANCED);
    }

    /**
     * Initializes the singleton config from Fabric's config directory and registers it
     * with {@link BorealiumServices#setConfig(BorealiumConfigView)}.
     */
    public static synchronized BorealiumConfig init() {
        Path configPath = defaultConfigPath();
        return init(configPath);
    }

    /**
     * Initializes the singleton config from an explicit path (also used by tests).
     */
    public static synchronized BorealiumConfig init(Path configPath) {
        activeConfigPath = configPath;
        BorealiumConfig loaded = loadFrom(configPath);
        instance = loaded;
        BorealiumServices.setConfig(loaded);
        if (configPath != null && !Files.exists(configPath)) {
            loaded.saveToQuietly(configPath);
        }
        return loaded;
    }

    public static BorealiumConfig getInstance() {
        BorealiumConfig current = instance;
        if (current != null) {
            return current;
        }
        synchronized (BorealiumConfig.class) {
            if (instance == null) {
                instance = new BorealiumConfig();
                BorealiumServices.setConfig(instance);
            }
            return instance;
        }
    }

    public static Path defaultConfigPath() {
        return FabricLoader.getInstance().getConfigDir().resolve(CONFIG_FILE_NAME);
    }

    public static BorealiumConfig loadFrom(Path path) {
        if (path == null || !Files.exists(path)) {
            return new BorealiumConfig();
        }
        try {
            String raw = Files.readString(path, StandardCharsets.UTF_8);
            return fromJson(raw);
        } catch (IOException | RuntimeException e) {
            BorealiumMod.LOGGER.warn("Failed to read {}, falling back to BALANCED defaults: {}", path, e.getMessage());
            return new BorealiumConfig();
        }
    }

    public static BorealiumConfig fromJson(String rawJson) {
        BorealiumConfig cfg = new BorealiumConfig();
        if (rawJson == null || rawJson.isBlank()) {
            return cfg;
        }
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(rawJson);
        } catch (JsonParseException | IllegalStateException e) {
            BorealiumMod.LOGGER.warn("Corrupted Borealium config JSON, falling back to defaults: {}", e.getMessage());
            return cfg;
        }
        if (parsed == null || !parsed.isJsonObject()) {
            BorealiumMod.LOGGER.warn("Borealium config JSON root is not an object, falling back to defaults");
            return cfg;
        }

        JsonObject obj = parsed.getAsJsonObject();

        // Start from the declared preset baseline so partial JSON files behave predictably.
        String presetName = readString(obj, "preset");
        if (presetName != null) {
            cfg.applyPreset(BorealiumPreset.fromName(presetName));
        }

        String lastActiveName = readString(obj, "lastActivePreset");
        if (lastActiveName != null) {
            BorealiumPreset last = BorealiumPreset.fromName(lastActiveName);
            if (last != BorealiumPreset.DISABLED) {
                cfg.lastActivePreset = last;
            }
        }

        Integer schema = readInt(obj, "schemaVersion");
        if (schema != null) {
            cfg.schemaVersion = Math.max(1, schema);
        }

        Boolean enabledVal = readBoolean(obj, "enabled");
        if (enabledVal != null) cfg.enabled = enabledVal;

        Boolean tbdrVal = readBoolean(obj, "tbdrShaderOpt");
        if (tbdrVal != null) cfg.tbdrShaderOpt = tbdrVal;

        Boolean nearestVal = readBoolean(obj, "fastNearestSampling");
        if (nearestVal != null) cfg.fastNearestSampling = nearestVal;

        Boolean fp16Val = readBoolean(obj, "fp16ShaderMath");
        if (fp16Val != null) cfg.fp16ShaderMath = fp16Val;

        Boolean earlyZVal = readBoolean(obj, "earlyFragmentTests");
        if (earlyZVal != null) cfg.earlyFragmentTests = earlyZVal;

        Boolean neonVal = readBoolean(obj, "neonQuadOptimizer");
        if (neonVal != null) cfg.neonQuadOptimizer = neonVal;

        Boolean greedyVal = readBoolean(obj, "greedyQuadMerging");
        if (greedyVal != null) cfg.greedyQuadMerging = greedyVal;

        Boolean umaVal = readBoolean(obj, "umaZeroCopyStaging");
        if (umaVal != null) cfg.umaZeroCopyStaging = umaVal;

        Integer stagingVal = readInt(obj, "stagingRingMiB");
        if (stagingVal != null) cfg.setStagingRingMiB(stagingVal);

        Boolean f2bVal = readBoolean(obj, "frontToBackSorting");
        if (f2bVal != null) cfg.frontToBackSorting = f2bVal;

        Boolean aabbVal = readBoolean(obj, "tightAabbCulling");
        if (aabbVal != null) cfg.tightAabbCulling = aabbVal;

        Boolean hizVal = readBoolean(obj, "vulkanHiZCulling");
        if (hizVal != null) cfg.vulkanHiZCulling = hizVal;

        Boolean indirectVal = readBoolean(obj, "indirectBatchConsolidation");
        if (indirectVal != null) cfg.indirectBatchConsolidation = indirectVal;

        Boolean pcoreVal = readBoolean(obj, "pCoreThreadPinning");
        if (pcoreVal != null) cfg.pCoreThreadPinning = pcoreVal;

        Integer threadsVal = readInt(obj, "chunkBuilderThreadsOverride");
        if (threadsVal != null) cfg.setChunkBuilderThreadsOverride(threadsVal);

        Boolean entityParticleVal = readBoolean(obj, "entityParticleOpt");
        if (entityParticleVal != null) cfg.entityParticleOpt = entityParticleVal;

        Boolean aggParticleVal = readBoolean(obj, "aggressiveParticleLod");
        if (aggParticleVal != null) cfg.aggressiveParticleLod = aggParticleVal;

        Boolean f3Val = readBoolean(obj, "f3TelemetryOverlay");
        if (f3Val != null) cfg.f3TelemetryOverlay = f3Val;

        Boolean p2VkVal = readBoolean(obj, "phase2VulkanOpt");
        if (p2VkVal != null) cfg.phase2VulkanOpt = p2VkVal;

        Boolean p2UmaVal = readBoolean(obj, "phase2UmaOpt");
        if (p2UmaVal != null) cfg.phase2UmaOpt = p2UmaVal;

        Boolean p2SchedVal = readBoolean(obj, "phase2SchedOpt");
        if (p2SchedVal != null) cfg.phase2SchedOpt = p2SchedVal;

        Boolean p2HiZVal = readBoolean(obj, "phase2SoftwareHiZ");
        if (p2HiZVal != null) cfg.phase2SoftwareHiZ = p2HiZVal;

        Boolean p2ShaderVal = readBoolean(obj, "phase2ShaderOpt");
        if (p2ShaderVal != null) cfg.phase2ShaderOpt = p2ShaderVal;

        Boolean terrainSpirvVal = readBoolean(obj, "terrainSpirvOpt");
        if (terrainSpirvVal != null) cfg.terrainSpirvOpt = terrainSpirvVal;

        Boolean innerLeafVal = readBoolean(obj, "innerLeafSolidDemotion");
        if (innerLeafVal != null) cfg.innerLeafSolidDemotion = innerLeafVal;

        Boolean circularRdVal = readBoolean(obj, "circularRenderDistance");
        if (circularRdVal != null) cfg.circularRenderDistance = circularRdVal;

        Boolean nativeCmdStreamVal = readBoolean(obj, "nativeCommandStream");
        if (nativeCmdStreamVal != null) cfg.nativeCommandStream = nativeCmdStreamVal;

        Boolean uncappedPresentVal = readBoolean(obj, "uncappedWaylandPresent");
        if (uncappedPresentVal != null) cfg.uncappedWaylandPresent = uncappedPresentVal;

        Boolean asyncPresentVal = readBoolean(obj, "asyncSwapchainPresent");
        if (asyncPresentVal != null) cfg.asyncSwapchainPresent = asyncPresentVal;

        cfg.validateAndClamp();
        return cfg;
    }

    public String toJson() {
        JsonObject obj = new JsonObject();
        obj.addProperty("schemaVersion", schemaVersion);
        obj.addProperty("preset", preset.name());
        obj.addProperty("lastActivePreset", lastActivePreset.name());
        obj.addProperty("enabled", enabled);
        obj.addProperty("tbdrShaderOpt", tbdrShaderOpt);
        obj.addProperty("fastNearestSampling", fastNearestSampling);
        obj.addProperty("fp16ShaderMath", fp16ShaderMath);
        obj.addProperty("earlyFragmentTests", earlyFragmentTests);
        obj.addProperty("neonQuadOptimizer", neonQuadOptimizer);
        obj.addProperty("greedyQuadMerging", greedyQuadMerging);
        obj.addProperty("umaZeroCopyStaging", umaZeroCopyStaging);
        obj.addProperty("stagingRingMiB", stagingRingMiB);
        obj.addProperty("frontToBackSorting", frontToBackSorting);
        obj.addProperty("tightAabbCulling", tightAabbCulling);
        obj.addProperty("vulkanHiZCulling", vulkanHiZCulling);
        obj.addProperty("indirectBatchConsolidation", indirectBatchConsolidation);
        obj.addProperty("pCoreThreadPinning", pCoreThreadPinning);
        obj.addProperty("chunkBuilderThreadsOverride", chunkBuilderThreadsOverride);
        obj.addProperty("entityParticleOpt", entityParticleOpt);
        obj.addProperty("aggressiveParticleLod", aggressiveParticleLod);
        obj.addProperty("f3TelemetryOverlay", f3TelemetryOverlay);
        obj.addProperty("phase2VulkanOpt", phase2VulkanOpt);
        obj.addProperty("phase2UmaOpt", phase2UmaOpt);
        obj.addProperty("phase2SchedOpt", phase2SchedOpt);
        obj.addProperty("phase2SoftwareHiZ", phase2SoftwareHiZ);
        obj.addProperty("phase2ShaderOpt", phase2ShaderOpt);
        obj.addProperty("terrainSpirvOpt", terrainSpirvOpt);
        obj.addProperty("innerLeafSolidDemotion", innerLeafSolidDemotion);
        obj.addProperty("circularRenderDistance", circularRenderDistance);
        obj.addProperty("nativeCommandStream", nativeCommandStream);
        obj.addProperty("uncappedWaylandPresent", uncappedWaylandPresent);
        obj.addProperty("asyncSwapchainPresent", asyncSwapchainPresent);
        return GSON.toJson(obj) + "\n";
    }

    /**
     * Atomically writes configuration to the active config path (temp file + atomic move).
     */
    public void save() {
        Path target = activeConfigPath;
        if (target == null) {
            try {
                target = defaultConfigPath();
                activeConfigPath = target;
            } catch (RuntimeException e) {
                BorealiumMod.LOGGER.warn("Unable to resolve Fabric config dir for saving: {}", e.getMessage());
                return;
            }
        }
        saveToQuietly(target);
    }

    public void saveToQuietly(Path path) {
        try {
            saveTo(path);
        } catch (IOException e) {
            BorealiumMod.LOGGER.error("Failed to save Borealium config to {}", path, e);
        }
    }

    /**
     * Writes configuration atomically by writing a sibling temp file and atomically moving it into place.
     */
    public synchronized void saveTo(Path path) throws IOException {
        validateAndClamp();
        Path absolute = path.toAbsolutePath();
        Path parent = absolute.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        String fileName = absolute.getFileName().toString();
        Path tmp = absolute.resolveSibling("." + fileName + "." + UUID.randomUUID() + ".tmp");
        boolean moved = false;
        try {
            Files.writeString(tmp, toJson(), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, absolute, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, absolute, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // Best-effort cleanup of failed temp file
                }
            }
        }
    }

    public synchronized void applyPreset(BorealiumPreset targetPreset) {
        BorealiumPreset resolved = (targetPreset != null) ? targetPreset : BorealiumPreset.BALANCED;
        this.preset = resolved;
        if (resolved != BorealiumPreset.DISABLED) {
            this.lastActivePreset = resolved;
        }

        switch (resolved) {
            case BALANCED -> {
                this.enabled = true;
                this.tbdrShaderOpt = true;
                this.fastNearestSampling = true;
                this.fp16ShaderMath = true;
                this.earlyFragmentTests = true;
                this.neonQuadOptimizer = true;
                this.greedyQuadMerging = false;
                this.umaZeroCopyStaging = true;
                this.stagingRingMiB = DEFAULT_STAGING_RING_MIB;
                this.frontToBackSorting = false;
                this.tightAabbCulling = false;
                this.vulkanHiZCulling = false;
                this.indirectBatchConsolidation = true;
                this.pCoreThreadPinning = true;
                this.chunkBuilderThreadsOverride = DEFAULT_CHUNK_BUILDER_THREADS;
                this.entityParticleOpt = true;
                this.aggressiveParticleLod = false;
                this.f3TelemetryOverlay = true;
                this.phase2VulkanOpt = true;
                this.phase2UmaOpt = true;
                this.phase2SchedOpt = true;
                this.phase2SoftwareHiZ = true;
                this.phase2ShaderOpt = true;
                this.terrainSpirvOpt = true;
                this.innerLeafSolidDemotion = true;
                this.circularRenderDistance = false;
                this.nativeCommandStream = true;
                this.uncappedWaylandPresent = true;
                this.asyncSwapchainPresent = false;
            }
            case MAX_FPS -> {
                this.enabled = true;
                this.tbdrShaderOpt = true;
                this.fastNearestSampling = true;
                this.fp16ShaderMath = true;
                this.earlyFragmentTests = true;
                this.neonQuadOptimizer = true;
                this.greedyQuadMerging = true;
                this.umaZeroCopyStaging = true;
                this.stagingRingMiB = MAX_FPS_STAGING_RING_MIB;
                this.frontToBackSorting = false;
                this.tightAabbCulling = false;
                this.vulkanHiZCulling = true;
                this.indirectBatchConsolidation = true;
                this.pCoreThreadPinning = true;
                this.chunkBuilderThreadsOverride = DEFAULT_CHUNK_BUILDER_THREADS;
                this.entityParticleOpt = true;
                this.aggressiveParticleLod = true;
                this.f3TelemetryOverlay = true;
                this.phase2VulkanOpt = true;
                this.phase2UmaOpt = true;
                this.phase2SchedOpt = true;
                this.phase2SoftwareHiZ = true;
                this.phase2ShaderOpt = true;
                this.terrainSpirvOpt = true;
                this.innerLeafSolidDemotion = true;
                this.circularRenderDistance = false;
                this.nativeCommandStream = true;
                this.uncappedWaylandPresent = true;
                this.asyncSwapchainPresent = true;
            }
            case ULTRA_SAFE -> {
                this.enabled = true;
                this.tbdrShaderOpt = false;
                this.fastNearestSampling = false;
                this.fp16ShaderMath = false;
                this.earlyFragmentTests = true;
                this.neonQuadOptimizer = false;
                this.greedyQuadMerging = false;
                this.umaZeroCopyStaging = true;
                this.stagingRingMiB = DEFAULT_STAGING_RING_MIB;
                this.frontToBackSorting = false;
                this.tightAabbCulling = false;
                this.vulkanHiZCulling = false;
                this.indirectBatchConsolidation = true;
                this.pCoreThreadPinning = true;
                this.chunkBuilderThreadsOverride = DEFAULT_CHUNK_BUILDER_THREADS;
                this.entityParticleOpt = false;
                this.aggressiveParticleLod = false;
                this.f3TelemetryOverlay = true;
                this.phase2VulkanOpt = false;
                this.phase2UmaOpt = false;
                this.phase2SchedOpt = false;
                this.phase2SoftwareHiZ = false;
                this.phase2ShaderOpt = false;
                this.terrainSpirvOpt = false;
                this.innerLeafSolidDemotion = false;
                this.circularRenderDistance = false;
                this.nativeCommandStream = false;
                this.uncappedWaylandPresent = false;
                this.asyncSwapchainPresent = false;
            }
            case DISABLED -> {
                this.enabled = false;
                this.tbdrShaderOpt = false;
                this.fastNearestSampling = false;
                this.fp16ShaderMath = false;
                this.earlyFragmentTests = false;
                this.neonQuadOptimizer = false;
                this.greedyQuadMerging = false;
                this.umaZeroCopyStaging = false;
                this.stagingRingMiB = DEFAULT_STAGING_RING_MIB;
                this.frontToBackSorting = false;
                this.tightAabbCulling = false;
                this.vulkanHiZCulling = false;
                this.indirectBatchConsolidation = false;
                this.pCoreThreadPinning = false;
                this.chunkBuilderThreadsOverride = DEFAULT_CHUNK_BUILDER_THREADS;
                this.entityParticleOpt = false;
                this.aggressiveParticleLod = false;
                this.f3TelemetryOverlay = true;
                this.phase2VulkanOpt = false;
                this.phase2UmaOpt = false;
                this.phase2SchedOpt = false;
                this.phase2SoftwareHiZ = false;
                this.phase2ShaderOpt = false;
                this.terrainSpirvOpt = false;
                this.innerLeafSolidDemotion = false;
                this.circularRenderDistance = false;
                this.nativeCommandStream = false;
                this.uncappedWaylandPresent = false;
                this.asyncSwapchainPresent = false;
            }
        }
        validateAndClamp();
        notifyIfActiveInstance();
    }

    /**
     * Toggles Borealium live for instant A/B FPS comparison against baseline Sodium.
     * When disabling, preserves all raw settings so toggling back ON restores the exact profile.
     * When enabling from the {@link BorealiumPreset#DISABLED} preset, restores {@link #lastActivePreset()}.
     *
     * @return the new enabled state
     */
    public synchronized boolean toggleEnabled() {
        if (this.enabled) {
            if (this.preset != BorealiumPreset.DISABLED) {
                this.lastActivePreset = this.preset;
            }
            this.enabled = false;
            notifyIfActiveInstance();
            return false;
        }
        if (this.preset == BorealiumPreset.DISABLED) {
            applyPreset(this.lastActivePreset != null && this.lastActivePreset != BorealiumPreset.DISABLED
                    ? this.lastActivePreset
                    : BorealiumPreset.BALANCED);
        } else {
            this.enabled = true;
            notifyIfActiveInstance();
        }
        return true;
    }

    public String statusLabel() {
        if (enabled) {
            return "Borealium: ON (" + preset.displayName() + ")";
        }
        return "Borealium: OFF (Sodium Baseline)";
    }

    public void validateAndClamp() {
        if (schemaVersion < 1) {
            schemaVersion = SCHEMA_VERSION;
        }
        if (preset == null) {
            preset = BorealiumPreset.BALANCED;
        }
        if (lastActivePreset == null || lastActivePreset == BorealiumPreset.DISABLED) {
            lastActivePreset = BorealiumPreset.BALANCED;
        }
        stagingRingMiB = clamp(stagingRingMiB, MIN_STAGING_RING_MIB, MAX_STAGING_RING_MIB);
        chunkBuilderThreadsOverride = clamp(chunkBuilderThreadsOverride, MIN_CHUNK_BUILDER_THREADS, MAX_CHUNK_BUILDER_THREADS);
    }

    public static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    // --- BorealiumConfigView implementation (master-switch gated for clean A/B passthrough) ---

    @Override
    public boolean enabled() {
        return enabled;
    }

    @Override
    public boolean tbdrShaderOpt() {
        return enabled && tbdrShaderOpt;
    }

    @Override
    public boolean fastNearestSampling() {
        return enabled && fastNearestSampling;
    }

    @Override
    public boolean fp16ShaderMath() {
        return enabled && fp16ShaderMath;
    }

    @Override
    public boolean earlyFragmentTests() {
        return enabled && earlyFragmentTests;
    }

    @Override
    public boolean neonQuadOptimizer() {
        return enabled && neonQuadOptimizer;
    }

    @Override
    public boolean greedyQuadMerging() {
        return enabled && greedyQuadMerging;
    }

    @Override
    public boolean umaZeroCopyStaging() {
        return enabled && umaZeroCopyStaging;
    }

    @Override
    public int stagingRingMiB() {
        return stagingRingMiB;
    }

    @Override
    public boolean frontToBackSorting() {
        return enabled && frontToBackSorting;
    }

    @Override
    public boolean tightAabbCulling() {
        return enabled && tightAabbCulling;
    }

    @Override
    public boolean vulkanHiZCulling() {
        return enabled && vulkanHiZCulling;
    }

    @Override
    public boolean indirectBatchConsolidation() {
        return enabled && indirectBatchConsolidation;
    }

    @Override
    public boolean pCoreThreadPinning() {
        return enabled && pCoreThreadPinning;
    }

    @Override
    public int chunkBuilderThreadsOverride() {
        return enabled ? chunkBuilderThreadsOverride : 0;
    }

    @Override
    public boolean entityParticleOpt() {
        return enabled && entityParticleOpt;
    }

    public boolean aggressiveParticleLod() {
        return enabled && aggressiveParticleLod;
    }

    @Override
    public boolean f3TelemetryOverlay() {
        return f3TelemetryOverlay;
    }

    @Override
    public boolean phase2VulkanOpt() {
        return enabled && phase2VulkanOpt;
    }

    @Override
    public boolean phase2UmaOpt() {
        return enabled && phase2UmaOpt;
    }

    @Override
    public boolean phase2SchedOpt() {
        return enabled && phase2SchedOpt;
    }

    @Override
    public boolean phase2SoftwareHiZ() {
        return enabled && phase2SoftwareHiZ;
    }

    @Override
    public boolean phase2ShaderOpt() {
        return enabled && phase2ShaderOpt;
    }

    @Override
    public boolean terrainSpirvOpt() {
        return enabled && terrainSpirvOpt;
    }

    @Override
    public boolean innerLeafSolidDemotion() {
        return enabled && innerLeafSolidDemotion;
    }

    @Override
    public boolean circularRenderDistance() {
        return enabled && circularRenderDistance;
    }

    @Override
    public boolean nativeCommandStream() {
        return enabled && phase2VulkanOpt && nativeCommandStream;
    }

    @Override
    public boolean uncappedWaylandPresent() {
        return enabled && phase2VulkanOpt && uncappedWaylandPresent;
    }

    @Override
    public boolean asyncSwapchainPresent() {
        return enabled && phase2VulkanOpt && asyncSwapchainPresent;
    }

    // --- Raw getters & mutators for UI and persistence ---

    public int schemaVersion() { return schemaVersion; }
    public BorealiumPreset preset() { return preset; }
    public BorealiumPreset lastActivePreset() { return lastActivePreset; }

    public boolean rawTbdrShaderOpt() { return tbdrShaderOpt; }
    public boolean rawFastNearestSampling() { return fastNearestSampling; }
    public boolean rawFp16ShaderMath() { return fp16ShaderMath; }
    public boolean rawEarlyFragmentTests() { return earlyFragmentTests; }
    public boolean rawNeonQuadOptimizer() { return neonQuadOptimizer; }
    public boolean rawGreedyQuadMerging() { return greedyQuadMerging; }
    public boolean rawUmaZeroCopyStaging() { return umaZeroCopyStaging; }
    public boolean rawFrontToBackSorting() { return frontToBackSorting; }
    public boolean rawTightAabbCulling() { return tightAabbCulling; }
    public boolean rawVulkanHiZCulling() { return vulkanHiZCulling; }
    public boolean rawIndirectBatchConsolidation() { return indirectBatchConsolidation; }
    public boolean rawPCoreThreadPinning() { return pCoreThreadPinning; }
    public int rawChunkBuilderThreadsOverride() { return chunkBuilderThreadsOverride; }
    public boolean rawEntityParticleOpt() { return entityParticleOpt; }
    public boolean rawAggressiveParticleLod() { return aggressiveParticleLod; }
    public boolean rawPhase2VulkanOpt() { return phase2VulkanOpt; }
    public boolean rawPhase2UmaOpt() { return phase2UmaOpt; }
    public boolean rawPhase2SchedOpt() { return phase2SchedOpt; }
    public boolean rawPhase2SoftwareHiZ() { return phase2SoftwareHiZ; }
    public boolean rawPhase2ShaderOpt() { return phase2ShaderOpt; }
    public boolean rawTerrainSpirvOpt() { return terrainSpirvOpt; }
    public boolean rawInnerLeafSolidDemotion() { return innerLeafSolidDemotion; }
    public boolean rawCircularRenderDistance() { return circularRenderDistance; }
    public boolean rawNativeCommandStream() { return nativeCommandStream; }
    public boolean rawUncappedWaylandPresent() { return uncappedWaylandPresent; }
    public boolean rawAsyncSwapchainPresent() { return asyncSwapchainPresent; }

    public void setEnabled(boolean value) {
        this.enabled = value;
        notifyIfActiveInstance();
    }

    public void setTbdrShaderOpt(boolean value) { this.tbdrShaderOpt = value; notifyIfActiveInstance(); }
    public void setFastNearestSampling(boolean value) { this.fastNearestSampling = value; notifyIfActiveInstance(); }
    public void setFp16ShaderMath(boolean value) { this.fp16ShaderMath = value; notifyIfActiveInstance(); }
    public void setEarlyFragmentTests(boolean value) { this.earlyFragmentTests = value; notifyIfActiveInstance(); }
    public void setNeonQuadOptimizer(boolean value) { this.neonQuadOptimizer = value; notifyIfActiveInstance(); }
    public void setGreedyQuadMerging(boolean value) { this.greedyQuadMerging = value; notifyIfActiveInstance(); }
    public void setUmaZeroCopyStaging(boolean value) { this.umaZeroCopyStaging = value; notifyIfActiveInstance(); }

    public void setStagingRingMiB(int value) {
        this.stagingRingMiB = clamp(value, MIN_STAGING_RING_MIB, MAX_STAGING_RING_MIB);
    }

    public void setFrontToBackSorting(boolean value) { this.frontToBackSorting = value; notifyIfActiveInstance(); }
    public void setTightAabbCulling(boolean value) { this.tightAabbCulling = value; notifyIfActiveInstance(); }
    public void setVulkanHiZCulling(boolean value) { this.vulkanHiZCulling = value; notifyIfActiveInstance(); }
    public void setIndirectBatchConsolidation(boolean value) { this.indirectBatchConsolidation = value; notifyIfActiveInstance(); }
    public void setPCoreThreadPinning(boolean value) { this.pCoreThreadPinning = value; notifyIfActiveInstance(); }

    public void setChunkBuilderThreadsOverride(int value) {
        this.chunkBuilderThreadsOverride = clamp(value, MIN_CHUNK_BUILDER_THREADS, MAX_CHUNK_BUILDER_THREADS);
    }

    public void setEntityParticleOpt(boolean value) { this.entityParticleOpt = value; notifyIfActiveInstance(); }
    public void setAggressiveParticleLod(boolean value) { this.aggressiveParticleLod = value; notifyIfActiveInstance(); }
    public void setF3TelemetryOverlay(boolean value) { this.f3TelemetryOverlay = value; notifyIfActiveInstance(); }
    public void setPhase2VulkanOpt(boolean value) { this.phase2VulkanOpt = value; notifyIfActiveInstance(); }
    public void setPhase2UmaOpt(boolean value) { this.phase2UmaOpt = value; notifyIfActiveInstance(); }
    public void setPhase2SchedOpt(boolean value) { this.phase2SchedOpt = value; notifyIfActiveInstance(); }
    public void setPhase2SoftwareHiZ(boolean value) { this.phase2SoftwareHiZ = value; notifyIfActiveInstance(); }
    public void setPhase2ShaderOpt(boolean value) { this.phase2ShaderOpt = value; notifyIfActiveInstance(); }
    public void setTerrainSpirvOpt(boolean value) { this.terrainSpirvOpt = value; notifyIfActiveInstance(); }
    public void setInnerLeafSolidDemotion(boolean value) { this.innerLeafSolidDemotion = value; notifyIfActiveInstance(); }
    public void setCircularRenderDistance(boolean value) { this.circularRenderDistance = value; notifyIfActiveInstance(); }
    public void setNativeCommandStream(boolean value) { this.nativeCommandStream = value; notifyIfActiveInstance(); }
    public void setUncappedWaylandPresent(boolean value) { this.uncappedWaylandPresent = value; notifyIfActiveInstance(); }
    public void setAsyncSwapchainPresent(boolean value) { this.asyncSwapchainPresent = value; notifyIfActiveInstance(); }

    private void notifyIfActiveInstance() {
        if (this == instance) {
            BorealiumServices.refreshFeatureBits();
        }
    }

    // --- Safe JSON extraction helpers ---

    private static Boolean readBoolean(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el != null && el.isJsonPrimitive()) {
            JsonPrimitive prim = el.getAsJsonPrimitive();
            if (prim.isBoolean()) {
                return prim.getAsBoolean();
            }
        }
        return null;
    }

    private static Integer readInt(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el != null && el.isJsonPrimitive()) {
            JsonPrimitive prim = el.getAsJsonPrimitive();
            if (prim.isNumber()) {
                try {
                    return prim.getAsInt();
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    private static String readString(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el != null && el.isJsonPrimitive()) {
            JsonPrimitive prim = el.getAsJsonPrimitive();
            if (prim.isString()) {
                return prim.getAsString();
            }
        }
        return null;
    }
}
