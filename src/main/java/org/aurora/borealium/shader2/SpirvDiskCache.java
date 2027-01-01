package org.aurora.borealium.shader2;

import com.mojang.renderpearl.api.pipeline.ShaderType;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.renderer.ShaderDefines;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Content-hashed persistent SPIR-V disk cache stored under {@code <gameDir>/.cache/borealium-spirv/}.
 *
 * <p>Keys incorporate {@code (mcVersion, borealiumShaderRev, driverInfo, shaderName, stage,
 * compileFlags, shadercOptLevel, fp16, extPack, spirvOptMode, spirvOptVersionTag, sortedDefines,
 * sourceSha256, resolvedIncludesSha256)} so any change in vanilla version, Borealium shader
 * revision, GPU driver version, compiler flags, resource packs, or active includes automatically
 * invalidates stale entries.
 */
public final class SpirvDiskCache {
    private static final Logger LOGGER = LoggerFactory.getLogger("Borealium/SpirvCache");

    /** Standard SPIR-V little-endian magic number (0x07230203). */
    public static final int SPIRV_MAGIC = 0x07230203;
    public static final int MIN_SPIRV_BYTES = 20;

    private static final Pattern INCLUDE_DIRECTIVE =
        Pattern.compile("^\\s*#\\s*(?:include|moj_import)\\s+[<\"]([^>\"]+)[>\"]", Pattern.MULTILINE);

    private static volatile SpirvDiskCache defaultInstance;

    private final Path cacheRoot;
    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
    private final AtomicLong stores = new AtomicLong();
    private final AtomicLong errors = new AtomicLong();
    private final AtomicBoolean loggedError = new AtomicBoolean();

    public SpirvDiskCache(Path cacheRoot) {
        this.cacheRoot = cacheRoot;
    }

    public static SpirvDiskCache defaultInstance() {
        SpirvDiskCache current = defaultInstance;
        if (current != null) {
            return current;
        }
        synchronized (SpirvDiskCache.class) {
            if (defaultInstance == null) {
                defaultInstance = new SpirvDiskCache(resolveDefaultCacheDir());
            }
            return defaultInstance;
        }
    }

    static Path resolveDefaultCacheDir() {
        try {
            Path gameDir = FabricLoader.getInstance().getGameDir();
            if (gameDir != null) {
                return gameDir.resolve(".cache").resolve("borealium-spirv");
            }
        } catch (Throwable ignored) {
            // FabricLoader unavailable in unit test environment
        }
        return Path.of(".cache", "borealium-spirv");
    }

    public Path cacheRoot() {
        return cacheRoot;
    }

    /**
     * Computes a deterministic SHA-256 hex cache key covering compiler options, defines,
     * root GLSL source, and transitively resolved {@code #include} / {@code #moj_import} contents.
     */
    public static String computeKey(
        String mcVersion,
        String borealiumShaderRev,
        String shaderName,
        ShaderType stage,
        boolean isZeroToOne,
        boolean shaderDrawParameters,
        boolean explicitDepthRequired,
        int shadercOptLevel,
        ShaderDefines defines,
        String source,
        String includesFingerprint
    ) {
        return computeKey(
            mcVersion,
            borealiumShaderRev,
            shaderName,
            stage,
            isZeroToOne,
            shaderDrawParameters,
            explicitDepthRequired,
            shadercOptLevel,
            Shader2Caps.isExplicitFloat16Active(),
            ShaderPackCompatGuard.isExternalShaderPackActive(),
            defines,
            source,
            includesFingerprint
        );
    }

    /**
     * Computes a deterministic SHA-256 hex cache key covering compiler options, FP16/shader-pack
     * mode, defines, root GLSL source, and transitively resolved include contents.
     */
    public static String computeKey(
        String mcVersion,
        String borealiumShaderRev,
        String shaderName,
        ShaderType stage,
        boolean isZeroToOne,
        boolean shaderDrawParameters,
        boolean explicitDepthRequired,
        int shadercOptLevel,
        boolean explicitFloat16Active,
        boolean externalShaderPackActive,
        ShaderDefines defines,
        String source,
        String includesFingerprint
    ) {
        return computeKey(
            mcVersion,
            borealiumShaderRev,
            shaderName,
            stage,
            isZeroToOne,
            shaderDrawParameters,
            explicitDepthRequired,
            shadercOptLevel,
            explicitFloat16Active,
            externalShaderPackActive,
            TerrainSpirvOptimizer.MODE_OFF,
            defines,
            source,
            includesFingerprint
        );
    }

