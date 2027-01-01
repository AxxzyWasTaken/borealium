package org.aurora.borealium.compat;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import org.aurora.borealium.api.BorealiumNative;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Central two-mode coexistence policy and audited cancellation table for Polydium 1.5.3.
 *
 * <p>This class intentionally has ZERO imports from {@code com.bawnorton.mixinsquared.*} and ZERO
 * imports from {@code net.minecraft.*} so it can be loaded freely during Mixin bootstrap by
 * {@link BorealiumMixinPlugin}, {@link ModCompatMatrix}, and runtime Vulkan gates even when neither
 * Polydium nor MixinSquared is installed.</p>
 *
 * <p>Supports two clean coexistence modes when an audited Polydium version
 * ({@value #AUDITED_POLYDIUM_VERSION}) is loaded alongside MixinSquared and
 * {@code borealium.json enabled=true}:
 * <ul>
 *   <li><b>Mode 2 — Full Vulkan 1.4 TBDR Takeover (default, {@code -Dborealium.polydiumVulkanTakeover=true}):</b>
 *       Cancels 26 audited Polydium Vulkan command-encoder / deferral / layout / bind-skip /
 *       descriptor / lazy-transient mixins plus {@code MixinSpirvCache} (and conditional 5 particle
 *       mixins), unlocking Borealium's full Vulkan 1.4 TBDR coalescer, optimal attachment layouts,
 *       cross-pass state cache, VK 1.4 core push descriptors, and ARM64 ABI v2 native command
 *       stream while keeping Polydium's 6 {@code PresentThread} mixins, {@code VMA},
 *       {@code VkPipelineCache}, background destroy, {@code MixinIndirectTerrainDraws}, and
 *       {@code StagedVertexDirectCopy} intact.</li>
 *   <li><b>Mode 1 — Strictly Additive (opt-out kill switch, {@code -Dborealium.polydiumVulkanTakeover=false}):</b>
 *       Preserves 100% of Polydium's TBDR Vulkan core ({@code MixinVulkanDeferral},
 *       {@code MixinVulkanBlitLayout}, {@code MixinVulkanSampledAttachment},
 *       {@code MixinVulkanLegacy*}, {@code PresentThread}, {@code VMA}, {@code VkPipelineCache})
 *       and all 13 {@code OcclusionCuller} mixins ({@code 0} Vulkan core cancellations). Cancels
 *       ONLY {@code MixinSpirvCache} (1 mixin, so Borealium's driver-keyed {@code SpirvDiskCache}
 *       + FP16/AGX3B/{@code shaderc -O} shaders stay active on cold and warm boots) and
 *       conditionally Polydium's 5 CPU particle extraction mixins (when GPU-instanced
 *       {@code particles.*} is active), layering strictly-additive Borealium wins
 *       ({@code VulkanGpuSurfaceVk2Mixin} Sync2 blit stage narrowing, {@code MappedStagingBufferMixin},
 *       {@code VKIndirectContextMixin}, {@code WaylandWindowContentTypeMixin}, FP16 shaders, CPU
 *       frame opts, and cluster scheduling) on top.</li>
 *   <li><b>Opt-In Occlusion Takeover ({@code -Dborealium.polydiumOcclusionTakeover=true}):</b>
 *       Independently works in either Mode 1 or Mode 2 (when native NEON Hi-Z is available and
 *       {@code phase2SoftwareHiZ=true}), cancelling Polydium's 13 {@code OcclusionCuller} mixins
 *       and unlocking Borealium's E-core NEON {@code p2hiz.*} (and in Mode 2 also {@code gpudriven.*}
 *       when {@code -Dborealium.gpuDrivenTerrain=true}).</li>
 * </ul></p>
 */
public final class PolydiumCoexistPolicy {
    /** System property controlling Mode 2 full Vulkan 1.4 TBDR takeover (default {@code true}; set {@code false} to opt out to Mode 1 additive). */
    public static final String SYSPROP_TAKEOVER = "borealium.polydiumVulkanTakeover";

    /** Escape hatch to disable even Mode 1 strictly-additive Polydium coexistence (default {@code true}). */
    public static final String SYSPROP_ADDITIVE = "borealium.polydiumAdditiveCoexist";

    /** Opt-in system property to hand occlusion culling from Polydium to Borealium Hi-Z (default {@code false}). */
    public static final String SYSPROP_OCCLUSION_TAKEOVER = "borealium.polydiumOcclusionTakeover";

    /**
     * System property to bypass the audited Polydium version check for testing newer Polydium
     * releases (default {@code false}).
     */
    public static final String SYSPROP_FORCE_VERSION = "borealium.polydiumVulkanTakeoverForceVersion";

    /** Core semver of Polydium bytecode-audited for surgical cancellation ({@code 1.5.3+26.3}). */
    public static final String AUDITED_POLYDIUM_VERSION = "1.5.3";

