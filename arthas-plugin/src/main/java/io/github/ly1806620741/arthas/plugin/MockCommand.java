package io.github.ly1806620741.arthas.plugin;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.JarFile;

import com.taobao.arthas.core.GlobalOptions;

import com.alibaba.arthas.deps.org.slf4j.Logger;
import com.alibaba.arthas.deps.org.slf4j.LoggerFactory;
import com.alibaba.bytekit.utils.Decompiler;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONReader;
import com.taobao.arthas.common.ReflectUtils;
import com.taobao.arthas.core.advisor.ArthasMethod;
import com.taobao.arthas.core.command.express.ExpressException;
import com.taobao.arthas.core.command.express.Express;
import com.taobao.arthas.core.command.express.ExpressFactory;
import com.taobao.arthas.core.command.klass100.RetransformCommand;
import com.taobao.arthas.core.command.klass100.RetransformCommand.RetransformEntry;
import com.taobao.arthas.core.command.model.EchoModel;
import com.taobao.arthas.core.command.model.EnhancerModelFactory;
import com.taobao.arthas.core.shell.cli.Completion;
import com.taobao.arthas.core.shell.cli.CompletionUtils;
import com.taobao.arthas.core.shell.command.AnnotatedCommand;
import com.taobao.arthas.core.shell.command.CommandProcess;
import com.taobao.arthas.core.shell.session.Session;
import com.taobao.arthas.core.util.LogUtil;
import com.taobao.arthas.core.util.ClassLoaderUtils;
import com.taobao.arthas.core.util.SearchUtils;
import com.taobao.arthas.core.util.StringUtils;
import com.taobao.arthas.core.util.affect.EnhancerAffect;
import com.taobao.arthas.core.util.matcher.Matcher;
import com.taobao.middleware.cli.annotations.Argument;
import com.taobao.middleware.cli.annotations.Description;
import com.taobao.middleware.cli.annotations.Name;
import com.taobao.middleware.cli.annotations.Option;
import com.taobao.middleware.cli.annotations.Summary;

import io.github.ly1806620741.arthas.OgnlContext;
import ognl.OgnlRuntime;

@Name("mock")
@Summary("Arthas 4.1.7 自定义Mock命令：动态mock指定类的指定方法返回值/抛出异常/修改入参，无侵入不重启")
@Description("Mock命令使用示例：\n" +
        "  1. 立即返回固定值: mock com.demo.UserService getUserById -b '{\"id\":100,\"name\":\"mock-user\"}'\n" +
        "  2. 执行后修改返回值: mock com.demo.OrderService getOrder -a 'null'\n" +
        "  3. 抛出指定异常(方法体不执行): mock com.demo.PayService pay -e 'new java.lang.IllegalStateException(\"支付失败\")'\n" +
        "  4. 修改方法入参: mock com.demo.UserService updateUser -b '[0, {\"id\":1,\"name\":\"modify\"}]'\n" +
        "  5. 清除指定mock: mock com.demo.UserService getUserById --clear\n" +
        "  6. 查看当前mock列表: mock --list\n" +
        "  7. 清除全部mock: mock --clear-all\n" +
        "  8. -j 预载JSON后修改返回值: mock com.demo.UserService getUser -j '{\"id\":1,\"profile\":{\"name\":\"arthas\"}}' -a '#json.profile.name=\"changed\",#this.returnObj=#json'\n" +
        "  9. -j 预载JSON后替换单个对象入参,arthas受限无法输入中文可以用unicode输入: mock com.demo.UserService save -j '{\"profile\":{\"name\":\"arthas\\u4E2D\\u6587\"}}' -b '#json.profile.name=\"patched\",#this.params[0]=#json,#this.skip=false'\n" +
        " 10. -j 预载JSON数组后替换多个入参: mock com.demo.OrderService create -j '[\"mock\", {\"id\":1}]' -b '#this.params[0]=#json[0],#this.params[1]=#json[1],#this.skip=false'\n" +
        " 11. JSON支持@type指定具体对象类型: mock com.demo.AnimalService load -j '{\"@type\":\"com.demo.Dog\",\"name\":\"arthas\"}' -a '#this.returnObj=#json'\n" +
        " 12. 双层多态预解析示例(外层容器+内层元素都带@type): mock com.demo.AnimalService save -j '{\"@type\":\"com.demo.GenericListResult\",\"items\":[{\"@type\":\"com.demo.Dog\",\"name\":\"arthas\"}]}' -b '#json.items[0].name=\"patched\",#this.params[0]=#json,#this.skip=false'\n" +
        " 13. 执行后抛异常: mock com.demo.PayService pay -a '#this.throwExp=new java.lang.IllegalStateException(\"支付失败\")'\n" +
" 14. 按 traceId 分流(规则加 --trace-id 后 #traceId 自动识别 MDC/OpenTelemetry/SkyWalking): mock com.demo.OrderService getOrder --trace-id --when '#traceId.startsWith(\"aaaa\")' -a '#this.returnObj=new com.demo.Order(\"CASE-A\", 1)'\n" +
" 15. 同一方法多条规则, 不同 case 不同效果: mock com.demo.OrderService getOrder --trace-id --when '#traceId.startsWith(\"bbbb\")' -a '#this.returnObj=new com.demo.Order(\"CASE-B\", 2)'\n" +
" 16. 把 traceId 塞进返回值: mock com.demo.OrderService getOrder --trace-id -a '#this.returnObj=\"trace=\"+#traceId'\n" +
" 17. 先看 traceId 藏在哪(不装规则、不改状态): mock --trace-id; 指定 MDC key: mock ... --trace-id-key requestId --trace-id\n" +
" 18. 按 id 管理整条规则(--list 里每条开头的 #N): mock --disable 3 / mock --enable 3 / mock --remove 3\n" +
" 19. 把 Arthas 控制台挂到应用端口(脚本用HTTP下发,端口自动探测): mock --serve\n" +
" 20. 换路径/加密: mock --serve --serve-route /diag/** --encrypt --encrypt-secret demo-key:0123456789abcdef\n" +
" 21. 撤掉本插件注入的所有控制台入口: mock --serve-off\n")
public class MockCommand extends AnnotatedCommand {

    private static final Logger logger = LoggerFactory.getLogger(MockCommand.class);

    private String classPattern;
    private String methodPattern;
    private String beforeOgnl;
    private String afterOgnl;
    private String jsonPayload;
    private String exceptionOgnl;
    private String whenOgnl;
    private boolean clear = false;
    private boolean clearAll = false;
    private boolean list = false;
    private boolean isRegEx = false;
    private boolean verbose = false;
    private boolean traceId = false;
    private String traceIdKey;
    private String classLoaderHash;
    private String enableRule;
    private String disableRule;
    private String removeRule;
    private boolean serve = false;
    private String serveRoute;
    private String serveTarget;
    private boolean serveOff = false;
    private boolean encrypt = false;
    private String encryptSecret;

    /** 另一条命令（watch/trace 或上一次 HTTP exec）刚释放会话锁时的等待上限。 */
    private static final long LOCK_WAIT_MILLIS = 2000L;

    private String hashCode;
    private String classLoaderClass;
    private static final List<Class<?>> mockClass = new ArrayList<>();
    private static final AtomicBoolean APPENDED_TO_SYSTEM_CLASSLOADER = new AtomicBoolean(false);
    private static final String SPRING_CGLIB_MARKER = "$$EnhancerBySpringCGLIB$$";
    private static final String SPRING_CGLIB_MARKER_ALT = "$$SpringCGLIB$$";
    private static final String CGLIB_MARKER = "$$EnhancerByCGLIB$$";
    private static final String STRICT_DISABLE_HINT = "mock requires `options strict false` before installation when using OGNL/JSON; current strict=true may install successfully but fail at runtime.";

    @Option(longName = "trace-id", flag = true)
    @Description("Only this rule resolves #traceId (off by default, other rules pay nothing). "
            + "Without class-pattern it just prints where traceId could be read from")
    public void setTraceId(boolean traceId) {
        this.traceId = traceId;
    }

    @Option(longName = "trace-id-key")
    @Description("MDC key that holds the trace id, e.g. traceId / tid / requestId (default: try the common keys)")
    public void setTraceIdKey(String traceIdKey) {
        this.traceIdKey = traceIdKey;
    }

    @Option(longName = "enable")
    @Description("Enable a whole rule by its id, e.g. --enable 3 (ids come from mock --list)")
    public void setEnableRule(String enableRule) {
        this.enableRule = enableRule;
    }

    @Option(longName = "disable")
    @Description("Disable a whole rule by its id, e.g. --disable 3 (the rule stays listed, but stops matching)")
    public void setDisableRule(String disableRule) {
        this.disableRule = disableRule;
    }

    @Option(longName = "remove")
    @Description("Delete a whole rule by its id, e.g. --remove 3")
    public void setRemoveRule(String removeRule) {
        this.removeRule = removeRule;
    }

    @Option(longName = "serve", flag = true)
    @Description("Open the Arthas HTTP console on the application port (route /arthas/**, port auto-detected). "
            + "Combine with a rule to inject the route and install the rule in one command")
    public void setServe(boolean serve) {
        this.serve = serve;
    }

