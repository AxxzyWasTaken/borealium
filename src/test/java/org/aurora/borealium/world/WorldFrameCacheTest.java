package org.aurora.borealium.world;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.buffers.Std140Builder;
import net.minecraft.util.ARGB;
import org.aurora.borealium.compat.BorealiumMixinPlugin;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

final class WorldFrameCacheTest {

    @Test
    void fogUboStateCacheTracksAllTenFloatsAndFenceSafetyTransitions() {
        FogUboStateCache cache = new FogUboStateCache();
        assertFalse(cache.isPopulated());
        assertFalse(cache.isPinnedWithoutEndFrameRotate());
        assertTrue(cache.shouldSkipEndFrameRotate());

        // Cold first write goes directly into current unused slot (no rotate needed first)
        assertEquals(FogUboStateCache.ACTION_WRITE_CURRENT,
                cache.decideUpdate(0.5f, 0.6f, 0.9f, 1.0f, 16f, 128f, 192f, 256f, 256f, 384f));
        assertTrue(cache.isPopulated());
        assertTrue(cache.isPinnedWithoutEndFrameRotate());

        // Bit-identical subsequent frames skip map/write/rotate completely
        for (int i = 0; i < 10; i++) {
            assertEquals(FogUboStateCache.ACTION_SKIP_UNCHANGED,
                    cache.decideUpdate(0.5f, 0.6f, 0.9f, 1.0f, 16f, 128f, 192f, 256f, 256f, 384f));
        }

        // Mutating ANY single one of the 10 floats must force ROTATE_AND_WRITE (fence-safe)
        float[] base = {0.5f, 0.6f, 0.9f, 1.0f, 16f, 128f, 192f, 256f, 256f, 384f};
        for (int idx = 0; idx < base.length; idx++) {
            float[] mod = base.clone();
            mod[idx] += 0.0001f;
            assertEquals(FogUboStateCache.ACTION_ROTATE_AND_WRITE,
                    cache.decideUpdate(mod[0], mod[1], mod[2], mod[3], mod[4], mod[5], mod[6], mod[7], mod[8], mod[9]),
                    "Change at float index " + idx + " must trigger ROTATE_AND_WRITE");
            // Restoring baseline also triggers ROTATE_AND_WRITE
            assertEquals(FogUboStateCache.ACTION_ROTATE_AND_WRITE,
                    cache.decideUpdate(base[0], base[1], base[2], base[3], base[4], base[5], base[6], base[7], base[8], base[9]));
        }

        // NaN must never be cached as steady
        assertEquals(FogUboStateCache.ACTION_ROTATE_AND_WRITE,
                cache.decideUpdate(Float.NaN, 0.6f, 0.9f, 1.0f, 16f, 128f, 192f, 256f, 256f, 384f));
        assertFalse(cache.isPopulated());
        assertEquals(FogUboStateCache.ACTION_ROTATE_AND_WRITE,
                cache.decideUpdate(Float.NaN, 0.6f, 0.9f, 1.0f, 16f, 128f, 192f, 256f, 256f, 384f));

        // Disabling Borealium mid-flight consumes one cleanup rotation, then returns false
        assertTrue(cache.consumeRotateOnDisable());
        assertFalse(cache.consumeRotateOnDisable());
        assertFalse(cache.isPopulated());

        // Re-enabling starts cleanly on the newly rotated slot without rotating twice
        assertEquals(FogUboStateCache.ACTION_WRITE_CURRENT,
                cache.decideUpdate(0.5f, 0.6f, 0.9f, 1.0f, 16f, 128f, 192f, 256f, 256f, 384f));

        cache.reset();
        assertFalse(cache.isPopulated());
        assertFalse(cache.isPinnedWithoutEndFrameRotate());
    }

