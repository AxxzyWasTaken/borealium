package org.aurora.borealium.shader2;

import com.mojang.renderpearl.api.pipeline.ShaderType;
import net.minecraft.client.renderer.ShaderDefines;

import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure, thread-safe GLSL vertex shader patcher for Target #5 (Deferred Early-Z Sky).
 *
 * <p>Clamps {@code gl_Position.z} to the Reverse-Z far plane ({@code 0.0} under Vulkan /
 * {@code RENDERPEARL_DEPTH_IS_ZERO_TO_ONE}, {@code -gl_Position.w} under OpenGL) ONLY when the
 * pipeline explicitly defines {@link #DEFINE_SKY_FAR_PLANE}. Non-sky pipelines sharing
 * {@code core/position}, {@code core/position_color}, or {@code core/position_tex} are never
 * modified.</p>
 */
public final class DeferredSkyShaderPatcher {
    public static final String DEFINE_SKY_FAR_PLANE = "BOREALIUM_SKY_FAR_PLANE";
    public static final String CLAMP_MARKER = "BOREALIUM_SKY_FAR_PLANE_CLAMP";

    public static final String SKYBOXIFY_CUSTOM_SKYBOX_SHADER = "skyboxify:core/custom_skybox";

    private static final Set<String> SUPPORTED_SKY_VERTEX_SHADERS = Set.of(
        "minecraft:core/sky",
        "minecraft:core/stars",
        "minecraft:core/position_color",
        "minecraft:core/position",
        "minecraft:core/position_tex",
        SKYBOXIFY_CUSTOM_SKYBOX_SHADER
    );

    private static final Pattern GL_POSITION_ASSIGN = Pattern.compile(
        "\\bgl_Position\\s*=[^;]+;"
    );

    /**
     * Explicit pattern matching {@code smoothskies}'s {@code sky.vsh} output
     * ({@code gl_Position = ProjMat * ModelViewMat * vec4(clampedPosition, 1.0);}).
     */
    private static final Pattern SMOOTH_SKIES_CLAMPED_POS = Pattern.compile(
        "\\bgl_Position\\s*=\\s*ProjMat\\s*\\*\\s*ModelViewMat\\s*\\*\\s*vec4\\s*\\(\\s*clampedPosition\\s*,\\s*1\\.0\\s*\\)\\s*;"
    );

    private static final Pattern MAIN_HEADER = Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*\\)\\s*\\{");

    private static final String FAR_PLANE_CLAMP_SNIPPET =
        "\n    // " + CLAMP_MARKER + "\n"
            + "#ifdef RENDERPEARL_DEPTH_IS_ZERO_TO_ONE\n"
            + "    gl_Position.z = 0.0;\n"
            + "#else\n"
            + "    gl_Position.z = -gl_Position.w;\n"
            + "#endif";

    private DeferredSkyShaderPatcher() {}

    /**
     * Returns {@code true} iff {@code defines} carries {@link #DEFINE_SKY_FAR_PLANE}.
     */
    public static boolean hasFarPlaneDefine(ShaderDefines defines) {
        return defines != null && defines.flags().contains(DEFINE_SKY_FAR_PLANE);
    }

    /**
     * Returns {@code true} iff this stage is a supported sky vertex shader compiled for a
     * deferred Early-Z sky pipeline ({@link #DEFINE_SKY_FAR_PLANE} defined).
     */
    public static boolean isDeferredSkyVertexShader(String rawName, ShaderType type, ShaderDefines defines) {
        if (type != ShaderType.VERTEX || rawName == null || !hasFarPlaneDefine(defines)) {
            return false;
        }
        String normalized = VanillaShaderFingerprints.normalizeShaderId(rawName);
        return SUPPORTED_SKY_VERTEX_SHADERS.contains(normalized);
    }

    /**
     * Patches a deferred-sky vertex shader to force its clip-space depth to the exact Reverse-Z
     * far plane so Apple TBDR Early-Z rejects all terrain-occluded sky pixels before the sky
     * fragment shader executes.
     */
    public static String patchVertexShader(
        String rawName,
        ShaderType type,
        String source,
        ShaderDefines defines
    ) {
        if (!isDeferredSkyVertexShader(rawName, type, defines) || source == null || source.isEmpty()) {
            return source;
        }
        if (source.contains(CLAMP_MARKER)) {
            return source;
        }
        String normalized = source.replace("\r\n", "\n").replace('\r', '\n');

        // Prefer inserting right after the gl_Position assignment inside main(), falling back
        // to immediately before the closing brace of main() if a resource pack refactored it.
        Matcher mainMatcher = MAIN_HEADER.matcher(normalized);
        if (!mainMatcher.find()) {
            return source;
        }
        int openBrace = mainMatcher.end() - 1;
        int closeBrace = findMatchingBrace(normalized, openBrace);
        if (closeBrace < 0) {
            return source;
        }
        String mainBody = normalized.substring(openBrace + 1, closeBrace);
        int insertRel = findLastTopLevelGlPositionEnd(mainBody);
        if (insertRel >= 0) {
            int insertAt = openBrace + 1 + insertRel;
            return normalized.substring(0, insertAt)
                + FAR_PLANE_CLAMP_SNIPPET
                + normalized.substring(insertAt);
        }
        if (!mainBody.contains("gl_Position")) {
            return source;
        }
        return normalized.substring(0, closeBrace)
            + FAR_PLANE_CLAMP_SNIPPET + "\n"
            + normalized.substring(closeBrace);
    }

    /**
     * Returns whether {@code source} contains {@code smoothskies}'s
     * {@code gl_Position = ProjMat * ModelViewMat * vec4(clampedPosition, 1.0);} assignment.
     */
    public static boolean hasSmoothSkiesClampedPosition(String source) {
        return source != null && SMOOTH_SKIES_CLAMPED_POS.matcher(source).find();
    }

    /**
     * Finds the end offset inside {@code mainBody} of the last top-level (brace-depth 0, outside
     * comments) {@code gl_Position = ...;} statement — covering vanilla {@code vec4(Position, 1.0)},
     * {@code skyboxify:core/custom_skybox}, and {@code smoothskies}'s {@code vec4(clampedPosition, 1.0)}.
     * Returns {@code -1} if all {@code gl_Position} assignments are inside nested control-flow
     * blocks so the caller clamps right before {@code main()}'s closing brace instead.
     */
    private static int findLastTopLevelGlPositionEnd(String mainBody) {
        Matcher posMatcher = GL_POSITION_ASSIGN.matcher(mainBody);
        int lastTopLevelEnd = -1;
        while (posMatcher.find()) {
            int start = posMatcher.start();
            if (isAtTopLevelOutsideComments(mainBody, start)) {
                lastTopLevelEnd = posMatcher.end();
            }
        }
        return lastTopLevelEnd;
    }

    private static boolean isAtTopLevelOutsideComments(String body, int targetIdx) {
        int depth = 0;
        boolean inLineComment = false;
        boolean inBlockComment = false;
        for (int i = 0; i < targetIdx; i++) {
            char c = body.charAt(i);
            char next = (i + 1 < targetIdx) ? body.charAt(i + 1) : '\0';
            if (inLineComment) {
                if (c == '\n') {
                    inLineComment = false;
                }
                continue;
            }
            if (inBlockComment) {
                if (c == '*' && next == '/') {
                    inBlockComment = false;
                    i++;
                }
                continue;
            }
            if (c == '/' && next == '/') {
                inLineComment = true;
                i++;
                continue;
            }
            if (c == '/' && next == '*') {
                inBlockComment = true;
                i++;
                continue;
            }
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth = Math.max(0, depth - 1);
            }
        }
        return !inLineComment && !inBlockComment && depth == 0;
    }

    private static int findMatchingBrace(String src, int openBraceIdx) {
        int depth = 0;
        int len = src.length();
        boolean inLineComment = false;
        boolean inBlockComment = false;
        for (int i = openBraceIdx; i < len; i++) {
            char c = src.charAt(i);
            char next = (i + 1 < len) ? src.charAt(i + 1) : '\0';
            if (inLineComment) {
                if (c == '\n') {
                    inLineComment = false;
                }
                continue;
            }
            if (inBlockComment) {
                if (c == '*' && next == '/') {
                    inBlockComment = false;
                    i++;
                }
                continue;
            }
            if (c == '/' && next == '/') {
                inLineComment = true;
                i++;
                continue;
            }
            if (c == '/' && next == '*') {
                inBlockComment = true;
                i++;
                continue;
            }
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }
}
