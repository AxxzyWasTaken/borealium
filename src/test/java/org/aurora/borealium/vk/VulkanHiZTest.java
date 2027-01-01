package org.aurora.borealium.vk;

import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumNative;
import org.aurora.borealium.api.BorealiumServices;
import org.joml.Matrix4f;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class VulkanHiZTest {

    @BeforeAll
    static void loadNative() {
        assertTrue(BorealiumNative.ensureLoaded(), "libborealium_native.so must load cleanly");
        assertEquals(1, BorealiumNative.nativeAbiVersion());
    }

    @AfterEach
    void restoreConfigAndState() {
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        VulkanHiZController.setTestVisibilityState(null, 0, false, true);
    }

    @Test
    void shadersCompileAndValidateToSpirv() throws Exception {
        Path dsSrc = Path.of("native/shaders/hiz_downsample.comp");
        Path cullSrc = Path.of("native/shaders/hiz_cull.comp");
        assertTrue(Files.exists(dsSrc), "hiz_downsample.comp missing");
        assertTrue(Files.exists(cullSrc), "hiz_cull.comp missing");

        Path tmpDir = Files.createTempDirectory("borealium-spv-test");
        try {
            Path dsSpv = tmpDir.resolve("hiz_downsample.spv");
            Path cullSpv = tmpDir.resolve("hiz_cull.spv");

            runTool("glslangValidator", "-V", "--target-env", "vulkan1.2", "-o", dsSpv.toString(), dsSrc.toString());
            runTool("glslangValidator", "-V", "--target-env", "vulkan1.2", "-o", cullSpv.toString(), cullSrc.toString());
            runTool("spirv-val", "--target-env", "vulkan1.2", dsSpv.toString());
            runTool("spirv-val", "--target-env", "vulkan1.2", cullSpv.toString());

            assertTrue(Files.size(dsSpv) > 64);
            assertTrue(Files.size(cullSpv) > 64);
        } finally {
            Files.walk(tmpDir)
                .sorted((a, b) -> b.compareTo(a))
                .forEach(p -> p.toFile().delete());
        }
    }

    @Test
    void npotConservativeDownsamplePreservesOddBoundaryFarPixelStandardZ() {
        /* Exact MacBook Pro 16" Retina resolution: 3456x2234 -> 1728x1117 -> 864x558 (odd height!) */
        int w = 3456;
        int h = 2234;
        float[] mip0 = new float[w * h];
        Arrays.fill(mip0, 0.12f);

        /* Place a single far pixel on the odd bottom-right boundary of mip1 (mip1 is 1728x1117):
           (3455, 2233) maps to mip1 (1727, 1116), which is an odd row/col that 2x2 naive downsample would DROP! */
        mip0[2233 * w + 3455] = 0.99f;

        float[] prev = mip0;
        int pw = w;
        int ph = h;
        int mip = 0;
        while (pw > 1 || ph > 1) {
            int nw = Math.max(1, pw >> 1);
            int nh = Math.max(1, ph >> 1);
            float[] next = new float[nw * nh];
            VulkanHiZNative.nativeDownsampleCpu(prev, pw, ph, next, nw, nh, false);

            float maxVal = 0.0f;
            for (float v : next) {
                if (v > maxVal) maxVal = v;
            }
            assertEquals(0.99f, maxVal, 1e-6f,
                "Standard-Z conservative NPOT downsample lost far pixel at mip " + (mip + 1) + " (" + nw + "x" + nh + ")");

            prev = next;
            pw = nw;
            ph = nh;
            mip++;
        }
        assertEquals(0.99f, prev[0], 1e-6f);
    }

    @Test
    void npotConservativeDownsamplePreservesOddBoundaryFarPixelReverseZ() {
        /* Reverse-Z: near=1.0, far=0.0 -> conservative downsample must take min and never miss odd texels */
        int w = 1728;
        int h = 1117; /* Directly odd height! */
        float[] mip0 = new float[w * h];
        Arrays.fill(mip0, 0.88f);

        /* Odd last row (y = 1116) & odd column */
        mip0[1116 * w + 865] = 0.02f;

        float[] prev = mip0;
        int pw = w;
        int ph = h;
        int mip = 0;
        while (pw > 1 || ph > 1) {
            int nw = Math.max(1, pw >> 1);
            int nh = Math.max(1, ph >> 1);
            float[] next = new float[nw * nh];
            VulkanHiZNative.nativeDownsampleCpu(prev, pw, ph, next, nw, nh, true);

            float minVal = 1.0f;
            for (float v : next) {
                if (v < minVal) minVal = v;
            }
            assertEquals(0.02f, minVal, 1e-6f,
                "Reverse-Z conservative NPOT downsample lost far pixel at mip " + (mip + 1) + " (" + nw + "x" + nh + ")");

            prev = next;
            pw = nw;
            ph = nh;
            mip++;
        }
        assertEquals(0.02f, prev[0], 1e-6f);
    }

    @Test
    void occlusionScenariosReverseZAndStandardZ() {
        runOcclusionScenarioSuite(true);
        runOcclusionScenarioSuite(false);
    }

    private static void runOcclusionScenarioSuite(boolean reverseZ) {
        int w = 320;
        int h = 180;
        float near = 0.05f;
        float far = 256.0f;

        Matrix4f proj = new Matrix4f();
        if (reverseZ) {
            proj.setPerspective((float) Math.toRadians(70.0), (float) w / (float) h, far, near, true);
        } else {
            proj.setPerspective((float) Math.toRadians(70.0), (float) w / (float) h, near, far, true);
        }
        Matrix4f view = new Matrix4f().lookAt(
            0.0f, 0.0f, 0.0f,
            0.0f, 0.0f, -1.0f,
            0.0f, 1.0f, 0.0f);
        Matrix4f vp = new Matrix4f(proj).mul(view);
        float[] vpArr = new float[16];
        vp.get(vpArr);

        /* Wall at z = -10.0 across the left & center of the screen, sky on the far right (x > +5 at z = -10). */
        float wallDepth = projectDepth(vp, 0.0f, 0.0f, -10.0f);
        float skyDepth = reverseZ ? 0.0f : 1.0f;

        float[] depth = new float[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                /* Cover left 80% of screen with close wall at z = -10; right 20% sees sky */
                depth[y * w + x] = (x < (int) (w * 0.80f)) ? wallDepth : skyDepth;
            }
        }

        /* Build 40 sections (tests multi-word bitmask across > 32 sections):
         * 0: Camera-inside-AABB (even with wall in front -> MUST be visible)
         * 1: Near-plane straddling AABB (-1.0..+0.5 in Z -> MUST be visible)
         * 2: Wall-occluded cave section completely inside left 80% at z in [-40, -24] -> MUST be culled
         * 3: Partially-peeking mountain section at z in [-40, -24] spanning across x=80% boundary -> MUST be visible
         * 4..39: Additional wall-occluded cave sections -> MUST be culled
         */
        int count = 40;
        float[] aabbs = new float[count * 6];
        setAabb(aabbs, 0, -4.0f, -4.0f, -4.0f, 4.0f, 4.0f, 4.0f);       /* Camera inside */
        setAabb(aabbs, 1, -2.0f, -2.0f, -1.5f, 2.0f, 2.0f, -0.01f);    /* Straddles z = -0.05 near plane */
        setAabb(aabbs, 2, -6.0f, -4.0f, -40.0f, 2.0f, 4.0f, -24.0f);   /* Fully behind wall (occluded) */
        setAabb(aabbs, 3, 2.0f, -4.0f, -40.0f, 25.0f, 4.0f, -24.0f);   /* Peeks into sky on right 20% */

        for (int i = 4; i < count; i++) {
            setAabb(aabbs, i, -5.0f, -3.0f, -60.0f, 1.0f, 3.0f, -44.0f);
        }

        int[] visWords = new int[(count + 31) / 32];
        float[] camPos = new float[]{0.0f, 0.0f, 0.0f};
        VulkanHiZNative.nativeEvalCpu(depth, w, h, vpArr, camPos, 0.25f, 1e-4f, reverseZ, aabbs, count, visWords);

        assertTrue(isBitSet(visWords, 0), "Camera-inside AABB must be visible (reverseZ=" + reverseZ + ")");
        assertTrue(isBitSet(visWords, 1), "Near-plane straddling AABB must be visible (reverseZ=" + reverseZ + ")");
        assertFalse(isBitSet(visWords, 2), "Wall-occluded cave section must be culled (reverseZ=" + reverseZ + ")");
        assertTrue(isBitSet(visWords, 3), "Partially-peeking mountain section must be visible (reverseZ=" + reverseZ + ")");
        for (int i = 4; i < count; i++) {
            assertFalse(isBitSet(visWords, i), "Occluded section " + i + " across multi-word bitset must be culled");
        }
    }

    @Test
    void chunkedRegionCopyHandlesLargeBackingArrayAndMultiChunkSectionCounts() {
        int w = 160;
        int h = 90;
        Matrix4f proj = new Matrix4f().setPerspective((float) Math.toRadians(70.0), (float) w / (float) h, 256.0f, 0.05f, true);
        Matrix4f view = new Matrix4f().lookAt(0.0f, 0.0f, 0.0f, 0.0f, 0.0f, -1.0f, 0.0f, 1.0f, 0.0f);
        Matrix4f vp = new Matrix4f(proj).mul(view);
        float[] vpArr = new float[16];
        vp.get(vpArr);

        float wallDepth = projectDepth(vp, 0.0f, 0.0f, -10.0f);
        float[] depth = new float[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                depth[y * w + x] = (x < (int) (w * 0.80f)) ? wallDepth : 0.0f;
            }
        }

        // Full 65536-slot backing array (1.57 MiB) with small active count (12) AND multi-chunk count (600 > 256)
        float[] hugeAabbs = new float[65536 * 6];
        int count = 600;
        for (int i = 0; i < count; i++) {
            if ((i & 1) == 0) {
                setAabb(hugeAabbs, i, -6.0f, -4.0f, -40.0f, 2.0f, 4.0f, -24.0f); // occluded behind wall
            } else {
                setAabb(hugeAabbs, i, 2.0f, -4.0f, -40.0f, 25.0f, 4.0f, -24.0f); // peeks into sky
            }
        }

        float[] camPos = new float[]{0.0f, 0.0f, 0.0f};

        int[] smallVis = new int[1];
        VulkanHiZNative.nativeEvalCpu(depth, w, h, vpArr, camPos, 0.25f, 1e-4f, true, hugeAabbs, 12, smallVis);
        for (int i = 0; i < 12; i++) {
            assertEquals((i & 1) != 0, isBitSet(smallVis, i), "small-slice section " + i);
        }

        int[] multiChunkVis = new int[(count + 31) / 32];
        VulkanHiZNative.nativeEvalCpu(depth, w, h, vpArr, camPos, 0.25f, 1e-4f, true, hugeAabbs, count, multiChunkVis);
        for (int i = 0; i < count; i++) {
            assertEquals((i & 1) != 0, isBitSet(multiChunkVis, i), "multi-chunk section " + i);
        }
    }

    @Test
    void controllerGuardsAreConservative() {
        /* Initially uninitialized -> always visible */
        assertTrue(VulkanHiZController.isSectionVisible(0));
        assertTrue(VulkanHiZController.isSectionVisible(123));

        /* Inject bitset where slot 0 = visible (1), slot 1 = occluded (0), slot 33 = occluded (0) */
        int[] words = new int[]{0b01, 0};
        VulkanHiZController.setTestVisibilityState(words, 64, true, false);
        assertTrue(VulkanHiZController.isSectionVisible(0));
        assertFalse(VulkanHiZController.isSectionVisible(1));
        assertFalse(VulkanHiZController.isSectionVisible(33));
        assertTrue(VulkanHiZController.isSectionVisible(64), "Out-of-range slot must be conservatively visible");

        /* Fast camera snap / teleport bypass -> everything becomes visible */
        VulkanHiZController.setTestVisibilityState(words, 64, true, true);
        assertTrue(VulkanHiZController.isSectionVisible(1));
        assertTrue(VulkanHiZController.isSectionVisible(33));

        /* Config toggle off -> everything becomes visible */
        VulkanHiZController.setTestVisibilityState(words, 64, true, false);
        BorealiumServices.setConfig(new BorealiumConfigView() {
            @Override public boolean enabled() { return true; }
            @Override public boolean tbdrShaderOpt() { return true; }
            @Override public boolean fastNearestSampling() { return true; }
            @Override public boolean fp16ShaderMath() { return true; }
            @Override public boolean earlyFragmentTests() { return true; }
            @Override public boolean neonQuadOptimizer() { return true; }
            @Override public boolean greedyQuadMerging() { return false; }
            @Override public boolean umaZeroCopyStaging() { return true; }
            @Override public int stagingRingMiB() { return 64; }
            @Override public boolean frontToBackSorting() { return true; }
            @Override public boolean tightAabbCulling() { return true; }
            @Override public boolean vulkanHiZCulling() { return false; }
            @Override public boolean indirectBatchConsolidation() { return true; }
            @Override public boolean pCoreThreadPinning() { return true; }
            @Override public int chunkBuilderThreadsOverride() { return 0; }
            @Override public boolean entityParticleOpt() { return true; }
            @Override public boolean f3TelemetryOverlay() { return true; }
        });
        assertTrue(VulkanHiZController.isSectionVisible(1));
    }

    private static float projectDepth(Matrix4f vp, float x, float y, float z) {
        org.joml.Vector4f c = new org.joml.Vector4f(x, y, z, 1.0f).mul(vp);
        return c.z / c.w;
    }

    private static void setAabb(float[] arr, int idx, float x0, float y0, float z0, float x1, float y1, float z1) {
        int b = idx * 6;
        arr[b] = x0;
        arr[b + 1] = y0;
        arr[b + 2] = z0;
        arr[b + 3] = x1;
        arr[b + 4] = y1;
        arr[b + 5] = z1;
    }

    private static boolean isBitSet(int[] words, int idx) {
        return ((words[idx >>> 5] >>> (idx & 31)) & 1) != 0;
    }

    private static void runTool(String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        int code = p.waitFor();
        assertEquals(0, code, String.join(" ", cmd) + " failed:\n" + out);
    }
}
