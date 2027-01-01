package org.aurora.borealium.mixin.p2shader;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.renderpearl.api.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.backend.api.SpvModule;
import com.mojang.renderpearl.frontend.shaders.GlslCompiler;
import com.mojang.renderpearl.frontend.shaders.SPIRVModule;
import net.minecraft.client.renderer.ShaderDefines;
import org.aurora.borealium.renderopt.TileLocalOitCaps;
import org.aurora.borealium.shader2.OitShaderOptimizer;
import org.aurora.borealium.shader2.Shader2Caps;
import org.aurora.borealium.shader2.Shader2PipelineCoordinator;
import org.aurora.borealium.shader2.ShaderPackCompatGuard;
import org.aurora.borealium.shader2.SharedIncludeOptimizer;
import org.aurora.borealium.shader2.SpirvDiskCache;
import org.aurora.borealium.shader2.TerrainSpirvOptimizer;
import org.aurora.borealium.shader2.VanillaShaderFingerprints;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Hooks RenderPearl's {@link GlslCompiler} to:
 * <ol>
 *   <li>Upgrade {@code shaderc} from {@code -O0} to {@code shaderc_optimization_level_performance}
 *       ({@code -O}) while preserving {@code shaderc_compile_options_set_generate_debug_info}
 *       so SPIRV-Cross reflection remains 100% intact.</li>
 *   <li>Optimize vanilla OIT {@code #include} files ({@code oit_add_transmittance.glsl} and
 *       {@code oit_sample.glsl}) when Borealium is active and no Iris/Vitrail pack is active.</li>
 *   <li>Transform vanilla OIT and non-terrain core/post shaders before compilation.</li>
 *   <li>Serve and populate the persistent content-hashed SPIR-V disk cache.</li>
 * </ol>
 */
@Mixin(value = GlslCompiler.class, priority = 950, remap = false)
public abstract class GlslCompilerMixin {
    @Shadow
    @Final
    private boolean isZeroToOne;

    @Shadow
    @Final
    private boolean shaderDrawParameters;

    @Shadow
    @Final
    private ShaderSource.CachedIncludeSource missingIncludeResult;

    @Shadow
    @Final
    private ShaderSource.CachedIncludeSource malformedIdResult;

    @Shadow
    private ShaderSource.CachedIncludeSource processInclude(ShaderSource shaderSource, String includeName) {
        throw new AssertionError();
    }

    @Unique
    private final Map<String, ShaderSource.CachedIncludeSource> borealium$transformedIncludes =
        new ConcurrentHashMap<>();

    @Unique
    private final ReentrantReadWriteLock borealium$includeLock = new ReentrantReadWriteLock();

    @Unique
    private volatile boolean borealium$closed;

    @Unique
    private final ThreadLocal<String> borealium$pendingCacheKey = new ThreadLocal<>();

    @Unique
    private final ThreadLocal<Integer> borealium$pendingTerrainMode = new ThreadLocal<>();

    @Unique
    private final ThreadLocal<Boolean> borealium$compileStarted = new ThreadLocal<>();

    @Unique
    private final ThreadLocal<String> borealium$compilingShaderName = new ThreadLocal<>();

    @WrapMethod(method = "compileToSpv")
    private SpvModule borealium$scopeCompileToSpv(
        String name,
        String source,
        ShaderType type,
        ShaderDefines defines,
        ShaderSource shaderSource,
        Operation<SpvModule> original
    ) {
        this.borealium$includeLock.readLock().lock();
        try {
            if (!Shader2PipelineCoordinator.hasCacheStamp(defines)
                    && type == ShaderType.FRAGMENT
                    && OitShaderOptimizer.SHADER_OIT_COMPOSITE.equals(
                            VanillaShaderFingerprints.normalizeShaderId(name))) {
                TileLocalOitCaps.setCompositeShaderVanilla(
                        VanillaShaderFingerprints.isVanillaShader(
                                OitShaderOptimizer.SHADER_OIT_COMPOSITE,
                                ShaderType.FRAGMENT,
                                source));
            }
            String previousName = this.borealium$compilingShaderName.get();
            String previousKey = this.borealium$pendingCacheKey.get();
            Integer previousMode = this.borealium$pendingTerrainMode.get();
            Boolean previousStarted = this.borealium$compileStarted.get();
            this.borealium$compilingShaderName.set(name);
            this.borealium$pendingCacheKey.remove();
            this.borealium$pendingTerrainMode.remove();
            this.borealium$compileStarted.remove();
            try {
                return original.call(name, source, type, defines, shaderSource);
            } finally {
                if (previousKey != null) {
                    this.borealium$pendingCacheKey.set(previousKey);
                } else {
                    this.borealium$pendingCacheKey.remove();
                }
                if (previousMode != null) {
                    this.borealium$pendingTerrainMode.set(previousMode);
                } else {
                    this.borealium$pendingTerrainMode.remove();
                }
                if (previousStarted != null) {
                    this.borealium$compileStarted.set(previousStarted);
                } else {
                    this.borealium$compileStarted.remove();
                }
                if (previousName != null) {
                    this.borealium$compilingShaderName.set(previousName);
                } else {
                    this.borealium$compilingShaderName.remove();
                }
            }
        } finally {
            this.borealium$includeLock.readLock().unlock();
        }
    }

