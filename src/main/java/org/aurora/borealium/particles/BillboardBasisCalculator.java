package org.aurora.borealium.particles;

import org.joml.Quaternionf;
import org.joml.Quaternionfc;
import org.joml.Vector3f;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Computes camera billboard basis vectors ({@code BasisRightXYZ}, {@code BasisUpXYZ},
 * {@code BasisRightY}, {@code BasisUpY}) matching vanilla Minecraft's
 * {@code SingleQuadParticle.FacingCameraMode.LOOKAT_XYZ} and {@code LOOKAT_Y}, plus a pure
 * CPU reference evaluator mirroring {@code instanced_particle.vsh} for unit testing.
 */
public final class BillboardBasisCalculator {
    /**
     * Size of {@code BorealiumParticleCamera} std140 UBO: 4 x {@code vec4} = 64 bytes.
     */
    public static final int CAMERA_UBO_BYTES = 64;

    private static final float DEGENERATE_QUAT_NORM_SQ = 1.0e-12F;

    private BillboardBasisCalculator() {}

    /**
     * Computes all 4 billboard basis vectors from {@code cameraRotation} into {@code out12}:
     * {@code [rxXyz, ryXyz, rzXyz, uxXyz, uyXyz, uzXyz, rxY, ryY, rzY, uxY, uyY, uzY]}.
     *
     * <p>Uses the exact JOML {@link Vector3f#rotate(Quaternionfc)} transform that vanilla
     * {@code QuadParticleRenderState.renderVertex} executes, ensuring exact parity for both
     * {@code LOOKAT_XYZ} and {@code LOOKAT_Y} across all pitch/yaw/roll orientations.</p>
     */
    public static void computeCameraBasis(
            Quaternionfc cameraRotation,
            float[] out12,
            Quaternionf scratchQuat,
            Vector3f scratchVec
    ) {
        // LOOKAT_XYZ: full camera rotation
        scratchQuat.set(cameraRotation);
        if (scratchQuat.lengthSquared() < DEGENERATE_QUAT_NORM_SQ) {
            scratchQuat.identity();
        }
        scratchVec.set(1.0F, 0.0F, 0.0F).rotate(scratchQuat);
        out12[0] = scratchVec.x;
        out12[1] = scratchVec.y;
        out12[2] = scratchVec.z;

        scratchVec.set(0.0F, 1.0F, 0.0F).rotate(scratchQuat);
        out12[3] = scratchVec.x;
        out12[4] = scratchVec.y;
        out12[5] = scratchVec.z;

        // LOOKAT_Y: (0, q.y, 0, q.w) matching SingleQuadParticle.FacingCameraMode.LOOKAT_Y
        float qy = cameraRotation.y();
        float qw = cameraRotation.w();
        if (qy * qy + qw * qw < DEGENERATE_QUAT_NORM_SQ) {
            scratchQuat.identity();
        } else {
            scratchQuat.set(0.0F, qy, 0.0F, qw);
        }
        scratchVec.set(1.0F, 0.0F, 0.0F).rotate(scratchQuat);
        out12[6] = scratchVec.x;
        out12[7] = scratchVec.y;
        out12[8] = scratchVec.z;

        scratchVec.set(0.0F, 1.0F, 0.0F).rotate(scratchQuat);
        out12[9] = scratchVec.x;
        out12[10] = scratchVec.y;
        out12[11] = scratchVec.z;
    }

    /**
     * Writes the 64-byte {@code BorealiumParticleCamera} std140 UBO block at {@code byteOffset}.
     */
    public static void writeCameraUbo(float[] basis12, ByteBuffer dst, int byteOffset) {
        ByteOrder prev = dst.order();
        dst.order(ByteOrder.LITTLE_ENDIAN);
        try {
            // BasisRightXYZ (vec4)
            dst.putFloat(byteOffset,      basis12[0]);
            dst.putFloat(byteOffset + 4,  basis12[1]);
            dst.putFloat(byteOffset + 8,  basis12[2]);
            dst.putFloat(byteOffset + 12, 0.0F);
            // BasisUpXYZ (vec4)
            dst.putFloat(byteOffset + 16, basis12[3]);
            dst.putFloat(byteOffset + 20, basis12[4]);
            dst.putFloat(byteOffset + 24, basis12[5]);
            dst.putFloat(byteOffset + 28, 0.0F);
            // BasisRightY (vec4)
            dst.putFloat(byteOffset + 32, basis12[6]);
            dst.putFloat(byteOffset + 36, basis12[7]);
            dst.putFloat(byteOffset + 40, basis12[8]);
            dst.putFloat(byteOffset + 44, 0.0F);
            // BasisUpY (vec4)
            dst.putFloat(byteOffset + 48, basis12[9]);
            dst.putFloat(byteOffset + 52, basis12[10]);
            dst.putFloat(byteOffset + 56, basis12[11]);
            dst.putFloat(byteOffset + 60, 0.0F);
        } finally {
            dst.order(prev);
        }
    }

    /**
     * Evaluates one vertex of the 4-vertex {@code TRIANGLE_STRIP} shader expansion on CPU
     * identically to {@code instanced_particle.vsh}, writing {@code (posX, posY, posZ, u, v)}
     * into {@code outPosUv5}.
     *
     * <p>Strip index to vanilla corner mapping:
     * {@code 0 -> corner 0 (+1,-1)}, {@code 1 -> corner 1 (+1,+1)},
     * {@code 2 -> corner 3 (-1,-1)}, {@code 3 -> corner 2 (-1,+1)}.</p>
     */
    public static void evaluateShaderVertex(
            int vertexIndex,
            float[] basis12,
            float posX,
            float posY,
            float posZ,
            float size,
            float u0,
            float u1,
            float v0,
            float v1,
            int packedLightRoll,
            float[] outPosUv5
    ) {
        int idx = vertexIndex & 3;
        float lx = ((idx & 2) == 0) ? 1.0F : -1.0F;
        float ly = ((idx & 1) == 0) ? -1.0F : 1.0F;

        float rx = lx;
        float ry = ly;
        float angle = InstancedParticleFormat.unpackRollRadians(packedLightRoll);
        if (angle != 0.0F) {
            float c = (float) Math.cos(angle);
            float s = (float) Math.sin(angle);
            rx = lx * c - ly * s;
            ry = lx * s + ly * c;
        }

        boolean lookatY = InstancedParticleFormat.unpackFacingMode(packedLightRoll)
                == InstancedParticleFormat.FACING_LOOKAT_Y;
        int base = lookatY ? 6 : 0;
        float rightX = basis12[base];
        float rightY = basis12[base + 1];
        float rightZ = basis12[base + 2];
        float upX = basis12[base + 3];
        float upY = basis12[base + 4];
        float upZ = basis12[base + 5];

        outPosUv5[0] = posX + (rx * rightX + ry * upX) * size;
        outPosUv5[1] = posY + (rx * rightY + ry * upY) * size;
        outPosUv5[2] = posZ + (rx * rightZ + ry * upZ) * size;
        outPosUv5[3] = ((idx & 2) == 0) ? u1 : u0;
        outPosUv5[4] = ((idx & 1) == 0) ? v1 : v0;
    }

    /**
     * Exact reference calculation of vanilla {@code sample_lightmap(lightMap, uv)} texel coordinates.
     */
    public static float computeLightmapTexCoord(int uvComponent) {
        float raw = (uvComponent / 256.0F) + (0.5F / 16.0F);
        return Math.clamp(raw, 0.5F / 16.0F, 15.5F / 16.0F);
    }
}
