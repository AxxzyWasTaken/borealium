package org.aurora.borealium.cpuopt;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.aurora.borealium.compat.BorealiumMixinPlugin;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Bytecode-level Mixin verification test proving every {@code borealium.cpuopt.mixins.json}
 * mixin matches exact target classes, {@code @Shadow} field descriptors, {@code @Inject} /
 * {@code @WrapMethod} method descriptors, and {@code @At(INVOKE|FIELD)} instruction sites
 * against MC 26.3, {@code fabric-rendering-fluids-v1}, Sodium 0.9.4 (compile/test classpath),
 * AND Sodium 0.9.2 (when {@code /tmp/borealium-ref/sodium-fabric-0.9.2+mc26.3.jar} is present).
 */
final class CpuOptMixinBytecodeVerificationTest {

    private static final String CONFIG_RESOURCE = "borealium.cpuopt.mixins.json";
    private static final Path SODIUM_092_JAR = Path.of("/tmp/borealium-ref/sodium-fabric-0.9.2+mc26.3.jar");

    @Test
    void everyCpuOptMixinTargetsExistWithExactDescriptorsAndInjectionPoints() throws Exception {
        JsonObject config = loadMixinConfig();
        assertEquals("org.aurora.borealium.compat.BorealiumMixinPlugin", config.get("plugin").getAsString());
        String pkg = config.get("package").getAsString();
        JsonArray client = config.getAsJsonArray("client");
        assertNotNull(client);
        assertFalse(client.isEmpty());

        Set<String> allModsWithBadOpt = Set.of(
                BorealiumMixinPlugin.SODIUM_MOD_ID,
                BorealiumMixinPlugin.FABRIC_FLUIDS_MOD_ID,
                BorealiumMixinPlugin.BADOPTIMIZATIONS_MOD_ID);
        Set<String> allModsStandalone = Set.of(
                BorealiumMixinPlugin.SODIUM_MOD_ID,
                BorealiumMixinPlugin.FABRIC_FLUIDS_MOD_ID);

        int sodiumMixinsCheckedAgainst092 = 0;

        for (JsonElement elem : client) {
            String simpleName = elem.getAsString();
            String fqcn = pkg + "." + simpleName;

            // Every mixin must be active when dependencies are present and badoptimizations/blindspot absent
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(fqcn, allModsStandalone::contains),
                    fqcn + " must be eligible when standalone");

            ClassNode mixinNode = readClassFromClasspath(fqcn);
            String targetInternal = extractMixinTarget(mixinNode);
            assertNotNull(targetInternal, fqcn + " must declare @Mixin target");

            // Verify against live runtime classpath (MC 26.3 + Fabric API + Sodium 0.9.4)
            ClassNode targetNode = readClassFromClasspath(targetInternal.replace('/', '.'));
            verifyMixinAgainstTarget(fqcn, mixinNode, targetNode, null);

            // If this targets Sodium AND the Sodium 0.9.2 reference JAR is present, verify against 0.9.2 too!
            if (targetInternal.startsWith("net/caffeinemc/mods/sodium/") && Files.isRegularFile(SODIUM_092_JAR)) {
                ClassNode target092 = readClassFromJar(SODIUM_092_JAR, targetInternal);
                assertNotNull(target092, "Sodium 0.9.2 JAR missing target " + targetInternal);
                verifyMixinAgainstTarget(fqcn + " [Sodium 0.9.2]", mixinNode, target092, SODIUM_092_JAR);
                sodiumMixinsCheckedAgainst092++;
            }

            // Group B (non-Sodium, non-Fabric-fluid) must stand down under badoptimizations
            boolean isGroupA = targetInternal.startsWith("net/caffeinemc/mods/sodium/")
                    || targetInternal.startsWith("net/fabricmc/fabric/impl/client/rendering/fluid/");
            assertEquals(isGroupA, BorealiumMixinPlugin.shouldApplyMixin(fqcn, allModsWithBadOpt::contains),
                    fqcn + " stand-down mismatch under badoptimizations");
        }

