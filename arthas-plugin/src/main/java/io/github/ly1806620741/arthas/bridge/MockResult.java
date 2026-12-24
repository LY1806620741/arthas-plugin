package io.github.ly1806620741.arthas.bridge;

/**
 * 方法被 mock 之后的"最终结果"：要么是替换后的返回值，要么是待抛出的异常。
 *
 * <p>这个类会被单独打成一个小 jar 追加到 <b>bootstrap</b> classpath（同 Arthas 自己的
 * {@code java.arthas.SpyAPI} 思路），所以它只能依赖 {@code java.lang}，
 * 不能引用 Arthas / 插件的任何类。</p>
 */
public final class MockResult {

    private final Object value;
    private final Throwable throwable;

    public MockResult(Object value, Throwable throwable) {
        this.value = value;
        this.throwable = throwable;
    }

    public Object getValue() {
        return value;
    }

    public Throwable getThrowable() {
        return throwable;
    }

    @Override
    public String toString() {
        return "MockResult{value=" + value + ", throwable=" + throwable + '}';
    }
}