    private static final String POLYDIUM_MIXIN_PREFIX = "org.polyfrost.polydium.mixin.";
    private static final String CONFIG_FILE_NAME = "borealium.json";

    /**
     * Lightweight startup config flags parsed directly from {@code config/borealium.json} without
     * loading Minecraft classes during Mixin bootstrap.
     */
    public record StartupFlags(boolean enabled, boolean softwareHiZ, boolean particleOpt) {
        public static final StartupFlags DEFAULTS = new StartupFlags(true, true, true);
    }

    /**
     * Polydium's SPIR-V disk cache mixin (1 mixin) which wraps outside Borealium's
     * {@code GlslCompilerMixin} and caches unmodified vanilla {@code -O0} FP32 SPIR-V on warm
     * boots. Cancelled in BOTH Mode 1 and Mode 2 so Borealium's driver-keyed
     * {@code SpirvDiskCache} and FP16 / AGX3B / {@code shaderc -O} shader transforms always apply.
     */
    public static final Set<String> CANCELLED_SPIRV_CACHE_MIXINS;

    /**
     * Audited Polydium Vulkan command-encoder / deferral / layout / descriptor / bind-skip /
     * lazy-transient mixins (26 mixins) cancelled ONLY in Mode 2
     * ({@code -Dborealium.polydiumVulkanTakeover=true}).
     *
     * <p>Even in Mode 2, Polydium's 6 {@code PresentThread} mixins,
     * {@code MixinVulkanSemaphoreCounterRead}, {@code MixinIndirectRingRotate},
     * {@code MixinIndirectTerrainDraws} (plus its companion {@code MixinGlIndirectTerrain*}
     * OpenGL-only mixins which share {@code SodiumGlIndirect}), {@code MixinVulkanClosedTextureSkip},
     * {@code MixinVulkanBackgroundDestroy*}, {@code VMA}, {@code MixinStagedVertexDirectCopy*},
     * {@code MixinVulkanCheckpointsOff}, and {@code VkPipelineCache} are kept 100% intact.</p>
     */
    public static final Set<String> CANCELLED_VULKAN_MIXINS;

    /**
     * Audited Polydium {@code OcclusionCuller} + async depth capture mixins (13 mixins) cancelled
     * ONLY when {@code -Dborealium.polydiumOcclusionTakeover=true} is explicitly enabled (and
     * native Software Hi-Z is available + enabled in {@code borealium.json}).
     */
    public static final Set<String> CANCELLED_OCCLUSION_MIXINS;

    /**
     * Audited Polydium parallel / fast particle extraction mixins (5 mixins) that conflict with
     * Borealium's GPU-instanced {@code particles.*} extraction pipeline.
     *
     * <p>Cancelled ONLY when Borealium's GPU-instanced particle pipeline is active at startup
     * ({@code asyncparticles}, {@code sgvulkanite}, and {@code iris} are all absent AND
     * {@code entityParticleOpt} is enabled in {@code borealium.json}); otherwise left intact so
     * Polydium's CPU parallel particle extraction remains active. {@code overflowparticles}
     * coexists safely with Borealium's GPU-instanced particle path via exact-class
     * {@code QuadParticleRenderState} filtering and {@code OverflowParticlesCompat}.</p>
     */
    public static final Set<String> CANCELLED_PARTICLE_EXTRACT_MIXINS;

    /** Full union of all 45 audited Polydium mixins eligible across Mode 1 / Mode 2 / Occlusion / Particles. */
    public static final Set<String> ALL_CANCELLED_MIXINS;

