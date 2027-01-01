package org.aurora.borealium.particles;

import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import org.aurora.borealium.shader2.VanillaShaderFingerprints;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies exact mathematical equivalence between Borealium's GPU-instanced 40-byte billboard
 * particle expansion and vanilla Minecraft's {@code SingleQuadParticle} /
 * {@code QuadParticleRenderState.renderRotatedQuad} quaternion path, plus compiles and validates
 * {@code instanced_particle.vsh} and {@code instanced_particle.fsh} through {@code glslc},
 * {@code glslangValidator}, and {@code spirv-val}.
 */
final class InstancedParticleMathAndShaderTest {
    private static final Path SHADERS_DIR = Path.of("src/main/resources/assets/borealium/shaders/core");
    private static final Path REF_MC_JAR = Path.of("/tmp/borealium-ref/pack/mc-26.3.jar");
    private static final Path LOOM_MC_JAR = Path.of(
            System.getProperty("user.home"),
            ".gradle/caches/fabric-loom/minecraftMaven/net/minecraft/minecraft-merged-deobf/26.3/minecraft-merged-deobf-26.3.jar"
    );
    private static final Pattern INCLUDE_PATTERN =
            Pattern.compile("^\\s*#include\\s+<minecraft:([^>]+)>\\s*$", Pattern.MULTILINE);

    // Strip vertex -> vanilla corner mapping:
    // strip 0 (+1,-1) = vanilla corner 0
    // strip 1 (+1,+1) = vanilla corner 1
    // strip 2 (-1,-1) = vanilla corner 3
    // strip 3 (-1,+1) = vanilla corner 2
    private static final int[] STRIP_TO_VANILLA_CORNER = {0, 1, 3, 2};

    @TempDir
    Path tempDir;

    @Test
    void vertexFormatIsExactly40BytesWithInstancedStepRate1() {
        VertexFormat fmt = InstancedParticleFormat.FORMAT;
        assertEquals(40, InstancedParticleFormat.STRIDE_BYTES);
        assertEquals(40, fmt.getVertexSize());
        assertEquals(1, fmt.getStepRate());
        assertEquals(5, fmt.getElements().size());
        assertEquals("InstPos", fmt.getElements().get(0).name());
        assertEquals(0, fmt.getElements().get(0).offset());
        assertEquals("InstSize", fmt.getElements().get(1).name());
        assertEquals(12, fmt.getElements().get(1).offset());
        assertEquals("InstUvRect", fmt.getElements().get(2).name());
        assertEquals(16, fmt.getElements().get(2).offset());
        assertEquals("InstColor", fmt.getElements().get(3).name());
        assertEquals(32, fmt.getElements().get(3).offset());
        assertEquals("InstLightRoll", fmt.getElements().get(4).name());
        assertEquals(36, fmt.getElements().get(4).offset());
    }

    @Test
    void colorPackingMatchesRgba8UnormByteOrderBitExactly() {
        int[] samples = {
                0x00000000, 0xFFFFFFFF, 0xFF000000, 0x00FFFFFF,
                0x80123456, 0xFFAA5511, 0x7F01FE80, 0xDEADBEEF
        };
        ByteBuffer buf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
        for (int argb : samples) {
            int expectedA = (argb >>> 24) & 0xFF;
            int expectedR = (argb >>> 16) & 0xFF;
            int expectedG = (argb >>> 8) & 0xFF;
            int expectedB = argb & 0xFF;

            int abgr = InstancedParticleFormat.packColorArgbToAbgr(argb);
            buf.putInt(0, abgr);
            assertEquals(expectedR, buf.get(0) & 0xFF, "R byte mismatch for 0x" + Integer.toHexString(argb));
            assertEquals(expectedG, buf.get(1) & 0xFF, "G byte mismatch for 0x" + Integer.toHexString(argb));
            assertEquals(expectedB, buf.get(2) & 0xFF, "B byte mismatch for 0x" + Integer.toHexString(argb));
            assertEquals(expectedA, buf.get(3) & 0xFF, "A byte mismatch for 0x" + Integer.toHexString(argb));
        }

        // Float RGBA conversion matches clamping at boundaries
        assertEquals(0xFFFFFFFF, InstancedParticleFormat.packColorFloatArgb(1.0F, 1.0F, 1.0F, 1.0F));
        assertEquals(0x00000000, InstancedParticleFormat.packColorFloatArgb(0.0F, 0.0F, 0.0F, 0.0F));
        assertEquals(0xFF00FF00, InstancedParticleFormat.packColorFloatArgb(2.0F, -0.5F, 1.5F, -1.0F));
    }

