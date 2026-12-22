package io.github.ly1806620741.arthas.plugin;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.taobao.middleware.cli.CLI;
import com.taobao.middleware.cli.CommandLine;
import com.taobao.middleware.cli.Option;
import com.taobao.middleware.cli.annotations.CLIConfigurator;
import com.taobao.middleware.cli.annotations.Description;
import com.taobao.middleware.cli.annotations.Summary;

/**
 * 命令行解析层面的回归测试：直接复用 Arthas 运行时同一套 CLI 注解解析，
 * 保证 help 里写出来的选项都能被真实解析（避免出现「文档有、实现没有」的死选项）。
 */
class MockCommandCliParsingTest {

    @Test
    @DisplayName("CLI 能把 -e 的值解析成异常表达式（回归：-e 曾是无值 flag，示例必然解析失败）")
    void exceptionOptionShouldTakeValue() {
        MockCommand command = parse("demo.MathGame", "primeFactors", "-e",
                "new java.lang.IllegalStateException('boom')");

        Assertions.assertEquals("new java.lang.IllegalStateException('boom')", command.getExceptionOgnl());
        Assertions.assertEquals("demo.MathGame", command.getClassPattern());
        Assertions.assertEquals("primeFactors", command.getMethodPattern());
        Assertions.assertNull(command.getBeforeOgnl());
        Assertions.assertNull(command.getAfterOgnl());
    }

    @Test
    @DisplayName("CLI 能解析 --exception 长选项")
    void exceptionLongOptionShouldParse() {
        MockCommand command = parse("demo.MathGame", "primeFactors", "--exception",
                "new java.lang.RuntimeException('boom')");

        Assertions.assertEquals("new java.lang.RuntimeException('boom')", command.getExceptionOgnl());
    }

    @Test
    @DisplayName("CLI 能解析 help 中出现的全部 mock 选项")
    void allDocumentedOptionsShouldParse() {
        MockCommand command = parse("demo.MathGame", "primeFactors",
                "-b", "#this.skip=false",
                "-a", "#this.returnObj=null",
                "-j", "{\"id\":1}",
                "--regex",
                "-v",
                "--list");

        Assertions.assertEquals("#this.skip=false", command.getBeforeOgnl());
        Assertions.assertEquals("#this.returnObj=null", command.getAfterOgnl());
        Assertions.assertEquals("{\"id\":1}", command.getJsonPayload());
        Assertions.assertTrue(command.isRegEx());
        Assertions.assertTrue(command.isVerbose());
        Assertions.assertTrue(readFlag(command, "list"));
    }

    @Test
    @DisplayName("CLI 能解析 --clear / --clear-all 控制开关")
    void clearOptionsShouldParse() {
        Assertions.assertTrue(readFlag(parse("demo.MathGame", "primeFactors", "--clear"), "clear"));
        Assertions.assertTrue(readFlag(parse("--clear-all"), "clearAll"));
    }

    @Test
    @DisplayName("回归：无法实现的 -n/-M 死选项已从命令定义中移除")
    void removedOptionsShouldBeGone() {
        Set<String> optionNames = new HashSet<>();
        for (Option option : CLIConfigurator.define(MockCommand.class).getOptions()) {
            optionNames.add(option.getName());
            if (option.getShortName() != null) {
                optionNames.add(option.getShortName());
            }
        }

        Assertions.assertFalse(optionNames.contains("limits"), "不应再声明无效的 --limits 选项: " + optionNames);
        Assertions.assertFalse(optionNames.contains("sizeLimit"), "不应再声明无效的 --sizeLimit 选项: " + optionNames);
        Assertions.assertFalse(optionNames.contains("n"), optionNames.toString());
        Assertions.assertFalse(optionNames.contains("M"), optionNames.toString());
        Assertions.assertTrue(optionNames.contains("exception"), optionNames.toString());
    }

    @Test
    @DisplayName("回归：help 文案不再出现不存在的 -s 选项，且版本号与 pom 一致")
    void helpTextShouldMatchImplementation() {
        String description = MockCommand.class.getAnnotation(Description.class).value();
        Assertions.assertFalse(description.contains(" -s "), "help 中不应再出现不存在的 -s 选项:\n" + description);
        Assertions.assertTrue(description.contains("-e 'new java.lang.IllegalStateException"),
                "help 应给出可直接执行的 -e 示例:\n" + description);
        Assertions.assertTrue(description.contains("-a 'null'"), "执行后修改返回值的示例应使用 -a:\n" + description);

        String summary = MockCommand.class.getAnnotation(Summary.class).value();
        Assertions.assertTrue(summary.contains("4.1.7"), "Summary 中的 Arthas 版本应与 pom 保持一致: " + summary);
    }

    @Test
    @DisplayName("CLI 能解析 -w/--when 条件表达式与 v-trace 命令名")
    void whenOptionAndVTraceCommandShouldParse() {
        MockCommand command = parse("demo.MathGame", "primeFactors",
                "-w", "#trace.startsWith(\"aaaa\")", "-a", "#this.returnObj=null");
        Assertions.assertEquals("#trace.startsWith(\"aaaa\")", command.getWhenOgnl());

        MockCommand longOption = parse("demo.MathGame", "primeFactors",
                "--when", "#trace.startsWith(\"bbbb\")");
        Assertions.assertEquals("#trace.startsWith(\"bbbb\")", longOption.getWhenOgnl());

        CLI cli = CLIConfigurator.define(VTraceCommand.class);
        Assertions.assertEquals("v-trace", cli.getName());
        CommandLine commandLine = cli.parse(new ArrayList<>(Arrays.asList("--detect", "--mdc-key", "tid")), true);
        VTraceCommand vTrace = new VTraceCommand();
        CLIConfigurator.inject(commandLine, vTrace);
        Assertions.assertTrue(vTrace.isDetect());
        Assertions.assertEquals("tid", vTrace.getMdcKey());
    }

    private static MockCommand parse(String... args) {
        CLI cli = CLIConfigurator.define(MockCommand.class);
        CommandLine commandLine = cli.parse(new ArrayList<>(Arrays.asList(args)), true);
        MockCommand command = new MockCommand();
        CLIConfigurator.inject(commandLine, command);
        return command;
    }

    /**
     * 纯开关选项没有公开 getter，这里通过反射读取私有字段，避免为了测试在生产代码上加只读方法。
     */
    private static boolean readFlag(Object command, String fieldName) {
        try {
            Field field = command.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            return Boolean.TRUE.equals(field.get(command));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("unable to read flag field: " + fieldName, e);
        }
    }
}
