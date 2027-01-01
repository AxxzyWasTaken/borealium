package org.aurora.borealium.compat;

import com.llamalad7.mixinextras.MixinExtrasBootstrap;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.api.device.GpuDevice;
import net.fabricmc.loader.impl.launch.knot.MixinServiceKnot;
import net.fabricmc.loader.impl.launch.knot.MixinServiceKnotBootstrap;
import org.aurora.borealium.testutil.TestFabricLauncher;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.launch.MixinBootstrap;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Isolated JVM child runner for {@link MappableRingBufferCoexistenceTransformTest}.
 *
 * <p>Transforms the real Minecraft {@code net.minecraft.client.renderer.MappableRingBuffer} with
 * Borealium's {@code MappableRingBufferVk2Mixin} plus optional Polydium 1.5.3, Gnetum 4.8.0, or
 * synthetic priority-2000/3000 ring-widening mixins, then actually instantiates and executes the
 * transformed {@code MappableRingBuffer} (and Polydium's real {@code UniformRing.write} +
 * {@code PersistentRingBuffers.persistentData} when Polydium is active) for 30+ rotations and
 * {@code close()}.</p>
 *
 * <p>Arguments: mode, outputDir, polydiumJarOrDash, gnetumJarOrDash.</p>
 */
public final class MappableRingBufferTransformMain {
    private static final String TARGET = "net.minecraft.client.renderer.MappableRingBuffer";

    private MappableRingBufferTransformMain() {
    }

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        Path out = Path.of(args[1]);
        Path polydiumJar = "-".equals(args[2]) ? null : Path.of(args[2]);
        Path gnetumJar = "-".equals(args[3]) ? null : Path.of(args[3]);

        PolydiumCoexistPolicy.setStartupFlagsForTesting(PolydiumCoexistPolicy.StartupFlags.DEFAULTS);
        PolydiumCoexistPolicy.setNativeAvailableOverrideForTesting(true);
        PolydiumCoexistPolicy.setTakeoverOverrideForTesting(true);
        PolydiumCoexistPolicy.setOcclusionTakeoverOverrideForTesting(false);
        PolydiumCoexistPolicy.setModVersionOverrideForTesting(
                id -> "polydium".equals(id) ? Optional.of("1.5.3+26.3") : Optional.empty());
        BorealiumMixinPlugin.setModLoadedOverrideForTesting(
                Set.of("sodium", "polydium", "mixinsquared", "gnetum")::contains);

        Path configDir = Files.createDirectories(out.resolve("config"));
        List<URL> urls = new ArrayList<>();
        if (polydiumJar != null) {
            urls.add(polydiumJar.toUri().toURL());
            extractNestedJars(polydiumJar, out.resolve("jij-polydium"), urls);
        }
        if (gnetumJar != null) {
            urls.add(gnetumJar.toUri().toURL());
            extractNestedJars(gnetumJar, out.resolve("jij-gnetum"), urls);
        }
        urls.add(configDir.toUri().toURL());
        URLClassLoader loader = new URLClassLoader(
                urls.toArray(URL[]::new),
                MappableRingBufferTransformMain.class.getClassLoader());
        Thread.currentThread().setContextClassLoader(loader);

        // Minimal Mixin configs for each scenario.
        writeJson(configDir.resolve("test-borealium-ring.mixins.json"), """
                {
                  "required": true,
                  "minVersion": "0.8",
                  "package": "org.aurora.borealium.mixin",
                  "compatibilityLevel": "JAVA_25",
                  "client": ["p2vk.MappableRingBufferVk2Mixin"],
                  "injectors": {"defaultRequire": 1},
                  "mixinextras": {"minVersion": "0.5.0"}
                }
                """);

