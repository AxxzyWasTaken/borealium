package org.aurora.borealium.shader2;

import com.mojang.renderpearl.api.pipeline.ShaderSource;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.ShadercIncludeResult;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression test for Fix #4: {@link Shader2PipelineCoordinator#readCachedIncludeContent}
 * must read strictly {@link ShadercIncludeResult#content_length()} bytes instead of performing
 * an unbounded NUL-terminated {@code memByteBufferNT1} scan past non-NUL-terminated buffers.
 */
final class Shader2IncludeReadLengthTest {

    @Test
    void nonNulTerminatedContentDoesNotOverReadAdjacentHeapBytes() {
        byte[] backing = "HELLOWORLD_LEAKED_FROM_HEAP\0".getBytes(StandardCharsets.UTF_8);
        long contentBuf = MemoryUtil.nmemAlloc(backing.length);
        long sourceNameBuf = MemoryUtil.nmemAlloc(4L);
        ShadercIncludeResult struct = ShadercIncludeResult.calloc();
        assertNotEquals(0L, contentBuf);
        assertNotEquals(0L, sourceNameBuf);
        try {
            for (int i = 0; i < backing.length; i++) {
                MemoryUtil.memPutByte(contentBuf + i, backing[i]);
            }
            MemoryUtil.memPutByte(sourceNameBuf, (byte) 'a');
            MemoryUtil.memPutByte(sourceNameBuf + 1, (byte) 0);

            long structPtr = struct.address();
            MemoryUtil.memPutAddress(structPtr + ShadercIncludeResult.SOURCE_NAME, sourceNameBuf);
            ShadercIncludeResult.nsource_name_length(structPtr, 1L);
            MemoryUtil.memPutAddress(structPtr + ShadercIncludeResult.CONTENT, contentBuf);
            ShadercIncludeResult.ncontent_length(structPtr, 5L);

            ShaderSource.CachedIncludeSource cached = new ShaderSource.CachedIncludeSource(structPtr);
            String read = Shader2PipelineCoordinator.readCachedIncludeContent(cached);

            assertNotNull(read);
            assertEquals("HELLO", read);
            assertEquals(5, read.length());
        } finally {
            struct.free();
            MemoryUtil.nmemFree(sourceNameBuf);
            MemoryUtil.nmemFree(contentBuf);
        }
    }

    @Test
    void realCachedIncludeSourceRoundTripsExactUtf8Content() {
        String expected = "// OIT include UTF-8 check: π ≈ 3.14159\nvec4 sampleOit() { return vec4(0.5); }\n";
        ShaderSource.CachedIncludeSource cached =
            ShaderSource.CachedIncludeSource.create(Identifier.parse("minecraft:oit_sample.glsl"), expected);
        try {
            assertEquals(expected, Shader2PipelineCoordinator.readCachedIncludeContent(cached));
        } finally {
            cached.close();
        }
    }

    @Test
    void edgeCasesNullZeroNegativeOverflowAndNullContentPointer() {
        assertNull(Shader2PipelineCoordinator.readCachedIncludeContent(null));
        assertNull(Shader2PipelineCoordinator.readCachedIncludeContent(new ShaderSource.CachedIncludeSource(0L)));

        byte[] sentinel = "SHOULD_NOT_BE_READ\0".getBytes(StandardCharsets.UTF_8);
        long sentinelPtr = MemoryUtil.nmemAlloc(sentinel.length);
        ShadercIncludeResult struct = ShadercIncludeResult.calloc();
        try {
            for (int i = 0; i < sentinel.length; i++) {
                MemoryUtil.memPutByte(sentinelPtr + i, sentinel[i]);
            }
            long structPtr = struct.address();
            ShaderSource.CachedIncludeSource cached = new ShaderSource.CachedIncludeSource(structPtr);

            // len == 0 with null contentPtr -> ""
            MemoryUtil.memPutAddress(structPtr + ShadercIncludeResult.CONTENT, 0L);
            ShadercIncludeResult.ncontent_length(structPtr, 0L);
            assertEquals("", Shader2PipelineCoordinator.readCachedIncludeContent(cached));

            // len == 0 with non-null contentPtr -> "" (must not read sentinel)
            MemoryUtil.memPutAddress(structPtr + ShadercIncludeResult.CONTENT, sentinelPtr);
            ShadercIncludeResult.ncontent_length(structPtr, 0L);
            assertEquals("", Shader2PipelineCoordinator.readCachedIncludeContent(cached));

            // len < 0 -> ""
            ShadercIncludeResult.ncontent_length(structPtr, -5L);
            assertEquals("", Shader2PipelineCoordinator.readCachedIncludeContent(cached));

            // len > Integer.MAX_VALUE -> null
            ShadercIncludeResult.ncontent_length(structPtr, (long) Integer.MAX_VALUE + 1L);
            assertNull(Shader2PipelineCoordinator.readCachedIncludeContent(cached));

            // len > 0 with null contentPtr -> null
            MemoryUtil.memPutAddress(structPtr + ShadercIncludeResult.CONTENT, 0L);
            ShadercIncludeResult.ncontent_length(structPtr, 5L);
            assertNull(Shader2PipelineCoordinator.readCachedIncludeContent(cached));
        } finally {
            struct.free();
            MemoryUtil.nmemFree(sentinelPtr);
        }
    }
}
