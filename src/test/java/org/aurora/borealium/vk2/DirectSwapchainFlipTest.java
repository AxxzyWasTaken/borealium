package org.aurora.borealium.vk2;

import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

final class DirectSwapchainFlipTest {
    private static final int H = 2124;

    /** Framebuffer row of an NDC height, as in the Vulkan viewport transform. */
    private static double row(double ndcY, double viewportY, double viewportHeight) {
        return viewportY + viewportHeight * 0.5 + ndcY * viewportHeight * 0.5;
    }

    /** Row in the swapchain image after the old path: offscreen render, then the flipping blit. */
    private static double blitted(double offscreenRow, int fbHeight) {
        return fbHeight - offscreenRow;
    }

    @Test
    void fullScreenViewportStartsAtTheBottomAndRunsUp() {
        assertEquals(2124.0f, DirectSwapchainFlip.viewportY(H, 0.0f));
        assertEquals(-2124.0f, DirectSwapchainFlip.viewportHeight(2124.0f));
    }

    @Test
    void subViewportIsMirroredAroundTheFramebufferNotItself() {
        // y=100, height=300 covers rows [100, 400); mirrored that is [1724, 2024).
        float y = DirectSwapchainFlip.viewportY(H, 100.0f);
        float height = DirectSwapchainFlip.viewportHeight(300.0f);
        assertEquals(2024.0f, y);
        assertEquals(-300.0f, height);
        assertEquals(1724.0f, y + height);
    }

    @Test
    void everyViewportLandsWhereTheBlitPutIt() {
        Random random = new Random(42);
        for (int i = 0; i < 2000; i++) {
            int fbHeight = 1 + random.nextInt(4320);
            float y = random.nextInt(fbHeight);
            float height = 1 + random.nextInt(fbHeight);
            double ndc = random.nextDouble() * 2.0 - 1.0;
            double expected = blitted(row(ndc, y, height), fbHeight);
            double actual = row(
                    ndc,
                    DirectSwapchainFlip.viewportY(fbHeight, y),
                    DirectSwapchainFlip.viewportHeight(height));
            assertEquals(expected, actual, 1e-3, "fb=" + fbHeight + " y=" + y + " h=" + height);
        }
    }

    @Test
    void scissorCoversExactlyTheMirroredRows() {
        int fbHeight = 7;
        for (int y = -3; y <= 9; y++) {
            for (int height = 0; height <= 12; height++) {
                int newY = DirectSwapchainFlip.rectY(fbHeight, y, height);
                int newHeight = DirectSwapchainFlip.rectHeight(fbHeight, y, height);
                assertTrue(newY >= 0 && newHeight >= 0 && newY + newHeight <= fbHeight,
                        "outside the framebuffer for y=" + y + " h=" + height);
                for (int r = 0; r < fbHeight; r++) {
                    boolean before = r >= y && r < y + height;
                    int mirrored = fbHeight - 1 - r;
                    boolean after = mirrored >= newY && mirrored < newY + newHeight;
                    assertEquals(before, after, "row " + r + " for y=" + y + " h=" + height);
                }
            }
        }
    }

    @Test
    void scissorFormulaMatchesForInBoundsRects() {
        assertEquals(0, DirectSwapchainFlip.rectY(H, 0, H));
        assertEquals(H, DirectSwapchainFlip.rectHeight(H, 0, H));
        assertEquals(H - (100 + 300), DirectSwapchainFlip.rectY(H, 100, 300));
        assertEquals(300, DirectSwapchainFlip.rectHeight(H, 100, 300));
    }

    @Test
    void scissorSurvivesOversizedAndNegativeExtents() {
        // Vanilla's "no scissor" and integer overflow in y + height.
        assertEquals(0, DirectSwapchainFlip.rectY(H, 0, Integer.MAX_VALUE));
        assertEquals(H, DirectSwapchainFlip.rectHeight(H, 0, Integer.MAX_VALUE));
        assertEquals(0, DirectSwapchainFlip.rectY(H, 5, Integer.MAX_VALUE));
        assertEquals(H - 5, DirectSwapchainFlip.rectHeight(H, 5, Integer.MAX_VALUE));
        assertEquals(0, DirectSwapchainFlip.rectHeight(H, 50, -10));
        assertEquals(0, DirectSwapchainFlip.rectHeight(H, H + 10, 20));
    }

