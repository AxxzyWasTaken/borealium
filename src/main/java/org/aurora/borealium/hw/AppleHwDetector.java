package org.aurora.borealium.hw;

import org.aurora.borealium.api.BorealiumMetrics;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Detects Apple Silicon / host CPU topology, caches the immutable {@link AppleHwProfile},
 * publishes SoC/core metrics into {@link BorealiumMetrics}, and provides pure-Java parsing helpers.
 */
public final class AppleHwDetector {
    private static final int ABI_VERSION = 1;

    private static final Map<String, String> APPLE_SOC_TABLE = createAppleSocTable();

    private static final List<String> ARM64_UMA_PREFIXES = List.of(
            "apple,", "qcom,", "rockchip,", "amlogic,", "mediatek,",
            "brcm,", "nvidia,tegra", "allwinner,", "samsung,exynos",
            "asahi", "aurora"
    );

    private static volatile AppleHwProfile cachedProfile;

    private AppleHwDetector() {}

    /**
     * Core partition result from capacity / max-frequency classification.
     */
    public record CorePartition(
            int totalCores,
            int pCores,
            int eCores,
            long pCoreMask,
            long eCoreMask
    ) {}

    /**
     * Device-tree SoC identification result.
     */
    public record SocInfo(
            boolean appleSilicon,
            boolean uma,
            String socName
    ) {}

    /**
     * Returns the cached hardware profile, lazily detecting and publishing metrics on first access.
     */
    public static AppleHwProfile getProfile() {
        AppleHwProfile profile = cachedProfile;
        if (profile == null) {
            synchronized (AppleHwDetector.class) {
                profile = cachedProfile;
                if (profile == null) {
                    profile = detectAndPublish();
                }
            }
        }
        return profile;
    }

    /**
     * Forces hardware detection, caches the result, and publishes SoC name & P/E counts to {@link BorealiumMetrics}.
     */
    public static synchronized AppleHwProfile detectAndPublish() {
        AppleHwProfile profile = AppleHwNative.detectHardware();
        cachedProfile = profile;
        publishMetrics(profile);
        return profile;
    }

    /**
     * Publishes detected hardware identity and core counts to {@link BorealiumMetrics}.
     */
    public static void publishMetrics(AppleHwProfile profile) {
        if (profile == null) {
            return;
        }
        BorealiumMetrics.INSTANCE.setActiveSocName(profile.socName());
        BorealiumMetrics.INSTANCE.setCoreCounts(profile.pCores(), profile.eCores());
    }

    /**
     * Partitions sequential CPUs {@code 0..capacities.length-1} by capacity or max frequency
     * into P-cores (max capacity tier) and E-cores (lower capacity tier).
     */
    public static CorePartition partitionCapacities(long[] capacities) {
        if (capacities == null || capacities.length == 0) {
            return new CorePartition(0, 0, 0, 0L, 0L);
        }
        int[] cpuIds = new int[capacities.length];
        for (int i = 0; i < capacities.length; i++) {
            cpuIds[i] = i;
        }
        return partitionCapacities(cpuIds, capacities);
    }

    /**
     * Partitions arbitrary online CPU IDs by capacity or max frequency into P-core and E-core tiers.
     * Cores within 90% of the maximum capacity belong to the P-core tier; cores strictly below 90%
     * belong to the E-core tier. Homogeneous tables place all cores in the P-core tier with 0 E-cores.
     */
    public static CorePartition partitionCapacities(int[] cpuIds, long[] capacities) {
        if (cpuIds == null || capacities == null || cpuIds.length == 0 || cpuIds.length != capacities.length) {
            return new CorePartition(0, 0, 0, 0L, 0L);
        }

        long minCap = Long.MAX_VALUE;
        long maxCap = 0L;
        for (long rawCap : capacities) {
            long cap = rawCap > 0L ? rawCap : 1024L;
            if (cap < minCap) minCap = cap;
            if (cap > maxCap) maxCap = cap;
        }

        boolean heterogeneous = maxCap > 0L && (minCap * 10L < maxCap * 9L);
        int pCores = 0;
        int eCores = 0;
        long pMask = 0L;
        long eMask = 0L;

        for (int i = 0; i < cpuIds.length; i++) {
            int id = cpuIds[i];
            long cap = capacities[i] > 0L ? capacities[i] : 1024L;
            boolean isP = !heterogeneous || (cap * 10L >= maxCap * 9L);
            if (isP) {
                pCores++;
                if (id >= 0 && id < 64) {
                    pMask |= (1L << id);
                }
            } else {
                eCores++;
                if (id >= 0 && id < 64) {
                    eMask |= (1L << id);
                }
            }
        }

        return new CorePartition(cpuIds.length, pCores, eCores, pMask, eMask);
    }

