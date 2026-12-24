package io.github.ly1806620741.arthas.plugin;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 把 Arthas HTTP 控制台挂到 <strong>WebFlux（Reactive）</strong> 应用的端口上。
 *
 * <p>WebFlux 没有 {@code RequestMappingHandlerMapping#registerMapping}，所以做法是往运行中的
 * {@code DispatcherHandler.handlerMappings} 链首插一个 {@code HandlerMapping}：
 * 命中 {@code --serve-route} 时返回一个 {@code WebHandler}，其余请求原样放行。
 * 两个接口都用 JDK 动态代理实现，不向目标应用注入字节码，也不需要重启。</p>
 */
final class WebFluxConsoleRoute {

	private static final String DISPATCHER_HANDLER_CLASS = "org.springframework.web.reactive.DispatcherHandler";
	private static final String HANDLER_MAPPING_CLASS = "org.springframework.web.reactive.HandlerMapping";
	private static final String WEB_HANDLER_CLASS = "org.springframework.web.server.WebHandler";
	private static final String MONO_CLASS = "reactor.core.publisher.Mono";
	private static final String SCHEDULERS_CLASS = "reactor.core.scheduler.Schedulers";
	private static final String DATA_BUFFER_UTILS_CLASS = "org.springframework.core.io.buffer.DataBufferUtils";
	private static final String REACTIVE_REQUEST_MAPPING_CLASS =
			"org.springframework.web.reactive.result.method.annotation.RequestMappingHandlerMapping";

	private static final Map<String, WebFluxRoute> ROUTES = new ConcurrentHashMap<String, WebFluxRoute>();

	private WebFluxConsoleRoute() {
	}

	/** 尝试把路由注入到 JVM 里所有 WebFlux 应用；{@code installed == 0} 表示没有 WebFlux 应用。 */
	static SpringHttpProxyInstaller.InstallResult install(SpringHttpProxyInstaller.SpringProxyConfig config,
			java.lang.instrument.Instrumentation instrumentation) throws Exception {
		SpringHttpProxyInstaller.InstallResult result = new SpringHttpProxyInstaller.InstallResult();
		for (Object applicationContext : SpringHttpProxyInstaller.findApplicationContexts(instrumentation)) {
			Object dispatcher = findDispatcherHandler(applicationContext);
			if (dispatcher == null) {
				continue;
			}
			try {
				register(applicationContext, dispatcher, config);
				result.installed++;
			} catch (SpringHttpProxyInstaller.RouteConflictException e) {
				result.conflicts.add(e.getMessage());
			}
		}
		return result;
	}

	static List<String> describeRoutes() {
		List<String> lines = new ArrayList<String>();
		for (Map.Entry<String, WebFluxRoute> entry : ROUTES.entrySet()) {
			WebFluxRoute route = entry.getValue();
			if (!route.isStillRegistered()) {
				ROUTES.remove(entry.getKey(), route);
				continue;
			}
			lines.add(route.describe());
		}
		java.util.Collections.sort(lines);
		return lines;
	}

	static int remove(String routePattern) {
		String normalized = SpringHttpProxyInstaller.SpringProxyConfig.normalizeRoute(routePattern);
		int removed = 0;
		for (Map.Entry<String, WebFluxRoute> entry : new ArrayList<Map.Entry<String, WebFluxRoute>>(
				ROUTES.entrySet())) {
			if (!normalized.equals(entry.getValue().getRoutePattern())) {
				continue;
			}
			WebFluxRoute route = entry.getValue();
			ROUTES.remove(entry.getKey(), route);
			if (route.unregister()) {
				removed++;
			}
		}
		return removed;
	}

	static int removeAll() {
		int removed = 0;
		for (Map.Entry<String, WebFluxRoute> entry : new ArrayList<Map.Entry<String, WebFluxRoute>>(
				ROUTES.entrySet())) {
			ROUTES.remove(entry.getKey(), entry.getValue());
			if (entry.getValue().unregister()) {
				removed++;
			}
		}
		return removed;
	}

	/** Arthas 退出时真正把 HandlerMapping 从 DispatcherHandler 链上摘掉。 */
	static void removeAllHard() {
		for (Map.Entry<String, WebFluxRoute> entry : new ArrayList<Map.Entry<String, WebFluxRoute>>(
				ROUTES.entrySet())) {
			WebFluxRoute route = entry.getValue();
			route.unregister();
			ROUTES.remove(entry.getKey(), route);
		}
		ROUTES.clear();
	}

	private static Object findDispatcherHandler(Object applicationContext) {
		try {
			ClassLoader classLoader = applicationContext.getClass().getClassLoader();
			Class<?> dispatcherClass = Class.forName(DISPATCHER_HANDLER_CLASS, false, classLoader);
			Method getBeansOfType = m(applicationContext, "getBeansOfType", Class.class);
			Object beans = getBeansOfType.invoke(applicationContext, dispatcherClass);
			if (beans instanceof Map && !((Map<?, ?>) beans).isEmpty()) {
				return ((Map<?, ?>) beans).values().iterator().next();
			}
			Method getBeanNamesForType = m(applicationContext, "getBeanNamesForType", Class.class);
			Object names = getBeanNamesForType.invoke(applicationContext, dispatcherClass);
			if (names instanceof String[] && ((String[]) names).length > 0) {
				return m(applicationContext, "getBean", String.class)
						.invoke(applicationContext, ((String[]) names)[0]);
			}
		} catch (Throwable ignore) {
			// 不是 WebFlux 应用，换下一个 context
		}
		return null;
	}

	private static void register(Object applicationContext, Object dispatcher,
			SpringHttpProxyInstaller.SpringProxyConfig config) throws Exception {
		ClassLoader classLoader = dispatcher.getClass().getClassLoader();
		String routePattern = config.getRoutePattern();
		String registrationKey = Integer.toHexString(System.identityHashCode(applicationContext)) + "@"
				+ routePattern;

		WebFluxRoute previous = ROUTES.remove(registrationKey);
		if (previous != null) {
			previous.unregister();
		}

		String conflicting = findConflictingPattern(applicationContext, classLoader, routePattern);
		if (conflicting != null) {
			throw new SpringHttpProxyInstaller.RouteConflictException("Route " + routePattern
					+ " conflicts with an existing WebFlux mapping (" + conflicting + "). "
					+ "Choose another --serve-route, or remove the application mapping first.");
		}

		Field handlerMappingsField = findHandlerMappingsField(dispatcher.getClass());
		if (handlerMappingsField == null) {
			throw new IllegalStateException("DispatcherHandler.handlerMappings not found; unsupported Spring version.");
		}
		handlerMappingsField.setAccessible(true);
		Object currentValue = handlerMappingsField.get(dispatcher);
		if (!(currentValue instanceof List)) {
			throw new IllegalStateException("DispatcherHandler.handlerMappings is not a list.");
		}
		Object mapping = createHandlerMapping(classLoader, config);
		insertFirst(handlerMappingsField, dispatcher, currentValue, mapping);
		ROUTES.put(registrationKey, new WebFluxRoute(dispatcher, handlerMappingsField, mapping, config));
	}

	private static Field findHandlerMappingsField(Class<?> dispatcherClass) {
		Class<?> current = dispatcherClass;
		while (current != null && current != Object.class) {
			for (Field field : current.getDeclaredFields()) {
				if ("handlerMappings".equals(field.getName()) && List.class.isAssignableFrom(field.getType())) {
					return field;
				}
			}
			current = current.getSuperclass();
		}
		return null;
	}

	/** 插到链首（优先于应用自己的 mapping）；原列表只读时换成可写列表再写回字段。 */
	private static void insertFirst(Field field, Object dispatcher, Object currentValue, Object mapping)
			throws Exception {
		try {
			@SuppressWarnings("unchecked")
			List<Object> mutable = (List<Object>) currentValue;
			mutable.add(0, mapping);
			return;
		} catch (UnsupportedOperationException ignore) {
			// 只读列表，走下面的整体替换
		}
		List<Object> copy = new ArrayList<Object>();
		copy.add(mapping);
		copy.addAll((List<?>) currentValue);
		field.set(dispatcher, copy);
	}

	private static String findConflictingPattern(Object applicationContext, ClassLoader classLoader,
			String routePattern) {
		try {
			Class<?> reactiveMappingClass = Class.forName(REACTIVE_REQUEST_MAPPING_CLASS, false, classLoader);
			Object beans = m(applicationContext, "getBeansOfType", Class.class)
					.invoke(applicationContext, reactiveMappingClass);
			if (!(beans instanceof Map)) {
				return null;
			}
			for (Object handlerMapping : ((Map<?, ?>) beans).values()) {
				String conflicting = SpringHttpProxyInstaller.findConflictingPattern(handlerMapping, routePattern);
				if (conflicting != null) {
					return conflicting;
				}
			}
		} catch (Throwable ignore) {
			// 拿不到 reactive RequestMappingHandlerMapping 就跳过冲突检查
		}
		return null;
	}

	/** 生成 HandlerMapping 代理：命中路由返回 WebHandler，其余返回 Mono.empty()。 */
	private static Object createHandlerMapping(ClassLoader classLoader,
			SpringHttpProxyInstaller.SpringProxyConfig config) throws Exception {
		Class<?> handlerMappingClass = Class.forName(HANDLER_MAPPING_CLASS, false, classLoader);
		Class<?> webHandlerClass = Class.forName(WEB_HANDLER_CLASS, false, classLoader);
		Object webHandler = createWebHandler(classLoader, config);
		InvocationHandler handler = (proxy, method, args) -> {
			String name = method.getName();
			if ("getHandler".equals(name)) {
				String path = requestPath(args[0]);
				if (matches(path, config.getRoutePrefix())) {
					return monoJust(classLoader, webHandler);
				}
				return monoEmpty(classLoader);
			}
			if ("getOrder".equals(name)) {
				return Integer.valueOf(0);
			}
			if ("toString".equals(name)) {
				return "ArthasConsoleHandlerMapping(" + config.getRoutePattern() + ")";
			}
			if ("hashCode".equals(name)) {
				return Integer.valueOf(System.identityHashCode(proxy));
			}
			if ("equals".equals(name)) {
				return Boolean.valueOf(proxy == args[0]);
			}
			return defaultValue(method.getReturnType());
		};
		return Proxy.newProxyInstance(classLoader, new Class<?>[] { handlerMappingClass }, handler);
	}

	/** 生成 WebHandler 代理：把转发放到 boundedElastic 上执行，避免阻塞 Netty 事件循环。 */
	private static Object createWebHandler(ClassLoader classLoader,
			SpringHttpProxyInstaller.SpringProxyConfig config) throws Exception {
		Class<?> webHandlerClass = Class.forName(WEB_HANDLER_CLASS, false, classLoader);
		InvocationHandler handler = (proxy, method, args) -> {
			String name = method.getName();
			if ("handle".equals(name)) {
				Object exchange = args[0];
				return scheduleOnElastic(classLoader, (Callable<Object>) () -> {
					try {
						forward(exchange, config);
					} catch (Throwable e) {
						e.printStackTrace();
						throw e;
					}
					return null;
				});
			}
			if ("toString".equals(name)) {
				return "ArthasConsoleWebHandler(" + config.getRoutePattern() + ")";
			}
			if ("hashCode".equals(name)) {
				return Integer.valueOf(System.identityHashCode(proxy));
			}
			if ("equals".equals(name)) {
				return Boolean.valueOf(proxy == args[0]);
			}
			return defaultValue(method.getReturnType());
		};
		return Proxy.newProxyInstance(classLoader, new Class<?>[] { webHandlerClass }, handler);
	}

	private static void forward(Object exchange, SpringHttpProxyInstaller.SpringProxyConfig config) throws Exception {
		Object response = m(exchange, "getResponse").invoke(exchange);
		try {
			Object request = m(exchange, "getRequest").invoke(exchange);
			String method = requestMethod(request);
			String path = requestPath(exchange);
			String relativePath = path.startsWith(config.getRoutePrefix())
					? path.substring(config.getRoutePrefix().length()) : path;
			byte[] body = readBody(request);
			ClassLoader classLoader = exchange.getClass().getClassLoader();
			ConsoleForwarder.Result result = ConsoleForwarder.forward(config, method, relativePath,
					requestQuery(request), requestHeaders(request), body);
			setStatus(classLoader, response, result.getStatus());
			addHeaders(response, result.getHeaders());
			writeBody(classLoader, response, result.getBody());
		} catch (Exception e) {
			String message = "Arthas proxy failed: " + (e.getMessage() == null ? e.getClass().getName() : e.getMessage());
			sendError(exchange.getClass().getClassLoader(), response, message);
		}
	}

	private static byte[] readBody(Object request) throws Exception {
		Object bodyFlux = m(request, "getBody").invoke(request);
		if (bodyFlux == null) {
			return new byte[0];
		}
		ClassLoader classLoader = request.getClass().getClassLoader();
		Class<?> dataBufferUtils = Class.forName(DATA_BUFFER_UTILS_CLASS, false, classLoader);
		Class<?> publisherClass = Class.forName("org.reactivestreams.Publisher", false, classLoader);
		Object joinedMono = dataBufferUtils.getMethod("join", publisherClass).invoke(null, bodyFlux);
		Object buffer = block(joinedMono);
		if (buffer == null) {
			return new byte[0];
		}
		try {
			return readDataBuffer(buffer);
		} finally {
			try {
				dataBufferUtils.getMethod("release", Class.forName("org.springframework.core.io.buffer.DataBuffer",
						false, classLoader)).invoke(null, buffer);
			} catch (Throwable ignore) {
				// 释放失败不影响响应
			}
		}
	}

	private static byte[] readDataBuffer(Object buffer) throws Exception {
		int readable = ((Number) m(buffer, "readableByteCount").invoke(buffer)).intValue();
		byte[] bytes = new byte[readable];
		if (readable == 0) {
			return bytes;
		}
		try {
			m(buffer, "read", byte[].class, int.class, int.class).invoke(buffer, bytes, 0, readable);
			return bytes;
		} catch (NoSuchMethodException ignore) {
			java.nio.ByteBuffer byteBuffer = (java.nio.ByteBuffer) m(buffer, "asByteBuffer")
					.invoke(buffer);
			byteBuffer.get(bytes);
			return bytes;
		}
	}

	private static void writeBody(ClassLoader classLoader, Object response, byte[] body) throws Exception {
		Class<?> monoClass = Class.forName(MONO_CLASS, false, classLoader);
		if (body == null || body.length == 0) {
			Object setComplete = m(response, "setComplete").invoke(response);
			block(setComplete);
			return;
		}
		Object bufferFactory = m(response, "bufferFactory").invoke(response);
		Object dataBuffer = m(bufferFactory, "wrap", byte[].class).invoke(bufferFactory,
				new Object[] { body });
		Object just = monoClass.getMethod("just", Object.class).invoke(null, dataBuffer);
		Class<?> publisherClass = Class.forName("org.reactivestreams.Publisher", false, classLoader);
		Object writeWith = m(response, "writeWith", publisherClass).invoke(response, just);
		block(writeWith);
	}

	private static void setStatus(ClassLoader classLoader, Object response, int status) throws Exception {
		Class<?> httpStatusClass = Class.forName("org.springframework.http.HttpStatus", false, classLoader);
		Object httpStatus = httpStatusClass.getMethod("valueOf", int.class).invoke(null, Integer.valueOf(status));
		m(response, "setStatusCode", httpStatusClass).invoke(response, httpStatus);
	}

	private static void addHeaders(Object response, Map<String, List<String>> headers) throws Exception {
		if (headers == null || headers.isEmpty()) {
			return;
		}
		Object httpHeaders = m(response, "getHeaders").invoke(response);
		Method add = m(httpHeaders, "add", String.class, String.class);
		for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
			for (String value : entry.getValue()) {
				add.invoke(httpHeaders, entry.getKey(), value);
			}
		}
	}

	private static void sendError(ClassLoader classLoader, Object response, String message) throws Exception {
		try {
			setStatus(classLoader, response, 502);
			writeBody(classLoader, response, message.getBytes(java.nio.charset.StandardCharsets.UTF_8));
		} catch (Exception ignore) {
			// 响应已经提交时无法再写
		}
	}

	/** Mono.fromCallable(task).subscribeOn(Schedulers.boundedElastic())，返回 Mono<Void> 语义。 */
	private static Object scheduleOnElastic(ClassLoader classLoader, Callable<Object> task) throws Exception {
		Class<?> monoClass = Class.forName(MONO_CLASS, false, classLoader);
		Object mono = monoClass.getMethod("fromCallable", Callable.class).invoke(null, task);
		Class<?> schedulersClass = Class.forName(SCHEDULERS_CLASS, false, classLoader);
		Object scheduler = schedulersClass.getMethod("boundedElastic").invoke(null);
		Class<?> schedulerClass = Class.forName("reactor.core.scheduler.Scheduler", false, classLoader);
		return monoClass.getMethod("subscribeOn", schedulerClass).invoke(mono, scheduler);
	}

	private static Object monoJust(ClassLoader classLoader, Object value) throws Exception {
		Class<?> monoClass = Class.forName(MONO_CLASS, false, classLoader);
		return monoClass.getMethod("just", Object.class).invoke(null, value);
	}

	private static Object monoEmpty(ClassLoader classLoader) throws Exception {
		return Class.forName(MONO_CLASS, false, classLoader).getMethod("empty").invoke(null);
	}

	private static Object block(Object mono) throws Exception {
		if (mono == null) {
			return null;
		}
		return m(mono, "block").invoke(mono);
	}

	/** 取方法并放开访问权限：Spring 里不少实现类是包私有的。 */
	private static Method m(Object target, String name, Class<?>... parameterTypes) throws NoSuchMethodException {
		Method method = target.getClass().getMethod(name, parameterTypes);
		method.setAccessible(true);
		return method;
	}

	/**
	 * 反射调用：Spring 很多实现类是包私有的（例如 DefaultRequestPath），
	 * 直接 invoke 会报 IllegalAccessException，这里统一 setAccessible。
	 */
	private static Object call(Object target, String name, Object... args) throws Exception {
		Method found = null;
		for (Method candidate : target.getClass().getMethods()) {
			if (candidate.getName().equals(name) && candidate.getParameterCount() == args.length) {
				found = candidate;
				break;
			}
		}
		if (found == null) {
			throw new NoSuchMethodException(target.getClass().getName() + "#" + name);
		}
		found.setAccessible(true);
		return found.invoke(target, args);
	}

	private static String requestMethod(Object request) throws Exception {
		try {
			Object value = call(request, "getMethodValue");
			if (value != null) {
				return String.valueOf(value);
			}
		} catch (NoSuchMethodException ignore) {
			// Spring 5.3+ 才有 getMethodValue
		}
		Object method = call(request, "getMethod");
		return method == null ? "GET" : String.valueOf(method);
	}

	private static String requestPath(Object exchange) throws Exception {
		Object request = call(exchange, "getRequest");
		Object path = call(request, "getPath");
		if (path == null) {
			return "/";
		}
		if (path instanceof String) {
			return (String) path;
		}
		Object value = call(path, "value");
		return value == null ? "/" : String.valueOf(value);
	}

	private static String requestQuery(Object request) throws Exception {
		try {
			Object uri = call(request, "getURI");
			Object query = call(uri, "getRawQuery");
			return query == null ? null : String.valueOf(query);
		} catch (Throwable ignore) {
			return null;
		}
	}

	@SuppressWarnings("unchecked")
	private static Map<String, List<String>> requestHeaders(Object request) throws Exception {
		Object headers = call(request, "getHeaders");
		if (!(headers instanceof Map)) {
			return new LinkedHashMap<String, List<String>>();
		}
		Map<String, List<String>> collected = new LinkedHashMap<String, List<String>>();
		for (Map.Entry<String, List<String>> entry : ((Map<String, List<String>>) headers).entrySet()) {
			collected.put(entry.getKey(), new ArrayList<String>(entry.getValue()));
		}
		return collected;
	}

	private static boolean matches(String path, String routePrefix) {
		if (path == null) {
			return false;
		}
		if (path.equals(routePrefix)) {
			return true;
		}
		return path.startsWith(routePrefix.endsWith("/") ? routePrefix : routePrefix + "/");
	}

	private static Object defaultValue(Class<?> returnType) {
		if (!returnType.isPrimitive()) {
			return null;
		}
		if (returnType == boolean.class) {
			return Boolean.FALSE;
		}
		if (returnType == int.class) {
			return Integer.valueOf(0);
		}
		if (returnType == long.class) {
			return Long.valueOf(0L);
		}
		if (returnType == double.class) {
			return Double.valueOf(0);
		}
		if (returnType == float.class) {
			return Float.valueOf(0);
		}
		if (returnType == short.class) {
			return Short.valueOf((short) 0);
		}
		if (returnType == byte.class) {
			return Byte.valueOf((byte) 0);
		}
		if (returnType == char.class) {
			return Character.valueOf((char) 0);
		}
		return null;
	}

	private static final class WebFluxRoute {
		private final Object dispatcher;
		private final Field handlerMappingsField;
		private final Object mapping;
		private final SpringHttpProxyInstaller.SpringProxyConfig config;

		private WebFluxRoute(Object dispatcher, Field handlerMappingsField, Object mapping,
				SpringHttpProxyInstaller.SpringProxyConfig config) {
			this.dispatcher = dispatcher;
			this.handlerMappingsField = handlerMappingsField;
			this.mapping = mapping;
			this.config = config;
		}

		private boolean isStillRegistered() {
			try {
				Object value = handlerMappingsField.get(dispatcher);
				if (!(value instanceof Collection)) {
					return false;
				}
				for (Object candidate : (Collection<?>) value) {
					if (candidate == mapping) {
						return true;
					}
				}
			} catch (Throwable ignore) {
				// 应用已关闭等情况
			}
			return false;
		}

		private boolean unregister() {
			try {
				Object value = handlerMappingsField.get(dispatcher);
				if (value instanceof Collection) {
					((Collection<?>) value).removeIf(candidate -> candidate == mapping);
					return true;
				}
			} catch (Throwable ignore) {
				// 拿不到就当作已撤销
			}
			return false;
		}

		private String getRoutePattern() {
			return config.getRoutePattern();
		}

		private String describe() {
			return config.getRoutePattern() + " -> " + config.getTargetHost() + ":" + config.getTargetPort()
					+ " (webflux, " + (config.isEncrypt() ? ConsoleForwarder.AES : "plain") + ")";
		}
	}
}
