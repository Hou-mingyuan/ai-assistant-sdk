package com.aiassistant.service.llm;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.config.TaskExecutionProperties;
import com.aiassistant.execution.ChatExecutionBoundary;
import com.aiassistant.execution.TaskDeadlineExceededException;
import com.aiassistant.execution.TaskExecutionRunner;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.netty.channel.Channel;
import io.netty.resolver.AbstractAddressResolver;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Promise;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.netty.resources.ConnectionProvider;

/**
 * Actual multi-address TCP failover, with cancellation fixed before the second init hook returns.
 */
class NativeChatHttpMultiAddressTest {
    private static final Instant ANCHOR = Instant.parse("2026-12-08T00:00:00Z");
    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final String HOST = "native-multi-address.test";

    @Test
    void refusedFirstAddressFallsBackAndTheSuccessfulChannelIsReused() throws Exception {
        var loopback = InetAddress.getLoopbackAddress();
        var channels = new CopyOnWriteArrayList<Channel>();
        var requestChannels = new CopyOnWriteArrayList<Channel>();
        var provider = pool();
        try (var server = new MockWebServer();
                var runner = runner()) {
            server.start(loopback, 0);
            var refused = closedAddress(loopback);
            var working = new InetSocketAddress(loopback, server.getPort());
            try (var resolver = new TwoAddressResolver(refused, working)) {
                server.enqueue(new MockResponse().setBody("first complete response"));
                server.enqueue(new MockResponse().setBody("second complete response"));
                var client =
                        new OpenAiCompatibleChatClient(
                                settings(server),
                                provider,
                                http ->
                                        http.resolver(resolver)
                                                .doOnChannelInit(
                                                        (observer, channel, address) ->
                                                                channels.add(channel))
                                                .doOnRequest(
                                                        (request, connection) ->
                                                                requestChannels.add(
                                                                        connection.channel())));
                try {
                    var first = new ChatExecutionBoundary(runner).admit(ANCHOR);
                    assertEquals(
                            "first complete response",
                            first.finishValue(
                                    first.call(
                                            () ->
                                                    client.completeRaw(
                                                            request("first"), "test-key"))));
                    assertEquals(2, channels.size(), "TCP failover must create another channel");
                    await().atMost(WAIT).until(() -> channels.getFirst().closeFuture().isDone());
                    assertFalse(channels.getFirst().isOpen());
                    var successful = channels.getLast();
                    assertNotSame(channels.getFirst(), successful);
                    assertEquals(1, requestChannels.size());
                    assertSame(successful, requestChannels.getFirst());
                    assertTrue(successful.isOpen());
                    assertFalse(successful.closeFuture().isDone());
                    available(runner);

                    var second = new ChatExecutionBoundary(runner).admit(ANCHOR);
                    assertEquals(
                            "second complete response",
                            second.finishValue(
                                    second.call(
                                            () ->
                                                    client.completeRaw(
                                                            request("second"), "test-key"))));
                    available(runner);
                    assertEquals(2, channels.size(), "a successful channel remains reusable");
                    assertEquals(2, requestChannels.size());
                    assertSame(successful, requestChannels.getLast());
                    assertTrue(successful.isOpen());
                    assertFalse(successful.closeFuture().isDone());
                    assertEquals(
                            1, resolver.calls.get(), "the second HTTP reuses the pooled socket");
                    assertEquals(2, server.getRequestCount());
                    var firstHttp = server.takeRequest(3, TimeUnit.SECONDS);
                    var secondHttp = server.takeRequest(3, TimeUnit.SECONDS);
                    assertNotNull(firstHttp);
                    assertNotNull(secondHttp);
                    assertEquals(0, firstHttp.getSequenceNumber());
                    assertEquals(1, secondHttp.getSequenceNumber());
                } finally {
                    client.destroy();
                }
            }
        } finally {
            provider.disposeLater().block(WAIT);
        }
    }