    /**
     * Parses a Linux sysfs CPU list string (e.g. {@code "0-13"} or {@code "0-3,8-15"}) into sorted unique CPU IDs.
     */
    public static int[] parseCpuList(String cpuList) {
        if (cpuList == null || cpuList.isBlank()) {
            return new int[0];
        }
        TreeSet<Integer> ids = new TreeSet<>();
        for (String part : cpuList.trim().split(",")) {
            String token = part.trim();
            if (token.isEmpty()) {
                continue;
            }
            int dash = token.indexOf('-');
            try {
                if (dash >= 0) {
                    int start = Integer.parseInt(token.substring(0, dash).trim());
                    int end = Integer.parseInt(token.substring(dash + 1).trim());
                    if (start >= 0 && end >= start) {
                        int cappedEnd = Math.min(end, 255);
                        for (int c = start; c <= cappedEnd; c++) {
                            ids.add(c);
                        }
                    }
                } else {
                    int id = Integer.parseInt(token);
                    if (id >= 0 && id < 256) {
                        ids.add(id);
                    }
                }
            } catch (NumberFormatException ignored) {
                // Skip malformed range entries defensively
            }
        }
        int[] result = new int[ids.size()];
        int idx = 0;
        for (int id : ids) {
            result[idx++] = id;
        }
        return result;
    }

    /**
     * Identifies Apple Silicon SoC and UMA status from NUL-delimited device-tree {@code compatible}
     * bytes and optional {@code model} string.
     */
    public static SocInfo parseDeviceTreeSoc(byte[] compatibleBytes, String modelString, boolean arm64) {
        boolean isApple = false;
        boolean umaFromDt = false;
        String matchedSoc = null;
        String matchedSocId = null;
        String firstAppleToken = null;

        if (compatibleBytes != null && compatibleBytes.length > 0) {
            int start = 0;
            for (int i = 0; i <= compatibleBytes.length; i++) {
                if (i == compatibleBytes.length || compatibleBytes[i] == 0) {
                    if (i > start) {
                        String tok = new String(compatibleBytes, start, i - start, StandardCharsets.UTF_8).trim();
                        if (!tok.isEmpty()) {
                            if (tok.startsWith("apple,")) {
                                isApple = true;
                                String suffix = tok.substring("apple,".length());
                                if (firstAppleToken == null && !suffix.isEmpty()) {
                                    firstAppleToken = suffix;
                                }
                                String known = APPLE_SOC_TABLE.get(tok);
                                if (known != null) {
                                    matchedSoc = known;
                                    matchedSocId = suffix;
                                }
                            }
                            for (String prefix : ARM64_UMA_PREFIXES) {
                                if (tok.startsWith(prefix)) {
                                    umaFromDt = true;
                                    break;
                                }
                            }
                        }
                    }
                    start = i + 1;
                }
            }
        }

        String trimmedModel = modelString != null ? modelString.replace("\0", "").trim() : "";
        if (!isApple && trimmedModel.startsWith("Apple")) {
            isApple = true;
        }

        if (isApple) {
            String name;
            if (matchedSoc != null && matchedSocId != null) {
                name = matchedSoc + " (" + matchedSocId + ")";
            } else if (!trimmedModel.isEmpty()) {
                name = truncate(trimmedModel, 63);
            } else if (firstAppleToken != null) {
                name = "Apple Silicon (" + firstAppleToken + ")";
            } else {
                name = "Apple Silicon";
            }
            return new SocInfo(true, true, name);
        }

        boolean isUma = arm64 && umaFromDt;
        String name = !trimmedModel.isEmpty() ? truncate(trimmedModel, 63) : "";
        return new SocInfo(false, isUma, name);
    }

