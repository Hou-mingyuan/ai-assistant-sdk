package com.aiassistant.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AiAssistantClientTest {

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void chatReadsResultFieldAndSendsTokenHeader() throws Exception {
        startServer(
                exchange -> {
                    assertEquals("/ai-assistant/chat", exchange.getRequestURI().getPath());
                    assertEquals("secret", exchange.getRequestHeaders().getFirst("X-AI-Token"));
                    assertEquals("tenant-a", exchange.getRequestHeaders().getFirst("X-Tenant-Id"));
                    respond(exchange, 200, "{\"success\":true,\"result\":\"hello\"}");
                });

        AiAssistantClient client = client();

        assertEquals("hello", client.chat("hi"));
    }

    @Test
    void chatThrowsApiExceptionForLogicalErrorResponse() throws Exception {
        startServer(
                exchange ->
                        respond(
                                exchange,
                                200,
                                "{\"success\":false,\"errorCode\":\"LLM_UNAVAILABLE\",\"error\":\"downstream unavailable\"}"));

        AiAssistantClient client = client();

        AiAssistantClient.ApiException ex =
                assertThrows(AiAssistantClient.ApiException.class, () -> client.chat("hi"));
        assertEquals(200, ex.statusCode());
        assertEquals("LLM_UNAVAILABLE", ex.errorCode());
        assertTrue(ex.getMessage().contains("downstream unavailable"));
    }

    @Test
    void chatThrowsApiExceptionForHttpErrorResponse() throws Exception {
        startServer(
                exchange -> {
                    exchange.getResponseHeaders().add("X-Request-Id", "req-http-error");
                    respond(exchange, 401, "{\"success\":false,\"error\":\"Unauthorized\"}");
                });

        AiAssistantClient client = client();

        AiAssistantClient.ApiException ex =
                assertThrows(AiAssistantClient.ApiException.class, () -> client.chat("hi"));
        assertEquals(401, ex.statusCode());
        assertEquals("req-http-error", ex.requestId());
        assertTrue(ex.getMessage().contains("Unauthorized"));
    }

    @Test
    void blankTokenDoesNotSendTokenHeader() throws Exception {
        startServer(
                exchange -> {
                    assertNull(exchange.getRequestHeaders().getFirst("X-AI-Token"));
                    respond(exchange, 200, "{\"success\":true,\"result\":\"hello\"}");
                });

        AiAssistantClient client =
                AiAssistantClient.builder()
                        .baseUrl(
                                "http://127.0.0.1:"
                                        + server.getAddress().getPort()
                                        + "/ai-assistant")
                        .token("   ")
                        .timeout(Duration.ofSeconds(5))
                        .build();

        assertEquals("hello", client.chat("hi"));
    }

    @Test
    void builderRejectsBlankBaseUrl() {
        IllegalArgumentException ex =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> AiAssistantClient.builder().baseUrl("   ").build());

        assertTrue(ex.getMessage().contains("baseUrl"));
    }

    @Test
    void builderRejectsUnsupportedBaseUrlScheme() {
        IllegalArgumentException ex =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> AiAssistantClient.builder().baseUrl("file:///tmp/assistant").build());

        assertTrue(ex.getMessage().contains("http or https"));
    }

    @Test
    void builderRejectsMissingBaseUrlHost() {
        IllegalArgumentException ex =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> AiAssistantClient.builder().baseUrl("http:///ai-assistant").build());

        assertTrue(ex.getMessage().contains("host"));
    }

    @Test
    void builderRejectsNullTimeout() {
        IllegalArgumentException ex =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> AiAssistantClient.builder().timeout(null).build());

        assertTrue(ex.getMessage().contains("timeout"));
    }

    @Test
    void builderRejectsNonPositiveTimeout() {
        IllegalArgumentException ex =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> AiAssistantClient.builder().timeout(Duration.ZERO).build());

        assertTrue(ex.getMessage().contains("positive"));
    }

    @Test
    void builderRejectsUnsafeTenantId() {
        IllegalArgumentException ex =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> AiAssistantClient.builder().tenantId("tenant/escape").build());

        assertTrue(ex.getMessage().contains("tenantId"));
    }

    @Test
    void chatStreamRejectsNullConsumerBeforeSendingRequest() {
        AiAssistantClient client =
                AiAssistantClient.builder()
                        .baseUrl("http://127.0.0.1:1/ai-assistant")
                        .timeout(Duration.ofSeconds(5))
                        .build();

        IllegalArgumentException ex =
                assertThrows(IllegalArgumentException.class, () -> client.chatStream("hi", null));

        assertTrue(ex.getMessage().contains("onChunk"));
    }

    @Test
    void chatStreamPreservesSseLeadingSpaceAfterSingleSpecSeparator() throws Exception {
        startServer(
                "/ai-assistant/stream",
                exchange -> {
                    assertEquals("/ai-assistant/stream", exchange.getRequestURI().getPath());
                    assertEquals(
                            "text/event-stream", exchange.getRequestHeaders().getFirst("Accept"));
                    respond(
                            exchange,
                            200,
                            "data: Hello\n\ndata:  world\n\ndata: [DONE]\n\n",
                            "text/event-stream;charset=UTF-8");
                });

        AiAssistantClient client = client();
        List<String> chunks = new ArrayList<>();

        client.chatStream("hi", chunks::add);

        assertEquals(List.of("Hello", " world"), chunks);
        assertEquals("Hello world", String.join("", chunks));
    }

    @Test
    void chatStreamPreservesLeadingBlankLinesInDemoParagraphs() throws Exception {
        assertStreamChunks(
                "data: demo\n\ndata: \ndata: \ndata: 第一段\n\ndata: [DONE]\n\n", "demo", "\n\n第一段");
    }

    @Test
    void chatStreamPreservesInternalAndTrailingEmptyDataLines() throws Exception {
        assertStreamChunks("data: 甲\r\ndata:\r\n: ignored\r\ndata: 乙\r\ndata:\r\n\r\n", "甲\n\n乙\n");
    }

    @Test
    void chatStreamDistinguishesAnEmptyPayloadFromEventsWithNoData() throws Exception {
        assertStreamChunks(
                ": heartbeat\n\nevent: ping\n\ndata:\n\ndata: \ndata:\n\ndata:\ndata:\n\ndata\n\n",
                "",
                "\n",
                "\n",
                "");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "data: 503.0",
                "data: 503.0\r\n",
                "data: first line\ndata: second",
                "data:",
                "data: \n",
                "data: [DONE]x",
                "data: [DONE] ",
                "data: [DONE]\ndata:",
                "data: [DONE]\nd",
                "d",
                "da",
                "dat",
                "data"
            })
    void incompleteChatEventNeverReachesTheCallback(String tail) throws Exception {
        startServer(
                "/ai-assistant/stream",
                exchange -> {
                    exchange.getResponseHeaders().add("X-Request-Id", "chat-truncated");
                    respond(exchange, 200, tail, "text/event-stream");
                });
        var chunks = new ArrayList<String>();
        var failure =
                assertThrows(
                        AiAssistantClient.ApiException.class,
                        () -> client().chatStream("核对金额", chunks::add));
        assertEquals(200, failure.statusCode());
        assertEquals("STREAM_INCOMPLETE", failure.errorCode());
        assertEquals("chat-truncated", failure.requestId());
        assertEquals("", failure.responseBody());
        assertTrue(chunks.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "data: [DONE]", "data: [DONE]\r\n", ": heartbeat\nid: 13\n"})
    void acceptsCleanEofAndAnExactTrailingDoneMarker(String suffix) throws Exception {
        assertStreamChunks(
                "data: 429 人\r\rdata:\t503.01 元\r\n\r\n" + suffix, "429 人", "\t503.01 元");
    }

    @Test
    void keepsBracketedHttpExamplesAndStopsAtTheFirstCompleteDoneMarker() throws Exception {
        String example = "[HTTP 429 ERROR] WebSocket 示例，合计 503.01 元";
        assertStreamChunks("data: " + example + "\n\ndata: [DONE]\n\ndata: late", example);
    }

    @Test
    void preservesTypedErrorsEvenWhenTheLastSeparatorIsMissing() throws Exception {
        startServer(
                "/ai-assistant/stream",
                exchange -> {
                    exchange.getResponseHeaders().add("X-Request-Id", "chat-limit");
                    respond(exchange, 200, "data: [RATE_LIMITED] busy", "text/event-stream");
                });
        var chunks = new ArrayList<String>();
        var failure =
                assertThrows(
                        AiAssistantClient.ApiException.class,
                        () -> client().chatStream("hi", chunks::add));
        assertEquals("RATE_LIMITED", failure.errorCode());
        assertEquals("chat-limit", failure.requestId());
        assertTrue(chunks.isEmpty());
    }

    @Test
    void incompleteDatabaseTailAfterDoneInvalidatesAllRows() throws Exception {
        startServer(
                "/ai-assistant/stream",
                exchange ->
                        respond(
                                exchange,
                                200,
                                "data: | amount |\n\ndata: [DONE]\n\ndat",
                                "text/event-stream"));
        var chunks = new ArrayList<String>();
        var failure =
                assertThrows(
                        AiAssistantClient.ApiException.class,
                        () -> client().chatStream("/db orders", chunks::add));
        assertEquals("DATABASE_INCOMPLETE", failure.errorCode());
        assertTrue(chunks.isEmpty());
    }

    private void assertStreamChunks(String body, String... expected) throws Exception {
        startServer(
                "/ai-assistant/stream",
                exchange -> respond(exchange, 200, body, "text/event-stream;charset=UTF-8"));
        List<String> chunks = new ArrayList<>();
        client().chatStream("你好", chunks::add);
        assertEquals(List.of(expected), chunks);
    }

    @Test
    void chatStreamSendsTokenAndRuntimeModelPayload() throws Exception {
        startServer(
                "/ai-assistant/stream",
                exchange -> {
                    assertEquals("secret", exchange.getRequestHeaders().getFirst("X-AI-Token"));
                    assertEquals("tenant-a", exchange.getRequestHeaders().getFirst("X-Tenant-Id"));
                    String body =
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    StandardCharsets.UTF_8);
                    assertTrue(body.contains("\"action\":\"chat\""));
                    assertTrue(body.contains("\"text\":\"hi\""));
                    assertTrue(body.contains("\"systemPrompt\":\"system\""));
                    assertTrue(body.contains("\"model\":\"MiniMax-M2.7\""));
                    respond(
                            exchange,
                            200,
                            "data: ok\n\ndata: [DONE]\n\n",
                            "text/event-stream;charset=UTF-8");
                });

        AiAssistantClient client = client();
        List<String> chunks = new ArrayList<>();

        client.chatStream("hi", "system", "MiniMax-M2.7", chunks::add);

        assertEquals(List.of("ok"), chunks);
    }

    @Test
    void chatStreamJoinsMultilineSseDataAndExposesStructuredStreamErrors() throws Exception {
        startServer(
                "/ai-assistant/stream",
                exchange -> {
                    exchange.getResponseHeaders().add("X-Request-Id", "req-stream-error");
                    respond(
                            exchange,
                            200,
                            "data: first line\ndata: second line\n\n"
                                    + "data: [RATE_LIMITED] provider busy\n\n",
                            "text/event-stream;charset=UTF-8");
                });

        AiAssistantClient client = client();
        List<String> chunks = new ArrayList<>();

        AiAssistantClient.ApiException ex =
                assertThrows(
                        AiAssistantClient.ApiException.class,
                        () -> client.chatStream("hi", chunks::add));

        assertEquals(List.of("first line\nsecond line"), chunks);
        assertEquals("RATE_LIMITED", ex.errorCode());
        assertEquals("req-stream-error", ex.requestId());
        assertEquals("provider busy", ex.getMessage());
    }

    @Test
    void queryDataIsHeldUntilTheWholeStreamIsAuthorized() throws Exception {
        startServer(
                "/ai-assistant/stream",
                exchange -> {
                    exchange.getResponseHeaders().add("X-Request-Id", "query-1");
                    respond(
                            exchange,
                            200,
                            "data: | 金额 |\ndata: | --- |\ndata: | 429.00 |\n\n"
                                    + "data: [DATABASE_PERMISSION_ERROR] scope changed\n\n",
                            "text/event-stream");
                });
        var chunks = new ArrayList<String>();
        var failure =
                assertThrows(
                        AiAssistantClient.ApiException.class,
                        () -> client().chatStream("查库：订单", chunks::add));
        assertEquals("DATABASE_PERMISSION_ERROR", failure.errorCode());
        assertEquals("query-1", failure.requestId());
        assertTrue(chunks.isEmpty(), "A denied database stream must not deliver any table rows");
    }

    @Test
    void incompleteDatabaseEventNeverReachesTheCallback() throws Exception {
        startServer(
                "/ai-assistant/stream",
                exchange ->
                        respond(
                                exchange,
                                200,
                                "data: | 订单 |\ndata: | --- |\ndata: | 2",
                                "text/event-stream"));
        var chunks = new ArrayList<String>();
        var failure =
                assertThrows(
                        AiAssistantClient.ApiException.class,
                        () -> client().chatStream("/db orders", chunks::add));
        assertEquals("DATABASE_INCOMPLETE", failure.errorCode());
        assertTrue(chunks.isEmpty());
    }

    @Test
    void databasePermissionDeniedIsNotAChatAnswer() throws Exception {
        startServer(
                "/ai-assistant/stream",
                exchange ->
                        respond(
                                exchange,
                                200,
                                "data: [DATABASE_PERMISSION_ERROR] 未获得查询权限\n\n",
                                "text/event-stream;charset=UTF-8"));

        List<String> chunks = new ArrayList<>();
        var failure =
                assertThrows(
                        AiAssistantClient.ApiException.class,
                        () -> client().chatStream("查库", chunks::add));
        assertTrue(chunks.isEmpty());
        assertEquals("DATABASE_PERMISSION_ERROR", failure.errorCode());
        assertEquals("未获得查询权限", failure.getMessage());
    }

    private AiAssistantClient client() {
        return AiAssistantClient.builder()
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/ai-assistant")
                .token("secret")
                .tenantId("tenant-a")
                .timeout(Duration.ofSeconds(5))
                .build();
    }

    private void startServer(Handler handler) throws IOException {
        startServer("/ai-assistant/chat", handler);
    }

    private void startServer(String path, Handler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                path,
                exchange -> {
                    try {
                        handler.handle(exchange);
                    } finally {
                        exchange.close();
                    }
                });
        server.start();
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        respond(exchange, status, body, "application/json;charset=UTF-8");
    }

    private static void respond(HttpExchange exchange, int status, String body, String contentType)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    @FunctionalInterface
    private interface Handler {
        void handle(HttpExchange exchange) throws IOException;
    }
}
