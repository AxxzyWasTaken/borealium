package org.aurora.borealium.mixin.cpuopt;

import net.minecraft.client.model.QuadrupedModel;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.cpuopt.LimbAnimationFastPath;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Elides the four limb-swing {@code Mth.cos(double)} 256 KB LUT lookups in
 * {@link QuadrupedModel#setupAnim(LivingEntityRenderState)} for stationary or distant
 * barely-moving quadruped entities.
 *
 * <p>Uses a single zero-boxing {@code @Inject} before {@code walkAnimationPos} (instead of
 * wrapping each {@code Mth.cos} call via boxing {@code Operation<Float>} or conflicting
 * {@code @Redirect}), so moving mobs pay zero boxing/allocation overhead while stationary and
 * distant mobs skip all four trig lookups. Subclass overrides calling {@code super.setupAnim}
 * continue normally. Automatically stands down in {@code BorealiumMixinPlugin} when
 * {@code badoptimizations} or {@code blindspot} is installed.</p>
 */
@Mixin(QuadrupedModel.class)
public abstract class QuadrupedModelLimbMixin {

    @Shadow
    @Final
    protected ModelPart rightHindLeg;

    @Shadow
    @Final
    protected ModelPart leftHindLeg;

    @Shadow
    @Final
    protected ModelPart rightFrontLeg;

    @Shadow
    @Final
    protected ModelPart leftFrontLeg;

    @Inject(
            method = "setupAnim(Lnet/minecraft/client/renderer/entity/state/LivingEntityRenderState;)V",
            at = @At(
                    value = "FIELD",
                    target = "Lnet/minecraft/client/renderer/entity/state/LivingEntityRenderState;walkAnimationPos:F",
                    opcode = Opcodes.GETFIELD
            ),
            cancellable = true,
            require = 0
    )
    private void borealium$elideStationaryQuadrupedLimbs(LivingEntityRenderState state, CallbackInfo ci) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENABLED) == 0) {
            return;
        }
        if (LimbAnimationFastPath.shouldElideLimbTrig(state)) {
            this.rightHindLeg.xRot = 0.0F;
            this.leftHindLeg.xRot = 0.0F;
            this.rightFrontLeg.xRot = 0.0F;
            this.leftFrontLeg.xRot = 0.0F;
            ci.cancel();
        }
    }
}