    @Test
    void lightmapPackingIsLosslessForSampleLightmapAcrossAllSigned16BitValues() {
        int[] edgeSigned16 = {-32768, -256, -16, -1, 0, 1, 15, 16, 128, 240, 255, 256, 512, 32767};
        for (int block : edgeSigned16) {
            for (int sky : edgeSigned16) {
                int packedLight = ((sky & 0xFFFF) << 16) | (block & 0xFFFF);
                for (int mode : new int[]{InstancedParticleFormat.FACING_LOOKAT_XYZ, InstancedParticleFormat.FACING_LOOKAT_Y}) {
                    int word = InstancedParticleFormat.packLightAndRoll(packedLight, mode, 1.2345F);
                    assertEquals(mode, InstancedParticleFormat.unpackFacingMode(word));

                    int unpackedU = InstancedParticleFormat.unpackLightU(word);
                    int unpackedV = InstancedParticleFormat.unpackLightV(word);
                    assertEquals(
                            BillboardBasisCalculator.computeLightmapTexCoord(block),
                            BillboardBasisCalculator.computeLightmapTexCoord(unpackedU),
                            0.0F,
                            "Lightmap U mismatch for block=" + block
                    );
                    assertEquals(
                            BillboardBasisCalculator.computeLightmapTexCoord(sky),
                            BillboardBasisCalculator.computeLightmapTexCoord(unpackedV),
                            0.0F,
                            "Lightmap V mismatch for sky=" + sky
                    );
                }
            }
        }
    }

    @Test
    void rollQuantizationIsExactAtZeroAndSubMilliradianAcrossFullRange() {
        assertEquals(0, InstancedParticleFormat.packRollSnorm15(0.0F));
        assertEquals(0, InstancedParticleFormat.packRollSnorm15(-0.0F));
        assertEquals(0, InstancedParticleFormat.packRollSnorm15(Float.NaN));
        assertEquals(0, InstancedParticleFormat.packRollSnorm15(Float.POSITIVE_INFINITY));
        assertEquals(0.0F, InstancedParticleFormat.unpackRollRadians(
                InstancedParticleFormat.packLightAndRoll(0x00F000F0, 0, 0.0F)
        ), 0.0F);

        double maxErr = 0.0;
        for (int i = -1000; i <= 1000; i++) {
            float angle = (float) (i * (4.0 * Math.PI / 1000.0));
            int packed = InstancedParticleFormat.packLightAndRoll(0x00A00050, 1, angle);
            float unpacked = InstancedParticleFormat.unpackRollRadians(packed);
            double diff = Math.abs(Math.IEEEremainder(unpacked - angle, 2.0 * Math.PI));
            maxErr = Math.max(maxErr, diff);
            assertTrue(diff < 1.0e-4, "Roll error too large at angle=" + angle + ": diff=" + diff);
        }
        assertTrue(maxErr < 1.0e-4);
    }