    static {
        LinkedHashSet<String> spirv = new LinkedHashSet<>();
        spirv.add(POLYDIUM_MIXIN_PREFIX + "client.perf.MixinSpirvCache");
        CANCELLED_SPIRV_CACHE_MIXINS = Collections.unmodifiableSet(spirv);

        LinkedHashSet<String> vulkan = new LinkedHashSet<>();
        // 8 MixinVulkanLegacy*
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinVulkanLegacyDescriptors");
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinVulkanLegacyDevice");
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinVulkanLegacyEncoder");
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinVulkanLegacyFeatures");
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinVulkanLegacyPipeline");
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinVulkanLegacyRenderPass");
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinVulkanLegacySubmission");
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinVulkanLegacySurface");
        // 3 deferral / layout
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinVulkanDeferral");
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinVulkanBlitLayout");
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinVulkanSampledAttachment");
        // 2 buffer mapping
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinVulkanBufferMapping");
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinVulkanBufferMappingUnmap");
        // 8 bind / descriptor / dynamic state / texel view / push constant
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinVulkanBindSkip");
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinVulkanDescriptorPushSkip");
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinVulkanDescriptorWrite");
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinVulkanDynamicState");
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinVulkanDynamicStateReset");
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinVulkanRenderPassTexelView");
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinVulkanTexelViewCache");
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinVulkanPushConstantCall");
        // 2 lazy transient CB
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinVulkanLazyTransient");
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinVulkanLazyTransientSubmission");
        // 3 frontend uniform / render-pass pool
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinFrontendRenderPassUniforms");
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinFrontendRenderPipelineUniforms");
        vulkan.add(POLYDIUM_MIXIN_PREFIX + "client.perf.vulkan.MixinRenderPassPoolRelease");
        CANCELLED_VULKAN_MIXINS = Collections.unmodifiableSet(vulkan);

        LinkedHashSet<String> occ = new LinkedHashSet<>();
        occ.add(POLYDIUM_MIXIN_PREFIX + "client.perf.MixinOcclusionDepthCapture");
        occ.add(POLYDIUM_MIXIN_PREFIX + "client.perf.sodium.MixinOcclusionBoundsBuffers");
        occ.add(POLYDIUM_MIXIN_PREFIX + "client.perf.sodium.MixinOcclusionBoundsConsumer");
        occ.add(POLYDIUM_MIXIN_PREFIX + "client.perf.sodium.MixinOcclusionBoundsInfo");
        occ.add(POLYDIUM_MIXIN_PREFIX + "client.perf.sodium.MixinOcclusionBoundsSection");
        occ.add(POLYDIUM_MIXIN_PREFIX + "client.perf.sodium.MixinOcclusionBoundsSprite");
        occ.add(POLYDIUM_MIXIN_PREFIX + "client.perf.sodium.MixinOcclusionBoundsSpriteFluid");
        occ.add(POLYDIUM_MIXIN_PREFIX + "client.perf.sodium.MixinOcclusionBoundsVertex");
        occ.add(POLYDIUM_MIXIN_PREFIX + "client.perf.sodium.MixinOcclusionCull");
        occ.add(POLYDIUM_MIXIN_PREFIX + "client.perf.sodium.MixinOcclusionListAccessor");
        occ.add(POLYDIUM_MIXIN_PREFIX + "client.perf.sodium.MixinOcclusionRegion");
        occ.add(POLYDIUM_MIXIN_PREFIX + "client.perf.sodium.MixinOcclusionReset");
        occ.add(POLYDIUM_MIXIN_PREFIX + "client.perf.sodium.MixinOcclusionSectionFilter");
        CANCELLED_OCCLUSION_MIXINS = Collections.unmodifiableSet(occ);

        LinkedHashSet<String> particles = new LinkedHashSet<>();
        particles.add(POLYDIUM_MIXIN_PREFIX + "client.perf.MixinQuadParticleParallelExtract");
        particles.add(POLYDIUM_MIXIN_PREFIX + "client.perf.MixinParticleExtractJoin");
        particles.add(POLYDIUM_MIXIN_PREFIX + "client.perf.MixinParticleExtractJoinEngine");
        particles.add(POLYDIUM_MIXIN_PREFIX + "client.perf.MixinParticleExtractJoinGroup");
        particles.add(POLYDIUM_MIXIN_PREFIX + "client.perf.MixinParticleFastExtract");
        CANCELLED_PARTICLE_EXTRACT_MIXINS = Collections.unmodifiableSet(particles);

        LinkedHashSet<String> all = new LinkedHashSet<>();
        all.addAll(CANCELLED_SPIRV_CACHE_MIXINS);
        all.addAll(CANCELLED_VULKAN_MIXINS);
        all.addAll(CANCELLED_OCCLUSION_MIXINS);
        all.addAll(CANCELLED_PARTICLE_EXTRACT_MIXINS);
        ALL_CANCELLED_MIXINS = Collections.unmodifiableSet(all);
    }

    private static final Set<String> CANCELLED_MIXINS_RECORDED = ConcurrentHashMap.newKeySet();
    private static final AtomicBoolean CANCELLER_REGISTERED = new AtomicBoolean(false);

    private static volatile StartupFlags cachedStartupFlags;
    private static volatile Boolean cachedNativeAvailable;

    private static volatile Boolean takeoverOverrideForTesting;
    private static volatile Boolean additiveOverrideForTesting;
    private static volatile Boolean occlusionTakeoverOverrideForTesting;
    private static volatile Boolean forceVersionOverrideForTesting;
    private static volatile StartupFlags startupFlagsOverrideForTesting;
    private static volatile Boolean nativeAvailableOverrideForTesting;
    private static volatile Function<String, Optional<String>> modVersionOverrideForTesting;
    private static volatile boolean testOverridesActive = false;

    private PolydiumCoexistPolicy() {}