    @Option(longName = "serve-route")
    @Description("Route pattern for --serve, default /arthas/**; using it alone also turns --serve on")
    public void setServeRoute(String serveRoute) {
        this.serveRoute = serveRoute;
    }

    @Option(longName = "serve-target")
    @Description("Forward target host:port for --serve, default 127.0.0.1:<detected Arthas HTTP port>")
    public void setServeTarget(String serveTarget) {
        this.serveTarget = serveTarget;
    }

    @Option(longName = "serve-off", flag = true)
    @Description("Remove every console route injected by this plugin (no path needed)")
    public void setServeOff(boolean serveOff) {
        this.serveOff = serveOff;
    }

    @Option(longName = "encrypt", flag = true)
    @Description("Encrypt the proxied payload with AES/CBC/PKCS5Padding (needs --serve)")
    public void setEncrypt(boolean encrypt) {
        this.encrypt = encrypt;
    }

    @Option(longName = "encrypt-secret")
    @Description("AES key:iv for --encrypt, default arthas:0123456789abcdef")
    public void setEncryptSecret(String encryptSecret) {
        this.encryptSecret = encryptSecret;
    }

    @Argument(index = 0, argName = "class-pattern", required = false)
    @Description("The full qualified class name you want to mock")
    public void setClassPattern(String classPattern) {
        this.classPattern = StringUtils.normalizeClassName(classPattern);
    }

    @Argument(index = 1, argName = "method-pattern", required = false)
    @Description("The method name you want to mock")
    public void setMethodPattern(String methodPattern) {
        this.methodPattern = methodPattern;
    }

    @Option(shortName = "b", longName = "beforeOgnl")
    @Description("Mock before method invocation (修改入参/立即返回)")
    public void setBeforeOgnl(String beforeOgnl) {
        this.beforeOgnl = beforeOgnl;
    }

    @Option(shortName = "a", longName = "afterOgnl")
    @Description("Mock after method invocation (修改入参/立即返回)")
    public void setAfterOgnl(String afterOgnl) {
        this.afterOgnl = afterOgnl;
    }

    @Option(shortName = "j", longName = "json")
    @Description("JSON payload bound to #this.json before OGNL execution")
    public void setJsonPayload(String jsonPayload) {
        this.jsonPayload = jsonPayload;
    }

    @Option(shortName = "e", longName = "exception")
    @Description("Throw the java.lang.Throwable produced by this OGNL expression, e.g. -e 'new java.lang.IllegalStateException(\"boom\")'; the method body is skipped")
    public void setExceptionOgnl(String exceptionOgnl) {
        this.exceptionOgnl = exceptionOgnl;
    }

    @Option(longName = "clear", flag = true)
    @Description("Clear mock for specified class/method")
    public void setClear(boolean clear) {
        this.clear = clear;
    }

    @Option(shortName = "w", longName = "when")
    @Description("Conditional OGNL expression: the rule only takes effect when it evaluates to true, e.g. --when '#traceId.startsWith(\"aaaa\")' (needs --trace-id). "
            + "Rules are matched in registration order; a rule without --when works as fallback")
    public void setWhenOgnl(String whenOgnl) {
        this.whenOgnl = whenOgnl;
    }

    @Option(longName = "clear-all", flag = true)
    @Description("Clear all mocks")
    public void setClearAll(boolean clearAll) {
        this.clearAll = clearAll;
    }

    @Option(longName = "list", flag = true)
    @Description("List active mocks")
    public void setList(boolean list) {
        this.list = list;
    }

    @Option(shortName = "c", longName = "classloader")
    @Description("Classloader hash of the target class (same as `ognl -c` / `sc -c`), e.g. 3d4eac69. "
            + "Needed when one class name is loaded by several classloaders (Spring Boot fat jar, plugin frameworks)")
    public void setClassLoaderHash(String classLoaderHash) {
        this.classLoaderHash = classLoaderHash;
    }

    @Option(longName = "regex", flag = true)
    @Description("Enable regular expression to match (wildcard matching by default)")
    public void setRegEx(boolean regEx) {
        this.isRegEx = regEx;
    }

    @Option(shortName = "v", longName = "verbose", flag = true)
    @Description("Enable verbose output")
    public void setVerbose(boolean verbose) {
        this.verbose = verbose;
    }

    public String getClassPattern() {
        return classPattern;
    }

    public String getMethodPattern() {
        return methodPattern;
    }

    public String getBeforeOgnl() {
        return beforeOgnl;
    }

    public String getAfterOgnl() {
        return afterOgnl;
    }

    public String getJsonPayload() {
        return jsonPayload;
    }

    public String getExceptionOgnl() {
        return exceptionOgnl;
    }

    public String getWhenOgnl() {
        return whenOgnl;
    }

    public boolean isRegEx() {
        return isRegEx;
    }

    public boolean isTraceId() {
        return traceId;
    }

    public String getTraceIdKey() {
        return traceIdKey;
    }

    /** 该规则是否要求解析 {@code #traceId}（默认不要求，零开销）。 */
    private boolean ruleTraceIdEnabled() {
        return traceId;
    }

    public boolean isVerbose() {
        return verbose;
    }

    @Override
    public void complete(Completion completion) {
        int argumentIndex = CompletionUtils.detectArgumentIndex(completion);
        if (argumentIndex == 1) {
            if (!CompletionUtils.completeClassName(completion)) {
                super.complete(completion);
            }
            return;
        }
        if (argumentIndex == 2) {
            if (!CompletionUtils.completeMethodName(completion)) {
                super.complete(completion);
            }
            return;
        }
        super.complete(completion);
    }

