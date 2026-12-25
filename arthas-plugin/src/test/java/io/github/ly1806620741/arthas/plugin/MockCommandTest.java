package io.github.ly1806620741.arthas.plugin;

import java.io.File;
import java.lang.instrument.Instrumentation;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarFile;

import com.taobao.arthas.core.GlobalOptions;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.cglib.proxy.Enhancer;
import org.springframework.cglib.proxy.MethodInterceptor;

import com.taobao.arthas.core.server.ArthasBootstrap;
import com.taobao.arthas.core.shell.command.CommandProcess;
import com.taobao.arthas.core.shell.session.Session;

import demo.MathGame;
import net.bytebuddy.agent.ByteBuddyAgent;
import com.taobao.middleware.cli.annotations.Description;

public class MockCommandTest {

    @Test
    @DisplayName("测试MockCommand能够正确mock方法并且不抛出异常")
    void testProcess() throws Throwable {

        Instrumentation instrumentation = ByteBuddyAgent.install();

        {
            // 测试前工作 重定位spyjar
        appendSpyJar(instrumentation);
        }

        {
            // 测试前工作 初始化arthas
            ArthasBootstrap instance = ArthasBootstrap.getInstance(instrumentation, "ip=127.0.0.1");
            GlobalOptions.strict = false;
        }

        CommandProcess commandProcess;
        {
            // 测试前工作 mock session
            commandProcess = Mockito.mock(CommandProcess.class);
            Session session = Mockito.mock(Session.class);
            Mockito.doReturn(session).when(commandProcess).session();
            Mockito.doReturn(true).when(session).tryLock();
            Mockito.doReturn(instrumentation).when(session).getInstrumentation();

        }

        MathGame game = new MathGame();

        {
            // 原本的异常
            Assertions.assertThrows(IllegalArgumentException.class, () -> {
                game.primeFactors(0);
            });
        }

        { // 中断原逻辑测试
            MockCommand mockCommand = buildMockCommand("demo.MathGame", "primeFactors", "#this.returnObj=null");
            Assertions.assertEquals(mockCommand.getClassPattern(), "demo.MathGame");
            { // before mock null
                mockCommand.process(commandProcess);
                Assertions.assertNull(game.primeFactors(0));
            }
        }
    }

    @Test
    @DisplayName("测试帮助文案包含双层多态 JSON 预解析示例")
    void testDescriptionContainsDoublePolymorphismJsonExample() {
        Description description = MockCommand.class.getAnnotation(Description.class);
        Assertions.assertNotNull(description);
        Assertions.assertTrue(description.value().contains("双层多态(外层容器也带 @type)"));
        Assertions.assertTrue(description.value().contains("\"@type\":\"demo.DemoApplication$AnimalResult\""));
        Assertions.assertTrue(description.value().contains("\"@type\":\"demo.DemoApplication$Dog\""));
        Assertions.assertTrue(description.value().contains("#this.params[0]=#json"));
    }

    @Test
    @DisplayName("AI:测试propagateMockException能够正确处理不同类型的异常")
    void testPropagateMockExceptionReturnsRuntimeCauseDirectly() {
        RuntimeException cause = new IllegalStateException("boom");
        Throwable throwable = new Exception("wrapper", cause);

        RuntimeException runtimeException = Assertions.assertThrows(RuntimeException.class,
                () -> MockCommand.propagateMockException(throwable));
        Assertions.assertSame(cause, runtimeException);
    }

    @Test
    @DisplayName("AI:测试propagateMockException能够正确处理checked异常")
    void testPropagateMockExceptionWrapsCheckedCause() {
        Throwable checkedCause = new Throwable("checked");
        Throwable throwable = new Exception("wrapper", checkedCause);

        RuntimeException runtimeException = MockCommand.propagateMockException(throwable);
        Assertions.assertSame(throwable, runtimeException.getCause());
    }

    @Test
    @DisplayName("AI:测试propagateMockException能够正确处理没有cause的异常")
    void testPropagateMockExceptionWrapsThrowableWithoutCause() {
        Throwable throwable = new Exception("wrapper-without-cause");

        RuntimeException runtimeException = MockCommand.propagateMockException(throwable);
        Assertions.assertSame(throwable, runtimeException.getCause());
    }

    @Test
    @DisplayName("AI:测试propagateMockException能够正确处理Error类型的cause,不是为什么搞那么多发散的case")
    void testPropagateMockExceptionWrapsErrorCause() {
        Error errorCause = new AssertionError("boom");
        Throwable throwable = new Exception("wrapper", errorCause);

        RuntimeException runtimeException = MockCommand.propagateMockException(throwable);
        Assertions.assertSame(throwable, runtimeException.getCause());
    }

    @Test
    @DisplayName("测试afterOgnl能够覆盖方法返回值")
    void testAfterOgnlCanOverrideReturnValue() throws Throwable {

        Instrumentation instrumentation = ByteBuddyAgent.install();

        {
        appendSpyJar(instrumentation);
        }

        {
            ArthasBootstrap instance = ArthasBootstrap.getInstance(instrumentation, "ip=127.0.0.1");
            GlobalOptions.strict = false;
        }

        CommandProcess commandProcess;
        {
            commandProcess = Mockito.mock(CommandProcess.class);
            Session session = Mockito.mock(Session.class);
            Mockito.doReturn(session).when(commandProcess).session();
            Mockito.doReturn(true).when(session).tryLock();
            Mockito.doReturn(instrumentation).when(session).getInstrumentation();
        }

        MathGame game = new MathGame();
        MockCommand mockCommand = buildAfterMockCommand("demo.MathGame", "primeFactors", "#this.returnObj=null");

        mockCommand.process(commandProcess);
        Assertions.assertNull(game.primeFactors(12));
    }

    @Test
    @DisplayName("测试同一个类的不同方法互不影响")
    void testSameClassDifferentMethodsDoNotOverrideEachOther() throws Throwable {

        Instrumentation instrumentation = ByteBuddyAgent.install();

        {
        appendSpyJar(instrumentation);
        }

        {
            ArthasBootstrap instance = ArthasBootstrap.getInstance(instrumentation, "ip=127.0.0.1");
            GlobalOptions.strict = false;
        }

        CommandProcess commandProcess;
        {
            commandProcess = Mockito.mock(CommandProcess.class);
            Session session = Mockito.mock(Session.class);
            Mockito.doReturn(session).when(commandProcess).session();
            Mockito.doReturn(true).when(session).tryLock();
            Mockito.doReturn(instrumentation).when(session).getInstrumentation();
        }

        DualMethodTarget target = new DualMethodTarget();

        buildMockCommand(DualMethodTarget.class.getName(), "first",
                "#this.returnObj=new java.lang.String('mock-first')")
                .process(commandProcess);
        buildMockCommand(DualMethodTarget.class.getName(), "second",
                "#this.returnObj=new java.lang.String('mock-second')")
                .process(commandProcess);

        Assertions.assertEquals("mock-first", target.first());
        Assertions.assertEquals("mock-second", target.second());
    }

    @Test
    @DisplayName("测试 --list 能查看当前 mock 列表")
    void testListMocks() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();

