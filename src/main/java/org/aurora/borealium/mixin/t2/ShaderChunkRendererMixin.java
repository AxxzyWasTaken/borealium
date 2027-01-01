package org.aurora.borealium.mixin.t2;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.caffeinemc.mods.sodium.client.render.chunk.ShaderChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.minecraft.client.renderer.oit.OitPipelineSet;
import net.minecraft.client.renderer.oit.OitStage;
import org.aurora.borealium.renderopt.RegionTableConfig;
import org.aurora.borealium.renderopt.RegionTableUbo;
import org.aurora.borealium.shader.BorealiumShaderOptimizer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.Map;

@Mixin(value = ShaderChunkRenderer.class, remap = false)
public abstract class ShaderChunkRendererMixin {
    @Shadow
    @Final
    private static Map<TerrainRenderPass, RenderPipeline> programs;

    @Shadow
    @Final
    private static Map<TerrainRenderPass, OitPipelineSet> oitPrograms;

    @Unique
    private static final ThreadLocal<TerrainRenderPass> BOREALIUM_COMPILING_PASS = new ThreadLocal<>();

    @Unique
    private static final ThreadLocal<Boolean> BOREALIUM_COMPILING_OIT = new ThreadLocal<>();

    // Sodium 0.9.2 signature
    @Inject(
        method = "compileProgram(Lnet/caffeinemc/mods/sodium/client/render/chunk/terrain/TerrainRenderPass;Lnet/minecraft/client/renderer/oit/OitStage;)Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;",
        at = @At("HEAD"),
        require = 0
    )
    private void borealium$syncSpecializedShaders092(
        TerrainRenderPass pass,
        OitStage oitStage,
        CallbackInfoReturnable<RenderPipeline> cir
    ) {
        BorealiumShaderOptimizer.ensureUpToDate(programs, oitPrograms);
    }

    // Sodium 0.9.4+ signature (zero ThreadLocal churn on cache hits; ThreadLocal only touched on createShader/createOITShader)
    @Inject(
        method = "compileProgram(Lnet/caffeinemc/mods/sodium/client/render/chunk/terrain/TerrainRenderPass;Lnet/minecraft/client/renderer/oit/OitStage;Lnet/caffeinemc/mods/sodium/client/render/chunk/ShaderChunkRenderer$ShaderCompilationParameters;)Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;",
        at = @At("HEAD"),
        require = 0
    )
    private void borealium$syncSpecializedShaders094Head(
        TerrainRenderPass pass,
        OitStage oitStage,
        @Coerce Object compilationParameters,
        CallbackInfoReturnable<RenderPipeline> cir
    ) {
        BorealiumShaderOptimizer.ensureUpToDate(programs, oitPrograms);
    }

    // Sodium 0.9.4+ clears programs/oitPrograms whenever ShaderCompilationParameters changes
    @Inject(
        method = "compileProgram(Lnet/caffeinemc/mods/sodium/client/render/chunk/terrain/TerrainRenderPass;Lnet/minecraft/client/renderer/oit/OitStage;Lnet/caffeinemc/mods/sodium/client/render/chunk/ShaderChunkRenderer$ShaderCompilationParameters;)Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;",
        at = @At(value = "INVOKE", target = "Ljava/util/Map;clear()V", ordinal = 0),
        require = 0
    )
    private void borealium$clearNoFadeOnParamChange094(
        TerrainRenderPass pass,
        OitStage oitStage,
        @Coerce Object compilationParameters,
        CallbackInfoReturnable<RenderPipeline> cir
    ) {
        BorealiumShaderOptimizer.clearNoFadePipelines();
    }

    // Sodium 0.9.2 actual shader compilation hooks (exception-safe try/finally)
    @WrapMethod(
        method = "createShader(Ljava/lang/String;Lnet/caffeinemc/mods/sodium/client/render/chunk/terrain/TerrainRenderPass;)Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;",
        require = 0
    )
    private RenderPipeline borealium$wrapCreateShader092(
        String path,
        TerrainRenderPass pass,
        Operation<RenderPipeline> original
    ) {
        Boolean prevOit = BOREALIUM_COMPILING_OIT.get();
        BOREALIUM_COMPILING_OIT.set(Boolean.FALSE);
        try {
            return original.call(path, pass);
        } finally {
            if (prevOit != null) {
                BOREALIUM_COMPILING_OIT.set(prevOit);
            } else {
                BOREALIUM_COMPILING_OIT.remove();
            }
        }
    }

