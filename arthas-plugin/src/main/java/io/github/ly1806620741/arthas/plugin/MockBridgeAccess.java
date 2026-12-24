package io.github.ly1806620741.arthas.plugin;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.net.URL;
import java.util.Enumeration;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import com.alibaba.arthas.deps.org.slf4j.Logger;
import com.alibaba.arthas.deps.org.slf4j.LoggerFactory;

/**
 * 把 {@code io.github.ly1806620741.arthas.bridge} 这一小撮类（{@code MockBridge} / {@code MockResult}）
 * 单独打成几 KB 的 jar 追加到 <b>bootstrap</b> classpath，并把 Arthas 侧的处理者注册进去。
 *
 * <p>为什么不能像早期版本那样整包追加 {@code arthas-core.jar}：那个 fat jar 里带着未重定位的
 * Jackson 2.18.1、ognl、javassist 等，一旦摊给系统 ClassLoader，Spring Boot fat jar 应用里
 * Jackson 就会被两个加载器各加载一份（{@code VerifyError: Bad return type} /
 * {@code IllegalAccessError ... loader 'app'}）。这里只暴露两个零依赖的桥接类，
 * 业务侧看不到任何 Arthas / 插件实现类。</p>
 */
final class MockBridgeAccess {

    private static final Logger logger = LoggerFactory.getLogger(MockBridgeAccess.class);

    static final String BRIDGE_CLASS_NAME = "io.github.ly1806620741.arthas.bridge.MockBridge";
    static final String RESULT_CLASS_NAME = "io.github.ly1806620741.arthas.bridge.MockResult";
    private static final String BRIDGE_PACKAGE_PATH = "io/github/ly1806620741/arthas/bridge/";

    private static volatile Class<?> bridgeClass;

    private MockBridgeAccess() {
    }

    /**
     * 确保业务侧能看到桥接类，并把 {@link MockCommand.OgnlMockAdvice} 注册成处理者。
     *
     * @return bootstrap（或本地）加载到的 {@code MockBridge} 类型
     */
    static synchronized Class<?> ensureInstalled(Instrumentation instrumentation) throws Exception {
        Class<?> bridge = bridgeClass;
        if (bridge == null) {
            // 业务类只能看到 bootstrap 上的那一份，所以必须先落到 bootstrap，再考虑本地回退
            bridge = resolveFromApplication();
            if (bridge == null) {
                appendBridgeJar(instrumentation);
                bridge = resolveFromApplication();
            }
            if (bridge == null) {
                // 仅在类直接在 classpath 上（单元测试）时才会走到这里，此时业务类与插件同一个加载器
                bridge = resolveLocal();
            }
            if (bridge == null) {
                throw new IllegalStateException("Unable to expose " + BRIDGE_CLASS_NAME
                        + " to the application class loaders (bootstrap append failed)");
            }
            bridgeClass = bridge;
        }
        // 每次安装都重设一次：Arthas 重新 attach 后处理者需要重新注册（幂等）
        Method setHandler = bridge.getMethod("setHandler", Object.class);
        setHandler.invoke(null, MockCommand.OgnlMockAdvice.class);
        return bridge;
    }

    /**
     * 以"业务类的委派链"解析桥接类：系统 ClassLoader 向上委托到 bootstrap，所以 bootstrap 上的
     * 那份会在这里被拿到；单元测试里桥接类直接在 classpath 上时，拿到的也是业务类会用的同一份。
     * 不能用 {@code Class.forName(name, true, null)}：那个只看 bootstrap，容器里一旦应用侧先定义了
     * 同名类，两边就不是同一个 Class，处理者会注册到没人用的那一份上。
     */
    private static Class<?> resolveFromApplication() {
        try {
            return Class.forName(BRIDGE_CLASS_NAME, true, ClassLoader.getSystemClassLoader());
        } catch (ClassNotFoundException e) {
            return null;
        }
    }

    /** 兜底：插件自己的加载器能看到（例如没走 bootstrap、但业务类与插件同加载器）。 */
    private static Class<?> resolveLocal() {
        try {
            return Class.forName(BRIDGE_CLASS_NAME, true, MockBridgeAccess.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            return null;
        }
    }

    private static void appendBridgeJar(Instrumentation instrumentation) throws IOException {
        File bridgeJar = buildBridgeJar();
        if (bridgeJar == null) {
            throw new IOException("No " + BRIDGE_PACKAGE_PATH + "*.class found next to "
                    + MockBridgeAccess.class.getName() + ", cannot expose the mock bridge to bootstrap");
        }
        instrumentation.appendToBootstrapClassLoaderSearch(new JarFile(bridgeJar));
        logger.debug("Appended bridge jar to bootstrap classloader: {}", bridgeJar);
    }

    /**
     * 从当前代码来源（合并后的 {@code arthas-core.jar} 或 {@code target/classes} 目录）里
     * 挑出 {@code bridge} 包的类，打成一个临时小 jar。
     */
    private static File buildBridgeJar() throws IOException {
        URL location = MockBridgeAccess.class.getProtectionDomain().getCodeSource() == null
                ? null
                : MockBridgeAccess.class.getProtectionDomain().getCodeSource().getLocation();
        if (location == null) {
            return null;
        }
        File source = new File(location.getPath());
        File cached = cacheFile(source);
        if (cached.isFile() && cached.length() > 0) {
            return cached;
        }
        File target = File.createTempFile(cached.getName() + ".", ".tmp");
        int copied = 0;
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(target))) {
            copied = source.isDirectory()
                    ? copyFromDirectory(source, out)
                    : copyFromJar(source, out);
        }
        if (copied == 0) {
            target.delete();
            return null;
        }
        if (cached.exists() && !cached.delete()) {
            logger.debug("Failed to replace cached bridge jar {}", cached);
        }
        java.nio.file.Files.move(target.toPath(), cached.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        return cached;
    }

    private static int copyFromJar(File sourceJar, ZipOutputStream out) throws IOException {
        int copied = 0;
        try (ZipFile zipFile = new ZipFile(sourceJar)) {
            Enumeration<? extends ZipEntry> entries = zipFile.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory() || !entry.getName().startsWith(BRIDGE_PACKAGE_PATH)) {
                    continue;
                }
                out.putNextEntry(new ZipEntry(entry.getName()));
                try (InputStream in = zipFile.getInputStream(entry)) {
                    copy(in, out);
                }
                out.closeEntry();
                copied++;
            }
        }
        return copied;
    }

    private static int copyFromDirectory(File directory, ZipOutputStream out) throws IOException {
        File bridgeDir = new File(directory, BRIDGE_PACKAGE_PATH);
        File[] files = bridgeDir.listFiles();
        if (files == null) {
            return 0;
        }
        int copied = 0;
        for (File file : files) {
            if (!file.isFile() || !file.getName().endsWith(".class")) {
                continue;
            }
            out.putNextEntry(new JarEntry(BRIDGE_PACKAGE_PATH + file.getName()));
            try (InputStream in = new java.io.FileInputStream(file)) {
                copy(in, out);
            }
            out.closeEntry();
            copied++;
        }
        return copied;
    }

    private static File cacheFile(File source) {
        return new File(System.getProperty("java.io.tmpdir"), "arthas-plugin-bridge-" + source.getName() + "-"
                + source.length() + "-" + source.lastModified() + ".jar");
    }

    private static void copy(InputStream in, ZipOutputStream out) throws IOException {
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
    }
}
