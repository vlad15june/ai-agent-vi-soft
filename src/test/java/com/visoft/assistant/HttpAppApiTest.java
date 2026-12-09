package com.visoft.assistant;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class HttpAppApiTest {
    private HttpServer server;
    private HttpAppApi api;
    private final AtomicReference<String> lastRequest = new AtomicReference<>();
    private volatile int status = 200;
    private volatile String responseBody = "{\"ok\":true}";

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            lastRequest.set(exchange.getRequestMethod() + " " + exchange.getRequestURI().getRawPath()
                + (exchange.getRequestURI().getRawQuery() == null ? "" : "?" + exchange.getRequestURI().getRawQuery())
                + " | " + exchange.getRequestHeaders().getFirst("Authorization")
                + " | " + body);
            byte[] out = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, out.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(out); }
        });
        server.start();
        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        api = new HttpAppApi(HttpClient.newHttpClient(), base, "user-token", Duration.ofSeconds(5));
    }

    @AfterEach
    void stop() { server.stop(0); }

    @Test
    void sendsUserTokenAndReturnsBody() {
        assertEquals("{\"ok\":true}", api.getUserContext());
        assertEquals("GET /api/assistant/me | Bearer user-token | ", lastRequest.get());
    }

    @Test
    void getItemBuildsPath() {
        api.getItem("defect", "D-1042");
        assertTrue(lastRequest.get().startsWith("GET /api/assistant/items/defect/D-1042 |"));
    }

    @Test
    void getItemRejectsBadInputWithoutCallingBackend() {
        assertThrows(IllegalArgumentException.class, () -> api.getItem("defect", "../admin"));
        assertThrows(IllegalArgumentException.class, () -> api.getItem("user", "1"));
        assertNull(lastRequest.get());
    }

    @Test
    void searchEncodesQueryAndCapsLimit() {
        api.searchMyItems("floor 3 & roof", Map.of("status", "open"), 500);
        assertTrue(lastRequest.get().startsWith(
            "GET /api/assistant/items?q=floor%203%20%26%20roof&status=open&limit=20 |"), lastRequest.get());
    }

    @Test
    void postsJsonBody() {
        api.searchKnowledgeBase("concrete cover", "standards");
        String req = lastRequest.get();
        assertTrue(req.startsWith("POST /api/assistant/knowledge/search |"));
        assertTrue(req.contains("\"query\":\"concrete cover\"") && req.contains("\"scope\":\"standards\""), req);
    }

    @Test
    void mapsForbiddenToSafeMessage() {
        status = 403;
        responseBody = "{\"internal\":\"stack trace with secrets\"}";
        HttpAppApi.AppApiException e = assertThrows(HttpAppApi.AppApiException.class, api::getUserContext);
        assertEquals("This user does not have permission to see this.", e.getMessage());
    }

    @Test
    void truncatesLargeResults() {
        responseBody = "x".repeat(HttpAppApi.MAX_RESULT_CHARS + 100);
        String result = api.getUserContext();
        assertTrue(result.endsWith("[Result truncated: narrow the search to see more.]"));
        assertTrue(result.length() < HttpAppApi.MAX_RESULT_CHARS + 100);
    }
}
