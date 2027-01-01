package org.aurora.borealium.compat;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.llamalad7.mixinextras.MixinExtrasBootstrap;
import net.fabricmc.loader.impl.launch.knot.MixinServiceKnot;
import net.fabricmc.loader.impl.launch.knot.MixinServiceKnotBootstrap;
import org.aurora.borealium.testutil.TestFabricLauncher;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.launch.MixinBootstrap;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Child process of {@link DirectSwapchainPolydiumTransformTest}: the Mixin environment is global, so
 * each Polydium profile needs its own JVM. Applies the surviving Polydium mixins together with
 * Borealium's, lets the JVM verify the transformed classes, and writes them to a directory.
 *
 * <p>Arguments: Polydium JAR, output directory, Vulkan takeover, occlusion takeover.
 */
public final class PolydiumTransformMain {
    static final String[] TARGETS = {
            "com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder",
            "com.mojang.renderpearl.backend.vulkan.VulkanRenderPass",
            "com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline",
            "com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface",
            "com.mojang.renderpearl.backend.vulkan.VulkanDevice",
            "com.mojang.renderpearl.frontend.FrontendGpuSurface",
            "com.mojang.renderpearl.frontend.FrontendRenderPass",
            "com.mojang.blaze3d.platform.Window",
            "net.minecraft.client.Minecraft",
            "net.minecraft.client.Screenshot",
            "net.minecraft.client.renderer.GameRenderer",
            "net.minecraft.client.renderer.LevelRenderer",
            "net.minecraft.client.renderer.MappableRingBuffer",
            "net.minecraft.client.renderer.state.gui.GuiRenderState",
            "org.polyfrost.polydium.client.perf.FramePath",
            "org.polyfrost.polydium.client.perf.OcclusionDepth"
    };

    private static final Pattern DESCRIPTOR_TYPE = Pattern.compile("L([^;]+);");

    private static final String POLYDIUM_CONFIG = "polydium-active.mixins.json";

    private PolydiumTransformMain() {
    }

    public static void main(String[] args) throws Exception {
        Path jar = Path.of(args[0]);
        Path out = Path.of(args[1]);
        boolean vulkan = Boolean.parseBoolean(args[2]);
        boolean occlusion = Boolean.parseBoolean(args[3]);

        PolydiumCoexistPolicy.setStartupFlagsForTesting(PolydiumCoexistPolicy.StartupFlags.DEFAULTS);
        PolydiumCoexistPolicy.setNativeAvailableOverrideForTesting(true);
        PolydiumCoexistPolicy.setTakeoverOverrideForTesting(vulkan);
        PolydiumCoexistPolicy.setOcclusionTakeoverOverrideForTesting(occlusion);
        PolydiumCoexistPolicy.setModVersionOverrideForTesting(
                id -> "polydium".equals(id) ? Optional.of("1.5.3+26.3") : Optional.empty());
        BorealiumMixinPlugin.setModLoadedOverrideForTesting(
                Set.of("sodium", "polydium", "mixinsquared", BorealiumMixinPlugin.FABRIC_FLUIDS_MOD_ID)::contains);

        Path configDir = Files.createDirectories(out.resolve("config"));
        URLClassLoader loader = new URLClassLoader(
                new URL[] {jar.toUri().toURL(), configDir.toUri().toURL()},
                PolydiumTransformMain.class.getClassLoader());
        writePolydiumConfig(loader, configDir, cancelled(vulkan, occlusion));
        Thread.currentThread().setContextClassLoader(loader);

        new TestFabricLauncher(loader);
        System.setProperty("fabric.log.file", out.resolve("fabricloader.log").toString());
        System.setProperty("mixin.bootstrapService", MixinServiceKnotBootstrap.class.getName());
        System.setProperty("mixin.service", MixinServiceKnot.class.getName());
        MixinBootstrap.init();
        MixinExtrasBootstrap.init();
        Mixins.addConfiguration(POLYDIUM_CONFIG);
        for (String config : new String[] {"", ".cpuopt", ".t2", ".t3", ".t4", ".t5", ".t7", ".t8"}) {
            Mixins.addConfiguration("borealium" + config + ".mixins.json");
        }
        TestFabricLauncher.completeBootstrap();
        IMixinTransformer transformer =
                (IMixinTransformer) MixinEnvironment.getCurrentEnvironment().getActiveTransformer();

        Map<String, byte[]> transformed = new HashMap<>();
        for (String target : TARGETS) {
            byte[] bytes = transformer.transformClassBytes(
                    target, target, TestFabricLauncher.readClassBytes(loader, target));
            transformed.put(target, bytes);
            Files.write(out.resolve(target + ".class"), bytes);
        }

        // getDeclaredMethods() links the class, and linking runs the bytecode verifier.
        ClassLoader game = new GameLoader(loader, transformer, transformed);
        for (String target : TARGETS) {
            Class<?> type = Class.forName(target, false, game);
            if (type.getClassLoader() != game || type.getDeclaredMethods().length == 0) {
                throw new AssertionError("Not verified: " + target);
            }
        }
        Files.writeString(out.resolve("verified"), String.join("\n", TARGETS));
    }