        buildAfterMockCommand(ListTarget.class.getName(), "name",
                "#this.returnObj=new java.lang.String('listed')")
                .process(mockCommandProcess(instrumentation));

        MockCommand listCommand = new MockCommand();
        listCommand.setList(true);
        CommandProcess listProcess = mockCommandProcess(instrumentation);

        listCommand.process(listProcess);

        Mockito.verify(listProcess).end(Mockito.eq(0), Mockito.contains(ListTarget.class.getName() + "#name"));
        Assertions.assertEquals("listed", new ListTarget().name());
    }

    @Test
    @DisplayName("测试 spring cglib 代理类名可以正常 mock")
    void testSpringCglibProxyClassCanBeMocked() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();
        CommandProcess commandProcess = mockCommandProcess(instrumentation);

        CglibProxyTarget proxy = createCglibProxy();
        Assertions.assertTrue(proxy.getClass().getName().contains("CGLIB"), proxy.getClass().getName());

        MockCommand mockCommand = buildAfterMockCommand(proxy.getClass().getName(), "value",
                "#this.returnObj=new java.lang.String('mock-cglib')");

        mockCommand.process(commandProcess);

        Mockito.verify(commandProcess).end(Mockito.eq(0), Mockito.eq("OK"));
        Assertions.assertEquals("mock-cglib", proxy.value());
    }

    @Test
    @DisplayName("测试 spring cglib mock 会使用安装时捕获的 strict 配置")
    void testSpringCglibMockUsesCapturedStrictSettingAtRuntime() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();
        CommandProcess commandProcess = mockCommandProcess(instrumentation);

        CglibProxyTarget proxy = createCglibProxy();
        MockCommand mockCommand = buildAfterMockCommand(proxy.getClass().getName(), "value",
                "#this.returnObj=new java.lang.String('mock-cglib-strict')");

        GlobalOptions.strict = false;
        mockCommand.process(commandProcess);

        GlobalOptions.strict = true;
        try {
            Mockito.verify(commandProcess).end(Mockito.eq(0), Mockito.eq("OK"));
            Assertions.assertEquals("mock-cglib-strict", proxy.value());
        } finally {
            GlobalOptions.strict = false;
        }
    }

    @Test
    @DisplayName("测试 strict=true 时安装 mock 会直接提示先执行 options strict false")
    void testMockInstallShouldRejectStrictModeBeforeRuntimeFailure() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();
        CommandProcess commandProcess = mockCommandProcess(instrumentation);

        MockCommand mockCommand = buildAfterMockCommand(ListTarget.class.getName(), "name", "#this.returnObj=null");

        boolean previousStrict = GlobalOptions.strict;
        GlobalOptions.strict = true;
        try {
            mockCommand.process(commandProcess);
        } finally {
            GlobalOptions.strict = previousStrict;
        }

        Mockito.verify(commandProcess).end(Mockito.eq(-1), Mockito.contains("options strict false"));
        Assertions.assertEquals("name", new ListTarget().name());
    }

    @Test
    @DisplayName("测试 -c 指定目标类所在 ClassLoader 的 hash 时规则正常安装")
    void testClassLoaderHashOptionKeepsMatchingClass() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();
        CommandProcess commandProcess = mockCommandProcess(instrumentation);

        ClassLoader targetLoader = JsonScalarParamTarget.class.getClassLoader();
        String hash = Integer.toHexString(System.identityHashCode(targetLoader));

        MockCommand mockCommand = new MockCommand();
        mockCommand.setClassPattern(JsonScalarParamTarget.class.getName());
        mockCommand.setMethodPattern("describe");
        mockCommand.setBeforeOgnl("#this.returnObj=\"HASH-\"+#this.params[0]");
        mockCommand.setClassLoaderHash(hash);

        mockCommand.process(commandProcess);

        Mockito.verify(commandProcess).end(Mockito.eq(0), Mockito.eq("OK"));
        Assertions.assertEquals("HASH-7", new JsonScalarParamTarget().describe(7L));
    }

    @Test
    @DisplayName("测试 -c 指定不存在的 ClassLoader hash 时给出可读错误并列出可用 hash")
    void testClassLoaderHashOptionRejectsUnknownHash() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();
        CommandProcess commandProcess = mockCommandProcess(instrumentation);

        MockCommand mockCommand = new MockCommand();
        mockCommand.setClassPattern(JsonScalarParamTarget.class.getName());
        mockCommand.setMethodPattern("describe");
        mockCommand.setBeforeOgnl("#this.returnObj=\"x\"");
        mockCommand.setClassLoaderHash("deadbeef");

        mockCommand.process(commandProcess);

        Mockito.verify(commandProcess).end(Mockito.eq(-1), Mockito.contains("classloader"));
        Assertions.assertEquals("REAL-7", new JsonScalarParamTarget().describe(7L));
    }

    @Test
    @DisplayName("测试 -j 支持预载 JSON 数组并通过 OGNL 替换多个入参")
    void testJsonOptionArrayCanBeAssignedToMultipleParameters() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();
        CommandProcess commandProcess = mockCommandProcess(instrumentation);

        JsonMultiArgumentTarget target = new JsonMultiArgumentTarget();
        MockCommand mockCommand = buildMockCommandWithJson(JsonMultiArgumentTarget.class.getName(), "join",
                "#this.params[0]=#json[0],#this.params[1]=#json[1],#this.skip=false",
                "[\"prefix\", {\"name\":\"multi\",\"child\":{\"city\":\"guangzhou\"}}]");

        mockCommand.process(commandProcess);

        Mockito.verify(commandProcess).end(Mockito.eq(0), Mockito.eq("OK"));
        String result = target.join("ignored", new JsonUser("origin", new JsonChild("beijing")));
        Assertions.assertEquals("prefix:multi@guangzhou", result);
    }

    @Test
    @DisplayName("测试 json 参数会先转对象并可在 afterOgnl 中修改后赋给 returnObj")
    void testJsonOptionCanBeMutatedAndAssignedToReturnObject() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();
        CommandProcess commandProcess = mockCommandProcess(instrumentation);

        JsonReturnTarget target = new JsonReturnTarget();
        MockCommand mockCommand = buildAfterMockCommandWithJson(JsonReturnTarget.class.getName(), "load",
                "#this.json.child.city='nanjing',#this.returnObj=#this.json",
                "{\"name\":\"json-option\",\"child\":{\"city\":\"hangzhou\"}}");

        mockCommand.process(commandProcess);

        Mockito.verify(commandProcess).end(Mockito.eq(0), Mockito.eq("OK"));
        JsonUser user = target.load();
        Assertions.assertEquals("json-option", user.name);
        Assertions.assertNotNull(user.child);
        Assertions.assertEquals("nanjing", user.child.city);
    }

    @Test
    @DisplayName("测试 -j 当纯配置对象用时，转不成标量参数也不报错（回退原始 JSON 结构）")
    void testJsonOptionFallsBackWhenPayloadCannotConvertToScalarParameter() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();
        CommandProcess commandProcess = mockCommandProcess(instrumentation);

        JsonScalarParamTarget target = new JsonScalarParamTarget();
        MockCommand mockCommand = buildMockCommandWithJson(JsonScalarParamTarget.class.getName(), "describe",
                "#this.returnObj=#json.profile.tag + \"-\" + #this.params[0] + \"-\" + (#this.params[0] * #json.profile.rate)",
                "{\"profile\":{\"tag\":\"VIP\",\"rate\":0.5}}");

        mockCommand.process(commandProcess);

        Mockito.verify(commandProcess).end(Mockito.eq(0), Mockito.eq("OK"));
        Assertions.assertEquals("VIP-7-3.5", target.describe(7L));
    }

    @Test
    @DisplayName("测试 -j 可将 JSON 数组转换为 List<T> 返回值")
    void testJsonOptionCanBeAssignedToGenericListReturn() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();
        CommandProcess commandProcess = mockCommandProcess(instrumentation);

        JsonListReturnTarget target = new JsonListReturnTarget();
        MockCommand mockCommand = buildAfterMockCommandWithJson(JsonListReturnTarget.class.getName(), "load",
                "#this.returnObj=#json",
                "[{\"name\":\"list-user\",\"child\":{\"city\":\"hangzhou\"}}]");

        mockCommand.process(commandProcess);

        Mockito.verify(commandProcess).end(Mockito.eq(0), Mockito.eq("OK"));
        List<JsonUser> users = target.load();
        Assertions.assertEquals(1, users.size());
        Assertions.assertInstanceOf(JsonUser.class, users.get(0));
        Assertions.assertEquals("list-user", users.get(0).name);
        Assertions.assertNotNull(users.get(0).child);
        Assertions.assertEquals("hangzhou", users.get(0).child.city);
    }

    @Test
    @DisplayName("测试 -j 可将 JSON 转换为 GenericListResult<T> 返回值")
    void testJsonOptionCanBeAssignedToNestedGenericReturn() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();
        CommandProcess commandProcess = mockCommandProcess(instrumentation);

        JsonGenericListReturnTarget target = new JsonGenericListReturnTarget();
        MockCommand mockCommand = buildAfterMockCommandWithJson(JsonGenericListReturnTarget.class.getName(), "load",
                "#this.returnObj=#json",
                "{\"code\":\"200\",\"items\":[{\"name\":\"generic-user\",\"child\":{\"city\":\"shenzhen\"}}]}");

        mockCommand.process(commandProcess);

        Mockito.verify(commandProcess).end(Mockito.eq(0), Mockito.eq("OK"));
        GenericListResult<JsonUser> result = target.load();
        Assertions.assertEquals("200", result.code);
        Assertions.assertNotNull(result.items);
        Assertions.assertEquals(1, result.items.size());
        Assertions.assertInstanceOf(JsonUser.class, result.items.get(0));
        Assertions.assertEquals("generic-user", result.items.get(0).name);
        Assertions.assertNotNull(result.items.get(0).child);
        Assertions.assertEquals("shenzhen", result.items.get(0).child.city);
    }

    @Test
    @DisplayName("测试 json 参数会先转对象并可在 beforeOgnl 中修改后赋给参数")
    void testJsonOptionCanBeMutatedAndAssignedToParameter() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();
        CommandProcess commandProcess = mockCommandProcess(instrumentation);

        JsonArgumentTarget target = new JsonArgumentTarget();
        MockCommand mockCommand = buildMockCommandWithJson(JsonArgumentTarget.class.getName(), "describe",
                "#this.json.child.city='suzhou',#this.params[0]=#this.json,#this.skip=false",
                "{\"name\":\"json-before\",\"child\":{\"city\":\"shanghai\"}}");

        mockCommand.process(commandProcess);

        Mockito.verify(commandProcess).end(Mockito.eq(0), Mockito.eq("OK"));
        String result = target.describe(new JsonUser("origin", new JsonChild("beijing")));
        Assertions.assertEquals("json-before@suzhou", result);
    }

    @Test
    @DisplayName("测试 OGNL 中支持 #json 作为 #this.json 的别名")
    void testJsonAliasCanBeUsedInOgnl() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();
        CommandProcess commandProcess = mockCommandProcess(instrumentation);

        JsonReturnTarget target = new JsonReturnTarget();
        MockCommand mockCommand = buildAfterMockCommandWithJson(JsonReturnTarget.class.getName(), "load",
                "#json.child.city='wuxi',#this.returnObj=#json",
                "{\"name\":\"json-alias\",\"child\":{\"city\":\"hangzhou\"}}");

        mockCommand.process(commandProcess);

        Mockito.verify(commandProcess).end(Mockito.eq(0), Mockito.eq("OK"));
        JsonUser user = target.load();
        Assertions.assertEquals("json-alias", user.name);
        Assertions.assertNotNull(user.child);
        Assertions.assertEquals("wuxi", user.child.city);
    }

    @Test
    @DisplayName("测试直接 OGNL 修改 json 后可直接赋给参数")
    void testJsonCanBeMutatedAndAssignedDirectlyToParameter() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();
        CommandProcess commandProcess = mockCommandProcess(instrumentation);

        JsonArgumentTarget target = new JsonArgumentTarget();
        MockCommand mockCommand = buildMockCommandWithJson(JsonArgumentTarget.class.getName(), "describe",
                "#json.child.city='changsha',#this.params[0]=#json,#this.skip=false",
                "{\"name\":\"json-helper\",\"child\":{\"city\":\"shanghai\"}}");

        mockCommand.process(commandProcess);

        Mockito.verify(commandProcess).end(Mockito.eq(0), Mockito.eq("OK"));
        String result = target.describe(new JsonUser("origin", new JsonChild("beijing")));
        Assertions.assertEquals("json-helper@changsha", result);
    }


    @Test
    @DisplayName("测试 -j 绑定的 json 支持 @type 并可直接 OGNL 修改后赋给返回值")
    void testJsonOptionSupportsAutoTypeAndDirectOgnlMutation() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();
        CommandProcess commandProcess = mockCommandProcess(instrumentation);

        JsonAutoTypeReturnTarget target = new JsonAutoTypeReturnTarget();
        MockCommand mockCommand = buildAfterMockCommandWithJson(JsonAutoTypeReturnTarget.class.getName(), "load",
                "#json.name='patched-dog',#this.returnObj=#json",
                autoTypeJson(JsonDog.class.getName(), "lucky", "corgi"));

        mockCommand.process(commandProcess);

        Mockito.verify(commandProcess).end(Mockito.eq(0), Mockito.eq("OK"));
        JsonAnimal animal = target.load();
        Assertions.assertInstanceOf(JsonDog.class, animal);
        Assertions.assertEquals("patched-dog", animal.name);
        Assertions.assertEquals("corgi", ((JsonDog) animal).breed);
    }

    @Test
    @DisplayName("测试 -e 在方法执行前抛出指定异常且方法体不执行")
    void testExceptionOptionThrowsBeforeMethodBody() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();
        CommandProcess commandProcess = mockCommandProcess(instrumentation);

        ExceptionTarget target = new ExceptionTarget();
        try {
            buildExceptionMockCommand(ExceptionTarget.class.getName(), "run",
                    "new java.lang.IllegalStateException('boom-before')").process(commandProcess);

            Mockito.verify(commandProcess).end(Mockito.eq(0), Mockito.eq("OK"));
            IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class, target::run);
            Assertions.assertEquals("boom-before", thrown.getMessage());
            Assertions.assertEquals(0, target.calls, "mock -e 时方法体不应执行");
        } finally {
            clearMock(instrumentation, ExceptionTarget.class.getName(), "run");
        }
    }

    @Test
    @DisplayName("测试 -e 表达式结果不是 Throwable 时给出明确报错")
    void testExceptionOptionRejectsNonThrowableExpression() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();
        CommandProcess commandProcess = mockCommandProcess(instrumentation);

        ExceptionTarget target = new ExceptionTarget();
        try {
            buildExceptionMockCommand(ExceptionTarget.class.getName(), "run", "123").process(commandProcess);
            Mockito.verify(commandProcess).end(Mockito.eq(0), Mockito.eq("OK"));

            IllegalArgumentException thrown = Assertions.assertThrows(IllegalArgumentException.class, target::run);
            Assertions.assertTrue(thrown.getMessage().contains("must evaluate to java.lang.Throwable"), thrown.getMessage());
            Assertions.assertEquals(0, target.calls);
        } finally {
            clearMock(instrumentation, ExceptionTarget.class.getName(), "run");
        }
    }

    @Test
    @DisplayName("测试 strict=true 时 -e 也会在安装阶段被拒绝")
    void testExceptionOptionRejectedUnderStrictMode() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();
        CommandProcess commandProcess = mockCommandProcess(instrumentation);

        ExceptionTarget target = new ExceptionTarget();
        MockCommand mockCommand = buildExceptionMockCommand(ExceptionTarget.class.getName(), "run",
                "new java.lang.IllegalStateException('boom-strict')");

        boolean previousStrict = GlobalOptions.strict;
        GlobalOptions.strict = true;
        try {
            mockCommand.process(commandProcess);
        } finally {
            GlobalOptions.strict = previousStrict;
        }

        Mockito.verify(commandProcess).end(Mockito.eq(-1), Mockito.contains("options strict false"));
        Assertions.assertEquals("origin", target.run());
        Assertions.assertEquals(1, target.calls);
    }

    @Test
    @DisplayName("测试 --list 会展示 exception 配置")
    void testListMocksShowsExceptionOption() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();

        try {
            buildExceptionMockCommand(ExceptionTarget.class.getName(), "run",
                    "new java.lang.IllegalStateException('boom-list')")
                    .process(mockCommandProcess(instrumentation));

            MockCommand listCommand = new MockCommand();
            listCommand.setList(true);
            CommandProcess listProcess = mockCommandProcess(instrumentation);
            listCommand.process(listProcess);

            Mockito.verify(listProcess).end(Mockito.eq(0),
                    Mockito.contains("exception=new java.lang.IllegalStateException"));
        } finally {
            clearMock(instrumentation, ExceptionTarget.class.getName(), "run");
        }
    }

    @Test
    @DisplayName("测试 -a 可通过 #this.throwExp 在方法执行后抛异常")
    void testAfterOgnlCanThrowException() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();
        CommandProcess commandProcess = mockCommandProcess(instrumentation);

        AfterThrowTarget target = new AfterThrowTarget();
        try {
            buildAfterMockCommand(AfterThrowTarget.class.getName(), "run",
                    "#this.throwExp=new java.lang.IllegalStateException('boom-after')").process(commandProcess);

            Mockito.verify(commandProcess).end(Mockito.eq(0), Mockito.eq("OK"));
            IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class, target::run);
            Assertions.assertEquals("boom-after", thrown.getMessage());
            Assertions.assertEquals(1, target.calls, "after 阶段抛异常时方法体应已执行");
        } finally {
            clearMock(instrumentation, AfterThrowTarget.class.getName(), "run");
        }
    }

    @Test
    @DisplayName("测试 --clear 能还原被 mock 的方法")
    void testClearRestoresOriginalBehavior() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();

        ClearTarget target = new ClearTarget();
        buildAfterMockCommand(ClearTarget.class.getName(), "value",
                "#this.returnObj=new java.lang.String('mocked')")
                .process(mockCommandProcess(instrumentation));
        Assertions.assertEquals("mocked", target.value());

        clearMock(instrumentation, ClearTarget.class.getName(), "value");
        Assertions.assertEquals("origin", target.value());
    }

    @Test
    @DisplayName("测试 --clear-all 能还原所有被 mock 的类")
    void testClearAllMocksRestoresEveryClass() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();

        ClearTarget first = new ClearTarget();
        AnotherClearTarget second = new AnotherClearTarget();
        buildAfterMockCommand(ClearTarget.class.getName(), "value",
                "#this.returnObj=new java.lang.String('mocked')")
                .process(mockCommandProcess(instrumentation));
        buildAfterMockCommand(AnotherClearTarget.class.getName(), "value",
                "#this.returnObj=new java.lang.String('mocked')")
                .process(mockCommandProcess(instrumentation));
        Assertions.assertEquals("mocked", first.value());
        Assertions.assertEquals("mocked", second.value());

        MockCommand clearAll = new MockCommand();
        clearAll.setClearAll(true);
        CommandProcess clearAllProcess = mockCommandProcess(instrumentation);
        clearAll.process(clearAllProcess);

        Mockito.verify(clearAllProcess).end(Mockito.eq(0), Mockito.eq("OK"));
        Assertions.assertEquals("origin", first.value());
        Assertions.assertEquals("another-origin", second.value());
    }

    @Test
    @DisplayName("测试 -E 正则匹配方法名会 mock 全部命中的方法")
    void testRegexMethodPatternMocksAllMatchedMethods() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();
        CommandProcess commandProcess = mockCommandProcess(instrumentation);

        RegexMethodTarget target = new RegexMethodTarget();
        try {
            MockCommand mockCommand = new MockCommand();
            mockCommand.setMethodPattern("value.*");
            mockCommand.setAfterOgnl("#this.returnObj=new java.lang.String('mock-regex')");
            // 正则同时作用于类名，$ 需要转义
            mockCommand.setClassPattern(java.util.regex.Pattern.quote(RegexMethodTarget.class.getName()));
            mockCommand.setRegEx(true);
            mockCommand.process(commandProcess);

            Mockito.verify(commandProcess).end(Mockito.eq(0), Mockito.eq("OK"));
            Assertions.assertEquals("mock-regex", target.value());
            Assertions.assertEquals("mock-regex", target.valueExtra());
        } finally {
            clearMock(instrumentation, RegexMethodTarget.class.getName(), "value.*");
        }
    }

    @Test
    @DisplayName("测试类名不匹配时返回明确的错误提示")
    void testClassNotMatchedReturnsError() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();
        CommandProcess commandProcess = mockCommandProcess(instrumentation);

        buildAfterMockCommand("com.example.notloaded.NotLoadedTargetXYZ", "value",
                "#this.returnObj=null").process(commandProcess);

        Mockito.verify(commandProcess).end(Mockito.eq(-1), Mockito.contains("No class matched"));
    }

    @Test
    @DisplayName("测试方法名不匹配时返回明确的错误提示")
    void testMethodNotMatchedReturnsError() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();
        CommandProcess commandProcess = mockCommandProcess(instrumentation);

        buildAfterMockCommand(ClearTarget.class.getName(), "noSuchMethod",
                "#this.returnObj=null").process(commandProcess);

        Mockito.verify(commandProcess).end(Mockito.eq(-1), Mockito.contains("No method matched"));
    }

    private void clearMock(Instrumentation instrumentation, String classPattern, String methodPattern) {
        MockCommand clear = new MockCommand();
        clear.setClassPattern(classPattern);
        clear.setMethodPattern(methodPattern);
        clear.setClear(true);
        clear.process(mockCommandProcess(instrumentation));
    }

    private MockCommand buildExceptionMockCommand(String classPattern, String methodPattern, String exceptionOgnl) {
        MockCommand mockCommand = new MockCommand();
        mockCommand.setClassPattern(classPattern);
        mockCommand.setMethodPattern(methodPattern);
        mockCommand.setExceptionOgnl(exceptionOgnl);
        return mockCommand;
    }

    private static void appendSpyJar(Instrumentation instrumentation) throws Exception {
        File arthasCoreJar = locateArthasCoreJar();
        File spyJar = new File(arthasCoreJar.getAbsolutePath().replaceAll("arthas-core", "arthas-spy"));
        Assertions.assertTrue(spyJar.exists(), () -> "未找到 arthas-spy: " + spyJar);
        instrumentation.appendToBootstrapClassLoaderSearch(new JarFile(spyJar));
    }

    private static File locateArthasCoreJar() {
        String classpath = System.getProperty("java.class.path", "");
        for (String entry : classpath.split(File.pathSeparator)) {
            String name = new File(entry).getName();
            if (name.startsWith("arthas-core-") && name.endsWith(".jar")) {
                return new File(entry);
            }
        }
        throw new IllegalStateException("classpath 中未找到 arthas-core jar: " + classpath);
    }

    private Instrumentation installInstrumentation() throws Throwable {
        Instrumentation instrumentation = ByteBuddyAgent.install();

        // 注意：增强后的 ArthasBootstrap 由本模块 target/classes 提供，它的 CodeSource 是目录而不是 jar，
        // 所以这里从 classpath 里找真正的 arthas-core jar，再去定位配套的 arthas-spy。
        File arthasCoreJarFile = locateArthasCoreJar();
        File spyJar = new File(arthasCoreJarFile.getAbsolutePath().replaceAll("arthas-core", "arthas-spy"));
        Assertions.assertTrue(spyJar.exists(), () -> "未找到 arthas-spy: " + spyJar);
        instrumentation.appendToBootstrapClassLoaderSearch(new JarFile(spyJar));

        ArthasBootstrap.getInstance(instrumentation, "ip=127.0.0.1");
        GlobalOptions.strict = false;
        return instrumentation;
    }

    @Test
    @DisplayName("测试 -v 会把增强后的字节码反编译结果写进命令输出")
    void testVerbosePrintsDecompiledBytes() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();

        ClearTarget target = new ClearTarget();
        MockCommand command = buildAfterMockCommand(ClearTarget.class.getName(), "value",
                "#this.returnObj=new java.lang.String('mocked')");
        command.setVerbose(true);
        CommandProcess commandProcess = mockCommandProcess(instrumentation);
        try {
            command.process(commandProcess);

            Mockito.verify(commandProcess).end(Mockito.eq(0), Mockito.eq("OK"));
            Assertions.assertEquals("mocked", target.value());

            List<String> rendered = new ArrayList<>();
            Mockito.verify(commandProcess, Mockito.atLeast(2)).appendResult(Mockito.argThat(result -> {
                if (result instanceof com.taobao.arthas.core.command.model.EchoModel) {
                    rendered.add(String.valueOf(
                            ((com.taobao.arthas.core.command.model.EchoModel) result).getContent()));
                }
                return true;
            }));
            Assertions.assertTrue(rendered.stream().anyMatch(text -> text.contains("Enhanced class")),
                    () -> "-v 未把增强字节码输出到命令结果: " + rendered);
        } finally {
            clearMock(instrumentation, ClearTarget.class.getName(), "value");
        }
    }

    @Test
    @DisplayName("测试 --when 条件规则按注册顺序选择，未命中时保持原逻辑")
    void testWhenRulesSelectCaseByCase() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();

        CaseTarget target = new CaseTarget();
        try {
            buildWhenMockCommand(CaseTarget.class.getName(), "value",
                    "#this.params[0].equals(\"aaaa\")", "#this.returnObj=\"case-a\"")
                    .process(mockCommandProcess(instrumentation));
            buildWhenMockCommand(CaseTarget.class.getName(), "value",
                    "#this.params[0].equals(\"bbbb\")", "#this.returnObj=\"case-b\"")
                    .process(mockCommandProcess(instrumentation));

            Assertions.assertEquals("case-a", target.value("aaaa"));
            Assertions.assertEquals("case-b", target.value("bbbb"));
            Assertions.assertEquals("origin:cccc", target.value("cccc"),
                    "所有 --when 条件都不命中时应执行原始逻辑");
        } finally {
            clearMock(instrumentation, CaseTarget.class.getName(), "value");
        }
    }

    @Test
    @DisplayName("测试 --when 与 -b 组合：条件命中时改入参并继续执行，或直接返回跳过方法体")
    void testWhenWithBeforeExpression() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();

        CaseTarget target = new CaseTarget();
        try {
            // 条件命中 -> 把入参换成 aaaa，并且 #this.skip=false 继续执行真实方法体
            buildWhenBeforeMockCommand(CaseTarget.class.getName(), "value",
                    "#this.params[0].equals(\"rewrite\")", "#this.params[0]=\"aaaa\",#this.skip=false")
                    .process(mockCommandProcess(instrumentation));
            // 条件命中 -> 直接给返回值，方法体不执行
            buildWhenBeforeMockCommand(CaseTarget.class.getName(), "value",
                    "#this.params[0].equals(\"fake\")", "#this.returnObj=\"case-fake\"")
                    .process(mockCommandProcess(instrumentation));

            Assertions.assertEquals("origin:aaaa", target.value("rewrite"),
                    "-b 改写入参后应继续执行真实方法体");
            Assertions.assertEquals("case-fake", target.value("fake"),
                    "-b 只设 #this.returnObj 时应跳过方法体并返回该值");
            Assertions.assertEquals("origin:other", target.value("other"),
                    "条件不命中时应保持原逻辑");
        } finally {
            clearMock(instrumentation, CaseTarget.class.getName(), "value");
        }
    }

    @Test
    @DisplayName("--trace-id 后 #traceId 可用于 --when 与 -a；不开启时零开销且不解析")
    void testTraceVariableInWhenAndAfterExpression() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();

        CaseTarget target = new CaseTarget();
        try {
            // 用真实 SLF4J MDC 造 traceId：这正是生产里 logback/log4j2 的做法
            org.slf4j.MDC.put("traceId", "aaaa-1");
            MockCommand ruleA = buildWhenMockCommand(CaseTarget.class.getName(), "value",
                    "#traceId.startsWith(\"aaaa\")", "#this.returnObj=\"trace-a:\"+#this.traceId");
            ruleA.setTraceId(true);
            ruleA.process(mockCommandProcess(instrumentation));
            org.slf4j.MDC.put("traceId", "bbbb-2");
            MockCommand ruleB = buildWhenMockCommand(CaseTarget.class.getName(), "value",
                    "#traceId.startswith(\"bbbb\")", "#this.returnObj=\"trace-b:\"+#traceId");
            ruleB.setTraceId(true);
            ruleB.process(mockCommandProcess(instrumentation));

            org.slf4j.MDC.put("traceId", "aaaa-1");
            Assertions.assertEquals("trace-a:aaaa-1", target.value("x"));
            org.slf4j.MDC.put("traceId", "bbbb-2");
            Assertions.assertEquals("trace-b:bbbb-2", target.value("x"));

            org.slf4j.MDC.remove("traceId");
            Assertions.assertNull(TraceVariableResolver.resolve(), "#traceId 应随 MDC 一起消失");
            Assertions.assertEquals("origin:x", target.value("x"),
                    "没有 traceId 时规则不命中，应保持原逻辑");
        } finally {
            org.slf4j.MDC.remove("traceId");
            clearMock(instrumentation, CaseTarget.class.getName(), "value");
        }
    }

    @Test
    @DisplayName("测试不带 --when 的规则会覆盖同方法的旧规则，--list 只显示一条")
    void testDefaultRuleReplacesPreviousRule() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();

        CaseTarget target = new CaseTarget();
        try {
            buildAfterMockCommand(CaseTarget.class.getName(), "value", "#this.returnObj=\"first\"")
                    .process(mockCommandProcess(instrumentation));
            Assertions.assertEquals("first", target.value("x"));

            buildAfterMockCommand(CaseTarget.class.getName(), "value", "#this.returnObj=\"second\"")
                    .process(mockCommandProcess(instrumentation));
            Assertions.assertEquals("second", target.value("x"));

            CommandProcess listProcess = mockCommandProcess(instrumentation);
            MockCommand list = new MockCommand();
            list.setList(true);
            list.process(listProcess);
            Mockito.verify(listProcess).end(Mockito.eq(0), Mockito.argThat(message ->
                    message != null && message.contains("when=<always>") && !message.contains("rule 2/")));
        } finally {
            clearMock(instrumentation, CaseTarget.class.getName(), "value");
        }
    }

    @Test
    @DisplayName("--list 带规则 id，可按 id 关闭 / 打开 / 删除整条规则")
    void testRuleIdsAndToggleByRuleId() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();
        CaseTarget target = new CaseTarget();
        try {
            MockCommand first = buildWhenMockCommand(CaseTarget.class.getName(), "value",
                    "#this.params[0] == \"a\"", "#this.returnObj=\"case-a\"");
            first.process(mockCommandProcess(instrumentation));
            MockCommand second = buildWhenMockCommand(CaseTarget.class.getName(), "value",
                    "#this.params[0] == \"b\"", "#this.returnObj=\"case-b\"");
            second.process(mockCommandProcess(instrumentation));

            List<String> lines = caseRuleLines();
            Assertions.assertEquals(2, lines.size(), () -> String.join("\n", lines));
            Assertions.assertTrue(lines.get(0).startsWith("#"), () -> lines.get(0));
            Assertions.assertTrue(lines.get(0).contains("enabled=true"), () -> lines.get(0));
            long idA = ruleIdOf(lines, "case-a");
            long idB = ruleIdOf(lines, "case-b");

            // 同一条 --when 再写一次是替换，id 保持不变
            MockCommand replace = buildWhenMockCommand(CaseTarget.class.getName(), "value",
                    "#this.params[0] == \"a\"", "#this.returnObj=\"case-a2\"");
            replace.process(mockCommandProcess(instrumentation));
            Assertions.assertEquals(2, caseRuleLines().size());
            Assertions.assertEquals(idA, ruleIdOf(caseRuleLines(), "case-a2"),
                    "替换同一条 --when 时应沿用原 id");

            Assertions.assertEquals("case-a2", target.value("a"));

            MockCommand disable = new MockCommand();
            disable.setDisableRule(String.valueOf(idA));
            disable.process(mockCommandProcess(instrumentation));
            Assertions.assertEquals("origin:a", target.value("a"), "关闭后这条规则不应再生效");
            Assertions.assertEquals("case-b", target.value("b"), "关闭一条规则不应影响其它规则");
            Assertions.assertTrue(caseRuleLines().stream()
                    .anyMatch(line -> line.startsWith("#" + idA + " ") && line.contains("enabled=false")));

            MockCommand enable = new MockCommand();
            enable.setEnableRule(String.valueOf(idA));
            enable.process(mockCommandProcess(instrumentation));
            Assertions.assertEquals("case-a2", target.value("a"), "打开后规则应重新生效");

            MockCommand remove = new MockCommand();
            remove.setRemoveRule(String.valueOf(idB));
            remove.process(mockCommandProcess(instrumentation));
            List<String> left = caseRuleLines();
            Assertions.assertEquals(1, left.size(), () -> String.join("\n", left));
            Assertions.assertEquals("origin:b", target.value("b"), "删除后这条规则不应再生效");

            MockCommand removeMissing = new MockCommand();
            removeMissing.setRemoveRule("999999");
            CommandProcess missingProcess = mockCommandProcess(instrumentation);
            removeMissing.process(missingProcess);
            Mockito.verify(missingProcess).end(Mockito.eq(0), Mockito.argThat(message ->
                    message != null && message.contains("No rule #999999")));
        } finally {
            clearMock(instrumentation, CaseTarget.class.getName(), "value");
        }
    }

    /** 只看本用例的规则：规则 id 是 JVM 级自增，其它用例的规则也会出现在 --list 里。 */
    private static List<String> caseRuleLines() {
        List<String> filtered = new ArrayList<>();
        for (String line : MockCommand.OgnlMockAdvice.describeMocks()) {
            if (line.contains("CaseTarget#value")) {
                filtered.add(line);
            }
        }
        return filtered;
    }

    private static long ruleIdOf(List<String> lines, String marker) {
        for (String line : lines) {
            if (line.contains(marker)) {
                return Long.parseLong(line.substring(1, line.indexOf(' ')));
            }
        }
        throw new AssertionError("未找到包含 " + marker + " 的规则行: " + String.join("\n", lines));
    }

    @Test
    @DisplayName("重复规则检测：added / already exists / replaced / cleared，同一条 --when 不会堆成两条")
    void testDuplicateRuleDetection() throws Throwable {
        Instrumentation instrumentation = installInstrumentation();
        CaseTarget target = new CaseTarget();
        try {
            CommandProcess added = mockCommandProcess(instrumentation);
            buildWhenMockCommand(CaseTarget.class.getName(), "value",
                    "#this.params[0] == \"a\"", "#this.returnObj=\"case-a\"").process(added);
            String addedOutput = installOutput(added);
            Assertions.assertTrue(addedOutput.contains("added") && addedOutput.contains("now has 1 rule"),
                    () -> "首次安装应提示 added: " + addedOutput);
            long originalId = ruleIdOf(caseRuleLines(), "case-a");

            // 一模一样的规则再装一次：判定重复，不新增
            CommandProcess same = mockCommandProcess(instrumentation);
            buildWhenMockCommand(CaseTarget.class.getName(), "value",
                    "#this.params[0] == \"a\"", "#this.returnObj=\"case-a\"").process(same);
            String sameOutput = installOutput(same);
            Assertions.assertTrue(sameOutput.contains("already exists") && sameOutput.contains("id kept"),
                    () -> "完全重复应提示 already exists: " + sameOutput);
            Assertions.assertEquals(1, caseRuleLines().size(), "重复规则不应堆成两条");

            // 同一条 --when 但动作变了：替换，id 不变
            CommandProcess changed = mockCommandProcess(instrumentation);
            buildWhenMockCommand(CaseTarget.class.getName(), "value",
                    "#this.params[0] == \"a\"", "#this.returnObj=\"case-a2\"").process(changed);
            String changedOutput = installOutput(changed);
            Assertions.assertTrue(changedOutput.contains("replaced") && changedOutput.contains("action updated"),
                    () -> "同条件换动作应提示 replaced: " + changedOutput);
            Assertions.assertEquals(1, caseRuleLines().size());
            Assertions.assertEquals(originalId, ruleIdOf(caseRuleLines(), "case-a2"), "替换应沿用原 id");
            Assertions.assertEquals("case-a2", target.value("a"));

            // 写法不同（多余空格）但语义相同，也算同一条
            CommandProcess variant = mockCommandProcess(instrumentation);
            buildWhenMockCommand(CaseTarget.class.getName(), "value",
                    "#this.params[0]  ==  \"a\"", "#this.returnObj=\"case-a3\"").process(variant);
            String variantOutput = installOutput(variant);
            Assertions.assertTrue(variantOutput.contains("after normalization"),
                    () -> "写法不同但等价应提示 after normalization: " + variantOutput);
            Assertions.assertEquals(1, caseRuleLines().size(), "归一化后相同的规则不应新增");
            Assertions.assertEquals("case-a3", target.value("a"));

            // 替换不改变匹配顺序：后加的规则仍然排在后面
            buildWhenMockCommand(CaseTarget.class.getName(), "value",
                    "#this.params[0] == \"b\"", "#this.returnObj=\"case-b\"").process(
                            mockCommandProcess(instrumentation));
            buildWhenMockCommand(CaseTarget.class.getName(), "value",
                    "#this.params[0] == \"a\"", "#this.returnObj=\"case-a4\"").process(
                            mockCommandProcess(instrumentation));
            List<String> ordered = caseRuleLines();
            Assertions.assertEquals(2, ordered.size(), () -> String.join("\n", ordered));
            Assertions.assertTrue(ordered.get(0).contains("case-a4") && ordered.get(1).contains("case-b"),
                    () -> "替换后应留在原来的匹配位置: " + String.join("\n", ordered));

            // 不带 --when 的兜底规则会清掉旧规则，并把清掉的条数说清楚
            CommandProcess catchAll = mockCommandProcess(instrumentation);
            buildAfterMockCommand(CaseTarget.class.getName(), "value", "#this.returnObj=\"fallback\"")
                    .process(catchAll);
            String catchAllOutput = installOutput(catchAll);
            Assertions.assertTrue(catchAllOutput.contains("cleared 2 previous rule")
                            && catchAllOutput.contains("catch-all"),
                    () -> "兜底规则应提示清掉了几条: " + catchAllOutput);
            Assertions.assertEquals(1, caseRuleLines().size());
            Assertions.assertEquals("fallback", target.value("a"));
        } finally {
            clearMock(instrumentation, CaseTarget.class.getName(), "value");
        }
    }

    /** 取 mock 命令回显的规则文案（affect 的 message），用于断言 added / replaced / already exists。 */
    private static String installOutput(CommandProcess process) {
        org.mockito.ArgumentCaptor<com.taobao.arthas.core.command.model.ResultModel> captor =
                org.mockito.ArgumentCaptor.forClass(com.taobao.arthas.core.command.model.ResultModel.class);
        Mockito.verify(process, Mockito.atLeastOnce()).appendResult(captor.capture());
        StringBuilder builder = new StringBuilder();
        for (com.taobao.arthas.core.command.model.ResultModel model : captor.getAllValues()) {
            if (model instanceof com.taobao.arthas.core.command.model.EchoModel) {
                builder.append(((com.taobao.arthas.core.command.model.EchoModel) model).getContent()).append('\n');
                continue;
            }
            try {
                Object message = model.getClass().getMethod("getMessage").invoke(model);
                if (message != null) {
                    builder.append(message).append('\n');
                }
            } catch (ReflectiveOperationException ignored) {
                // 没有 message 字段的模型与本次断言无关
            }
        }
        return builder.toString();
    }

    @Test
    @DisplayName("mock --trace-id 的探测输出与按条开启的 --list 标记")
    void testTraceDetectAndListFooter() throws Throwable {
        TraceVariableResolver.setPreferredMdcKey("tid");
        try {
            org.slf4j.MDC.put("tid", "traced-42");
            String detection = String.join("\n", TraceVariableResolver.detect());
            Assertions.assertTrue(detection.contains("MDC(slf4j)"), () -> "未输出组件探测结果: " + detection);
            Assertions.assertTrue(detection.contains("mdc key"), () -> "未输出当前 MDC key: " + detection);
            Assertions.assertTrue(detection.contains("resolved      : traced-42"), () -> "未解析到 MDC 里的值: " + detection);

            Instrumentation instrumentation = installInstrumentation();
            CaseTarget target = new CaseTarget();
            try {
                // 默认不开启：规则里写 #traceId 也不会命中，行为保持原逻辑
                buildWhenMockCommand(CaseTarget.class.getName(), "value",
                        "#traceId.startsWith(\"aaaa\")", "#this.returnObj=\"should-not-happen\"")
                        .process(mockCommandProcess(instrumentation));
                Assertions.assertEquals("origin:x", target.value("x"), "#traceId 默认关闭，条件规则不应命中原逻辑");

                // 显式 --trace-id 后才解析，并且在 --list 里能看到 traceId=on
                MockCommand traced = buildWhenMockCommand(CaseTarget.class.getName(), "value",
                        "#traceId.startsWith(\"aaaa\")", "#this.returnObj=\"should-not-happen\"");
                traced.setTraceId(false);
                traced.process(mockCommandProcess(instrumentation));
                MockCommand listed = new MockCommand();
                listed.setList(true);
                CommandProcess listProcess = mockCommandProcess(instrumentation);
                listed.process(listProcess);
                Mockito.verify(listProcess).end(Mockito.eq(0), Mockito.argThat(message ->
                        message != null && message.contains("when=#traceId.startsWith(\"aaaa\")")
                                && !message.contains("traceId=on")));

                MockCommand enabled = buildWhenMockCommand(CaseTarget.class.getName(), "value",
                        "#traceId.startsWith(\"traced\")", "#this.returnObj=\"traced\"");
                enabled.setTraceId(true);
                enabled.process(mockCommandProcess(instrumentation));
                Assertions.assertEquals("traced", target.value("x"), "--trace-id 后应命中");
                CommandProcess listTraceProcess = mockCommandProcess(instrumentation);
                listed.process(listTraceProcess);
                Mockito.verify(listTraceProcess).end(Mockito.eq(0), Mockito.argThat(message ->
                        message != null && message.contains("traceId=on")));
            } finally {
                clearMock(instrumentation, CaseTarget.class.getName(), "value");
            }
        } finally {
            org.slf4j.MDC.remove("tid");
            TraceVariableResolver.setPreferredMdcKey(null);
        }
    }

    private MockCommand buildWhenMockCommand(String classPattern, String methodPattern, String whenOgnl,
            String afterOgnl) {
        MockCommand mockCommand = buildAfterMockCommand(classPattern, methodPattern, afterOgnl);
        mockCommand.setWhenOgnl(whenOgnl);
        return mockCommand;
    }

    private MockCommand buildWhenBeforeMockCommand(String classPattern, String methodPattern, String whenOgnl,
            String beforeOgnl) {
        MockCommand mockCommand = buildMockCommand(classPattern, methodPattern, beforeOgnl);
        mockCommand.setWhenOgnl(whenOgnl);
        return mockCommand;
    }

    public static class CaseTarget {
        public String value(String caseId) {
            return "origin:" + caseId;
        }
    }

    private CommandProcess mockCommandProcess(Instrumentation instrumentation) {
        CommandProcess commandProcess = Mockito.mock(CommandProcess.class);
        Session session = Mockito.mock(Session.class);
        Mockito.doReturn(session).when(commandProcess).session();
        Mockito.doReturn(true).when(session).tryLock();
        Mockito.doReturn(0).when(session).getLock();
        Mockito.doReturn(instrumentation).when(session).getInstrumentation();
        return commandProcess;
    }

    private MockCommand buildMockCommand(String classPattern, String methodPattern, String beforeOgnl) {
        MockCommand mockCommand = new MockCommand();
        mockCommand.setClassPattern(classPattern);
        mockCommand.setMethodPattern(methodPattern);
        mockCommand.setBeforeOgnl(beforeOgnl);
        return mockCommand;
    }

    private MockCommand buildAfterMockCommand(String classPattern, String methodPattern, String afterOgnl) {
        MockCommand mockCommand = new MockCommand();
        mockCommand.setClassPattern(classPattern);
        mockCommand.setMethodPattern(methodPattern);
        mockCommand.setAfterOgnl(afterOgnl);
        return mockCommand;
    }

    private MockCommand buildMockCommandWithJson(String classPattern, String methodPattern, String beforeOgnl, String jsonPayload) {
        MockCommand mockCommand = buildMockCommand(classPattern, methodPattern, beforeOgnl);
        mockCommand.setJsonPayload(jsonPayload);
        return mockCommand;
    }

    private MockCommand buildAfterMockCommandWithJson(String classPattern, String methodPattern, String afterOgnl,
            String jsonPayload) {
        MockCommand mockCommand = buildAfterMockCommand(classPattern, methodPattern, afterOgnl);
        mockCommand.setJsonPayload(jsonPayload);
        return mockCommand;
    }

    static class DualMethodTarget {
        String first() {
            return "first";
        }

        String second() {
            return "second";
        }
    }

    public static class ExceptionTarget {
        int calls;

        public String run() {
            calls++;
            return "origin";
        }
    }

    public static class AfterThrowTarget {
        int calls;

        public String run() {
            calls++;
            return "origin";
        }
    }

    public static class ClearTarget {
        public String value() {
            return "origin";
        }
    }

    public static class AnotherClearTarget {
        public String value() {
            return "another-origin";
        }
    }

    public static class RegexMethodTarget {
        public String value() {
            return "origin";
        }

        public String valueExtra() {
            return "origin-extra";
        }
    }

    static class ListTarget {
        String name() {
            return "name";
        }
    }

    public static class CglibProxyTarget {
        public String value() {
            return "origin";
        }
    }

    public static class JsonReturnTarget {
        public JsonUser load() {
            return new JsonUser("origin", new JsonChild("beijing"));
        }
    }

    public static class JsonScalarParamTarget {
        public String describe(long id) {
            return "REAL-" + id;
        }
    }

    public static class JsonListReturnTarget {
        public List<JsonUser> load() {
            List<JsonUser> users = new ArrayList<>();
            users.add(new JsonUser("origin", new JsonChild("beijing")));
            return users;
        }
    }

    public static class JsonGenericListReturnTarget {
        public GenericListResult<JsonUser> load() {
            GenericListResult<JsonUser> result = new GenericListResult<>();
            result.code = "origin";
            result.items = new ArrayList<>();
            result.items.add(new JsonUser("origin", new JsonChild("beijing")));
            return result;
        }
    }

    public static class JsonArgumentTarget {
        public String describe(JsonUser user) {
            return user.name + "@" + user.child.city;
        }
    }

    public static class JsonMultiArgumentTarget {
        public String join(String prefix, JsonUser user) {
            return prefix + ":" + user.name + "@" + user.child.city;
        }
    }

    public static class JsonAutoTypeReturnTarget {
        public JsonAnimal load() {
            return new JsonAnimal("origin");
        }
    }

    public static class JsonAutoTypeArgumentTarget {
        public String describe(JsonAnimal animal) {
            if (animal instanceof JsonDog) {
                return animal.getClass().getSimpleName() + ":" + animal.name + ":" + ((JsonDog) animal).breed;
            }
            return animal.getClass().getSimpleName() + ":" + animal.name;
        }
    }

    public static class JsonAnimal {
        public String name;

        public JsonAnimal() {
        }

        public JsonAnimal(String name) {
            this.name = name;
        }
    }

    public static class JsonDog extends JsonAnimal {
        public String breed;

        public JsonDog() {
        }

        public JsonDog(String name, String breed) {
            super(name);
            this.breed = breed;
        }
    }

    public static class JsonUser {
        public String name;
        public JsonChild child;

        public JsonUser() {
        }

        public JsonUser(String name, JsonChild child) {
            this.name = name;
            this.child = child;
        }
    }

    public static class JsonChild {
        public String city;

        public JsonChild() {
        }

        public JsonChild(String city) {
            this.city = city;
        }
    }

    public static class GenericListResult<T> {
        public String code;
        public List<T> items;
    }

    private String autoTypeJson(String typeName, String name, String breed) {
        return "{\"@type\":\"" + typeName + "\",\"name\":\"" + name + "\",\"breed\":\"" + breed + "\"}";
    }

    private static CglibProxyTarget createCglibProxy() {
        Enhancer enhancer = new Enhancer();
        enhancer.setSuperclass(CglibProxyTarget.class);
        enhancer.setCallback((MethodInterceptor) (obj, method, args, proxy) -> proxy.invokeSuper(obj, args));
        return (CglibProxyTarget) enhancer.create();
    }
}