    @Test
    void frontFaceIsInvertedBothWays() {
        int cw = DirectSwapchainFlip.FRONT_FACE_CLOCKWISE;
        int ccw = DirectSwapchainFlip.FRONT_FACE_COUNTER_CLOCKWISE;
        assertEquals(org.lwjgl.vulkan.VK10.VK_FRONT_FACE_CLOCKWISE, cw);
        assertEquals(org.lwjgl.vulkan.VK10.VK_FRONT_FACE_COUNTER_CLOCKWISE, ccw);
        assertEquals(ccw, DirectSwapchainFlip.invertFrontFace(cw));
        assertEquals(cw, DirectSwapchainFlip.invertFrontFace(ccw));
    }

    /** Facing as the spec defines it: the sign of the polygon area in framebuffer coordinates. */
    private static boolean isFront(double[][] ndc, double y, double height, int frontFace) {
        double area = 0.0;
        for (int i = 0; i < 3; i++) {
            double[] a = ndc[i];
            double[] b = ndc[(i + 1) % 3];
            double ax = (a[0] * 0.5 + 0.5) * 1000.0;
            double bx = (b[0] * 0.5 + 0.5) * 1000.0;
            area += ax * row(b[1], y, height) - bx * row(a[1], y, height);
        }
        area *= -0.5;
        return frontFace == DirectSwapchainFlip.FRONT_FACE_COUNTER_CLOCKWISE ? area > 0.0 : area < 0.0;
    }

    @Test
    void mirroredViewportNeedsTheInvertedFrontFace() {
        Random random = new Random(7);
        int vanilla = DirectSwapchainFlip.FRONT_FACE_CLOCKWISE;
        for (int i = 0; i < 500; i++) {
            double[][] triangle = new double[3][2];
            for (double[] v : triangle) {
                v[0] = random.nextDouble() * 2.0 - 1.0;
                v[1] = random.nextDouble() * 2.0 - 1.0;
            }
            float newY = DirectSwapchainFlip.viewportY(H, 100.0f);
            float newHeight = DirectSwapchainFlip.viewportHeight(300.0f);
            boolean expected = isFront(triangle, 100.0, 300.0, vanilla);
            assertEquals(expected,
                    isFront(triangle, newY, newHeight, DirectSwapchainFlip.invertFrontFace(vanilla)));
            assertNotEquals(expected, isFront(triangle, newY, newHeight, vanilla),
                    "without the inversion the wrong side would be culled");
        }
    }

    @Test
    void negatedClipYProjectsOntoTheMirroredDepthRows() {
        Matrix4f viewProjection = new Matrix4f()
                .perspective(1.2f, 1.6f, 0.05f, 500.0f)
                .rotateX(0.4f)
                .rotateY(-1.1f)
                .translate(3.0f, -7.0f, 2.0f);
        float[] stored = new float[20];
        viewProjection.get(stored, 4);
        DirectSwapchainFlip.negateClipY(stored, 4);
        Matrix4f mirrored = new Matrix4f().set(java.util.Arrays.copyOfRange(stored, 4, 20));

        Vector4f point = new Vector4f(10.0f, 4.0f, -20.0f, 1.0f);
        Vector4f before = viewProjection.transform(new Vector4f(point));
        Vector4f after = mirrored.transform(new Vector4f(point));
        assertEquals(before.x, after.x, 1e-5f);
        assertEquals(-before.y, after.y, 1e-5f);
        assertEquals(before.z, after.z, 1e-5f);
        assertEquals(before.w, after.w, 1e-5f);

        // Unprojecting uses the inverse of the stored matrix, which has to lead back to the point.
        Vector4f back = mirrored.invert(new Matrix4f()).transform(new Vector4f(after));
        assertEquals(point.x / point.w, back.x / back.w, 1e-2f);
        assertEquals(point.y / point.w, back.y / back.w, 1e-2f);
        assertEquals(point.z / point.w, back.z / back.w, 1e-2f);

        DirectSwapchainFlip.negateClipY(stored, 4);
        float[] original = new float[20];
        viewProjection.get(original, 4);
        assertArrayEquals(original, stored);
    }
}
