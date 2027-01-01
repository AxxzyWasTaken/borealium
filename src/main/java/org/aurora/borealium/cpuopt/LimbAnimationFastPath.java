package org.aurora.borealium.cpuopt;

import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;

/**
 * Fast-path predicate for eliding {@code Mth.cos(double)} 256 KB LUT lookups on limb-swing
 * animation terms in {@code HumanoidModel.setupAnim} and {@code QuadrupedModel.setupAnim}.
 *
 * <p>Elides trig calls ONLY when:
 * <ul>
 *   <li>The entity is stationary ({@code |walkAnimationSpeed| <= 1e-5f}), where multiplying the
 *       cosine by {@code walkAnimationSpeed} produces 0 (sub-0.0006°), OR</li>
 *   <li>The entity is distant (&gt; 48 blocks, {@code distanceToCameraSq > 2304.0}) AND barely
 *       moving ({@code |walkAnimationSpeed| <= 0.03f}, &lt; 0.25 px visual swing).</li>
 * </ul>
 * GUI / inventory entity renders have {@code distanceToCameraSq == 0.0}, so only truly stationary
 * entities elide there. NaN speeds never trigger elision.</p>
 */
public final class LimbAnimationFastPath {
    public static final float STATIONARY_SPEED_EPSILON = 1.0E-5F;
    public static final double DISTANT_SQ_THRESHOLD = 2304.0; // 48^2 blocks
    public static final float DISTANT_SPEED_EPSILON = 0.03F;

    private LimbAnimationFastPath() {}

    public static boolean shouldElideLimbTrig(LivingEntityRenderState state) {
        if (state == null) {
            return false;
        }
        return shouldElideLimbTrig(state.walkAnimationSpeed, state.distanceToCameraSq);
    }

    public static boolean shouldElideLimbTrig(float walkAnimationSpeed, double distanceToCameraSq) {
        float absSpeed = Math.abs(walkAnimationSpeed);
        if (absSpeed <= STATIONARY_SPEED_EPSILON) {
            return true;
        }
        return distanceToCameraSq > DISTANT_SQ_THRESHOLD && absSpeed <= DISTANT_SPEED_EPSILON;
    }
}
