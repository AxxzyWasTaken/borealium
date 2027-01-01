package org.aurora.borealium.shader2;

import com.mojang.renderpearl.api.pipeline.ShaderType;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * Exact SHA-256 fingerprints of unmodified Minecraft 26.3 vanilla core shaders, post shaders,
 * and OIT {@code #include} files eligible for Wave 2F1 rewriting.
 *
 * <p>Any shader whose normalized source diverges from the vanilla hash (e.g., overridden by a
 * custom core-shader resource pack or mod) is bypassed untouched.
 */
public final class VanillaShaderFingerprints {
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private static final Map<String, String> VANILLA_SHA256;

    static {
        Map<String, String> m = new HashMap<>();
        // OIT core & include shaders
        m.put("minecraft:core/oit_composite|fsh", "c58f1d9953aeb26d79deaef9c21bb82d522a386a02d48f0953dfb938459f97ff");
        m.put("minecraft:core/oit_depth_bounds_cull|fsh", "c5866e8104be7d82e292a4366efeec0958272646143e505990cb27ba2f22511d");
        m.put("minecraft:oit_add_transmittance.glsl|inc", "79f5b662a4550428757bac08b9e725dae775d9efc73416b96940009c8ae2a8f4");
        m.put("minecraft:oit_sample.glsl|inc", "92c2735235ac4c7122230baeac027b24784d0d2d4cc0b3740c2ca97855832b90");

        // End Portal & Post shaders
        m.put("minecraft:core/rendertype_end_portal|fsh", "52ca2dfaf15143bb6b78b42b62094d8a851dcd65eb5c47e3eef5fd70be6c2e88");
        m.put("minecraft:post/box_blur|fsh", "d718f5ae3865fcb3682a94f096c768880404c1814e6aed0f1ddebf7cca2f80cf");
        m.put("minecraft:post/entity_sobel|fsh", "fd9415befcb553d14b6464b96d9df2df3f42b9ee02169de591b4cf7e6882752a");
        m.put("minecraft:post/entity_outline_box_blur|fsh", "692dcedeb9550c7f43927c39e04e3985e658aab7086d6c62682601a650122a8e");
        m.put("minecraft:post/color_convolve|fsh", "8f2692ee48b4c53fc8d0160ed245ae255a3c965cee1e386be243211430120cfe");
        m.put("minecraft:post/bits|fsh", "747cbbe13c91b222b4514362fe134329d9441cd93302737e3e0f0070929c648d");

        // Paired core VS+FS shaders
        m.put("minecraft:core/entity|vsh", "17d9e367130a9e7350487fb476e2ccf90e0e43dda46361cb29d445c5e8aa2f93");
        m.put("minecraft:core/entity|fsh", "b349430785b693e8635765b7804034e28c3e6ec0e91f21fb9c224b4e226a90fa");
        m.put("minecraft:core/item|vsh", "e93b1d107401135ba2c9f709f381a7d78a98321c64cc1bebddd6bfd7ef9306ef");
        m.put("minecraft:core/item|fsh", "fe75ae09610add034d2578dff26ad4e95e75625253d7f7275d076da15ecc92c4");
        m.put("minecraft:core/block|vsh", "3c2508a469916fa10c37d1e368b7de8e7505e289bb87c2134aaaf5fed992a9ea");
        m.put("minecraft:core/block|fsh", "bb8c8bbbae9227219e68ea3f0dab4ef6586c1dd4f745cab16c635c1553ed2ca9");
        m.put("minecraft:core/clouds|vsh", "8bdfe295d20d11c9c8136ecc4b0269ddf28e8ce2423b019b4f121feb9704f234");
        m.put("minecraft:core/clouds|fsh", "98ed038991d16691b4fda45a82436025fa54d90f11840dd6ce42b8359bf76588");
        m.put("minecraft:core/sky|vsh", "3c822e788e0040b19963a04e9d0b21ccdef5fb21de4bbae93d8701a3222c578f");
        m.put("minecraft:core/sky|fsh", "e677b2df88e9e697a6aa33800d865e456cf8ea05e16f513628d8e702092d8501");
        m.put("minecraft:core/particle|vsh", "ac1752f8f4020d484c8529a59868949fb4f64fff522a61a5b88dc1f7bd8adb5d");
        m.put("minecraft:core/particle|fsh", "8a5bfb706fea404b739edb982bd3eeabbd7d64fd2c75987f0ef5021d16f1ee1c");
        m.put("minecraft:core/text|vsh", "c5aab3569c07200a3d24c40f6ed2a5716b6694acd015b81e763398b7ff3ddc1f");
        m.put("minecraft:core/text|fsh", "08a3b585cf52e39b66e2689132b6a996d81446e9cc6ab1eab73bbcca38186d43");

        // Shared MC 26.3 includes
        m.put("minecraft:fog.glsl|inc", "c96edf62b3dca66b2dc314516b0cd74f2e12fbe7514342e28a5440ad8dfc49be");
        m.put("minecraft:texture_sampling.glsl|inc", "ffd52a2ed71dc43f83295c71ba7648e20b5b81d3ae43b8d64b027b1881c55c7b");

        // Fragment-only & additional paired core shaders
        m.put("minecraft:core/gui|fsh", "b018346d9e12b110a59e4d125fcbbf196fbfa65e54d3ddb6992e9b10689dd1ac");
        m.put("minecraft:core/position_tex_color|fsh", "598daa2518ddc018438107cd7e2eb0375b4c083f5c00152662b03c5e0ac8b7ff");
        m.put("minecraft:core/position_tex|fsh", "33d26139d3b29a9e5cda59733da4d427875081560cd8b27b5d896107a70dc2e1");
        m.put("minecraft:core/position_color|fsh", "9bb40dbfd5ea3f1d3a9f65f68c7f042dede1233481093c62506780a9e9d01ab8");
        m.put("minecraft:core/glint|fsh", "c15e7d6f86435de757a759a9863b015cd538597f8f00ba6807d70c70a312f942");
        m.put("minecraft:core/terrain|vsh", "001120e03dd7b9d690d3c98a1563334497c465f79ce14dc557d3d4caa02299a0");
        m.put("minecraft:core/terrain|fsh", "e440d13f0c3c3aa0ae584a7e006410e4318922c5bc3c94a7a1be28b89b221bf9");
        m.put("minecraft:core/position|vsh", "3c822e788e0040b19963a04e9d0b21ccdef5fb21de4bbae93d8701a3222c578f");
        m.put("minecraft:core/position|fsh", "6f5daf69682e2a72685a95c7075d89e67ae924d1e948ab3f8ecf4ea39d5fcbaa");
        m.put("minecraft:core/rendertype_beacon_beam|fsh", "91c0c0238bdd6a8fe1fc178e9d05a8730905087a6095e45ed5efd218de9c38a1");
        m.put("minecraft:core/rendertype_entity_shadow|vsh", "c35eb8508499184e7e4f23cf25d70086e10afdbbaccb8032160ebfb8011145e7");
        m.put("minecraft:core/rendertype_entity_shadow|fsh", "e541ad16ee697172e0fb05462da459445f9edc1e1b425a24b0607abfbafb7616");
        m.put("minecraft:core/rendertype_crumbling|vsh", "6a3b7ead5eea3db57b7ebfeaedfe185d0853bee577b28daca0b8cb60fe358963");
        m.put("minecraft:core/rendertype_crumbling|fsh", "348aaa9390841fed7f0778bcd1ac3c7389a6bc772abfff42496b862c5b7ab718");
        m.put("minecraft:core/rendertype_leash|vsh", "594119ea797fa9fbf6e3da96ff4b4ad6fed58bfa8f771b2a302df8c3ec227242");
        m.put("minecraft:core/rendertype_leash|fsh", "d8ac02b41f534622f68060fb2542dca76ab2dee8cce26348825081f1ee473645");
        m.put("minecraft:core/rendertype_lightning|vsh", "909166a59fe269a2c2ef0128b9a439ae8922553f1c017b911ecdafb7cc9dc5c9");
        m.put("minecraft:core/rendertype_lightning|fsh", "b29fbe7820230ccb4161fa714a4d740dc545faea85ed0b58e1606273a370cb36");
        m.put("minecraft:core/rendertype_lines|vsh", "58403e1bb1f1a17ac52f381240a70f6a932f37afcb1a09c8b950bcc84a8cefa4");
        m.put("minecraft:core/rendertype_lines|fsh", "3d93a9bf025790d8417183caef8c40fadbf183c236a8186879a1bdb4b027d5d0");
        m.put("minecraft:core/world_border|fsh", "6e82c987e5ab909e410971fe6c26941157f89dc54cbe6503e3f3f252615af626");

        VANILLA_SHA256 = Collections.unmodifiableMap(m);
    }

    private VanillaShaderFingerprints() {}

    public static String normalizeLineEndings(String source) {
        if (source == null) {
            return "";
        }
        return source.replace("\r\n", "\n").replace("\r", "\n");
    }

    public static String normalizeShaderId(String rawName) {
        if (rawName == null) {
            return "";
        }
        String name = rawName.trim();
        if (name.endsWith(".fsh") || name.endsWith(".vsh")) {
            name = name.substring(0, name.length() - 4);
        }
        return name;
    }

    public static String stageKey(ShaderType type) {
        return type == ShaderType.VERTEX ? "vsh" : "fsh";
    }

    public static boolean isVanillaShader(String rawName, ShaderType type, String source) {
        if (rawName == null || type == null || source == null) {
            return false;
        }
        String key = normalizeShaderId(rawName) + "|" + stageKey(type);
        return matchesKey(key, source);
    }

    public static boolean isVanillaInclude(String includeId, String source) {
        if (includeId == null || source == null) {
            return false;
        }
        String key = includeId.trim() + "|inc";
        return matchesKey(key, source);
    }

    public static boolean hasRegisteredVanilla(String rawName, ShaderType type) {
        if (rawName == null || type == null) {
            return false;
        }
        return VANILLA_SHA256.containsKey(normalizeShaderId(rawName) + "|" + stageKey(type));
    }

    public static boolean hasRegisteredInclude(String includeId) {
        if (includeId == null) {
            return false;
        }
        return VANILLA_SHA256.containsKey(includeId.trim() + "|inc");
    }

    private static boolean matchesKey(String key, String source) {
        String expected = VANILLA_SHA256.get(key);
        if (expected == null) {
            return false;
        }
        return expected.equals(sha256Hex(normalizeLineEndings(source)));
    }

    public static String sha256Hex(String text) {
        return sha256Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes);
            char[] out = new char[digest.length * 2];
            for (int i = 0; i < digest.length; i++) {
                int v = digest[i] & 0xFF;
                out[i * 2] = HEX[v >>> 4];
                out[i * 2 + 1] = HEX[v & 0x0F];
            }
            return new String(out);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    static Map<String, String> allFingerprints() {
        return VANILLA_SHA256;
    }
}
