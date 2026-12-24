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
import org.springframework.boot.WebApplicationType;
import io.github.ly1806620741.arthas.plugin.wf.ReactiveTestApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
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

/**
 * WebFlux（Netty）栈上的 {@code mock --serve} 回归：注入、真实转发、冲突拒绝、撤销。
 */
class MockCommandServeWebFluxTest {

    private static HttpServer targetServer;
    private static int targetPort;
    private static Instrumentation instrumentation;

    private static ConfigurableApplicationContext appContext;
    private static int appPort;

    @BeforeAll
    static void startTargetServer() throws Exception {
        instrumentation = ByteBuddyAgent.install();
        // 插件测试 classpath 同时有 servlet 与 reactive 依赖，这里显式起一个纯 WebFlux 应用
        appContext = new SpringApplicationBuilder(ReactiveTestApplication.class)
                .web(WebApplicationType.REACTIVE)
                .run("--server.port=0");
        appPort = ((WebServerApplicationContext) appContext).getWebServer().getPort();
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
        if (appContext != null) {
            appContext.close();
        }
    }

    @Test
    @DisplayName("WebFlux 应用上 mock --serve 能注入入口并真实转发")
    void serveShouldWorkOnReactiveStack() throws Exception {
        CommandProcess process = serve("/wf-arthas/**");

        Mockito.verify(process).end(Mockito.eq(0), Mockito.contains("Console route ready: /wf-arthas/**"));
        String body = get("/wf-arthas/api/test?foo=bar");
        Assertions.assertTrue(body.contains("GET /api/test?foo=bar"), body);

        ConsoleRoutes.removeAll();
    }

    @Test
    @DisplayName("WebFlux 应用上 mock --list 标注 webflux，--serve-off 后 404")
    void listAndServeOffOnReactiveStack() throws Exception {
        serve("/wf-list/**");

        MockCommand listCommand = new MockCommand();
        listCommand.setList(true);
        CommandProcess listProcess = mockProcess();
        listCommand.process(listProcess);
        org.mockito.ArgumentCaptor<String> captor = org.mockito.ArgumentCaptor.forClass(String.class);
        Mockito.verify(listProcess).end(Mockito.eq(0), captor.capture());
        String listed = captor.getValue();
        Assertions.assertTrue(listed.contains("/wf-list/** -> 127.0.0.1:" + targetPort), listed);
        Assertions.assertTrue(listed.contains("webflux"), listed);

        MockCommand off = new MockCommand();
        off.setServeOff(true);
        CommandProcess offProcess = mockProcess();
        off.process(offProcess);
        Mockito.verify(offProcess).end(Mockito.eq(0), Mockito.contains("Removed 1 console route(s)."));
        Assertions.assertEquals(HttpStatus.NOT_FOUND.value(), status("/wf-list/api"));
    }

    @Test
    @DisplayName("WebFlux 应用上与应用已有 handler 冲突时拒绝注入")
    void conflictShouldBeRejectedOnReactiveStack() {
        MockCommand command = new MockCommand();
        command.setServe(true);
        command.setServeRoute("/wf/**");
        command.setServeTarget("127.0.0.1:" + targetPort);
        CommandProcess process = mockProcess();

        command.process(process);

        Mockito.verify(process).end(Mockito.eq(-1),
                Mockito.contains("conflicts with an existing WebFlux mapping"));
    }

    private CommandProcess serve(String route) {
        MockCommand command = new MockCommand();
        command.setServe(true);
        command.setServeRoute(route);
        command.setServeTarget("127.0.0.1:" + targetPort);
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

    private String get(String path) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL("http://127.0.0.1:" + appPort + path)
                .openConnection();
        connection.setConnectTimeout(3000);
        connection.setReadTimeout(8000);
        connection.setRequestMethod("GET");
        int status = connection.getResponseCode();
        InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
        return stream == null ? "<" + status + ">" : new String(readAllBytes(stream), StandardCharsets.UTF_8);
    }

    private int status(String path) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL("http://127.0.0.1:" + appPort + path)
                .openConnection();
        connection.setConnectTimeout(3000);
        connection.setReadTimeout(8000);
        connection.setRequestMethod("GET");
        return connection.getResponseCode();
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

    static class EchoHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String body = new String(readAllBytes(exchange.getRequestBody()), StandardCharsets.UTF_8);
            String query = exchange.getRequestURI().getRawQuery();
            String payload = exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath()
                    + (query == null ? "" : "?" + query) + (body.isEmpty() ? "" : " " + body);
            byte[] response = payload.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (OutputStream outputStream = exchange.getResponseBody()) {
                outputStream.write(response);
            }
        }
    }
}
