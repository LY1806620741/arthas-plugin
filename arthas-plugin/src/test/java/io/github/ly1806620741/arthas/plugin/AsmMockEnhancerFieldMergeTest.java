package io.github.ly1806620741.arthas.plugin;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.List;

import org.jacoco.core.instr.Instrumenter;
import org.jacoco.core.runtime.LoggerRuntime;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * JaCoCo 会给每个类加 {@code $jacocoData} 字段。重定义时字段集合必须和"当前生效的定义"一致，
 * 所以织入前要把这些 agent 注入的字段原样抄进改写结果——这里锁定这一步的行为。
 */
class AsmMockEnhancerFieldMergeTest {

    /** 被 JaCoCo 插桩的对象：插桩后会多出 $jacocoData。 */
    static class Sampled {
        private final String name = "sampled";

        String name() {
            return name;
        }
    }

    @Test
    @DisplayName("JaCoCo 插桩后的类，$jacocoData 会被识别为\"需要补回的字段\"")
    void collectsJacocoField() throws Exception {
        String internalName = Sampled.class.getName().replace('.', '/');
        byte[] original;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(internalName + ".class")) {
            assertThat(in).isNotNull();
            original = readAll(in);
        }
        byte[] instrumented = new Instrumenter(new LoggerRuntime())
                .instrument(original, Sampled.class.getName());
        assertThat(new String(instrumented, "ISO-8859-1")).contains("$jacocoData");
        assertThat(new String(original, "ISO-8859-1")).doesNotContain("$jacocoData");

        List<AsmMockEnhancer.FieldSpec> added = AsmMockEnhancer.collectAddedFields(original, instrumented);

        assertThat(added).extracting(spec -> spec.name).contains("$jacocoData");
        AsmMockEnhancer.FieldSpec jacoco = added.stream()
                .filter(spec -> "$jacocoData".equals(spec.name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("没有识别出 $jacocoData"));
        assertThat(jacoco.descriptor).isEqualTo("[Z");
    }

    @Test
    @DisplayName("没有被插桩的类不需要补任何字段")
    void nothingToMergeForPlainClass() throws Exception {
        String internalName = Sampled.class.getName().replace('.', '/');
        byte[] original;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(internalName + ".class")) {
            assertThat(in).isNotNull();
            original = readAll(in);
        }
        assertThat(AsmMockEnhancer.collectAddedFields(original, original)).isEmpty();
    }

    @Test
    @DisplayName("抓不到 live 字节（无 Instrumentation / 类不可改）时按老路子走，不额外造字段")
    void noLiveBytesMeansNoExtraFields() {
        assertThat(AsmMockEnhancer.collectAddedFields(new byte[0], null)).isEmpty();
    }

    private static byte[] readAll(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }
}