    @WrapMethod(
        method = "createOITShader(Ljava/lang/String;Lnet/caffeinemc/mods/sodium/client/render/chunk/terrain/TerrainRenderPass;Lnet/minecraft/client/renderer/oit/OitStage;)Lnet/minecraft/client/renderer/oit/OitPipelineSet;",
        require = 0
    )
    private OitPipelineSet borealium$wrapCreateOitShader092(
        String path,
        TerrainRenderPass pass,
        OitStage oitStage,
        Operation<OitPipelineSet> original
    ) {
        Boolean prevOit = BOREALIUM_COMPILING_OIT.get();
        BOREALIUM_COMPILING_OIT.set(Boolean.TRUE);
        try {
            return original.call(path, pass, oitStage);
        } finally {
            if (prevOit != null) {
                BOREALIUM_COMPILING_OIT.set(prevOit);
            } else {
                BOREALIUM_COMPILING_OIT.remove();
            }
        }
    }

    // Sodium 0.9.4+ actual shader compilation hooks (exception-safe try/finally)
    @WrapMethod(
        method = "createShader(Lnet/caffeinemc/mods/sodium/client/render/chunk/terrain/TerrainRenderPass;Lnet/caffeinemc/mods/sodium/client/render/chunk/ShaderChunkRenderer$ShaderCompilationParameters;)Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;",
        require = 0
    )
    private RenderPipeline borealium$wrapCreateShader094(
        TerrainRenderPass pass,
        @Coerce Object compilationParameters,
        Operation<RenderPipeline> original
    ) {
        TerrainRenderPass prevPass = BOREALIUM_COMPILING_PASS.get();
        Boolean prevOit = BOREALIUM_COMPILING_OIT.get();
        BOREALIUM_COMPILING_PASS.set(pass);
        BOREALIUM_COMPILING_OIT.set(Boolean.FALSE);
        try {
            return original.call(pass, compilationParameters);
        } finally {
            if (prevPass != null) {
                BOREALIUM_COMPILING_PASS.set(prevPass);
            } else {
                BOREALIUM_COMPILING_PASS.remove();
            }
            if (prevOit != null) {
                BOREALIUM_COMPILING_OIT.set(prevOit);
            } else {
                BOREALIUM_COMPILING_OIT.remove();
            }
        }
    }

    @WrapMethod(
        method = "createOITShader(Lnet/caffeinemc/mods/sodium/client/render/chunk/terrain/TerrainRenderPass;Lnet/caffeinemc/mods/sodium/client/render/chunk/ShaderChunkRenderer$ShaderCompilationParameters;)Lnet/minecraft/client/renderer/oit/OitPipelineSet;",
        require = 0
    )
    private OitPipelineSet borealium$wrapCreateOitShader094(
        TerrainRenderPass pass,
        @Coerce Object compilationParameters,
        Operation<OitPipelineSet> original
    ) {
        TerrainRenderPass prevPass = BOREALIUM_COMPILING_PASS.get();
        Boolean prevOit = BOREALIUM_COMPILING_OIT.get();
        BOREALIUM_COMPILING_PASS.set(pass);
        BOREALIUM_COMPILING_OIT.set(Boolean.TRUE);
        try {
            return original.call(pass, compilationParameters);
        } finally {
            if (prevPass != null) {
                BOREALIUM_COMPILING_PASS.set(prevPass);
            } else {
                BOREALIUM_COMPILING_PASS.remove();
            }
            if (prevOit != null) {
                BOREALIUM_COMPILING_OIT.set(prevOit);
            } else {
                BOREALIUM_COMPILING_OIT.remove();
            }
        }
    }

    // Sodium 0.9.2 signature
    @Inject(
        method = "createShaderConstants(Lnet/caffeinemc/mods/sodium/client/render/chunk/terrain/TerrainRenderPass;)Ljava/util/List;",
        at = @At("RETURN"),
        require = 0
    )
    private static void borealium$appendShaderConstants092(
        TerrainRenderPass pass,
        CallbackInfoReturnable<List<String>> cir
    ) {
        boolean isOit = Boolean.TRUE.equals(BOREALIUM_COMPILING_OIT.get());
        List<String> extra = BorealiumShaderOptimizer.getExtraShaderConstants(pass, isOit);
        if (!extra.isEmpty()) {
            cir.getReturnValue().addAll(extra);
        }
    }

