package org.aurora.borealium.vk2;

/**
 * Pure Y-flip arithmetic for rendering straight into a swapchain image.
 *
 * <p>RenderPearl renders with row 0 at the bottom of the screen and relies on the present blit to
 * turn the picture over. Without that blit, every pass that targets the swapchain image has to
 * rasterize mirrored in Y. Three things change together:
 * <ul>
 *   <li>viewports get a negative height (core since Vulkan 1.1);</li>
 *   <li>framebuffer-space rectangles (scissor, render area, clear rects) are mirrored;</li>
 *   <li>{@code frontFace} is inverted, because negating the viewport height negates the signed
 *       area that Vulkan uses to classify a triangle as front- or back-facing.</li>
 * </ul>
 */
public final class DirectSwapchainFlip {
    public static final int FRONT_FACE_COUNTER_CLOCKWISE = 0;
    public static final int FRONT_FACE_CLOCKWISE = 1;

    private DirectSwapchainFlip() {
    }

    /** {@code fbHeight - y}; holds for full-screen and for sub-viewports. */
    public static float viewportY(int fbHeight, float y) {
        return fbHeight - y;
    }

    public static float viewportHeight(float height) {
        return -height;
    }

    /** Mirrored top edge of a framebuffer rectangle, clamped to {@code [0, fbHeight]}. */
    public static int rectY(int fbHeight, int y, int height) {
        return fbHeight - clamp((long) y + Math.max(0, height), fbHeight);
    }

    /** Height that is left of a framebuffer rectangle after clamping it to {@code [0, fbHeight]}. */
    public static int rectHeight(int fbHeight, int y, int height) {
        return clamp((long) y + Math.max(0, height), fbHeight) - clamp(y, fbHeight);
    }

    public static int invertFrontFace(int frontFace) {
        return frontFace == FRONT_FACE_CLOCKWISE ? FRONT_FACE_COUNTER_CLOCKWISE : FRONT_FACE_CLOCKWISE;
    }

    /**
     * Negates the clip-space Y row of a column-major 4x4 matrix, so that projecting with it lands
     * on the mirrored rows of a depth buffer that was rendered flipped.
     */
    public static void negateClipY(float[] columnMajor, int offset) {
        for (int column = 0; column < 4; column++) {
            int i = offset + column * 4 + 1;
            columnMajor[i] = -columnMajor[i];
        }
    }

    private static int clamp(long value, int max) {
        return (int) Math.max(0L, Math.min(value, max));
    }
}
