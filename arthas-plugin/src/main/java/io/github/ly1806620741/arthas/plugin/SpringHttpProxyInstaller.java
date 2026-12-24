package io.github.ly1806620741.arthas.plugin;

import com.alibaba.arthas.deps.org.slf4j.Logger;
import com.alibaba.arthas.deps.org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
final class SpringHttpProxyInstaller {

	private static final Logger logger = LoggerFactory.getLogger(SpringHttpProxyInstaller.class);

	private static final String LIVE_BEANS_VIEW_CLASS = "org.springframework.context.support.LiveBeansView";
	private static final String APPLICATION_CONTEXTS_FIELD = "applicationContexts";
	private static final String APPLICATION_CONTEXT_CLASS = "org.springframework.context.ApplicationContext";
	private static final String SPRING_APPLICATION_CLASS = "org.springframework.boot.SpringApplication";
	private static final String SPRING_APPLICATION_SHUTDOWN_HOOK_FIELD = "shutdownHook";
	private static final String SPRING_BOOT_CONTEXTS_FIELD = "contexts";
	private static final String HANDLER_MAPPING_CLASS =
			"org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping";
	private static final String REQUEST_MAPPING_INFO_CLASS =
			"org.springframework.web.servlet.mvc.method.RequestMappingInfo";
	private static final String BUILDER_CONFIGURATION_CLASS =
			"org.springframework.web.servlet.mvc.method.RequestMappingInfo$BuilderConfiguration";
	private static final String HTTP_REQUEST_HANDLER_CLASS = "org.springframework.web.HttpRequestHandler";
	private static final String AES = ConsoleForwarder.AES;
	private static final String ENCRYPTION_HEADER = ConsoleForwarder.ENCRYPTION_HEADER;
	private static final Map<String, RouteRegistration> ROUTES = new ConcurrentHashMap<String, RouteRegistration>();

	private SpringHttpProxyInstaller() {
	}

	static InstallResult install(SpringProxyConfig config, Instrumentation instrumentation) throws Exception {
		InstallResult result = new InstallResult();
		for (Object applicationContext : findApplicationContexts(instrumentation)) {
			Object handlerMapping = findHandlerMappingWithControllers(applicationContext);
			if (handlerMapping == null) {
				continue;
			}
			try {
				registerRoute(applicationContext, handlerMapping, config);
				result.installed++;
			} catch (RouteConflictException e) {
				result.conflicts.add(e.getMessage());
			}
		}
		return result;
	}

	static final class InstallResult {
		int installed;
		final List<String> conflicts = new ArrayList<String>();

		int getInstalled() {
			return installed;
		}

		List<String> getConflicts() {
			return conflicts;
		}
	}

	static final class RouteConflictException extends RuntimeException {
		private static final long serialVersionUID = 1L;

		RouteConflictException(String message) {
			super(message);
		}
	}

	static List<String> describeRoutes() {
		Set<String> sorted = new java.util.TreeSet<String>();
		for (Map.Entry<String, RouteRegistration> entry : ROUTES.entrySet()) {
			RouteRegistration registration = entry.getValue();
			if (!registration.isStillRegistered()) {
				ROUTES.remove(entry.getKey(), registration);
				continue;
			}
			sorted.add(registration.describe());
		}
		return new ArrayList<String>(sorted);
	}

	/**
	 * 撤销指定路由（默认 /arthas/**）：入口立即失效（访问返回 404），映射本身留着，方便再次 --serve 打开。
	 */
	static int remove(String routePattern) {
		String pattern = SpringProxyConfig.normalizeRoute(routePattern);
		boolean closedAny = false;
		for (RouteRegistration registration : new ArrayList<RouteRegistration>(ROUTES.values())) {
			if (!pattern.equals(registration.getRoutePattern())) {
				continue;
			}
			registration.hardUnregister();
			ROUTES.remove(registrationKeyOf(registration), registration);
			closedAny = true;
		}
		return closedAny ? 1 : 0;
	}

	/**
	 * 撤销本插件注入的全部路由（软关闭，可再次打开）。
	 */
	static int removeAll() {
		Set<String> closedPatterns = new LinkedHashSet<String>();
		for (Map.Entry<String, RouteRegistration> entry : new ArrayList<Map.Entry<String, RouteRegistration>>(
				ROUTES.entrySet())) {
			entry.getValue().hardUnregister();
			ROUTES.remove(entry.getKey(), entry.getValue());
			closedPatterns.add(entry.getValue().getRoutePattern());
		}
		return closedPatterns.size();
	}

