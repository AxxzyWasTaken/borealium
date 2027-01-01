package org.aurora.borealium.signopt;

import com.mojang.math.Transformation;
import net.minecraft.client.renderer.blockentity.state.SignRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fc;
import org.joml.Vector3f;

/**
 * Exact geometric back-face and distance culling for standing, wall, ceiling hanging, and wall
 * hanging sign text faces.
 *
 * <p>In Minecraft 26.3, {@link SignRenderState#transformations} stores the exact precomputed
 * {@link Transformation} for both front and back text planes (built by
 * {@code StandingSignRenderer} and {@code HangingSignRenderer} for all 16 rotation segments and
 * 4 wall directions). Local sign text lies in the {@code z = 0} plane facing {@code +Z}, scaled
 * uniformly by positive {@code s} on Z. Therefore column 2 of the transform matrix
 * {@code (m20, m21, m22)} is the exact scaled world-space face normal {@code s * n}, and column 3
 * {@code (m30, m31, m32)} is the exact block-local plane origin.</p>
 *
 * <p>Because every glyph on the sign face lies on that plane, the signed dot product
 * {@code dot(n, camPos - planeOrigin)} has the exact same sign for every pixel of the sign face,
 * eliminating grazing-angle popping while cleanly culling faces pointing away from the camera.</p>
 */
public final class SignFaceCulling {
    /** Small grazing-angle tolerance (in units of normal length) so coplanar views never flicker. */
    private static final double GRAZING_EPSILON = 1.0e-4;

    private SignFaceCulling() {}

    /**
     * Checks whether a sign face (front or back) is front-facing relative to the camera using
     * the precomputed {@link SignRenderState.SignTransformations}.
     *
     * <p>Fails open ({@code true}) if transforms are missing or {@link SignRenderState.SignTransformations#IDENTITY}
     * (e.g., custom modded sign renderers that do not populate standard transforms).</p>
     */
    public static boolean isFaceVisible(
            SignRenderState.SignTransformations transformations,
            boolean isFront,
            BlockPos blockPos,
            Vec3 cameraPos
    ) {
        if (transformations == null
                || transformations == SignRenderState.SignTransformations.IDENTITY
                || blockPos == null
                || cameraPos == null) {
            return true;
        }
        Transformation tx = isFront ? transformations.frontText() : transformations.backText();
        if (tx == null || tx == Transformation.IDENTITY) {
            return true;
        }
        return isFaceVisible(
                tx.getMatrix(),
                blockPos.getX(),
                blockPos.getY(),
                blockPos.getZ(),
                cameraPos.x,
                cameraPos.y,
                cameraPos.z);
    }

    /**
     * Exact half-space visibility test directly against a sign text plane transform matrix.
     */
    public static boolean isFaceVisible(
            Matrix4fc textMatrix,
            int blockX,
            int blockY,
            int blockZ,
            double camX,
            double camY,
            double camZ
    ) {
        if (textMatrix == null) {
            return true;
        }
        double nx = textMatrix.m20();
        double ny = textMatrix.m21();
        double nz = textMatrix.m22();
        double lenSq = nx * nx + ny * ny + nz * nz;
        if (lenSq < 1.0e-12) {
            return true;
        }
        double px = blockX + textMatrix.m30();
        double py = blockY + textMatrix.m31();
        double pz = blockZ + textMatrix.m32();
        double dot = (camX - px) * nx + (camY - py) * ny + (camZ - pz) * nz;
        return dot >= -GRAZING_EPSILON * Math.sqrt(lenSq);
    }

    /**
     * Computes the exact world-space unit face normal for a vanilla sign yaw angle in degrees
     * (as returned by {@code Direction.toYRot()} for wall signs or
     * {@code RotationSegment.convertToDegrees(int)} for standing/ceiling signs).
     *
     * <p>Matches {@code Axis.YP.rotationDegrees(-yRotDegrees)} (plus 180 degrees for back text):
     * SOUTH (0 deg) -> {@code (0, 0, +1)}, WEST (90 deg) -> {@code (-1, 0, 0)},
     * NORTH (180 deg) -> {@code (0, 0, -1)}, EAST (270 deg) -> {@code (+1, 0, 0)}.</p>
     */
    public static Vector3f computeFaceNormal(float yRotDegrees, boolean isFront, Vector3f out) {
        double rad = Math.toRadians(yRotDegrees);
        float nx = (float) -Math.sin(rad);
        float nz = (float) Math.cos(rad);
        if (!isFront) {
            nx = -nx;
            nz = -nz;
        }
        return out.set(nx, 0.0f, nz);
    }

    /**
     * Exact back-face visibility test using explicit sign yaw angle and plane anchor position.
     */
    public static boolean isFaceVisibleByYaw(
            float yRotDegrees,
            boolean isFront,
            double planeX,
            double planeY,
            double planeZ,
            double camX,
            double camY,
            double camZ
    ) {
        double rad = Math.toRadians(yRotDegrees);
        double nx = -Math.sin(rad);
        double nz = Math.cos(rad);
        if (!isFront) {
            nx = -nx;
            nz = -nz;
        }
        double dot = (camX - planeX) * nx + (camZ - planeZ) * nz;
        return dot >= -GRAZING_EPSILON;
    }

    /**
     * Zero-allocation squared-distance check from the sign block center to the camera position.
     */
    public static boolean isWithinTextDistance(
            BlockPos blockPos,
            Vec3 cameraPos,
            double maxDistanceSqr
    ) {
        if (blockPos == null || cameraPos == null) {
            return true;
        }
        return isWithinTextDistance(
                blockPos.getX(),
                blockPos.getY(),
                blockPos.getZ(),
                cameraPos.x,
                cameraPos.y,
                cameraPos.z,
                maxDistanceSqr);
    }

    public static boolean isWithinTextDistance(
            int blockX,
            int blockY,
            int blockZ,
            double camX,
            double camY,
            double camZ,
            double maxDistanceSqr
    ) {
        double dx = (blockX + 0.5) - camX;
        double dy = (blockY + 0.5) - camY;
        double dz = (blockZ + 0.5) - camZ;
        return (dx * dx + dy * dy + dz * dz) <= maxDistanceSqr;
    }
}