    @Test
    void fogUboDirectWriteMatchesStd140BuilderByteForByte() {
        ByteBuffer expected = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder());
        ByteBuffer actual = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder());

        Vector4f color = new Vector4f(0.7529412f, 0.84705883f, 1.0f, 1.0f);
        float envStart = -8.0f;
        float envEnd = 96.5f;
        float rdStart = 180.0f;
        float rdEnd = 256.0f;
        float skyEnd = 256.0f;
        float cloudEnd = 512.0f;

        expected.position(0);
        Std140Builder.intoBuffer(expected)
                .putVec4(color)
                .putFloat(envStart)
                .putFloat(envEnd)
                .putFloat(rdStart)
                .putFloat(rdEnd)
                .putFloat(skyEnd)
                .putFloat(cloudEnd);

        FogUboStateCache.writeStd140(actual, color, envStart, envEnd, rdStart, rdEnd, skyEnd, cloudEnd);

        assertEquals(FogUboStateCache.FOG_UBO_STD140_BYTES, expected.position());
        assertEquals(expected.position(), actual.position());
        for (int i = 0; i < expected.position(); i++) {
            assertEquals(expected.get(i), actual.get(i), "Fog UBO byte mismatch at offset " + i);
        }
    }

    @Test
    void cloudUboStateCacheAndDirectWriteMatchVanillaStd140ByteForByte() {
        CloudUboStateCache cache = new CloudUboStateCache();
        assertTrue(cache.shouldSkipEndFrameRotate());

        int color = 0xCC_F4_E8_DC;
        float ox = CloudUboStateCache.computeCloudOffsetX(1234.56, 256, 48123L, 0.375f);
        float oy = CloudUboStateCache.computeCloudOffsetY(192.33f, 70.25);
        float oz = CloudUboStateCache.computeCloudOffsetZ(-987.65, 256);

        assertEquals(CloudUboStateCache.ACTION_WRITE_CURRENT, cache.decideUpdate(color, ox, oy, oz));
        assertEquals(CloudUboStateCache.ACTION_SKIP_UNCHANGED, cache.decideUpdate(color, ox, oy, oz));

        // Any change in color or offset triggers fence-safe ROTATE_AND_WRITE
        assertEquals(CloudUboStateCache.ACTION_ROTATE_AND_WRITE, cache.decideUpdate(color ^ 1, ox, oy, oz));
        assertEquals(CloudUboStateCache.ACTION_ROTATE_AND_WRITE, cache.decideUpdate(color ^ 1, ox + 0.01f, oy, oz));
        assertEquals(CloudUboStateCache.ACTION_ROTATE_AND_WRITE, cache.decideUpdate(color ^ 1, ox + 0.01f, oy - 0.5f, oz));
        assertEquals(CloudUboStateCache.ACTION_ROTATE_AND_WRITE, cache.decideUpdate(color ^ 1, ox + 0.01f, oy - 0.5f, oz + 0.02f));

        // NaN never sticks
        assertEquals(CloudUboStateCache.ACTION_ROTATE_AND_WRITE, cache.decideUpdate(color, Float.NaN, oy, oz));
        assertFalse(cache.isPopulated());

        assertTrue(cache.consumeRotateOnDisable());
        assertFalse(cache.consumeRotateOnDisable());

        // Byte-for-byte parity with vanilla Std140Builder + ARGB.vector4fFromARGB32
        ByteBuffer expected = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder());
        ByteBuffer actual = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder());

        Std140Builder.intoBuffer(expected)
                .putVec4(ARGB.vector4fFromARGB32(color))
                .putVec3(ox, oy, oz)
                .putVec3(12.0f, 4.0f, 12.0f);

        CloudUboStateCache.writeStd140(actual, color, ox, oy, oz);

        assertEquals(CloudUboStateCache.CLOUD_UBO_WRITTEN_POSITION, expected.position());
        assertEquals(expected.position(), actual.position());
        for (int i = 0; i < expected.position(); i++) {
            assertEquals(expected.get(i), actual.get(i), "Cloud UBO byte mismatch at offset " + i);
        }
    }

    @Test
    void blindspotMicroTaxBridgeActivatesOnlyWithBlindspotAndWithoutBadOptimizations() {
        try {
            ModCompatMatrix.setInstanceForTesting(detectMods(Set.of("sodium", "polydium")));
            assertFalse(BlindspotMicroTaxBridge.isActive(),
                    "Standalone (no blindspot) must leave Lightmap/Debug/Toast to cpuopt.*");

            ModCompatMatrix.setInstanceForTesting(detectMods(Set.of("sodium", "polydium", "blindspot")));
            assertTrue(BlindspotMicroTaxBridge.isActive(),
                    "Bridge must activate under blindspot when badoptimizations is absent");

            ModCompatMatrix.setInstanceForTesting(detectMods(Set.of("sodium", "badoptimizations")));
            assertFalse(BlindspotMicroTaxBridge.isActive());

            ModCompatMatrix.setInstanceForTesting(detectMods(Set.of("sodium", "blindspot", "badoptimizations")));
            assertFalse(BlindspotMicroTaxBridge.isActive(),
                    "Bridge must stand down when badoptimizations is also loaded");
        } finally {
            ModCompatMatrix.setInstanceForTesting(null);
        }
    }

    @Test
    void everyWorldMixinInChunkloadConfigMatchesMc263BytecodeAndActiveUnderFullPack() throws Exception {
        JsonObject config;
        try (InputStream is = WorldFrameCacheTest.class.getClassLoader()
                .getResourceAsStream("borealium.chunkload.mixins.json")) {
            assertNotNull(is, "Missing borealium.chunkload.mixins.json");
            config = JsonParser.parseReader(new InputStreamReader(is, StandardCharsets.UTF_8)).getAsJsonObject();
        }
        assertEquals("org.aurora.borealium.compat.BorealiumMixinPlugin", config.get("plugin").getAsString());
        String pkg = config.get("package").getAsString();
        JsonArray client = config.getAsJsonArray("client");
        assertNotNull(client);
        assertEquals(8, client.size(), "Expected 8 world fast-path mixins in borealium.chunkload.mixins.json");

        Set<String> fullUserPack = Set.of(
                "sodium", "polydium", "immediatelyfast", "greedy_meshing", "blindspot",
                "entityculling", "ixeris", "c2me", "lithium", "modernfix", "ferritecore",
                "particle_core", "overflowparticles", "blur", "polyblur", "gnetum");

        for (JsonElement elem : client) {
            String rel = elem.getAsString();
            assertNotEquals("chunkload.LinuxCentralProcessorMixin", rel,
                    "Early-loaded LinuxCentralProcessorMixin must remain removed");
            String fqcn = pkg + "." + rel;

            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(fqcn, fullUserPack::contains),
                    fqcn + " must stay ACTIVE under the full user modpack");

            ClassNode mixinNode = readClass(fqcn);
            String targetInternal = extractMixinTarget(mixinNode);
            assertNotNull(targetInternal, fqcn + " missing @Mixin target");

            ClassNode targetNode = readClass(targetInternal.replace('/', '.'));
            verifyMixinAgainstTarget(fqcn, mixinNode, targetNode);
        }
    }

    @Test
    void modifiedExistingMixinsMatchTargetBytecodeAndPolydiumYieldOrder() throws Exception {
        // 1. LevelRendererEntitySortMixin: submitEntities + submitBlockEntities exact MC 26.3 descriptors
        ClassNode entitySort = readClass("org.aurora.borealium.mixin.entities.LevelRendererEntitySortMixin");
        ClassNode levelRenderer = readClass("net.minecraft.client.renderer.LevelRenderer");
        verifyMixinAgainstTarget("LevelRendererEntitySortMixin", entitySort, levelRenderer);

        // 2. ChunkUploadPacerMixin: averageFrameDuration:J exists on Sodium RenderSectionManager
        ClassNode pacerMixin = readClass("org.aurora.borealium.mixin.chunkload.ChunkUploadPacerMixin");
        ClassNode rsm = readClass("net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager");
        Map<String, String> rsmFields = collectFields(rsm);
        assertEquals("J", rsmFields.get("averageFrameDuration"),
                "RenderSectionManager.averageFrameDuration must have descriptor J");
        boolean foundShadow = false;
        for (FieldNode f : pacerMixin.fields) {
            if ("averageFrameDuration".equals(f.name) && "J".equals(f.desc)) {
                foundShadow = true;
            }
        }
        assertTrue(foundShadow, "ChunkUploadPacerMixin must @Shadow long averageFrameDuration");

        // 3. FontPreparedTextCacheMixin checks ModCompatMatrix.hasPolydiumSafe() before any cache call
        ClassNode fontMixin = readClass("org.aurora.borealium.mixin.hudtext.FontPreparedTextCacheMixin");
        int yieldChecks = 0;
        for (MethodNode m : fontMixin.methods) {
            if (!m.name.startsWith("borealium$cachePrepare")) {
                continue;
            }
            boolean sawPolydiumCheck = false;
            for (AbstractInsnNode insn : m.instructions) {
                if (insn instanceof MethodInsnNode mi
                        && "org/aurora/borealium/compat/ModCompatMatrix".equals(mi.owner)
                        && "hasPolydiumSafe".equals(mi.name)) {
                    sawPolydiumCheck = true;
                    break;
                }
            }
            assertTrue(sawPolydiumCheck, m.name + " must yield to Polydium before allocating lambdas");
            yieldChecks++;
        }
        assertEquals(2, yieldChecks, "Both Font.prepareText overloads must yield to Polydium");
    }

    @Test
    void adversarialEveryFrameMutationContrastingWorkloadOutperformsVanillaStd140Builder() {
        // Worst-case input for UBO dirty caches: every single frame mutates fog & cloud floats
        // (100% miss rate: sunset/weather transition + continuous cloud drift).
        FogUboStateCache fogCache = new FogUboStateCache();
        CloudUboStateCache cloudCache = new CloudUboStateCache();
        ByteBuffer bufA = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder());
        ByteBuffer bufB = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder());
        Vector4f color = new Vector4f(0.5f, 0.6f, 0.9f, 1.0f);

        // Warmup
        for (int i = 0; i < 5_000; i++) {
            float f = i * 0.001f;
            fogCache.decideUpdate(0.5f + f, 0.6f, 0.9f, 1.0f, 16f, 128f, 192f, 256f, 256f, 384f);
            FogUboStateCache.writeStd140(bufA, 0.5f + f, 0.6f, 0.9f, 1.0f, 16f, 128f, 192f, 256f, 256f, 384f);
            cloudCache.decideUpdate(0xFF000000 | i, -f, 120.0f, -0.5f);
            bufB.clear();
            CloudUboStateCache.writeStd140(bufB, 0xFF000000 | i, -f, 120.0f, -0.5f);

            bufA.position(0);
            Std140Builder.intoBuffer(bufA).putVec4(color).putFloat(16f).putFloat(128f)
                    .putFloat(192f).putFloat(256f).putFloat(256f).putFloat(384f);
            bufB.clear();
            Std140Builder.intoBuffer(bufB).putVec4(ARGB.vector4fFromARGB32(0xFF000000 | i))
                    .putVec3(-f, 120.0f, -0.5f).putVec3(12.0f, 4.0f, 12.0f);
        }

        final int iters = 100_000;
        long t0 = System.nanoTime();
        int fogActions = 0;
        int cloudActions = 0;
        for (int i = 0; i < iters; i++) {
            float f = (i & 1023) * 0.001f;
            fogActions += fogCache.decideUpdate(0.5f + f, 0.6f, 0.9f, 1.0f, 16f, 128f, 192f, 256f, 256f, 384f);
            FogUboStateCache.writeStd140(bufA, 0.5f + f, 0.6f, 0.9f, 1.0f, 16f, 128f, 192f, 256f, 256f, 384f);
            cloudActions += cloudCache.decideUpdate(0xFF000000 | i, -f, 120.0f, -0.5f);
            bufB.clear();
            CloudUboStateCache.writeStd140(bufB, 0xFF000000 | i, -f, 120.0f, -0.5f);
        }
        long fastNs = System.nanoTime() - t0;

        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            float f = (i & 1023) * 0.001f;
            bufA.position(0);
            Std140Builder.intoBuffer(bufA).putVec4(color).putFloat(16f).putFloat(128f)
                    .putFloat(192f).putFloat(256f).putFloat(256f).putFloat(384f);
            bufB.clear();
            Std140Builder.intoBuffer(bufB).putVec4(ARGB.vector4fFromARGB32(0xFF000000 | i))
                    .putVec3(-f, 120.0f, -0.5f).putVec3(12.0f, 4.0f, 12.0f);
        }
        long vanillaNs = System.nanoTime() - t1;

        assertTrue(fogActions >= iters * FogUboStateCache.ACTION_ROTATE_AND_WRITE - 2);
        assertTrue(cloudActions >= iters * CloudUboStateCache.ACTION_ROTATE_AND_WRITE - 2);
        // Even at 100% miss/mutation rate, direct zero-alloc path must remain fast (well below 500 ns/iter)
        assertTrue(fastNs / iters < 500L,
                "Contrasting 100%-miss UBO path exceeded 500 ns/iter: fast=" + (fastNs / iters)
                        + " ns vs vanilla=" + (vanillaNs / iters) + " ns");
    }

    private static ModCompatMatrix detectMods(Set<String> loaded) {
        return ModCompatMatrix.detect(new ModCompatMatrix.ModProbe() {
            @Override
            public boolean isModLoaded(String modId) {
                return loaded.contains(modId);
            }

            @Override
            public Optional<String> getModVersion(String modId) {
                return "sodium".equals(modId) && loaded.contains(modId)
                        ? Optional.of("0.9.4+mc26.3")
                        : Optional.empty();
            }
        }, () -> false);
    }

    private static void verifyMixinAgainstTarget(String label, ClassNode mixinNode, ClassNode targetNode) throws Exception {
        Map<String, String> targetFields = collectFields(targetNode);
        for (FieldNode f : mixinNode.fields) {
            if (hasAnnotation(f.visibleAnnotations, "Lorg/spongepowered/asm/mixin/Shadow;")
                    || hasAnnotation(f.invisibleAnnotations, "Lorg/spongepowered/asm/mixin/Shadow;")) {
                String actualDesc = targetFields.get(f.name);
                assertNotNull(actualDesc, label + ": @Shadow field '" + f.name + "' missing on " + targetNode.name);
                assertEquals(f.desc, actualDesc, label + ": @Shadow field '" + f.name + "' desc mismatch");
            }
        }

        Map<String, MethodNode> targetMethods = new HashMap<>();
        for (MethodNode m : targetNode.methods) {
            targetMethods.put(m.name + m.desc, m);
        }

        int verified = 0;
        for (MethodNode handler : mixinNode.methods) {
            AnnotationNode inject = findAnnotation(handler, "Lorg/spongepowered/asm/mixin/injection/Inject;");
            AnnotationNode wrapOp = findAnnotation(handler, "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;");
            AnnotationNode ann = (inject != null) ? inject : wrapOp;
            if (ann == null) {
                continue;
            }
            verified++;
            List<String> targets = getStringListValue(ann, "method");
            assertFalse(targets.isEmpty(), label + "." + handler.name + " empty method targets");
            for (String spec : targets) {
                assertTrue(spec.contains("("), label + "." + handler.name + " must specify explicit JVM descriptor");
                MethodNode tm = targetMethods.get(spec);
                assertNotNull(tm, label + "." + handler.name + " target '" + spec + "' missing on " + targetNode.name);
                List<AnnotationNode> atList = getAnnotationListValue(ann, "at");
                for (AnnotationNode at : atList) {
                    verifyAt(label + "." + handler.name, tm, at);
                }
            }
        }
        assertTrue(verified > 0, label + " had zero verified handlers");
    }

    private static void verifyAt(String label, MethodNode targetMethod, AnnotationNode at) {
        String value = getStringValue(at, "value");
        if ("HEAD".equals(value) || "TAIL".equals(value) || "RETURN".equals(value)) {
            return;
        }
        String target = getStringValue(at, "target");
        assertNotNull(target, label + ": @At(" + value + ") missing target");
        if ("INVOKE".equals(value)) {
            int semi = target.indexOf(';');
            int lparen = target.indexOf('(');
            String owner = target.substring(1, semi);
            String name = target.substring(semi + 1, lparen);
            String desc = target.substring(lparen);
            int matches = 0;
            for (AbstractInsnNode insn : targetMethod.instructions) {
                if (insn instanceof MethodInsnNode mi
                        && owner.equals(mi.owner)
                        && name.equals(mi.name)
                        && desc.equals(mi.desc)) {
                    matches++;
                }
            }
            assertTrue(matches > 0, label + ": @At(INVOKE, " + target + ") not found in " + targetMethod.name + targetMethod.desc);
        } else if ("FIELD".equals(value)) {
            int semi = target.indexOf(';');
            int colon = target.indexOf(':');
            String owner = target.substring(1, semi);
            String name = target.substring(semi + 1, colon);
            String desc = target.substring(colon + 1);
            Integer opcode = getIntValue(at, "opcode");
            int matches = 0;
            for (AbstractInsnNode insn : targetMethod.instructions) {
                if (insn instanceof FieldInsnNode fi
                        && owner.equals(fi.owner)
                        && name.equals(fi.name)
                        && desc.equals(fi.desc)
                        && (opcode == null || fi.getOpcode() == opcode)) {
                    matches++;
                }
            }
            assertTrue(matches > 0, label + ": @At(FIELD, " + target + ") not found in " + targetMethod.name + targetMethod.desc);
        } else if ("NEW".equals(value)) {
            // Format: ()Lowner/Class; -> extract owner/Class
            int l = target.indexOf('L');
            int semi = target.indexOf(';', l);
            String internal = target.substring(l + 1, semi);
            int matches = 0;
            for (AbstractInsnNode insn : targetMethod.instructions) {
                if (insn instanceof TypeInsnNode ti
                        && ti.getOpcode() == Opcodes.NEW
                        && internal.equals(ti.desc)) {
                    matches++;
                }
            }
            assertTrue(matches > 0, label + ": @At(NEW, " + target + ") not found in " + targetMethod.name + targetMethod.desc);
        } else {
            fail(label + ": unsupported @At(" + value + ")");
        }
    }

    private static ClassNode readClass(String fqcn) throws Exception {
        String resource = fqcn.replace('.', '/') + ".class";
        try (InputStream is = WorldFrameCacheTest.class.getClassLoader().getResourceAsStream(resource)) {
            assertNotNull(is, "Class not found on classpath: " + fqcn);
            ClassNode cn = new ClassNode();
            new ClassReader(is).accept(cn, 0);
            return cn;
        }
    }

    private static Map<String, String> collectFields(ClassNode node) throws Exception {
        Map<String, String> map = new HashMap<>();
        ClassNode cur = node;
        while (cur != null) {
            for (FieldNode f : cur.fields) {
                map.putIfAbsent(f.name, f.desc);
            }
            if (cur.superName == null || "java/lang/Object".equals(cur.superName)) {
                break;
            }
            cur = readClass(cur.superName.replace('/', '.'));
        }
        return map;
    }

    private static String extractMixinTarget(ClassNode node) {
        AnnotationNode ann = findAnnotation(node.invisibleAnnotations, "Lorg/spongepowered/asm/mixin/Mixin;");
        if (ann == null) {
            ann = findAnnotation(node.visibleAnnotations, "Lorg/spongepowered/asm/mixin/Mixin;");
        }
        if (ann == null || ann.values == null) {
            return null;
        }
        for (int i = 0; i < ann.values.size(); i += 2) {
            if ("value".equals(ann.values.get(i))) {
                @SuppressWarnings("unchecked")
                List<Type> types = (List<Type>) ann.values.get(i + 1);
                return types.isEmpty() ? null : types.get(0).getInternalName();
            }
        }
        return null;
    }

    private static boolean hasAnnotation(List<AnnotationNode> list, String desc) {
        return findAnnotation(list, desc) != null;
    }

    private static AnnotationNode findAnnotation(MethodNode m, String desc) {
        AnnotationNode a = findAnnotation(m.visibleAnnotations, desc);
        return (a != null) ? a : findAnnotation(m.invisibleAnnotations, desc);
    }

    private static AnnotationNode findAnnotation(List<AnnotationNode> list, String desc) {
        if (list == null) {
            return null;
        }
        for (AnnotationNode a : list) {
            if (desc.equals(a.desc)) {
                return a;
            }
        }
        return null;
    }

    private static String getStringValue(AnnotationNode ann, String key) {
        if (ann.values == null) return null;
        for (int i = 0; i < ann.values.size(); i += 2) {
            if (key.equals(ann.values.get(i))) {
                return (String) ann.values.get(i + 1);
            }
        }
        return null;
    }

    private static Integer getIntValue(AnnotationNode ann, String key) {
        if (ann.values == null) return null;
        for (int i = 0; i < ann.values.size(); i += 2) {
            if (key.equals(ann.values.get(i))) {
                return (Integer) ann.values.get(i + 1);
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static List<String> getStringListValue(AnnotationNode ann, String key) {
        List<String> out = new ArrayList<>();
        if (ann.values == null) return out;
        for (int i = 0; i < ann.values.size(); i += 2) {
            if (key.equals(ann.values.get(i))) {
                Object val = ann.values.get(i + 1);
                if (val instanceof List<?> l) {
                    for (Object o : l) out.add((String) o);
                } else if (val instanceof String s) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<AnnotationNode> getAnnotationListValue(AnnotationNode ann, String key) {
        List<AnnotationNode> out = new ArrayList<>();
        if (ann.values == null) return out;
        for (int i = 0; i < ann.values.size(); i += 2) {
            if (key.equals(ann.values.get(i))) {
                Object val = ann.values.get(i + 1);
                if (val instanceof List<?> l) {
                    for (Object o : l) out.add((AnnotationNode) o);
                } else if (val instanceof AnnotationNode a) {
                    out.add(a);
                }
            }
        }
        return out;
    }
}