    /**
     * Returns {@code true} unless Mode 2 full Vulkan 1.4 TBDR takeover is explicitly opted out via
     * {@code -Dborealium.polydiumVulkanTakeover=false} (default {@code true} = Mode 2 takeover).
     */
    public static boolean isTakeoverPropertyEnabled() {
        Boolean override = takeoverOverrideForTesting;
        if (override != null) {
            return override;
        }
        String raw = System.getProperty(SYSPROP_TAKEOVER);
        if (raw == null || raw.isBlank()) {
            return true;
        }
        return Boolean.parseBoolean(raw.trim());
    }

    /**
     * Returns {@code true} unless {@code -Dborealium.polydiumAdditiveCoexist=false} is set.
     */
    public static boolean isAdditivePropertyEnabled() {
        Boolean override = additiveOverrideForTesting;
        if (override != null) {
            return override;
        }
        String raw = System.getProperty(SYSPROP_ADDITIVE);
        if (raw == null || raw.isBlank()) {
            return true;
        }
        return Boolean.parseBoolean(raw.trim());
    }

    /**
     * Returns {@code true} iff opt-in occlusion takeover is requested via
     * {@code -Dborealium.polydiumOcclusionTakeover=true} (default {@code false}).
     */
    public static boolean isOcclusionTakeoverPropertyEnabled() {
        Boolean override = occlusionTakeoverOverrideForTesting;
        if (override != null) {
            return override;
        }
        String raw = System.getProperty(SYSPROP_OCCLUSION_TAKEOVER);
        return raw != null && Boolean.parseBoolean(raw.trim());
    }

    /**
     * Returns {@code true} if {@code -Dborealium.polydiumVulkanTakeoverForceVersion=true} is set.
     */
    public static boolean isForceVersionPropertyEnabled() {
        Boolean override = forceVersionOverrideForTesting;
        if (override != null) {
            return override;
        }
        String raw = System.getProperty(SYSPROP_FORCE_VERSION);
        return raw != null && Boolean.parseBoolean(raw.trim());
    }

    /**
     * Returns {@code true} iff {@code version} matches the bytecode-audited Polydium release
     * ({@value #AUDITED_POLYDIUM_VERSION}, e.g. {@code 1.5.3} or {@code 1.5.3+26.3}), or when
     * {@value #SYSPROP_FORCE_VERSION} is explicitly enabled.
     */
    public static boolean isSupportedPolydiumVersion(String version) {
        if (isForceVersionPropertyEnabled()) {
            return true;
        }
        if (version == null || version.isBlank()) {
            return false;
        }
        String trimmed = version.trim();
        int plus = trimmed.indexOf('+');
        String base = plus >= 0 ? trimmed.substring(0, plus) : trimmed;
        return AUDITED_POLYDIUM_VERSION.equals(base);
    }

    /**
     * Marks that {@link PolydiumVulkanMixinCanceller} was actually instantiated by MixinSquared.
     */
    public static void markCancellerRegistered() {
        CANCELLER_REGISTERED.set(true);
    }

    public static boolean isCancellerRegistered() {
        return CANCELLER_REGISTERED.get();
    }

    /**
     * Returns startup config flags from {@code config/borealium.json} (cached once per JVM;
     * defaults to all enabled when the config file does not exist yet).
     */
    public static StartupFlags startupFlags() {
        StartupFlags override = startupFlagsOverrideForTesting;
        if (override != null) {
            return override;
        }
        StartupFlags cached = cachedStartupFlags;
        if (cached != null) {
            return cached;
        }
        StartupFlags loaded = readStartupFlagsFromDefaultPath();
        cachedStartupFlags = loaded;
        return loaded;
    }

    static StartupFlags readStartupFlags(Path configPath) {
        if (configPath == null || !Files.isRegularFile(configPath)) {
            return StartupFlags.DEFAULTS;
        }
        try {
            String raw = Files.readString(configPath, StandardCharsets.UTF_8);
            if (raw.isBlank()) {
                return StartupFlags.DEFAULTS;
            }
            JsonElement parsed = JsonParser.parseString(raw);
            if (parsed == null || !parsed.isJsonObject()) {
                return StartupFlags.DEFAULTS;
            }
            JsonObject obj = parsed.getAsJsonObject();
            boolean enabled = true;
            boolean softwareHiZ = true;
            boolean particleOpt = true;

            String preset = readJsonString(obj, "preset");
            if (preset != null) {
                String norm = preset.trim().toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
                if ("DISABLED".equals(norm)) {
                    enabled = false;
                    softwareHiZ = false;
                    particleOpt = false;
                } else if ("ULTRA_SAFE".equals(norm)) {
                    enabled = true;
                    softwareHiZ = false;
                    particleOpt = false;
                }
            }

            Boolean explicitEnabled = readJsonBoolean(obj, "enabled");
            if (explicitEnabled != null) {
                enabled = explicitEnabled;
            }
            Boolean explicitHiZ = readJsonBoolean(obj, "phase2SoftwareHiZ");
            if (explicitHiZ != null) {
                softwareHiZ = explicitHiZ;
            }
            Boolean explicitParticle = readJsonBoolean(obj, "entityParticleOpt");
            if (explicitParticle != null) {
                particleOpt = explicitParticle;
            }
            return new StartupFlags(enabled, enabled && softwareHiZ, enabled && particleOpt);
        } catch (Throwable ignored) {
            return StartupFlags.DEFAULTS;
        }
    }