    @Test
    void billboardExpansionMatchesVanillaQuaternionPathForZeroAndArbitraryRoll() {
        float[] pitches = {-90.0F, -89.9F, -60.0F, -30.0F, 0.0F, 22.5F, 60.0F, 89.9F, 90.0F};
        float[] yaws = {-180.0F, -135.0F, -90.0F, -45.0F, 0.0F, 37.0F, 90.0F, 142.5F, 180.0F};
        float[] camRolls = {0.0F, 15.0F, -33.0F};
        float[] particleRolls = {0.0F, 0.001F, 0.5F, -0.75F, (float) (Math.PI / 2.0), (float) Math.PI, (float) -Math.PI, 4.75F, -7.2F};

        float[] basis12 = new float[12];
        Quaternionf scratchQuat = new Quaternionf();
        Vector3f scratchVec = new Vector3f();
        float[] shaderPosUv = new float[5];
        float[][] vanillaCorners = new float[4][5];

        float px = 12.34F;
        float py = -5.67F;
        float pz = 89.01F;
        float size = 0.625F;
        float u0 = 0.125F;
        float u1 = 0.25F;
        float v0 = 0.375F;
        float v1 = 0.5F;

        for (float pitchDeg : pitches) {
            for (float yawDeg : yaws) {
                for (float camRollDeg : camRolls) {
                    Quaternionf camRot = new Quaternionf()
                            .rotationYXZ(
                                    (float) Math.toRadians(-yawDeg),
                                    (float) Math.toRadians(pitchDeg),
                                    (float) Math.toRadians(camRollDeg)
                            );
                    BillboardBasisCalculator.computeCameraBasis(camRot, basis12, scratchQuat, scratchVec);

                    for (int mode : new int[]{InstancedParticleFormat.FACING_LOOKAT_XYZ, InstancedParticleFormat.FACING_LOOKAT_Y}) {
                        for (float pRoll : particleRolls) {
                            computeVanillaQuad(camRot, mode, pRoll, px, py, pz, size, u0, u1, v0, v1, vanillaCorners);
                            int packedLightRoll = InstancedParticleFormat.packLightAndRoll(0x00F000E0, mode, pRoll);

                            float posTol = (pRoll == 0.0F) ? 1.0e-5F : (2.0e-4F * size + 1.0e-5F);
                            Vector3f[] stripPos = new Vector3f[4];
                            for (int sv = 0; sv < 4; sv++) {
                                BillboardBasisCalculator.evaluateShaderVertex(
                                        sv, basis12, px, py, pz, size, u0, u1, v0, v1, packedLightRoll, shaderPosUv
                                );
                                int vc = STRIP_TO_VANILLA_CORNER[sv];
                                assertEquals(vanillaCorners[vc][0], shaderPosUv[0], posTol,
                                        "X mismatch pitch=" + pitchDeg + " yaw=" + yawDeg + " mode=" + mode + " roll=" + pRoll);
                                assertEquals(vanillaCorners[vc][1], shaderPosUv[1], posTol,
                                        "Y mismatch pitch=" + pitchDeg + " yaw=" + yawDeg + " mode=" + mode + " roll=" + pRoll);
                                assertEquals(vanillaCorners[vc][2], shaderPosUv[2], posTol,
                                        "Z mismatch pitch=" + pitchDeg + " yaw=" + yawDeg + " mode=" + mode + " roll=" + pRoll);
                                assertEquals(vanillaCorners[vc][3], shaderPosUv[3], 0.0F, "U must be bit-exact");
                                assertEquals(vanillaCorners[vc][4], shaderPosUv[4], 0.0F, "V must be bit-exact");
                                stripPos[sv] = new Vector3f(shaderPosUv[0], shaderPosUv[1], shaderPosUv[2]);
                            }

                            // Verify triangle winding parity vs vanilla QUADS (0,1,2) and (2,3,0)
                            // TRIANGLE_STRIP emits tri0=(0,1,2) and tri1=(2,1,3) (odd strip triangle flips order).
                            Vector3f vanN0 = triangleNormal(
                                    new Vector3f(vanillaCorners[0][0], vanillaCorners[0][1], vanillaCorners[0][2]),
                                    new Vector3f(vanillaCorners[1][0], vanillaCorners[1][1], vanillaCorners[1][2]),
                                    new Vector3f(vanillaCorners[2][0], vanillaCorners[2][1], vanillaCorners[2][2])
                            );
                            Vector3f instN0 = triangleNormal(stripPos[0], stripPos[1], stripPos[2]);
                            Vector3f instN1 = triangleNormal(stripPos[2], stripPos[1], stripPos[3]);
                            assertTrue(vanN0.dot(instN0) > 0.9999F, "Triangle 0 winding inverted!");
                            assertTrue(vanN0.dot(instN1) > 0.9999F, "Triangle 1 winding inverted!");
                        }
                    }
                }
            }
        }
    }

