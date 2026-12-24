package io.github.ly1806620741.arthas.plugin;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.alibaba.deps.org.objectweb.asm.ClassReader;
import com.alibaba.deps.org.objectweb.asm.ClassVisitor;
import com.alibaba.deps.org.objectweb.asm.ClassWriter;
import com.alibaba.deps.org.objectweb.asm.MethodVisitor;
import com.alibaba.deps.org.objectweb.asm.Opcodes;

/**
 * 织入基底的选择直接决定 JVMTI 是否接受重定义：以“当前生效的字节”为基底时，
 * agent 注入的字段/方法必须原样留在结果里，否则会报
 * {@code class redefinition failed: attempted to change the schema (add/remove fields)}。
 */
class AsmMockEnhancerLiveBaseTest {

    @Test
    @DisplayName("以插桩后的字节为基底织入时，agent 注入的字段与方法原样保留")
    void keepsAgentInjectedMembers() throws Exception {
        byte[] clean = readClassBytes(Sample.class);
        byte[] instrumented = injectJacocoLikeMembers(clean);
        Set<String> methods = new LinkedHashSet<>();
        methods.add("greet");

        byte[] enhanced = AsmMockEnhancer.enhance(Sample.class, methods, instrumented);

        Assertions.assertTrue(names(enhanced, true).contains("$jacocoData"),
                "基底里的 $jacocoData 字段必须保留，否则重定义会被 JVMTI 拒绝");
        Assertions.assertTrue(names(enhanced, false).contains("$jacocoInit"),
                "基底里的 $jacocoInit 方法必须保留");
        Assertions.assertTrue(names(enhanced, false).contains("greet"), "被 mock 的方法必须还在");
    }

    @Test
    @DisplayName("以干净字节为基底时会丢字段：说明为什么必须用插桩后的字节")
    void cleanBaseDropsAgentMembers() throws Exception {
        byte[] clean = readClassBytes(Sample.class);
        Set<String> methods = new LinkedHashSet<>();
        methods.add("greet");

        byte[] enhanced = AsmMockEnhancer.enhance(Sample.class, methods, clean);

        Assertions.assertFalse(names(enhanced, true).contains("$jacocoData"),
                "干净字节里没有 agent 注入的字段，这正是重定义失败的原因");
    }

    @Test
    @DisplayName("基底不同但织入效果一致：两种基底都注入 MockBridge 调用")
    void bothBasesInjectBridgeCall() throws Exception {
        byte[] clean = readClassBytes(Sample.class);
        Set<String> methods = new LinkedHashSet<>();
        methods.add("greet");

        byte[] fromClean = AsmMockEnhancer.enhance(Sample.class, methods, clean);
        byte[] fromInstrumented = AsmMockEnhancer.enhance(Sample.class, methods, injectJacocoLikeMembers(clean));

        Assertions.assertTrue(containsUtf8(fromClean, "io/github/ly1806620741/arthas/bridge/MockBridge"));
        Assertions.assertTrue(containsUtf8(fromInstrumented, "io/github/ly1806620741/arthas/bridge/MockBridge"));
    }

    /** 模拟 JaCoCo：加一个 {@code $jacocoData} 字段和一个 {@code $jacocoInit} 方法。 */
    static byte[] injectJacocoLikeMembers(byte[] original) {
        ClassReader reader = new ClassReader(original);
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public void visitEnd() {
                super.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_TRANSIENT
                        | Opcodes.ACC_SYNTHETIC, "$jacocoData", "[Z", null, null).visitEnd();
                MethodVisitor methodVisitor = super.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC
                        | Opcodes.ACC_SYNTHETIC, "$jacocoInit", "()[Z", null, null);
                methodVisitor.visitCode();
                methodVisitor.visitInsn(Opcodes.ICONST_1);
                methodVisitor.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_BOOLEAN);
                methodVisitor.visitInsn(Opcodes.ARETURN);
                methodVisitor.visitMaxs(1, 0);
                methodVisitor.visitEnd();
                super.visitEnd();
            }
        }, 0);
        return writer.toByteArray();
    }

    static List<String> names(byte[] classBytes, boolean fields) {
        final List<String> collected = new ArrayList<>();
        new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public com.alibaba.deps.org.objectweb.asm.FieldVisitor visitField(int access, String name,
                    String descriptor, String signature, Object value) {
                collected.add(name);
                return null;
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                    String[] exceptions) {
                if (!fields) {
                    collected.add(name);
                }
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return collected;
    }

    static boolean containsUtf8(byte[] classBytes, String text) {
        return new String(classBytes, java.nio.charset.StandardCharsets.ISO_8859_1).contains(text);
    }

    static byte[] readClassBytes(Class<?> clazz) throws IOException {
        String resourceName = clazz.getName().replace('.', '/') + ".class";
        try (InputStream in = clazz.getClassLoader().getResourceAsStream(resourceName);
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Assertions.assertNotNull(in, "找不到 " + resourceName);
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    static final class Sample {

        String greet(String name) {
            return "hi " + name;
        }
    }
}