    /**
     * 会话锁是「一次只允许一条增强命令」的闸门。通过 HTTP 控制台连续下发命令时，上一条命令的响应可能先返回、
     * 锁稍后才释放，于是这里做短暂等待，而不是直接把用户顶回去。
     */
    private static boolean tryLock(Session session, long waitMillis) {
        long deadline = System.currentTimeMillis() + waitMillis;
        while (true) {
            if (session.tryLock()) {
                return true;
            }
            if (System.currentTimeMillis() >= deadline) {
                return false;
            }
            try {
                Thread.sleep(20L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    @Override
    public void process(CommandProcess process) {
        Session session = process.session();
        if (session == null) {
            process.end(-1, "session unavailable.");
            return;
        }

        if (!tryLock(session, LOCK_WAIT_MILLIS)) {
            String msg = "someone else is enhancing classes, pls. wait.";
            process.appendResult(EnhancerModelFactory.create(null, false, msg));
            process.end(-1, msg);
            return;
        }
        int lock = session.getLock();
        try {
            Instrumentation inst = session.getInstrumentation();
            Class<?> runtimeAdviceClass = ensureAdviceClassesVisible(inst);

            if (traceIdKey != null && !traceIdKey.trim().isEmpty()) {
                TraceVariableResolver.setPreferredMdcKey(traceIdKey);
            }

            // 按 id 管理整条规则：--enable / --disable / --remove
            String ruleOp = firstRuleManagementOption();
            if (ruleOp != null) {
                process.end(0, applyRuleManagement(runtimeAdviceClass, ruleOp));
                return;
            }

            // 控制台入口：--serve-off 一把撤干净，--serve 注入路由（可和装规则写在同一条命令里）
            if (serveOff) {
                int removed = ConsoleRoutes.removeAll();
                process.end(0, removed == 0 ? "No console route to remove."
                        : "Removed " + removed + " console route(s).");
                return;
            }
            String serveMessage = null;
            if (serveRequested()) {
                serveMessage = installConsoleRoute(process, inst);
                if (serveMessage == null) {
                    return;
                }
            } else if (encryptRequested()) {
                process.end(-1, "--encrypt / --encrypt-secret need --serve (or --serve-route).");
                return;
            }

            // --list 与单独 --trace-id（不带 class-pattern）单独处理，不装规则
            boolean detectTraceId = traceId && classPattern == null && !clear && !clearAll;
            if (list) {
                String listed = formatMockList(describeRuntimeMocks(runtimeAdviceClass));
                java.util.List<String> routes = ConsoleRoutes.describe();
                if (!routes.isEmpty()) {
                    StringBuilder builder = new StringBuilder(listed);
                    builder.append("\nProxy routes:");
                    for (String route : routes) {
                        builder.append("\n  ").append(route);
                    }
                    listed = builder.toString();
                }
                if (detectTraceId) {
                    listed = listed + "\n" + String.join("\n", TraceVariableResolver.detect(inst));
                }
                process.end(0, listed);
                return;
            }
            if (detectTraceId) {
                // 直接用 end() 返回文本：telnet 与 HTTP exec 两条通道都能拿到
                process.end(0, String.join("\n", TraceVariableResolver.detect(inst)));
                return;
            }

            // 处理清除逻辑
            if (clearAll) {
                clearAllMocks(inst);
                process.appendResult(EnhancerModelFactory.create(new EnhancerAffect(), true, "All mocks cleared."));
                process.end(0, "OK");
                return;
            }

            if (clear) {
                if (classPattern == null || methodPattern == null) {
                    process.end(-1, "--clear requires class-pattern and method-pattern");
                    return;
                }
                clearMock(inst);
                process.appendResult(EnhancerModelFactory.create(new EnhancerAffect(), true, "Mock cleared."));
                process.end(0, "OK");
                return;
            }

            // 只开入口、没带规则：到这里就可以返回了
            if (classPattern == null || methodPattern == null) {
                if (serveMessage != null) {
                    process.end(0, serveMessage);
                    return;
                }
                process.end(-1, "class-pattern and method-pattern are required.");
                return;
            }

            if (shouldRejectInstallUnderStrictMode()) {
                process.end(-1, STRICT_DISABLE_HINT);
                return;
            }

            Matcher<String> classNameMatcher = SearchUtils.classNameMatcher(classPattern, isRegEx);
            Matcher<String> methodNameMatcher = SearchUtils.classNameMatcher(methodPattern, isRegEx);

            Set<Class<?>> matchingClasses = GlobalOptions.isDisableSubClass
                    ? SearchUtils.searchClass(inst, classNameMatcher)
                    : SearchUtils.searchSubClass(inst, SearchUtils.searchClass(inst, classNameMatcher));

            if (matchingClasses.isEmpty()) {
                process.end(-1, "No class matched: " + classPattern);
                return;
            }

            ClassLoader selectedClassLoader = null;
            if (!StringUtils.isBlank(classLoaderHash)) {
                try {
                    selectedClassLoader = ClassLoaderUtils.getClassLoader(inst, classLoaderHash);
                } catch (Throwable e) {
                    process.end(-1, "Can not find classloader with hashCode: " + classLoaderHash
                            + ". Use `sc -d " + classPattern + " | grep classLoaderHash` to list the hashes.");
                    return;
                }
                Set<Class<?>> filtered = new LinkedHashSet<>();
                for (Class<?> candidate : matchingClasses) {
                    if (candidate.getClassLoader() == selectedClassLoader) {
                        filtered.add(candidate);
                    }
                }
                if (filtered.isEmpty()) {
                    process.end(-1, "No class matched in classloader " + classLoaderHash + ": " + classPattern
                            + ". Loaders that do have it: " + OgnlMockAdvice.describeClassLoaders(matchingClasses));
                    return;
                }
                matchingClasses = filtered;
            }

            EnhancerAffect affect = new EnhancerAffect();
            List<RetransformEntry> entries = new ArrayList<>();
            Map<Class<?>, Set<String>> methodsByTargetClass = new LinkedHashMap<>();

            for (Class<?> clazz : matchingClasses) {
                Class<?> targetClass = resolveEnhanceableClass(clazz);
                Set<String> matchedMethods = findMatchedMethods(targetClass, methodNameMatcher);
                if (matchedMethods.isEmpty()) {
                    continue;
                }
                methodsByTargetClass.computeIfAbsent(targetClass, key -> new LinkedHashSet<>()).addAll(matchedMethods);
            }

            if (methodsByTargetClass.isEmpty()) {
                process.end(-1, "No method matched: " + methodPattern);
                return;
            }

            StringBuilder verboseOutput = new StringBuilder();
            StringBuilder ruleOutput = new StringBuilder();
            for (Map.Entry<Class<?>, Set<String>> entry : methodsByTargetClass.entrySet()) {
                Class<?> targetClass = entry.getKey();
                Set<String> matchedMethods = entry.getValue();
                for (String summary : putRuntimeMocks(runtimeAdviceClass, targetClass, matchedMethods, this)) {
                    if (summary != null && ruleOutput.indexOf(summary) < 0) {
                        ruleOutput.append(summary).append('\n');
                    }
                }
                Set<String> allMockedMethods = getRuntimeMockedMethods(runtimeAdviceClass, targetClass);
                byte[] enhancedBytes = AsmMockEnhancer.enhance(targetClass, allMockedMethods);

                if (verbose) {
                    // 走命令输出而不是 logger：Arthas 控制台默认不打印插件 logger 的 info 日志
                    verboseOutput.append("Enhanced class ").append(targetClass.getName())
                            .append(" methods ").append(allMockedMethods).append(":\n")
                            .append(Decompiler.decompile(enhancedBytes)).append('\n');
                }
                if (!mockClass.contains(targetClass)) {
                    mockClass.add(targetClass);
                }
                entries.add(new RetransformEntry(targetClass.getName(),
                        enhancedBytes,
                        OgnlMockAdvice.resolveClassLoaderHash(targetClass),
                        OgnlMockAdvice.resolveClassLoaderName(targetClass)));
            }

            // 注册到 Arthas 全局 retransform 管理器
            Method method = ReflectUtils.findMethod(
                    "com.taobao.arthas.core.command.klass100.RetransformCommand.initTransformer()");
            method.setAccessible(true);
            method.invoke(null);
            RetransformCommand.addRetransformEntry(entries);
            inst.retransformClasses(methodsByTargetClass.keySet().toArray(new Class[0]));

            // 规则结果同时走两条通道：affect 的 message 让 HTTP exec 的 results[*].message 能看到，
            // EchoModel 让 telnet 控制台能看到（控制台只打印 echo，不打印 affect 的 message）
            String installedMessage = ruleOutput.length() == 0
                    ? "Mock installed."
                    : "Mock installed.\n" + ruleOutput.toString().trim();
            if (serveMessage != null) {
                installedMessage = serveMessage + "\n" + installedMessage;
            }
            process.appendResult(EnhancerModelFactory.create(affect, true, installedMessage));
            if (ruleOutput.length() > 0) {
                EchoModel ruleEcho = new EchoModel();
                ruleEcho.setContent(ruleOutput.toString().trim());
                process.appendResult(ruleEcho);
            }
            if (verboseOutput.length() > 0) {
                EchoModel echoModel = new EchoModel();
                echoModel.setContent(verboseOutput.toString());
                process.appendResult(echoModel);
            }
            process.end(0, "OK");
        } catch (Throwable e) {
            logger.warn("mock failed.", e);
            process.end(-1, "mock failed, beforeOgnl is: " + this.getBeforeOgnl() + ", afterOgnl is: "
                    + this.getAfterOgnl() + ", " + e.getMessage() + ", visit " + LogUtil.loggingFile()
                    + " for more details.");
        } finally {
            if (session.getLock() == lock) {
                session.unLock();
            }
        }

    }

    @SuppressWarnings("unchecked")
    private static List<String> describeRuntimeMocks(Class<?> runtimeAdviceClass) throws ReflectiveOperationException {
        if (runtimeAdviceClass == OgnlMockAdvice.class) {
            return OgnlMockAdvice.describeMocks();
        }
        Method method = runtimeAdviceClass.getMethod("describeMocks");
        return (List<String>) method.invoke(null);
    }

    /** --serve 或 --serve-route 任一出现都算要开入口。 */
    private boolean serveRequested() {
        return serve || (serveRoute != null && !serveRoute.trim().isEmpty())
                || (serveTarget != null && !serveTarget.trim().isEmpty());
    }

    private boolean encryptRequested() {
        return encrypt || (encryptSecret != null && !encryptSecret.trim().isEmpty());
    }

    /**
     * 在应用端口上开一个指向 Arthas HTTP 控制台的路由。
     *
     * @return 成功时的提示文案；失败时已经 end(-1, ...) 并返回 null
     */
    private String installConsoleRoute(CommandProcess process, Instrumentation inst) {
        String route = SpringHttpProxyInstaller.SpringProxyConfig.normalizeRoute(
                serveRoute == null || serveRoute.trim().isEmpty() ? "/arthas/**" : serveRoute);
        String targetHost = "127.0.0.1";
        int port = -1;
        if (serveTarget != null && !serveTarget.trim().isEmpty()) {
            String value = serveTarget.trim();
            int separator = value.lastIndexOf(':');
            if (separator <= 0 || separator == value.length() - 1) {
                process.end(-1, "--serve-target expects host:port, e.g. 127.0.0.1:8563");
                return null;
            }
            targetHost = value.substring(0, separator);
            try {
                port = Integer.parseInt(value.substring(separator + 1).trim());
            } catch (NumberFormatException e) {
                process.end(-1, "--serve-target expects host:port, e.g. 127.0.0.1:8563");
                return null;
            }
        } else {
            port = ArthasConsolePort.detect();
            if (port <= 0) {
                process.end(-1, "Arthas HTTP console is off in this JVM (attach with --http-port <port> first), "
                        + "so there is nothing to proxy. Nothing was injected.");
                return null;
            }
        }
        String[] secret = resolveEncryptSecret();
        SpringHttpProxyInstaller.SpringProxyConfig config = new SpringHttpProxyInstaller.SpringProxyConfig(
                route, targetHost, port, encrypt, secret[0], secret[1]);
        if (ConsoleRoutes.isServed(route)) {
            return "Console route already served: " + route + " -> " + targetHost + ":" + port
                    + ". Nothing injected again; mock --list shows it, mock --serve-off removes it.";
        }
        try {
            ConsoleRoutes.Outcome outcome = ConsoleRoutes.install(config, inst);
            if (outcome.getInstalled() <= 0) {
                if (outcome.hasConflicts()) {
                    process.end(-1, String.join(" ", outcome.getConflicts()));
                    return null;
                }
                String detail = outcome.getErrors().isEmpty() ? ""
                        : " (" + String.join("; ", outcome.getErrors()) + ")";
                process.end(-1, "No Spring MVC / WebFlux application found in this JVM"
                        + detail + ". --serve only works inside a Spring application.");
                return null;
            }
            String prefix = config.getRoutePrefix();
            StringBuilder message = new StringBuilder("Console route ready: ").append(route)
                    .append(" -> ").append(targetHost).append(':').append(port)
                    .append(" (").append(outcome.describeStack()).append(", ")
                    .append(encrypt ? ConsoleForwarder.AES : "plain").append("). ");
            message.append("Scripts can POST {\"action\":\"exec\",\"command\":\"mock --list\"} to ")
                    .append(prefix).append("/api");
            if (outcome.hasConflicts()) {
                message.append(' ').append(String.join(" ", outcome.getConflicts()));
            }
            return message.toString();
        } catch (Throwable e) {
            logger.warn("mock --serve failed", e);
            String reason = e.getMessage() == null ? e.getClass().getName() : e.getMessage();
            process.end(-1, "mock --serve failed: " + reason);
            return null;
        }
    }

    /** {@code --encrypt-secret key:iv}，不写就用默认 arthas:0123456789abcdef。 */
    private String[] resolveEncryptSecret() {
        String key = "arthas";
        String iv = "0123456789abcdef";
        if (encryptSecret != null && !encryptSecret.trim().isEmpty()) {
            String value = encryptSecret.trim();
            int separator = value.indexOf(':');
            if (separator > 0) {
                key = value.substring(0, separator);
                String tail = value.substring(separator + 1);
                iv = tail.isEmpty() ? iv : tail;
            } else {
                key = value;
            }
        }
        return new String[] { key, iv };
    }

    /** 同一时刻只允许一种按 id 的操作，返回 "enable"/"disable"/"remove" 或 null。 */
    private String firstRuleManagementOption() {
        String found = null;
        int count = 0;
        if (enableRule != null && !enableRule.trim().isEmpty()) {
            found = "enable";
            count++;
        }
        if (disableRule != null && !disableRule.trim().isEmpty()) {
            found = "disable";
            count++;
        }
        if (removeRule != null && !removeRule.trim().isEmpty()) {
            found = "remove";
            count++;
        }
        if (count > 1) {
            return "conflict";
        }
        return found;
    }

    private String applyRuleManagement(Class<?> runtimeAdviceClass, String ruleOp) {
        if ("conflict".equals(ruleOp)) {
            return "--enable / --disable / --remove cannot be combined.";
        }
        String rawId = "enable".equals(ruleOp) ? enableRule : ("disable".equals(ruleOp) ? disableRule : removeRule);
        long ruleId;
        try {
            ruleId = Long.parseLong(rawId.trim());
        } catch (NumberFormatException e) {
            return "rule id must be a number, e.g. --" + ruleOp + " 3";
        }
        try {
            if ("remove".equals(ruleOp)) {
                return removeRuleOnRuntime(runtimeAdviceClass, ruleId)
                        ? "Rule #" + ruleId + " removed."
                        : "No rule #" + ruleId + ". Run mock --list to see ids.";
            }
            boolean enabled = "enable".equals(ruleOp);
            return setRuleEnabledOnRuntime(runtimeAdviceClass, ruleId, enabled)
                    ? "Rule #" + ruleId + (enabled ? " enabled." : " disabled.")
                    : "No rule #" + ruleId + ". Run mock --list to see ids.";
        } catch (ReflectiveOperationException e) {
            return "Failed to update rule #" + ruleId + ": " + e.getMessage();
        }
    }

    private static boolean setRuleEnabledOnRuntime(Class<?> runtimeAdviceClass, long ruleId, boolean enabled)
            throws ReflectiveOperationException {
        if (runtimeAdviceClass == OgnlMockAdvice.class) {
            return OgnlMockAdvice.setRuleEnabled(ruleId, enabled);
        }
        Method method = runtimeAdviceClass.getMethod("setRuleEnabled", long.class, boolean.class);
        return Boolean.TRUE.equals(method.invoke(null, ruleId, enabled));
    }

    private static boolean removeRuleOnRuntime(Class<?> runtimeAdviceClass, long ruleId)
            throws ReflectiveOperationException {
        if (runtimeAdviceClass == OgnlMockAdvice.class) {
            return OgnlMockAdvice.removeRule(ruleId);
        }
        Method method = runtimeAdviceClass.getMethod("removeRule", long.class);
        return Boolean.TRUE.equals(method.invoke(null, ruleId));
    }

    private static String formatMockList(List<String> mockLines) {
        if (mockLines == null || mockLines.isEmpty()) {
            return "No active mocks.";
        }
        return "Active mocks:\n" + String.join("\n", mockLines);
    }

    private static Class<?> resolveEnhanceableClass(Class<?> clazz) {
        if (clazz == null) {
            return null;
        }
        String className = clazz.getName();
        if (!className.contains(SPRING_CGLIB_MARKER)
                && !className.contains(SPRING_CGLIB_MARKER_ALT)
                && !className.contains(CGLIB_MARKER)) {
            return clazz;
        }
        Class<?> superClass = clazz.getSuperclass();
        return superClass != null && superClass != Object.class ? superClass : clazz;
    }

    /**
     * 往系统 ClassLoader 追加的必须是"去掉冲突包"的副本。
     *
     * <p>{@code arthas-core.jar} 里带着未重定位的 Jackson（{@code com/fasterxml/**}）。整包追加后，
     * Spring Boot fat jar 应用里 Jackson 会被两个 ClassLoader 各加载一份：应用自身（BOOT-INF/lib，
     * LaunchedURLClassLoader）和系统 ClassLoader（父加载器，父优先），于是 {@code VerifyError: Bad return type}
     * 或 {@code IllegalAccessError: ... is in unnamed module of loader 'app'}。这里生成一份不含
     * {@code com/fasterxml/**} 的临时副本再追加，只让插件需要的类对业务类可见。</p>
     */
    private static File buildAdviceJar(File sourceJar) throws IOException {
        File filtered = adviceJarCacheFile(sourceJar);
        if (filtered.isFile() && filtered.length() > 0) {
            return filtered;
        }
        File target = File.createTempFile(filtered.getName() + ".", ".tmp");
        try (ZipFile zipFile = new ZipFile(sourceJar);
                ZipOutputStream out = new ZipOutputStream(new FileOutputStream(target))) {
            Enumeration<? extends ZipEntry> entries = zipFile.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (name.startsWith("com/fasterxml/") || name.startsWith("org/fife/")
                        || name.startsWith("io/termd/") || name.startsWith("one/profiler/")) {
                    continue;
                }
                if (entry.isDirectory()) {
                    continue;
                }
                ZipEntry copy = new ZipEntry(name);
                out.putNextEntry(copy);
                try (InputStream in = zipFile.getInputStream(entry)) {
                    copyStream(in, out);
                }
                out.closeEntry();
            }
        }
        if (filtered.exists() && !filtered.delete()) {
            logger.debug("Failed to replace cached advice jar {}", filtered);
        }
        Files.move(target.toPath(), filtered.toPath(), StandardCopyOption.REPLACE_EXISTING);
        return filtered;
    }

    private static File adviceJarCacheFile(File sourceJar) {
        String tmpDir = System.getProperty("java.io.tmpdir");
        return new File(tmpDir, "arthas-plugin-advice-" + sourceJar.getName() + "-" + sourceJar.length() + "-"
                + sourceJar.lastModified() + ".jar");
    }

    private static void copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
    }

    private static Class<?> ensureAdviceClassesVisible(Instrumentation instrumentation) {
        try {
            if (APPENDED_TO_SYSTEM_CLASSLOADER.compareAndSet(false, true)) {
                CodeSource codeSource = MockCommand.class.getProtectionDomain().getCodeSource();
                if (codeSource == null) {
                    return OgnlMockAdvice.class;
                }
                File currentJar = new File(codeSource.getLocation().toURI().getSchemeSpecificPart());
                if (currentJar.isFile()) {
                    instrumentation.appendToSystemClassLoaderSearch(new JarFile(buildAdviceJar(currentJar)));
                }
            }
            try {
                return Class.forName(OgnlMockAdvice.class.getName(), true, ClassLoader.getSystemClassLoader());
            } catch (ClassNotFoundException e) {
                return OgnlMockAdvice.class;
            }
        } catch (Exception e) {
            logger.warn("Failed to append mock command jar to system classloader search.", e);
            APPENDED_TO_SYSTEM_CLASSLOADER.set(false);
            return OgnlMockAdvice.class;
        }
    }

    private static java.util.List<String> putRuntimeMocks(Class<?> runtimeAdviceClass, Class<?> targetClass,
            Set<String> matchedMethods, MockCommand mockCommand) throws ReflectiveOperationException {
        java.util.List<String> summaries = new java.util.ArrayList<>();
        boolean ruleTraceId = mockCommand.ruleTraceIdEnabled();
        for (String methodName : matchedMethods) {
            if (runtimeAdviceClass == OgnlMockAdvice.class) {
                summaries.add(OgnlMockAdvice.putMockConfig(targetClass, methodName, mockCommand.getBeforeOgnl(),
                        mockCommand.getAfterOgnl(), mockCommand.getJsonPayload(), mockCommand.getExceptionOgnl(),
                        mockCommand.getWhenOgnl(), GlobalOptions.strict, ruleTraceId));
                continue;
            }
            Method method = runtimeAdviceClass.getMethod("putMockConfig", Class.class, String.class, String.class,
                    String.class, String.class, String.class, String.class, boolean.class, boolean.class);
            Object summary = method.invoke(null, targetClass, methodName, mockCommand.getBeforeOgnl(),
                    mockCommand.getAfterOgnl(), mockCommand.getJsonPayload(), mockCommand.getExceptionOgnl(),
                    mockCommand.getWhenOgnl(), GlobalOptions.strict, ruleTraceId);
            if (summary instanceof String) {
                summaries.add((String) summary);
            }
        }
        return summaries;
    }

    private static void removeRuntimeMock(Class<?> runtimeAdviceClass, Class<?> targetClass)
            throws ReflectiveOperationException {
        if (runtimeAdviceClass == OgnlMockAdvice.class) {
            OgnlMockAdvice.removeMock(targetClass);
            return;
        }
        Method method = runtimeAdviceClass.getMethod("removeMock", Class.class);
        method.invoke(null, targetClass);
    }

    private static Set<String> getRuntimeMockedMethods(Class<?> runtimeAdviceClass, Class<?> targetClass)
            throws ReflectiveOperationException {
        String[] mockedMethods;
        if (runtimeAdviceClass == OgnlMockAdvice.class) {
            mockedMethods = OgnlMockAdvice.getMockedMethods(targetClass);
        } else {
            Method method = runtimeAdviceClass.getMethod("getMockedMethods", Class.class);
            mockedMethods = (String[]) method.invoke(null, targetClass);
        }
        Set<String> methodNames = new LinkedHashSet<>();
        Collections.addAll(methodNames, mockedMethods);
        return methodNames;
    }

    private static Set<String> findMatchedMethods(Class<?> clazz, Matcher<String> methodNameMatcher) {
        Set<String> matchedMethods = new LinkedHashSet<>();
        for (Method method : clazz.getDeclaredMethods()) {
            if (!method.isBridge() && !method.isSynthetic() && methodNameMatcher.matching(method.getName())) {
                matchedMethods.add(method.getName());
            }
        }
        return matchedMethods;
    }

    private boolean shouldRejectInstallUnderStrictMode() {
        if (!GlobalOptions.strict) {
            return false;
        }
        return !StringUtils.isBlank(beforeOgnl)
                || !StringUtils.isBlank(afterOgnl)
                || !StringUtils.isBlank(jsonPayload)
                || !StringUtils.isBlank(exceptionOgnl)
                || !StringUtils.isBlank(whenOgnl);
    }

    private void clearMock(Instrumentation inst) {
        Set<Class<?>> classes = SearchUtils.searchClass(inst, SearchUtils.classNameMatcher(classPattern, isRegEx));
        Class<?> runtimeAdviceClass = ensureAdviceClassesVisible(inst);
        for (Class<?> clazz : classes) {
            restoreMockedClass(inst, runtimeAdviceClass, clazz, "clear");
            mockClass.remove(clazz);
        }
    }

    private void clearAllMocks(Instrumentation inst) {
        Class<?> runtimeAdviceClass = ensureAdviceClassesVisible(inst);
        for (Class<?> className : new ArrayList<>(mockClass)) {
            Set<Class<?>> classes = SearchUtils.searchClass(inst,
                    SearchUtils.classNameMatcher(className.getName(), false));
            for (Class<?> clazz : classes) {
                restoreMockedClass(inst, runtimeAdviceClass, clazz, "clear-all");
            }
            mockClass.remove(className);
        }
    }

    private void restoreMockedClass(Instrumentation inst, Class<?> runtimeAdviceClass, Class<?> clazz, String action) {
        try {
            inst.retransformClasses(clazz);
        } catch (Exception e) {
            logger.warn("Failed to retransform class on {}: {}", action, clazz.getName(), e);
        }
        try {
            removeRuntimeMock(runtimeAdviceClass, clazz);
        } catch (ReflectiveOperationException e) {
            logger.warn("Failed to remove runtime mock for class on {}: {}", action, clazz.getName(), e);
        }
    }

    static RuntimeException propagateMockException(Throwable throwable) {
        Throwable cause = throwable.getCause();
        if (cause instanceof RuntimeException) {
            throw (RuntimeException) cause;
        }
        return new RuntimeException(throwable);
    }

    public static class OgnlMockAdvice {

        private OgnlMockAdvice() {
        }

        private static final String OGNL_STRICT_FIELD_NAME = "_useStricterInvocation";
        private static final JSONReader.Feature[] AUTO_TYPE_FEATURES = new JSONReader.Feature[] {
                JSONReader.Feature.SupportAutoType
        };

        static Map<Class<?>, Map<String, List<MockConfig>>> mockCommands = new ConcurrentHashMap<>();

        /** 规则 id 自增序号：--list 里显示，用来按条 --enable / --disable / --remove。 */
        private static final java.util.concurrent.atomic.AtomicLong RULE_ID_SEQ =
                new java.util.concurrent.atomic.AtomicLong();

        /**
         * 注册一条 mock 规则。
         *
         * <p>不带 {@code --when} 的规则是兜底规则：注册时会清空该方法的其它规则（保持"重新 mock 即覆盖"的旧语义）；
         * 带 {@code --when} 的规则是条件规则：追加到列表，同一条表达式会被替换，多条按注册顺序匹配。</p>
         */
        public static String putMockConfig(Class<?> clz, String methodPattern, String beforeOgnl, String afterOgnl,
                String jsonPayload, String exceptionOgnl, String whenOgnl, boolean strict, boolean traceId) {
            Map<String, List<MockConfig>> methodMocks = mockCommands.computeIfAbsent(clz,
                    key -> new ConcurrentHashMap<>());
            String[] summary = new String[] { null };
            methodMocks.compute(methodPattern, (method, existing) -> {
                List<MockConfig> rules = existing == null ? new ArrayList<>() : new ArrayList<>(existing);
                long ruleId = -1L;
                int cleared = 0;
                int insertAt = -1;
                MockConfig replaced = null;
                boolean normalizedMatch = false;
                if (StringUtils.isBlank(whenOgnl)) {
                    // 不带 --when 是兜底规则：清空该方法所有规则，并把清掉的条数告诉调用方
                    cleared = rules.size();
                    rules.clear();
                } else {
                    String wanted = normalizeForCompare(whenOgnl);
                    List<MockConfig> kept = new ArrayList<>(rules.size());
                    for (MockConfig candidate : rules) {
                        if (normalizeForCompare(candidate.getWhenOgnl()).equals(wanted)) {
                            // 同一条 --when 再写一次是替换：沿用原 id 和原来的匹配位置，脚本里可以继续按 id 开关
                            if (replaced == null) {
                                replaced = candidate;
                                insertAt = kept.size();
                                ruleId = candidate.getId();
                                normalizedMatch = !whenOgnl.equals(candidate.getWhenOgnl());
                            }
                            continue;
                        }
                        kept.add(candidate);
                    }
                    rules = kept;
                }
                if (ruleId < 0) {
                    ruleId = RULE_ID_SEQ.incrementAndGet();
                }
                MockConfig fresh = new MockConfig(ruleId, beforeOgnl, afterOgnl, jsonPayload, exceptionOgnl, whenOgnl,
                        strict, traceId);
                if (insertAt >= 0 && insertAt <= rules.size()) {
                    rules.add(insertAt, fresh);
                } else {
                    rules.add(fresh);
                }
                summary[0] = describeRegistration(ruleId, rules.size(), cleared, replaced, normalizedMatch,
                        beforeOgnl, afterOgnl, jsonPayload, exceptionOgnl, traceId);
                return rules;
            });
            return summary[0];
        }

        /** 注册结果文案：新增 / 完全重复 / 同条件换了动作 / 兜底规则清掉了旧规则。 */
        private static String describeRegistration(long ruleId, int ruleCount, int cleared, MockConfig replaced,
                boolean normalizedMatch, String beforeOgnl, String afterOgnl, String jsonPayload,
                String exceptionOgnl, boolean traceId) {
            String suffix = " (method now has " + ruleCount + " rule" + (ruleCount == 1 ? "" : "s") + ")";
            if (cleared > 0) {
                return "Rule #" + ruleId + " added" + suffix + "; cleared " + cleared
                        + " previous rule(s) of this method, because no --when means catch-all.";
            }
            if (replaced == null) {
                return "Rule #" + ruleId + " added" + suffix + ".";
            }
            boolean sameBody = sameText(replaced.getBeforeOgnl(), beforeOgnl)
                    && sameText(replaced.getAfterOgnl(), afterOgnl)
                    && sameText(replaced.getJsonPayload(), jsonPayload)
                    && sameText(replaced.getExceptionOgnl(), exceptionOgnl)
                    && replaced.usesTraceId() == traceId;
            String how = normalizedMatch ? "same --when after normalization" : "same --when";
            if (sameBody) {
                return "Rule #" + ruleId + " already exists (" + how + ", identical action, id kept)" + suffix + ".";
            }
            return "Rule #" + ruleId + " replaced (" + how + ", action updated)" + suffix + ".";
        }

        /** 空白与引号写法不同但语义相同的 --when 视为同一条规则。 */
        private static String normalizeForCompare(String expression) {
            if (expression == null) {
                return "";
            }
            String normalized;
            try {
                normalized = normalizeMockExpression(expression);
            } catch (Throwable e) {
                normalized = expression;
            }
            if (normalized == null) {
                return "";
            }
            return normalized.replaceAll("\\s+", " ").trim();
        }

        private static boolean sameText(String left, String right) {
            String a = left == null ? "" : left.trim();
            String b = right == null ? "" : right.trim();
            return a.equals(b);
        }

        public static void removeMock(Class<?> clz) {
            mockCommands.remove(clz);
        }

        public static String[] getMockedMethods(Class<?> clz) {
            Map<String, List<MockConfig>> methodMocks = mockCommands.get(clz);
            if (methodMocks == null || methodMocks.isEmpty()) {
                return new String[0];
            }
            return methodMocks.keySet().toArray(new String[0]);
        }

        public static List<String> describeMocks() {
            List<String> lines = new ArrayList<>();
            for (Map.Entry<Class<?>, Map<String, List<MockConfig>>> classEntry : mockCommands.entrySet()) {
                String className = classEntry.getKey().getName();
                for (Map.Entry<String, List<MockConfig>> methodEntry : classEntry.getValue().entrySet()) {
                    List<MockConfig> rules = methodEntry.getValue();
                    for (int i = 0; i < rules.size(); i++) {
                        MockConfig config = rules.get(i);
                        String prefix = "#" + config.getId() + " " + className + "#" + methodEntry.getKey()
                                + (rules.size() > 1 ? "[rule " + (i + 1) + "/" + rules.size() + "]" : "");
                        lines.add(prefix
                                + " [enabled=" + config.isEnabled()
                                + ", when=" + (config.getWhenOgnl() == null ? "<always>" : config.getWhenOgnl())
                                + ", before=" + config.getBeforeOgnl()
                                + ", after=" + config.getAfterOgnl()
                                + ", json=" + config.getJsonPayload()
                                + ", exception=" + config.getExceptionOgnl()
                                + ", strict=" + config.isStrict()
                                + (config.usesTraceId() ? ", traceId=on" : "") + "]");
                    }
                }
            }
            lines.sort((left, right) -> {
                long leftId = ruleIdOf(left);
                long rightId = ruleIdOf(right);
                return leftId == rightId ? left.compareTo(right) : Long.compare(leftId, rightId);
            });
            return lines;
        }

        private static long ruleIdOf(String line) {
            if (line == null || !line.startsWith("#")) {
                return Long.MAX_VALUE;
            }
            int space = line.indexOf(' ');
            if (space <= 1) {
                return Long.MAX_VALUE;
            }
            try {
                return Long.parseLong(line.substring(1, space));
            } catch (NumberFormatException e) {
                return Long.MAX_VALUE;
            }
        }

        /** 按 id 打开/关闭整条规则；返回是否找到该规则。 */
        public static boolean setRuleEnabled(long ruleId, boolean enabled) {
            for (MockConfig config : allRules()) {
                if (config.getId() == ruleId) {
                    config.setEnabled(enabled);
                    return true;
                }
            }
            return false;
        }

        /** 按 id 删除整条规则；返回是否找到该规则。 */
        public static boolean removeRule(long ruleId) {
            boolean removed = false;
            for (Map.Entry<Class<?>, Map<String, List<MockConfig>>> classEntry : mockCommands.entrySet()) {
                for (Map.Entry<String, List<MockConfig>> methodEntry : classEntry.getValue().entrySet()) {
                    List<MockConfig> rules = methodEntry.getValue();
                    synchronized (rules) {
                        for (int i = rules.size() - 1; i >= 0; i--) {
                            if (rules.get(i).getId() == ruleId) {
                                rules.remove(i);
                                removed = true;
                            }
                        }
                    }
                }
            }
            return removed;
        }

        private static List<MockConfig> allRules() {
            List<MockConfig> all = new ArrayList<>();
            for (Map<String, List<MockConfig>> methodMocks : mockCommands.values()) {
                for (List<MockConfig> rules : methodMocks.values()) {
                    all.addAll(rules);
                }
            }
            return all;
        }

        public static boolean isSkipped(OgnlContext ognlContext) {
            return ognlContext != null && Boolean.TRUE.equals(ognlContext.skip);
        }

        public static Completion complete(OgnlContext ognlContext, Class<?> clazz, Object returned, Throwable thrown) {
            if (ognlContext == null) {
                return new Completion(returned, thrown);
            }

            ognlContext.setOriginReturnObj(returned);
            if (!Boolean.TRUE.equals(ognlContext.skip)) {
                // 还原原始返回值但不算作“OGNL 已覆盖返回值”，null 才能被显式 mock 出来
                ognlContext.resetReturnObj(returned);
            }
            ognlContext.setThrowExp(thrown);

            OgnlMockAdvice.invoke(ognlContext, clazz, null, null, true);

            Object finalReturn = returned;
            Throwable finalThrowable = thrown;
            if (ognlContext.isReturnObjAssigned()) {
                finalReturn = ognlContext.returnObj;
                finalThrowable = null;
            }
            if (ognlContext.getThrowExp() != null) {
                finalThrowable = ognlContext.getThrowExp();
            }
            return new Completion(finalReturn, finalThrowable);
        }

        public static OgnlContext invoke(Object target,
                Class<?> clazz,
                String methodName,
                Object[] args,
                boolean isAfter) {
            if (isAfter) {
                if (!(target instanceof OgnlContext)) {
                    return null;
                }
                OgnlContext existingContext = (OgnlContext) target;
                if (clazz == null) {
                    clazz = existingContext.getClazz();
                }
                if (methodName == null && existingContext.getMethod() != null) {
                    methodName = existingContext.getMethod().getName();
                }
                MockConfig afterConfig = asMockConfig(existingContext.getActiveMock());
                if (afterConfig == null) {
                    afterConfig = selectMockConfig(getMockConfigs(clazz, methodName), existingContext);
                }
                if (afterConfig == null || afterConfig.getAfterOgnl() == null) {
                    return existingContext;
                }
                existingContext.setActiveMock(afterConfig);
                try {
                    bindTraceVariable(existingContext, afterConfig.usesTraceId());
                    bindJsonArgumentIfNecessary(existingContext, clazz, methodName, afterConfig, true);
                    getExpressionResult(afterConfig.getAfterOgnl(), existingContext, afterConfig.isStrict());
                } catch (Throwable e) {
                    throw MockCommand.propagateMockException(e);
                }
                return existingContext;
            }

            List<MockConfig> rules = getMockConfigs(clazz, methodName);
            if (rules == null || rules.isEmpty()) {
                return null;
            }

            OgnlContext ognlContext = OgnlContext.init(clazz.getClassLoader(), clazz,
                    resolveArthasMethod(clazz, methodName), target, args, null);
            // 只有显式开启 --trace-id 的规则才解析 traceId，其余规则零开销
            bindTraceVariable(ognlContext, rulesRequireTraceId(rules));

            MockConfig mockConfig = selectMockConfig(rules, ognlContext);
            if (mockConfig == null) {
                // 所有 --when 条件都不满足：按原始逻辑执行，不做任何 mock
                ognlContext.skip = false;
                return ognlContext;
            }
            ognlContext.setActiveMock(mockConfig);

            if (mockConfig.getBeforeOgnl() == null && StringUtils.isBlank(mockConfig.getExceptionOgnl())) {
                // 只有 -a 时方法体仍需正常执行，mock 只替换返回值/异常
                ognlContext.skip = false;
                return ognlContext;
            }

            Object exceptionResult = null;
            boolean hasExceptionMock = false;
            try {
                bindJsonArgumentIfNecessary(ognlContext, clazz, methodName, mockConfig, false);
                if (!StringUtils.isBlank(mockConfig.getExceptionOgnl())) {
                    hasExceptionMock = true;
                    exceptionResult = getExpressionResult(mockConfig.getExceptionOgnl(), ognlContext,
                            mockConfig.isStrict());
                }
                if (mockConfig.getBeforeOgnl() != null) {
                    getExpressionResult(mockConfig.getBeforeOgnl(), ognlContext, mockConfig.isStrict());
                }
            } catch (Throwable e) {
                throw MockCommand.propagateMockException(e);
            }

            if (hasExceptionMock) {
                // 校验放在 catch 之外，避免明确的参数错误被包装成 RuntimeException
                if (!(exceptionResult instanceof Throwable)) {
                    throw new IllegalArgumentException(
                            "mock --exception expression must evaluate to java.lang.Throwable, but got "
                                    + (exceptionResult == null ? "null" : exceptionResult.getClass().getName())
                                    + ", for example: -e 'new java.lang.IllegalStateException(\"boom\")'");
                }
                ognlContext.setThrowExp((Throwable) exceptionResult);
                ognlContext.skip = true;
            }

            return ognlContext;
        }

        private static String resolveClassLoaderHash(Class<?> clazz) {
            try {
                return Integer.toHexString(System.identityHashCode(clazz.getClassLoader()));
            } catch (Throwable e) {
                logger.debug("Failed to resolve classloader hash for {}", clazz.getName(), e);
                return null;
            }
        }

        private static String resolveClassLoaderName(Class<?> clazz) {
            ClassLoader classLoader = clazz.getClassLoader();
            return classLoader == null ? null : classLoader.getClass().getName();
        }

        /** 同一个类名可能被多个 ClassLoader 加载，把各自的 hash 列出来方便用户挑 {@code -c}。 */
        private static String describeClassLoaders(Set<Class<?>> classes) {
            Map<String, Integer> counts = new LinkedHashMap<>();
            for (Class<?> clazz : classes) {
                counts.merge(resolveClassLoaderHash(clazz) + " (" + resolveClassLoaderName(clazz) + ")", 1,
                        Integer::sum);
            }
            return counts.toString();
        }

        private static void bindJsonArgumentIfNecessary(OgnlContext ognlContext,
                Class<?> clazz,
                String methodName,
                MockConfig mockConfig,
                boolean isAfter) {
            if (ognlContext == null || mockConfig == null || mockConfig.getJsonPayload() == null
                    || mockConfig.getJsonPayload().trim().isEmpty()) {
                return;
            }
            Method method = resolveReflectiveMethod(clazz, methodName, ognlContext.getParams());
            ognlContext.setJson(resolveTypedJsonValue(mockConfig.getJsonPayload(), method, ognlContext.getParams(), isAfter));
        }

        private static Object resolveTypedJsonValue(String jsonPayload, Method method, Object[] params, boolean isAfter) {
            Object parsedJson = parseJsonPayload(jsonPayload);
            if (isAfter) {
                return convertOrFallback(parsedJson, method.getGenericReturnType(), jsonPayload);
            }
            if (params == null || params.length == 0) {
                return parsedJson;
            }
            Type[] parameterTypes = method.getGenericParameterTypes();
            if (params.length == 1) {
                return convertOrFallback(parsedJson, parameterTypes[0], jsonPayload);
            }
            if (parsedJson instanceof List) {
                List<?> jsonArray = (List<?>) parsedJson;
                Object[] converted = new Object[params.length];
                for (int i = 0; i < params.length && i < jsonArray.size(); i++) {
                    converted[i] = convertOrFallback(jsonArray.get(i), parameterTypes[i], jsonPayload);
                }
                return converted;
            }
            return parsedJson;
        }

        /**
         * 把 JSON 转成方法参数 / 返回值声明的类型；转不了就按原始 JSON 结构保留。
         *
         * <p>{@code -j} 有两种用法：给入参 / 返回值当模板（转成声明类型，最好用），或者纯当一个配置对象
         * 喂给 OGNL（{@code #json}）。后一种场景下 payload 天生不可能转成 {@code long}、{@code String}
         * 这类标量参数，以前会直接抛 {@code parseLong error} 把请求打成 500；现在退回原始结构，
         * 让表达式自己决定怎么用。带 {@code @type} 的 payload 属于显式声明类型，转换失败照旧报错。</p>
         */
        private static Object convertOrFallback(Object parsedJson, Type targetType, String jsonPayload) {
            if (parsedJson == null) {
                return null;
            }
            try {
                return convertJsonValue(parsedJson, targetType);
            } catch (RuntimeException e) {
                if (jsonPayload != null && jsonPayload.contains("@type")) {
                    throw e;
                }
                return parsedJson;
            }
        }

        private static Object getExpressionResult(String express, OgnlContext ognlContext, boolean strict)
                throws ExpressException {
            StrictState strictState = syncStrictState(strict);
            ClassLoader classLoader = ognlContext == null ? null : ognlContext.getLoader();
            try {
                // 绑定目标类自己的 ClassLoader：fat jar / 多加载器应用里，TCCL 不一定是目标类所在加载器，
                // 用 TCCL 会让 new / 静态引用解析到另一份类（表现为 ClassNotFound 或类重复加载）
                Express expressInstance = classLoader == null
                        ? ExpressFactory.threadLocalExpress(ognlContext)
                        : ExpressFactory.unpooledExpress(classLoader).bind(ognlContext);
                return expressInstance.get(normalizeMockExpression(express));
            } finally {
                restoreStrictState(strictState);
            }
        }

        /**
         * mock 表达式规范化：
         * <ul>
         *   <li>{@code #json} -&gt; {@code #this.json}</li>
         *   <li>{@code #traceId} -&gt; {@code #this.traceId}（仅当该条 mock 带 {@code --trace-id} 时才会被解析）</li>
         *   <li>{@code .startswith(} / {@code .endswith(} -&gt; {@code .startsWith(} / {@code .endsWith(}</li>
         * </ul>
         */
        private static String normalizeMockExpression(String express) {
            if (express == null || express.isEmpty()) {
                return express;
            }
            String normalized = normalizeJsonAlias(express);
            normalized = replaceOutsideQuotes(normalized, "#traceId", "#this.traceId", true);
            normalized = replaceOutsideQuotes(normalized, ".startswith(", ".startsWith(", false);
            normalized = replaceOutsideQuotes(normalized, ".endswith(", ".endsWith(", false);
            return normalized;
        }

        private static String replaceOutsideQuotes(String express, String target, String replacement,
                boolean requireIdentifierBoundary) {
            StringBuilder builder = new StringBuilder(express.length() + 16);
            boolean inSingleQuote = false;
            boolean inDoubleQuote = false;
            int index = 0;
            while (index < express.length()) {
                char ch = express.charAt(index);
                if (ch == '\'' && !inDoubleQuote && !isEscaped(express, index)) {
                    inSingleQuote = !inSingleQuote;
                } else if (ch == '"' && !inSingleQuote && !isEscaped(express, index)) {
                    inDoubleQuote = !inDoubleQuote;
                }
                if (!inSingleQuote && !inDoubleQuote && express.startsWith(target, index)
                        && (!requireIdentifierBoundary || hasIdentifierBoundary(express, index + target.length()))) {
                    builder.append(replacement);
                    index += target.length();
                    continue;
                }
                builder.append(ch);
                index++;
            }
            return builder.toString();
        }

        private static boolean hasIdentifierBoundary(String express, int index) {
            if (index >= express.length()) {
                return true;
            }
            char next = express.charAt(index);
            return !Character.isLetterOrDigit(next) && next != '_' && next != '$';
        }

        private static StrictState syncStrictState(boolean strict) {
            boolean previousGlobalStrict = GlobalOptions.strict;
            boolean previousOgnlStrict = previousGlobalStrict;
            boolean ognlFieldAccessible = false;
            try {
                Field field = OgnlRuntime.class.getDeclaredField(OGNL_STRICT_FIELD_NAME);
                field.setAccessible(true);
                previousOgnlStrict = field.getBoolean(null);
                ognlFieldAccessible = true;
                if (previousOgnlStrict != strict) {
                    updateStrictField(field, strict);
                }
            } catch (ReflectiveOperationException e) {
                logger.debug("Failed to sync OGNL strict invocation for mock command.", e);
            }
            if (previousGlobalStrict != strict) {
                GlobalOptions.strict = strict;
            }
            return new StrictState(previousGlobalStrict, previousOgnlStrict, ognlFieldAccessible);
        }

        private static void restoreStrictState(StrictState strictState) {
            if (strictState == null) {
                return;
            }
            if (GlobalOptions.strict != strictState.previousGlobalStrict) {
                GlobalOptions.strict = strictState.previousGlobalStrict;
            }
            if (!strictState.ognlFieldAccessible) {
                return;
            }
            try {
                Field field = OgnlRuntime.class.getDeclaredField(OGNL_STRICT_FIELD_NAME);
                field.setAccessible(true);
                boolean current = field.getBoolean(null);
                if (current != strictState.previousOgnlStrict) {
                    updateStrictField(field, strictState.previousOgnlStrict);
                }
            } catch (ReflectiveOperationException e) {
                logger.debug("Failed to restore OGNL strict invocation for mock command.", e);
            }
        }

        private static String normalizeJsonAlias(String express) {
            if (express == null || !express.contains("#json")) {
                return express;
            }
            StringBuilder builder = new StringBuilder(express.length() + 16);
            boolean inSingleQuote = false;
            boolean inDoubleQuote = false;
            for (int i = 0; i < express.length(); i++) {
                char ch = express.charAt(i);
                if (ch == '\'' && !inDoubleQuote && !isEscaped(express, i)) {
                    inSingleQuote = !inSingleQuote;
                } else if (ch == '"' && !inSingleQuote && !isEscaped(express, i)) {
                    inDoubleQuote = !inDoubleQuote;
                }
                if (!inSingleQuote && !inDoubleQuote && startsWithJsonAlias(express, i)) {
                    builder.append("#this.json");
                    i += 4;
                    continue;
                }
                builder.append(ch);
            }
            return builder.toString();
        }

        private static boolean startsWithJsonAlias(String express, int index) {
            if (!express.startsWith("#json", index)) {
                return false;
            }
            int nextIndex = index + 5;
            if (nextIndex >= express.length()) {
                return true;
            }
            char next = express.charAt(nextIndex);
            return !Character.isLetterOrDigit(next) && next != '_' && next != '$';
        }

        private static boolean isEscaped(String text, int index) {
            int backslashCount = 0;
            for (int i = index - 1; i >= 0 && text.charAt(i) == '\\'; i--) {
                backslashCount++;
            }
            return backslashCount % 2 != 0;
        }

        private static Object convertJsonValue(Object parsedJson, Type targetType) {
            if (parsedJson == null) {
                return null;
            }
            if (targetType instanceof Class && ((Class<?>) targetType).isInstance(parsedJson)) {
                return parsedJson;
            }
            return JSON.parseObject(JSON.toJSONString(parsedJson), targetType, AUTO_TYPE_FEATURES);
        }

        private static Object parseJsonPayload(String express) {
            return JSON.parse(express.trim(), AUTO_TYPE_FEATURES);
        }

        private static Method resolveReflectiveMethod(Class<?> clazz, String methodName, Object[] args) {
            if (clazz == null || methodName == null) {
                throw new IllegalArgumentException("Unable to resolve reflective method for JSON payload binding");
            }
            int parameterCount = args == null ? -1 : args.length;
            List<Method> candidates = new ArrayList<>();
            for (Method method : clazz.getDeclaredMethods()) {
                if (!method.isBridge()
                        && !method.isSynthetic()
                        && method.getName().equals(methodName)
                        && (parameterCount < 0 || method.getParameterTypes().length == parameterCount)) {
                    candidates.add(method);
                }
            }
            if (candidates.isEmpty()) {
                throw new IllegalArgumentException("No reflective method named '" + methodName + "' found on "
                        + clazz.getName());
            }
            if (candidates.size() > 1) {
                throw new IllegalArgumentException("JSON payload binding does not support overloaded method: "
                        + clazz.getName() + "#" + methodName + ", please use explicit OGNL instead");
            }
            return candidates.get(0);
        }


        private static void updateStrictField(Field field, boolean value) throws ReflectiveOperationException {
            try {
                field.setBoolean(null, value);
            } catch (IllegalAccessException e) {
                updateStrictFieldWithUnsafe(field, value);
            }
        }

        private static void updateStrictFieldWithUnsafe(Field field, boolean value) throws ReflectiveOperationException {
            Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
            Field theUnsafeField = unsafeClass.getDeclaredField("theUnsafe");
            theUnsafeField.setAccessible(true);
            Object unsafe = theUnsafeField.get(null);
            Object staticFieldBase = unsafeClass.getMethod("staticFieldBase", Field.class).invoke(unsafe, field);
            long staticFieldOffset = ((Number) unsafeClass.getMethod("staticFieldOffset", Field.class)
                    .invoke(unsafe, field)).longValue();
            unsafeClass.getMethod("putBoolean", Object.class, long.class, boolean.class)
                    .invoke(unsafe, staticFieldBase, staticFieldOffset, value);
        }

        private static List<MockConfig> getMockConfigs(Class<?> clazz, String methodName) {
            if (clazz == null || methodName == null) {
                return null;
            }
            Map<String, List<MockConfig>> methodMocks = mockCommands.get(clazz);
            if (methodMocks == null) {
                return null;
            }
            return methodMocks.get(methodName);
        }

        private static MockConfig selectMockConfig(List<MockConfig> rules, OgnlContext ognlContext) {
            if (rules == null || rules.isEmpty()) {
                return null;
            }
            for (MockConfig rule : rules) {
                if (!rule.isEnabled()) {
                    continue;
                }
                String whenOgnl = rule.getWhenOgnl();
                if (whenOgnl == null || whenOgnl.trim().isEmpty()) {
                    return rule;
                }
                try {
                    Object matched = getExpressionResult(whenOgnl, ognlContext, rule.isStrict());
                    if (Boolean.TRUE.equals(matched)) {
                        return rule;
                    }
                } catch (Throwable e) {
                    logger.debug("mock --when expression failed, treat as not matched: {}", whenOgnl, e);
                }
            }
            return null;
        }

        private static MockConfig asMockConfig(Object activeMock) {
            return activeMock instanceof MockConfig ? (MockConfig) activeMock : null;
        }

        private static boolean rulesRequireTraceId(List<MockConfig> rules) {
            if (rules == null) {
                return false;
            }
            for (MockConfig rule : rules) {
                if (rule.usesTraceId()) {
                    return true;
                }
            }
            return false;
        }

        private static void bindTraceVariable(OgnlContext ognlContext, boolean required) {
            if (!required || ognlContext == null || ognlContext.getTraceId() != null) {
                return;
            }
            try {
                ognlContext.setTraceId(TraceVariableResolver.resolve());
            } catch (Throwable e) {
                logger.debug("Failed to resolve trace variable for mock.", e);
            }
        }


        private static final class MockConfig {
            private final String beforeOgnl;
            private final String afterOgnl;
            private final String jsonPayload;
            private final String exceptionOgnl;
            private final String whenOgnl;
            private final boolean strict;
            private final boolean traceId;
            private final long id;
            private volatile boolean enabled = true;

            private MockConfig(long id, String beforeOgnl, String afterOgnl, String jsonPayload, String exceptionOgnl,
                    String whenOgnl, boolean strict, boolean traceId) {
                this.id = id;
                this.beforeOgnl = beforeOgnl;
                this.afterOgnl = afterOgnl;
                this.jsonPayload = jsonPayload;
                this.exceptionOgnl = exceptionOgnl;
                this.whenOgnl = whenOgnl;
                this.strict = strict;
                this.traceId = traceId;
            }

            private String getBeforeOgnl() {
                return beforeOgnl;
            }

            private String getAfterOgnl() {
                return afterOgnl;
            }

            private String getJsonPayload() {
                return jsonPayload;
            }

            private String getExceptionOgnl() {
                return exceptionOgnl;
            }

            private String getWhenOgnl() {
                return whenOgnl;
            }

            private boolean isStrict() {
                return strict;
            }

            private boolean usesTraceId() {
                return traceId;
            }

            private long getId() {
                return id;
            }

            private boolean isEnabled() {
                return enabled;
            }

            private void setEnabled(boolean enabled) {
                this.enabled = enabled;
            }
        }

        private static final class StrictState {
            private final boolean previousGlobalStrict;
            private final boolean previousOgnlStrict;
            private final boolean ognlFieldAccessible;

            private StrictState(boolean previousGlobalStrict, boolean previousOgnlStrict, boolean ognlFieldAccessible) {
                this.previousGlobalStrict = previousGlobalStrict;
                this.previousOgnlStrict = previousOgnlStrict;
                this.ognlFieldAccessible = ognlFieldAccessible;
            }
        }

        public static final class Completion {
            private final Object returnValue;
            private final Throwable throwable;

            private Completion(Object returnValue, Throwable throwable) {
                this.returnValue = returnValue;
                this.throwable = throwable;
            }

            public Object getReturnValue() {
                return returnValue;
            }

            public Throwable getThrowable() {
                return throwable;
            }
        }

        private static ArthasMethod resolveArthasMethod(Class<?> clazz, String methodName) {
            for (Method method : clazz.getDeclaredMethods()) {
                if (method.getName().equals(methodName)) {
                    return new ArthasMethod(clazz, methodName, descriptor(method.getParameterTypes()));
                }
            }
            throw new IllegalArgumentException("No method named '" + methodName + "' found on " + clazz.getName());
        }

        private static String descriptor(Class<?>[] parameterTypes) {
            StringBuilder builder = new StringBuilder();
            for (Class<?> parameterType : parameterTypes) {
                builder.append(toDescriptor(parameterType));
            }
            return builder.toString();
        }

        private static String toDescriptor(Class<?> type) {
            if (type.isPrimitive()) {
                if (type == void.class) {
                    return "V";
                }
                if (type == boolean.class) {
                    return "Z";
                }
                if (type == byte.class) {
                    return "B";
                }
                if (type == char.class) {
                    return "C";
                }
                if (type == short.class) {
                    return "S";
                }
                if (type == int.class) {
                    return "I";
                }
                if (type == long.class) {
                    return "J";
                }
                if (type == float.class) {
                    return "F";
                }
                if (type == double.class) {
                    return "D";
                }
            }
            if (type.isArray()) {
                return type.getName().replace('.', '/');
            }
            return "L" + type.getName().replace('.', '/') + ";";
        }

    }
}
