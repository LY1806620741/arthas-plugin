package io.github.ly1806620741.arthas.plugin;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 把一次请求转发到 Arthas HTTP 控制台，并把结果原样带回。
 *
 * <p>Servlet（Spring MVC）和 Reactive（WebFlux）两条链路共用这一份转发与加解密逻辑，
 * 差别只在"怎么读请求、怎么写响应"。</p>
 */
final class ConsoleForwarder {

	static final String AES = "AES/CBC/PKCS5Padding";
	static final String ENCRYPTION_HEADER = "X-Arthas-Proxy-Encrypted";

	private static final List<String> HOP_BY_HOP_HEADERS = Arrays.asList(
			"connection", "content-length", "host", "transfer-encoding");

	private ConsoleForwarder() {
	}

	/** 一次转发的结果：状态码、响应头、响应体，以及响应体是否已经加密成 Base64 密文。 */
	static final class Result {
		private final int status;
		private final Map<String, List<String>> headers;
		private final byte[] body;
		private final boolean encryptedBody;

		Result(int status, Map<String, List<String>> headers, byte[] body, boolean encryptedBody) {
			this.status = status;
			this.headers = headers;
			this.body = body;
			this.encryptedBody = encryptedBody;
		}

		int getStatus() {
			return status;
		}

		Map<String, List<String>> getHeaders() {
			return headers;
		}

		byte[] getBody() {
			return body;
		}

		boolean isEncryptedBody() {
			return encryptedBody;
		}
	}

	/**
	 * 转发一次请求。
	 *
	 * @param relativePath 路由前缀之后的部分，例如请求 /arthas/api 命中 /arthas/** 时这里是 /api
	 */
	static Result forward(SpringHttpProxyInstaller.SpringProxyConfig config, String method, String relativePath,
			String queryString, Map<String, List<String>> requestHeaders, byte[] requestBody) throws Exception {
		HttpURLConnection connection = null;
		try {
			connection = (HttpURLConnection) new URL(buildTargetUrl(config, relativePath, queryString))
					.openConnection();
			connection.setInstanceFollowRedirects(false);
			connection.setRequestMethod(method);
			copyRequestHeaders(connection, requestHeaders);
			byte[] body = requestBody == null ? new byte[0] : requestBody;
			if (config.isEncrypt() && body.length > 0) {
				body = decryptPayload(body, config);
			}
			if (shouldWriteBody(method, body)) {
				connection.setDoOutput(true);
				connection.setRequestProperty("Content-Length", Integer.toString(body.length));
				try (OutputStream outputStream = connection.getOutputStream()) {
					outputStream.write(body);
				}
			}
			int status = connection.getResponseCode();
			Map<String, List<String>> headers = new LinkedHashMap<String, List<String>>();
			for (Map.Entry<String, List<String>> entry : connection.getHeaderFields().entrySet()) {
				if (entry.getKey() == null || shouldSkipHeader(entry.getKey())) {
					continue;
				}
				headers.put(entry.getKey(), new ArrayList<String>(entry.getValue()));
			}
			byte[] responseBody = readConnectionBody(connection);
			boolean encrypted = false;
			if (config.isEncrypt() && responseBody.length > 0) {
				responseBody = encryptPayload(responseBody, config);
				encrypted = true;
				headers.put(ENCRYPTION_HEADER, new ArrayList<String>(Arrays.asList(AES)));
				headers.put("Content-Type", new ArrayList<String>(Arrays.asList("text/plain;charset=UTF-8")));
			}
			return new Result(status, headers, responseBody, encrypted);
		} finally {
			if (connection != null) {
				connection.disconnect();
			}
		}
	}

	private static String buildTargetUrl(SpringHttpProxyInstaller.SpringProxyConfig config, String relativePath,
			String queryString) {
		String forwardedPath = relativePath == null || relativePath.isEmpty() ? "/" : relativePath;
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

	private static void copyRequestHeaders(HttpURLConnection connection, Map<String, List<String>> requestHeaders) {
		if (requestHeaders == null) {
			return;
		}
		for (Map.Entry<String, List<String>> entry : requestHeaders.entrySet()) {
			String name = entry.getKey();
			if (name == null || shouldSkipHeader(name) || ENCRYPTION_HEADER.equalsIgnoreCase(name)) {
				continue;
			}
			for (String value : entry.getValue()) {
				connection.addRequestProperty(name, value);
			}
		}
	}

	private static byte[] readConnectionBody(HttpURLConnection connection) throws IOException {
		InputStream inputStream = connection.getResponseCode() >= 400 ? connection.getErrorStream()
				: connection.getInputStream();
		if (inputStream == null) {
			return new byte[0];
		}
		String contentEncoding = connection.getContentEncoding();
		if (contentEncoding != null && contentEncoding.toLowerCase(Locale.ROOT).contains("gzip")) {
			return readAll(new GZIPInputStream(inputStream));
		}
		return readAll(inputStream);
	}

	static byte[] encryptPayload(byte[] body, SpringHttpProxyInstaller.SpringProxyConfig config)
			throws GeneralSecurityException {
		Cipher cipher = Cipher.getInstance(AES);
		cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(normalizeKey(config.getEncryptKey()), "AES"),
				new IvParameterSpec(normalizeKey(config.getEncryptIv())));
		return Base64.getEncoder().encode(cipher.doFinal(body));
	}

	static byte[] decryptPayload(byte[] body, SpringHttpProxyInstaller.SpringProxyConfig config)
			throws GeneralSecurityException {
		Cipher cipher = Cipher.getInstance(AES);
		cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(normalizeKey(config.getEncryptKey()), "AES"),
				new IvParameterSpec(normalizeKey(config.getEncryptIv())));
		return cipher.doFinal(Base64.getDecoder().decode(new String(body, StandardCharsets.UTF_8).trim()));
	}

	private static boolean shouldWriteBody(String method, byte[] body) {
		return body != null && body.length > 0 && !"GET".equalsIgnoreCase(method)
				&& !"HEAD".equalsIgnoreCase(method);
	}

	private static boolean shouldSkipHeader(String headerName) {
		return HOP_BY_HOP_HEADERS.contains(headerName.toLowerCase(Locale.ROOT));
	}

	private static byte[] normalizeKey(String value) {
		return Arrays.copyOf(value.getBytes(StandardCharsets.UTF_8), 16);
	}

	static byte[] readAll(InputStream inputStream) throws IOException {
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