	/**
	 * 真正把映射从 Spring 里摘掉：只在 Arthas 退出（stop / 进程结束）时用，
	 * 避免应用里残留一条指向已关闭控制台端口的幽灵路由。
	 */
	static void removeAllHard() {
		for (Map.Entry<String, RouteRegistration> entry : new ArrayList<Map.Entry<String, RouteRegistration>>(
				ROUTES.entrySet())) {
			entry.getValue().hardUnregister();
			ROUTES.remove(entry.getKey(), entry.getValue());
		}
		ROUTES.clear();
	}

	static Collection<Object> findApplicationContexts(Instrumentation instrumentation) throws Exception {
		Set<Object> applicationContexts = new LinkedHashSet<Object>();
		addApplicationContextsFromLiveBeansView(applicationContexts, instrumentation);
		addApplicationContextsFromSpringBoot(applicationContexts, instrumentation);
		addApplicationContextsFromVmTool(applicationContexts, instrumentation);
		return applicationContexts.isEmpty() ? Collections.<Object>emptyList() : applicationContexts;
	}

	private static void addApplicationContextsFromLiveBeansView(Set<Object> applicationContexts,
			Instrumentation instrumentation) throws Exception {
		for (ClassLoader classLoader : candidateClassLoaders(instrumentation)) {
			Class<?> liveBeansViewClass = loadClassQuietly(LIVE_BEANS_VIEW_CLASS, classLoader);
			if (liveBeansViewClass == null) {
				continue;
			}
			Field applicationContextsField = liveBeansViewClass.getDeclaredField(APPLICATION_CONTEXTS_FIELD);
			applicationContextsField.setAccessible(true);
			Object value = applicationContextsField.get(null);
			if (value instanceof Collection) {
				applicationContexts.addAll((Collection<?>) value);
			}
		}
	}

	private static void addApplicationContextsFromVmTool(Set<Object> applicationContexts,
			Instrumentation instrumentation) {
		try {
			Class<?> vmToolClass = Class.forName("arthas.VmTool");
			Object vmTool = vmToolClass.getMethod("getInstance").invoke(null);
			if (vmTool == null) {
				return;
			}
			Method getAllLoadedClasses = vmToolClass.getMethod("getAllLoadedClasses");
			Method getInstances = vmToolClass.getMethod("getInstances", Class.class);
			Object loadedClassesValue = getAllLoadedClasses.invoke(vmTool);
			if (!(loadedClassesValue instanceof Class[])) {
				return;
			}
			Class<?>[] loadedClasses = (Class<?>[]) loadedClassesValue;
			for (ClassLoader classLoader : candidateClassLoaders(instrumentation)) {
				Class<?> applicationContextType = loadClassQuietly(APPLICATION_CONTEXT_CLASS, classLoader);
				if (applicationContextType == null) {
					continue;
				}
				for (Class<?> loadedClass : loadedClasses) {
					if (loadedClass == null
							|| loadedClass.isInterface()
							|| Modifier.isAbstract(loadedClass.getModifiers())
							|| !applicationContextType.isAssignableFrom(loadedClass)) {
						continue;
					}
					Object instancesValue = getInstances.invoke(vmTool, loadedClass);
					if (!(instancesValue instanceof Object[])) {
						continue;
					}
					for (Object instance : (Object[]) instancesValue) {
						if (instance != null) {
							applicationContexts.add(instance);
						}
					}
				}
			}
		} catch (Throwable ignore) {
			// vmtool is best-effort fallback for applications not registered in LiveBeansView.
		}
	}

	private static void addApplicationContextsFromSpringBoot(Set<Object> applicationContexts,
			Instrumentation instrumentation) {
		for (ClassLoader classLoader : candidateClassLoaders(instrumentation)) {
			Class<?> springApplicationClass = loadClassQuietly(SPRING_APPLICATION_CLASS, classLoader);
			if (springApplicationClass == null) {
				continue;
			}
			try {
				Field shutdownHookField = springApplicationClass.getDeclaredField(SPRING_APPLICATION_SHUTDOWN_HOOK_FIELD);
				shutdownHookField.setAccessible(true);
				Object shutdownHook = shutdownHookField.get(null);
				if (shutdownHook == null) {
					continue;
				}
				Field contextsField = shutdownHook.getClass().getDeclaredField(SPRING_BOOT_CONTEXTS_FIELD);
				contextsField.setAccessible(true);
				Object value = contextsField.get(shutdownHook);
				if (value instanceof Collection) {
					applicationContexts.addAll((Collection<?>) value);
				}
			} catch (Throwable ignore) {
				// Ignore and continue probing other classloaders/fallbacks.
			}
		}
	}