    @Redirect(
        method = "createBaseShaderOptions",
        at = @At(
            value = "INVOKE",
            target = "Lorg/lwjgl/util/shaderc/Shaderc;shaderc_compile_options_set_optimization_level(JI)V"
        )
    )
    private void borealium$setShadercOptimizationLevel(long options, int level) {
        int effectiveLevel = Shader2Caps.isShadercOptAllowedForShader(this.borealium$compilingShaderName.get())
            ? Shaderc.shaderc_optimization_level_performance
            : level;
        Shaderc.shaderc_compile_options_set_optimization_level(options, effectiveLevel);
    }

    @Inject(method = "processInclude", at = @At("RETURN"), cancellable = true)
    private void borealium$transformOitInclude(
        ShaderSource shaderSource,
        String includeName,
        CallbackInfoReturnable<ShaderSource.CachedIncludeSource> cir
    ) {
        if (this.borealium$closed || includeName == null) {
            return;
        }
        boolean isOit = OitShaderOptimizer.isOitInclude(includeName);
        boolean isShared = !isOit && SharedIncludeOptimizer.isSupportedInclude(includeName);
        if (!isOit && !isShared) {
            return;
        }
        ShaderSource.CachedIncludeSource original = cir.getReturnValue();
        if (original == null) {
            return;
        }
        if (isOit && OitShaderOptimizer.INCLUDE_OIT_SAMPLE.equals(includeName.trim())) {
            String rawInclude = Shader2PipelineCoordinator.readCachedIncludeContent(original);
            TileLocalOitCaps.setOitSampleIncludeVanilla(
                    VanillaShaderFingerprints.isVanillaInclude(
                            OitShaderOptimizer.INCLUDE_OIT_SAMPLE,
                            rawInclude));
        }
        if (ShaderPackCompatGuard.isExternalShaderPackActive()) {
            return;
        }
        if (isOit && !Shader2Caps.isOitOptimizationEnabled()) {
            return;
        }
        if (isShared && !Shader2Caps.isSharedIncludeOptEnabled()) {
            return;
        }
        this.borealium$includeLock.readLock().lock();
        try {
            if (this.borealium$closed) {
                return;
            }
            ShaderSource.CachedIncludeSource cached = Shader2PipelineCoordinator.getOrCreateTransformedInclude(
                this.borealium$transformedIncludes,
                includeName,
                original
            );
            if (cached != null) {
                cir.setReturnValue(cached);
            }
        } finally {
            this.borealium$includeLock.readLock().unlock();
        }
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void borealium$releaseTransformedIncludes(CallbackInfo ci) {
        this.borealium$includeLock.writeLock().lock();
        try {
            this.borealium$closed = true;
            Shader2PipelineCoordinator.drainTransformedIncludes(this.borealium$transformedIncludes);
        } finally {
            this.borealium$includeLock.writeLock().unlock();
        }
    }

    @ModifyVariable(method = "compileToSpv", at = @At("HEAD"), ordinal = 1, argsOnly = true)
    private String borealium$transformNonTerrainAndOitSource(
        String source,
        String name,
        String unusedSource,
        ShaderType type,
        ShaderDefines defines,
        ShaderSource shaderSource
    ) {
        if (Shader2PipelineCoordinator.hasCacheStamp(defines)) {
            return source;
        }
        return Shader2PipelineCoordinator.transformShader(name, source, type, defines);
    }

    @Inject(
        method = "compileToSpv",
        at = @At(
            value = "INVOKE",
            target = "Lorg/lwjgl/system/MemoryUtil;memUTF8(Ljava/lang/CharSequence;Z)Ljava/nio/ByteBuffer;"
        ),
        cancellable = true
    )
    private void borealium$lookupSpirvDiskCache(
        String name,
        String source,
        ShaderType type,
        ShaderDefines defines,
        ShaderSource shaderSource,
        CallbackInfoReturnable<SpvModule> cir
    ) {
        this.borealium$pendingCacheKey.remove();
        this.borealium$pendingTerrainMode.remove();
        this.borealium$compileStarted.remove();

        // Capture post-compile SPIR-V mode ONCE before shaderc compilation starts (after any Polydium
        // cache-hit early return, so warm Polydium hits never trigger post-compile optimization
        // and lookup/store modes can never diverge across mid-compile config toggles).
        boolean explicitDepthRequired = Shader2Caps.isExplicitDepthRequiredForCurrentDevice();
        int terrainSpvMode = TerrainSpirvOptimizer.effectivePostCompileMode(
            name, type, defines, source, explicitDepthRequired
        );
        int stampedMode = Shader2PipelineCoordinator.extractStampedTerrainSpirvMode(defines);
        if (stampedMode >= 0
            && TerrainSpirvOptimizer.isAllowlistedTerrainShader(name)
            && stampedMode < terrainSpvMode) {
            terrainSpvMode = stampedMode;
        }

        if (!Shader2Caps.isSpirvDiskCacheEnabled()) {
            this.borealium$pendingTerrainMode.set(terrainSpvMode);
            this.borealium$compileStarted.set(Boolean.TRUE);
            return;
        }

        int optLevel = Shader2Caps.isShadercOptAllowedForShader(name)
            ? Shaderc.shaderc_optimization_level_performance
            : Shaderc.shaderc_optimization_level_zero;
        String spirvOptVersionTag = (terrainSpvMode == TerrainSpirvOptimizer.MODE_RELAXED_AND_SPIRV_OPT_FS)
            ? TerrainSpirvOptimizer.spirvOptVersionTag()
            : "";
        String includesFingerprint = SpirvDiskCache.computeIncludesFingerprint(
            source,
            incId -> {
                ShaderSource.CachedIncludeSource resolved = this.processInclude(shaderSource, incId);
                if (resolved == null || resolved == this.missingIncludeResult || resolved == this.malformedIdResult) {
                    return null;
                }
                return Shader2PipelineCoordinator.readCachedIncludeContent(resolved);
            }
        );
        String key = SpirvDiskCache.computeKey(
            Shader2Caps.MC_VERSION,
            Shader2Caps.BOREALIUM_SHADER_REV,
            Shader2Caps.detectedDriverInfo(),
            name,
            type,
            this.isZeroToOne,
            this.shaderDrawParameters,
            explicitDepthRequired,
            optLevel,
            Shader2Caps.isExplicitFloat16Active(),
            ShaderPackCompatGuard.isExternalShaderPackActive(),
            terrainSpvMode,
            spirvOptVersionTag,
            defines,
            source,
            includesFingerprint
        );

        byte[] cachedSpv = SpirvDiskCache.defaultInstance().load(key);
        if (cachedSpv != null) {
            ByteBuffer nativeBuf = SpirvDiskCache.allocateNativeSpvBuffer(cachedSpv);
            try {
                cir.setReturnValue(new SPIRVModule(nativeBuf, type));
            } catch (Throwable t) {
                MemoryUtil.memFree(nativeBuf);
                throw t;
            }
            return;
        }

        this.borealium$pendingCacheKey.set(key);
        this.borealium$pendingTerrainMode.set(terrainSpvMode);
        this.borealium$compileStarted.set(Boolean.TRUE);
    }

    @Inject(method = "compileToSpv", at = @At("RETURN"), cancellable = true)
    private void borealium$storeSpirvDiskCache(
        String name,
        String source,
        ShaderType type,
        ShaderDefines defines,
        ShaderSource shaderSource,
        CallbackInfoReturnable<SpvModule> cir
    ) {
        String key = this.borealium$pendingCacheKey.get();
        Integer capturedModeObj = this.borealium$pendingTerrainMode.get();
        boolean compileStarted = Boolean.TRUE.equals(this.borealium$compileStarted.get());
        this.borealium$pendingCacheKey.remove();
        this.borealium$pendingTerrainMode.remove();
        this.borealium$compileStarted.remove();
        if (!compileStarted) {
            return;
        }

        SpvModule module = cir.getReturnValue();
        if (module == null) {
            return;
        }

        byte[] spvBytes = SpirvDiskCache.copyBufferBytes(module.spv());
        if (spvBytes == null) {
            return;
        }

        boolean skipStoreDueToDegradedOpt = false;
        int capturedMode = capturedModeObj != null ? capturedModeObj : TerrainSpirvOptimizer.MODE_OFF;
        if (capturedMode != TerrainSpirvOptimizer.MODE_OFF) {
            try {
                TerrainSpirvOptimizer.OptimizationResult opt = TerrainSpirvOptimizer.optimizeWithMode(
                    capturedMode, spvBytes
                );
                skipStoreDueToDegradedOpt = opt.degraded();
                if (opt.modified() && opt.bytes() != null && SpirvDiskCache.isValidSpirv(opt.bytes())) {
                    ByteBuffer newBuf = SpirvDiskCache.allocateNativeSpvBuffer(opt.bytes());
                    SPIRVModule replacement;
                    try {
                        replacement = new SPIRVModule(newBuf, type);
                    } catch (Throwable t) {
                        MemoryUtil.memFree(newBuf);
                        throw t;
                    }
                    try {
                        module.close();
                    } catch (Throwable ignored) {
                    }
                    cir.setReturnValue(replacement);
                    spvBytes = opt.bytes();
                }
            } catch (Throwable ignored) {
                // Keep original valid SpvModule untouched; skip caching degraded result.
                skipStoreDueToDegradedOpt = true;
            }
        }

        if (!skipStoreDueToDegradedOpt && key != null && Shader2Caps.isSpirvDiskCacheEnabled()) {
            SpirvDiskCache.defaultInstance().store(key, spvBytes);
        }
    }

    // Note: explicit-depth queries delegate to Shader2Caps.isExplicitDepthRequiredForCurrentDevice().
}
