package com.aiassistant.client;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(15)
class ChatConversationTest {
    private final ObjectMapper json = new ObjectMapper();
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private final List<String> tenant = new CopyOnWriteArrayList<>();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    private HttpServer server;
    private AiAssistantClient client;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(pool);
        server.createContext("/ai/", this::handle);
        server.start();
        client =
                AiAssistantClient.builder()
                        .baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/ai")
                        .timeout(Duration.ofSeconds(6))
                        .tenantId("east")
                        .build();
    }

    @AfterEach
    void stop() {
        release.countDown();
        if (server != null) server.stop(0);
        pool.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            var req = json.readTree(exchange.getRequestBody());
            requests.add(req);
            tenant.add(exchange.getRequestHeaders().getFirst("X-Tenant-Id"));
            var text = req.path("text").asText();
            boolean stream = exchange.getRequestURI().getPath().equals("/ai/stream");
            if (text.equals("delay")) pause();
            exchange.getResponseHeaders()
                    .add(
                            "Content-Type",
                            stream ? "text/event-stream; charset=utf-8" : "application/json");
            if (stream && text.equals("disconnect")) {
                // Advertise more bytes than we send so the HTTP client observes a transport error.
                byte[] partial = "data: 503.0".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Connection", "close");
                exchange.sendResponseHeaders(200, partial.length + 4);
                exchange.getResponseBody().write(partial);
                return;
            }
            exchange.sendResponseHeaders(200, 0);
            var sink = exchange.getResponseBody();
            if (text.equals("blocked")) {
                sink.write("data: partial\n\n".getBytes(StandardCharsets.UTF_8));
                sink.flush();
                pause();
            }
            String body;
            if (stream) {
                body =
                        switch (text) {
                            case "error" -> "data: first\n\ndata: [TIMEOUT] synthetic\n\n";
                            case "核对金额" ->
                                    requests.size() == 2
                                            ? "data: 金额为\r\n\r\ndata: 503.0"
                                            : "data: 503.01 元\r\n\r\n";
                            case "cancel" -> "data: first\n\ndata: late\n\n";
                            case "查库：过大" -> "data: " + "0".repeat(3_000_001) + "\n\n";
                            case "查库：撤权" ->
                                    "data: | private |\n\ndata: [DATABASE_PERMISSION_ERROR] denied";
                            case "查库：金额" ->
                                    "data: | 金额 |\ndata: | --- |\ndata: | 9007199254740992.01 |\n\n";
                            case "oversize" -> "data: " + "A".repeat(48001) + "\n\n";
                            default -> "data: A\n\ndata: B\n\ndata: [DONE]\n\n";
                        };
            } else {
                body =
                        switch (text) {
                            case "error" ->
                                    "{\"success\":false,\"errorCode\":\"TIMEOUT\",\"error\":\"synthetic\"}";
                            case "blank" -> "{\"success\":true,\"result\":\"  \"}";
                            default -> "{\"success\":true,\"result\":\"reply\"}";
                        };
            }
            sink.write(body.getBytes(StandardCharsets.UTF_8));
        }
    }

    private void pause() {
        entered.countDown();
        try {
            release.await(8, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void shortTurnsAlternateBetweenChatAndStreamWithoutAnImplicitServerSession() throws Exception {
        try (var chat = client.newConversation()) {
            assertEquals("reply", chat.chat("上海2人3晚，2025-07-01"));
            StringBuilder answer = new StringBuilder();
            chat.chatStream("那餐补呢？", answer::append);
            assertEquals("AB", answer.toString());
            var snapshot = chat.history();
            assertThrows(UnsupportedOperationException.class, snapshot::clear);
            chat.chat("改成4人");
            assertEquals(2, snapshot.size());
            assertFalse(requests.get(0).has("history"));
            assertEquals(2, requests.get(1).path("history").size());
            var turns = requests.get(2).path("history");
            assertEquals(4, turns.size());
            assertEquals("上海2人3晚，2025-07-01", turns.path(0).path("content").asText());
            assertEquals("user", turns.path(2).path("role").asText());
            assertEquals("那餐补呢？", turns.path(2).path("content").asText());
            assertEquals("assistant", turns.path(3).path("role").asText());
            assertEquals("AB", turns.path(3).path("content").asText());
            assertTrue(requests.stream().noneMatch(req -> req.has("sessionId")));
            assertEquals(List.of("east", "east", "east"), tenant);
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"查库：本月订单", "查测试库 本月", "查数据库：本月", "/db orders", " /DB orders", "\u3000查库：订单"})
    void explicitQuerySkipsHistoryAndNeverBecomesAChatExchange(String text) throws Exception {
        try (var chat = client.newConversation()) {
            chat.chat("A");
            chat.chat(text);
            chat.chatStream(text, s -> {});
            chat.chat("follow");
            assertFalse(requests.get(1).has("history"));
            assertFalse(requests.get(2).has("history"));
            assertEquals(2, requests.get(3).get("history").size());
            assertEquals(2, chat.history().size());
        }
    }

    @Test
    void deliversExactDatabaseDecimalsOnceAndDoesNotEmitOversizeOrRevokedRows() throws Exception {
        var received = new ArrayList<String>();
        try (var chat = client.newConversation()) {
            chat.chatStream("查库：金额", received::add);
            assertEquals(List.of("| 金额 |\n| --- |\n| 9007199254740992.01 |"), received);
            var denied =
                    assertThrows(
                            AiAssistantClient.ApiException.class,
                            () -> chat.chatStream("查库：撤权", received::add));
            assertEquals("DATABASE_PERMISSION_ERROR", denied.errorCode());
            var large =
                    assertThrows(
                            AiAssistantClient.ApiException.class,
                            () -> chat.chatStream("查库：过大", received::add));
            assertEquals("DATABASE_TOO_LARGE", large.errorCode());
            assertEquals(1, received.size());
            assertTrue(chat.history().isEmpty());
        }
    }

    @Test
    void throwsOnSameInstanceConcurrencyButAllowsImmediateRecoveryBeforeHeaders() throws Exception {
        try (var chat = client.newConversation()) {
            chat.chat("old");
            var stuck = pool.submit(() -> chat.chat("delay"));
            assertTrue(entered.await(4, TimeUnit.SECONDS));
            assertThrows(IllegalStateException.class, () -> chat.chat("conflict"));
            chat.cancel();
            chat.chat("fresh");
            assertCancelled(stuck);
            assertEquals(
                    List.of("old", "fresh"),
                    chat.history().stream().map(ChatConversation.Exchange::question).toList());
            assertEquals(3, requests.size());
        }
    }

    @Test
    void clearClosesAStalledStreamAndDropsOldState() throws Exception {
        try (var chat = client.newConversation()) {
            chat.chat("old");
            var first = new CountDownLatch(1);
            var chunks = new CopyOnWriteArrayList<String>();
            var stuck =
                    pool.submit(
                            () -> {
                                chat.chatStream(
                                        "blocked",
                                        s -> {
                                            chunks.add(s);
                                            first.countDown();
                                        });
                                return 1;
                            });
            assertTrue(first.await(4, TimeUnit.SECONDS));
            chat.clear();
            assertTrue(chat.history().isEmpty());
            assertEquals("reply", chat.chat("fresh"));
            assertCancelled(stuck);
            assertEquals(List.of("partial"), chunks);
            assertFalse(requests.get(2).has("history"));
            assertEquals(1, chat.history().size());
        }
    }

    @Test
    void anInterruptedCallerKeepsTheJavaInterruptionContract() throws Exception {
        var observed = new CompletableFuture<Throwable>();
        try (var chat = client.newConversation()) {
            Thread caller =
                    Thread.ofVirtual()
                            .start(
                                    () -> {
                                        try {
                                            chat.chat("delay");
                                            observed.complete(null);
                                        } catch (Exception e) {
                                            observed.complete(e);
                                        }
                                    });
            assertTrue(entered.await(4, TimeUnit.SECONDS));
            caller.interrupt();
            assertInstanceOf(InterruptedException.class, observed.get(3, TimeUnit.SECONDS));
            assertTrue(chat.history().isEmpty());
            assertEquals("reply", chat.chat("fresh"));
        }
    }

    private void assertCancelled(Future<?> future) {
        var stopped = assertThrows(ExecutionException.class, () -> future.get(2, TimeUnit.SECONDS));
        assertInstanceOf(CancellationException.class, stopped.getCause());
    }

    @Test
    void droppedConnectionIsNotRetriedOrAddedToHistory() throws Exception {
        try (var chat = client.newConversation()) {
            var chunks = new ArrayList<String>();
            assertThrows(IOException.class, () -> chat.chatStream("disconnect", chunks::add));
            assertTrue(chunks.isEmpty());
            assertTrue(chat.history().isEmpty());
            assertEquals(1, requests.size());
            assertEquals("reply", chat.chat("新问题"));
            assertEquals(2, requests.size());
            assertFalse(requests.getLast().has("history"));
        }
    }

    @Test
    void incompleteStreamKeepsPriorHistoryAndAllowsOneExplicitRetry() throws Exception {
        try (var chat = client.newConversation()) {
            chat.chat("2人同行");
            var prior = chat.history();
            var chunks = new ArrayList<String>();
            var failure =
                    assertThrows(
                            AiAssistantClient.ApiException.class,
                            () -> chat.chatStream("核对金额", chunks::add));
            assertEquals("STREAM_INCOMPLETE", failure.errorCode());
            assertEquals(List.of("金额为"), chunks);
            assertEquals(prior, chat.history());
            assertEquals(2, requests.size());

            var retry = new ArrayList<String>();
            chat.chatStream("核对金额", retry::add);
            assertEquals(3, requests.size());
            assertEquals(2, requests.get(1).path("history").size());
            assertEquals(requests.get(1), requests.get(2));
            assertEquals(List.of("503.01 元"), retry);
            assertEquals(2, chat.history().size());
            assertEquals(
                    new ChatConversation.Exchange("核对金额", "503.01 元"), chat.history().getLast());
        }
    }

    @Test
    void callbackFailureCancellationAndServerErrorsDoNotBecomeHistory() throws Exception {
        try (var chat = client.newConversation()) {
            chat.chat("old");
            var chunks = new ArrayList<String>();
            assertThrows(
                    CancellationException.class,
                    () ->
                            chat.chatStream(
                                    "cancel",
                                    part -> {
                                        chunks.add(part);
                                        chat.cancel();
                                    }));
            assertEquals(List.of("first"), chunks);
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            chat.chatStream(
                                    "fail",
                                    part -> {
                                        throw new IllegalArgumentException("callback");
                                    }));
            assertThrows(
                    AiAssistantClient.ApiException.class,
                    () -> chat.chatStream("error", part -> {}));
            assertThrows(AiAssistantClient.ApiException.class, () -> chat.chat("error"));
            chat.chat("blank");
            chat.chat("fresh");
            assertEquals(
                    List.of("old", "fresh"),
                    chat.history().stream().map(ChatConversation.Exchange::question).toList());
            assertEquals(2, requests.getLast().path("history").size());
        }
    }

    @Test
    void budgetsNeverSpliceOrResurrectAnOlderAnswer() throws Exception {
        try (var chat = client.newConversation()) {
            for (int i = 0; i < 8; i++) chat.chat("Q" + i);
            assertEquals(6, chat.history().size());
            assertEquals("Q2", chat.history().getFirst().question());
            var n = new java.util.concurrent.atomic.AtomicInteger();
            chat.chatStream("oversize", s -> n.addAndGet(s.length()));
            assertEquals(48001, n.get());
            assertTrue(chat.history().isEmpty());
            chat.chat("fresh");
            assertFalse(requests.getLast().has("history"));
        }
        try (var chat = client.newConversation(6)) {
            chat.chat("A");
            chat.chat("B");
            assertEquals(1, chat.history().size());
            chat.chat("12");
            assertTrue(chat.history().isEmpty());
        }
    }

    @Test
    void closeAndSeparateInstancesCannotShareMessages() throws Exception {
        var a = client.newConversation();
        a.chat("secret");
        client.chat("one-off");
        try (var b = client.newConversation()) {
            b.chat("different");
            assertFalse(requests.get(1).has("history"));
            assertFalse(requests.get(2).has("history"));
        }
        a.close();
        a.close();
        assertTrue(a.history().isEmpty());
        assertThrows(IllegalStateException.class, () -> a.chat("closed"));
        assertThrows(IllegalArgumentException.class, () -> client.newConversation(-1));
        assertThrows(IllegalArgumentException.class, () -> client.newConversation(48001));
        try (var b = client.newConversation(0)) {
            b.chat("A");
            b.chat("B");
            assertTrue(b.history().isEmpty());
            assertThrows(IllegalArgumentException.class, () -> b.chat("  "));
            assertThrows(IllegalArgumentException.class, () -> b.chatStream("A", null));
        }
    }
}
