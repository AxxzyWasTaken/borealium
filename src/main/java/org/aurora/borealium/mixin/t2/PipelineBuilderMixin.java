package org.aurora.borealium.mixin.t2;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.backend.api.SpvModule;
import com.mojang.renderpearl.frontend.shaders.GlslCompiler;
import com.mojang.renderpearl.frontend.shaders.PipelineBuilder;
import net.minecraft.client.renderer.ShaderDefines;
import org.aurora.borealium.shader.BorealiumShaderTransformer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = PipelineBuilder.class, remap = false)
public abstract class PipelineBuilderMixin {
    @WrapOperation(
        method = "generateBackendCreateInfo",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/renderpearl/frontend/shaders/GlslCompiler;compileToSpv(Ljava/lang/String;Ljava/lang/String;Lcom/mojang/renderpearl/api/pipeline/ShaderType;Lnet/minecraft/client/renderer/ShaderDefines;Lcom/mojang/renderpearl/api/pipeline/ShaderSource;)Lcom/mojang/renderpearl/backend/api/SpvModule;"
        )
    )
    private SpvModule borealium$specializeSodiumTerrainShader(
        GlslCompiler compiler,
        String name,
        String source,
        ShaderType type,
        ShaderDefines defines,
        ShaderSource shaderSource,
        Operation<SpvModule> original
    ) {
        String specialized = BorealiumShaderTransformer.transform(name, source, type, defines);
        return original.call(compiler, name, specialized, type, defines, shaderSource);
    }
}
