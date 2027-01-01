package org.aurora.borealium.compat;

import com.mojang.renderpearl.api.textures.GpuSampler;
import net.caffeinemc.mods.sodium.client.render.chunk.DefaultChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.ShaderChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.minecraft.client.renderer.oit.OitStage;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;

/**
 * Runtime compatibility bridge between Sodium 0.9.2+mc26.3 and Sodium 0.9.4+mc26.3.
 *
 * <p>Resolves {@link ShaderChunkRenderer#begin}, {@link ShaderChunkRenderer#end}, and
 * {@link DefaultChunkRenderer#getCameraTranslation} once at class initialization using
 * cached {@link MethodHandle}s so Borealium runs cleanly on both Sodium versions without
 * bytecode linkage errors or per-frame reflection overhead.
 */
public final class SodiumVersionCompat {
    private static final boolean SUBTRACTS_CAMERA_FRAC_IN_SHADER;
    private static final boolean BEGIN_TAKES_TWO_ARGS;
    private static final boolean END_TAKES_ZERO_ARGS;
    private static final MethodHandle BEGIN_HANDLE;
    private static final MethodHandle END_HANDLE;

    static {
        boolean cameraFracInShader;
        try {
            DefaultChunkRenderer.class.getDeclaredMethod("getCameraTranslation", int.class, int.class);
            cameraFracInShader = true;
        } catch (NoSuchMethodException e) {
            cameraFracInShader = false;
        }
        SUBTRACTS_CAMERA_FRAC_IN_SHADER = cameraFracInShader;

        MethodHandles.Lookup lookup = MethodHandles.lookup();
        MethodHandle beginHandle = null;
        boolean beginTwoArgs = false;
        try {
            Method m = ShaderChunkRenderer.class.getDeclaredMethod(
                    "begin", TerrainRenderPass.class, OitStage.class);
            m.setAccessible(true);
            beginHandle = lookup.unreflect(m);
            beginTwoArgs = true;
        } catch (NoSuchMethodException e) {
            try {
                Method m = ShaderChunkRenderer.class.getDeclaredMethod(
                        "begin",
                        TerrainRenderPass.class,
                        FogParameters.class,
                        GpuSampler.class,
                        OitStage.class);
                m.setAccessible(true);
                beginHandle = lookup.unreflect(m);
                beginTwoArgs = false;
            } catch (ReflectiveOperationException ex) {
                throw new ExceptionInInitializerError(ex);
            }
        } catch (IllegalAccessException e) {
            throw new ExceptionInInitializerError(e);
        }
        BEGIN_HANDLE = beginHandle;
        BEGIN_TAKES_TWO_ARGS = beginTwoArgs;

        MethodHandle endHandle = null;
        boolean endZeroArgs = false;
        try {
            Method m = ShaderChunkRenderer.class.getDeclaredMethod("end");
            m.setAccessible(true);
            endHandle = lookup.unreflect(m);
            endZeroArgs = true;
        } catch (NoSuchMethodException e) {
            try {
                Method m = ShaderChunkRenderer.class.getDeclaredMethod("end", TerrainRenderPass.class);
                m.setAccessible(true);
                endHandle = lookup.unreflect(m);
                endZeroArgs = false;
            } catch (ReflectiveOperationException ex) {
                throw new ExceptionInInitializerError(ex);
            }
        } catch (IllegalAccessException e) {
            throw new ExceptionInInitializerError(e);
        }
        END_HANDLE = endHandle;
        END_TAKES_ZERO_ARGS = endZeroArgs;
    }

    private SodiumVersionCompat() {}

    /**
     * Returns {@code true} on Sodium 0.9.4+ where {@code block_layer_opaque.vsh} subtracts
     * {@code u_CameraOffset} in the vertex shader and {@code u_RegionOffset} must be
     * {@code (float) (regionOrigin - camInt)} without subtracting {@code camFrac}.
     */
    public static boolean subtractsCameraFracInShader() {
        return SUBTRACTS_CAMERA_FRAC_IN_SHADER;
    }

    public static void invokeBegin(
            ShaderChunkRenderer renderer,
            TerrainRenderPass pass,
            FogParameters fogParameters,
            GpuSampler blockSampler,
            OitStage oitStage) {
        try {
            if (BEGIN_TAKES_TWO_ARGS) {
                BEGIN_HANDLE.invokeExact(renderer, pass, oitStage);
            } else {
                BEGIN_HANDLE.invokeExact(renderer, pass, fogParameters, blockSampler, oitStage);
            }
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new RuntimeException("Failed to invoke ShaderChunkRenderer.begin", t);
        }
    }

    public static void invokeEnd(ShaderChunkRenderer renderer, TerrainRenderPass pass) {
        try {
            if (END_TAKES_ZERO_ARGS) {
                END_HANDLE.invokeExact(renderer);
            } else {
                END_HANDLE.invokeExact(renderer, pass);
            }
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new RuntimeException("Failed to invoke ShaderChunkRenderer.end", t);
        }
    }
}
