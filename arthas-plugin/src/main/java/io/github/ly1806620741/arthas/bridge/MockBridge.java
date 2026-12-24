package io.github.ly1806620741.arthas.bridge;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * 增强后的业务字节码唯一允许引用的类。
 *
 * <p>插件把类增强之后，业务类里会多出对 {@link MockBridge} 的静态调用。业务类由应用自己的
 * ClassLoader 加载，所以这个类的可见性决定了一切：把它（连同 {@link MockResult}）单独打成一个
 * 只有几 KB 的小 jar 追加到 <b>bootstrap</b> classpath，任何 ClassLoader 都能看见它，
 * 而 Arthas 侧的实现类（OGNL 求值、规则注册表）继续待在 Arthas 自己的 ClassLoader 里，
 * 业务侧一个都看不到——即 Arthas 官方 {@code java.arthas.SpyAPI} 的做法。</p>
 *
 * <p>Arthas 侧通过 {@link #setHandler(Object)} 注册一个"处理者"（可以是一个
 * {@link Class}，其公开静态方法会被调用；也可以是一个实例）。这里只用反射通信，
 * 所以本类<b>不能</b>、也不需要 import 任何 Arthas / 插件类型。</p>
 */
public final class MockBridge {

    /** 约定给处理者的方法名。 */
    private static final String HANDLER_INVOKE = "invoke";
    private static final String HANDLER_IS_SKIPPED = "isSkipped";
    private static final String HANDLER_COMPLETE = "complete";
    private static final String HANDLER_GET_THROW_EXP = "getThrowExp";

    private static volatile Object handler;

    private static volatile Method invokeMethod;
    private static volatile Method isSkippedMethod;
    private static volatile Method completeMethod;
    private static volatile Method throwExpMethod;

    private MockBridge() {
    }

    /**
     * 注册处理者。传 {@link Class} 表示调用它的公开静态方法，传实例表示调用实例方法。
     */
    public static synchronized void setHandler(Object newHandler) {
        handler = newHandler;
        invokeMethod = null;
        isSkippedMethod = null;
        completeMethod = null;
        throwExpMethod = null;
    }

    public static boolean hasHandler() {
        return handler != null;
    }

    /** 被增强方法的入口：返回上下文对象，null 表示"这次没有 mock，按原逻辑跑"。 */
    public static Object invoke(Object target, Class<?> clazz, String methodName, Object[] args, boolean isAfter) {
        Object current = handler;
        if (current == null) {
            return null;
        }
        try {
            Method method = invokeMethod;
            if (method == null) {
                method = resolve(current, HANDLER_INVOKE, Object.class, Class.class, String.class, Object[].class,
                        boolean.class);
                invokeMethod = method;
            }
            return method.invoke(receiver(current), target, clazz, methodName, args, isAfter);
        } catch (Throwable e) {
            throw rethrow(e);
        }
    }

    /** mock -e 已经把待抛异常放进上下文，这里取出来直接抛，跳过方法体。 */
    public static Throwable getThrowExp(Object context) {
        Object current = handler;
        if (current == null || context == null) {
            return null;
        }
        try {
            Method method = throwExpMethod;
            if (method == null) {
                method = resolve(current, HANDLER_GET_THROW_EXP, Object.class);
                throwExpMethod = method;
            }
            Object result = method.invoke(receiver(current), context);
            return result instanceof Throwable ? (Throwable) result : null;
        } catch (Throwable e) {
            throw rethrow(e);
        }
    }

    public static boolean isSkipped(Object context) {
        Object current = handler;
        if (current == null || context == null) {
            return false;
        }
        try {
            Method method = isSkippedMethod;
            if (method == null) {
                method = resolve(current, HANDLER_IS_SKIPPED, Object.class);
                isSkippedMethod = method;
            }
            return Boolean.TRUE.equals(method.invoke(receiver(current), context));
        } catch (Throwable e) {
            throw rethrow(e);
        }
    }

    /**
     * 方法执行完（或抛出异常）之后调用一次，返回最终结果。
     *
     * <p>处理者返回 {@code Object[]{value, throwable}}，这里组装成 {@link MockResult}
     * ——保证业务侧看到的 {@link MockResult} 永远是 bootstrap 这一份。</p>
     */
    public static MockResult complete(Object context, Class<?> clazz, Object returned, Throwable thrown) {
        Object current = handler;
        if (current == null) {
            return new MockResult(returned, thrown);
        }
        try {
            Method method = completeMethod;
            if (method == null) {
                method = resolve(current, HANDLER_COMPLETE, Object.class, Class.class, Object.class, Throwable.class);
                completeMethod = method;
            }
            Object result = method.invoke(receiver(current), context, clazz, returned, thrown);
            if (result instanceof Object[]) {
                Object[] pair = (Object[]) result;
                Object value = pair.length > 0 ? pair[0] : returned;
                Throwable throwable = pair.length > 1 && pair[1] instanceof Throwable ? (Throwable) pair[1] : null;
                return new MockResult(value, throwable);
            }
            if (result instanceof MockResult) {
                return (MockResult) result;
            }
            return new MockResult(returned, thrown);
        } catch (Throwable e) {
            throw rethrow(e);
        }
    }

    private static Object receiver(Object current) {
        return current instanceof Class ? null : current;
    }

    private static Method resolve(Object current, String name, Class<?>... parameterTypes) throws NoSuchMethodException {
        Class<?> type = current instanceof Class ? (Class<?>) current : current.getClass();
        Method method = type.getMethod(name, parameterTypes);
        method.setAccessible(true);
        return method;
    }

    private static RuntimeException rethrow(Throwable e) {
        Throwable cause = e instanceof InvocationTargetException && e.getCause() != null ? e.getCause() : e;
        if (cause instanceof RuntimeException) {
            return (RuntimeException) cause;
        }
        if (cause instanceof Error) {
            throw (Error) cause;
        }
        return new RuntimeException(cause);
    }
}