    /**
     * Pure-Java fallback topology detector reading Linux device-tree and sysfs paths directly.
     */
    static AppleHwProfile detectJavaFallback() {
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        boolean isArm64 = arch.contains("aarch64") || arch.contains("arm64");
        return detectFromPaths(
                Path.of("/proc/device-tree"),
                Path.of("/sys/devices/system/cpu"),
                Path.of("/proc/cpuinfo"),
                isArm64,
                isArm64
        );
    }

    /**
     * Pure-Java sysfs/device-tree reader supporting custom roots for deterministic unit tests.
     */
    public static AppleHwProfile detectFromPaths(Path dtRoot,
                                                 Path cpuRoot,
                                                 Path cpuinfoPath,
                                                 boolean arm64,
                                                 boolean neon) {
        byte[] compatBytes = readBytesQuietly(dtRoot != null ? dtRoot.resolve("compatible") : null);
        String modelStr = readStringQuietly(dtRoot != null ? dtRoot.resolve("model") : null);
        SocInfo soc = parseDeviceTreeSoc(compatBytes, modelStr, arm64);

        String socName = soc.socName();
        if (socName == null || socName.isEmpty()) {
            socName = readCpuinfoModelName(cpuinfoPath);
        }
        if (socName == null || socName.isEmpty()) {
            socName = arm64 ? "Generic ARM64" : "Generic x86_64";
        }

        int[] cpus = discoverOnlineCpus(cpuRoot);
        long[] caps = probeCapacities(cpuRoot, cpus);
        CorePartition partition = partitionCapacities(cpus, caps);

        return new AppleHwProfile(
                ABI_VERSION,
                partition.totalCores(),
                partition.pCores(),
                partition.eCores(),
                partition.pCoreMask(),
                partition.eCoreMask(),
                arm64,
                soc.appleSilicon(),
                neon,
                soc.uma(),
                socName
        );
    }

    private static int[] discoverOnlineCpus(Path cpuRoot) {
        if (cpuRoot != null && Files.isDirectory(cpuRoot)) {
            String onlineStr = readStringQuietly(cpuRoot.resolve("online"));
            if (onlineStr != null && !onlineStr.isBlank()) {
                int[] parsed = parseCpuList(onlineStr);
                if (parsed.length > 0) {
                    return parsed;
                }
            }
            TreeSet<Integer> ids = new TreeSet<>();
            try (Stream<Path> stream = Files.list(cpuRoot)) {
                stream.forEach(p -> {
                    String name = p.getFileName().toString();
                    if (name.startsWith("cpu") && name.length() > 3 && Character.isDigit(name.charAt(3))) {
                        try {
                            int id = Integer.parseInt(name.substring(3));
                            if (id >= 0 && id < 256) {
                                Long on = readLongQuietly(p.resolve("online"));
                                if (on == null || on != 0L) {
                                    ids.add(id);
                                }
                            }
                        } catch (NumberFormatException ignored) {
                            // Ignore non-numeric cpu* directories such as cpufreq/cpuidle
                        }
                    }
                });
            } catch (IOException ignored) {
                // Fall back to JVM availableProcessors
            }
            if (!ids.isEmpty()) {
                int[] res = new int[ids.size()];
                int idx = 0;
                for (int id : ids) res[idx++] = id;
                return res;
            }
        }
        int n = Math.max(1, Runtime.getRuntime().availableProcessors());
        int[] fallback = new int[n];
        for (int i = 0; i < n; i++) fallback[i] = i;
        return fallback;
    }