    static Set<String> cancelled(boolean vulkan, boolean occlusion) {
        Set<String> cancelled = new HashSet<>(PolydiumCoexistPolicy.CANCELLED_SPIRV_CACHE_MIXINS);
        cancelled.addAll(PolydiumCoexistPolicy.CANCELLED_PARTICLE_EXTRACT_MIXINS);
        if (vulkan) {
            cancelled.addAll(PolydiumCoexistPolicy.CANCELLED_VULKAN_MIXINS);
        }
        if (occlusion) {
            cancelled.addAll(PolydiumCoexistPolicy.CANCELLED_OCCLUSION_MIXINS);
        }
        return cancelled;
    }

    /** Polydium's own config without its plugin, limited to uncancelled mixins on our targets. */
    private static void writePolydiumConfig(ClassLoader loader, Path dir, Set<String> cancelled) throws IOException {
        JsonObject config;
        try (InputStream in = loader.getResourceAsStream("mixins.polydium.json")) {
            config = JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
        }
        config.remove("plugin");
        String prefix = config.get("package").getAsString() + ".";
        Set<String> targets = Set.of(TARGETS);
        List<String> applied = new ArrayList<>();
        for (String list : new String[] {"mixins", "client"}) {
            if (!config.has(list)) {
                continue;
            }
            JsonArray kept = new JsonArray();
            for (JsonElement element : config.getAsJsonArray(list)) {
                String name = element.getAsString();
                // "Legacy" mixins only run on drivers without dynamic rendering.
                if (name.startsWith("client.perf.") && !name.contains("Legacy")
                        && !cancelled.contains(prefix + name)
                        && mixinTargets(loader, prefix + name).stream().anyMatch(targets::contains)
                        && !needsAnotherMod(loader, prefix + name)) {
                    kept.add(name);
                    applied.add(prefix + name);
                }
            }
            config.add(list, kept);
        }
        Files.writeString(dir.resolve(POLYDIUM_CONFIG), config.toString());
        Files.write(dir.resolve("applied.txt"), applied);
    }

    /** True if the mixin hooks another mod's mixin, or refers to a class that is not on the class path. */
    private static boolean needsAnotherMod(ClassLoader loader, String mixin) throws IOException {
        ClassReader reader = new ClassReader(TestFabricLauncher.readClassBytes(loader, mixin));
        char[] buffer = new char[reader.getMaxStringLength()];
        for (int i = 1; i < reader.getItemCount(); i++) {
            int offset = reader.getItem(i);
            if (offset == 0) {
                continue;
            }
            int tag = reader.readByte(offset - 1);
            if (tag == 7 && isMissing(loader, reader.readUTF8(offset, buffer))) {
                return true;
            }
            if (tag == 8 && reader.readUTF8(offset, buffer).startsWith("@MixinSquared:")) {
                return true;
            }
            if (tag == 12) {
                Matcher types = DESCRIPTOR_TYPE.matcher(reader.readUTF8(offset + 2, buffer));
                while (types.find()) {
                    if (isMissing(loader, types.group(1))) {
                        return true;
                    }
                }
            }
        }
        ClassNode node = new ClassNode();
        reader.accept(node, ClassReader.SKIP_CODE);
        return node.methods.stream().anyMatch(method -> method.visibleAnnotations != null
                && method.visibleAnnotations.stream().anyMatch(a -> String.valueOf(a.values).contains("@MixinSquared:")));
    }

    private static boolean isMissing(ClassLoader loader, String internalName) {
        return !internalName.startsWith("[") && loader.getResource(internalName + ".class") == null;
    }

    private static Set<String> mixinTargets(ClassLoader loader, String mixin) throws IOException {
        ClassNode node = new ClassNode();
        new ClassReader(TestFabricLauncher.readClassBytes(loader, mixin)).accept(node, ClassReader.SKIP_CODE);
        Set<String> targets = new HashSet<>();
        List<AnnotationNode> annotations = new ArrayList<>();
        if (node.invisibleAnnotations != null) annotations.addAll(node.invisibleAnnotations);
        if (node.visibleAnnotations != null) annotations.addAll(node.visibleAnnotations);
        for (AnnotationNode annotation : annotations) {
            if (!annotation.desc.endsWith("/Mixin;") || annotation.values == null) {
                continue;
            }
            for (int i = 1; i < annotation.values.size(); i += 2) {
                if (annotation.values.get(i) instanceof List<?> values) {
                    for (Object value : values) {
                        targets.add(value instanceof Type type ? type.getClassName() : String.valueOf(value).replace('/', '.'));
                    }
                }
            }
        }
        return targets;
    }

    /** Child-first for everything that may refer to a transformed class, so that all types agree. */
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
                    if (bytes == null && isGameClass(name)) {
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

        private static boolean isGameClass(String name) {
            return name.startsWith("com.mojang.") || name.startsWith("net.minecraft.") || name.startsWith("net.caffeinemc.")
                    || name.startsWith("org.polyfrost.") || name.startsWith("org.aurora.borealium.");
        }
    }
}