    @Test
    void copyInstancesToDirectAndHeapBuffersRespectsPositionAndPreservesEveryBit() {
        Random rng = new Random(0xB0EA1100L);
        int count = 137;
        int[] packed = new int[count * InstancedParticleFormat.INTS_PER_INSTANCE];
        for (int i = 0; i < count; i++) {
            InstancedParticleFormat.packToIntArray(
                    packed, i * InstancedParticleFormat.INTS_PER_INSTANCE,
                    rng.nextFloat() * 100.0F - 50.0F,
                    rng.nextFloat() * 100.0F - 50.0F,
                    rng.nextFloat() * 100.0F - 50.0F,
                    0.1F + rng.nextFloat() * 2.0F,
                    0.0625F * (i & 15), 0.0625F * ((i & 15) + 1),
                    0.0625F * ((i >> 4) & 15), 0.0625F * (((i >> 4) & 15) + 1),
                    rng.nextInt(),
                    ((rng.nextInt(16) << 4) << 16) | (rng.nextInt(16) << 4),
                    i & 1,
                    (rng.nextFloat() - 0.5F) * 6.0F
            );
        }

        int sliceOffsetBytes = 80; // non-zero buffer position to catch memAddress0 bugs!
        int payloadBytes = count * InstancedParticleFormat.STRIDE_BYTES;

        ByteBuffer direct = ByteBuffer.allocateDirect(sliceOffsetBytes + payloadBytes + 40).order(ByteOrder.LITTLE_ENDIAN);
        direct.position(sliceOffsetBytes);
        InstancedParticleFormat.copyInstancesToBuffer(packed, 0, count, direct, 0);
        for (int w = 0; w < packed.length; w++) {
            assertEquals(packed[w], direct.getInt(sliceOffsetBytes + w * 4), "Direct buffer mismatch at word " + w);
        }

        ByteBuffer heap = ByteBuffer.allocate(sliceOffsetBytes + payloadBytes + 40).order(ByteOrder.LITTLE_ENDIAN);
        heap.position(sliceOffsetBytes);
        InstancedParticleFormat.copyInstancesToBuffer(packed, 0, count, heap, 0);
        for (int w = 0; w < packed.length; w++) {
            assertEquals(packed[w], heap.getInt(sliceOffsetBytes + w * 4), "Heap buffer mismatch at word " + w);
        }
    }

    @Test
    void instancedParticleShadersCompileAndValidateWithGlslcGlslangAndSpirvVal() throws Exception {
        Map<String, String> includes = loadVanillaIncludes();
        String vsh = Files.readString(SHADERS_DIR.resolve("instanced_particle.vsh"), StandardCharsets.UTF_8);
        String fsh = Files.readString(SHADERS_DIR.resolve("instanced_particle.fsh"), StandardCharsets.UTF_8);

        // Normal opaque/translucent (both Vulkan Z01 and OpenGL [-1,1])
        compileAndValidate("instanced_particle_vsh_z01", ShaderType.VERTEX, vsh, includes,
                Map.of("RENDERPEARL_DEPTH_IS_ZERO_TO_ONE", ""));
        compileAndValidate("instanced_particle_vsh_gl", ShaderType.VERTEX, vsh, includes, Map.of());
        compileAndValidate("instanced_particle_fsh_z01", ShaderType.FRAGMENT, fsh, includes,
                Map.of("RENDERPEARL_DEPTH_IS_ZERO_TO_ONE", ""));
        compileAndValidate("instanced_particle_fsh_gl", ShaderType.FRAGMENT, fsh, includes, Map.of());

        // All 3 OIT stages (DEPTH_BOUNDS, TRANSMITTANCE, ACCUMULATE) with & without explicit depth invariance
        compileAndValidate("instanced_particle_fsh_oit_depth_bounds", ShaderType.FRAGMENT, fsh, includes,
                oitStageDefines("OIT_DEPTH_BOUNDS", true, false));
        compileAndValidate("instanced_particle_fsh_oit_trans_hk", ShaderType.FRAGMENT, fsh, includes,
                oitStageDefines("OIT_TRANSMITTANCE", true, false));
        compileAndValidate("instanced_particle_fsh_oit_trans_mvk", ShaderType.FRAGMENT, fsh, includes,
                oitStageDefines("OIT_TRANSMITTANCE", true, true));
        compileAndValidate("instanced_particle_fsh_oit_accum_hk", ShaderType.FRAGMENT, fsh, includes,
                oitStageDefines("OIT_ACCUMULATE", false, false));
        compileAndValidate("instanced_particle_fsh_oit_accum_mvk", ShaderType.FRAGMENT, fsh, includes,
                oitStageDefines("OIT_ACCUMULATE", false, true));
    }

