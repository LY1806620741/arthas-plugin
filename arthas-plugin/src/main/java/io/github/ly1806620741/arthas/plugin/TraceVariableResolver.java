package io.github.ly1806620741.arthas.plugin;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * mock 表达式的扩展变量解析器。
 *
 * <p>提供 {@code #traceId} 变量：从主流链路追踪组件里取出当前线程的 traceId，供 {@code --when} 条件与
 * {@code -b/-a} 表达式使用。它<strong>默认关闭</strong>，只有在该条 mock 上写了 {@code --trace-id on}
 * 时才解析，因此不关心 traceId 的规则没有任何额外开销。</p>
 *
 * <p>它只是 {@code mock} 命令的参数（{@code --trace-id on|off|detect}、{@code --trace-id-key}），没有独立命令。
 * 探测顺序：</p>
 * <ol>
 *   <li>MDC（logback / log4j2 等，key 依次尝试 {@code traceId}、{@code trace_id}、{@code tid}、
 *       {@code X-B3-TraceId} 等，可用 {@code mock --trace-id-key} 指定）；</li>
 *   <li>OpenTelemetry（{@code io.opentelemetry.api.trace.Span}）；</li>
 *   <li>SkyWalking（{@code org.apache.skywalking.apm.toolkit.trace.TraceContext}）。</li>
 * </ol>
 */
public final class TraceVariableResolver {

    /** OGNL 中可用的变量名，写作 {@code #traceId}。 */
    public static final String VARIABLE_NAME = "traceId";

    private static final String[] DEFAULT_MDC_KEYS = new String[] {
            "traceId", "trace_id", "traceid", "tid", "trace-id",
            "X-B3-TraceId", "x-b3-traceid", "otelTraceId", "otel_trace_id"
    };

    private static final String MDC_CLASS = "org.slf4j.MDC";
    private static final String OTEL_SPAN_CLASS = "io.opentelemetry.api.trace.Span";
    private static final String SKYWALKING_CLASS = "org.apache.skywalking.apm.toolkit.trace.TraceContext";

    private static volatile String preferredMdcKey;

    private static final ThreadLocal<String> LAST_SOURCE = new ThreadLocal<String>();

    private static volatile ClassLoader cachedMdcLoader;
    private static volatile Object mdcHandle;

    private static final Map<String, Class<?>> TRACE_CLASS_CACHE = new ConcurrentHashMap<String, Class<?>>();

    private TraceVariableResolver() {
    }

    public static String getPreferredMdcKey() {
        return preferredMdcKey;
    }

    public static void setPreferredMdcKey(String key) {
        preferredMdcKey = key == null || key.trim().isEmpty() ? null : key.trim();
    }

    /** 上一次 {@link #resolve()} 实际命中的来源，例如 {@code mdc:traceId}。 */
    public static String currentSource() {
        return LAST_SOURCE.get();
    }

    /**
     * 解析当前线程的 traceId，取不到时返回 {@code null}。
     */
    public static String resolve() {
        LAST_SOURCE.remove();
        String mdcValue = resolveFromMdc();
        if (mdcValue != null) {
            return mdcValue;
        }
        String otelValue = resolveFromOpenTelemetry();
        if (otelValue != null) {
            return otelValue;
        }
        return resolveFromSkyWalking();
    }

    private static String resolveFromMdc() {
        Object handle = mdcHandle(Thread.currentThread().getContextClassLoader());
        if (handle == null) {
            return null;
        }
        Method get = (Method) ((Object[]) handle)[1];
        for (String key : candidateMdcKeys()) {
            try {
                Object value = get.invoke(null, key);
                if (value != null && !String.valueOf(value).trim().isEmpty()) {
                    LAST_SOURCE.set("mdc:" + key);
                    return String.valueOf(value).trim();
                }
            } catch (Throwable ignore) {
                // 换下一个 key
            }
        }
        return null;
    }

    private static String[] candidateMdcKeys() {
        String preferred = preferredMdcKey;
        if (preferred == null) {
            return DEFAULT_MDC_KEYS;
        }
        String[] keys = new String[DEFAULT_MDC_KEYS.length + 1];
        keys[0] = preferred;
        System.arraycopy(DEFAULT_MDC_KEYS, 0, keys, 1, DEFAULT_MDC_KEYS.length);
        return keys;
    }

    private static String resolveFromOpenTelemetry() {
        Class<?> spanClass = traceClass(OTEL_SPAN_CLASS);
        if (spanClass == null) {
            return null;
        }
        try {
            Object span = spanClass.getMethod("current").invoke(null);
            if (span == null) {
                return null;
            }
            Object spanContext = spanClass.getMethod("getSpanContext").invoke(span);
            if (spanContext == null) {
                return null;
            }
            String traceId = String.valueOf(spanContext.getClass().getMethod("getTraceId").invoke(spanContext));
            if (traceId != null && !traceId.isEmpty() && !"00000000000000000000000000000000".equals(traceId)) {
                LAST_SOURCE.set("opentelemetry");
                return traceId;
            }
        } catch (Throwable ignore) {
            // 组件存在但调用失败，交给下一个数据源
        }
        return null;
    }

    private static String resolveFromSkyWalking() {
        Class<?> traceContextClass = traceClass(SKYWALKING_CLASS);
        if (traceContextClass == null) {
            return null;
        }
        try {
            String traceId = String.valueOf(traceContextClass.getMethod("traceId").invoke(null));
            if (traceId != null && !traceId.isEmpty() && !"N/A".equalsIgnoreCase(traceId) && !"null".equals(traceId)) {
                LAST_SOURCE.set("skywalking");
                return traceId;
            }
        } catch (Throwable ignore) {
            // 组件存在但调用失败，交给下一个数据源
        }
        return null;
    }

    private static Class<?> traceClass(String className) {
        return traceClass(className, null);
    }

    private static Class<?> traceClass(String className, Instrumentation instrumentation) {
        Class<?> cached = TRACE_CLASS_CACHE.get(className);
        if (cached != null) {
            return cached;
        }
        Class<?> loaded = loadClass(className);
        if (loaded == null) {
            loaded = loadedClass(instrumentation, className);
        }
        if (loaded != null) {
            TRACE_CLASS_CACHE.put(className, loaded);
        }
        return loaded;
    }

    /** 在 JVM 已加载的类里按名字找，绕过类加载器差异；探测用，不参与每次 mock 调用。 */
    private static Class<?> loadedClass(Instrumentation instrumentation, String className) {
        if (instrumentation == null || className == null) {
            return null;
        }
        try {
            for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
                if (className.equals(loaded.getName())) {
                    return loaded;
                }
            }
        } catch (Throwable ignore) {
            // 探测失败就当没找到
        }
        return null;
    }

    private static Class<?> loadClass(String className) {
        ClassLoader[] candidates = new ClassLoader[] {
                Thread.currentThread().getContextClassLoader(),
                TraceVariableResolver.class.getClassLoader(),
                ClassLoader.getSystemClassLoader()
        };
        for (ClassLoader candidate : candidates) {
            if (candidate == null) {
                continue;
            }
            try {
                return Class.forName(className, false, candidate);
            } catch (Throwable ignore) {
                // 继续尝试下一个类加载器
            }
        }
        return null;
    }

    private static Object mdcHandle(ClassLoader contextLoader) {
        if (mdcHandle != null && cachedMdcLoader == contextLoader) {
            return mdcHandle;
        }
        synchronized (TraceVariableResolver.class) {
            if (mdcHandle != null && cachedMdcLoader == contextLoader) {
                return mdcHandle;
            }
            Class<?> mdcClass = null;
            ClassLoader[] candidates = new ClassLoader[] {
                    contextLoader,
                    Thread.currentThread().getContextClassLoader(),
                    TraceVariableResolver.class.getClassLoader(),
                    ClassLoader.getSystemClassLoader()
            };
            for (ClassLoader candidate : candidates) {
                if (candidate == null) {
                    continue;
                }
                try {
                    mdcClass = Class.forName(MDC_CLASS, true, candidate);
                    break;
                } catch (Throwable ignore) {
                    // 继续尝试下一个类加载器
                }
            }
            if (mdcClass == null) {
                mdcHandle = null;
                cachedMdcLoader = contextLoader;
                return null;
            }
            try {
                Method get = mdcClass.getMethod("get", String.class);
                mdcHandle = new Object[] { mdcClass, get };
                cachedMdcLoader = contextLoader;
            } catch (Throwable ignore) {
                mdcHandle = null;
                cachedMdcLoader = contextLoader;
            }
            return mdcHandle;
        }
    }

    /**
     * 探测当前 JVM 里可用的 trace 组件与 MDC 内容，用于 {@code mock --trace-id detect}。
     */
    public static List<String> detect() {
        return detect(null);
    }

    /**
     * 同上，但会借助 {@link Instrumentation} 在已加载类里找追踪组件：
     * 命令线程的 TCCL 常常不是应用类加载器（Spring Boot fat jar 尤其明显），
     * 只用 TCCL 探测会误报 not found。
     */
    public static List<String> detect(Instrumentation instrumentation) {
        List<String> lines = new ArrayList<String>();
        lines.add("mdc key       : " + (preferredMdcKey == null ? "<auto>" : preferredMdcKey));

        Class<?> mdcClass = null;
        Object handle = mdcHandle(Thread.currentThread().getContextClassLoader());
        if (handle != null) {
            mdcClass = (Class<?>) ((Object[]) handle)[0];
        } else {
            mdcClass = loadedClass(instrumentation, MDC_CLASS);
        }
        if (mdcClass == null) {
            lines.add("MDC(slf4j)    : not found");
        } else {
            lines.add("MDC(slf4j)    : available" + describeMdcContent(mdcClass));
        }

        Class<?> spanClass = traceClass(OTEL_SPAN_CLASS, instrumentation);
        lines.add("OpenTelemetry : " + (spanClass == null ? "not found" : "available (" + OTEL_SPAN_CLASS + ")"));

        Class<?> skyWalkingClass = traceClass(SKYWALKING_CLASS, instrumentation);
        lines.add("SkyWalking    : " + (skyWalkingClass == null ? "not found" : "available (" + SKYWALKING_CLASS + ")"));

        String resolved = resolve();
        lines.add("resolved      : " + (resolved == null ? "<none>" : resolved + "  (source: " + currentSource() + ")"));
        return lines;
    }

    private static String describeMdcContent(Class<?> mdcClass) {
        try {
            Object map = mdcClass.getMethod("getCopyOfContextMap").invoke(null);
            if (!(map instanceof Map) || ((Map<?, ?>) map).isEmpty()) {
                return ", keys=[]";
            }
            Map<String, String> printable = new LinkedHashMap<String, String>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) map).entrySet()) {
                printable.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
            }
            return ", keys=" + printable;
        } catch (Throwable ignore) {
            return "";
        }
    }

}
