package io.github.ly1806620741.arthas.plugin;

import java.lang.instrument.Instrumentation;
import java.util.ArrayList;
import java.util.List;

/**
 * 控制台入口（HTTP 代理路由）的统一门面：MVC 和 WebFlux 两套实现都被藏在这里。
 *
 * <p>{@code mock --serve} 注入、{@code mock --serve-off} 全量撤销、{@code mock --list} 展示、
 * Arthas 退出时自动复原，都走这一个入口。</p>
 */
public final class ConsoleRoutes {

	private ConsoleRoutes() {
	}

	/** 一条路由的安装结果：命中哪套栈、装了几条、有没有冲突。 */
	static final class Outcome {
		private int installed;
		private int mvc;
		private int webflux;
		private final List<String> conflicts = new ArrayList<String>();
		private final List<String> errors = new ArrayList<String>();

		int getInstalled() {
			return installed;
		}

		boolean isMvc() {
			return mvc > 0;
		}

		boolean isWebFlux() {
			return webflux > 0;
		}

		boolean hasConflicts() {
			return !conflicts.isEmpty();
		}

		List<String> getConflicts() {
			return conflicts;
		}

		List<String> getErrors() {
			return errors;
		}

		String describeStack() {
			if (mvc > 0 && webflux > 0) {
				return "spring-mvc + webflux";
			}
			return mvc > 0 ? "spring-mvc" : webflux > 0 ? "webflux" : "none";
		}
	}

	private static final java.util.concurrent.atomic.AtomicBoolean SHUTDOWN_HOOK_INSTALLED =
			new java.util.concurrent.atomic.AtomicBoolean(false);

	static Outcome install(SpringHttpProxyInstaller.SpringProxyConfig config, Instrumentation instrumentation)
			throws Exception {
		registerShutdownHookOnce();
		Outcome outcome = new Outcome();
		// 两套栈各自独立：纯 WebFlux 应用里没有任何 MVC 类，MVC 探测失败不能影响 WebFlux 注入
		try {
			SpringHttpProxyInstaller.InstallResult mvcResult = SpringHttpProxyInstaller.install(config,
					instrumentation);
			outcome.mvc = mvcResult.installed;
			outcome.installed += mvcResult.installed;
			outcome.conflicts.addAll(mvcResult.getConflicts());
		} catch (Throwable e) {
			outcome.errors.add("spring-mvc: " + describe(e));
		}

		try {
			SpringHttpProxyInstaller.InstallResult webfluxResult = WebFluxConsoleRoute.install(config,
					instrumentation);
			outcome.webflux = webfluxResult.installed;
			outcome.installed += webfluxResult.installed;
			outcome.conflicts.addAll(webfluxResult.getConflicts());
		} catch (Throwable e) {
			outcome.errors.add("webflux: " + describe(e));
		}
		return outcome;
	}

	/** 当前 JVM 里由本插件注入、且仍然有效的路由，例如 {@code /arthas/** -> 127.0.0.1:8563 (spring-mvc, plain)}。 */
	static List<String> describe() {
		List<String> lines = new ArrayList<String>();
		lines.addAll(SpringHttpProxyInstaller.describeRoutes());
		lines.addAll(WebFluxConsoleRoute.describeRoutes());
		java.util.Collections.sort(lines);
		return lines;
	}

	private static String describe(Throwable e) {
		String message = e.getMessage();
		return message == null || message.isEmpty() ? e.getClass().getName() : message;
	}

	static boolean isServed(String routePattern) {
		String normalized = SpringHttpProxyInstaller.SpringProxyConfig.normalizeRoute(routePattern);
		for (String line : describe()) {
			if (line.startsWith(normalized + " ")) {
				return true;
			}
		}
		return false;
	}

	static int remove(String routePattern) {
		return SpringHttpProxyInstaller.remove(routePattern) + WebFluxConsoleRoute.remove(routePattern);
	}

	static int removeAll() {
		// 同一 JVM 里可能有多个 Spring 上下文、两套栈都注册了同一条路由，对外只算一条
		int distinctPatterns = distinctRoutePatterns();
		SpringHttpProxyInstaller.removeAll();
		WebFluxConsoleRoute.removeAll();
		return distinctPatterns;
	}

	private static int distinctRoutePatterns() {
		java.util.Set<String> patterns = new java.util.LinkedHashSet<String>();
		for (String line : describe()) {
			int arrow = line.indexOf(" -> ");
			patterns.add(arrow < 0 ? line : line.substring(0, arrow));
		}
		return patterns.size();
	}

	/**
	 * JVM 正常退出（Ctrl-C / SIGTERM / 应用自己 System.exit）时也把路由摘掉，
	 * 避免应用侧还留着一个指向已关闭 Arthas 端口的入口。
	 */
	private static void registerShutdownHookOnce() {
		if (!SHUTDOWN_HOOK_INSTALLED.compareAndSet(false, true)) {
			return;
		}
		try {
			Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
				@Override
				public void run() {
					removeAllQuietly();
				}
			}, "arthas-plugin-console-route-cleanup"));
		} catch (Throwable ignore) {
			// 关闭阶段注册失败不影响功能
		}
	}

	/** 给 Arthas 的 {@code stop} 用的兜底版本：任何异常都不向外抛，避免影响退出流程。 */
	public static void removeAllQuietly() {
		// Arthas 退出时要把映射真正从 Spring 里摘掉（软关闭不够），否则应用里会留一条指向已关闭端口的幽灵路由
		try {
			SpringHttpProxyInstaller.removeAllHard();
		} catch (Throwable ignore) {
			// Arthas 正在退出，撤销失败也不该阻断
		}
		try {
			WebFluxConsoleRoute.removeAllHard();
		} catch (Throwable ignore) {
			// 同上
		}
	}
}
