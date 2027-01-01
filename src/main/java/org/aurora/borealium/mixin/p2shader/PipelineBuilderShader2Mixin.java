package org.aurora.borealium.mixin.p2shader;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.api.SpvModule;
import com.mojang.renderpearl.frontend.shaders.GlslCompiler;
import com.mojang.renderpearl.frontend.shaders.PipelineBuilder;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import net.minecraft.client.renderer.ShaderDefines;
import org.aurora.borealium.renderopt.TileLocalOitCaps;
import org.aurora.borealium.shader2.OitShaderOptimizer;
import org.aurora.borealium.shader2.Shader2PipelineCoordinator;
import org.aurora.borealium.shader2.VanillaShaderFingerprints;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Coordinates Shader2 transforms above {@link GlslCompiler#compileToSpv} so downstream SPIR-V
 * caches (such as Polydium's {@code MixinSpirvCache}) always hash the transformed GLSL source and
 * Borealium's deterministic {@code BOREALIUM_CACHE_V1_<hex>} define stamp.
 *
 * <p>Uses {@code priority = 950} (strictly below Track 2 {@code PipelineBuilderMixin}'s default
 * priority {@code 1000}) so Track 2 V3 {@code BorealiumShaderTransformer} wraps outer and runs
 * FIRST on raw Sodium terrain shaders, followed inner by Shader2 {@code TerrainFp16Optimizer}
 * (applying {@code AGX3_TEX_W16} + FP16 without tripping companion-patch detection).</p>
 */
@Mixin(value = PipelineBuilder.class, priority = 950, remap = false)
public abstract class PipelineBuilderShader2Mixin {
    @WrapMethod(method = "generateBackendCreateInfo")
    private BackendRenderPipeline.CreateInfo borealium$wrapPairedPipelineContext(
        RenderPipeline pipeline,
        ShaderSource shaderSource,
        ReferenceArrayList<BackendRenderPipeline.CreateInfo.Shader> shaders,
        Object2IntOpenHashMap<String> uniformMap,
        Operation<BackendRenderPipeline.CreateInfo> original
    ) {
        Shader2PipelineCoordinator.enterPipelineBuild(pipeline, shaderSource);
        try {
            return original.call(pipeline, shaderSource, shaders, uniformMap);
        } finally {
            Shader2PipelineCoordinator.exitPipelineBuild();
        }
    }

    @WrapOperation(
        method = "generateBackendCreateInfo",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/renderpearl/frontend/shaders/GlslCompiler;compileToSpv(Ljava/lang/String;Ljava/lang/String;Lcom/mojang/renderpearl/api/pipeline/ShaderType;Lnet/minecraft/client/renderer/ShaderDefines;Lcom/mojang/renderpearl/api/pipeline/ShaderSource;)Lcom/mojang/renderpearl/backend/api/SpvModule;"
        )
    )
    private SpvModule borealium$transformAndStampBeforeSpirvCache(
        GlslCompiler compiler,
        String name,
        String source,
        ShaderType type,
        ShaderDefines defines,
        ShaderSource shaderSource,
        Operation<SpvModule> original
    ) {
        if (type == ShaderType.FRAGMENT
                && OitShaderOptimizer.SHADER_OIT_COMPOSITE.equals(
                        VanillaShaderFingerprints.normalizeShaderId(name))) {
            TileLocalOitCaps.setCompositeShaderVanilla(
                    VanillaShaderFingerprints.isVanillaShader(
                            OitShaderOptimizer.SHADER_OIT_COMPOSITE,
                            ShaderType.FRAGMENT,
                            source));
        }
        String effectiveSource = Shader2PipelineCoordinator.transformShader(name, source, type, defines);
        ShaderDefines effectiveDefines = Shader2PipelineCoordinator.stampCacheDefines(name, type, defines);
        return original.call(compiler, name, effectiveSource, type, effectiveDefines, shaderSource);
    }
}
