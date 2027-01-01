package org.aurora.borealium.compat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Real Sponge Mixin + MixinExtras transformation and runtime execution tests for
 * {@code MappableRingBufferVk2Mixin}:
 * <ul>
 *   <li>Standalone: widens 3 -> 4 slots, rotates 30 times modulo 4, closes all 4 slots.</li>
 *   <li>Priority-2000 additive mixin (mirroring Gnetum 4.8.0, wrapping innermost): preserves 9-slot
 *       allocation untouched and rotates safely across cached (9), uncached (6), and disabled (4)
 *       modes for 30 iterations each without {@code ArrayIndexOutOfBoundsException}.</li>
 *   <li>Priority-500 additive mixin (wrapping outermost around Borealium's default priority 1000):
 *       produces consistent 10-slot allocation/close and <= 10-slot rotation without feeding
 *       {@code buffers.length} into downstream {@code +6} offsets.</li>
 *   <li>Real Polydium 1.5.3 ({@code MixinMappableRingBufferPersistentMap} + {@code UniformRing.write})
 *       both alone (4 slots) and together with real Gnetum 4.8.0 ({@code MappableRingBufferMixin},
 *       9 slots) executing 30+ {@code UniformRing.write()} rotations across every Gnetum mode.</li>
 * </ul>
 */
final class MappableRingBufferCoexistenceTransformTest {
    private static final Path POLYDIUM_JAR = Path.of(System.getProperty(
            "borealium.polydiumRefJar",
            "/tmp/borealium-ref/polydium-1.5.3+26.3.jar"));

    private static final Path GNETUM_JAR = Path.of(System.getProperty(
            "borealium.gnetumRefJar",
            "/home/gast/aurora/scratch/mod-refs/Gnetum-4.8.0+26.3-fabric.jar"));

    @TempDir
    Path tempDir;

    @Test
    void standaloneWidensToFourSlotsAndRotatesCleanly() throws Exception {
        String out = runMode("standalone", null, null);
        assertTrue(out.contains("slots=4 closed=4"), out);
    }

    @Test
    void syntheticPriority2000AdditiveMixinPreservesNineSlotsAcrossAllRotateModes() throws Exception {
        String out = runMode("synthetic_early", null, null);
        assertTrue(out.contains("slots=9 closed=9"), out);
    }

    @Test
    void syntheticPriority500OutermostAdditiveMixinNeverOverflowsBuffersLength() throws Exception {
        String out = runMode("synthetic_late", null, null);
        assertTrue(out.contains("slots=10 closed=10"), out);
    }

    @Test
    void realPolydiumUniformRingAndPersistentMapRotateCleanly() throws Exception {
        assumeTrue(Files.isRegularFile(POLYDIUM_JAR), "Polydium 1.5.3 reference JAR not present");
        String out = runMode("polydium_only", POLYDIUM_JAR, null);
        assertTrue(out.contains("slots=4 closed=4"), out);
    }

    @Test
    void realPolydiumPlusRealGnetumRotateCleanlyWithoutIndexOutOfBounds() throws Exception {
        assumeTrue(Files.isRegularFile(POLYDIUM_JAR), "Polydium 1.5.3 reference JAR not present");
        assumeTrue(Files.isRegularFile(GNETUM_JAR), "Gnetum 4.8.0 reference JAR not present");
        String out = runMode("polydium_gnetum", POLYDIUM_JAR, GNETUM_JAR);
        assertTrue(out.contains("slots=9 closed=9"), out);
    }

    private String runMode(String mode, Path polydiumJar, Path gnetumJar) throws IOException, InterruptedException {
        Path work = Files.createDirectories(tempDir.resolve(mode));
        Path log = work.resolve("child.log");
        Process child = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx1g",
                "-cp", System.getProperty("java.class.path"),
                MappableRingBufferTransformMain.class.getName(),
                mode,
                work.toString(),
                polydiumJar != null ? polydiumJar.toString() : "-",
                gnetumJar != null ? gnetumJar.toString() : "-")
                .directory(work.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();
        try {
            assertTrue(child.waitFor(120, TimeUnit.SECONDS), "child process timed out for mode " + mode);
        } finally {
            child.destroyForcibly();
        }
        String logText = Files.readString(log);
        assertEquals(0, child.exitValue(), "mode=" + mode + " failed:\n" + logText);
        assertFalse(logText.contains("Mixin apply") && logText.contains("failed"), logText);
        Path ok = work.resolve("ok.txt");
        assertTrue(Files.exists(ok), "missing ok.txt for mode=" + mode + "\n" + logText);
        return Files.readString(ok);
    }
}
