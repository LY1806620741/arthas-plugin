package io.github.ly1806620741.arthas.plugin;

import java.lang.reflect.Field;

/**
 * 读出当前 JVM 里 Arthas HTTP 控制台监听的端口，省得用户手填 {@code --target-port}。
 *
 * <p>数据源是 Arthas 自己的 {@code ArthasBootstrap} 单例里的 {@code Configure#getHttpPort()}：
 * 用户在 attach 时写了 {@code --http-port 8563}，这里就能拿到 8563；没写（-1）说明控制台没开，
 * 此时注入的代理路由只会 502，应当提前报错。</p>
 */
final class ArthasConsolePort {

	private ArthasConsolePort() {
	}

	/** @return 控制台端口，取不到或没开启时返回 -1 */
	static int detect() {
		Object bootstrap = bootstrapInstance();
		if (bootstrap == null) {
			return -1;
		}
		try {
			Field configureField = bootstrap.getClass().getDeclaredField("configure");
			configureField.setAccessible(true);
			Object configure = configureField.get(bootstrap);
			if (configure == null) {
				return -1;
			}
			Object port = configure.getClass().getMethod("getHttpPort").invoke(configure);
			return port instanceof Integer ? ((Integer) port).intValue() : -1;
		} catch (Throwable e) {
			return -1;
		}
	}

	private static Object bootstrapInstance() {
		try {
			Class<?> bootstrapClass = Class.forName("com.taobao.arthas.core.server.ArthasBootstrap", false,
					ArthasConsolePort.class.getClassLoader());
			Field instanceField = bootstrapClass.getDeclaredField("arthasBootstrap");
			instanceField.setAccessible(true);
			return instanceField.get(null);
		} catch (Throwable e) {
			return null;
		}
	}
}