    /**
     * Computes a deterministic SHA-256 hex cache key covering compiler options, FP16/shader-pack
     * mode, terrain SPIR-V optimization mode, defines, root GLSL source, and transitively
     * resolved include contents.
     */
    public static String computeKey(
        String mcVersion,
        String borealiumShaderRev,
        String shaderName,
        ShaderType stage,
        boolean isZeroToOne,
        boolean shaderDrawParameters,
        boolean explicitDepthRequired,
        int shadercOptLevel,
        boolean explicitFloat16Active,
        boolean externalShaderPackActive,
        int terrainSpirvOptMode,
        ShaderDefines defines,
        String source,
        String includesFingerprint
    ) {
        return computeKey(
            mcVersion,
            borealiumShaderRev,
            shaderName,
            stage,
            isZeroToOne,
            shaderDrawParameters,
            explicitDepthRequired,
            shadercOptLevel,
            explicitFloat16Active,
            externalShaderPackActive,
            terrainSpirvOptMode,
            "",
            defines,
            source,
            includesFingerprint
        );
    }

    /**
     * Computes a deterministic SHA-256 hex cache key covering compiler options, FP16/shader-pack
     * mode, terrain SPIR-V optimization mode and {@code spirv-opt} tool version tag, active GPU
     * driver info, defines, root GLSL source, and transitively resolved include contents.
     */
    public static String computeKey(
        String mcVersion,
        String borealiumShaderRev,
        String shaderName,
        ShaderType stage,
        boolean isZeroToOne,
        boolean shaderDrawParameters,
        boolean explicitDepthRequired,
        int shadercOptLevel,
        boolean explicitFloat16Active,
        boolean externalShaderPackActive,
        int terrainSpirvOptMode,
        String spirvOptVersionTag,
        ShaderDefines defines,
        String source,
        String includesFingerprint
    ) {
        return computeKey(
            mcVersion,
            borealiumShaderRev,
            Shader2Caps.detectedDriverInfo(),
            shaderName,
            stage,
            isZeroToOne,
            shaderDrawParameters,
            explicitDepthRequired,
            shadercOptLevel,
            explicitFloat16Active,
            externalShaderPackActive,
            terrainSpirvOptMode,
            spirvOptVersionTag,
            defines,
            source,
            includesFingerprint
        );
    }

    /**
     * Full cache-key computation explicitly incorporating {@code driverInfo} (GPU driver version)
     * alongside shader source hash, optimization level, tool fingerprint, and defines.
     */
    public static String computeKey(
        String mcVersion,
        String borealiumShaderRev,
        String driverInfo,
        String shaderName,
        ShaderType stage,
        boolean isZeroToOne,
        boolean shaderDrawParameters,
        boolean explicitDepthRequired,
        int shadercOptLevel,
        boolean explicitFloat16Active,
        boolean externalShaderPackActive,
        int terrainSpirvOptMode,
        String spirvOptVersionTag,
        ShaderDefines defines,
        String source,
        String includesFingerprint
    ) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("mc=").append(mcVersion != null ? mcVersion : "").append('\n');
        sb.append("rev=").append(borealiumShaderRev != null ? borealiumShaderRev : "").append('\n');
        sb.append("drv=").append(driverInfo != null ? driverInfo : "").append('\n');
        sb.append("name=").append(shaderName != null ? shaderName : "").append('\n');
        sb.append("stage=").append(stage != null ? stage.name() : "").append('\n');
        sb.append("z01=").append(isZeroToOne ? '1' : '0')
            .append(",drawParams=").append(shaderDrawParameters ? '1' : '0')
            .append(",expDepth=").append(explicitDepthRequired ? '1' : '0')
            .append(",opt=").append(shadercOptLevel)
            .append(",fp16=").append(explicitFloat16Active ? '1' : '0')
            .append(",extPack=").append(externalShaderPackActive ? '1' : '0')
            .append(",tspv=").append(terrainSpirvOptMode)
            .append(",tspvVer=").append(spirvOptVersionTag != null ? spirvOptVersionTag : "")
            .append('\n');

        if (defines != null && !defines.isEmpty()) {
            TreeMap<String, String> sortedValues = new TreeMap<>(defines.values());
            for (Map.Entry<String, String> e : sortedValues.entrySet()) {
                sb.append("D:").append(e.getKey()).append('=').append(e.getValue()).append('\n');
            }
            List<String> sortedFlags = new ArrayList<>(defines.flags());
            Collections.sort(sortedFlags);
            for (String f : sortedFlags) {
                sb.append("F:").append(f).append('\n');
            }
        }