    private static StartupFlags readStartupFlagsFromDefaultPath() {
        try {
            FabricLoader loader = FabricLoader.getInstance();
            if (loader == null) {
                return StartupFlags.DEFAULTS;
            }
            Path configDir = loader.getConfigDir();
            if (configDir == null) {
                return StartupFlags.DEFAULTS;
            }
            return readStartupFlags(configDir.resolve(CONFIG_FILE_NAME));
        } catch (Throwable ignored) {
            return StartupFlags.DEFAULTS;
        }
    }

    private static String readJsonString(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el instanceof JsonPrimitive prim && prim.isString()) {
            return prim.getAsString();
        }
        return null;
    }

    private static Boolean readJsonBoolean(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el instanceof JsonPrimitive prim && prim.isBoolean()) {
            return prim.getAsBoolean();
        }
        return null;
    }

    /**
     * Checks whether Borealium's native library ({@code libborealium_native.so}) is available for
     * E-core Software Hi-Z on this host. Returns {@code false} immediately on non-Linux hosts.
     */
    public static boolean isNativeAvailableForCoexist() {
        Boolean override = nativeAvailableOverrideForTesting;
        if (override != null) {
            return override;
        }
        Boolean cached = cachedNativeAvailable;
        if (cached != null) {
            return cached;
        }
        boolean linux = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");
        boolean ok = false;
        if (linux) {
            try {
                ok = BorealiumNative.ensureLoaded();
            } catch (Throwable ignored) {
                ok = false;
            }
        }
        cachedNativeAvailable = ok;
        return ok;
    }

    /**
     * Shared prerequisite check for audited Polydium + MixinSquared + {@code borealium.json enabled=true}.
     */
    private static boolean isBaseCoexistEligible(
            Predicate<String> isModLoaded,
            Function<String, Optional<String>> versionLookup
    ) {
        if (isModLoaded == null || !startupFlags().enabled()) {
            return false;
        }
        if (!isModLoaded.test(ModCompatMatrix.MOD_POLYDIUM)
                || !isModLoaded.test(ModCompatMatrix.MOD_MIXIN_SQUARED)) {
            return false;
        }
        if (isForceVersionPropertyEnabled()) {
            return true;
        }
        if (versionLookup == null) {
            return false;
        }
        Optional<String> ver = versionLookup.apply(ModCompatMatrix.MOD_POLYDIUM);
        return ver != null && ver.isPresent() && isSupportedPolydiumVersion(ver.get());
    }

    /**
     * Returns {@code true} iff Borealium surgical coexistence (Mode 1 strictly additive OR Mode 2
     * full Vulkan 1.4 TBDR takeover) is active on an audited Polydium release.
     */
    public static boolean isAdditiveCoexistActive(
            Predicate<String> isModLoaded,
            Function<String, Optional<String>> versionLookup
    ) {
        if (!isBaseCoexistEligible(isModLoaded, versionLookup)) {
            return false;
        }
        return isAdditivePropertyEnabled();
    }

    public static boolean isAdditiveCoexistActive(Predicate<String> isModLoaded) {
        return isAdditiveCoexistActive(isModLoaded, PolydiumCoexistPolicy::getModVersionSafe);
    }

    /**
     * Returns {@code true} iff Mode 2 full Vulkan 1.4 TBDR takeover is active
     * (default enabled unless {@code -Dborealium.polydiumVulkanTakeover=false}, plus audited
     * Polydium + MixinSquared + {@code borealium.json enabled=true}).
     */
    public static boolean isVulkanTakeoverActive(
            Predicate<String> isModLoaded,
            Function<String, Optional<String>> versionLookup
    ) {
        return isTakeoverPropertyEnabled() && isAdditiveCoexistActive(isModLoaded, versionLookup);
    }

    public static boolean isVulkanTakeoverActive(Predicate<String> isModLoaded) {
        return isVulkanTakeoverActive(isModLoaded, PolydiumCoexistPolicy::getModVersionSafe);
    }

    /**
     * Alias for {@link #isVulkanTakeoverActive(Predicate, Function)}.
     */
    public static boolean isTakeoverActive(
            Predicate<String> isModLoaded,
            Function<String, Optional<String>> versionLookup
    ) {
        return isVulkanTakeoverActive(isModLoaded, versionLookup);
    }

    public static boolean isTakeoverActive(Predicate<String> isModLoaded) {
        return isVulkanTakeoverActive(isModLoaded);
    }

    /**
     * Returns {@code true} iff opt-in occlusion takeover ({@code -Dborealium.polydiumOcclusionTakeover=true})
     * is active, cancelling Polydium's 13 {@code OcclusionCuller} mixins in favor of Borealium's
     * native E-core NEON Software Hi-Z (and in Mode 2 also opt-in GPU-driven terrain).
     */
    public static boolean isOcclusionTakeoverActive(
            Predicate<String> isModLoaded,
            Function<String, Optional<String>> versionLookup
    ) {
        if (!isOcclusionTakeoverPropertyEnabled() || !isAdditiveCoexistActive(isModLoaded, versionLookup)) {
            return false;
        }
        return startupFlags().softwareHiZ() && isNativeAvailableForCoexist();
    }

    public static boolean isOcclusionTakeoverActive(Predicate<String> isModLoaded) {
        return isOcclusionTakeoverActive(isModLoaded, PolydiumCoexistPolicy::getModVersionSafe);
    }

    /**
     * Returns {@code true} iff {@code MixinSpirvCache} is cancelled so Borealium's driver-keyed
     * {@code SpirvDiskCache} + FP16/AGX3B/{@code shaderc -O} transforms remain active on warm boots.
     */
    public static boolean shouldCancelSpirvCache(
            Predicate<String> isModLoaded,
            Function<String, Optional<String>> versionLookup
    ) {
        return isAdditiveCoexistActive(isModLoaded, versionLookup);
    }

    public static boolean shouldCancelSpirvCache(Predicate<String> isModLoaded) {
        return shouldCancelSpirvCache(isModLoaded, PolydiumCoexistPolicy::getModVersionSafe);
    }

    /**
     * Pure predicate determining whether Borealium should cancel Polydium's 13 {@code OcclusionCuller}
     * mixins (requires {@code -Dborealium.polydiumOcclusionTakeover=true}, {@code phase2SoftwareHiZ},
     * and native library availability).
     */
    public static boolean shouldCancelOcclusionMixins(
            Predicate<String> isModLoaded,
            Function<String, Optional<String>> versionLookup
    ) {
        return isOcclusionTakeoverActive(isModLoaded, versionLookup);
    }

    public static boolean shouldCancelOcclusionMixins(Predicate<String> isModLoaded) {
        return shouldCancelOcclusionMixins(isModLoaded, PolydiumCoexistPolicy::getModVersionSafe);
    }

    /**
     * Pure predicate determining whether Borealium should cancel Polydium's 5 CPU parallel particle
     * extraction mixins so Borealium's GPU-instanced {@code particles.*} pipeline runs uncontested.
     *
     * <p>Preserves Polydium's CPU particle extraction when any conflicting particle mod
     * ({@code asyncparticles}, {@code sgvulkanite}) is installed, when {@code iris} is installed
     * (so shader packs retain fast CPU particle extraction when Borealium disables instanced
     * particles), or when {@code entityParticleOpt} is disabled in {@code borealium.json}.
     * {@code overflowparticles} is explicitly allowed to coexist with GPU-instanced particles.</p>
     */
    public static boolean shouldCancelParticleExtractMixins(Predicate<String> isModLoaded) {
        StartupFlags flags = startupFlags();
        if (!flags.enabled() || !flags.particleOpt()) {
            return false;
        }
        if (isModLoaded == null) {
            return true;
        }
        return !isModLoaded.test(ModCompatMatrix.MOD_ASYNC_PARTICLES)
                && !isModLoaded.test(ModCompatMatrix.MOD_SGVULKANITE)
                && !isModLoaded.test(ModCompatMatrix.MOD_IRIS);
    }

    /**
     * Pure decision predicate used by {@link PolydiumVulkanMixinCanceller#shouldCancel}.
     */
    public static boolean shouldCancelMixin(
            String mixinClassName,
            Predicate<String> isModLoaded,
            Function<String, Optional<String>> versionLookup
    ) {
        if (mixinClassName == null || !mixinClassName.startsWith(POLYDIUM_MIXIN_PREFIX)) {
            return false;
        }
        if (!isAdditiveCoexistActive(isModLoaded, versionLookup)) {
            return false;
        }
        if (CANCELLED_SPIRV_CACHE_MIXINS.contains(mixinClassName)) {
            return true;
        }
        if (CANCELLED_VULKAN_MIXINS.contains(mixinClassName)) {
            return isVulkanTakeoverActive(isModLoaded, versionLookup);
        }
        if (CANCELLED_OCCLUSION_MIXINS.contains(mixinClassName)) {
            return isOcclusionTakeoverActive(isModLoaded, versionLookup);
        }
        if (CANCELLED_PARTICLE_EXTRACT_MIXINS.contains(mixinClassName)) {
            return shouldCancelParticleExtractMixins(isModLoaded);
        }
        return false;
    }

    public static boolean shouldCancelMixin(String mixinClassName, Predicate<String> isModLoaded) {
        return shouldCancelMixin(mixinClassName, isModLoaded, PolydiumCoexistPolicy::getModVersionSafe);
    }

    /**
     * Returns the exact number of Polydium mixins targeted for cancellation under the current
     * mod/config/host state (independent of lazy class-loading timing at {@code ClientModInitializer}).
     */
    public static int plannedCancelCount(
            Predicate<String> isModLoaded,
            Function<String, Optional<String>> versionLookup
    ) {
        if (!isAdditiveCoexistActive(isModLoaded, versionLookup)) {
            return 0;
        }
        int total = CANCELLED_SPIRV_CACHE_MIXINS.size();
        if (isVulkanTakeoverActive(isModLoaded, versionLookup)) {
            total += CANCELLED_VULKAN_MIXINS.size();
        }
        if (isOcclusionTakeoverActive(isModLoaded, versionLookup)) {
            total += CANCELLED_OCCLUSION_MIXINS.size();
        }
        if (shouldCancelParticleExtractMixins(isModLoaded)) {
            total += CANCELLED_PARTICLE_EXTRACT_MIXINS.size();
        }
        return total;
    }

    /**
     * Records a Polydium mixin FQCN actually cancelled during MixinSquared bootstrap.
     */
    public static void recordCancelledMixin(String mixinClassName) {
        if (mixinClassName != null) {
            CANCELLED_MIXINS_RECORDED.add(mixinClassName);
        }
    }

    /**
     * Returns the count of distinct Polydium mixins cancelled so far by
     * {@link PolydiumVulkanMixinCanceller} in this JVM session.
     */
    public static int cancelledMixinCount() {
        return CANCELLED_MIXINS_RECORDED.size();
    }

    public static Set<String> cancelledMixinsSnapshot() {
        return Set.copyOf(CANCELLED_MIXINS_RECORDED);
    }

    /**
     * Guarded {@link FabricLoader#isModLoaded(String)} probe safe for early bootstrap and
     * offline unit tests.
     */
    public static boolean isModLoadedSafe(String modId) {
        try {
            FabricLoader loader = FabricLoader.getInstance();
            return loader != null && loader.isModLoaded(modId);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Guarded {@link FabricLoader#getModContainer(String)} version probe safe for early bootstrap
     * and offline unit tests.
     */
    public static Optional<String> getModVersionSafe(String modId) {
        Function<String, Optional<String>> override = modVersionOverrideForTesting;
        if (override != null) {
            Optional<String> result = override.apply(modId);
            return result != null ? result : Optional.empty();
        }
        try {
            FabricLoader loader = FabricLoader.getInstance();
            if (loader == null) {
                return Optional.empty();
            }
            return loader.getModContainer(modId)
                    .map(ModContainer::getMetadata)
                    .map(meta -> meta.getVersion().getFriendlyString());
        } catch (Throwable ignored) {
            return Optional.empty();
        }
    }

    /**
     * Formats a crisp single startup log line summarizing Polydium coexistence mode (Mode 1
     * additive vs Mode 2 Vulkan 1.4 TBDR takeover) and exact planned cancellation counts.
     */
    public static String formatStatusLine(
            boolean polydiumLoaded,
            boolean mixinSquaredLoaded,
            String polydiumVersion,
            Predicate<String> isModLoaded
    ) {
        if (!polydiumLoaded) {
            return "Borealium: Polydium not detected (native Vulkan stack active)";
        }
        if (!startupFlags().enabled()) {
            return "Borealium: Polydium surgical coexistence inactive (borealium.json enabled=false; "
                    + "preserving Polydium Vulkan stack)";
        }
        if (!isAdditivePropertyEnabled()) {
            return "Borealium: Polydium surgical additive coexistence disabled (-D" + SYSPROP_ADDITIVE
                    + "=false; standing down additive Borealium blit/staging/indirect/particle/SPIR-V hooks)";
        }
        if (!mixinSquaredLoaded) {
            return "Borealium: Polydium detected without MixinSquared (surgical coexistence unavailable; "
                    + "preserving Polydium Vulkan/occlusion/particle/SPIR-V stack)";
        }
        if (!isSupportedPolydiumVersion(polydiumVersion)) {
            return "Borealium: Polydium " + (polydiumVersion != null ? polydiumVersion : "unknown")
                    + " is outside audited surgical coexistence version (" + AUDITED_POLYDIUM_VERSION
                    + "); standing down Borealium coexistence hooks (override with -D"
                    + SYSPROP_FORCE_VERSION + "=true)";
        }
        Function<String, Optional<String>> verLookup =
                id -> ModCompatMatrix.MOD_POLYDIUM.equals(id) ? Optional.ofNullable(polydiumVersion) : Optional.empty();
        boolean mode2 = isVulkanTakeoverActive(isModLoaded, verLookup);
        boolean occTakeover = isOcclusionTakeoverActive(isModLoaded, verLookup);
        int spirv = CANCELLED_SPIRV_CACHE_MIXINS.size();
        int core = mode2 ? CANCELLED_VULKAN_MIXINS.size() : 0;
        int occ = occTakeover ? CANCELLED_OCCLUSION_MIXINS.size() : 0;
        int part = shouldCancelParticleExtractMixins(isModLoaded) ? CANCELLED_PARTICLE_EXTRACT_MIXINS.size() : 0;
        int planned = spirv + core + occ + part;
        int appliedSoFar = cancelledMixinCount();
        String verLabel = polydiumVersion != null ? polydiumVersion : AUDITED_POLYDIUM_VERSION;
        if (mode2) {
            return "Borealium: Polydium " + verLabel
                    + " Mode 2 Vulkan 1.4 TBDR takeover active (Borealium TBDR coalescer + ABI v2 stream + "
                    + (occTakeover ? "Borealium Hi-Z occlusion" : "Polydium OcclusionCuller")
                    + " + Polydium PresentThread/VMA/VkPipelineCache; planned " + planned
                    + " Polydium mixins [core=" + core + ", spirv=" + spirv + ", occlusion=" + occ
                    + ", particles=" + part + "]; " + appliedSoFar + " cancelled at init)";
        }
        return "Borealium: Polydium " + verLabel
                + " Mode 1 surgical additive coexistence active (keeping Polydium TBDR Vulkan + "
                + (occTakeover ? "Borealium Hi-Z occlusion" : "Polydium OcclusionCuller")
                + "; adding Borealium Sync2 blit stage narrowing + UMA staging coalescing + indirect ring sizing"
                + " + FP16/SPIR-V cache"
                + (part > 0 ? " + GPU-instanced particles" : "")
                + "; planned " + planned + " Polydium mixins [core=" + core + ", spirv=" + spirv
                + ", occlusion=" + occ + ", particles=" + part + "]; " + appliedSoFar + " cancelled at init)";
    }

    // --- Test hooks ---

    /**
     * Returns {@code true} iff any {@code set*ForTesting} override is currently installed.
     * Production runs keep this {@code false} permanently so {@link ModCompatMatrix} returns
     * constructor-cached {@code final boolean} fields with zero allocations.
     */
    public static boolean hasTestOverrides() {
        return testOverridesActive;
    }

    private static void updateTestOverridesFlag() {
        testOverridesActive = takeoverOverrideForTesting != null
                || additiveOverrideForTesting != null
                || occlusionTakeoverOverrideForTesting != null
                || forceVersionOverrideForTesting != null
                || startupFlagsOverrideForTesting != null
                || nativeAvailableOverrideForTesting != null
                || modVersionOverrideForTesting != null;
    }

    public static void setTakeoverOverrideForTesting(Boolean enabled) {
        takeoverOverrideForTesting = enabled;
        updateTestOverridesFlag();
    }

    public static void setAdditiveCoexistOverrideForTesting(Boolean enabled) {
        additiveOverrideForTesting = enabled;
        updateTestOverridesFlag();
    }

    public static void setOcclusionTakeoverOverrideForTesting(Boolean enabled) {
        occlusionTakeoverOverrideForTesting = enabled;
        updateTestOverridesFlag();
    }

    public static void setForceVersionOverrideForTesting(Boolean force) {
        forceVersionOverrideForTesting = force;
        updateTestOverridesFlag();
    }

    public static void setStartupFlagsForTesting(StartupFlags flags) {
        startupFlagsOverrideForTesting = flags;
        updateTestOverridesFlag();
    }

    public static void setNativeAvailableOverrideForTesting(Boolean available) {
        nativeAvailableOverrideForTesting = available;
        updateTestOverridesFlag();
    }

    public static void setModVersionOverrideForTesting(Function<String, Optional<String>> lookup) {
        modVersionOverrideForTesting = lookup;
        updateTestOverridesFlag();
    }

    public static void resetForTesting() {
        takeoverOverrideForTesting = null;
        additiveOverrideForTesting = null;
        occlusionTakeoverOverrideForTesting = null;
        forceVersionOverrideForTesting = null;
        startupFlagsOverrideForTesting = null;
        nativeAvailableOverrideForTesting = null;
        modVersionOverrideForTesting = null;
        testOverridesActive = false;
        cachedStartupFlags = null;
        cachedNativeAvailable = null;
        CANCELLER_REGISTERED.set(false);
        CANCELLED_MIXINS_RECORDED.clear();
    }
}
