package org.aurora.borealium.vk2;

import org.junit.jupiter.api.Test;
import org.lwjgl.util.shaderc.Shaderc;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.aurora.borealium.vk2.SpirvScreenSpaceScanner.DERIVATIVE_NORMAL;
import static org.aurora.borealium.vk2.SpirvScreenSpaceScanner.FRAG_COORD_XY;
import static org.aurora.borealium.vk2.SpirvScreenSpaceScanner.POINT_COORD;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Scans SPIR-V from the same shaderc build that RenderPearl uses. */
final class SpirvScreenSpaceScannerTest {
    private static int scan(String body) {
        return scan(body, Shaderc.shaderc_optimization_level_zero)
                | scan(body, Shaderc.shaderc_optimization_level_performance) << 8;
    }

    private static int scan(String body, int level) {
        String source = """
                #version 450
                layout(location = 0) in vec2 uv;
                layout(location = 1) in vec3 pos;
                layout(location = 0) out vec4 color;
                layout(set = 0, binding = 0) uniform sampler2D tex;
                void main() {
                """ + body + "\n}\n";
        long compiler;
        try {
            compiler = Shaderc.shaderc_compiler_initialize();
        } catch (LinkageError e) {
            assumeTrue(false, "shaderc natives are not on the test class path");
            return 0;
        }
        long options = Shaderc.shaderc_compile_options_initialize();
        Shaderc.shaderc_compile_options_set_optimization_level(options, level);
        long result = Shaderc.shaderc_compile_into_spv(
                compiler, source, Shaderc.shaderc_fragment_shader, "test.fsh", "main", options);
        try {
            assertEquals(Shaderc.shaderc_compilation_status_success,
                    Shaderc.shaderc_result_get_compilation_status(result),
                    () -> Shaderc.shaderc_result_get_error_message(result));
            return SpirvScreenSpaceScanner.scan(Shaderc.shaderc_result_get_bytes(result));
        } finally {
            Shaderc.shaderc_result_release(result);
            Shaderc.shaderc_compile_options_release(options);
            Shaderc.shaderc_compiler_release(compiler);
        }
    }

    private static int both(int flags) {
        return flags | flags << 8;
    }

    @Test
    void ordinaryShadersAreSafe() {
        assertEquals(0, scan("color = texture(tex, uv);"));
    }

    @Test
    void fragCoordDepthIsSafe() {
        assertEquals(0, scan("color = vec4(gl_FragCoord.z);"));
        assertEquals(0, scan("color = vec4(gl_FragCoord.zw, 0.0, 1.0);"));
        assertEquals(0, scan("color = vec4(1.0 / gl_FragCoord.w);"));
    }

    @Test
    void fragCoordPositionIsReported() {
        assertEquals(both(FRAG_COORD_XY), scan("color = vec4(gl_FragCoord.y);"));
        assertEquals(both(FRAG_COORD_XY), scan("color = vec4(gl_FragCoord.xy, 0.0, 1.0);"));
        assertEquals(both(FRAG_COORD_XY), scan("color = texelFetch(tex, ivec2(gl_FragCoord.xy), 0);"));
        assertEquals(both(FRAG_COORD_XY), scan("vec4 f = gl_FragCoord; color = f * 0.5;"));
        assertEquals(both(FRAG_COORD_XY), scan("int i = int(uv.x); color = vec4(gl_FragCoord[i]);"));
    }

    @Test
    void pointCoordIsReported() {
        assertEquals(both(POINT_COORD), scan("color = vec4(gl_PointCoord, 0.0, 1.0);"));
    }

    @Test
    void mipSelectionDerivativesAreSafe() {
        // As in Minecraft's texture_sampling.glsl and Sodium's block_layer_opaque.fsh.
        assertEquals(0, scan("""
                vec2 du = dFdx(uv);
                vec2 dv = dFdy(uv);
                color = textureGrad(tex, uv, du, dv) * max(dot(du, du), dot(dv, dv));"""));
        assertEquals(0, scan("color = vec4(fwidth(uv), 0.0, 1.0);"));
    }

    @Test
    void derivativeNormalsAreReported() {
        assertEquals(both(DERIVATIVE_NORMAL),
                scan("color = vec4(normalize(cross(dFdx(pos), dFdy(pos))), 1.0);"));
    }

    @Test
    void garbageIsIgnored() {
        assertEquals(0, SpirvScreenSpaceScanner.scan(null));
        assertEquals(0, SpirvScreenSpaceScanner.scan(ByteBuffer.allocateDirect(0)));
        ByteBuffer wrongMagic = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder());
        assertEquals(0, SpirvScreenSpaceScanner.scan(wrongMagic));
        ByteBuffer zeroLength = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder());
        zeroLength.putInt(0, 0x07230203);
        assertEquals(0, SpirvScreenSpaceScanner.scan(zeroLength), "a zero-length instruction must not loop forever");
    }
}
