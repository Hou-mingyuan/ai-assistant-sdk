package com.aiassistant.service.llm;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.config.TaskExecutionProperties;
import com.aiassistant.execution.ChatExecutionBoundary;
import com.aiassistant.execution.ChatTaskLease;
import com.aiassistant.execution.TaskDeadlineExceededException;
import com.aiassistant.execution.TaskExecutionControl;
import com.aiassistant.execution.TaskExecutionRunner;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpMethod;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

/** Real loopback HTTP/TCP, with the real channel close future deliberately held incomplete. */
class NativeChatHttpTransportTest {
    private static final Instant ANCHOR = Instant.parse("2026-12-08T00:00:00Z");

    @ParameterizedTest(name = "deadline={0}")
    @ValueSource(booleans = {false, true})
    void blockingCancellationRetainsAdmissionUntilTheRealChannelCloses(boolean deadline)
            throws Exception {
        var gate = new CloseGate();
        try (var server = new MockWebServer();
                var worker = Executors.newSingleThreadExecutor();
                var runner = runner()) {
            server.start();
            server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
            var client = new OpenAiCompatibleChatClient(settings(server), gate::install);
            try {
                var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
                var result =
                        worker.submit(
                                () ->
                                        assertThrows(
                                                TaskDeadlineExceededException.class,
                                                () ->
                                                        lease.call(
                                                                () ->
                                                                        client.completeRaw(
                                                                                request(),
                                                                                "test-key"))));
                assertNotNull(server.takeRequest(5, TimeUnit.SECONDS));
                if (deadline) lease.control().expire();
                else lease.cancel();
                assertEquals(
                        deadline
                                ? TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED
                                : TaskDeadlineExceededException.Reason.CLIENT_CANCELLED,
                        result.get(3, TimeUnit.SECONDS).reason());
                reached(gate.entered);
                assertTrue(gate.channel.get().isOpen());
                assertFalse(gate.channel.get().closeFuture().isDone());
                unavailable(runner);
                gate.allow();
                await().atMost(Duration.ofSeconds(3))
                        .until(() -> gate.channel.get().closeFuture().isDone());
                available(runner);
                assertEquals(
                        1, server.getRequestCount(), "cancel must not start an implicit replay");
            } finally {
                gate.allow();
                client.destroy();
            }
        }
    }

