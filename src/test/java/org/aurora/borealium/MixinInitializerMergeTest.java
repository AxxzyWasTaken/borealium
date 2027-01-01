package org.aurora.borealium;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Mixin finds field initializers by line number: everything between the line of {@code super()}
 * and the line of {@code return} counts as constructor body and is dropped without a warning. A
 * computed {@code static final} field below the instance fields moves the line of the implicit
 * {@code return} down, past all of them, and every instance field then starts as 0 or null.
 */
class MixinInitializerMergeTest {
    private static final Path MIXIN_CLASSES = Path.of("build/classes/java/main/org/aurora/borealium/mixin");

    @Test
    void noMixinLosesItsFieldInitializers() throws IOException {
        Map<String, List<String>> dropped = new TreeMap<>();
        int scanned = 0;
        try (Stream<Path> walk = Files.walk(MIXIN_CLASSES)) {
            for (Path file : walk.filter(p -> p.toString().endsWith(".class")).toList()) {
                scanned++;
                List<String> fields = droppedInitializers(Files.readAllBytes(file));
                if (!fields.isEmpty()) {
                    dropped.put(file.getFileName().toString(), fields);
                }
            }
        }
        assertTrue(scanned > 100, "mixin classes not found: " + scanned);
        assertEquals(Map.of(), dropped, "move computed static fields above the instance fields");
    }

    @Test
    void detectsAReturnLineBelowTheInitializers() {
        assertEquals(List.of("field"), droppedInitializers(mixinWithReturnOnLine(30)));
        assertEquals(List.of(), droppedInitializers(mixinWithReturnOnLine(10)));
    }

    /** Class on line 10, one instance field initialized to 1 on line 20. */
    private static byte[] mixinWithReturnOnLine(int returnLine) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "Sample", null, "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_PRIVATE, "field", "I", null, null).visitEnd();
        MethodVisitor init = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        line(init, 10);
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        line(init, 20);
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitInsn(Opcodes.ICONST_1);
        init.visitFieldInsn(Opcodes.PUTFIELD, "Sample", "field", "I");
        line(init, returnLine);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void line(MethodVisitor method, int line) {
        Label label = new Label();
        method.visitLabel(label);
        method.visitLineNumber(line, label);
    }

    /** The same range rule as Mixin's {@code MixinTargetContext.getConstructorRange}. */
    private static List<String> droppedInitializers(byte[] bytes) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        List<String> dropped = new ArrayList<>();
        for (MethodNode method : node.methods) {
            if (!method.name.equals("<init>")) {
                continue;
            }
            Map<String, Integer> initializers = new TreeMap<>();
            int line = 0;
            int start = 0;
            int end = 0;
            boolean lineIsFresh = false;
            for (AbstractInsnNode insn : method.instructions) {
                if (insn instanceof LineNumberNode number) {
                    line = number.line;
                    lineIsFresh = true;
                } else if (insn instanceof MethodInsnNode call && call.name.equals("<init>") && start == 0) {
                    start = line;
                } else if (insn.getOpcode() == Opcodes.PUTFIELD) {
                    initializers.put(((FieldInsnNode) insn).name, line);
                    lineIsFresh = false;
                } else if (insn.getOpcode() == Opcodes.RETURN) {
                    end = lineIsFresh ? line : start;
                }
            }
            for (Map.Entry<String, Integer> field : initializers.entrySet()) {
                if (field.getValue() >= start && field.getValue() <= end) {
                    dropped.add(field.getKey());
                }
            }
        }
        return dropped;
    }
}