        if (Files.isRegularFile(SODIUM_092_JAR)) {
            assertEquals(3, sodiumMixinsCheckedAgainst092,
                    "All 3 Sodium cpuopt mixins must be verified against Sodium 0.9.2 bytecode");
        }
    }

    private static void verifyMixinAgainstTarget(
            String label,
            ClassNode mixinNode,
            ClassNode targetNode,
            Path overrideJar) throws Exception {
        // 1. Verify every @Shadow field exists in target (or superclass hierarchy) with exact descriptor
        Map<String, String> targetFields = collectFields(targetNode, overrideJar);
        for (FieldNode field : mixinNode.fields) {
            if (hasAnnotation(field.visibleAnnotations, "Lorg/spongepowered/asm/mixin/Shadow;")
                    || hasAnnotation(field.invisibleAnnotations, "Lorg/spongepowered/asm/mixin/Shadow;")) {
                String actualDesc = targetFields.get(field.name);
                assertNotNull(actualDesc,
                        label + ": @Shadow field '" + field.name + "' not found on " + targetNode.name);
                assertEquals(field.desc, actualDesc,
                        label + ": @Shadow field '" + field.name + "' descriptor mismatch");
            }
        }

        // 2. Verify every @Inject and @WrapMethod target method + @At injection point exists
        Map<String, MethodNode> targetMethods = new HashMap<>();
        for (MethodNode m : targetNode.methods) {
            targetMethods.put(m.name + m.desc, m);
        }

        int verifiedHandlers = 0;
        for (MethodNode handler : mixinNode.methods) {
            AnnotationNode inject = findAnnotation(handler, "Lorg/spongepowered/asm/mixin/injection/Inject;");
            AnnotationNode wrapMethod = findAnnotation(handler, "Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;");
            AnnotationNode ann = inject != null ? inject : wrapMethod;
            if (ann == null) {
                continue;
            }
            verifiedHandlers++;
            List<String> targets = getStringListValue(ann, "method");
            assertFalse(targets.isEmpty(), label + "." + handler.name + " has empty method target list");

            for (String targetSpec : targets) {
                assertTrue(targetSpec.contains("("),
                        label + "." + handler.name + " must use explicit JVM descriptor, got: " + targetSpec);
                MethodNode targetMethod = targetMethods.get(targetSpec);
                assertNotNull(targetMethod,
                        label + "." + handler.name + ": target method '" + targetSpec
                                + "' not found on " + targetNode.name);

                if (inject != null) {
                    List<AnnotationNode> atList = getAnnotationListValue(ann, "at");
                    for (AnnotationNode at : atList) {
                        verifyAtPoint(label + "." + handler.name, targetMethod, at);
                    }
                }
            }
        }
        assertTrue(verifiedHandlers > 0, label + " had no @Inject/@WrapMethod handlers");
    }

    private static void verifyAtPoint(String label, MethodNode targetMethod, AnnotationNode at) {
        String value = getStringValue(at, "value");
        if ("HEAD".equals(value) || "TAIL".equals(value) || "RETURN".equals(value)) {
            return;
        }
        String target = getStringValue(at, "target");
        assertNotNull(target, label + ": @At(" + value + ") missing target");
        if ("INVOKE".equals(value)) {
            // Format: Lowner/Class;methodName(args)ret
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
            assertTrue(matches > 0,
                    label + ": @At(INVOKE, " + target + ") not found in "
                            + targetMethod.name + targetMethod.desc);
        } else if ("FIELD".equals(value)) {
            // Format: Lowner/Class;fieldName:desc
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
            assertTrue(matches > 0,
                    label + ": @At(FIELD, " + target + ", opcode=" + opcode + ") not found in "
                            + targetMethod.name + targetMethod.desc);
        }
    }

    private static Map<String, String> collectFields(ClassNode node, Path overrideJar) throws Exception {
        Map<String, String> out = new HashMap<>();
        ClassNode cur = node;
        while (cur != null) {
            for (FieldNode f : cur.fields) {
                out.putIfAbsent(f.name, f.desc);
            }
            if (cur.superName == null || "java/lang/Object".equals(cur.superName)) {
                break;
            }
            ClassNode next = (overrideJar != null) ? readClassFromJar(overrideJar, cur.superName) : null;
            if (next == null) {
                next = readClassFromClasspath(cur.superName.replace('/', '.'));
            }
            cur = next;
        }
        return out;
    }

    private static String extractMixinTarget(ClassNode mixinNode) {
        AnnotationNode mixinAnn = findAnnotation(mixinNode.visibleAnnotations, mixinNode.invisibleAnnotations,
                "Lorg/spongepowered/asm/mixin/Mixin;");
        assertNotNull(mixinAnn, mixinNode.name + " missing @Mixin annotation");
        if (mixinAnn.values == null) {
            return null;
        }
        for (int i = 0; i < mixinAnn.values.size(); i += 2) {
            if ("value".equals(mixinAnn.values.get(i))) {
                @SuppressWarnings("unchecked")
                List<Type> types = (List<Type>) mixinAnn.values.get(i + 1);
                if (!types.isEmpty()) {
                    return types.get(0).getInternalName();
                }
            }
        }
        return null;
    }

    private static JsonObject loadMixinConfig() throws IOException {
        try (InputStream in = CpuOptMixinBytecodeVerificationTest.class.getClassLoader()
                .getResourceAsStream(CONFIG_RESOURCE)) {
            assertNotNull(in, "Missing resource " + CONFIG_RESOURCE);
            return JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    private static ClassNode readClassFromClasspath(String fqcn) throws IOException {
        String path = fqcn.replace('.', '/') + ".class";
        try (InputStream in = CpuOptMixinBytecodeVerificationTest.class.getClassLoader().getResourceAsStream(path)) {
            assertNotNull(in, "Class not found on classpath: " + fqcn);
            ClassReader reader = new ClassReader(in);
            ClassNode node = new ClassNode();
            reader.accept(node, 0);
            return node;
        }
    }

    private static ClassNode readClassFromJar(Path jarPath, String internalName) throws IOException {
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            JarEntry entry = jar.getJarEntry(internalName + ".class");
            if (entry == null) {
                return null;
            }
            try (InputStream in = jar.getInputStream(entry)) {
                ClassReader reader = new ClassReader(in);
                ClassNode node = new ClassNode();
                reader.accept(node, 0);
                return node;
            }
        }
    }

    private static AnnotationNode findAnnotation(MethodNode method, String desc) {
        return findAnnotation(method.visibleAnnotations, method.invisibleAnnotations, desc);
    }

    private static AnnotationNode findAnnotation(
            List<AnnotationNode> visible,
            List<AnnotationNode> invisible,
            String desc) {
        if (visible != null) {
            for (AnnotationNode a : visible) {
                if (desc.equals(a.desc)) return a;
            }
        }
        if (invisible != null) {
            for (AnnotationNode a : invisible) {
                if (desc.equals(a.desc)) return a;
            }
        }
        return null;
    }

    private static boolean hasAnnotation(List<AnnotationNode> list, String desc) {
        if (list == null) return false;
        for (AnnotationNode a : list) {
            if (desc.equals(a.desc)) return true;
        }
        return false;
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
                if (val instanceof List<?> list) {
                    out.addAll((List<String>) list);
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
                if (val instanceof List<?> list) {
                    out.addAll((List<AnnotationNode>) list);
                } else if (val instanceof AnnotationNode a) {
                    out.add(a);
                }
            }
        }
        return out;
    }
}
