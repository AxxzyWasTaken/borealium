package org.aurora.borealium.mixin.t2;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.chunk.UniformBufferManager;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.level.material.FogType;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.shader.BorealiumShaderOptimizer;
import org.aurora.borealium.shader.TerrainFadeTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Mirrors Sodium's {@code u_SectionTimeInfo} per-section fade timestamps, active chunk fade-in
 * duration (after any {@code sgvulkanite} option wrap), and camera/fog safety state into
 * {@link TerrainFadeTracker} across both Sodium 0.9.4+ and Sodium 0.9.2.
 */
@Mixin(value = UniformBufferManager.class, remap = false)
public abstract class UniformBufferManagerFadeMixin {

    @Inject(method = "writeMeshTimes", at = @At("HEAD"), require = 0)
    private void borealium$recordWriteMeshTimes(int regionId, int sectionIndex, int time, CallbackInfo ci) {
        if (!BorealiumServices.isActive()
            || (BorealiumServices.featureBits & BorealiumServices.BIT_TBDR_SHADER_OPT) == 0) {
            return;
        }
        TerrainFadeTracker.recordWrite(regionId, sectionIndex, time);
    }

    @Inject(method = "clearRegionTimes", at = @At("HEAD"), require = 0)
    private void borealium$recordClearRegionTimes(int regionId, CallbackInfo ci) {
        if (!BorealiumServices.isActive()
            || (BorealiumServices.featureBits & BorealiumServices.BIT_TBDR_SHADER_OPT) == 0) {
            return;
        }
        TerrainFadeTracker.recordRegionClear(regionId);
    }

    @Inject(method = "delete", at = @At("HEAD"), require = 0)
    private void borealium$clearFadeStateOnDelete(CallbackInfo ci) {
        TerrainFadeTracker.clearAll();
    }

    // Sodium 0.9.4+ update(ChunkRenderMatrices, FogParameters, CameraTransform)
    @Inject(
        method = "update(Lnet/caffeinemc/mods/sodium/client/render/chunk/ChunkRenderMatrices;Lnet/caffeinemc/mods/sodium/client/util/FogParameters;Lnet/caffeinemc/mods/sodium/client/render/viewport/CameraTransform;)V",
        at = @At("HEAD"),
        require = 0
    )
    private void borealium$trackFogSafety094(
        ChunkRenderMatrices matrices,
        FogParameters fogParameters,
        CameraTransform camera,
        CallbackInfo ci
    ) {
        if (!BorealiumServices.isActive()
            || (BorealiumServices.featureBits & BorealiumServices.BIT_TBDR_SHADER_OPT) == 0
            || !BorealiumShaderOptimizer.isPerVertexFogOptIn()
            || !BorealiumShaderOptimizer.isTerrainFogFadeOptEnabled()) {
            return;
        }
        TerrainFadeTracker.updateFogSafety(fogParameters, borealium$isDenseCameraFog());
    }

    // Sodium 0.9.2 update(ChunkRenderMatrices, FogParameters)
    @Inject(
        method = "update(Lnet/caffeinemc/mods/sodium/client/render/chunk/ChunkRenderMatrices;Lnet/caffeinemc/mods/sodium/client/util/FogParameters;)V",
        at = @At("HEAD"),
        require = 0
    )
    private void borealium$trackFogSafety092(
        ChunkRenderMatrices matrices,
        FogParameters fogParameters,
        CallbackInfo ci
    ) {
        if (!BorealiumServices.isActive()
            || (BorealiumServices.featureBits & BorealiumServices.BIT_TBDR_SHADER_OPT) == 0
            || !BorealiumShaderOptimizer.isPerVertexFogOptIn()
            || !BorealiumShaderOptimizer.isTerrainFogFadeOptEnabled()) {
            return;
        }
        TerrainFadeTracker.updateFogSafety(fogParameters, borealium$isDenseCameraFog());
    }

    // Capture exact post-sgvulkanite chunkSectionFadeInTime() seconds in Sodium 0.9.4+
    @ModifyExpressionValue(
        method = "update(Lnet/caffeinemc/mods/sodium/client/render/chunk/ChunkRenderMatrices;Lnet/caffeinemc/mods/sodium/client/util/FogParameters;Lnet/caffeinemc/mods/sodium/client/render/viewport/CameraTransform;)V",
        at = @At(value = "INVOKE", target = "Ljava/lang/Double;doubleValue()D"),
        require = 0
    )
    private double borealium$captureFadeInSeconds094(double fadeSeconds) {
        if (BorealiumServices.isActive()
            && (BorealiumServices.featureBits & BorealiumServices.BIT_TBDR_SHADER_OPT) != 0) {
            TerrainFadeTracker.recordFadeInSeconds(fadeSeconds);
        }
        return fadeSeconds;
    }

    // Capture exact post-sgvulkanite chunkSectionFadeInTime() seconds in Sodium 0.9.2
    @ModifyExpressionValue(
        method = "update(Lnet/caffeinemc/mods/sodium/client/render/chunk/ChunkRenderMatrices;Lnet/caffeinemc/mods/sodium/client/util/FogParameters;)V",
        at = @At(value = "INVOKE", target = "Ljava/lang/Double;doubleValue()D"),
        require = 0
    )
    private double borealium$captureFadeInSeconds092(double fadeSeconds) {
        if (BorealiumServices.isActive()
            && (BorealiumServices.featureBits & BorealiumServices.BIT_TBDR_SHADER_OPT) != 0) {
            TerrainFadeTracker.recordFadeInSeconds(fadeSeconds);
        }
        return fadeSeconds;
    }

    @Unique
    private static boolean borealium$isDenseCameraFog() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null) {
                return true;
            }
            if (mc.gameRenderer != null) {
                Camera cam = mc.gameRenderer.mainCamera();
                if (cam != null) {
                    FogType fogType = cam.getFluidInCamera();
                    if (fogType != null && fogType != FogType.NONE && fogType != FogType.ATMOSPHERIC) {
                        // WATER, LAVA, POWDER_SNOW -> never allow per-vertex fog
                        return true;
                    }
                }
            }
            LocalPlayer player = mc.player;
            if (player != null) {
                if (player.hasEffect(MobEffects.BLINDNESS) || player.hasEffect(MobEffects.DARKNESS)) {
                    return true;
                }
            }
            return false;
        } catch (Throwable ignored) {
            return true;
        }
    }
}
