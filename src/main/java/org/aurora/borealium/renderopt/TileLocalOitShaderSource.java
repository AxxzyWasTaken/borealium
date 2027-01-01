package org.aurora.borealium.renderopt;

import org.lwjgl.util.shaderc.Shaderc;

import java.nio.ByteBuffer;

/**
 * Clean-room Vulkan GLSL 450 shader sources and {@code shaderc} SPIR-V compiler for the
 * tile-local {@code OIT_COMPOSITE} sub-phase using {@code subpassLoad()}.
 *
 * <p>Soundness &amp; Honeykrisp on-chip {@code local_read} invariants:
 * <ul>
 *   <li>Reads {@code AccumulateInput} via {@code subpassLoad()} at
 *       {@code layout(input_attachment_index = 0, set = 0, binding = 0)}, keeping the
 *       {@code RGBA16_FLOAT} accumulate buffer 100% in AGX3B tile SRAM.</li>
 *   <li>Reads {@code Coeff0} (binding 1) and {@code Coeff1} (binding 2) via {@code texelFetch()}
 *       from a standard non-push {@code VkDescriptorSet} (required by Honeykrisp's
 *       {@code hk_local_read_descriptors_match}).</li>
 *   <li>Omits {@code gl_FragDepth}, {@code DepthBoundsSampler}, and {@code discard}
 *       completely: Honeykrisp's AGX3 on-chip {@code local_read} backend rejects both
 *       {@code gl_FragDepth} writes and post-tile-load sample-mask updates ({@code discard}
 *       / {@code OpDemoteToHelperInvocation}), forcing a DRAM pass split. Empty pixels
 *       instead write {@code vec4(0.0)} and return, which is an exact mathematical no-op
 *       under {@code TRANSLUCENT_PREMULTIPLIED_ALPHA} ({@code ONE / ONE_MINUS_SRC_ALPHA}).
 *       Omitting {@code gl_FragDepth} is guarded by {@code !anyPostEffectReadsMainDepth} in
 *       {@link TileLocalOitPlanner}; mods requiring post-OIT depth-testing against translucent
 *       depth can disable via {@code -Dborealium.tileLocalOit=false}.</li>
 *   <li>Strictly FP32 Haar wavelet reconstruction with additive-safe empty-pixel early-out
 *       matching vanilla MC 26.3 {@code core/oit_composite.fsh}.</li>
 * </ul>
 */
public final class TileLocalOitShaderSource {
    /** Vanilla MC 26.3 {@code OIT_FULLY_OPAQUE_TOTAL_TRANSMITTANCE} threshold. */
    public static final float OIT_FULLY_OPAQUE_TOTAL_TRANSMITTANCE = 0.02f;

    /** Fullscreen triangle vertex shader matching MC 26.3 {@code core/screenquad.vsh}. */
    public static final String VERTEX_GLSL_450 = """
            #version 450

            void main() {
                vec2 uv = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2);
                gl_Position = vec4(uv * vec2(2.0, 2.0) + vec2(-1.0, -1.0), 0.0, 1.0);
            }
            """;

    /**
     * Tile-local {@code OIT_COMPOSITE} fragment shader reading {@code accumulate} from
     * on-chip tile memory via {@code subpassLoad()}. Strictly FP32; no {@code gl_FragDepth};
     * no {@code discard} (uses premultiplied {@code vec4(0.0)} no-op write so Honeykrisp keeps
     * the render pass 100% unsplit inside AGX3B tile SRAM).
     */
    public static final String FRAGMENT_GLSL_450 = """
            #version 450

            layout(input_attachment_index = 0, set = 0, binding = 0) uniform subpassInput AccumulateInput;
            layout(set = 0, binding = 1) uniform sampler2D Coeff0;
            layout(set = 0, binding = 2) uniform sampler2D Coeff1;

            layout(location = 0) out vec4 fragColor;

            const float OIT_FULLY_OPAQUE_TOTAL_TRANSMITTANCE = 0.02;

            float toTransmittance(float absorbance) {
                return clamp(exp(-absorbance), 0.0001, 1.0);
            }

            void main() {
                ivec2 pixelCoords = ivec2(gl_FragCoord.xy);
                vec4 accumulatedColor = subpassLoad(AccumulateInput);
                vec4 c0 = texelFetch(Coeff0, pixelCoords, 0);

                // Additive-safe empty-pixel early-out: skip Coeff1 fetch and exp() when neither
                // translucent coverage nor additive light exists on this pixel. Writing vec4(0.0)
                // under ONE / ONE_MINUS_SRC_ALPHA leaves mainColor bit-identical without discard.
                if (c0.x < 1e-6 && dot(accumulatedColor.rgb, vec3(1.0)) < 1e-5) {
                    fragColor = vec4(0.0);
                    return;
                }

                vec4 c1 = texelFetch(Coeff1, pixelCoords, 0);

                // Closed-form rank-2 Haar reconstruction at depth -> +inf (bin 7, lerpAlpha = 1.0, curAbs = 0.0).
                float totalAbsorbance = c0.x + c0.y + 1.41421356237 * c0.w + 2.0 * c1.w;
                float sampledTransmittance = c0.x > 0.0 ? toTransmittance(totalAbsorbance) : 1.0;

                float coverage = 1.0 - (sampledTransmittance < OIT_FULLY_OPAQUE_TOTAL_TRANSMITTANCE ? 0.0 : sampledTransmittance);

                if (coverage < 0.00001 && dot(accumulatedColor.rgb, vec3(1.0)) < 0.00001) {
                    fragColor = vec4(0.0);
                    return;
                }

                // Additive-only pixels have accumulatedColor.a ~ 0, so skip renormalization.
                float normalization = accumulatedColor.a > 0.00001 ? coverage / accumulatedColor.a : 1.0;
                fragColor = vec4(accumulatedColor.rgb * normalization, coverage);
            }
            """;

