package io.github.ly1806620741.arthas.plugin;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.taobao.arthas.core.shell.command.CommandProcess;
import com.taobao.arthas.core.shell.session.Session;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.instrument.Instrumentation;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * {@code mock --serve} / {@code --serve-off} 的回归测试：入口注入、转发、加密、幂等、撤销、控制台未开时的报错。
 */
@SpringBootTest(classes = MockCommandServeTest.TestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class MockCommandServeTest {

    private static final String AES = "AES/CBC/PKCS5Padding";

    private static HttpServer targetServer;
    private static int targetPort;

    private static Instrumentation instrumentation;

    @LocalServerPort
    private int appPort;

    @Autowired
    private org.springframework.context.ApplicationContext applicationContext;

    @BeforeAll
    static void startTargetServer() throws Exception {
        instrumentation = ByteBuddyAgent.install();
        targetServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        targetServer.createContext("/", new EchoHandler());
        targetServer.start();
        targetPort = targetServer.getAddress().getPort();
    }

    @AfterAll
    static void stopTargetServer() {
        ConsoleRoutes.removeAllQuietly();
        if (targetServer != null) {
            targetServer.stop(0);
        }
    }

    @Test
    @DisplayName("mock --serve 注入入口后可以真实转发到目标端口")
    void serveShouldInjectRouteAndForwardTraffic() throws Exception {
        CommandProcess process = serveCommand("/arthas/serve/**", false, null);

        Mockito.verify(process).end(Mockito.eq(0), Mockito.contains("Console route ready: /arthas/serve/**"));
        HttpURLConnection connection = open("/arthas/serve/api/test?foo=bar");
        Assertions.assertEquals(HttpStatus.OK.value(), connection.getResponseCode());
        String body = new String(readAllBytes(connection.getInputStream()), StandardCharsets.UTF_8);
        Assertions.assertTrue(body.contains("GET /api/test?foo=bar"), body);

        ConsoleRoutes.removeAll();
    }

    @Test
    @DisplayName("mock --serve --encrypt 走 AES 转发，密钥用 --encrypt-secret 指定")
    void serveShouldSupportEncryptedPayload() throws Exception {
        CommandProcess process = serveCommand("/arthas/enc/**", true, "arthas:0123456789abcdef");

        Mockito.verify(process).end(Mockito.eq(0), Mockito.contains("Console route ready: /arthas/enc/**"));
        HttpURLConnection connection = open("/arthas/enc/echo");
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        try (OutputStream outputStream = connection.getOutputStream()) {
            outputStream.write(encrypt("payload".getBytes(StandardCharsets.UTF_8), "arthas", "0123456789abcdef"));
        }
        Assertions.assertEquals(HttpStatus.OK.value(), connection.getResponseCode());
        Assertions.assertEquals(AES, connection.getHeaderField("X-Arthas-Proxy-Encrypted"));
        byte[] plain = decrypt(readAllBytes(connection.getInputStream()), "arthas", "0123456789abcdef");
        Assertions.assertTrue(new String(plain, StandardCharsets.UTF_8).contains("POST /echo payload"));

        ConsoleRoutes.removeAll();
    }

    @Test
    @DisplayName("同一路由重复 --serve 不会重复注入")
    void repeatedServeShouldBeIdempotent() throws Exception {
        serveCommand("/arthas/idem/**", false, null);
        Assertions.assertEquals(1, ConsoleRoutes.describe().size());

        CommandProcess second = serveCommand("/arthas/idem/**", false, null);
        Mockito.verify(second).end(Mockito.eq(0), Mockito.contains("already served"));
        Assertions.assertEquals(1, ConsoleRoutes.describe().size());

        HttpURLConnection connection = open("/arthas/idem/api/again");
        Assertions.assertEquals(HttpStatus.OK.value(), connection.getResponseCode());

        ConsoleRoutes.removeAll();
    }

    @Test
    @DisplayName("mock --list 会列出已注入的入口，并标注 spring-mvc/webflux")
    void listShouldShowProxyRoutes() throws Exception {
        serveCommand("/arthas/listed/**", false, null);

        MockCommand listCommand = new MockCommand();
        listCommand.setList(true);
        CommandProcess process = mockProcess();
        listCommand.process(process);

        org.mockito.ArgumentCaptor<String> captor = org.mockito.ArgumentCaptor.forClass(String.class);
        Mockito.verify(process).end(Mockito.eq(0), captor.capture());
        String listed = captor.getValue();
        Assertions.assertTrue(listed.contains("Proxy routes:"), listed);
        Assertions.assertTrue(listed.contains("/arthas/listed/** -> 127.0.0.1:" + targetPort), listed);
        Assertions.assertTrue(listed.contains("spring-mvc"), listed);

        ConsoleRoutes.removeAll();
    }

    @Test
    @DisplayName("mock --serve-off 一把撤销所有入口，之后请求 404")
    void serveOffShouldRemoveAllRoutes() throws Exception {
        serveCommand("/arthas/off/**", false, null);
        Assertions.assertEquals(HttpStatus.OK.value(), open("/arthas/off/api/x").getResponseCode());

        MockCommand off = new MockCommand();
        off.setServeOff(true);
        CommandProcess offProcess = mockProcess();
        off.process(offProcess);
        Mockito.verify(offProcess).end(Mockito.eq(0), Mockito.contains("Removed 1 console route(s)."));

        Assertions.assertTrue(ConsoleRoutes.describe().isEmpty(), ConsoleRoutes.describe().toString());
        Assertions.assertEquals(HttpStatus.NOT_FOUND.value(), open("/arthas/off/api/x").getResponseCode());
    }

    @Test
    @DisplayName("--serve-off 之后重新 --serve，入口可以再次工作")
    void reServeAfterOffShouldWork() throws Exception {
        serveCommand("/arthas/again/**", false, null);
        Assertions.assertEquals(HttpStatus.OK.value(), open("/arthas/again/api/x").getResponseCode());

        MockCommand off = new MockCommand();
        off.setServeOff(true);
        off.process(mockProcess());
        Assertions.assertEquals(HttpStatus.NOT_FOUND.value(), open("/arthas/again/api/x").getResponseCode());

        serveCommand("/arthas/again/**", false, null);
        Assertions.assertEquals(HttpStatus.OK.value(), open("/arthas/again/api/x").getResponseCode());

        ConsoleRoutes.removeAll();
    }

    @Test
    @DisplayName("控制台没开且没给 --serve-target 时直接报错，不注入必然 502 的路由")
    void serveShouldFailFastWhenConsoleIsOff() {
        MockCommand command = new MockCommand();
        command.setServe(true);
        command.setServeRoute("/arthas/noop/**");
        CommandProcess process = mockProcess();

        command.process(process);

        Mockito.verify(process).end(Mockito.eq(-1), Mockito.contains("Arthas HTTP console is off"));
        Assertions.assertTrue(ConsoleRoutes.describe().isEmpty(), ConsoleRoutes.describe().toString());
    }

    @Test
    @DisplayName("--encrypt 不配 --serve 时给出明确错误")
    void encryptWithoutServeShouldFail() {
        MockCommand command = new MockCommand();
        command.setEncrypt(true);
        CommandProcess process = mockProcess();

        command.process(process);

        Mockito.verify(process).end(Mockito.eq(-1), Mockito.contains("need --serve"));
    }

    private CommandProcess serveCommand(String route, boolean encrypt, String secret) {
        MockCommand command = new MockCommand();
        command.setServe(true);
        command.setServeRoute(route);
        command.setServeTarget("127.0.0.1:" + targetPort);
        if (encrypt) {
            command.setEncrypt(true);
        }
        if (secret != null) {
            command.setEncryptSecret(secret);
        }
        CommandProcess process = mockProcess();
        command.process(process);
        return process;
    }

    private CommandProcess mockProcess() {
        CommandProcess process = Mockito.mock(CommandProcess.class);
        Session session = Mockito.mock(Session.class);
        Mockito.doReturn(session).when(process).session();
        Mockito.doReturn(true).when(session).tryLock();
        Mockito.doReturn(instrumentation).when(session).getInstrumentation();
        return process;
    }

    private HttpURLConnection open(String path) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL("http://127.0.0.1:" + appPort + path)
                .openConnection();
        connection.setRequestMethod("GET");
        return connection;
    }

    private static byte[] encrypt(byte[] body, String key, String iv) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance(AES);
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(normalize(key), "AES"),
                new IvParameterSpec(normalize(iv)));
        return Base64.getEncoder().encode(cipher.doFinal(body));
    }

    private static byte[] decrypt(byte[] body, String key, String iv) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance(AES);
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(normalize(key), "AES"),
                new IvParameterSpec(normalize(iv)));
        return cipher.doFinal(Base64.getDecoder().decode(new String(body, StandardCharsets.UTF_8).trim()));
    }

    private static byte[] normalize(String value) {
        return Arrays.copyOf(value.getBytes(StandardCharsets.UTF_8), 16);
    }

    private static byte[] readAllBytes(InputStream inputStream) throws IOException {
        try (InputStream in = inputStream; ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) != -1) {
                outputStream.write(buffer, 0, read);
            }
            return outputStream.toByteArray();
        }
    }

    @SpringBootApplication
    static class TestApplication {
    }

    static class EchoHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String body = new String(readAllBytes(exchange.getRequestBody()), StandardCharsets.UTF_8);
            String query = exchange.getRequestURI().getRawQuery();
            String payload = exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath()
                    + (query == null ? "" : "?" + query)
                    + (body.isEmpty() ? "" : " " + body);
            byte[] response = payload.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (OutputStream outputStream = exchange.getResponseBody()) {
                outputStream.write(response);
            }
        }
    }
}