    @Test
    void streamingCancellationWaitsForSocketCloseAfterTheFirstRealSseEvent() throws Exception {
        var gate = new CloseGate();
        var serverRelease = new CountDownLatch(1);
        var first = new CountDownLatch(1);
        var chunks = new CopyOnWriteArrayList<String>();
        var failures = new CopyOnWriteArrayList<Throwable>();
        try (var worker = Executors.newSingleThreadExecutor();
                var runner = runner()) {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(worker);
            server.createContext(
                    "/v1/chat/completions",
                    exchange -> {
                        exchange.getRequestBody().readAllBytes();
                        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                        exchange.sendResponseHeaders(200, 0);
                        try (var output = exchange.getResponseBody()) {
                            output.write(
                                    "data: {\"choices\":[{\"delta\":{\"content\":\"first\"}}]}\n\n"
                                            .getBytes(StandardCharsets.UTF_8));
                            output.flush();
                            try {
                                serverRelease.await(10, TimeUnit.SECONDS);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    });
            server.start();
            var settings = new AiAssistantProperties();
            settings.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            settings.setTimeoutSeconds(30);
            settings.setLlmMaxRetries(0);
            var client = new OpenAiCompatibleChatClient(settings, gate::install);
            try {
                var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
                reactor.core.publisher.Flux<String> source;
                try (var ignored = lease.install()) {
                    source = client.completeStream(request(), "test-key");
                }
                var subscription =
                        source.subscribe(
                                value -> {
                                    chunks.add(value);
                                    first.countDown();
                                },
                                failures::add);
                try {
                    reached(first);
                    assertEquals(List.of("first"), chunks);
                    lease.cancel();
                    reached(gate.entered);
                    await().atMost(Duration.ofSeconds(3)).until(() -> !failures.isEmpty());
                    assertInstanceOf(TaskDeadlineExceededException.class, failures.getFirst());
                    assertTrue(gate.channel.get().isOpen());
                    assertFalse(gate.channel.get().closeFuture().isDone());
                    unavailable(runner);
                    gate.allow();
                    await().atMost(Duration.ofSeconds(3))
                            .until(() -> gate.channel.get().closeFuture().isDone());
                    available(runner);
                    assertEquals(
                            List.of("first"), chunks, "no content may arrive after cancellation");
                } finally {
                    subscription.dispose();
                }
            } finally {
                gate.allow();
                serverRelease.countDown();
                client.destroy();
                server.stop(0);
            }
        }
    }

    @ParameterizedTest(name = "serverCloses={0}")
    @ValueSource(booleans = {false, true})
    void responseHeadersDoNotReleaseTheTicketAndAConsumedBodyKeepsThePoolReusable(
            boolean serverCloses) throws Exception {
        var provider = ConnectionProvider.create("native-body-test", 1);
        var channel = new AtomicReference<Channel>();
        try (var server = new MockWebServer();
                var runner = runner()) {
            server.start();
            var firstResponse = new MockResponse().setBody("first body");
            if (serverCloses) firstResponse.setHeader("Connection", "close");
            server.enqueue(firstResponse);
            server.enqueue(new MockResponse().setBody("second body"));
            var http =
                    NativeChatHttpConnector.instrument(
                            HttpClient.create(provider)
                                    .doOnRequest(
                                            (request, connection) ->
                                                    channel.set(connection.channel())));
            var first = new ChatExecutionBoundary(runner).admit(ANCHOR);
            var connector = new NativeChatHttpConnector(http, first);
            var response =
                    connector
                            .connect(
                                    HttpMethod.GET,
                                    URI.create(server.url("/first").toString()),
                                    request -> request.setComplete())
                            .block(Duration.ofSeconds(5));
            assertNotNull(response);
            first.finishValue("headers received");
            unavailable(runner);
            if (serverCloses) {
                await().atMost(Duration.ofSeconds(3))
                        .until(
                                () -> {
                                    // HTTP has AUTO_READ disabled. Read the server's final bytes
                                    // and FIN without subscribing to the decorated response body.
                                    channel.get().read();
                                    return channel.get().closeFuture().isDone();
                                });
                unavailable(runner);
            } else assertTrue(channel.get().isOpen());
            var firstBody = DataBufferUtils.join(response.getBody()).block(Duration.ofSeconds(5));
            assertNotNull(firstBody);
            try {
                assertEquals("first body", firstBody.toString(StandardCharsets.UTF_8));
            } finally {
                DataBufferUtils.release(firstBody);
            }
            available(runner);
            if (!serverCloses) {
                assertTrue(
                        channel.get().isOpen(),
                        "successful HTTP body completion must retain keep-alive");
                assertFalse(channel.get().closeFuture().isDone());
            }

            var second = new ChatExecutionBoundary(runner).admit(ANCHOR);
            var next = new NativeChatHttpConnector(http, second);
            var body =
                    next.connect(
                                    HttpMethod.GET,
                                    URI.create(server.url("/second").toString()),
                                    request -> request.setComplete())
                            .flatMap(r -> DataBufferUtils.join(r.getBody()))
                            .map(
                                    buffer -> {
                                        try {
                                            byte[] bytes = new byte[buffer.readableByteCount()];
                                            buffer.read(bytes);
                                            return new String(bytes, StandardCharsets.UTF_8);
                                        } finally {
                                            DataBufferUtils.release(buffer);
                                        }
                                    })
                            .block(Duration.ofSeconds(5));
            assertEquals("second body", body);
            second.finishValue(body);
            available(runner);
            assertEquals(0, server.takeRequest(3, TimeUnit.SECONDS).getSequenceNumber());
            assertEquals(
                    serverCloses ? 0 : 1,
                    server.takeRequest(3, TimeUnit.SECONDS).getSequenceNumber());
        } finally {
            provider.disposeLater().block(Duration.ofSeconds(5));
        }
    }

    @Test
    void anUnknownAcquisitionCancellationNeverClaimsPhysicalExit() {
        var ticket = new CountingTicket();
        var exchange = new NativeChatHttpConnector.Exchange(ticket);
        assertTrue(exchange.acquiring());
        ticket.cancel.run();
        exchange.failed();
        exchange.cancel();
        assertEquals(
                0, ticket.exits.get(), "an unknown acquisition keeps its bounded resource slot");
    }

    @ParameterizedTest(name = "deadline={0}")
    @ValueSource(booleans = {false, true})
    void selectedControlCancellationBlocksHttpBeforeTheResourceCallbackRuns(boolean deadline) {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        var ticket = new CountingTicket();
        var gate = new CloseGate();
        var channel = new EmbeddedChannel(gate);
        var starts = new AtomicInteger();
        var exchange = new NativeChatHttpConnector.Exchange(ticket, control::check);
        assertTrue(exchange.acquiring());
        assertTrue(exchange.beginAcquisition());
        exchange.channel(channel);
        exchange.acquisitionEnded();
        try {
            if (deadline) control.expire();
            else control.cancel();
            // Deliberately do not call ticket.cancel: asynchronous resource cleanup has not run.
            assertEquals(0, gate.closeCalls.get());
            exchange.configured(channel, starts::incrementAndGet);
            assertEquals(0, starts.get());
            assertThrows(
                    java.util.concurrent.CancellationException.class,
                    () -> exchange.requestPrepared(channel));
            assertEquals(1, gate.closeCalls.get());
            assertFalse(channel.closeFuture().isDone());
            assertEquals(0, ticket.exits.get());
            gate.allow();
            channel.runPendingTasks();
            assertTrue(channel.closeFuture().isDone());
            assertEquals(1, ticket.exits.get());
        } finally {
            gate.allow();
            channel.runPendingTasks();
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void cancellationBeforeAcquisitionStartsReturnsOnlyTheUnstartedTicket() {
        var ticket = new CountingTicket();
        var exchange = new NativeChatHttpConnector.Exchange(ticket);
        ticket.cancel.run();
        exchange.cancel();
        assertFalse(exchange.acquiring());
        assertEquals(1, ticket.exits.get());
    }

    @Test
    void repeatedTerminalSignalsCloseAnOwnedChannelOnceAndWaitForItsCloseFuture() {
        var ticket = new CountingTicket();
        var gate = new CloseGate();
        var channel = new EmbeddedChannel(gate);
        var exchange = new NativeChatHttpConnector.Exchange(ticket);
        assertTrue(exchange.acquiring());
        exchange.requestPrepared(channel);
        try {
            ticket.cancel.run();
            exchange.cancel();
            exchange.failed();
            exchange.bodyCancelled();
            assertEquals(1, gate.closeCalls.get());
            assertFalse(channel.closeFuture().isDone());
            assertEquals(0, ticket.exits.get());
            gate.allow();
            channel.runPendingTasks();
            assertTrue(channel.closeFuture().isDone());
            assertEquals(1, ticket.exits.get());
            exchange.cancel();
            assertEquals(1, ticket.exits.get());
        } finally {
            gate.allow();
            channel.runPendingTasks();
            channel.finishAndReleaseAll();
        }
    }

    private static void reached(CountDownLatch latch) throws InterruptedException {
        assertTrue(latch.await(5, TimeUnit.SECONDS), "expected lifecycle boundary was not reached");
    }

    @Test
    void anEarlyChannelCloseCannotProveThatResolutionOrConnectionSetupHasExited() {
        var ticket = new CountingTicket();
        var channel = new EmbeddedChannel();
        var exchange = new NativeChatHttpConnector.Exchange(ticket);
        assertTrue(exchange.acquiring());
        exchange.channel(channel);
        ticket.cancel.run();
        channel.runPendingTasks();
        assertTrue(channel.closeFuture().isDone());
        exchange.failed();
        assertEquals(
                0,
                ticket.exits.get(),
                "early channel initialization is before DNS/connect settlement");
        channel.finishAndReleaseAll();
    }

    @Test
    void multipleAddressConnectAttemptsRetainOwnershipUntilEveryChannelExits() {
        var ticket = new CountingTicket();
        var gate = new CloseGate();
        var first = new EmbeddedChannel(gate);
        var second = new EmbeddedChannel();
        var exchange = new NativeChatHttpConnector.Exchange(ticket);
        assertTrue(exchange.acquiring());
        exchange.channel(first);
        exchange.requestPrepared(second);
        try {
            ticket.cancel.run();
            second.runPendingTasks();
            assertTrue(second.closeFuture().isDone());
            assertFalse(first.closeFuture().isDone());
            assertEquals(0, ticket.exits.get());
            gate.allow();
            first.runPendingTasks();
            assertTrue(first.closeFuture().isDone());
            assertEquals(1, ticket.exits.get());
        } finally {
            gate.allow();
            first.runPendingTasks();
            first.finishAndReleaseAll();
            second.finishAndReleaseAll();
        }
    }

    private static void unavailable(TaskExecutionRunner runner) {
        assertThrows(
                RejectedExecutionException.class,
                () -> new ChatExecutionBoundary(runner).admit(ANCHOR),
                "physical HTTP work must continue to own the single admission");
    }

    private static void available(TaskExecutionRunner runner) {
        await().atMost(Duration.ofSeconds(3))
                .untilAsserted(
                        () -> {
                            var probe = new ChatExecutionBoundary(runner).admit(ANCHOR);
                            probe.finishValue("probe complete");
                        });
    }

    private static TaskExecutionRunner runner() {
        var properties = new TaskExecutionProperties();
        properties.setEnabled(true);
        properties.setChatEnabled(true);
        properties.setTimeout(Duration.ofSeconds(30));
        properties.setWorkers(1);
        properties.setQueueCapacity(0);
        return new TaskExecutionRunner(properties);
    }

    private static AiAssistantProperties settings(MockWebServer server) {
        var properties = new AiAssistantProperties();
        properties.setBaseUrl(server.url("/v1").toString());
        properties.setTimeoutSeconds(30);
        properties.setLlmMaxRetries(0);
        return properties;
    }

    private static ObjectNode request() {
        var request = new ObjectMapper().createObjectNode().put("model", "local-transport-test");
        request.putArray("messages").addObject().put("role", "user").put("content", "question");
        return request;
    }

    private static final class CountingTicket implements ChatTaskLease.ResourceTicket {
        final AtomicInteger exits = new AtomicInteger();
        Runnable cancel;

        @Override
        public void bindCancellation(Runnable value) {
            cancel = value;
        }

        @Override
        public void physicalExit() {
            exits.incrementAndGet();
        }
    }

    private static final class CloseGate extends ChannelOutboundHandlerAdapter {
        final AtomicInteger closeCalls = new AtomicInteger();
        final AtomicReference<Channel> channel = new AtomicReference<>();
        final CountDownLatch entered = new CountDownLatch(1);
        private final List<ChannelPromise> pending = new java.util.ArrayList<>();
        private ChannelHandlerContext context;
        private boolean allowed;

        HttpClient install(HttpClient http) {
            return http.doOnRequest(
                    (request, connection) -> {
                        if (channel.compareAndSet(null, connection.channel()))
                            connection.channel().pipeline().addFirst("hold-close", this);
                    });
        }

        @Override
        public synchronized void close(ChannelHandlerContext value, ChannelPromise promise) {
            closeCalls.incrementAndGet();
            if (allowed) value.close(promise);
            else {
                context = value;
                pending.add(promise);
                entered.countDown();
            }
        }

        synchronized void allow() {
            allowed = true;
            if (context == null || pending.isEmpty()) return;
            var value = context;
            var promises = List.copyOf(pending);
            pending.clear();
            value.executor().execute(() -> promises.forEach(value::close));
        }
    }
}
