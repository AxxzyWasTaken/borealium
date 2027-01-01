package org.aurora.borealium.vk2;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashSet;
import java.util.Set;

/**
 * Finds fragment shaders whose result depends on the framebuffer's Y direction and which therefore
 * must not run in a mirrored pass: reads of {@code gl_FragCoord.x/y} or {@code gl_PointCoord}, and
 * normals built from screen-space derivatives. {@code gl_FragCoord.z/w}, and derivatives that only
 * pick a mip level, do not care about the direction.
 */
public final class SpirvScreenSpaceScanner {
    public static final int FRAG_COORD_XY = 1;
    public static final int POINT_COORD = 1 << 1;
    public static final int DERIVATIVE_NORMAL = 1 << 2;

    private static final int MAGIC = 0x07230203;
    private static final int HEADER_WORDS = 5;

    private static final int OP_EXT_INST = 12;
    private static final int OP_CONSTANT = 43;
    private static final int OP_FUNCTION = 54;
    private static final int OP_LOAD = 61;
    private static final int OP_ACCESS_CHAIN = 65;
    private static final int OP_IN_BOUNDS_ACCESS_CHAIN = 66;
    private static final int OP_DECORATE = 71;
    private static final int OP_VECTOR_SHUFFLE = 79;
    private static final int OP_COMPOSITE_EXTRACT = 81;
    private static final int OP_DPDY = 208;
    private static final int OP_DPDY_FINE = 211;
    private static final int OP_DPDY_COARSE = 214;

    private static final int DECORATION_BUILTIN = 11;
    private static final int BUILTIN_FRAG_COORD = 15;
    private static final int BUILTIN_POINT_COORD = 16;
    private static final int GLSL_CROSS = 68;
    private static final int GLSL_FACE_FORWARD = 70;

    private SpirvScreenSpaceScanner() {
    }

    /** Returns a mask of the flags above; {@code 0} for a shader that is safe to mirror. */
    public static int scan(ByteBuffer spirv) {
        if (spirv == null) {
            return 0;
        }
        ByteBuffer code = spirv.duplicate().order(ByteOrder.nativeOrder());
        int base = code.position();
        int words = code.remaining() / 4;
        if (words < HEADER_WORDS || code.getInt(base) != MAGIC) {
            return 0;
        }

        int fragCoord = 0;
        int pointCoord = 0;
        boolean derivativeY = false;
        boolean normalMath = false;
        boolean inFunctions = false;
        Set<Integer> fragCoordValues = new HashSet<>();
        // Component indices 2 and 3 (z and w): the only ones a mirrored pass leaves unchanged.
        Set<Integer> depthIndexConstants = new HashSet<>();
        int flags = 0;

        int at = HEADER_WORDS;
        while (at < words) {
            int head = code.getInt(base + at * 4);
            int op = head & 0xFFFF;
            int len = head >>> 16;
            if (len == 0 || at + len > words) {
                break;
            }
            int p = base + at * 4;
            switch (op) {
                case OP_DECORATE -> {
                    if (len >= 4 && code.getInt(p + 8) == DECORATION_BUILTIN) {
                        int builtin = code.getInt(p + 12);
                        if (builtin == BUILTIN_FRAG_COORD) {
                            fragCoord = code.getInt(p + 4);
                        } else if (builtin == BUILTIN_POINT_COORD) {
                            pointCoord = code.getInt(p + 4);
                        }
                    }
                }
                case OP_CONSTANT -> {
                    if (len == 4) {
                        int value = code.getInt(p + 12);
                        if (value == 2 || value == 3) {
                            depthIndexConstants.add(code.getInt(p + 8));
                        }
                    }
                }
                case OP_FUNCTION -> inFunctions = true;
                case OP_DPDY, OP_DPDY_FINE, OP_DPDY_COARSE -> derivativeY = true;
                default -> {
                }
            }
            if (inFunctions) {
                if (op == OP_EXT_INST && len >= 5) {
                    int inst = code.getInt(p + 16);
                    normalMath |= inst == GLSL_CROSS || inst == GLSL_FACE_FORWARD;
                }
                if (pointCoord != 0 && uses(code, p, len, pointCoord, op == OP_EXT_INST ? 5 : 1)) {
                    flags |= POINT_COORD;
                }
                if (fragCoord != 0) {
                    flags |= scanFragCoordUse(code, p, op, len, fragCoord, fragCoordValues, depthIndexConstants);
                }
            }
            at += len;
        }
        if (derivativeY && normalMath) {
            flags |= DERIVATIVE_NORMAL;
        }
        return flags;
    }

    private static int scanFragCoordUse(
            ByteBuffer code,
            int p,
            int op,
            int len,
            int fragCoord,
            Set<Integer> loaded,
            Set<Integer> depthIndexConstants) {
        if (op == OP_LOAD && len >= 4 && code.getInt(p + 12) == fragCoord) {
            loaded.add(code.getInt(p + 8));
            return 0;
        }
        if ((op == OP_ACCESS_CHAIN || op == OP_IN_BOUNDS_ACCESS_CHAIN)
                && len >= 4
                && code.getInt(p + 12) == fragCoord) {
            return len == 5 && depthIndexConstants.contains(code.getInt(p + 16)) ? 0 : FRAG_COORD_XY;
        }
        // Word 4 of OpExtInst is an instruction number, not an id.
        int firstOperand = op == OP_EXT_INST ? 5 : 1;
        if (uses(code, p, len, fragCoord, firstOperand)) {
            return FRAG_COORD_XY;
        }
        if (loaded.isEmpty()) {
            return 0;
        }
        if (op == OP_COMPOSITE_EXTRACT && len == 5 && loaded.contains(code.getInt(p + 12))) {
            int component = code.getInt(p + 16);
            return component >= 2 ? 0 : FRAG_COORD_XY;
        }
        if (op == OP_VECTOR_SHUFFLE && len > 5) {
            boolean first = loaded.contains(code.getInt(p + 12));
            boolean second = loaded.contains(code.getInt(p + 16));
            if (!first && !second) {
                return 0;
            }
            for (int w = 5; w < len; w++) {
                int component = code.getInt(p + w * 4);
                // gl_FragCoord is a vec4: as vector 1 it supplies 0..3, as vector 2 behind another
                // vec4 it supplies 4..7. Behind a vector of unknown size, assume x/y.
                boolean xyOfFirst = first && (component == 0 || component == 1);
                boolean xyOfSecond = second && (!first || component == 4 || component == 5);
                if (xyOfFirst || xyOfSecond) {
                    return FRAG_COORD_XY;
                }
            }
            return 0;
        }
        // Any other consumer of the whole vector: assume that it looks at x/y.
        for (int id : loaded) {
            if (uses(code, p, len, id, firstOperand)) {
                return FRAG_COORD_XY;
            }
        }
        return 0;
    }

    private static boolean uses(ByteBuffer code, int p, int len, int id, int firstWord) {
        for (int w = firstWord; w < len; w++) {
            if (code.getInt(p + w * 4) == id) {
                return true;
            }
        }
        return false;
    }
}
