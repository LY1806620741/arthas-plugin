package io.github.ly1806620741.arthas.plugin;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * mock 表达式的扩展变量解析器。
 *
 * <p>当前提供 {@code #trace}（别名 {@code #traceId}）变量：在每次 mock 表达式执行前，
 * 自动从主流链路追踪组件里取出当前线程的 traceId，供 {@code --when} 条件与 {@code -b/-a} 表达式使用。</p>
 *
 * <p>探测顺序：</p>
 * <ol>
 *   <li>显式 override（{@code v-trace --override xxx}，主要用于本地验证/单测）；</li>
 *   <li>MDC（logback / log4j2 等，key 依次尝试 {@code traceId}、{@code trace_id}、{@code tid}、
 *       {@code X-B3-TraceId} 等，可用 {@code v-trace --mdc-key} 指定）；</li>
 *   <li>OpenTelemetry（{@code io.opentelemetry.api.trace.Span}）；</li>
 *   <li>SkyWalking（{@code org.apache.skywalking.apm.toolkit.trace.TraceContext}）。</li>
 * </ol>
 */
public final class TraceVariableResolver {

    /** OGNL 中可用的变量名，写作 {@code #trace}。 */
    public static final String VARIABLE_NAME = "trace";

    private static final String[] DEFAULT_MDC_KEYS = new String[] {
            "traceId", "trace_id", "traceid", "tid", "trace-id",
            "X-B3-TraceId", "x-b3-traceid", "otelTraceId", "otel_trace_id"
    };

    private static final String MDC_CLASS = "org.slf4j.MDC";
    private static final String OTEL_SPAN_CLASS = "io.opentelemetry.api.trace.Span";
    private static final String SKYWALKING_CLASS = "org.apache.skywalking.apm.toolkit.trace.TraceContext";

    private static volatile boolean enabled = true;
    private static volatile String preferredMdcKey;

    private static final ThreadLocal<String> OVERRIDE = new ThreadLocal<String>();
    private static final ThreadLocal<String> LAST_SOURCE = new ThreadLocal<String>();

    private static volatile ClassLoader cachedMdcLoader;
    private static volatile Object mdcHandle;

    private static final Map<String, Class<?>> TRACE_CLASS_CACHE = new ConcurrentHashMap<String, Class<?>>();

    private TraceVariableResolver() {
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static void setEnabled(boolean value) {
        enabled = value;
    }

    public static String getPreferredMdcKey() {
        return preferredMdcKey;
    }

    public static void setPreferredMdcKey(String key) {
        preferredMdcKey = key == null || key.trim().isEmpty() ? null : key.trim();
    }

    public static void setOverride(String traceId) {
        if (traceId == null || traceId.trim().isEmpty()) {
            OVERRIDE.remove();
        } else {
            OVERRIDE.set(traceId.trim());
        }
    }

    public static String getOverride() {
        return OVERRIDE.get();
    }

    public static void clearOverride() {
        OVERRIDE.remove();
    }

    /** 上一次 {@link #resolve()} 实际命中的来源，例如 {@code mdc:traceId}。 */
    public static String currentSource() {
        return LAST_SOURCE.get();
    }

    /**
     * 解析当前线程的 traceId，取不到时返回 {@code null}。
     */
    public static String resolve() {
        String override = OVERRIDE.get();
        if (override != null && !override.isEmpty()) {
            LAST_SOURCE.set("override");
            return override;
        }
        LAST_SOURCE.remove();
        if (!enabled) {
            return null;
        }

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
        Class<?> cached = TRACE_CLASS_CACHE.get(className);
        if (cached != null) {
            return cached;
        }
        Class<?> loaded = loadClass(className);
        if (loaded != null) {
            TRACE_CLASS_CACHE.put(className, loaded);
        }
        return loaded;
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
     * 探测当前 JVM 里可用的 trace 组件与 MDC 内容，用于 {@code v-trace --detect}。
     */
    public static List<String> detect() {
        List<String> lines = new ArrayList<String>();
        lines.add("enabled       : " + enabled);
        lines.add("mdc key       : " + (preferredMdcKey == null ? "<auto>" : preferredMdcKey));

        Object handle = mdcHandle(Thread.currentThread().getContextClassLoader());
        if (handle == null) {
            lines.add("MDC(slf4j)    : not found");
        } else {
            lines.add("MDC(slf4j)    : available" + describeMdcContent((Class<?>) ((Object[]) handle)[0]));
        }

        Class<?> spanClass = traceClass(OTEL_SPAN_CLASS);
        lines.add("OpenTelemetry : " + (spanClass == null ? "not found" : "available (" + OTEL_SPAN_CLASS + ")"));

        Class<?> skyWalkingClass = traceClass(SKYWALKING_CLASS);
        lines.add("SkyWalking    : " + (skyWalkingClass == null ? "not found" : "available (" + SKYWALKING_CLASS + ")"));

        String override = OVERRIDE.get();
        if (override != null && !override.isEmpty()) {
            lines.add("override      : " + override);
        }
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

    /**
     * {@code v-trace} 命令的输出：变量名与用法提示。
     */
    public static List<String> describeVariable() {
        List<String> lines = new ArrayList<String>();
        lines.add("mock variable : #" + VARIABLE_NAME + " / #traceId  ->  OgnlContext.traceId");
        lines.add("usage         : mock <class> <method> --when '#trace.startsWith(\"aaaa\")' -a '#this.returnObj=...'");
        lines.add("usage         : mock <class> <method> -a '#this.returnObj=#this.traceId'");
        lines.add("note          : 同一个方法的 --when 规则按注册顺序匹配，第一个命中的规则生效；不带 --when 的规则作为兜底");
        return lines;
    }
}
