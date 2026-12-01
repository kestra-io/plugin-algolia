package io.kestra.plugin.algolia;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.event.Level;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.executions.LogEntry;
import io.kestra.core.models.property.Property;
import io.kestra.core.queues.QueueFactoryInterface;
import io.kestra.core.queues.QueueInterface;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.TestsUtils;

import jakarta.inject.Inject;
import jakarta.inject.Named;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

@KestraTest
class ProxyTest {
    private static final String USER = "proxy-user";
    private static final String PASSWORD = "proxy-pass";
    private static final String APP_ID = "TESTAPPID";

    @Inject
    private RunContextFactory runContextFactory;

    @Inject
    @Named(QueueFactoryInterface.WORKERTASKLOG_NAMED)
    private QueueInterface<LogEntry> logQueue;

    private ServerSocket server;
    private final List<Seen> seen = new CopyOnWriteArrayList<>();

    private record Seen(String requestLine, String proxyAuthorization) {
        String target() {
            return requestLine.split(" ")[1];
        }
    }

    @BeforeEach
    void startProxy() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        var thread = new Thread(() ->
        {
            while (!server.isClosed()) {
                try {
                    var socket = server.accept();
                    handle(socket);
                } catch (IOException e) {
                    return;
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    @AfterEach
    void stopProxy() throws IOException {
        server.close();
    }

    private void handle(Socket socket) {
        try (socket) {
            socket.setSoTimeout(5000);
            var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
            var requestLine = reader.readLine();
            String auth = null;
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                if (line.toLowerCase().startsWith("proxy-authorization:")) {
                    auth = line.substring(line.indexOf(':') + 1).trim();
                }
            }
            if (requestLine == null) {
                return;
            }
            seen.add(new Seen(requestLine, auth));

            if (!expectedHeader().equals(auth)) {
                var response = "HTTP/1.1 407 Proxy Authentication Required\r\n"
                    + "Proxy-Authenticate: Basic realm=\"test\"\r\n"
                    + "Content-Length: 0\r\n"
                    + "Connection: close\r\n\r\n";
                socket.getOutputStream().write(response.getBytes(StandardCharsets.ISO_8859_1));
                socket.getOutputStream().flush();
            }
        } catch (IOException ignored) {
            // client went away
        }
    }

    private static String expectedHeader() {
        return "Basic " + Base64.getEncoder().encodeToString((USER + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
    }

    private Search search(ProxyConfiguration proxy) {
        return Search.builder()
            .id("search-" + UUID.randomUUID())
            .type(Search.class.getName())
            .applicationId(Property.ofValue(APP_ID))
            .apiKey(Property.ofValue("fake-key"))
            .indexName(Property.ofValue("products"))
            .proxy(proxy)
            .build();
    }

    private ProxyConfiguration httpProxy(String password) {
        return ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(server.getLocalPort()))
            .username(Property.ofValue(USER))
            .password(Property.ofValue(password))
            .build();
    }

    private static boolean isAlgoliaHost(String target) {
        var host = target.split(":")[0].toLowerCase();
        return host.startsWith(APP_ID.toLowerCase()) && (host.endsWith(".algolia.net") || host.endsWith(".algolianet.com"));
    }

    @Test
    void shouldSendBasicCredentialsOnConnect() {
        var task = search(httpProxy(PASSWORD));

        // the proxy drops the tunnel once authenticated, so the search itself fails
        assertTimeoutPreemptively(Duration.ofSeconds(50), () -> assertThrows(Exception.class, () -> task.run(runContextFactory.of(Map.of()))));

        assertThat(seen, not(empty()));
        assertThat(seen.stream().allMatch(s -> s.requestLine().startsWith("CONNECT ")), is(true));
        assertThat(seen.stream().allMatch(s -> isAlgoliaHost(s.target())), is(true));
        assertThat(seen.stream().anyMatch(s -> expectedHeader().equals(s.proxyAuthorization())), is(true));
    }

    @Test
    void shouldGiveUpOnWrongCredentials() {
        var task = search(httpProxy("wrong"));

        var thrown = assertTimeoutPreemptively(Duration.ofSeconds(50), () -> assertThrows(Exception.class, () -> task.run(runContextFactory.of(Map.of()))));

        assertThat(seen, not(empty()));
        assertThat(seen.stream().noneMatch(s -> expectedHeader().equals(s.proxyAuthorization())), is(true));
        var perHost = seen.stream().collect(Collectors.groupingBy(Seen::target, Collectors.counting()));
        assertThat(perHost.values().stream().allMatch(c -> c <= 2), is(true));
        assertThat(causeMessages(thrown), hasItem(containsString("check proxy.username and proxy.password")));
    }

    private static List<String> causeMessages(Throwable t) {
        var messages = new java.util.ArrayList<String>();
        for (var c = t; c != null; c = c.getCause()) {
            messages.add(String.valueOf(c.getMessage()));
        }
        return messages;
    }

    @Test
    void shouldRenderCredentialsFromExpressions() {
        var proxy = ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(server.getLocalPort()))
            .username(Property.ofExpression("{{ vars.user }}"))
            .password(Property.ofExpression("{{ vars.pass | upper | lower }}"))
            .build();
        var task = search(proxy);

        assertTimeoutPreemptively(Duration.ofSeconds(50), () -> assertThrows(Exception.class, () -> task.run(runContextFactory.of(Map.of("vars", Map.of("user", USER, "pass", PASSWORD))))));

        assertThat(seen.stream().anyMatch(s -> expectedHeader().equals(s.proxyAuthorization())), is(true));
    }

    @Test
    void shouldWarnWithoutLeakingPasswordForSocksCredentials() throws Exception {
        var logs = new CopyOnWriteArrayList<LogEntry>();
        TestsUtils.receive(logQueue, l -> logs.add(l.getLeft()));

        int closedPort;
        try (var s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = s.getLocalPort();
        }
        var proxy = ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.SOCKS))
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(closedPort))
            .username(Property.ofValue(USER))
            .password(Property.ofValue(PASSWORD))
            .build();
        var task = search(proxy);
        RunContext runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        assertTimeoutPreemptively(Duration.ofSeconds(50), () -> assertThrows(Exception.class, () -> task.run(runContext)));

        var deadline = System.currentTimeMillis() + 5000;
        while (logs.stream().noneMatch(l -> l.getLevel() == Level.WARN) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertThat(logs.stream().anyMatch(l -> l.getLevel() == Level.WARN && l.getMessage().contains("Proxy authentication is only supported for HTTP")), is(true));
        assertThat(logs.stream().noneMatch(l -> l.getMessage().contains(PASSWORD)), is(true));
    }

    @Test
    void shouldRejectDirectTypeWithAddress() {
        var proxy = ProxyConfiguration.builder()
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(3128))
            .build();

        var e = assertThrows(IllegalArgumentException.class, () -> search(proxy).run(runContextFactory.of(Map.of())));

        assertThat(e.getMessage(), containsString("type: HTTP"));
        assertThat(seen, empty());
    }

    @Test
    void shouldRejectMissingPort() {
        var proxy = ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("127.0.0.1"))
            .build();

        var e = assertThrows(IllegalArgumentException.class, () -> search(proxy).run(runContextFactory.of(Map.of())));

        assertThat(e.getMessage(), containsString("proxy.port"));
    }
}