        sb.append("src=").append(VanillaShaderFingerprints.sha256Hex(source != null ? source : "")).append('\n');
        sb.append("inc=").append(includesFingerprint != null ? includesFingerprint : "").append('\n');
        return VanillaShaderFingerprints.sha256Hex(sb.toString());
    }

    /**
     * Computes a deterministic SHA-256 fingerprint of all transitively referenced
     * {@code #include <...>} files reachable from {@code rootSource}.
     */
    public static String computeIncludesFingerprint(String rootSource, Function<String, String> includeResolver) {
        if (rootSource == null || rootSource.isEmpty() || includeResolver == null) {
            return "";
        }
        Set<String> visited = new HashSet<>();
        ArrayDeque<String> queue = new ArrayDeque<>();
        enqueueIncludes(rootSource, visited, queue);
        if (queue.isEmpty()) {
            return "";
        }

        TreeMap<String, String> resolved = new TreeMap<>();
        while (!queue.isEmpty()) {
            String incId = queue.poll();
            String content = includeResolver.apply(incId);
            if (content == null) {
                resolved.put(incId, "<missing>");
            } else {
                resolved.put(incId, VanillaShaderFingerprints.sha256Hex(content));
                enqueueIncludes(content, visited, queue);
            }
        }

        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (Map.Entry<String, String> e : resolved.entrySet()) {
                md.update(e.getKey().getBytes(StandardCharsets.UTF_8));
                md.update((byte) '=');
                md.update(e.getValue().getBytes(StandardCharsets.UTF_8));
                md.update((byte) '\n');
            }
            return VanillaShaderFingerprints.sha256Hex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void enqueueIncludes(String source, Set<String> visited, ArrayDeque<String> queue) {
        Matcher m = INCLUDE_DIRECTIVE.matcher(source);
        while (m.find()) {
            String incId = m.group(1).trim();
            if (!incId.isEmpty() && visited.add(incId)) {
                queue.add(incId);
            }
        }
    }

    /**
     * Validates that {@code bytes} is a structurally well-formed little-endian SPIR-V module.
     */
    public static boolean isValidSpirv(byte[] bytes) {
        return TerrainSpirvOptimizer.isStructurallyValidSpirv(bytes);
    }

    /**
     * Loads cached SPIR-V bytes for {@code key}, or returns {@code null} on miss/corruption.
     */
    public byte[] load(String key) {
        if (key == null || key.length() < 4) {
            misses.incrementAndGet();
            return null;
        }
        Path file = entryPath(key);
        if (!Files.isRegularFile(file)) {
            misses.incrementAndGet();
            return null;
        }
        try {
            byte[] bytes = Files.readAllBytes(file);
            if (!TerrainSpirvOptimizer.isStructurallyValidSpirv(bytes)) {
                misses.incrementAndGet();
                Files.deleteIfExists(file);
                return null;
            }
            hits.incrementAndGet();
            return bytes;
        } catch (IOException e) {
            misses.incrementAndGet();
            recordError("read", file, e);
            return null;
        }
    }

    /**
     * Atomically stores valid SPIR-V bytes to disk under {@code key}.
     */
    public void store(String key, byte[] spvBytes) {
        if (key == null || key.length() < 4 || !isValidSpirv(spvBytes)) {
            return;
        }
        Path target = entryPath(key);
        Path parent = target.getParent();
        Path tmp = null;
        try {
            if (parent != null) {
                Files.createDirectories(parent);
            }
            tmp = Files.createTempFile(parent, key.substring(0, 8) + "-", ".tmp");
            Files.write(tmp, spvBytes);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            stores.incrementAndGet();
        } catch (IOException e) {
            recordError("write", target, e);
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                }
            }
        }
    }

    /**
     * Copies a cached SPIR-V {@code byte[]} into an LWJGL {@link MemoryUtil#memCalloc(int)}
     * buffer matching {@code GlslCompiler.compileToSpv} ownership semantics (freed by
     * {@code SPIRVModule.close()} via {@code MemoryUtil.memFree}).
     */
    public static ByteBuffer allocateNativeSpvBuffer(byte[] spvBytes) {
        ByteBuffer buf = MemoryUtil.memCalloc(spvBytes.length);
        buf.put(spvBytes);
        buf.flip();
        return buf;
    }

    /**
     * Extracts a defensive {@code byte[]} snapshot from a {@link ByteBuffer} without mutating
     * its position or limit.
     */
    public static byte[] copyBufferBytes(ByteBuffer spv) {
        if (spv == null || !spv.hasRemaining()) {
            return null;
        }
        ByteBuffer dup = spv.slice();
        byte[] out = new byte[dup.remaining()];
        dup.get(out);
        return out;
    }

    private Path entryPath(String key) {
        return cacheRoot.resolve(key.substring(0, 2)).resolve(key + ".spv");
    }

    private void recordError(String op, Path path, IOException e) {
        errors.incrementAndGet();
        if (loggedError.compareAndSet(false, true)) {
            LOGGER.warn("SPIR-V disk cache {} failed for {}: {}", op, path, e.getMessage());
        }
    }

    public long hits() { return hits.get(); }
    public long misses() { return misses.get(); }
    public long stores() { return stores.get(); }
    public long errors() { return errors.get(); }

    public static void setDefaultInstanceForTesting(SpirvDiskCache cache) {
        defaultInstance = cache;
    }

    public static void resetDefaultForTesting() {
        defaultInstance = null;
    }
}