    @ParameterizedTest(name = "deadline={0}")
    @ValueSource(booleans = {false, true})
    void stoppingBeforeTheSecondInitHookReturnsWaitsForEveryActualChannel(boolean deadline)
            throws Exception {
        var loopback = InetAddress.getLoopbackAddress();
        var channels = new CopyOnWriteArrayList<Channel>();
        var preparedRequests = new AtomicInteger();
        var secondInitEntered = new CountDownLatch(1);
        var releaseSecondInit = new CountDownLatch(1);
        var hookFailures = new CopyOnWriteArrayList<Throwable>();
        var provider = pool();
        try (var server = new MockWebServer();
                var caller = Executors.newSingleThreadExecutor();
                var runner = runner()) {
            server.start(loopback, 0);
            var refused = closedAddress(loopback);
            var working = new InetSocketAddress(loopback, server.getPort());
            try (var resolver = new TwoAddressResolver(refused, working)) {
                var client =
                        new OpenAiCompatibleChatClient(
                                settings(server),
                                provider,
                                http ->
                                        http.resolver(resolver)
                                                .doOnChannelInit(
                                                        (observer, channel, address) -> {
                                                            channels.add(channel);
                                                            if (channels.size() != 2) return;
                                                            // The client's tracking init hook is
                                                            // appended after this customization.
                                                            // Cancellation therefore wins before
                                                            // that tracker sees the next attempt.
                                                            secondInitEntered.countDown();
                                                            try {
                                                                if (!releaseSecondInit.await(
                                                                        15, TimeUnit.SECONDS)) {
                                                                    var failure =
                                                                            new AssertionError(
                                                                                    "Second init hook was not released");
                                                                    hookFailures.add(failure);
                                                                    throw failure;
                                                                }
                                                            } catch (InterruptedException failure) {
                                                                hookFailures.add(failure);
                                                                Thread.currentThread().interrupt();
                                                                throw new IllegalStateException(
                                                                        "Second init interrupted",
                                                                        failure);
                                                            }
                                                        })
                                                .doOnRequest(
                                                        (request, connection) ->
                                                                preparedRequests
                                                                        .incrementAndGet()));
                try {
                    var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
                    var result =
                            caller.submit(
                                    () ->
                                            assertThrows(
                                                    TaskDeadlineExceededException.class,
                                                    () ->
                                                            lease.call(
                                                                    () ->
                                                                            client.completeRaw(
                                                                                    request(
                                                                                            "stopped"),
                                                                                    "test-key"))));
                    assertTrue(
                            secondInitEntered.await(5, TimeUnit.SECONDS),
                            "the real refused connection must reach a second channel attempt");
                    assertEquals(2, channels.size());
                    await().atMost(WAIT).until(() -> channels.getFirst().closeFuture().isDone());
                    assertFalse(channels.getFirst().isOpen());
                    assertTrue(channels.getLast().isOpen());
                    assertFalse(channels.getLast().closeFuture().isDone());
                    unavailable(runner);

                    if (deadline) lease.control().expire();
                    else lease.cancel();
                    assertEquals(
                            deadline
                                    ? TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED
                                    : TaskDeadlineExceededException.Reason.CLIENT_CANCELLED,
                            result.get(3, TimeUnit.SECONDS).reason());
                    // The first socket has closed, but the second init callback is still active.
                    unavailable(runner);
                    assertFalse(channels.getLast().closeFuture().isDone());
                    assertEquals(0, preparedRequests.get());
                    assertEquals(0, server.getRequestCount());

                    releaseSecondInit.countDown();
                    await().atMost(WAIT)
                            .until(
                                    () ->
                                            channels.stream()
                                                    .allMatch(
                                                            channel ->
                                                                    channel.closeFuture()
                                                                            .isDone()));
                    available(runner);
                    assertTrue(hookFailures.isEmpty());
                    assertEquals(2, channels.size(), "no implicit HTTP replay may add an attempt");
                    assertTrue(channels.stream().noneMatch(Channel::isOpen));
                    assertEquals(1, resolver.calls.get());
                    assertEquals(0, preparedRequests.get(), "late init must not prepare HTTP");
                    assertEquals(0, server.getRequestCount());
                } finally {
                    releaseSecondInit.countDown();
                    client.destroy();
                }
            }
        } finally {
            releaseSecondInit.countDown();
            provider.disposeLater().block(WAIT);
        }
    }

    private static InetSocketAddress closedAddress(InetAddress loopback) throws IOException {
        // Reserve an actual ephemeral port while the server is already listening, then close it.
        // The first connection must fail in TCP; no channel or acquisition result is mocked.
        try (var reservation = new ServerSocket(0, 1, loopback)) {
            return new InetSocketAddress(loopback, reservation.getLocalPort());
        }
    }

    private static ConnectionProvider pool() {
        return ConnectionProvider.builder("native-multi-address-" + UUID.randomUUID())
                .maxConnections(1)
                .pendingAcquireMaxCount(1)
                .build();
    }

    private static AiAssistantProperties settings(MockWebServer server) {
        var properties = new AiAssistantProperties();
        properties.setBaseUrl("http://" + HOST + ":" + server.getPort() + "/v1");
        properties.setTimeoutSeconds(30);
        properties.setLlmMaxRetries(0);
        return properties;
    }

    private static ObjectNode request(String model) {
        var request = new ObjectMapper().createObjectNode().put("model", model);
        request.putArray("messages").addObject().put("role", "user").put("content", "question");
        return request;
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

    private static void unavailable(TaskExecutionRunner runner) {
        assertThrows(
                RejectedExecutionException.class,
                () -> new ChatExecutionBoundary(runner).admit(ANCHOR),
                "a closed first attempt cannot release an unfinished multi-address acquisition");
    }

    private static void available(TaskExecutionRunner runner) {
        await().atMost(WAIT)
                .ignoreException(RejectedExecutionException.class)
                .untilAsserted(
                        () -> {
                            var probe = new ChatExecutionBoundary(runner).admit(ANCHOR);
                            probe.finishValue("probe complete");
                        });
    }

    private static final class TwoAddressResolver extends AddressResolverGroup<InetSocketAddress> {
        final AtomicInteger calls = new AtomicInteger();
        private final List<InetSocketAddress> addresses;

        TwoAddressResolver(InetSocketAddress refused, InetSocketAddress working) {
            addresses = List.of(refused, working);
        }

        @Override
        protected AddressResolver<InetSocketAddress> newResolver(EventExecutor executor) {
            return new AbstractAddressResolver<>(executor, InetSocketAddress.class) {
                @Override
                protected boolean doIsResolved(InetSocketAddress address) {
                    return !address.isUnresolved();
                }

                @Override
                protected void doResolve(
                        InetSocketAddress address, Promise<InetSocketAddress> promise) {
                    promise.tryFailure(
                            new AssertionError("Expected actual multi-address resolveAll"));
                }

                @Override
                protected void doResolveAll(
                        InetSocketAddress address, Promise<List<InetSocketAddress>> promise) {
                    calls.incrementAndGet();
                    if (!HOST.equals(address.getHostString()))
                        promise.tryFailure(new AssertionError("Unexpected resolver host"));
                    else promise.trySuccess(addresses);
                }
            };
        }
    }
}