    private static void computeVanillaQuad(
            Quaternionf camRot,
            int facingMode,
            float rollRad,
            float px, float py, float pz,
            float size,
            float u0, float u1, float v0, float v1,
            float[][] outCorners4x5
    ) {
        Quaternionf q = new Quaternionf();
        if (facingMode == InstancedParticleFormat.FACING_LOOKAT_XYZ) {
            q.set(camRot);
        } else {
            // Exact SingleQuadParticle.FacingCameraMode.LOOKAT_Y: (0, cam.y, 0, cam.w)
            q.set(0.0F, camRot.y, 0.0F, camRot.w);
            if (q.lengthSquared() < 1.0e-12F) {
                q.identity();
            }
        }
        if (rollRad != 0.0F) {
            q.rotateZ(rollRad);
        }

        // Exact QuadParticleRenderState.renderRotatedQuad corners:
        // 0: (+1, -1, u1, v1), 1: (+1, +1, u1, v0), 2: (-1, +1, u0, v0), 3: (-1, -1, u0, v1)
        float[][] local = {
                {1.0F, -1.0F, u1, v1},
                {1.0F, 1.0F, u1, v0},
                {-1.0F, 1.0F, u0, v0},
                {-1.0F, -1.0F, u0, v1}
        };
        Vector3f v = new Vector3f();
        for (int i = 0; i < 4; i++) {
            v.set(local[i][0], local[i][1], 0.0F).rotate(q).mul(size).add(px, py, pz);
            outCorners4x5[i][0] = v.x;
            outCorners4x5[i][1] = v.y;
            outCorners4x5[i][2] = v.z;
            outCorners4x5[i][3] = local[i][2];
            outCorners4x5[i][4] = local[i][3];
        }
    }

    private static Vector3f triangleNormal(Vector3f a, Vector3f b, Vector3f c) {
        Vector3f ab = new Vector3f(b).sub(a);
        Vector3f ac = new Vector3f(c).sub(a);
        return ab.cross(ac).normalize();
    }

    private static final List<String> REQUIRED_SHADER_INCLUDES = List.of(
            "fog.glsl",
            "dynamictransforms.glsl",
            "projection.glsl",
            "sample_lightmap.glsl",
            "oit.glsl",
            "globals.glsl"
    );

