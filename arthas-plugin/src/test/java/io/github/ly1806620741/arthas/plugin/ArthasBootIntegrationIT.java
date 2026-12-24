package io.github.ly1806620741.arthas.plugin;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.github.ly1806620741.arthas.plugin.itapp.ArthasSpringBootProxyTargetApp;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.regex.Matcher;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

class ArthasBootIntegrationIT {

    private static final String STRICT_PROMPT_FRAGMENT = "options strict false";

    @Test
    @DisplayName("使用 original 插件增强官方 arthas-core 后验证 strict 模式下 mock 给出手动关闭提示")
    void artifactRegressionShouldPromptManualStrictDisableBeforeMock() throws Exception {
        PreparedArtifact artifact = prepareEnhancedArtifact("arthas-artifact-regression-");
        Path tempDir = artifact.tempDir;
        Process mathGameProcess = null;
        try {
            Assertions.assertTrue(jarContains(artifact.enhancedCoreJar, "io/github/ly1806620741/arthas/plugin/MockCommand.class"),
                    "增强后的 arthas-core.jar 应包含 MockCommand");

            Path mathGameLog = tempDir.resolve("math-game.log");
            mathGameProcess = launchMathGame(tempDir, mathGameLog);
            String targetPid = processId(mathGameProcess);

            waitForLogGrowth(mathGameLog, 1, Duration.ofSeconds(20));

            int telnetPort = findFreePort();
            String mockCommand = "help mock;mock demo.MathGame primeFactors -b '#this.returnObj=@java.util.Arrays@asList(99991,99989)'";
            ProcessResult attachResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, mockCommand, tempDir.resolve("attach.log"), Duration.ofSeconds(90));

            Assertions.assertFalse(attachResult.output.contains("command not found"),
                    () -> "mock 命令未生效，输出:\n" + attachResult.output);
            Assertions.assertTrue(attachResult.output.contains("mock") && attachResult.output.contains("help mock"),
                    () -> "附着输出中未发现 mock 命令执行痕迹:\n" + attachResult.output);
            Assertions.assertTrue(attachResult.output.matches(
                            "(?s).*plugin_version\\s+" + Pattern.quote(artifact.pluginVersion)
                                    + " \\(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2} \\+08:00\\).*"),
                    () -> "附着输出中未发现 plugin_version banner 信息:\n" + attachResult.output);
            Assertions.assertTrue(attachResult.output.contains(STRICT_PROMPT_FRAGMENT),
                    () -> "mock 命令未在安装阶段提示关闭 strict:\n" + attachResult.output);
            Assertions.assertTrue(attachResult.output.contains("mock requires"),
                    () -> "mock 命令未输出新的 strict 安装失败提示:\n" + attachResult.output);
            Assertions.assertFalse(attachResult.output.contains("Mock installed."),
                    () -> "strict=true 时不应继续安装 mock:\n" + attachResult.output);

            ProcessResult stopResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "stop", tempDir.resolve("stop.log"), Duration.ofSeconds(60));
            Assertions.assertEquals(0, stopResult.exitCode,
                    () -> "stop 命令执行失败，输出:\n" + stopResult.output);
        } finally {
            destroyProcess(mathGameProcess);
            deleteRecursively(tempDir);
        }
    }

    @Test
    @DisplayName("使用 original 插件增强官方 arthas-core 后验证 mock --list 可查看已安装规则")
    void artifactRegressionShouldListInstalledMocks() throws Exception {
        PreparedArtifact artifact = prepareEnhancedArtifact("arthas-mock-list-regression-");
        Path tempDir = artifact.tempDir;
        Process mathGameProcess = null;
        try {
            Path mathGameLog = tempDir.resolve("math-game-list.log");
            mathGameProcess = launchMathGame(tempDir, mathGameLog);
            String targetPid = processId(mathGameProcess);

            waitForLogGrowth(mathGameLog, 1, Duration.ofSeconds(20));

            int telnetPort = findFreePort();
            ProcessResult strictResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "options strict false", tempDir.resolve("mock-list-options.log"), Duration.ofSeconds(90));
            Assertions.assertEquals(0, strictResult.exitCode,
                    () -> "关闭 strict 模式失败，输出:\n" + strictResult.output);

            String mockCommand = "mock demo.MathGame primeFactors -b '#this.returnObj=@java.util.Arrays@asList(99991,99989)';"
                    + "mock --list";
            ProcessResult attachResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, mockCommand, tempDir.resolve("mock-list-attach.log"), Duration.ofSeconds(90));

            Assertions.assertEquals(0, attachResult.exitCode,
                    () -> "arthas-boot 附着/执行 mock --list 失败，输出:\n" + attachResult.output);
            Assertions.assertFalse(attachResult.output.contains("command not found"),
                    () -> "mock 命令未生效，输出:\n" + attachResult.output);
            Assertions.assertTrue(attachResult.output.contains("Active mocks:")
                            && attachResult.output.contains("demo.MathGame#primeFactors")
                            && attachResult.output.contains("strict=false"),
                    () -> "附着输出中未发现 mock 列表内容:\n" + attachResult.output);

            ProcessResult stopResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "stop", tempDir.resolve("mock-list-stop.log"), Duration.ofSeconds(60));
            Assertions.assertEquals(0, stopResult.exitCode,
                    () -> "stop 命令执行失败，输出:\n" + stopResult.output);
        } finally {
            destroyProcess(mathGameProcess);
            deleteRecursively(tempDir);
        }
    }

    @Test
    @DisplayName("使用 original 插件增强官方 arthas-core 后验证 mock --serve 可注入转发路由")
    void artifactRegressionShouldInjectSpringBootProxyRoute() throws Exception {
        PreparedArtifact artifact = prepareEnhancedArtifact("arthas-springboot-proxy-regression-");
        Path tempDir = artifact.tempDir;
        Process springBootProcess = null;
        HttpServer backendServer = null;
        try {
            Assertions.assertTrue(
                    jarContains(artifact.enhancedCoreJar, "io/github/ly1806620741/arthas/plugin/SpringBootCommand.class"),
                    "增强后的 arthas-core.jar 应包含 SpringBootCommand");

            int backendPort = findFreePort();
            backendServer = startEchoServer(backendPort);

            int appPort = findFreePort();
            Path springBootLog = tempDir.resolve("spring-boot-app.log");
            springBootProcess = launchSpringBootProxyTargetApp(artifact.moduleDir, springBootLog, appPort);
            String targetPid = processId(springBootProcess);

            waitForHttpText(new URL("http://127.0.0.1:" + appPort + "/sample"), "sample", Duration.ofSeconds(40));
            ensureProcessAlive(springBootProcess, springBootLog);

            int telnetPort = findFreePort();
            String routePattern = "/arthas/plain/**";
            String springbootCommand = "help mock;mock --serve --serve-route " + routePattern
                    + " --serve-target 127.0.0.1:" + backendPort;
            ProcessResult attachResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, springbootCommand, tempDir.resolve("springboot-attach.log"), Duration.ofSeconds(90));

            Assertions.assertEquals(0, attachResult.exitCode,
                    () -> "arthas-boot 附着/执行 springboot 命令失败，输出:\n" + attachResult.output);
            Assertions.assertFalse(attachResult.output.contains("command not found"),
                    () -> "springboot 命令未生效，输出:\n" + attachResult.output);
            Assertions.assertTrue(attachResult.output.contains("Console route ready: " + routePattern
                            + " -> 127.0.0.1:" + backendPort + " (spring-mvc, plain)"),
                    () -> "附着输出中未发现 mock --serve 注入成功痕迹:\n" + attachResult.output);

            String proxiedOutput = waitForHttpText(
                    new URL("http://127.0.0.1:" + appPort + "/arthas/plain/api/test?foo=bar"),
                    "GET /api/test?foo=bar", Duration.ofSeconds(20));
            Assertions.assertTrue(proxiedOutput.contains("GET /api/test?foo=bar"),
                    () -> "未通过 springboot 代理观察到后端响应:\n" + proxiedOutput);

            // 回归：重复注入同一路由时必须替换旧路由，不能报 Ambiguous mapping
            ProcessResult reinjectResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, springbootCommand,
                    tempDir.resolve("springboot-reinject.log"), Duration.ofSeconds(90));
            Assertions.assertEquals(0, reinjectResult.exitCode,
                    () -> "重复注入路由失败，输出:\n" + reinjectResult.output);
            Assertions.assertFalse(reinjectResult.output.contains("Ambiguous mapping"),
                    () -> "重复注入路由出现 Ambiguous mapping:\n" + reinjectResult.output);
            Assertions.assertTrue(reinjectResult.output.contains("Console route already served: " + routePattern),
                    () -> "重复注入路由未按幂等处理，输出:\n" + reinjectResult.output);

            String reproxiedOutput = waitForHttpText(
                    new URL("http://127.0.0.1:" + appPort + "/arthas/plain/api/test?foo=bar"),
                    "GET /api/test?foo=bar", Duration.ofSeconds(20));
            Assertions.assertTrue(reproxiedOutput.contains("GET /api/test?foo=bar"),
                    () -> "重复注入后代理转发失效:\n" + reproxiedOutput);

            ProcessResult stopResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "stop", tempDir.resolve("springboot-stop.log"), Duration.ofSeconds(60));
            Assertions.assertEquals(0, stopResult.exitCode,
                    () -> "stop 命令执行失败，输出:\n" + stopResult.output);
        } finally {
            if (backendServer != null) {
                backendServer.stop(0);
            }
            destroyProcess(springBootProcess);
            deleteRecursively(tempDir);
        }
    }

    @Test
    @DisplayName("使用 original 插件增强官方 arthas-core 后验证可 mock Spring CGLIB 代理并通过 --list 查看")
    void artifactRegressionShouldMockSpringCglibAndListIt() throws Exception {
        PreparedArtifact artifact = prepareEnhancedArtifact("arthas-spring-cglib-regression-");
        Path tempDir = artifact.tempDir;
        Process springBootProcess = null;
        try {
            int appPort = findFreePort();
            Path springBootLog = tempDir.resolve("spring-cglib-app.log");
            springBootProcess = launchSpringBootProxyTargetApp(artifact.moduleDir, springBootLog, appPort);
            String targetPid = processId(springBootProcess);

            waitForHttpText(new URL("http://127.0.0.1:" + appPort + "/sample"), "sample", Duration.ofSeconds(40));
            String proxyClassName = waitForHttpText(
                    new URL("http://127.0.0.1:" + appPort + "/mock/cglib/class-name"),
                    "CGLIB", Duration.ofSeconds(20));
            Assertions.assertTrue(proxyClassName.contains("CGLIB"),
                    () -> "未获得 CGLIB 代理类名:\n" + proxyClassName);
            String originalValue = waitForHttpText(
                    new URL("http://127.0.0.1:" + appPort + "/mock/cglib/value"),
                    "origin", Duration.ofSeconds(20));
            Assertions.assertTrue(originalValue.contains("origin"),
                    () -> "mock 前返回值不符合预期:\n" + originalValue);
            ensureProcessAlive(springBootProcess, springBootLog);

            int telnetPort = findFreePort();
            ProcessResult strictResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "options strict false", tempDir.resolve("spring-cglib-options.log"), Duration.ofSeconds(90));
            Assertions.assertEquals(0, strictResult.exitCode,
                    () -> "关闭 strict 模式失败，输出:\n" + strictResult.output);

            String mockCommand = "mock " + proxyClassName + " value -a '#this.returnObj=new java.lang.String(\"mock-cglib\")';"
                    + "mock --list";
            ProcessResult attachResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, mockCommand, tempDir.resolve("spring-cglib-attach.log"), Duration.ofSeconds(90));

            Assertions.assertEquals(0, attachResult.exitCode,
                    () -> "arthas-boot 附着/执行 Spring CGLIB mock 失败，输出:\n" + attachResult.output);
            Assertions.assertFalse(attachResult.output.contains("command not found"),
                    () -> "mock 命令未生效，输出:\n" + attachResult.output);
            Assertions.assertTrue(attachResult.output.contains("Active mocks:")
                            && attachResult.output.contains(ArthasSpringBootProxyTargetApp.CglibProxyTarget.class.getName() + "#value")
                            && attachResult.output.contains("strict=false"),
                    () -> "附着输出中未发现 Spring CGLIB mock 列表内容:\n" + attachResult.output);

            String mockedValue = waitForHttpText(
                    new URL("http://127.0.0.1:" + appPort + "/mock/cglib/debug-value"),
                    "mock-cglib", Duration.ofSeconds(20));
            Assertions.assertTrue(mockedValue.contains("mock-cglib"),
                    () -> "Spring CGLIB mock 后返回值不符合预期:\n" + mockedValue);

            ProcessResult stopResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "stop", tempDir.resolve("spring-cglib-stop.log"), Duration.ofSeconds(60));
            Assertions.assertEquals(0, stopResult.exitCode,
                    () -> "stop 命令执行失败，输出:\n" + stopResult.output);
        } finally {
            destroyProcess(springBootProcess);
            deleteRecursively(tempDir);
        }
    }

    @Test
    @DisplayName("使用 original 插件增强官方 arthas-core 后验证 mock -e 会抛出指定异常")
    void artifactRegressionShouldThrowMockedException() throws Exception {
        PreparedArtifact artifact = prepareEnhancedArtifact("arthas-mock-exception-regression-");
        Path tempDir = artifact.tempDir;
        Process springBootProcess = null;
        try {
            int appPort = findFreePort();
            Path springBootLog = tempDir.resolve("mock-exception-app.log");
            springBootProcess = launchSpringBootProxyTargetApp(artifact.moduleDir, springBootLog, appPort);
            String targetPid = processId(springBootProcess);

            waitForHttpText(new URL("http://127.0.0.1:" + appPort + "/sample"), "sample", Duration.ofSeconds(40));
            String originalValue = waitForHttpText(
                    new URL("http://127.0.0.1:" + appPort + "/mock/cglib/debug-value"), "origin",
                    Duration.ofSeconds(20));
            Assertions.assertTrue(originalValue.contains("origin"),
                    () -> "mock 前返回值不符合预期:\n" + originalValue);
            ensureProcessAlive(springBootProcess, springBootLog);

            int telnetPort = findFreePort();
            ProcessResult strictResult = runArthasBootCommand(tempDir, telnetPort, targetPid, "options strict false",
                    tempDir.resolve("mock-exception-options.log"), Duration.ofSeconds(90));
            Assertions.assertEquals(0, strictResult.exitCode,
                    () -> "关闭 strict 模式失败，输出:\n" + strictResult.output);

            String mockCommand = "mock " + ArthasSpringBootProxyTargetApp.CglibProxyTarget.class.getName()
                    + " value -e 'new java.lang.IllegalStateException(\"mock-exception\")';"
                    + "mock --list";
            ProcessResult attachResult = runArthasBootCommand(tempDir, telnetPort, targetPid, mockCommand,
                    tempDir.resolve("mock-exception-attach.log"), Duration.ofSeconds(90));

            Assertions.assertEquals(0, attachResult.exitCode,
                    () -> "arthas-boot 附着/执行 mock -e 失败，输出:\n" + attachResult.output);
            Assertions.assertFalse(attachResult.output.contains("command not found"),
                    () -> "mock 命令未生效，输出:\n" + attachResult.output);
            Assertions.assertTrue(attachResult.output.contains("Active mocks:")
                            && attachResult.output.contains("exception=new java.lang.IllegalStateException"),
                    () -> "mock -e 未进入生效列表:\n" + attachResult.output);

            String thrownBody = waitForHttpResponseText(
                    new URL("http://127.0.0.1:" + appPort + "/mock/cglib/debug-value"), 500, "mock-exception",
                    Duration.ofSeconds(20));
            Assertions.assertTrue(thrownBody.contains("java.lang.IllegalStateException:mock-exception"),
                    () -> "mock -e 未按预期抛出异常，响应体:\n" + thrownBody);

            ProcessResult stopResult = runArthasBootCommand(tempDir, telnetPort, targetPid, "stop",
                    tempDir.resolve("mock-exception-stop.log"), Duration.ofSeconds(60));
            Assertions.assertEquals(0, stopResult.exitCode,
                    () -> "stop 命令执行失败，输出:\n" + stopResult.output);
        } finally {
            destroyProcess(springBootProcess);
            deleteRecursively(tempDir);
        }
    }

    @Test
    @DisplayName("使用 original 插件增强官方 arthas-core 后验证可 mock Controller 的 List<T> 与 GenericListResult<T> 返回")
    void artifactRegressionShouldMockControllerGenericReturns() throws Exception {
        PreparedArtifact artifact = prepareEnhancedArtifact("arthas-controller-generic-regression-");
        Path tempDir = artifact.tempDir;
        Process springBootProcess = null;
        try {
            int appPort = findFreePort();
            Path springBootLog = tempDir.resolve("spring-controller-generic-app.log");
            springBootProcess = launchSpringBootProxyTargetApp(artifact.moduleDir, springBootLog, appPort);
            String targetPid = processId(springBootProcess);

            String controllerClassName = ArthasSpringBootProxyTargetApp.class.getName() + "$SampleController";

            String originalList = waitForHttpText(
                    new URL("http://127.0.0.1:" + appPort + "/mock/controller/list"),
                    "origin", Duration.ofSeconds(40));
            Assertions.assertTrue(originalList.contains("origin"),
                    () -> "mock 前 controller list 返回不符合预期:\n" + originalList);

            String originalGenericResult = waitForHttpText(
                    new URL("http://127.0.0.1:" + appPort + "/mock/controller/generic-list-result"),
                    "origin", Duration.ofSeconds(20));
            Assertions.assertTrue(originalGenericResult.contains("origin"),
                    () -> "mock 前 generic result 返回不符合预期:\n" + originalGenericResult);

            ensureProcessAlive(springBootProcess, springBootLog);

            int telnetPort = findFreePort();
            ProcessResult strictResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "options strict false",
                    tempDir.resolve("spring-controller-generic-options.log"), Duration.ofSeconds(90));
            Assertions.assertEquals(0, strictResult.exitCode,
                    () -> "关闭 strict 模式失败，输出:\n" + strictResult.output);

            String mockCommand = "mock " + controllerClassName + " controllerList"
                    + " -j '[{\"name\":\"controller-list\",\"child\":{\"city\":\"hangzhou\"}}]'"
                    + " -a '#this.returnObj=#json';"
                    + "mock " + controllerClassName + " controllerGenericListResult"
                    + " -j '{\"code\":\"200\",\"items\":[{\"name\":\"controller-generic\",\"child\":{\"city\":\"shenzhen\"}}]}'"
                    + " -a '#this.returnObj=#json';"
                    + "mock --list";
            ProcessResult attachResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, mockCommand,
                    tempDir.resolve("spring-controller-generic-attach.log"), Duration.ofSeconds(90));

            Assertions.assertEquals(0, attachResult.exitCode,
                    () -> "arthas-boot 附着/执行 controller 泛型 mock 失败，输出:\n" + attachResult.output);
            Assertions.assertFalse(attachResult.output.contains("command not found"),
                    () -> "mock 命令未生效，输出:\n" + attachResult.output);
            Assertions.assertTrue(attachResult.output.contains("Active mocks:")
                            && attachResult.output.contains(controllerClassName + "#controllerList")
                            && attachResult.output.contains(controllerClassName + "#controllerGenericListResult"),
                    () -> "附着输出中未发现 controller 泛型 mock 列表内容:\n" + attachResult.output);

            String mockedList = waitForHttpText(
                    new URL("http://127.0.0.1:" + appPort + "/mock/controller/list"),
                    "controller-list", Duration.ofSeconds(20));
            Assertions.assertTrue(mockedList.contains("controller-list") && mockedList.contains("hangzhou"),
                    () -> "mock 后 controller list 返回不符合预期:\n" + mockedList);

            String mockedGenericResult = waitForHttpText(
                    new URL("http://127.0.0.1:" + appPort + "/mock/controller/generic-list-result"),
                    "controller-generic", Duration.ofSeconds(20));
            Assertions.assertTrue(mockedGenericResult.contains("\"code\":\"200\"")
                            && mockedGenericResult.contains("controller-generic")
                            && mockedGenericResult.contains("shenzhen"),
                    () -> "mock 后 generic result 返回不符合预期:\n" + mockedGenericResult);

            ProcessResult stopResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "stop",
                    tempDir.resolve("spring-controller-generic-stop.log"), Duration.ofSeconds(60));
            Assertions.assertEquals(0, stopResult.exitCode,
                    () -> "stop 命令执行失败，输出:\n" + stopResult.output);
        } finally {
            destroyProcess(springBootProcess);
            deleteRecursively(tempDir);
        }
    }

    @Test
    @DisplayName("使用 original 插件增强官方 arthas-core 后验证 -b 覆盖返回值、-v 输出增强字节码、--clear 与 --clear-all 可还原")
    void artifactRegressionShouldMockBeforeReturnAndRestoreIt() throws Exception {
        PreparedArtifact artifact = prepareEnhancedArtifact("arthas-mock-before-regression-");
        Path tempDir = artifact.tempDir;
        Process springBootProcess = null;
        try {
            int appPort = findFreePort();
            Path springBootLog = tempDir.resolve("mock-before-app.log");
            springBootProcess = launchSpringBootProxyTargetApp(artifact.moduleDir, springBootLog, appPort);
            String targetPid = processId(springBootProcess);

            URL valueUrl = new URL("http://127.0.0.1:" + appPort + "/mock/cglib/value");
            waitForHttpText(new URL("http://127.0.0.1:" + appPort + "/sample"), "sample", Duration.ofSeconds(40));
            Assertions.assertTrue(waitForHttpText(valueUrl, "origin", Duration.ofSeconds(20)).contains("origin"),
                    "mock 前返回值不符合预期");
            ensureProcessAlive(springBootProcess, springBootLog);

            int telnetPort = findFreePort();
            ProcessResult strictResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "options strict false",
                    tempDir.resolve("mock-before-options.log"), Duration.ofSeconds(90));
            Assertions.assertEquals(0, strictResult.exitCode,
                    () -> "关闭 strict 模式失败，输出:\n" + strictResult.output);

            String targetClass = ArthasSpringBootProxyTargetApp.CglibProxyTarget.class.getName();
            String beforeCommand = "mock " + targetClass
                    + " value -v -b '#this.returnObj=new java.lang.String(\"mock-before\")';mock --list";
            ProcessResult beforeResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, beforeCommand,
                    tempDir.resolve("mock-before-attach.log"), Duration.ofSeconds(90));
            Assertions.assertEquals(0, beforeResult.exitCode,
                    () -> "执行 mock -b/-v 失败，输出:\n" + beforeResult.output);
            Assertions.assertFalse(beforeResult.output.contains("command not found"),
                    () -> "mock 命令未生效，输出:\n" + beforeResult.output);
            Assertions.assertTrue(beforeResult.output.contains("Enhanced class "),
                    () -> "-v 未输出增强后的字节码反编译结果:\n" + beforeResult.output);
            Assertions.assertTrue(beforeResult.output.contains("Active mocks:")
                            && beforeResult.output.contains(targetClass + "#value"),
                    () -> "mock --list 未包含 -b 规则:\n" + beforeResult.output);

            String mockedValue = waitForHttpText(valueUrl, "mock-before", Duration.ofSeconds(20));
            Assertions.assertTrue(mockedValue.contains("mock-before"),
                    () -> "-b 返回值覆盖未对真实调用生效:\n" + mockedValue);

            ProcessResult clearResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid,
                    "mock " + targetClass + " value --clear;mock --list",
                    tempDir.resolve("mock-before-clear.log"), Duration.ofSeconds(90));
            Assertions.assertEquals(0, clearResult.exitCode,
                    () -> "mock --clear 执行失败，输出:\n" + clearResult.output);
            Assertions.assertTrue(clearResult.output.contains("No active mocks."),
                    () -> "--clear 之后规则列表未清空:\n" + clearResult.output);
            String restoredValue = waitForHttpText(valueUrl, "origin", Duration.ofSeconds(20));
            Assertions.assertTrue(restoredValue.contains("origin"),
                    () -> "--clear 之后方法行为未还原:\n" + restoredValue);

            ProcessResult clearAllResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid,
                    "mock " + targetClass + " value -b '#this.returnObj=new java.lang.String(\"mock-again\")';"
                            + "mock --clear-all;mock --list",
                    tempDir.resolve("mock-before-clear-all.log"), Duration.ofSeconds(90));
            Assertions.assertEquals(0, clearAllResult.exitCode,
                    () -> "mock --clear-all 执行失败，输出:\n" + clearAllResult.output);
            Assertions.assertTrue(clearAllResult.output.contains("No active mocks."),
                    () -> "--clear-all 之后规则列表未清空:\n" + clearAllResult.output);
            String afterClearAll = waitForHttpText(valueUrl, "origin", Duration.ofSeconds(20));
            Assertions.assertTrue(afterClearAll.contains("origin"),
                    () -> "--clear-all 之后方法行为未还原:\n" + afterClearAll);

            ProcessResult stopResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "stop", tempDir.resolve("mock-before-stop.log"),
                    Duration.ofSeconds(60));
            Assertions.assertEquals(0, stopResult.exitCode,
                    () -> "stop 命令执行失败，输出:\n" + stopResult.output);
        } finally {
            destroyProcess(springBootProcess);
            deleteRecursively(tempDir);
        }
    }

    @Test
    @DisplayName("使用 original 插件增强官方 arthas-core 后验证 --regex 可按正则批量匹配类与方法")
    void artifactRegressionShouldMockWithRegexMatch() throws Exception {
        PreparedArtifact artifact = prepareEnhancedArtifact("arthas-mock-regex-regression-");
        Path tempDir = artifact.tempDir;
        Process mathGameProcess = null;
        try {
            Path mathGameLog = tempDir.resolve("math-game-regex.log");
            mathGameProcess = launchMathGame(tempDir, mathGameLog);
            String targetPid = processId(mathGameProcess);

            waitForLogGrowth(mathGameLog, 1, Duration.ofSeconds(20));

            int telnetPort = findFreePort();
            ProcessResult strictResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "options strict false",
                    tempDir.resolve("mock-regex-options.log"), Duration.ofSeconds(90));
            Assertions.assertEquals(0, strictResult.exitCode,
                    () -> "关闭 strict 模式失败，输出:\n" + strictResult.output);

            String mockCommand = "mock demo.MathGame prime.* --regex"
                    + " -b '#this.returnObj=@java.util.Arrays@asList(99991,99989)';mock --list";
            ProcessResult attachResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, mockCommand,
                    tempDir.resolve("mock-regex-attach.log"), Duration.ofSeconds(90));

            Assertions.assertEquals(0, attachResult.exitCode,
                    () -> "执行 mock --regex 失败，输出:\n" + attachResult.output);
            Assertions.assertFalse(attachResult.output.contains("command not found"),
                    () -> "mock 命令未生效，输出:\n" + attachResult.output);
            Assertions.assertTrue(attachResult.output.contains("Active mocks:")
                            && attachResult.output.contains("demo.MathGame#primeFactors"),
                    () -> "--regex 未按正则匹配到目标方法:\n" + attachResult.output);

            ProcessResult clearAllResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "mock --clear-all;mock --list",
                    tempDir.resolve("mock-regex-clear-all.log"), Duration.ofSeconds(90));
            Assertions.assertEquals(0, clearAllResult.exitCode,
                    () -> "mock --clear-all 执行失败，输出:\n" + clearAllResult.output);
            Assertions.assertTrue(clearAllResult.output.contains("No active mocks."),
                    () -> "--regex 安装的规则未被 --clear-all 清理:\n" + clearAllResult.output);

            ProcessResult stopResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "stop", tempDir.resolve("mock-regex-stop.log"),
                    Duration.ofSeconds(60));
            Assertions.assertEquals(0, stopResult.exitCode,
                    () -> "stop 命令执行失败，输出:\n" + stopResult.output);
        } finally {
            destroyProcess(mathGameProcess);
            deleteRecursively(tempDir);
        }
    }

    @Test
    @DisplayName("使用 original 插件增强官方 arthas-core 后验证可改写入参继续执行并可用 @type 构造多态返回值")
    void artifactRegressionShouldRewriteArgumentAndBuildPolymorphicJson() throws Exception {
        PreparedArtifact artifact = prepareEnhancedArtifact("arthas-mock-params-regression-");
        Path tempDir = artifact.tempDir;
        Process springBootProcess = null;
        try {
            int appPort = findFreePort();
            Path springBootLog = tempDir.resolve("mock-params-app.log");
            springBootProcess = launchSpringBootProxyTargetApp(artifact.moduleDir, springBootLog, appPort);
            String targetPid = processId(springBootProcess);

            waitForHttpText(new URL("http://127.0.0.1:" + appPort + "/sample"), "sample", Duration.ofSeconds(40));
            URL echoUrl = new URL("http://127.0.0.1:" + appPort + "/mock/param/echo?name=origin");
            URL animalUrl = new URL("http://127.0.0.1:" + appPort + "/mock/animal");
            Assertions.assertTrue(waitForHttpText(echoUrl, "hello:origin", Duration.ofSeconds(20)).contains("hello:origin"),
                    "mock 前入参回显不符合预期");
            Assertions.assertTrue(waitForHttpText(animalUrl, "origin", Duration.ofSeconds(20)).contains("origin"),
                    "mock 前多态返回值不符合预期");
            ensureProcessAlive(springBootProcess, springBootLog);

            int telnetPort = findFreePort();
            ProcessResult strictResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "options strict false",
                    tempDir.resolve("mock-params-options.log"), Duration.ofSeconds(90));
            Assertions.assertEquals(0, strictResult.exitCode,
                    () -> "关闭 strict 模式失败，输出:\n" + strictResult.output);

            String paramCommand = "mock " + ArthasSpringBootProxyTargetApp.ParamTarget.class.getName()
                    + " greet -b '#this.params[0]=new java.lang.String(\"patched\"),#this.skip=false';mock --list";
            ProcessResult paramResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, paramCommand,
                    tempDir.resolve("mock-params-attach.log"), Duration.ofSeconds(90));
            Assertions.assertEquals(0, paramResult.exitCode,
                    () -> "执行入参改写 mock 失败，输出:\n" + paramResult.output);
            Assertions.assertTrue(paramResult.output.contains("Active mocks:")
                            && paramResult.output.contains(ArthasSpringBootProxyTargetApp.ParamTarget.class.getName() + "#greet"),
                    () -> "入参改写规则未进入列表:\n" + paramResult.output);

            String rewritten = waitForHttpText(echoUrl, "hello:patched", Duration.ofSeconds(20));
            Assertions.assertTrue(rewritten.contains("hello:patched"),
                    () -> "改写入参后方法未继续执行真实逻辑:\n" + rewritten);

            String dogClass = ArthasSpringBootProxyTargetApp.Dog.class.getName();
            String animalCommand = "mock " + ArthasSpringBootProxyTargetApp.AnimalService.class.getName()
                    + " loadAnimal -j '{\"@type\":\"" + dogClass + "\",\"name\":\"lucky\",\"breed\":\"corgi\"}'"
                    + " -a '#this.returnObj=#json';mock --list";
            ProcessResult animalResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, animalCommand,
                    tempDir.resolve("mock-animal-attach.log"), Duration.ofSeconds(90));
            Assertions.assertEquals(0, animalResult.exitCode,
                    () -> "执行 @type 多态 mock 失败，输出:\n" + animalResult.output);
            Assertions.assertFalse(animalResult.output.contains("command not found"),
                    () -> "mock 命令未生效，输出:\n" + animalResult.output);

            String polymorphic = waitForHttpText(animalUrl, "corgi", Duration.ofSeconds(20));
            Assertions.assertTrue(polymorphic.contains("lucky") && polymorphic.contains("corgi"),
                    () -> "@type 多态返回值未生效（应以 Dog 子类序列化）:\n" + polymorphic);

            ProcessResult stopResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "stop", tempDir.resolve("mock-params-stop.log"),
                    Duration.ofSeconds(60));
            Assertions.assertEquals(0, stopResult.exitCode,
                    () -> "stop 命令执行失败，输出:\n" + stopResult.output);
        } finally {
            destroyProcess(springBootProcess);
            deleteRecursively(tempDir);
        }
    }

    @Test
    @DisplayName("使用 original 插件增强官方 arthas-core 后验证 mock --serve --encrypt 默认路由可按 AES 加解密转发")
    void artifactRegressionShouldProxyWithEncryptionOnDefaultRoute() throws Exception {
        PreparedArtifact artifact = prepareEnhancedArtifact("arthas-springboot-encrypt-regression-");
        Path tempDir = artifact.tempDir;
        Process springBootProcess = null;
        HttpServer backendServer = null;
        try {
            int backendPort = findFreePort();
            backendServer = startEchoServer(backendPort);

            int appPort = findFreePort();
            Path springBootLog = tempDir.resolve("spring-boot-encrypt-app.log");
            springBootProcess = launchSpringBootProxyTargetApp(artifact.moduleDir, springBootLog, appPort);
            String targetPid = processId(springBootProcess);

            waitForHttpText(new URL("http://127.0.0.1:" + appPort + "/sample"), "sample", Duration.ofSeconds(40));
            ensureProcessAlive(springBootProcess, springBootLog);

            int telnetPort = findFreePort();
            String springbootCommand = "mock --serve --serve-target 127.0.0.1:" + backendPort
                    + " --encrypt --encrypt-secret arthas:0123456789abcdef";
            ProcessResult attachResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, springbootCommand,
                    tempDir.resolve("springboot-encrypt-attach.log"), Duration.ofSeconds(90));

            Assertions.assertEquals(0, attachResult.exitCode,
                    () -> "arthas-boot 附着/执行 springboot 加密代理失败，输出:\n" + attachResult.output);
            Assertions.assertTrue(attachResult.output.contains(
                            "Console route ready: /arthas/** -> 127.0.0.1:" + backendPort
                                    + " (spring-mvc, AES/CBC/PKCS5Padding)"),
                    () -> "默认路由未注入成功:\n" + attachResult.output);

            String decrypted = waitForEncryptedProxyText(
                    new URL("http://127.0.0.1:" + appPort + "/arthas/api/test?foo=bar"),
                    "arthas", "0123456789abcdef", "GET /api/test?foo=bar", Duration.ofSeconds(20));
            Assertions.assertTrue(decrypted.contains("GET /api/test?foo=bar"),
                    () -> "加密代理响应解密后与后端回显不一致:\n" + decrypted);

            ProcessResult stopResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "stop", tempDir.resolve("springboot-encrypt-stop.log"),
                    Duration.ofSeconds(60));
            Assertions.assertEquals(0, stopResult.exitCode,
                    () -> "stop 命令执行失败，输出:\n" + stopResult.output);
        } finally {
            if (backendServer != null) {
                backendServer.stop(0);
            }
            destroyProcess(springBootProcess);
            deleteRecursively(tempDir);
        }
    }

    @Test
    @DisplayName("使用 original 插件增强官方 arthas-core 后验证 --trace-id 的 #traceId 变量与 --when 多规则按 traceId 分流")
    void artifactRegressionShouldSwitchMockCaseByTraceId() throws Exception {
        PreparedArtifact artifact = prepareEnhancedArtifact("arthas-vtrace-regression-");
        Path tempDir = artifact.tempDir;
        Process springBootProcess = null;
        try {
            int appPort = findFreePort();
            Path springBootLog = tempDir.resolve("vtrace-app.log");
            springBootProcess = launchSpringBootProxyTargetApp(artifact.moduleDir, springBootLog, appPort);
            String targetPid = processId(springBootProcess);

            waitForHttpText(new URL("http://127.0.0.1:" + appPort + "/sample"), "sample", Duration.ofSeconds(40));
            URL plainUrl = new URL("http://127.0.0.1:" + appPort + "/mock/trace/value");
            URL traceAUrl = new URL("http://127.0.0.1:" + appPort + "/mock/trace/value?trace=aaaa-1");
            URL traceBUrl = new URL("http://127.0.0.1:" + appPort + "/mock/trace/value?trace=bbbb-2");
            URL traceCUrl = new URL("http://127.0.0.1:" + appPort + "/mock/trace/value?trace=cccc-3");
            Assertions.assertTrue(waitForHttpText(plainUrl, "origin", Duration.ofSeconds(20)).contains("origin"),
                    "mock 前返回值不符合预期");
            ensureProcessAlive(springBootProcess, springBootLog);

            int telnetPort = findFreePort();
            ProcessResult strictResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "options strict false",
                    tempDir.resolve("vtrace-options.log"), Duration.ofSeconds(90));
            Assertions.assertEquals(0, strictResult.exitCode,
                    () -> "关闭 strict 模式失败，输出:\n" + strictResult.output);

            String traceTarget = ArthasSpringBootProxyTargetApp.TraceTarget.class.getName();
            String mockCommand = "mock --trace-id;"
                    + "mock " + traceTarget + " value --trace-id --when '#traceId.startsWith(\"aaaa\")'"
                    + " -a '#this.returnObj=new java.lang.String(\"case-aaaa\")';"
                    + "mock " + traceTarget + " value --trace-id --when '#traceId.startswith(\"bbbb\")'"
                    + " -a '#this.returnObj=new java.lang.String(\"case-bbbb\")';"
                    + "mock --list";
            ProcessResult mockResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, mockCommand,
                    tempDir.resolve("vtrace-attach.log"), Duration.ofSeconds(90));

            Assertions.assertEquals(0, mockResult.exitCode,
                    () -> "执行 mock --trace-id / --when 规则失败，输出:\n" + mockResult.output);
            Assertions.assertFalse(mockResult.output.contains("command not found"),
                    () -> "mock 命令未生效，输出:\n" + mockResult.output);
            Assertions.assertTrue(mockResult.output.contains("mdc key") && mockResult.output.contains("resolved"),
                    () -> "mock --trace-id 未输出 #traceId 解析结果:\n" + mockResult.output);
            Assertions.assertTrue(mockResult.output.contains("MDC(slf4j)"),
                    () -> "mock --trace-id 未输出 MDC 探测结果:\n" + mockResult.output);
            Assertions.assertTrue(mockResult.output.contains("rule 1/2")
                            && mockResult.output.contains("rule 2/2")
                            && mockResult.output.contains("when=#traceId.startsWith(\"aaaa\")")
                            && mockResult.output.contains("traceId=on"),
                    () -> "同一方法的 --when 规则或 traceId=on 标记未列出:\n" + mockResult.output);

            Assertions.assertTrue(waitForHttpText(traceAUrl, "case-aaaa", Duration.ofSeconds(20)).contains("case-aaaa"),
                    "traceId 以 aaaa 开头时未命中第一条规则");
            Assertions.assertTrue(waitForHttpText(traceBUrl, "case-bbbb", Duration.ofSeconds(20)).contains("case-bbbb"),
                    "traceId 以 bbbb 开头时未命中第二条规则");
            Assertions.assertTrue(waitForHttpText(traceCUrl, "origin", Duration.ofSeconds(20)).contains("origin"),
                    "traceId 不匹配任何条件时应执行原始逻辑");

            String whenBeforeCommand = "mock " + traceTarget + " value --clear;"
                    + "mock " + traceTarget + " value --trace-id --when '#traceId.startsWith(\"kkkk\")'"
                    + " -b '#this.returnObj=new java.lang.String(\"before-case\")';mock --list";
            ProcessResult whenBeforeResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, whenBeforeCommand,
                    tempDir.resolve("vtrace-before.log"), Duration.ofSeconds(90));
            Assertions.assertEquals(0, whenBeforeResult.exitCode,
                    () -> "执行 --when + -b 规则失败，输出:\n" + whenBeforeResult.output);
            Assertions.assertTrue(whenBeforeResult.output.contains("when=#traceId.startsWith(\"kkkk\")"),
                    () -> "--when 与 -b 组合未被识别为条件规则:\n" + whenBeforeResult.output);
            URL traceKUrl = new URL("http://127.0.0.1:" + appPort + "/mock/trace/value?trace=kkkk-1");
            URL traceZUrl = new URL("http://127.0.0.1:" + appPort + "/mock/trace/value?trace=zzzz-9");
            Assertions.assertTrue(waitForHttpText(traceKUrl, "before-case", Duration.ofSeconds(20))
                            .contains("before-case"),
                    "--when 命中时 -b 未生效（方法体应被跳过并返回 before-case）");
            Assertions.assertTrue(waitForHttpText(traceZUrl, "origin", Duration.ofSeconds(20)).contains("origin"),
                    "--when 与 -b 组合下条件不命中时应执行原始逻辑");

            String traceEchoCommand = "mock " + traceTarget + " value --clear;"
                    + "mock " + traceTarget + " value --trace-id -a '#this.returnObj=\"trace=\"+#this.traceId';mock --list";
            ProcessResult traceEchoResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, traceEchoCommand,
                    tempDir.resolve("vtrace-echo.log"), Duration.ofSeconds(90));
            Assertions.assertEquals(0, traceEchoResult.exitCode,
                    () -> "执行 traceId 回显规则失败，输出:\n" + traceEchoResult.output);
            Assertions.assertTrue(waitForHttpText(traceCUrl, "trace=cccc-3", Duration.ofSeconds(20))
                            .contains("trace=cccc-3"),
                    "-a 表达式里拿不到 #this.traceId");

            ProcessResult stopResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "mock --clear-all;stop", tempDir.resolve("vtrace-stop.log"),
                    Duration.ofSeconds(60));
            Assertions.assertEquals(0, stopResult.exitCode,
                    () -> "stop 命令执行失败，输出:\n" + stopResult.output);
        } finally {
            destroyProcess(springBootProcess);
            deleteRecursively(tempDir);
        }
    }

    @Test
    @DisplayName("真实 attach 下 --list 返回规则 id，可按 id 关闭 / 打开 / 删除整条规则")
    void artifactRegressionShouldToggleRulesByRuleId() throws Exception {
        PreparedArtifact artifact = prepareEnhancedArtifact("arthas-rule-id-");
        Path tempDir = artifact.tempDir;
        Process springBootProcess = null;
        try {
            int appPort = findFreePort();
            springBootProcess = launchSpringBootProxyTargetApp(artifact.moduleDir,
                    tempDir.resolve("rule-id-app.log"), appPort);
            String targetPid = processId(springBootProcess);
            waitForHttpText(new URL("http://127.0.0.1:" + appPort + "/sample"), "sample", Duration.ofSeconds(40));

            URL traceAUrl = new URL("http://127.0.0.1:" + appPort + "/mock/trace/value?trace=aaaa-1");
            URL traceBUrl = new URL("http://127.0.0.1:" + appPort + "/mock/trace/value?trace=bbbb-2");
            int telnetPort = findFreePort();
            ProcessResult strictResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "options strict false",
                    tempDir.resolve("rule-id-options.log"), Duration.ofSeconds(90));
            Assertions.assertEquals(0, strictResult.exitCode,
                    () -> "关闭 strict 模式失败，输出:\n" + strictResult.output);

            String traceTarget = ArthasSpringBootProxyTargetApp.TraceTarget.class.getName();
            ProcessResult installResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid,
                    "mock " + traceTarget + " value --trace-id --when '#traceId.startsWith(\"aaaa\")'"
                            + " -a '#this.returnObj=new java.lang.String(\"case-aaaa\")';"
                            + "mock " + traceTarget + " value --trace-id --when '#traceId.startswith(\"bbbb\")'"
                            + " -a '#this.returnObj=new java.lang.String(\"case-bbbb\")';"
                            + "mock --list",
                    tempDir.resolve("rule-id-install.log"), Duration.ofSeconds(90));
            Assertions.assertEquals(0, installResult.exitCode,
                    () -> "安装两条规则失败，输出:\n" + installResult.output);
            Assertions.assertTrue(waitForHttpText(traceAUrl, "case-aaaa", Duration.ofSeconds(20))
                    .contains("case-aaaa"), "安装后 aaaa 规则应命中");

            long idA = ruleIdFrom(installResult.output, "rule 1/2");
            long idB = ruleIdFrom(installResult.output, "rule 2/2");
            Assertions.assertTrue(idA > 0 && idB > 0 && idA != idB,
                    () -> "--list 里应给出两条规则各自的 id，实际输出:\n" + installResult.output);

            ProcessResult disableResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "mock --disable " + idA + ";mock --list",
                    tempDir.resolve("rule-id-disable.log"), Duration.ofSeconds(90));
            Assertions.assertTrue(disableResult.output.contains("Rule #" + idA + " disabled."),
                    () -> "--disable 未确认，输出:\n" + disableResult.output);
            Assertions.assertTrue(disableResult.output.contains("#" + idA + " ")
                            && disableResult.output.contains("enabled=false"),
                    () -> "--list 未把该规则标成 enabled=false，输出:\n" + disableResult.output);
            Assertions.assertTrue(waitForHttpText(traceAUrl, "origin", Duration.ofSeconds(20)).contains("origin"),
                    "关闭后 aaaa 规则不应再生效");
            Assertions.assertTrue(waitForHttpText(traceBUrl, "case-bbbb", Duration.ofSeconds(20))
                    .contains("case-bbbb"), "关闭一条规则不应影响另一条");

            ProcessResult enableResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "mock --enable " + idA,
                    tempDir.resolve("rule-id-enable.log"), Duration.ofSeconds(90));
            Assertions.assertTrue(enableResult.output.contains("Rule #" + idA + " enabled."),
                    () -> "--enable 未确认，输出:\n" + enableResult.output);
            Assertions.assertTrue(waitForHttpText(traceAUrl, "case-aaaa", Duration.ofSeconds(20))
                    .contains("case-aaaa"), "重新打开后 aaaa 规则应再次命中");

            ProcessResult removeResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "mock --remove " + idB + ";mock --list",
                    tempDir.resolve("rule-id-remove.log"), Duration.ofSeconds(90));
            Assertions.assertTrue(removeResult.output.contains("Rule #" + idB + " removed."),
                    () -> "--remove 未确认，输出:\n" + removeResult.output);
            Assertions.assertFalse(removeResult.output.contains("rule 2/2"),
                    () -> "删除后 --list 不应再有第二条规则，输出:\n" + removeResult.output);
            Assertions.assertTrue(waitForHttpText(traceBUrl, "origin", Duration.ofSeconds(20)).contains("origin"),
                    "删除后 bbbb 规则不应再生效");

            ProcessResult stopResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "mock --clear-all;stop", tempDir.resolve("rule-id-stop.log"),
                    Duration.ofSeconds(60));
            Assertions.assertEquals(0, stopResult.exitCode,
                    () -> "stop 命令执行失败，输出:\n" + stopResult.output);
        } finally {
            destroyProcess(springBootProcess);
            deleteRecursively(tempDir);
        }
    }

    @Test
    @DisplayName("重复规则检测（真实 attach）：同条件重复装只留一条，换动作是 replaced，兜底规则会清理旧规则")
    void artifactRegressionShouldReportDuplicateRules() throws Exception {
        PreparedArtifact artifact = prepareEnhancedArtifact("arthas-dup-rule-");
        Path tempDir = artifact.tempDir;
        Process springBootProcess = null;
        try {
            int appPort = findFreePort();
            springBootProcess = launchSpringBootProxyTargetApp(artifact.moduleDir,
                    tempDir.resolve("dup-rule-app.log"), appPort);
            String targetPid = processId(springBootProcess);
            waitForHttpText(new URL("http://127.0.0.1:" + appPort + "/sample"), "sample", Duration.ofSeconds(40));

            URL traceAUrl = new URL("http://127.0.0.1:" + appPort + "/mock/trace/value?trace=aaaa-1");
            int telnetPort = findFreePort();
            ProcessResult optionsResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "options strict false",
                    tempDir.resolve("dup-rule-options.log"), Duration.ofSeconds(90));
            Assertions.assertEquals(0, optionsResult.exitCode,
                    () -> "关闭 strict 模式失败，输出:\n" + optionsResult.output);

            String traceTarget = ArthasSpringBootProxyTargetApp.TraceTarget.class.getName();
            String rule = "mock " + traceTarget + " value --trace-id --when '#traceId.startsWith(\"aaaa\")'";
            ProcessResult installResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid,
                    rule + " -a '#this.returnObj=new java.lang.String(\"case-aaaa\")';"
                            + rule + " -a '#this.returnObj=new java.lang.String(\"case-aaaa\")';"
                            + "mock --list;"
                            + rule + " -a '#this.returnObj=new java.lang.String(\"case-aaaa-2\")';"
                            + "mock --list;"
                            + "mock " + traceTarget + " value -a '#this.returnObj=new java.lang.String(\"fallback\")';"
                            + "mock --list",
                    tempDir.resolve("dup-rule-install.log"), Duration.ofSeconds(120));
            Assertions.assertEquals(0, installResult.exitCode,
                    () -> "查重用例执行失败，输出:\n" + installResult.output);

            String output = installResult.output;
            Assertions.assertTrue(output.contains("added") && output.contains("already exists"),
                    () -> "重复安装同一条件应提示 already exists，实际输出:\n" + output);
            Assertions.assertTrue(output.contains("replaced") && output.contains("action updated"),
                    () -> "同条件换动作应提示 replaced，实际输出:\n" + output);
            Assertions.assertTrue(output.contains("cleared 1 previous rule"),
                    () -> "兜底规则应提示清掉旧规则，实际输出:\n" + output);
            int listStart = output.lastIndexOf("Active mocks:");
            Assertions.assertTrue(listStart > 0, () -> "--list 应该有规则输出，实际输出:\n" + output);
            String fallbackList = output.substring(listStart);
            long fallbackRuleCount = fallbackList.lines().filter(line -> RULE_ID_PATTERN.matcher(line).find()).count();
            Assertions.assertEquals(1, fallbackRuleCount,
                    () -> "兜底规则装完后该方法应只剩一条规则，实际输出:\n" + fallbackList);
            Assertions.assertFalse(fallbackList.contains("rule 1/2"),
                    () -> "兜底规则装完后不应残留两条规则，实际输出:\n" + fallbackList);
            Assertions.assertTrue(waitForHttpText(traceAUrl, "fallback", Duration.ofSeconds(20))
                    .contains("fallback"), "兜底规则应接管该方法的返回值");

            ProcessResult stopResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "mock --clear-all;stop", tempDir.resolve("dup-rule-stop.log"),
                    Duration.ofSeconds(60));
            Assertions.assertEquals(0, stopResult.exitCode,
                    () -> "stop 命令执行失败，输出:\n" + stopResult.output);
        } finally {
            destroyProcess(springBootProcess);
            deleteRecursively(tempDir);
        }
    }

    /** 从 --list 输出里取出某条规则的 id，例如 "#12 ...TraceTarget#value[rule 1/2] ..."。 */    private static long ruleIdFrom(String output, String ruleMarker) {
        for (String line : output.split("\n")) {
            int index = line.indexOf(ruleMarker);
            if (index < 0) {
                continue;
            }
            Matcher idMatcher = RULE_ID_PATTERN.matcher(line);
            if (idMatcher.find()) {
                return Long.parseLong(idMatcher.group(1));
            }
        }
        throw new AssertionError("未从 --list 输出中找到 " + ruleMarker + " 的 id:\n" + output);
    }

    private static final java.util.regex.Pattern RULE_ID_PATTERN =
            java.util.regex.Pattern.compile("#(\\d+)\\s+\\S+#");

    @Test
    @DisplayName("mock --serve 路由可列出、可撤销，与既有请求映射冲突时明确报错且不覆盖应用映射")
    void artifactRegressionShouldListRemoveAndRejectConflictingProxyRoute() throws Exception {
        PreparedArtifact artifact = prepareEnhancedArtifact("arthas-springboot-route-lifecycle-");
        Path tempDir = artifact.tempDir;
        Process springBootProcess = null;
        HttpServer backendServer = null;
        try {
            int backendPort = findFreePort();
            backendServer = startEchoServer(backendPort);

            int appPort = findFreePort();
            Path springBootLog = tempDir.resolve("route-lifecycle-app.log");
            springBootProcess = launchSpringBootProxyTargetApp(artifact.moduleDir, springBootLog, appPort);
            String targetPid = processId(springBootProcess);

            waitForHttpText(new URL("http://127.0.0.1:" + appPort + "/sample"), "sample", Duration.ofSeconds(40));
            ensureProcessAlive(springBootProcess, springBootLog);

            int telnetPort = findFreePort();
            String routePattern = "/arthas/lifecycle/**";
            URL routedUrl = new URL("http://127.0.0.1:" + appPort + "/arthas/lifecycle/api/lifecycle");
            String installCommand = "mock --serve --serve-route " + routePattern
                    + " --serve-target 127.0.0.1:" + backendPort + ";mock --list";
            ProcessResult installResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, installCommand,
                    tempDir.resolve("route-lifecycle-install.log"), Duration.ofSeconds(90));
            Assertions.assertEquals(0, installResult.exitCode,
                    () -> "注入或列出路由失败，输出:\n" + installResult.output);
            Assertions.assertTrue(installResult.output.contains("Console route ready: " + routePattern),
                    () -> "未看到注入成功提示:\n" + installResult.output);
            Assertions.assertTrue(
                    installResult.output.contains(routePattern + " -> 127.0.0.1:" + backendPort + " (spring-mvc, plain)"),
                    () -> "--list 未列出注入的路由:\n" + installResult.output);
            Assertions.assertTrue(waitForHttpText(routedUrl, "GET /api/lifecycle", Duration.ofSeconds(20))
                            .contains("GET /api/lifecycle"),
                    "注入后代理未生效");

            ProcessResult conflictResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid,
                    "mock --serve --serve-route /conflict/** --serve-target 127.0.0.1:" + backendPort,
                    tempDir.resolve("route-lifecycle-conflict.log"), Duration.ofSeconds(90));
            Assertions.assertFalse(conflictResult.output.contains("command not found"),
                    () -> "springboot 命令未生效:\n" + conflictResult.output);
            Assertions.assertTrue(
                    conflictResult.output.contains("conflicts with an existing Spring MVC mapping"),
                    () -> "与既有映射冲突时未给出明确提示:\n" + conflictResult.output);
            Assertions.assertTrue(waitForHttpText(new URL("http://127.0.0.1:" + appPort + "/conflict/ping"),
                            "app-route", Duration.ofSeconds(20)).contains("app-route"),
                    "冲突后应用原有映射被破坏");

            ProcessResult removeResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid,
                    "mock --serve-off",
                    tempDir.resolve("route-lifecycle-remove.log"), Duration.ofSeconds(90));
            Assertions.assertTrue(removeResult.output.contains("Removed 1 console route(s)."),
                    () -> "撤销路由失败:\n" + removeResult.output);
            Assertions.assertEquals(404, waitForHttpStatus(routedUrl, 404, Duration.ofSeconds(20)),
                    "撤销后该路径不应再被转发");

            ProcessResult listAfterRemove = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "mock --list",
                    tempDir.resolve("route-lifecycle-list2.log"), Duration.ofSeconds(90));
            Assertions.assertFalse(listAfterRemove.output.contains(routePattern),
                    () -> "撤销后 --list 仍在列出该路由:\n" + listAfterRemove.output);

            ProcessResult removeAllResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "mock --serve-off",
                    tempDir.resolve("route-lifecycle-remove-all.log"), Duration.ofSeconds(90));
            Assertions.assertTrue(removeAllResult.output.contains("No console route to remove."),
                    () -> "--remove-all 输出不符合预期:\n" + removeAllResult.output);

            ProcessResult stopResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "stop", tempDir.resolve("route-lifecycle-stop.log"),
                    Duration.ofSeconds(60));
            Assertions.assertEquals(0, stopResult.exitCode,
                    () -> "stop 命令执行失败，输出:\n" + stopResult.output);
        } finally {
            if (backendServer != null) {
                backendServer.stop(0);
            }
            destroyProcess(springBootProcess);
            deleteRecursively(tempDir);
        }
    }

    @Test
    @DisplayName("同一次真机会话里 mock 与 Arthas 原生 watch/trace 串联：watch 看到 mock 值，trace 看到 mock advice")
    void artifactRegressionShouldChainMockWithWatchAndTrace() throws Exception {
        PreparedArtifact artifact = prepareEnhancedArtifact("arthas-mock-watch-chain-");
        Path tempDir = artifact.tempDir;
        Process springBootProcess = null;
        try {
            int appPort = findFreePort();
            Path appLog = tempDir.resolve("chain-app.log");
            springBootProcess = launchSpringBootProxyTargetApp(artifact.moduleDir, appLog, appPort);
            String targetPid = processId(springBootProcess);
            waitForHttpText(new URL("http://127.0.0.1:" + appPort + "/sample"), "sample", Duration.ofSeconds(40));
            ensureProcessAlive(springBootProcess, appLog);

            int telnetPort = findFreePort();
            String traceTarget = ArthasSpringBootProxyTargetApp.TraceTarget.class.getName();
            URL endpoint = new URL("http://127.0.0.1:" + appPort + "/mock/trace/value?trace=chain");
            String installCommand = "options strict false;"
                    + "mock " + traceTarget + " value -a '#this.returnObj=new java.lang.String(\"mocked\")';"
                    + "mock --trace-id;mock --list";
            ProcessResult installResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, installCommand,
                    tempDir.resolve("chain-install.log"), Duration.ofSeconds(90));
            Assertions.assertEquals(0, installResult.exitCode,
                    () -> "安装 mock 失败，输出:\n" + installResult.output);
            Assertions.assertTrue(installResult.output.contains("MDC(slf4j)") && installResult.output.contains("resolved"),
                    () -> "mock --trace-id 未在同一会话中输出探测结果:\n" + installResult.output);
            Assertions.assertTrue(waitForHttpText(endpoint, "mocked", Duration.ofSeconds(20)).contains("mocked"),
                    "mock 未生效");

            Thread watchTrigger = new Thread(() -> triggerAfterDelay(endpoint, 1, 4000L));
            watchTrigger.start();
            ProcessResult watchResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid,
                    "watch " + traceTarget + " value '{params, returnObj}' -x 2 -n 1",
                    tempDir.resolve("chain-watch.log"), Duration.ofSeconds(90));
            watchTrigger.join();
            Assertions.assertEquals(0, watchResult.exitCode,
                    () -> "watch 在同一会话中执行失败，输出:\n" + watchResult.output);
            Assertions.assertTrue(watchResult.output.contains("Affect(class count: 1 , method count: 1)"),
                    () -> "watch 未成功增强目标方法，输出:\n" + watchResult.output);
            Assertions.assertTrue(watchResult.output.contains("@String[mocked]"),
                    () -> "watch 未观察到 mock 之后的返回值，说明 mock 与 watch 未能串联:\n" + watchResult.output);

            Thread traceTrigger = new Thread(() -> triggerAfterDelay(endpoint, 1, 4000L));
            traceTrigger.start();
            ProcessResult traceResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "trace " + traceTarget + " value -n 1",
                    tempDir.resolve("chain-trace.log"), Duration.ofSeconds(90));
            traceTrigger.join();
            Assertions.assertEquals(0, traceResult.exitCode,
                    () -> "trace 在同一会话中执行失败，输出:\n" + traceResult.output);
            // 增强后的业务方法只调 bridge（bootstrap 上那两个类），所以调用树里出现的是 MockBridge
            Assertions.assertTrue(traceResult.output.contains("MockBridge:invoke()"),
                    () -> "trace 调用树里没有 mock 的入口桥接，说明两套增强互相覆盖或桥接未装:\n" + traceResult.output);
            Assertions.assertTrue(traceResult.output.contains("MockBridge:complete()"),
                    () -> "trace 调用树里没有 mock 的出口桥接:\n" + traceResult.output);

            ProcessResult listResult = runArthasBootCommand(
                    tempDir, telnetPort, targetPid, "mock --list",
                    tempDir.resolve("chain-list.log"), Duration.ofSeconds(60));
            Assertions.assertTrue(listResult.output.contains(traceTarget + "#value"),
                    () -> "mock --list 在 watch/trace 之后丢失了规则:\n" + listResult.output);
        } finally {
            destroyProcess(springBootProcess);
            deleteRecursively(tempDir);
        }
    }

    private static void triggerAfterDelay(URL url, int times, long delayMillis) {
        try {
            Thread.sleep(delayMillis);
            for (int i = 0; i < times; i++) {
                HttpURLConnection connection = null;
                try {
                    connection = (HttpURLConnection) url.openConnection();
                    connection.setConnectTimeout(2000);
                    connection.setReadTimeout(2000);
                    connection.getResponseCode();
                } finally {
                    if (connection != null) {
                        connection.disconnect();
                    }
                }
                Thread.sleep(300L);
            }
        } catch (Exception ignore) {
            // 断言由 watch/trace 的输出负责，这里只负责触发
        }
    }

    private static int waitForHttpStatus(URL url, int expectedStatus, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        int lastStatus = -1;
        while (System.nanoTime() < deadline) {
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) url.openConnection();
                connection.setConnectTimeout(2000);
                connection.setReadTimeout(2000);
                connection.setRequestMethod("GET");
                lastStatus = connection.getResponseCode();
                if (lastStatus == expectedStatus) {
                    return lastStatus;
                }
            } catch (Exception ignore) {
                lastStatus = -1;
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
            Thread.sleep(200L);
        }
        return lastStatus;
    }

    @Test
    @DisplayName("mock --serve 在 Spring MVC 应用上把 Arthas HTTP 控制台挂到应用端口，并能撤销与退出复原")
    void mockServeShouldExposeConsoleOnMvcApp() throws Exception {
        PreparedArtifact artifact = prepareEnhancedArtifact("arthas-serve-mvc-");
        Path tempDir = artifact.tempDir;
        Process appProcess = null;
        try {
            int appPort = findFreePort();
            int httpPort = findFreePort();
            int telnetPort = findFreePort();
            Path appLog = tempDir.resolve("mvc-app.log");
            appProcess = launchSpringBootProxyTargetApp(artifact.moduleDir, appLog, appPort);
            String targetPid = processId(appProcess);
            waitForHttpText(new URL("http://127.0.0.1:" + appPort + "/sample"), "sample", Duration.ofSeconds(40));

            String route = "/arthas/serve/**";
            ProcessResult serveResult = runArthasBootCommandWithHttp(tempDir, telnetPort, httpPort, targetPid,
                    "mock --serve --serve-route " + route, tempDir.resolve("serve-mvc.log"), Duration.ofSeconds(90));
            Assertions.assertEquals(0, serveResult.exitCode,
                    () -> "mock --serve 执行失败:\n" + serveResult.output + "\n--- app log ---\n" + tail(appLog));
            Assertions.assertTrue(serveResult.output.contains("Console route ready: " + route + " -> 127.0.0.1:" + httpPort),
                    () -> "未看到入口注入成功文案:\n" + serveResult.output);
            Assertions.assertTrue(serveResult.output.contains("(spring-mvc, plain)"),
                    () -> "未标注 spring-mvc 栈:\n" + serveResult.output);

            String execResponse = postConsoleCommand(new URL("http://127.0.0.1:" + appPort + "/arthas/serve/api"),
                    "version", Duration.ofSeconds(20));
            Assertions.assertTrue(execResponse.contains("SUCCEEDED") && execResponse.contains("\"version\":"),
                    () -> "通过应用端口下发命令失败:\n" + execResponse);

            ProcessResult listResult = runArthasBootCommandWithHttp(tempDir, telnetPort, httpPort, targetPid,
                    "mock --list", tempDir.resolve("serve-mvc-list.log"), Duration.ofSeconds(90));
            Assertions.assertTrue(listResult.output.contains("Proxy routes:")
                            && listResult.output.contains(route + " -> 127.0.0.1:" + httpPort + " (spring-mvc, plain)"),
                    () -> "mock --list 未列出入口:\n" + listResult.output);

            ProcessResult conflictResult = runArthasBootCommandWithHttp(tempDir, telnetPort, httpPort, targetPid,
                    "mock --serve --serve-route /sample/**", tempDir.resolve("serve-mvc-conflict.log"),
                    Duration.ofSeconds(90));
            Assertions.assertTrue(conflictResult.output.contains("conflicts with an existing Spring MVC mapping"),
                    () -> "与应用已有映射冲突时未拒绝:\n" + conflictResult.output);

            String baseUrl = "http://127.0.0.1:" + appPort + route.replace("/**", "") + "/api";

            ProcessResult offResult = runArthasBootCommandWithHttp(tempDir, telnetPort, httpPort, targetPid,
                    "mock --serve-off", tempDir.resolve("serve-mvc-off.log"), Duration.ofSeconds(90));
            Assertions.assertTrue(offResult.output.contains("Removed 1 console route(s)."),
                    () -> "--serve-off 未全量撤销:\n" + offResult.output);
            Assertions.assertEquals(404, httpStatus(new URL(baseUrl)), "撤销后应用端口不应再暴露控制台");

            // 撤销后能再开回来（同一路径），且 Arthas 退出时路由被摘掉
            ProcessResult reopenResult = runArthasBootCommandWithHttp(tempDir, telnetPort, httpPort, targetPid,
                    "mock --serve --serve-route " + route, tempDir.resolve("serve-mvc-again.log"),
                    Duration.ofSeconds(90));
            Assertions.assertTrue(reopenResult.output.contains("Console route ready: " + route),
                    () -> "撤销后重新开入口失败:\n" + reopenResult.output);
            Assertions.assertEquals(200, waitForStatus(new URL(baseUrl), 10), "撤销后重新开入口后应可访问");

            ProcessResult stopResult = runArthasBootCommandWithHttp(tempDir, telnetPort, httpPort, targetPid,
                    "stop", tempDir.resolve("serve-mvc-stop.log"), Duration.ofSeconds(60));
            Assertions.assertEquals(0, stopResult.exitCode, () -> "stop 失败:\n" + stopResult.output);
                        Assertions.assertEquals(404, httpStatus(new URL(baseUrl)), "Arthas 退出后应用端口上不应残留路由");
        } finally {
            destroyProcess(appProcess);
            deleteRecursively(tempDir);
        }
    }

    @Test
    @DisplayName("mock --serve 在 WebFlux 应用上同样可用，并标注 webflux 栈")
    void mockServeShouldExposeConsoleOnWebFluxApp() throws Exception {
        PreparedArtifact artifact = prepareEnhancedArtifact("arthas-serve-webflux-");
        Path tempDir = artifact.tempDir;
        Process appProcess = null;
        try {
            int appPort = findFreePort();
            int httpPort = findFreePort();
            int telnetPort = findFreePort();
            Path appLog = tempDir.resolve("webflux-app.log");
            appProcess = launchWebFluxDemo(artifact.moduleDir, appLog, appPort);
            String targetPid = processId(appProcess);
            waitForHttpText(new URL("http://127.0.0.1:" + appPort + "/wf/hello"), "wf-hello", Duration.ofSeconds(40));

            String route = "/wf-arthas/**";
            ProcessResult serveResult = runArthasBootCommandWithHttp(tempDir, telnetPort, httpPort, targetPid,
                    "mock --serve --serve-route " + route, tempDir.resolve("serve-wf.log"), Duration.ofSeconds(90));
            Assertions.assertTrue(serveResult.output.contains("Console route ready: " + route + " -> 127.0.0.1:" + httpPort),
                    () -> "WebFlux 上未看到入口注入成功文案:\n" + serveResult.output);
            Assertions.assertTrue(serveResult.output.contains("(webflux, plain)"),
                    () -> "未标注 webflux 栈:\n" + serveResult.output);

            String execResponse = postConsoleCommand(new URL("http://127.0.0.1:" + appPort + "/wf-arthas/api"),
                    "version", Duration.ofSeconds(20));
            Assertions.assertTrue(execResponse.contains("SUCCEEDED") && execResponse.contains("\"version\":"),
                    () -> "WebFlux 应用端口下发命令失败:\n" + execResponse);

            // 应用原有 handler 必须不受影响
            String hello = waitForHttpText(new URL("http://127.0.0.1:" + appPort + "/wf/hello"), "wf-hello",
                    Duration.ofSeconds(10));
            Assertions.assertTrue(hello.contains("wf-hello"), hello);

            ProcessResult conflictResult = runArthasBootCommandWithHttp(tempDir, telnetPort, httpPort, targetPid,
                    "mock --serve --serve-route /wf/**", tempDir.resolve("serve-wf-conflict.log"),
                    Duration.ofSeconds(90));
            Assertions.assertTrue(conflictResult.output.contains("conflicts with an existing WebFlux mapping"),
                    () -> "WebFlux 冲突未拒绝:\n" + conflictResult.output);

            ProcessResult offResult = runArthasBootCommandWithHttp(tempDir, telnetPort, httpPort, targetPid,
                    "mock --serve-off", tempDir.resolve("serve-wf-off.log"), Duration.ofSeconds(90));
            Assertions.assertTrue(offResult.output.contains("Removed 1 console route(s)."),
                    () -> "--serve-off 未全量撤销:\n" + offResult.output);
            // 撤销后：入口不再回 200（Netty 上可能是 404，也可能直接断开连接），应用本身照常服务
            URL closedUrl = new URL("http://127.0.0.1:" + appPort + route.replace("/**", "") + "/api");
            int closedStatus = waitForStatusNot(closedUrl, 200, 10);
            Assertions.assertNotEquals(200, closedStatus, "撤销后 WebFlux 应用端口仍在响应控制台命令");
            ProcessResult listAfterOff = runArthasBootCommandWithHttp(tempDir, telnetPort, httpPort, targetPid,
                    "mock --list", tempDir.resolve("serve-wf-list2.log"), Duration.ofSeconds(90));
            Assertions.assertFalse(listAfterOff.output.contains(route),
                    () -> "撤销后 mock --list 仍在列出该入口:\n" + listAfterOff.output);
            Assertions.assertTrue(waitForHttpText(new URL("http://127.0.0.1:" + appPort + "/wf/hello"), "wf-hello",
                    Duration.ofSeconds(10)).contains("wf-hello"), "撤销后应用自身接口应当照常可用");
        } finally {
            destroyProcess(appProcess);
            deleteRecursively(tempDir);
        }
    }

    @Test
    @DisplayName("Arthas 控制台没开时 mock --serve 直接报错，不注入必然失败的入口")
    void mockServeShouldFailFastWhenConsoleIsOff() throws Exception {
        PreparedArtifact artifact = prepareEnhancedArtifact("arthas-serve-nohttp-");
        Path tempDir = artifact.tempDir;
        Process appProcess = null;
        try {
            int appPort = findFreePort();
            Path appLog = tempDir.resolve("nohttp-app.log");
            appProcess = launchSpringBootProxyTargetApp(artifact.moduleDir, appLog, appPort);
            String targetPid = processId(appProcess);
            waitForHttpText(new URL("http://127.0.0.1:" + appPort + "/sample"), "sample", Duration.ofSeconds(40));

            int telnetPort = findFreePort();
            ProcessResult serveResult = runArthasBootCommand(tempDir, telnetPort, targetPid,
                    "mock --serve", tempDir.resolve("serve-nohttp.log"), Duration.ofSeconds(90));

            Assertions.assertTrue(serveResult.output.contains("Arthas HTTP console is off"),
                    () -> "控制台未开时未给出明确报错:\n" + serveResult.output);
            Assertions.assertEquals(404, httpStatus(new URL("http://127.0.0.1:" + appPort + "/arthas/api")),
                    "报错时不应注入路由");
        } finally {
            destroyProcess(appProcess);
            deleteRecursively(tempDir);
        }
    }

    /**
     * 带 HTTP 控制台的附着：mock --serve 需要自动探测端口。
     *
     * <p>开启 HTTP 控制台后 arthas 的 telnet 端口起得比 {@code --http-port -1} 慢一点，
     * 第一次 attach 时客户端可能抢跑，所以遇到 "Connection refused" 重试。</p>
     */
    private static ProcessResult runArthasBootCommandWithHttp(Path arthasHome,
            int telnetPort,
            int httpPort,
            String targetPid,
            String arthasCommand,
            Path outputFile,
            Duration timeout) throws Exception {
        ProcessResult result = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            result = runProcess(
                    command(javaExecutable(), "-jar", arthasHome.resolve("arthas-boot.jar").toString(),
                            "--target-ip", "127.0.0.1",
                            "--telnet-port", Integer.toString(telnetPort),
                            "--http-port", Integer.toString(httpPort),
                            "-c", arthasCommand,
                            targetPid),
                    arthasHome,
                    outputFile,
                    timeout);
            if (!result.output.contains("Connection refused")) {
                return result;
            }
            Thread.sleep(2000);
        }
        return result;
    }

    /**
     * 启动 demo/webflux-demo（独立的 WebFlux 应用）。必须用独立 jar：
     * 插件自己的测试 classpath 是 servlet 栈，混进 reactive 依赖会改变目标应用形态。
     */
    private static Process launchWebFluxDemo(Path moduleDir, Path logFile, int appPort) throws Exception {
        Path demoJar = moduleDir.getParent().resolve("demo/webflux-demo/target/webflux-demo-0.0.1.jar");
        if (!Files.isRegularFile(demoJar)) {
            ProcessResult buildResult = runProcess(
                    command("mvn", "-q", "-f", "demo/webflux-demo/pom.xml", "package", "-DskipTests"),
                    moduleDir.getParent(), moduleDir.resolve("target").resolve("build-webflux-demo.log"),
                    Duration.ofMinutes(5));
            Assertions.assertEquals(0, buildResult.exitCode,
                    () -> "构建 demo/webflux-demo 失败:\n" + buildResult.output);
        }
        Assertions.assertTrue(Files.isRegularFile(demoJar), () -> "未找到 WebFlux demo 制品: " + demoJar);
        ProcessBuilder builder = new ProcessBuilder(
                command(javaExecutable(), "-jar", demoJar.toString(), "--server.port=" + appPort));
        builder.directory(moduleDir.toFile());
        builder.redirectErrorStream(true);
        builder.redirectOutput(logFile.toFile());
        return builder.start();
    }

    /** 通过应用端口上的入口下发一条 Arthas 命令，返回原始响应体。 */
    private static String postConsoleCommand(URL url, String command, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        String lastResponse = "";
        Exception lastError = null;
        while (System.nanoTime() < deadline) {
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) url.openConnection();
                connection.setConnectTimeout(3000);
                connection.setReadTimeout(5000);
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                byte[] payload = ("{\"action\":\"exec\",\"command\":\"" + command + "\"}")
                        .getBytes(StandardCharsets.UTF_8);
                try (java.io.OutputStream out = connection.getOutputStream()) {
                    out.write(payload);
                }
                int status = connection.getResponseCode();
                InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
                lastResponse = stream == null ? "" : new String(readAllBytes(stream), StandardCharsets.UTF_8);
                if (status == 200) {
                    return lastResponse;
                }
            } catch (Exception e) {
                lastError = e;
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
            Thread.sleep(300);
        }
        throw new IllegalStateException("通过应用端口下发命令超时: " + url + "\n最后响应:\n" + lastResponse, lastError);
    }

    private static String tail(Path logFile) {
        try {
            java.util.List<String> lines = Files.readAllLines(logFile, StandardCharsets.UTF_8);
            int from = Math.max(0, lines.size() - 80);
            return String.join("\n", lines.subList(from, lines.size()));
        } catch (Exception e) {
            return "<no log: " + e + ">";
        }
    }

    private static int waitForStatusNot(URL url, int unexpected, int attempts) throws Exception {
        int status = unexpected;
        for (int i = 0; i < attempts; i++) {
            status = httpStatus(url);
            if (status != unexpected) {
                return status;
            }
            Thread.sleep(500);
        }
        return status;
    }

    private static int waitForStatus(URL url, int attempts) throws Exception {
        int status = -1;
        for (int i = 0; i < attempts; i++) {
            status = httpStatus(url);
            if (status == 200) {
                return status;
            }
            Thread.sleep(500);
        }
        return status;
    }

    private static int httpStatus(URL url) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(2000);
            connection.setReadTimeout(2000);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            try (java.io.OutputStream out = connection.getOutputStream()) {
                out.write("{\"action\":\"exec\",\"command\":\"version\"}".getBytes(StandardCharsets.UTF_8));
            }
            return connection.getResponseCode();
        } catch (Exception e) {
            return -1;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }


    private static PreparedArtifact prepareEnhancedArtifact(String tempDirPrefix) throws Exception {
        Path moduleDir = moduleDir();
        Path targetDir = moduleDir.resolve("target");
        Path arthasBinZip = resolveArthasBinZip(moduleDir, targetDir);
        Path originalPluginJar = resolveOriginalPluginJar(moduleDir, targetDir);

        Assertions.assertTrue(Files.isRegularFile(arthasBinZip), () -> "未找到可用的 arthas-bin.zip: " + arthasBinZip);
        Assertions.assertTrue(Files.isRegularFile(originalPluginJar), "应存在 arthas-plugin 制品");

        Path tempDir = Files.createTempDirectory(tempDirPrefix);
        try {
            unzip(arthasBinZip, tempDir);
            ProcessResult mergeResult = runProcess(command(javaExecutable(), "-jar", originalPluginJar.toString()),
                    tempDir, tempDir.resolve("merge.log"), Duration.ofSeconds(60));
            Assertions.assertEquals(0, mergeResult.exitCode,
                    () -> "增强 arthas-core.jar 失败，输出:\n" + mergeResult.output);
            Assertions.assertTrue(mergeResult.output.contains("执行完成") || mergeResult.output.contains("Class已合并"),
                    () -> "增强输出不符合预期:\n" + mergeResult.output);
            return new PreparedArtifact(moduleDir, tempDir, tempDir.resolve("arthas-core.jar"), resolvePluginVersion(originalPluginJar));
        } catch (Throwable throwable) {
            deleteRecursively(tempDir);
            throw throwable;
        }
    }

    private static String resolvePluginVersion(Path pluginJar) {
        String fileName = pluginJar.getFileName().toString();
        String prefix = "arthas-plugin-";
        String suffix = ".jar";
        if (!fileName.startsWith(prefix) || !fileName.endsWith(suffix)) {
            throw new IllegalStateException("无法从插件制品文件名解析版本: " + fileName);
        }
        return fileName.substring(prefix.length(), fileName.length() - suffix.length());
    }

    private static Path moduleDir() {
        List<Path> candidates = new ArrayList<Path>();
        candidates.add(Paths.get(System.getProperty("user.dir")));
        try {
            candidates.add(Paths.get(ArthasBootIntegrationIT.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI()));
        } catch (Exception ignore) {
            // ignore and continue with user.dir fallback
        }
        for (Path candidate : candidates) {
            Path resolved = findModuleDir(candidate);
            if (resolved != null) {
                return resolved;
            }
        }
        throw new IllegalStateException("无法定位模块目录，候选路径: " + candidates);
    }

    private static Path findModuleDir(Path start) {
        if (start == null) {
            return null;
        }
        Path current = Files.isDirectory(start)
                ? start.toAbsolutePath().normalize()
                : start.toAbsolutePath().normalize().getParent();
        while (current != null) {
            if (Files.isRegularFile(current.resolve("pom.xml"))
                    && (Files.isDirectory(current.resolve("src/main/java"))
                            || Files.isDirectory(current.resolve("src/test/java")))) {
                return current;
            }
            current = current.getParent();
        }
        return null;
    }

    private static Path resolveOriginalPluginJar(Path moduleDir, Path targetDir) throws Exception {
        try {
            return findSingleFile(targetDir, "arthas-plugin-*.jar");
        } catch (IOException ignored) {
            buildPluginJar(moduleDir);
            return findSingleFile(targetDir, "arthas-plugin-*.jar");
        }
    }

    private static void buildPluginJar(Path moduleDir) throws Exception {
        Path reactorDir = moduleDir.getParent() == null ? moduleDir : moduleDir.getParent();
        ProcessResult packageResult = runProcess(
                command("mvn", "-q", "-pl", moduleDir.getFileName().toString(), "-am", "-DskipTests", "package"),
                reactorDir,
                moduleDir.resolve("target").resolve("package-plugin.log"),
                Duration.ofMinutes(5));
        Assertions.assertEquals(0, packageResult.exitCode,
                () -> "自动打包 arthas-plugin 制品失败，输出:\n" + packageResult.output);
    }

    private static Path findSingleFile(Path directory, String glob) throws IOException {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory, glob)) {
            for (Path path : stream) {
                return path;
            }
        }
        throw new IOException("未找到文件: " + glob + " in " + directory);
    }

    private static Path resolveArthasBinZip(Path moduleDir, Path targetDir) throws Exception {
        Path packagedZip = targetDir.resolve("arthas-bin.zip");
        if (Files.isRegularFile(packagedZip)) {
            return packagedZip;
        }

        String arthasVersion = readArthasVersion();
        Path mavenZip = Paths.get(System.getProperty("user.home"), ".m2", "repository",
                "com", "taobao", "arthas", "arthas-packaging", arthasVersion,
                "arthas-packaging-" + arthasVersion + "-bin.zip");
        if (Files.isRegularFile(mavenZip)) {
            return mavenZip;
        }

        fetchArthasBinZip(moduleDir, arthasVersion);
        if (Files.isRegularFile(mavenZip)) {
            return mavenZip;
        }

        throw new IOException("未找到 arthas-bin.zip，既不存在于 target 目录，也不存在于本地 Maven 仓库: " + mavenZip);
    }

    private static void fetchArthasBinZip(Path moduleDir, String arthasVersion) throws Exception {
        String artifact = "com.taobao.arthas:arthas-packaging:" + arthasVersion + ":zip:bin";
        ProcessResult downloadResult = runProcess(
                command("mvn", "-q", "dependency:get", "-Dartifact=" + artifact),
                moduleDir.getParent(),
                moduleDir.resolve("target").resolve("fetch-arthas-bin.log"),
                Duration.ofMinutes(3));
        Assertions.assertEquals(0, downloadResult.exitCode,
                () -> "自动拉取 arthas bin 失败，artifact=" + artifact + "\n输出:\n" + downloadResult.output);
    }

    private static String readArthasVersion() throws IOException {
        try (InputStream inputStream = ArthasBootIntegrationIT.class.getClassLoader()
                .getResourceAsStream("version.properties")) {
            if (inputStream == null) {
                throw new IOException("未找到 version.properties");
            }
            Properties properties = new Properties();
            properties.load(inputStream);
            String version = properties.getProperty("arthas.spec.version");
            if (version == null || version.trim().isEmpty() || version.contains("${")) {
                throw new IOException("version.properties 中的 arthas.spec.version 无效: " + version);
            }
            return version.trim();
        }
    }

    private static String javaExecutable() {
        return Paths.get(System.getProperty("java.home"), "bin", "java").toString();
    }

    private static String testRuntimeClasspath() {
        String classpath = System.getProperty("surefire.test.class.path");
        if (classpath == null || classpath.trim().isEmpty()) {
            classpath = System.getProperty("java.class.path");
        }
        return classpath;
    }

    private static List<String> command(String... args) {
        List<String> command = new ArrayList<String>();
        java.util.Collections.addAll(command, args);
        return command;
    }

    private static ProcessResult runArthasBootCommand(Path arthasHome,
            int telnetPort,
            String targetPid,
            String arthasCommand,
            Path outputFile,
            Duration timeout) throws Exception {
        return runProcess(
                command(javaExecutable(), "-jar", arthasHome.resolve("arthas-boot.jar").toString(),
                        "--target-ip", "127.0.0.1",
                        "--telnet-port", Integer.toString(telnetPort),
                        "--http-port", "-1",
                        "-c", arthasCommand,
                        targetPid),
                arthasHome,
                outputFile,
                timeout);
    }

    private static ProcessResult runProcess(List<String> command,
            Path workingDirectory,
            Path outputFile,
            Duration timeout) throws Exception {
        Path parent = outputFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(workingDirectory.toFile());
        builder.redirectErrorStream(true);
        builder.redirectOutput(outputFile.toFile());
        Process process = builder.start();
        boolean finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        if (!finished) {
            process.destroyForcibly();
        }
        String output = new String(Files.readAllBytes(outputFile), StandardCharsets.UTF_8);
        if (!finished) {
            throw new IllegalStateException("进程超时未退出: " + command + "\n输出:\n" + output);
        }
        return new ProcessResult(process.exitValue(), output);
    }

    private static HttpServer startEchoServer(int port) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", new EchoHandler());
        server.start();
        return server;
    }

    private static String processId(Process process) throws Exception {
        try {
            Object pid = Process.class.getMethod("pid").invoke(process);
            if (pid != null) {
                return String.valueOf(pid);
            }
        } catch (NoSuchMethodException ignore) {
            // fall through for JDK 8 compile/runtime compatibility
        }
        try {
            java.lang.reflect.Field pidField = process.getClass().getDeclaredField("pid");
            pidField.setAccessible(true);
            return String.valueOf(pidField.get(process));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("无法解析目标进程 pid: " + process.getClass().getName(), e);
        }
    }

    private static void ensureProcessAlive(Process process, Path logFile) throws IOException {
        try {
            int exitCode = process.exitValue();
            String log = Files.exists(logFile)
                    ? new String(Files.readAllBytes(logFile), StandardCharsets.UTF_8)
                    : "";
            throw new IllegalStateException("目标 Spring Boot 进程已提前退出，exitCode=" + exitCode + "，日志:\n" + log);
        } catch (IllegalThreadStateException ignore) {
            // still alive
        }
    }

    private static Process launchMathGame(Path workingDirectory, Path logFile) throws IOException {
        ProcessBuilder mathGameBuilder = new ProcessBuilder(javaExecutable(), "-jar", "math-game.jar");
        mathGameBuilder.directory(workingDirectory.toFile());
        mathGameBuilder.redirectErrorStream(true);
        mathGameBuilder.redirectOutput(logFile.toFile());
        return mathGameBuilder.start();
    }

    private static Process launchSpringBootProxyTargetApp(Path moduleDir, Path logFile, int appPort) throws IOException {
        ProcessBuilder springBootBuilder = new ProcessBuilder(
                command(javaExecutable(), "-cp", testRuntimeClasspath(),
                        ArthasSpringBootProxyTargetApp.class.getName(), "--server.port=" + appPort));
        springBootBuilder.directory(moduleDir.toFile());
        springBootBuilder.redirectErrorStream(true);
        springBootBuilder.redirectOutput(logFile.toFile());
        return springBootBuilder.start();
    }

    private static void destroyProcess(Process process) throws InterruptedException {
        if (process == null) {
            return;
        }
        process.destroy();
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly();
        }
    }

    private static boolean jarContains(Path jarFile, String entryName) throws IOException {
        try (java.util.jar.JarFile jar = new java.util.jar.JarFile(jarFile.toFile())) {
            return jar.getJarEntry(entryName) != null;
        }
    }

    private static void waitForLogGrowth(Path logFile, int minLines, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (Files.exists(logFile)) {
                List<String> lines = Files.readAllLines(logFile, StandardCharsets.UTF_8);
                if (lines.size() >= minLines) {
                    return;
                }
            }
            Thread.sleep(200);
        }
        throw new IllegalStateException("math-game 在限定时间内未产生输出");
    }

    private static String waitForText(Path logFile, String expectedText, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (Files.exists(logFile)) {
                String content = new String(Files.readAllBytes(logFile), StandardCharsets.UTF_8);
                if (content.contains(expectedText)) {
                    return content;
                }
            }
            Thread.sleep(300);
        }
        return Files.exists(logFile)
                ? new String(Files.readAllBytes(logFile), StandardCharsets.UTF_8)
                : "";
    }

    private static String waitForHttpText(URL url, String expectedText, Duration timeout) throws Exception {
        return waitForHttpResponseText(url, 200, expectedText, timeout);
    }

    /**
     * 等待指定状态码 + 响应体片段，用于断言 mock 抛异常等非 2xx 场景。
     */
    private static String waitForHttpResponseText(URL url, int expectedStatus, String expectedText, Duration timeout)
            throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        String lastResponse = "";
        while (System.nanoTime() < deadline) {
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) url.openConnection();
                connection.setConnectTimeout(2000);
                connection.setReadTimeout(2000);
                connection.setRequestMethod("GET");
                int status = connection.getResponseCode();
                InputStream bodyStream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
                lastResponse = bodyStream == null ? "" : new String(readAllBytes(bodyStream), StandardCharsets.UTF_8);
                if (status == expectedStatus && lastResponse.contains(expectedText)) {
                    return lastResponse;
                }
            } catch (IOException e) {
                lastResponse = e.getMessage() == null ? e.toString() : e.getMessage();
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
            Thread.sleep(300);
        }
        return lastResponse;
    }

    /**
     * 等待加密代理返回带加密标记的响应，并按 AES/CBC/PKCS5Padding 解密后断言内容。
     */
    private static String waitForEncryptedProxyText(URL url,
            String key,
            String iv,
            String expectedText,
            Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        String lastResponse = "";
        while (System.nanoTime() < deadline) {
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) url.openConnection();
                connection.setConnectTimeout(2000);
                connection.setReadTimeout(2000);
                connection.setRequestMethod("GET");
                int status = connection.getResponseCode();
                String encryption = connection.getHeaderField("X-Arthas-Proxy-Encrypted");
                InputStream bodyStream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
                String rawBody = bodyStream == null ? "" : new String(readAllBytes(bodyStream), StandardCharsets.UTF_8);
                if (status == 200 && "AES/CBC/PKCS5Padding".equalsIgnoreCase(encryption) && !rawBody.trim().isEmpty()) {
                    lastResponse = decryptAes(rawBody, key, iv);
                    if (lastResponse.contains(expectedText)) {
                        return lastResponse;
                    }
                } else {
                    lastResponse = rawBody;
                }
            } catch (Exception e) {
                lastResponse = e.getMessage() == null ? e.toString() : e.getMessage();
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
            Thread.sleep(500);
        }
        return lastResponse;
    }

    private static String decryptAes(String cipherText, String key, String iv) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(normalizeKey(key), "AES"),
                new IvParameterSpec(normalizeKey(iv)));
        byte[] plain = cipher.doFinal(Base64.getDecoder().decode(cipherText.trim()));
        return new String(plain, StandardCharsets.UTF_8);
    }

    private static byte[] normalizeKey(String value) {
        byte[] raw = value.getBytes(StandardCharsets.UTF_8);
        byte[] normalized = new byte[16];
        System.arraycopy(raw, 0, normalized, 0, Math.min(raw.length, 16));
        return normalized;
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }

    private static void unzip(Path zipFile, Path destinationDir) throws IOException {
        try (ZipInputStream zipInputStream = new ZipInputStream(Files.newInputStream(zipFile))) {
            ZipEntry entry;
            while ((entry = zipInputStream.getNextEntry()) != null) {
                Path target = destinationDir.resolve(entry.getName()).normalize();
                if (!target.startsWith(destinationDir)) {
                    throw new IOException("非法 zip entry: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(zipInputStream, target);
                }
                zipInputStream.closeEntry();
            }
        }
    }

    private static byte[] readAllBytes(InputStream inputStream) throws IOException {
        if (inputStream == null) {
            return new byte[0];
        }
        try (InputStream in = inputStream; ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) != -1) {
                outputStream.write(buffer, 0, read);
            }
            return outputStream.toByteArray();
        }
    }

    private static void deleteRecursively(Path path) {
        if (path == null || Files.notExists(path)) {
            return;
        }
        try (Stream<Path> pathStream = Files.walk(path)) {
            pathStream.sorted((left, right) -> right.getNameCount() - left.getNameCount())
                    .forEach(current -> {
                        try {
                            Files.deleteIfExists(current);
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static final class ProcessResult {
        private final int exitCode;
        private final String output;

        private ProcessResult(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output;
        }
    }

    private static final class PreparedArtifact {
        private final Path moduleDir;
        private final Path tempDir;
        private final Path enhancedCoreJar;
        private final String pluginVersion;

        private PreparedArtifact(Path moduleDir, Path tempDir, Path enhancedCoreJar, String pluginVersion) {
            this.moduleDir = moduleDir;
            this.tempDir = tempDir;
            this.enhancedCoreJar = enhancedCoreJar;
            this.pluginVersion = pluginVersion;
        }
    }

    private static final class EchoHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String body = new String(readAllBytes(exchange.getRequestBody()), StandardCharsets.UTF_8);
            String query = exchange.getRequestURI().getRawQuery();
            String payload = exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath()
                    + (query == null ? "" : "?" + query)
                    + (body.isEmpty() ? "" : " " + body);
            byte[] response = payload.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (OutputStream outputStream = exchange.getResponseBody()) {
                outputStream.write(response);
            }
        }
    }
}