    private static long[] probeCapacities(Path cpuRoot, int[] cpus) {
        long[] result = new long[cpus.length];
        for (int i = 0; i < cpus.length; i++) {
            result[i] = 1024L;
        }
        if (cpuRoot == null || !Files.isDirectory(cpuRoot) || cpus.length == 0) {
            return result;
        }

        long[] tmp = new long[cpus.length];
        int capOk = 0;
        for (int i = 0; i < cpus.length; i++) {
            Long val = readLongQuietly(cpuRoot.resolve("cpu" + cpus[i]).resolve("cpu_capacity"));
            if (val != null && val > 0L) {
                tmp[i] = val;
                capOk++;
            }
        }
        if (capOk == cpus.length) {
            return tmp;
        }

        int freqOk = 0;
        for (int i = 0; i < cpus.length; i++) {
            Long val = readLongQuietly(cpuRoot.resolve("cpu" + cpus[i]).resolve("cpufreq").resolve("cpuinfo_max_freq"));
            if (val != null && val > 0L) {
                tmp[i] = val;
                freqOk++;
            }
        }
        if (freqOk == cpus.length) {
            return tmp;
        }

        return result;
    }

    private static String readCpuinfoModelName(Path cpuinfoPath) {
        if (cpuinfoPath == null || !Files.isRegularFile(cpuinfoPath)) {
            return "";
        }
        try {
            List<String> lines = Files.readAllLines(cpuinfoPath, StandardCharsets.UTF_8);
            for (String line : lines) {
                if (line.startsWith("model name") || line.startsWith("Model")) {
                    int colon = line.indexOf(':');
                    if (colon >= 0) {
                        String val = line.substring(colon + 1).trim();
                        if (!val.isEmpty()) {
                            return truncate(val, 63);
                        }
                    }
                }
            }
        } catch (IOException ignored) {
            // Best-effort metadata
        }
        return "";
    }

    private static byte[] readBytesQuietly(Path path) {
        if (path == null || !Files.isRegularFile(path)) {
            return null;
        }
        try {
            return Files.readAllBytes(path);
        } catch (IOException ignored) {
            return null;
        }
    }

    private static String readStringQuietly(Path path) {
        byte[] bytes = readBytesQuietly(path);
        return bytes != null ? new String(bytes, StandardCharsets.UTF_8) : null;
    }

    private static Long readLongQuietly(Path path) {
        String s = readStringQuietly(path);
        if (s == null) {
            return null;
        }
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String truncate(String s, int maxLen) {
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    private static Map<String, String> createAppleSocTable() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("apple,t8103", "Apple M1");
        map.put("apple,t6000", "Apple M1 Pro");
        map.put("apple,t6001", "Apple M1 Max");
        map.put("apple,t6002", "Apple M1 Ultra");
        map.put("apple,t8112", "Apple M2");
        map.put("apple,t6020", "Apple M2 Pro");
        map.put("apple,t6021", "Apple M2 Max");
        map.put("apple,t6022", "Apple M2 Ultra");
        map.put("apple,t8122", "Apple M3");
        map.put("apple,t6030", "Apple M3 Pro");
        map.put("apple,t6031", "Apple M3 Max");
        map.put("apple,t6034", "Apple M3 Ultra");
        map.put("apple,t8132", "Apple M4");
        map.put("apple,t6040", "Apple M4 Pro");
        map.put("apple,t6041", "Apple M4 Max");
        map.put("apple,t6042", "Apple M4 Ultra");
        map.put("apple,t8142", "Apple M5");
        map.put("apple,t6050", "Apple M5 Pro");
        map.put("apple,t6051", "Apple M5 Max");
        map.put("apple,t6052", "Apple M5 Ultra");
        return Map.copyOf(map);
    }
}
