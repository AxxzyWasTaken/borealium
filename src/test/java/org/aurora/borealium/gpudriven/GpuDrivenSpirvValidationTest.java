package org.aurora.borealium.gpudriven;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Validates both compute shaders ({@code gpu_driven_cull.comp} and {@code hiz_downsample.comp})
 * with {@code glslangValidator} + {@code spirv-val} targeting Vulkan 1.2, and guarantees that the
 * checked-in SPIR-V header {@code native/include/borealium_gpu_driven_spv.h} matches the freshly
 * compiled binary word-for-word.
 */
final class GpuDrivenSpirvValidationTest {

    private static final Path CULL_SHADER = Path.of("native/shaders/gpu_driven_cull.comp");
    private static final Path HIZ_SHADER = Path.of("native/shaders/hiz_downsample.comp");
    private static final Path EMBEDDED_HEADER = Path.of("native/include/borealium_gpu_driven_spv.h");
    private static final Path EMBEDDED_HIZ_HEADER = Path.of("native/include/borealium_hiz_spv.h");
    private static final Pattern HEX_WORD = Pattern.compile("0x([0-9a-fA-F]{8})u");
    private static final Pattern HIZ_DOWNSAMPLE_ARRAY = Pattern.compile(
            "k_borealium_hiz_downsample_spv\\[\\]\\s*=\\s*\\{(.*?)\\};", Pattern.DOTALL);

    @Test
    void shadersCompileValidateAndMatchEmbeddedHeader() throws Exception {
        assertTrue(Files.isRegularFile(CULL_SHADER), "gpu_driven_cull.comp must exist");
        assertTrue(Files.isRegularFile(HIZ_SHADER), "hiz_downsample.comp must exist");
        assertTrue(Files.isRegularFile(EMBEDDED_HEADER), "borealium_gpu_driven_spv.h must exist");

        Assumptions.assumeTrue(isToolAvailable("glslangValidator"), "glslangValidator not installed");
        Assumptions.assumeTrue(isToolAvailable("spirv-val"), "spirv-val not installed");

        Path tmpDir = Files.createTempDirectory("borealium-spv-test");
        try {
            Path cullSpv = tmpDir.resolve("gpu_driven_cull.spv");
            Path hizSpv = tmpDir.resolve("hiz_downsample.spv");

            runChecked("glslangValidator", "-V", "--target-env", "vulkan1.2",
                    CULL_SHADER.toString(), "-o", cullSpv.toString());
            runChecked("spirv-val", "--target-env", "vulkan1.2", cullSpv.toString());

            runChecked("glslangValidator", "-V", "--target-env", "vulkan1.2",
                    HIZ_SHADER.toString(), "-o", hizSpv.toString());
            runChecked("spirv-val", "--target-env", "vulkan1.2", hizSpv.toString());

            byte[] compiledBytes = Files.readAllBytes(cullSpv);
            assertEquals(0, compiledBytes.length % 4, "SPIR-V byte size must be a multiple of 4");
            int wordCount = compiledBytes.length / 4;
            ByteBuffer bb = ByteBuffer.wrap(compiledBytes).order(ByteOrder.LITTLE_ENDIAN);
            int[] compiledWords = new int[wordCount];
            for (int i = 0; i < wordCount; i++) {
                compiledWords[i] = bb.getInt();
            }

            // Parse words from native/include/borealium_gpu_driven_spv.h
            String headerSrc = Files.readString(EMBEDDED_HEADER);
            Matcher m = HEX_WORD.matcher(headerSrc);
            List<Integer> headerWords = new ArrayList<>(wordCount);
            while (m.find()) {
                headerWords.add((int) Long.parseLong(m.group(1), 16));
            }
            assertEquals(wordCount, headerWords.size(),
                    "Embedded SPIR-V word count must match freshly compiled gpu_driven_cull.comp");
            for (int i = 0; i < wordCount; i++) {
                assertEquals(compiledWords[i], headerWords.get(i).intValue(),
                        "SPIR-V mismatch at word " + i + "; regenerate native/include/borealium_gpu_driven_spv.h");
            }

            // Also verify k_borealium_hiz_downsample_spv matches freshly compiled hiz_downsample.comp
            assertTrue(Files.isRegularFile(EMBEDDED_HIZ_HEADER), "borealium_hiz_spv.h must exist");
            byte[] hizBytes = Files.readAllBytes(hizSpv);
            assertEquals(0, hizBytes.length % 4, "Hi-Z SPIR-V byte size must be a multiple of 4");
            int hizWordCount = hizBytes.length / 4;
            ByteBuffer hbb = ByteBuffer.wrap(hizBytes).order(ByteOrder.LITTLE_ENDIAN);
            int[] compiledHizWords = new int[hizWordCount];
            for (int i = 0; i < hizWordCount; i++) {
                compiledHizWords[i] = hbb.getInt();
            }
            String hizHeaderSrc = Files.readString(EMBEDDED_HIZ_HEADER);
            Matcher arrMatcher = HIZ_DOWNSAMPLE_ARRAY.matcher(hizHeaderSrc);
            assertTrue(arrMatcher.find(), "k_borealium_hiz_downsample_spv array missing in borealium_hiz_spv.h");
            Matcher hm = HEX_WORD.matcher(arrMatcher.group(1));
            List<Integer> hizHeaderWords = new ArrayList<>(hizWordCount);
            while (hm.find()) {
                hizHeaderWords.add((int) Long.parseLong(hm.group(1), 16));
            }
            assertEquals(hizWordCount, hizHeaderWords.size(),
                    "Embedded Hi-Z downsample SPIR-V word count must match freshly compiled hiz_downsample.comp");
            for (int i = 0; i < hizWordCount; i++) {
                assertEquals(compiledHizWords[i], hizHeaderWords.get(i).intValue(),
                        "Hi-Z SPIR-V mismatch at word " + i + "; regenerate k_borealium_hiz_downsample_spv");
            }
        } finally {
            try (var walk = Files.walk(tmpDir)) {
                walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                    }
                });
            }
        }
    }

    private static boolean isToolAvailable(String tool) {
        try {
            Process p = new ProcessBuilder("which", tool).redirectErrorStream(true).start();
            return p.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static void runChecked(String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        int rc = p.waitFor();
        assertEquals(0, rc, String.join(" ", cmd) + " failed (rc=" + rc + "):\n" + out);
    }
}
