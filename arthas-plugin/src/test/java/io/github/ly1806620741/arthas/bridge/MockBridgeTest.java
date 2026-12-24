package io.github.ly1806620741.arthas.bridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 桥接层是业务字节码唯一引用的入口，这里把它当成"对外契约"来测：
 * 没有处理者时原样透传、有处理者时按约定转发、处理者抛的异常要原样回到业务侧。
 */
class MockBridgeTest {

    /** 模拟 Arthas 侧的处理者：方法名固定，返回值是 Object[]{value, throwable}。 */
    public static class FakeHandler {
        static Object[] lastArgs;

        public static Object invoke(Object target, Class<?> clazz, String methodName, Object[] args,
                boolean isAfter) {
            lastArgs = new Object[] { target, clazz, methodName, args, isAfter };
            return "ctx:" + methodName;
        }

        public static boolean isSkipped(Object context) {
            return "ctx:skip".equals(context);
        }

        public static Throwable getThrowExp(Object context) {
            return "ctx:throw".equals(context) ? new IllegalStateException("boom") : null;
        }

        public static Object[] complete(Object context, Class<?> clazz, Object returned, Throwable thrown) {
            if ("ctx:null-value".equals(context)) {
                return new Object[] { null, null };
            }
            if ("ctx:throw".equals(context)) {
                return new Object[] { returned, new IllegalArgumentException("after-throw") };
            }
            return new Object[] { "mocked:" + returned, thrown };
        }
    }

    /** 处理者也可以是一个实例，此时调它的实例方法。 */
    public static class InstanceHandler {
        public Object[] complete(Object context, Class<?> clazz, Object returned, Throwable thrown) {
            return new Object[] { "instance:" + returned, thrown };
        }
    }

    @AfterEach
    void reset() {
        MockBridge.setHandler(null);
    }

    @Test
    @DisplayName("没有注册处理者时：透传真实返回值，不拦截、不改值")
    void passesThroughWithoutHandler() {
        assertThat(MockBridge.hasHandler()).isFalse();
        assertThat(MockBridge.invoke(this, MockBridgeTest.class, "x", new Object[0], false)).isNull();
        assertThat(MockBridge.isSkipped("ctx:skip")).isFalse();
        assertThat(MockBridge.getThrowExp("ctx:throw")).isNull();

        MockResult result = MockBridge.complete("ctx", MockBridgeTest.class, "real", null);
        assertThat(result.getValue()).isEqualTo("real");
        assertThat(result.getThrowable()).isNull();
    }

    @Test
    @DisplayName("注册 Class 处理者：invoke 拿到上下文，complete 包成 MockResult")
    void forwardsToClassHandler() {
        MockBridge.setHandler(FakeHandler.class);
        assertThat(MockBridge.hasHandler()).isTrue();

        Object context = MockBridge.invoke("target", MockBridgeTest.class, "load", new Object[] { 7L }, false);
        assertThat(context).isEqualTo("ctx:load");
        assertThat(FakeHandler.lastArgs[2]).isEqualTo("load");
        assertThat((Object[]) FakeHandler.lastArgs[3]).containsExactly(7L);

        MockResult result = MockBridge.complete(context, MockBridgeTest.class, "real", null);
        assertThat(result.getValue()).isEqualTo("mocked:real");
        assertThat(result.getThrowable()).isNull();
    }

    @Test
    @DisplayName("complete 返回的 null 值不能被当成\"没改\"：显式 mock 成 null 要能生效")
    void keepsExplicitNullResult() {
        MockBridge.setHandler(FakeHandler.class);

        MockResult result = MockBridge.complete("ctx:null-value", MockBridgeTest.class, "real", null);
        assertThat(result.getValue()).isNull();
        assertThat(result.getThrowable()).isNull();
    }

    @Test
    @DisplayName("处理者给出的异常原样带到业务侧（mock -e / -a 抛异常）")
    void carriesThrowableFromHandler() {
        MockBridge.setHandler(FakeHandler.class);

        assertThat(MockBridge.getThrowExp("ctx:throw")).isInstanceOf(IllegalStateException.class);
        MockResult result = MockBridge.complete("ctx:throw", MockBridgeTest.class, "real", null);
        assertThat(result.getThrowable()).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("after-throw");
        assertThat(MockBridge.isSkipped("ctx:skip")).isTrue();
    }

    @Test
    @DisplayName("实例处理者（非 Class）按实例方法调用")
    void forwardsToInstanceHandler() {
        MockBridge.setHandler(new InstanceHandler());
        MockResult result = MockBridge.complete("ctx", MockBridgeTest.class, "real", null);
        assertThat(result.getValue()).isEqualTo("instance:real");
    }

    @Test
    @DisplayName("处理者内部抛的异常不在反射层被吞掉，直接冒到业务侧")
    void rethrowsHandlerFailure() {
        MockBridge.setHandler(new Object() {
            public Object[] complete(Object context, Class<?> clazz, Object returned, Throwable thrown) {
                throw new UnsupportedOperationException("handler-broken");
            }
        });

        assertThatThrownBy(() -> MockBridge.complete("ctx", MockBridgeTest.class, "real", null))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessage("handler-broken");
    }

    @Test
    @DisplayName("重新 setHandler 后旧缓存失效，新处理者立刻生效")
    void swapsHandler() {
        MockBridge.setHandler(FakeHandler.class);
        assertThat(MockBridge.complete("ctx", MockBridgeTest.class, "real", null).getValue())
                .isEqualTo("mocked:real");

        MockBridge.setHandler(new InstanceHandler());
        assertThat(MockBridge.complete("ctx", MockBridgeTest.class, "real", null).getValue())
                .isEqualTo("instance:real");
    }
}