	private static Set<ClassLoader> candidateClassLoaders(Instrumentation instrumentation) {
		Set<ClassLoader> classLoaders = new LinkedHashSet<ClassLoader>();
		addClassLoaderHierarchy(classLoaders, Thread.currentThread().getContextClassLoader());
		addClassLoaderHierarchy(classLoaders, SpringHttpProxyInstaller.class.getClassLoader());
		addClassLoaderHierarchy(classLoaders, ClassLoader.getSystemClassLoader());
		for (Thread thread : Thread.getAllStackTraces().keySet()) {
			addClassLoaderHierarchy(classLoaders, thread.getContextClassLoader());
		}
		if (instrumentation != null) {
			for (Class<?> loadedClass : instrumentation.getAllLoadedClasses()) {
				addClassLoaderHierarchy(classLoaders, loadedClass.getClassLoader());
			}
		}
		return classLoaders;
	}

	private static void addClassLoaderHierarchy(Set<ClassLoader> classLoaders, ClassLoader classLoader) {
		ClassLoader current = classLoader;
		while (current != null && classLoaders.add(current)) {
			current = current.getParent();
		}
	}

	private static Class<?> loadClassQuietly(String className, ClassLoader classLoader) {
		try {
			return Class.forName(className, false, classLoader);
		} catch (Throwable ignore) {
			return null;
		}
	}

	private static Object findHandlerMappingWithControllers(Object applicationContext) throws Exception {
		ClassLoader classLoader = resolveClassLoader(applicationContext.getClass().getClassLoader());
		Class<?> handlerMappingClass = Class.forName(HANDLER_MAPPING_CLASS, false, classLoader);
		Method getBeansOfType = applicationContext.getClass().getMethod("getBeansOfType", Class.class);
		Object beans = getBeansOfType.invoke(applicationContext, handlerMappingClass);
		if (!(beans instanceof Map)) {
			return null;
		}
		Map<?, ?> beanMap = (Map<?, ?>) beans;
		for (Object handlerMapping : beanMap.values()) {
			Method getHandlerMethods = handlerMappingClass.getMethod("getHandlerMethods");
			Object handlerMethods = getHandlerMethods.invoke(handlerMapping);
			if (handlerMethods instanceof Map && !((Map<?, ?>) handlerMethods).isEmpty()) {
				return handlerMapping;
			}
		}
		return null;
	}

	private static void registerRoute(Object applicationContext, Object handlerMapping, SpringProxyConfig config)
			throws Exception {
		String registrationKey = Integer.toHexString(System.identityHashCode(applicationContext)) + "@"
				+ config.getRoutePattern();
		RouteRegistration previous = ROUTES.remove(registrationKey);
		if (previous != null) {
			// 同一条路由再次 --serve：先把旧映射真正摘掉，避免同一路径重复注册
			previous.hardUnregister();
		}

		ClassLoader classLoader = resolveClassLoader(applicationContext.getClass().getClassLoader());
		Class<?> requestHandlerClass = Class.forName(HTTP_REQUEST_HANDLER_CLASS, false, classLoader);
		Method handleRequestMethod = requestHandlerClass.getMethod("handleRequest",
				requestHandlerClass.getMethods()[0].getParameterTypes());
		Object handler = Proxy.newProxyInstance(classLoader, new Class<?>[] { requestHandlerClass },
				new HttpProxyInvocationHandler(config));
		Object mappingInfo = buildRequestMappingInfo(handlerMapping, classLoader, config.getRoutePattern());

		String conflictingPattern = findConflictingPattern(handlerMapping, config.getRoutePattern());
		if (conflictingPattern != null) {
			throw new RouteConflictException("Route " + config.getRoutePattern()
					+ " conflicts with an existing Spring MVC mapping (" + conflictingPattern + "). "
					+ "Choose another --serve-route, or remove the application mapping first.");
		}

		Method registerMapping = handlerMapping.getClass().getMethod("registerMapping", mappingInfo.getClass(),
				Object.class, Method.class);
		try {
			registerMapping.invoke(handlerMapping, mappingInfo, handler, handleRequestMethod);
		} catch (InvocationTargetException e) {
			Throwable cause = e.getCause() == null ? e : e.getCause();
			if (cause instanceof IllegalStateException) {
				throw new RouteConflictException("Route " + config.getRoutePattern()
						+ " conflicts with an existing Spring MVC mapping (" + cause.getMessage() + "). "
						+ "Choose another --serve-route, or remove the application mapping first.");
			}
			throw e;
		}
		RouteRegistration registration = new RouteRegistration(handlerMapping, mappingInfo, config);
		if (!registration.isStillRegistered()) {
			// 注册没有生效时不要假装成功，否则使用者会看到一条“开了但 404”的入口
			throw new IllegalStateException("Spring MVC handler mapping did not accept route "
					+ config.getRoutePattern() + " (mapping=" + handlerMapping.getClass().getName() + ")");
		}
		ROUTES.put(registrationKey, registration);
	}