    // Sodium 0.9.4+ signature
    @Inject(
        method = "createShaderConstants(Lnet/caffeinemc/mods/sodium/client/render/chunk/ShaderChunkRenderer$ShaderCompilationParameters;)Ljava/util/List;",
        at = @At("RETURN"),
        require = 0
    )
    private static void borealium$appendShaderConstants094(
        @Coerce Object compilationParameters,
        CallbackInfoReturnable<List<String>> cir
    ) {
        TerrainRenderPass pass = BOREALIUM_COMPILING_PASS.get();
        if (pass == null) {
            return;
        }
        boolean isOit = Boolean.TRUE.equals(BOREALIUM_COMPILING_OIT.get());
        List<String> extra = BorealiumShaderOptimizer.getExtraShaderConstants(pass, isOit);
        if (!extra.isEmpty()) {
            cir.getReturnValue().addAll(extra);
        }
    }

    @WrapOperation(
        method = {
            "createShader(Lnet/caffeinemc/mods/sodium/client/render/chunk/terrain/TerrainRenderPass;Lnet/caffeinemc/mods/sodium/client/render/chunk/ShaderChunkRenderer$ShaderCompilationParameters;)Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;",
            "createOITShader(Lnet/caffeinemc/mods/sodium/client/render/chunk/terrain/TerrainRenderPass;Lnet/caffeinemc/mods/sodium/client/render/chunk/ShaderChunkRenderer$ShaderCompilationParameters;)Lnet/minecraft/client/renderer/oit/OitPipelineSet;",
            "createShader(Ljava/lang/String;Lnet/caffeinemc/mods/sodium/client/render/chunk/terrain/TerrainRenderPass;)Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;",
            "createOITShader(Ljava/lang/String;Lnet/caffeinemc/mods/sodium/client/render/chunk/terrain/TerrainRenderPass;Lnet/minecraft/client/renderer/oit/OitStage;)Lnet/minecraft/client/renderer/oit/OitPipelineSet;"
        },
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/renderpearl/api/pipeline/RenderPipeline$Builder;withBindGroupLayout(Lcom/mojang/renderpearl/api/pipeline/BindGroupLayout;)Lcom/mojang/renderpearl/api/pipeline/RenderPipeline$Builder;"
        ),
        require = 0
    )
    private RenderPipeline.Builder borealium$extendBindGroupForRegionTable(
        RenderPipeline.Builder builder,
        BindGroupLayout layout,
        Operation<RenderPipeline.Builder> original
    ) {
        if (layout == ShaderChunkRenderer.BIND_GROUP && RegionTableConfig.isActiveForPipeline()) {
            return original.call(builder, RegionTableUbo.extendedBindGroupLayout());
        }
        return original.call(builder, layout);
    }

    @WrapOperation(
        method = {
            "createShader(Lnet/caffeinemc/mods/sodium/client/render/chunk/terrain/TerrainRenderPass;Lnet/caffeinemc/mods/sodium/client/render/chunk/ShaderChunkRenderer$ShaderCompilationParameters;)Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;",
            "createOITShader(Lnet/caffeinemc/mods/sodium/client/render/chunk/terrain/TerrainRenderPass;Lnet/caffeinemc/mods/sodium/client/render/chunk/ShaderChunkRenderer$ShaderCompilationParameters;)Lnet/minecraft/client/renderer/oit/OitPipelineSet;",
            "createShader(Ljava/lang/String;Lnet/caffeinemc/mods/sodium/client/render/chunk/terrain/TerrainRenderPass;)Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;",
            "createOITShader(Ljava/lang/String;Lnet/caffeinemc/mods/sodium/client/render/chunk/terrain/TerrainRenderPass;Lnet/minecraft/client/renderer/oit/OitStage;)Lnet/minecraft/client/renderer/oit/OitPipelineSet;"
        },
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/renderpearl/api/pipeline/RenderPipeline$Builder;withPushConstantSize(I)Lcom/mojang/renderpearl/api/pipeline/RenderPipeline$Builder;"
        ),
        require = 0
    )
    private RenderPipeline.Builder borealium$zeroPushConstantsForRegionTable(
        RenderPipeline.Builder builder,
        int size,
        Operation<RenderPipeline.Builder> original
    ) {
        if (RegionTableConfig.isActiveForPipeline()) {
            return original.call(builder, 0);
        }
        return original.call(builder, size);
    }

    @Inject(method = "delete", at = @At("HEAD"), require = 0)
    private void borealium$clearNoFadeOnDelete(CallbackInfo ci) {
        BorealiumShaderOptimizer.clearNoFadePipelines();
    }
}