        if (polydiumJar != null) {
            writeJson(configDir.resolve("test-polydium-ring.mixins.json"), """
                    {
                      "required": true,
                      "minVersion": "0.8",
                      "package": "org.polyfrost.polydium.mixin",
                      "compatibilityLevel": "JAVA_25",
                      "mixins": ["client.perf.vulkan.MixinMappableRingBufferPersistentMap"],
                      "injectors": {"defaultRequire": 0}
                    }
                    """);
        }
        if (gnetumJar != null) {
            writeJson(configDir.resolve("test-gnetum-ring.mixins.json"), """
                    {
                      "required": true,
                      "minVersion": "0.8",
                      "package": "me.decce.gnetum.mixins",
                      "compatibilityLevel": "JAVA_17",
                      "client": ["MappableRingBufferMixin"],
                      "injectors": {"defaultRequire": 0}
                    }
                    """);
        }
        if ("synthetic_early".equals(mode)) {
            writeJson(configDir.resolve("test-synthetic-early.mixins.json"), """
                    {
                      "required": true,
                      "minVersion": "0.8",
                      "package": "org.aurora.borealium.compat",
                      "compatibilityLevel": "JAVA_25",
                      "client": ["SyntheticGnetumEarlyRingMixin"],
                      "injectors": {"defaultRequire": 0},
                      "mixinextras": {"minVersion": "0.5.0"}
                    }
                    """);
        }
        if ("synthetic_late".equals(mode)) {
            writeJson(configDir.resolve("test-synthetic-late.mixins.json"), """
                    {
                      "required": true,
                      "minVersion": "0.8",
                      "package": "org.aurora.borealium.compat",
                      "compatibilityLevel": "JAVA_25",
                      "client": ["SyntheticLateAdditiveRingMixin"],
                      "injectors": {"defaultRequire": 0},
                      "mixinextras": {"minVersion": "0.5.0"}
                    }
                    """);
        }

        new TestFabricLauncher(loader);
        System.setProperty("fabric.log.file", out.resolve("fabricloader.log").toString());
        System.setProperty("mixin.bootstrapService", MixinServiceKnotBootstrap.class.getName());
        System.setProperty("mixin.service", MixinServiceKnot.class.getName());
        MixinBootstrap.init();
        MixinExtrasBootstrap.init();

        if (polydiumJar != null) {
            Mixins.addConfiguration("test-polydium-ring.mixins.json");
        }
        if (gnetumJar != null) {
            Mixins.addConfiguration("test-gnetum-ring.mixins.json");
        }
        if ("synthetic_early".equals(mode)) {
            Mixins.addConfiguration("test-synthetic-early.mixins.json");
        }
        if ("synthetic_late".equals(mode)) {
            Mixins.addConfiguration("test-synthetic-late.mixins.json");
        }
        Mixins.addConfiguration("test-borealium-ring.mixins.json");
        TestFabricLauncher.completeBootstrap();

        IMixinTransformer transformer =
                (IMixinTransformer) MixinEnvironment.getCurrentEnvironment().getActiveTransformer();
        byte[] transformedBytes = transformer.transformClassBytes(
                TARGET, TARGET, TestFabricLauncher.readClassBytes(loader, TARGET));
        if (polydiumJar != null) {
            transformedBytes = applyPolydiumAccessWidener(transformedBytes);
        }
        Files.write(out.resolve(TARGET + ".class"), transformedBytes);

        Map<String, byte[]> transformed = new HashMap<>();
        transformed.put(TARGET, transformedBytes);
        GameLoader game = new GameLoader(loader, transformer, transformed);

        // Wire a lightweight stub GpuDevice into RenderSystem inside GameLoader.
        AtomicInteger createdBuffers = new AtomicInteger();
        AtomicInteger closedBuffers = new AtomicInteger();
        AtomicInteger createdFences = new AtomicInteger();
        AtomicInteger closedFences = new AtomicInteger();
        GpuDevice stubDevice = createStubDevice(createdBuffers, closedBuffers, createdFences, closedFences);

        Class<?> renderSystemClass = Class.forName("com.mojang.blaze3d.systems.RenderSystem", true, game);
        Field deviceField = renderSystemClass.getDeclaredField("DEVICE");
        deviceField.setAccessible(true);
        deviceField.set(null, stubDevice);

        Class<?> ringClass = Class.forName(TARGET, true, game);
        if (ringClass.getClassLoader() != game) {
            throw new AssertionError("MappableRingBuffer not loaded by GameLoader");
        }

        Field buffersField = ringClass.getDeclaredField("buffers");
        Field fencesField = ringClass.getDeclaredField("fences");
        Field currentField = ringClass.getDeclaredField("current");
        buffersField.setAccessible(true);
        fencesField.setAccessible(true);
        currentField.setAccessible(true);
        Constructor<?> ctor = ringClass.getConstructor(Supplier.class, int.class, int.class);
        Method rotateMethod = ringClass.getMethod("rotate");
        Method currentBufferMethod = ringClass.getMethod("currentBuffer");
        Method closeMethod = ringClass.getMethod("close");

