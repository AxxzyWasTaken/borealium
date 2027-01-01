package org.aurora.borealium.itemframe;

import net.minecraft.core.Direction;

/**
 * Exact geometric back-face culling math for {@code ItemFrame} and {@code GlowItemFrame}
 * across all 6 {@link Direction} facings.
 *
 * <p>MC 26.3 {@code ItemFrame} world geometry relative to entity center {@code framePos}:</p>
 * <ul>
 *   <li>Entity center {@code framePos = Vec3.atCenterOf(blockPos).relative(dir, -0.46875)}.</li>
 *   <li>Backing wall contact plane sits at {@code framePos - 0.03125 * normal}.</li>
 *   <li>Wooden frame thickness is {@code 0.0625} blocks ({@code [-0.03125, +0.03125]} along normal).</li>
 *   <li>Visible framed map plane sits at {@code framePos + 0.039140625 * normal} (single-sided
 *       quad facing {@code +normal}); any camera with {@code dot <= 0.0} is strictly behind it.</li>
 *   <li>Invisible framed map plane sits at {@code framePos - 0.023359375 * normal}; any camera
 *       with {@code dot <= -0.03125} is strictly behind both the map plane and the backing wall.</li>
 * </ul>
 */
public final class ItemFrameCullMath {
    /**
     * Exact half-thickness of a vanilla item frame ({@code 0.0625 / 2 = 0.03125}).
     */
    public static final double FRAME_HALF_THICKNESS = 0.03125;

    /**
     * Map-face back-face threshold for visible frames. The map quad sits at {@code +0.03914}
     * along the outward normal, so {@code dot <= 0.0} is strictly behind the map and all its
     * decorations regardless of lateral offset or backing block transparency.
     */
    public static final double VISIBLE_MAP_BACKFACE_THRESHOLD = 0.0;

    /**
     * Map-face back-face threshold for invisible frames. The invisible map quad sits at
     * {@code -0.02336} along the outward normal, so {@code dot <= -0.03125} stays strictly behind
     * the map plane with zero close-up nose-clipping artifacts.
     */
    public static final double INVISIBLE_MAP_BACKFACE_THRESHOLD = -FRAME_HALF_THICKNESS;

    /**
     * Conservative margin behind {@code framePos} before culling the wooden backing board on a
     * solid opaque backing wall ({@code 1/16} block = full frame thickness, i.e. {@code 0.03125}
     * strictly behind the wall face).
     */
    public static final double FRAME_BACK_WALL_MARGIN = 0.0625;

    /**
     * Slightly wider conservative margin for {@code GlowItemFrame} backing boards.
     */
    public static final double GLOW_FRAME_BACK_WALL_MARGIN = 0.09375;

    private ItemFrameCullMath() {}

    /**
     * Computes {@code dot(facingNormal, camPos - framePos)} for any of the 6 {@link Direction}s.
     * Positive values mean the camera is on the front side of the frame center; negative values
     * mean the camera is behind the frame center.
     */
    public static double facingDot(
            Direction direction,
            double frameX,
            double frameY,
            double frameZ,
            double camX,
            double camY,
            double camZ
    ) {
        return direction.getStepX() * (camX - frameX)
                + direction.getStepY() * (camY - frameY)
                + direction.getStepZ() * (camZ - frameZ);
    }

    /**
     * Returns {@code true} when a framed map quad (and its decorations/labels) is strictly
     * back-facing relative to {@code (camX, camY, camZ)} and cannot produce any visible front-face
     * fragments. Safe even when the frame is floating or mounted on glass/fences because map
     * quads are strictly planar and single-sided.
     */
    public static boolean shouldCullMapFace(
            Direction direction,
            double frameX,
            double frameY,
            double frameZ,
            double camX,
            double camY,
            double camZ,
            boolean isInvisible
    ) {
        if (direction == null || !isFiniteCoords(frameX, frameY, frameZ, camX, camY, camZ)) {
            return false;
        }
        double dot = facingDot(direction, frameX, frameY, frameZ, camX, camY, camZ);
        double threshold = isInvisible ? INVISIBLE_MAP_BACKFACE_THRESHOLD : VISIBLE_MAP_BACKFACE_THRESHOLD;
        return dot <= threshold;
    }

    /**
     * Returns {@code true} when the wooden item-frame backing board can be skipped cleanly:
     * <ul>
     *   <li>Always {@code true} when {@code isInvisible} (vanilla has no frame model).</li>
     *   <li>Never {@code true} when {@code outlineColor != 0} (glowing outline shader pass).</li>
     *   <li>Never {@code true} when {@code !backingBlockSolid} (glass, fences, or floating frames
     *       whose wooden back is genuinely visible from behind).</li>
     *   <li>Otherwise {@code true} when strictly behind the backing wall with full thickness margin.</li>
     * </ul>
     */
    public static boolean shouldCullBackingBoard(
            Direction direction,
            double frameX,
            double frameY,
            double frameZ,
            double camX,
            double camY,
            double camZ,
            boolean isInvisible,
            boolean isGlowFrame,
            int outlineColor,
            boolean backingBlockSolid
    ) {
        if (isInvisible) {
            return true;
        }
        if (outlineColor != 0 || !backingBlockSolid) {
            return false;
        }
        if (direction == null || !isFiniteCoords(frameX, frameY, frameZ, camX, camY, camZ)) {
            return false;
        }
        double dot = facingDot(direction, frameX, frameY, frameZ, camX, camY, camZ);
        double margin = isGlowFrame ? GLOW_FRAME_BACK_WALL_MARGIN : FRAME_BACK_WALL_MARGIN;
        return dot < -margin;
    }

    private static boolean isFiniteCoords(
            double frameX,
            double frameY,
            double frameZ,
            double camX,
            double camY,
            double camZ
    ) {
        return Double.isFinite(frameX) && Double.isFinite(frameY) && Double.isFinite(frameZ)
                && Double.isFinite(camX) && Double.isFinite(camY) && Double.isFinite(camZ);
    }
}
