package io.github.ly1806620741.arthas.plugin;

import java.io.ByteArrayOutputStream;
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
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

final class SpringHttpProxyInstaller {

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
	private static final String AES = "AES/CBC/PKCS5Padding";
	private static final String ENCRYPTION_HEADER = "X-Arthas-Proxy-Encrypted";
	private static final List<String> HOP_BY_HOP_HEADERS = Arrays.asList(
			"connection", "content-length", "host", "transfer-encoding");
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
		private int installed;
		private final List<String> conflicts = new ArrayList<String>();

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

	/**
	 * 列出当前 JVM 里由本插件注入、且仍然有效的路由。
	 */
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
	 * 撤销指定路由（默认 /arthas/**）。
	 */
	static int remove(String routePattern) {
		String pattern = SpringProxyConfig.normalizeRoute(routePattern);
		int removed = 0;
		for (Map.Entry<String, RouteRegistration> entry : new ArrayList<Map.Entry<String, RouteRegistration>>(
				ROUTES.entrySet())) {
			RouteRegistration registration = entry.getValue();
			if (!pattern.equals(registration.getRoutePattern())) {
				continue;
			}
			if (registration.unregister()) {
				removed++;
			}
			ROUTES.remove(entry.getKey(), registration);
		}
		return removed;
	}