        Method uniformRingWrite = null;
        Method persistentDataMethod = null;
        if (polydiumJar != null) {
            Class<?> uniformRingClass = Class.forName("org.polyfrost.polydium.client.perf.UniformRing", true, game);
            uniformRingWrite = uniformRingClass.getMethod("write", ringClass, ByteBuffer.class);
            Class<?> persistentRingBuffersClass =
                    Class.forName("org.polyfrost.polydium.client.perf.PersistentRingBuffers", true, game);
            persistentDataMethod = persistentRingBuffersClass.getMethod("persistentData", ringClass, GpuBuffer.class);
        }

        int expectedSlots = switch (mode) {
            case "standalone", "polydium_only" -> 4;
            case "synthetic_early", "polydium_gnetum" -> 9;
            case "synthetic_late" -> 10;
            default -> throw new IllegalArgumentException("Unknown mode: " + mode);
        };

        Object ring = ctor.newInstance((Supplier<String>) () -> "TestRing", GpuBuffer.USAGE_MAP_WRITE, 256);
        GpuBuffer[] buffers = (GpuBuffer[]) buffersField.get(ring);
        GpuFence[] fences = (GpuFence[]) fencesField.get(ring);
        assertEqual(expectedSlots, buffers.length, mode + ": buffers.length");
        assertEqual(expectedSlots, fences.length, mode + ": fences.length");
        assertEqual(expectedSlots, createdBuffers.get(), mode + ": createdBuffers");

        ByteBuffer payload = ByteBuffer.allocate(64);
        for (int i = 0; i < 64; i++) {
            payload.put((byte) i);
        }
        payload.flip();

        if ("standalone".equals(mode)) {
            verifyRotations(ring, rotateMethod, currentBufferMethod, currentField, uniformRingWrite,
                    persistentDataMethod, payload, 4, 30, mode);
        } else if ("polydium_only".equals(mode)) {
            verifyRotations(ring, rotateMethod, currentBufferMethod, currentField, uniformRingWrite,
                    persistentDataMethod, payload, 4, 30, mode);
        } else if ("synthetic_early".equals(mode)) {
            // Mode 2 (+6 -> 9), Mode 1 (+3 -> 6), Mode 0 (+0 -> clamped to min 4)
            System.setProperty("borealium.test.syntheticRingRotateMode", "2");
            verifyRotations(ring, rotateMethod, currentBufferMethod, currentField, null, null, payload, 9, 30,
                    mode + "[cached=9]");
            System.setProperty("borealium.test.syntheticRingRotateMode", "1");
            verifyRotations(ring, rotateMethod, currentBufferMethod, currentField, null, null, payload, 6, 30,
                    mode + "[uncached=6]");
            System.setProperty("borealium.test.syntheticRingRotateMode", "0");
            verifyRotations(ring, rotateMethod, currentBufferMethod, currentField, null, null, payload, 4, 30,
                    mode + "[disabled=4]");
        } else if ("synthetic_late".equals(mode)) {
            // Borealium returns 4, late priority-3000 mod adds +6 (10), +3 (7), +0 (4)
            System.setProperty("borealium.test.syntheticRingRotateMode", "2");
            verifyRotations(ring, rotateMethod, currentBufferMethod, currentField, null, null, payload, 10, 30,
                    mode + "[cached=10]");
            System.setProperty("borealium.test.syntheticRingRotateMode", "1");
            verifyRotations(ring, rotateMethod, currentBufferMethod, currentField, null, null, payload, 7, 30,
                    mode + "[uncached=7]");
            System.setProperty("borealium.test.syntheticRingRotateMode", "0");
            verifyRotations(ring, rotateMethod, currentBufferMethod, currentField, null, null, payload, 4, 30,
                    mode + "[disabled=4]");
        } else if ("polydium_gnetum".equals(mode)) {
            // Exercise REAL Gnetum 4.8.0 config states + REAL Polydium 1.5.3 UniformRing.write()!
            configureGnetum(game, true, true);
            verifyRotations(ring, rotateMethod, currentBufferMethod, currentField, uniformRingWrite,
                    persistentDataMethod, payload, 9, 30, mode + "[gnetum_enabled_cached=9]");

            configureGnetum(game, true, false);
            verifyRotations(ring, rotateMethod, currentBufferMethod, currentField, uniformRingWrite,
                    persistentDataMethod, payload, 6, 30, mode + "[gnetum_enabled_uncached=6]");

            configureGnetum(game, false, true);
            verifyRotations(ring, rotateMethod, currentBufferMethod, currentField, uniformRingWrite,
                    persistentDataMethod, payload, 4, 30, mode + "[gnetum_disabled=4]");
        }