    private static Map<String, String> loadVanillaIncludes() throws IOException {
        Path jarPath = Files.isRegularFile(REF_MC_JAR) ? REF_MC_JAR : LOOM_MC_JAR;
        Map<String, String> includes = new HashMap<>();
        if (Files.isRegularFile(jarPath)) {
            try (ZipFile zip = new ZipFile(jarPath.toFile())) {
                var entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry e = entries.nextElement();
                    String name = e.getName();
                    if (!e.isDirectory() && name.startsWith("assets/minecraft/shaders/include/")) {
                        String incName = name.substring("assets/minecraft/shaders/include/".length());
                        includes.put("minecraft:" + incName,
                                new String(zip.getInputStream(e).readAllBytes(), StandardCharsets.UTF_8));
                    }
                }
            }
        }
        // Portable classpath fallback (always works under Gradle Loom test runtime on any host)
        ClassLoader cl = InstancedParticleMathAndShaderTest.class.getClassLoader();
        for (String incName : REQUIRED_SHADER_INCLUDES) {
            String key = "minecraft:" + incName;
            if (!includes.containsKey(key)) {
                try (var is = cl.getResourceAsStream("assets/minecraft/shaders/include/" + incName)) {
                    if (is != null) {
                        includes.put(key, new String(is.readAllBytes(), StandardCharsets.UTF_8));
                    }
                }
            }
        }
        assertFalse(includes.isEmpty(), "Failed to load vanilla shader includes from jar or classpath");
        return includes;
    }

    private void compileAndValidate(
            String label,
            ShaderType type,
            String glslSource,
            Map<String, String> includes,
            Map<String, String> defines
    ) throws Exception {
        String expanded = inlineIncludes(glslSource, includes);
        String ext = (type == ShaderType.VERTEX) ? ".vert" : ".frag";
        Path srcFile = tempDir.resolve(label + ext);
        Path spvGlslc = tempDir.resolve(label + "_glslc.spv");
        Path spvGlslang = tempDir.resolve(label + "_glslang.spv");
        Files.writeString(srcFile, expanded, StandardCharsets.UTF_8);

        List<String> glslcCmd = new ArrayList<>();
        glslcCmd.add("glslc");
        glslcCmd.add("--target-env=vulkan1.2");
        glslcCmd.add("-fauto-bind-uniforms");
        glslcCmd.add("-g");
        glslcCmd.add("-O");
        glslcCmd.add("-Werror");
        for (Map.Entry<String, String> d : defines.entrySet()) {
            glslcCmd.add(d.getValue().isEmpty() ? ("-D" + d.getKey()) : ("-D" + d.getKey() + "=" + d.getValue()));
        }
        glslcCmd.add(srcFile.toString());
        glslcCmd.add("-o");
        glslcCmd.add(spvGlslc.toString());
        runCmd(glslcCmd);
        runCmd(List.of("spirv-val", "--target-env", "vulkan1.2", spvGlslc.toString()));

        List<String> glslangCmd = new ArrayList<>();
        glslangCmd.add("glslangValidator");
        glslangCmd.add("-V");
        glslangCmd.add("--target-env");
        glslangCmd.add("vulkan1.2");
        glslangCmd.add("--auto-map-bindings");
        for (Map.Entry<String, String> d : defines.entrySet()) {
            glslangCmd.add(d.getValue().isEmpty() ? ("-D" + d.getKey()) : ("-D" + d.getKey() + "=" + d.getValue()));
        }
        glslangCmd.add(srcFile.toString());
        glslangCmd.add("-o");
        glslangCmd.add(spvGlslang.toString());
        runCmd(glslangCmd);
        runCmd(List.of("spirv-val", "--target-env", "vulkan1.2", spvGlslang.toString()));
    }

    private static void runCmd(List<String> cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        assertEquals(0, code, "Command failed (" + code + "): " + String.join(" ", cmd) + "\n" + output);
    }

    private static Map<String, String> oitStageDefines(String stageDefine, boolean alphaOnly, boolean explicitDepth) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("OIT", "");
        m.put("OIT_WAVELET_RANK", "2");
        m.put("OIT_COEFF_COUNT", "8");
        m.put("OIT_COEFF_ATTACHMENT_COUNT", "2");
        m.put("RENDERPEARL_DEPTH_IS_ZERO_TO_ONE", "");
        m.put(stageDefine, "");
        if (alphaOnly) {
            m.put("OIT_ALPHA_ONLY", "");
        }
        if (explicitDepth) {
            m.put("RENDERPEARL_EXPLICIT_DEPTH_INVARIANCE", "");
        }
        return m;
    }

    private static String inlineIncludes(String source, Map<String, String> includes) {
        String current = VanillaShaderFingerprints.normalizeLineEndings(source);
        for (int pass = 0; pass < 8; pass++) {
            Matcher m = INCLUDE_PATTERN.matcher(current);
            if (!m.find()) {
                break;
            }
            StringBuffer sb = new StringBuffer();
            m.reset();
            while (m.find()) {
                String incId = "minecraft:" + m.group(1).trim();
                String incBody = includes.get(incId);
                assertNotNull(incBody, "Unresolved #include: " + incId);
                m.appendReplacement(sb, Matcher.quoteReplacement(VanillaShaderFingerprints.normalizeLineEndings(incBody)));
            }
            m.appendTail(sb);
            current = sb.toString();
        }
        return current;
    }
}