	/**
	 * 撤销本插件注入的全部路由。
	 */
	static int removeAll() {
		int removed = 0;
		for (Map.Entry<String, RouteRegistration> entry : new ArrayList<Map.Entry<String, RouteRegistration>>(
				ROUTES.entrySet())) {
			RouteRegistration registration = entry.getValue();
			if (registration.unregister()) {
				removed++;
			}
			ROUTES.remove(entry.getKey(), registration);
		}
		return removed;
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
		ClassLoader classLoader = resolveClassLoader(applicationContext.getClass().getClassLoader());
		Class<?> requestHandlerClass = Class.forName(HTTP_REQUEST_HANDLER_CLASS, false, classLoader);
		Method handleRequestMethod = requestHandlerClass.getMethod("handleRequest",
				requestHandlerClass.getMethods()[0].getParameterTypes());
		Object handler = Proxy.newProxyInstance(classLoader, new Class<?>[] { requestHandlerClass },
				new HttpProxyInvocationHandler(config));
		Object mappingInfo = buildRequestMappingInfo(handlerMapping, classLoader, config.getRoutePattern());

		String registrationKey = Integer.toHexString(System.identityHashCode(applicationContext)) + "@"
				+ config.getRoutePattern();
		RouteRegistration previous = ROUTES.remove(registrationKey);
		if (previous != null) {
			previous.unregister();
		}

		String conflictingPattern = findConflictingPattern(handlerMapping, config.getRoutePattern());
		if (conflictingPattern != null) {
			throw new RouteConflictException("Route " + config.getRoutePattern()
					+ " conflicts with an existing Spring MVC mapping (" + conflictingPattern + "). "
					+ "Choose another --route, or remove the application mapping first.");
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
						+ "Choose another --route, or remove the application mapping first.");
			}
			throw e;
		}
		ROUTES.put(registrationKey, new RouteRegistration(handlerMapping, mappingInfo, config));
	}

	/**
	 * 检查应用自身是否已经占用了同一个路径模式。
	 * <p>Spring 的 {@code registerMapping} 对完全相同的模式不会报错（两个 mapping 共存、按具体度择优），
	 * 所以这里自己比对一遍，避免"注入成功但请求被应用原有 handler 抢走"的静默失败。
	 */
	private static String findConflictingPattern(Object handlerMapping, String routePattern) throws Exception {
		Method getHandlerMethods = handlerMapping.getClass().getMethod("getHandlerMethods");
		Object handlerMethods = getHandlerMethods.invoke(handlerMapping);
		if (!(handlerMethods instanceof Map)) {
			return null;
		}
		String plainPattern = routePattern.endsWith("/**")
				? routePattern.substring(0, routePattern.length() - 3)
				: routePattern;
		for (Object mappingInfo : ((Map<?, ?>) handlerMethods).keySet()) {
			for (String existing : extractPatterns(mappingInfo)) {
				if (existing.equals(routePattern) || existing.equals(plainPattern)) {
					return existing;
				}
			}
		}
		return null;
	}

	private static Set<String> extractPatterns(Object mappingInfo) {
		Set<String> patterns = new LinkedHashSet<String>();
		collectPatterns(patterns, mappingInfo, "getPatternsCondition", "getPatterns");
		collectPatterns(patterns, mappingInfo, "getPathPatternsCondition", "getPatternValues");
		return patterns;
	}

	private static void collectPatterns(Set<String> patterns, Object mappingInfo, String conditionGetter,
			String valuesGetter) {
		try {
			Object condition = mappingInfo.getClass().getMethod(conditionGetter).invoke(mappingInfo);
			if (condition == null) {
				return;
			}
			Object values = condition.getClass().getMethod(valuesGetter).invoke(condition);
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

		private String getRoutePattern() {
			return config.getRoutePattern();
		}

		private String describe() {
			return config.getRoutePattern() + " -> " + config.getTargetHost() + ":" + config.getTargetPort()
					+ (config.isEncrypt() ? " (AES)" : " (plain)");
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
			HttpURLConnection connection = null;
			try {
				connection = (HttpURLConnection) new URL(buildTargetUrl(request)).openConnection();
				connection.setInstanceFollowRedirects(false);
				String requestMethod = invokeString(request, "getMethod");
				connection.setRequestMethod(requestMethod);
				copyRequestHeaders(request, connection);
				byte[] requestBody = readAllBytes((InputStream) request.getClass().getMethod("getInputStream")
						.invoke(request));
				if (config.isEncrypt() && requestBody.length > 0) {
					requestBody = decryptPayload(requestBody, config);
				}
				if (shouldWriteBody(requestMethod, requestBody)) {
					connection.setDoOutput(true);
					connection.setRequestProperty("Content-Length", Integer.toString(requestBody.length));
					try (OutputStream outputStream = connection.getOutputStream()) {
						outputStream.write(requestBody);
					}
				}
				setStatus(response, connection.getResponseCode());
				copyResponseHeaders(connection, response);
				byte[] responseBody = readConnectionBody(connection);
				if (config.isEncrypt() && responseBody.length > 0) {
					responseBody = encryptPayload(responseBody, config);
					setHeader(response, ENCRYPTION_HEADER, AES);
					setHeader(response, "Content-Type", "text/plain;charset=UTF-8");
				}
				writeResponseBody(response, responseBody);
			} catch (Exception e) {
				sendError(response, 502, "Arthas proxy failed: " + e.getMessage());
			} finally {
				if (connection != null) {
					connection.disconnect();
				}
			}
		}

		private String buildTargetUrl(Object request) throws Exception {
			String requestUri = invokeString(request, "getRequestURI");
			String contextPath = invokeNullableString(request, "getContextPath");
			String queryString = invokeNullableString(request, "getQueryString");
			String path = requestUri;
			if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
				path = path.substring(contextPath.length());
			}
			String routePrefix = config.getRoutePrefix();
			String forwardedPath = path.startsWith(routePrefix) ? path.substring(routePrefix.length()) : path;
			if (forwardedPath.isEmpty()) {
				forwardedPath = "/";
			}
			StringBuilder builder = new StringBuilder("http://")
					.append(config.getTargetHost())
					.append(':')
					.append(config.getTargetPort());
			if (!forwardedPath.startsWith("/")) {
				builder.append('/');
			}
			builder.append(forwardedPath);
			if (queryString != null && !queryString.isEmpty()) {
				builder.append('?').append(queryString);
			}
			return builder.toString();
		}

		private void copyRequestHeaders(Object request, HttpURLConnection connection) throws Exception {
			Object headerNames = request.getClass().getMethod("getHeaderNames").invoke(request);
			if (!(headerNames instanceof java.util.Enumeration)) {
				return;
			}
			java.util.Enumeration<?> enumeration = (java.util.Enumeration<?>) headerNames;
			while (enumeration.hasMoreElements()) {
				String headerName = String.valueOf(enumeration.nextElement());
				if (shouldSkipHeader(headerName) || ENCRYPTION_HEADER.equalsIgnoreCase(headerName)) {
					continue;
				}
				Object headers = request.getClass().getMethod("getHeaders", String.class).invoke(request, headerName);
				if (!(headers instanceof java.util.Enumeration)) {
					continue;
				}
				java.util.Enumeration<?> values = (java.util.Enumeration<?>) headers;
				while (values.hasMoreElements()) {
					connection.addRequestProperty(headerName, String.valueOf(values.nextElement()));
				}
			}
		}

		private void copyResponseHeaders(HttpURLConnection connection, Object response) throws Exception {
			for (Map.Entry<String, List<String>> entry : connection.getHeaderFields().entrySet()) {
				if (entry.getKey() == null || shouldSkipHeader(entry.getKey())) {
					continue;
				}
				for (String value : entry.getValue()) {
					addHeader(response, entry.getKey(), value);
				}
			}
		}

		private byte[] readConnectionBody(HttpURLConnection connection) throws IOException {
			InputStream inputStream = connection.getResponseCode() >= 400 ? connection.getErrorStream()
					: connection.getInputStream();
			if (inputStream == null) {
				return new byte[0];
			}
			String contentEncoding = connection.getContentEncoding();
			if (contentEncoding != null && contentEncoding.toLowerCase().contains("gzip")) {
				return readAllBytes(new GZIPInputStream(inputStream));
			}
			return readAllBytes(inputStream);
		}

		private void setStatus(Object response, int statusCode) throws Exception {
			response.getClass().getMethod("setStatus", int.class).invoke(response, Integer.valueOf(statusCode));
		}

		private void setHeader(Object response, String name, String value) throws Exception {
			response.getClass().getMethod("setHeader", String.class, String.class).invoke(response, name, value);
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

		private byte[] encryptPayload(byte[] body, SpringProxyConfig config) throws GeneralSecurityException {
			Cipher cipher = Cipher.getInstance(AES);
			cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(normalizeKey(config.getEncryptKey()), "AES"),
					new IvParameterSpec(normalizeKey(config.getEncryptIv())));
			return Base64.getEncoder().encode(cipher.doFinal(body));
		}

		private byte[] decryptPayload(byte[] body, SpringProxyConfig config) throws GeneralSecurityException {
			Cipher cipher = Cipher.getInstance(AES);
			cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(normalizeKey(config.getEncryptKey()), "AES"),
					new IvParameterSpec(normalizeKey(config.getEncryptIv())));
			return cipher.doFinal(Base64.getDecoder().decode(new String(body, StandardCharsets.UTF_8).trim()));
		}

		private boolean shouldWriteBody(String method, byte[] body) {
			return body != null && body.length > 0 && !"GET".equalsIgnoreCase(method)
					&& !"HEAD".equalsIgnoreCase(method);
		}

		private boolean shouldSkipHeader(String headerName) {
			return HOP_BY_HOP_HEADERS.contains(headerName.toLowerCase());
		}

		private byte[] normalizeKey(String value) {
			return Arrays.copyOf(value.getBytes(StandardCharsets.UTF_8), 16);
		}

		private String invokeString(Object target, String methodName) throws Exception {
			Object value = target.getClass().getMethod(methodName).invoke(target);
			return value == null ? null : String.valueOf(value);
		}

		private String invokeNullableString(Object target, String methodName) throws Exception {
			Object value = target.getClass().getMethod(methodName).invoke(target);
			return value == null ? null : String.valueOf(value);
		}

		private byte[] readAllBytes(InputStream inputStream) throws IOException {
			if (inputStream == null) {
				return new byte[0];
			}
			try (InputStream in = inputStream; ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
				byte[] buffer = new byte[4096];
				int read;
				while ((read = in.read(buffer)) != -1) {
					outputStream.write(buffer, 0, read);
				}
				return outputStream.toByteArray();
			}
		}
	}
}