        // Verify close() closes every allocated buffer without ArrayIndexOutOfBoundsException.
        closeMethod.invoke(ring);
        assertEqual(expectedSlots, closedBuffers.get(), mode + ": closedBuffers after close()");
        if (createdFences.get() <= 0 || closedFences.get() != createdFences.get()) {
            throw new AssertionError(mode + ": fence leak created=" + createdFences.get()
                    + " closed=" + closedFences.get());
        }

        Files.writeString(out.resolve("ok.txt"),
                "mode=" + mode + " slots=" + expectedSlots + " closed=" + closedBuffers.get());
    }

    private static void verifyRotations(
            Object ring,
            Method rotateMethod,
            Method currentBufferMethod,
            Field currentField,
            Method uniformRingWrite,
            Method persistentDataMethod,
            ByteBuffer payload,
            int expectedPeriod,
            int iterations,
            String label) throws Exception {
        // Reset current to 0 between sub-phases for deterministic period checking.
        currentField.setInt(ring, 0);
        for (int step = 1; step <= iterations; step++) {
            int expectedIndex = step % expectedPeriod;
            if (uniformRingWrite != null) {
                payload.rewind();
                Object written = uniformRingWrite.invoke(null, ring, payload);
                if (written == null) {
                    throw new AssertionError(label + ": UniformRing.write returned null at step " + step);
                }
                int actualIndex = currentField.getInt(ring);
                assertEqual(expectedIndex, actualIndex, label + " step " + step + " current");
                // Also exercise Polydium's MixinMappableRingBufferPersistentMap directly.
                Object persistentBuf = persistentDataMethod.invoke(null, ring, written);
                if (persistentBuf == null) {
                    throw new AssertionError(label + ": persistentData returned null at step " + step);
                }
            } else {
                rotateMethod.invoke(ring);
                int actualIndex = currentField.getInt(ring);
                assertEqual(expectedIndex, actualIndex, label + " step " + step + " current");
                Object buf = currentBufferMethod.invoke(ring);
                if (buf == null) {
                    throw new AssertionError(label + ": currentBuffer returned null at step " + step);
                }
            }
        }
    }

    private static void configureGnetum(ClassLoader game, boolean enabled, boolean debugOverlayCached) throws Exception {
        Class<?> gnetumClass = Class.forName("me.decce.gnetum.Gnetum", true, game);
        Class<?> configClass = Class.forName("me.decce.gnetum.GnetumConfig", true, game);
        Class<?> elemClass = Class.forName("me.decce.gnetum.CachedElement", true, game);
        Class<?> twoStateClass = Class.forName("me.decce.gnetum.util.TwoStateBoolean", true, game);
        Class<?> triStateClass = Class.forName("me.decce.gnetum.util.TriStateBoolean", true, game);
        Class<?> anyBoolClass = Class.forName("me.decce.gnetum.util.AnyBooleanValue", true, game);

        Object valOn = Enum.valueOf(anyBoolClass.asSubclass(Enum.class), "ON");
        Object valOff = Enum.valueOf(anyBoolClass.asSubclass(Enum.class), "OFF");

        Object cfg = configClass.getConstructor().newInstance();
        Object twoState = twoStateClass.getConstructor(anyBoolClass).newInstance(enabled ? valOn : valOff);
        configClass.getField("enabled").set(cfg, twoState);

        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) configClass.getField("map").get(cfg);
        Object debugState = triStateClass.getConstructor(anyBoolClass)
                .newInstance(debugOverlayCached ? valOn : valOff);
        Object debugElem = elemClass.getConstructor(String.class, triStateClass)
                .newInstance("debug_overlay", debugState);
        map.put("debug_overlay", debugElem);

        gnetumClass.getField("config").set(null, cfg);
    }

    private static GpuDevice createStubDevice(
            AtomicInteger createdBuffers,
            AtomicInteger closedBuffers,
            AtomicInteger createdFences,
            AtomicInteger closedFences) {
        CommandEncoder encoder = (CommandEncoder) Proxy.newProxyInstance(
                MappableRingBufferTransformMain.class.getClassLoader(),
                new Class<?>[] {CommandEncoder.class},
                (proxy, method, args) -> {
                    if ("createFence".equals(method.getName())) {
                        createdFences.incrementAndGet();
                        boolean[] closed = {false};
                        return Proxy.newProxyInstance(
                                MappableRingBufferTransformMain.class.getClassLoader(),
                                new Class<?>[] {GpuFence.class},
                                (fp, fm, fa) -> switch (fm.getName()) {
                                    case "awaitCompletion" -> true;
                                    case "close" -> {
                                        if (!closed[0]) {
                                            closed[0] = true;
                                            closedFences.incrementAndGet();
                                        }
                                        yield null;
                                    }
                                    case "toString" -> "StubGpuFence";
                                    default -> null;
                                });
                    }
                    return null;
                });

        return (GpuDevice) Proxy.newProxyInstance(
                MappableRingBufferTransformMain.class.getClassLoader(),
                new Class<?>[] {GpuDevice.class},
                (proxy, method, args) -> {
                    if ("createCommandEncoder".equals(method.getName())) {
                        return encoder;
                    }
                    if ("createBuffer".equals(method.getName())) {
                        int usage = (Integer) args[1];
                        long size = (Long) args[2];
                        createdBuffers.incrementAndGet();
                        ByteBuffer backing = ByteBuffer.allocate((int) size);
                        boolean[] closed = {false};
                        return Proxy.newProxyInstance(
                                MappableRingBufferTransformMain.class.getClassLoader(),
                                new Class<?>[] {GpuBuffer.class},
                                (bp, bm, ba) -> switch (bm.getName()) {
                                    case "size" -> size;
                                    case "usage" -> usage;
                                    case "isClosed" -> closed[0];
                                    case "close" -> {
                                        if (!closed[0]) {
                                            closed[0] = true;
                                            closedBuffers.incrementAndGet();
                                        }
                                        yield null;
                                    }
                                    case "map" -> new GpuBufferSlice.MappedView(
                                            new GpuBufferSlice((GpuBuffer) bp, 0L, size),
                                            backing.duplicate(),
                                            () -> {});
                                    case "slice" -> {
                                        long offset = ba != null && ba.length == 2 ? (Long) ba[0] : 0L;
                                        long length = ba != null && ba.length == 2 ? (Long) ba[1] : size;
                                        yield new GpuBufferSlice((GpuBuffer) bp, offset, length);
                                    }
                                    case "toString" -> "StubGpuBuffer";
                                    default -> null;
                                });
                    }
                    return null;
                });
    }

    /** Mirrors Polydium's access widener exposing MappableRingBuffer.fences and .current to UniformRing. */
    private static byte[] applyPolydiumAccessWidener(byte[] classBytes) {
        ClassReader reader = new ClassReader(classBytes);
        ClassWriter writer = new ClassWriter(reader, 0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
                if ("fences".equals(name) || "current".equals(name)) {
                    access = (access & ~(Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED)) | Opcodes.ACC_PUBLIC;
                }
                return super.visitField(access, name, descriptor, signature, value);
            }
        }, 0);
        return writer.toByteArray();
    }

    private static void extractNestedJars(Path jarPath, Path destDir, List<URL> urls) throws IOException {
        try (ZipFile zip = new ZipFile(jarPath.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!entry.isDirectory() && name.startsWith("META-INF/jars/") && name.endsWith(".jar")) {
                    Files.createDirectories(destDir);
                    Path extracted = destDir.resolve(Path.of(name).getFileName().toString());
                    try (var in = zip.getInputStream(entry)) {
                        Files.write(extracted, in.readAllBytes());
                    }
                    urls.add(extracted.toUri().toURL());
                }
            }
        }
    }

    private static void writeJson(Path path, String content) throws IOException {
        Files.writeString(path, content);
    }

    private static void assertEqual(int expected, int actual, String message) {
        if (expected != actual) {
            throw new AssertionError(message + ": expected=" + expected + " actual=" + actual);
        }
    }

    private static final class GameLoader extends ClassLoader {
        private final IMixinTransformer transformer;
        private final Map<String, byte[]> transformed;

        GameLoader(ClassLoader parent, IMixinTransformer transformer, Map<String, byte[]> transformed) {
            super(parent);
            this.transformer = transformer;
            this.transformed = transformed;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded != null) {
                    return loaded;
                }
                byte[] bytes = transformed.get(name);
                try {
                    if (bytes == null && isIsolatedClass(name)) {
                        bytes = TestFabricLauncher.readClassBytes(getParent(), name);
                    } else if (bytes == null && name.startsWith("org.spongepowered.asm.synthetic.")) {
                        bytes = transformer.transformClassBytes(name, name, null);
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                return bytes == null ? super.loadClass(name, resolve) : defineClass(name, bytes, 0, bytes.length);
            }
        }

        private static boolean isIsolatedClass(String name) {
            return name.startsWith("org.polyfrost.")
                    || name.startsWith("me.decce.gnetum.");
        }
    }
}