	/** 判断某个 mapping 是不是本插件自己注册的，查重时跳过自己。 */
	private static String registrationKeyOf(RouteRegistration registration) {
		for (Map.Entry<String, RouteRegistration> entry : ROUTES.entrySet()) {
			if (entry.getValue() == registration) {
				return entry.getKey();
			}
		}
		return null;
	}

	private static boolean isOwnMapping(Object mappingInfo) {
		for (RouteRegistration registration : ROUTES.values()) {
			if (registration.mappingInfo == mappingInfo) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 检查应用自身是否已经占用了同一个路径模式。
	 * <p>Spring 的 {@code registerMapping} 对完全相同的模式不会报错（两个 mapping 共存、按具体度择优），
	 * 所以这里自己比对一遍，避免"注入成功但请求被应用原有 handler 抢走"的静默失败。
	 */
	static String findConflictingPattern(Object handlerMapping, String routePattern) throws Exception {
		Method getHandlerMethods = handlerMapping.getClass().getMethod("getHandlerMethods");
		Object handlerMethods = getHandlerMethods.invoke(handlerMapping);
		if (!(handlerMethods instanceof Map)) {
			return null;
		}
		String plainPattern = routePattern.endsWith("/**")
				? routePattern.substring(0, routePattern.length() - 3)
				: routePattern;
		String shadowPrefix = plainPattern + "/";
		for (Object mappingInfo : ((Map<?, ?>) handlerMethods).keySet()) {
			if (isOwnMapping(mappingInfo)) {
				continue;
			}
			for (String existing : extractPatterns(mappingInfo)) {
				// 完全同路径，或者应用已有接口落在这条前缀下面（注入后会被我们遮蔽），都算冲突
				if (existing.equals(routePattern) || existing.equals(plainPattern)
						|| existing.startsWith(shadowPrefix)) {
					return existing;
				}
			}
		}
		return null;
	}

	static Set<String> extractPatterns(Object mappingInfo) {
		Set<String> patterns = new LinkedHashSet<String>();
		collectPatterns(patterns, mappingInfo, "getPatternsCondition", "getPatterns");
		collectPatterns(patterns, mappingInfo, "getPathPatternsCondition", "getPatternValues");
		return patterns;
	}

	private static void collectPatterns(Set<String> patterns, Object mappingInfo, String conditionGetter,
			String valuesGetter) {
		try {
			Method conditionMethod = mappingInfo.getClass().getMethod(conditionGetter);
			conditionMethod.setAccessible(true);
			Object condition = conditionMethod.invoke(mappingInfo);
			if (condition == null) {
				return;
			}
			Method valuesMethod = condition.getClass().getMethod(valuesGetter);
			valuesMethod.setAccessible(true);
			Object values = valuesMethod.invoke(condition);
			if (values instanceof Collection) {
				for (Object value : (Collection<?>) values) {
					if (value != null) {
						patterns.add(String.valueOf(value));
					}
				}
			}
		} catch (Exception ignore) {
			// 不同 Spring 版本的条件类方法不同，取不到就跳过
		}
	}

	private static Object buildRequestMappingInfo(Object handlerMapping, ClassLoader classLoader, String routePattern)
			throws Exception {
		Class<?> requestMappingInfoClass = Class.forName(REQUEST_MAPPING_INFO_CLASS, false, classLoader);
		Method pathsMethod = requestMappingInfoClass.getMethod("paths", String[].class);
		Object builder = pathsMethod.invoke(null, new Object[] { new String[] { routePattern } });
		try {
			Class<?> builderConfigurationClass = Class.forName(BUILDER_CONFIGURATION_CLASS, false, classLoader);
			Method getBuilderConfiguration = handlerMapping.getClass().getMethod("getBuilderConfiguration");
			Object builderConfiguration = getBuilderConfiguration.invoke(handlerMapping);
			Method optionsMethod = builder.getClass().getDeclaredMethod("options", builderConfigurationClass);
			optionsMethod.setAccessible(true);
			optionsMethod.invoke(builder, builderConfiguration);
		} catch (Exception ignore) {
			// compatible with older spring versions
		}
		Method buildMethod = builder.getClass().getDeclaredMethod("build");
		buildMethod.setAccessible(true);
		return buildMethod.invoke(builder);
	}

	private static ClassLoader resolveClassLoader(ClassLoader classLoader) {
		return classLoader != null ? classLoader : ClassLoader.getSystemClassLoader();
	}

	static final class SpringProxyConfig {
		private final String routePattern;
		private final String targetHost;
		private final int targetPort;
		private final boolean encrypt;
		private final String encryptKey;
		private final String encryptIv;

		SpringProxyConfig(String routePattern, String targetHost, int targetPort, boolean encrypt,
				String encryptKey, String encryptIv) {
			this.routePattern = normalizeRoute(routePattern);
			this.targetHost = targetHost == null || targetHost.trim().isEmpty() ? "127.0.0.1" : targetHost.trim();
			this.targetPort = targetPort <= 0 ? 8563 : targetPort;
			this.encrypt = encrypt;
			this.encryptKey = encryptKey == null || encryptKey.isEmpty() ? "arthas" : encryptKey;
			this.encryptIv = encryptIv == null || encryptIv.isEmpty() ? "0123456789abcdef" : encryptIv;
		}

		String getRoutePattern() {
			return routePattern;
		}

		String getTargetHost() {
			return targetHost;
		}

		int getTargetPort() {
			return targetPort;
		}

		boolean isEncrypt() {
			return encrypt;
		}

		String getEncryptKey() {
			return encryptKey;
		}

		String getEncryptIv() {
			return encryptIv;
		}

		String getRoutePrefix() {
			return routePattern.endsWith("/**") ? routePattern.substring(0, routePattern.length() - 3) : routePattern;
		}

		static String normalizeRoute(String routePattern) {
			String normalized = routePattern == null || routePattern.trim().isEmpty() ? "/arthas/**"
					: routePattern.trim();
			if (!normalized.startsWith("/")) {
				normalized = "/" + normalized;
			}
			if (!normalized.endsWith("/**")) {
				normalized = normalized.endsWith("/") ? normalized + "**" : normalized + "/**";
			}
			return normalized;
		}
	}

	private static final class RouteRegistration {
		private final Object handlerMapping;
		private final Object mappingInfo;
		private final SpringProxyConfig config;

		private RouteRegistration(Object handlerMapping, Object mappingInfo, SpringProxyConfig config) {
			this.handlerMapping = handlerMapping;
			this.mappingInfo = mappingInfo;
			this.config = config;
		}

		private void hardUnregister() {
			unregister();
		}

		private String getRoutePattern() {
			return config.getRoutePattern();
		}

		private String describe() {
			return config.getRoutePattern() + " -> " + config.getTargetHost() + ":" + config.getTargetPort()
					+ " (spring-mvc, " + (config.isEncrypt() ? ConsoleForwarder.AES : "plain") + ")";
		}

		private boolean unregister() {
			try {
				Method unregisterMapping = findUnregisterMappingMethod(handlerMapping);
				if (unregisterMapping == null) {
					return false;
				}
				unregisterMapping.invoke(handlerMapping, mappingInfo);
			} catch (Exception ignore) {
				// ignore cleanup failures, verified below
			}
			return !isStillRegistered();
		}

		private boolean isStillRegistered() {
			try {
				Method getHandlerMethods = handlerMapping.getClass().getMethod("getHandlerMethods");
				Object handlerMethods = getHandlerMethods.invoke(handlerMapping);
				return handlerMethods instanceof Map && ((Map<?, ?>) handlerMethods).containsKey(mappingInfo);
			} catch (Exception e) {
				return true;
			}
		}

		/**
		 * AbstractHandlerMethodMapping#unregisterMapping 的泛型参数会被擦除成 Object，
		 * 通过 mappingInfo.getClass() 精确匹配会抛 NoSuchMethodException，导致旧路由残留。
		 */
		private static Method findUnregisterMappingMethod(Object handlerMapping) {
			for (Method method : handlerMapping.getClass().getMethods()) {
				if ("unregisterMapping".equals(method.getName()) && method.getParameterTypes().length == 1) {
					return method;
				}
			}
			return null;
		}
	}

	private static final class HttpProxyInvocationHandler implements InvocationHandler {
		private final SpringProxyConfig config;

		private HttpProxyInvocationHandler(SpringProxyConfig config) {
			this.config = config;
		}

		@Override
		public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
			if (method.getDeclaringClass() == Object.class) {
				return method.invoke(this, args);
			}
			Object request = args[0];
			Object response = args[1];
			handle(request, response);
			return null;
		}

		private void handle(Object request, Object response) throws IOException {
			try {
				String method = invokeString(request, "getMethod");
				String relativePath = resolveRelativePath(request);
				String queryString = invokeNullableString(request, "getQueryString");
				Map<String, List<String>> headers = collectRequestHeaders(request);
				byte[] requestBody = ConsoleForwarder.readAll((InputStream) request.getClass()
						.getMethod("getInputStream").invoke(request));
				ConsoleForwarder.Result result = ConsoleForwarder.forward(config, method, relativePath, queryString,
						headers, requestBody);
				setStatus(response, result.getStatus());
				for (Map.Entry<String, List<String>> entry : result.getHeaders().entrySet()) {
					for (String value : entry.getValue()) {
						addHeader(response, entry.getKey(), value);
					}
				}
				writeResponseBody(response, result.getBody());
			} catch (Exception e) {
				sendError(response, 502, "Arthas proxy failed: " + e.getMessage());
			}
		}

		/** 去掉 contextPath 和路由前缀，剩下的路径交给 Arthas HTTP 控制台。 */
		private String resolveRelativePath(Object request) throws Exception {
			String requestUri = invokeString(request, "getRequestURI");
			String contextPath = invokeNullableString(request, "getContextPath");
			String path = requestUri;
			if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
				path = path.substring(contextPath.length());
			}
			String routePrefix = config.getRoutePrefix();
			return path.startsWith(routePrefix) ? path.substring(routePrefix.length()) : path;
		}

		private Map<String, List<String>> collectRequestHeaders(Object request) throws Exception {
			Map<String, List<String>> headers = new LinkedHashMap<String, List<String>>();
			Object headerNames = request.getClass().getMethod("getHeaderNames").invoke(request);
			if (!(headerNames instanceof Enumeration)) {
				return headers;
			}
			Enumeration<?> enumeration = (Enumeration<?>) headerNames;
			while (enumeration.hasMoreElements()) {
				String headerName = String.valueOf(enumeration.nextElement());
				Object values = request.getClass().getMethod("getHeaders", String.class).invoke(request, headerName);
				if (!(values instanceof Enumeration)) {
					continue;
				}
				List<String> collected = new ArrayList<String>();
				Enumeration<?> valueEnumeration = (Enumeration<?>) values;
				while (valueEnumeration.hasMoreElements()) {
					collected.add(String.valueOf(valueEnumeration.nextElement()));
				}
				headers.put(headerName, collected);
			}
			return headers;
		}

		private void setStatus(Object response, int statusCode) throws Exception {
			response.getClass().getMethod("setStatus", int.class).invoke(response, Integer.valueOf(statusCode));
		}

		private void addHeader(Object response, String name, String value) throws Exception {
			response.getClass().getMethod("addHeader", String.class, String.class).invoke(response, name, value);
		}

		private void writeResponseBody(Object response, byte[] body) throws Exception {
			if (body == null || body.length == 0) {
				return;
			}
			response.getClass().getMethod("setContentLength", int.class).invoke(response, Integer.valueOf(body.length));
			OutputStream outputStream = (OutputStream) response.getClass().getMethod("getOutputStream").invoke(response);
			outputStream.write(body);
			outputStream.flush();
		}

		private void sendError(Object response, int statusCode, String message) throws IOException {
			try {
				response.getClass().getMethod("sendError", int.class, String.class).invoke(response,
						Integer.valueOf(statusCode), message);
			} catch (Exception ex) {
				throw new IOException(message, ex);
			}
		}

		private String invokeString(Object target, String methodName) throws Exception {
			Object value = target.getClass().getMethod(methodName).invoke(target);
			return value == null ? null : String.valueOf(value);
		}

		private String invokeNullableString(Object target, String methodName) throws Exception {
			Object value = target.getClass().getMethod(methodName).invoke(target);
			return value == null ? null : String.valueOf(value);
		}
	}
}