    /** CPU reference result for parity tests against vanilla {@code oit_composite.fsh}. */
    public record CompositePixel(boolean earlyOutNoOp, float r, float g, float b, float a) {
        public static final CompositePixel NO_OP = new CompositePixel(true, 0f, 0f, 0f, 0f);
    }

    private TileLocalOitShaderSource() {}

    /**
     * Compiles a GLSL 450 Vulkan shader to SPIR-V bytes via LWJGL {@link Shaderc} targeting
     * Vulkan 1.2 with performance optimizations enabled.
     *
     * @throws IllegalStateException if {@code shaderc} fails to initialize or compile.
     */
    public static byte[] compileGlslToSpirv(String glslSource, int shadercShaderKind, String sourceName) {
        long compiler = Shaderc.shaderc_compiler_initialize();
        if (compiler == 0L) {
            throw new IllegalStateException("shaderc_compiler_initialize returned NULL");
        }
        long options = 0L;
        long result = 0L;
        try {
            options = Shaderc.shaderc_compile_options_initialize();
            if (options == 0L) {
                throw new IllegalStateException("shaderc_compile_options_initialize returned NULL");
            }
            Shaderc.shaderc_compile_options_set_target_env(
                    options,
                    Shaderc.shaderc_target_env_vulkan,
                    Shaderc.shaderc_env_version_vulkan_1_2);
            Shaderc.shaderc_compile_options_set_optimization_level(
                    options,
                    Shaderc.shaderc_optimization_level_performance);
            result = Shaderc.shaderc_compile_into_spv(
                    compiler,
                    glslSource,
                    shadercShaderKind,
                    sourceName,
                    "main",
                    options);
            if (result == 0L) {
                throw new IllegalStateException("shaderc_compile_into_spv returned NULL for " + sourceName);
            }
            int status = Shaderc.shaderc_result_get_compilation_status(result);
            if (status != Shaderc.shaderc_compilation_status_success) {
                String msg = Shaderc.shaderc_result_get_error_message(result);
                throw new IllegalStateException(
                        "Failed to compile " + sourceName + " (status=" + status + "): " + msg);
            }
            ByteBuffer spvBuf = Shaderc.shaderc_result_get_bytes(result);
            if (spvBuf == null || spvBuf.remaining() == 0) {
                throw new IllegalStateException("Empty SPIR-V output for " + sourceName);
            }
            byte[] bytes = new byte[spvBuf.remaining()];
            spvBuf.get(bytes);
            return bytes;
        } finally {
            if (result != 0L) {
                Shaderc.shaderc_result_release(result);
            }
            if (options != 0L) {
                Shaderc.shaderc_compile_options_release(options);
            }
            Shaderc.shaderc_compiler_release(compiler);
        }
    }

    /**
     * Exact FP32 reference evaluation of the closed-form rank-2 composite shader for unit-test
     * parity verification against vanilla MC 26.3 {@code oit_composite.fsh}.
     */
    public static CompositePixel evaluateRank2Composite(
            float accumR,
            float accumG,
            float accumB,
            float accumA,
            float c0x,
            float c0y,
            float c0z,
            float c0w,
            float c1x,
            float c1y,
            float c1z,
            float c1w) {
        float rgbSum = accumR + accumG + accumB;
        if (c0x < 1e-6f && rgbSum < 1e-5f) {
            return CompositePixel.NO_OP;
        }
        float totalAbsorbance = c0x + c0y + 1.41421356237f * c0w + 2.0f * c1w;
        float sampledTransmittance = c0x > 0.0f
                ? Math.max(0.0001f, Math.min(1.0f, (float) Math.exp(-totalAbsorbance)))
                : 1.0f;
        float coverage = 1.0f - (sampledTransmittance < OIT_FULLY_OPAQUE_TOTAL_TRANSMITTANCE
                ? 0.0f : sampledTransmittance);
        if (coverage < 0.00001f && rgbSum < 0.00001f) {
            return CompositePixel.NO_OP;
        }
        float normalization = accumA > 0.00001f ? coverage / accumA : 1.0f;
        return new CompositePixel(false, accumR * normalization, accumG * normalization, accumB * normalization, coverage);
    }
}
