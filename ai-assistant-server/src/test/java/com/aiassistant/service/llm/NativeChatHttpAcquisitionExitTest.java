package com.aiassistant.service.llm;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.config.TaskExecutionProperties;
import com.aiassistant.execution.ChatExecutionBoundary;
import com.aiassistant.execution.ChatTaskLease;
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
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.netty.resources.ConnectionPoolMetrics;
import reactor.netty.resources.ConnectionProvider;

/**
 * Actual client, runner, resolver promises, channels and a shared one-connection pool. Acquisition
 * completion, logical cancellation and socket closure are observed separately.
 */
class NativeChatHttpAcquisitionExitTest {
    private static final Instant ANCHOR = Instant.parse("2026-12-08T00:00:00Z");
    private static final Duration WAIT = Duration.ofSeconds(5);

    @ParameterizedTest(name = "deadline={0}, resolutionSucceeds={1}")
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void cancelledResolutionRetainsAdmissionUntilTheActualAcquisitionAndChannelsExit(
            boolean deadline, boolean resolutionSucceeds) throws Exception {
        var channels = new CopyOnWriteArrayList<Channel>();
        var preparedRequests = new AtomicInteger();
        var channelCreated = new CountDownLatch(1);
        try (var server = new MockWebServer();
                var resolver = new HeldResolverGroup();
                var caller = Executors.newSingleThreadExecutor();
                var runner = runner(1)) {
            server.start();
            var settings = settings(server);
            // This name is resolved exclusively by HeldResolverGroup, never public DNS.
            settings.setBaseUrl("http://native-acquisition-exit.test:" + server.getPort() + "/v1");
            var client =
                    new OpenAiCompatibleChatClient(
                            settings,
                            http ->
                                    http.resolver(resolver)
                                            .doOnChannelInit(
                                                    (observer, channel, address) -> {
                                                        channels.add(channel);
                                                        channelCreated.countDown();
                                                    })
                                            .doOnRequest(
                                                    (request, connection) ->
                                                            preparedRequests.incrementAndGet()));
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
                                                                                        "cancelled"),
                                                                                "test-key"))));
                reached(channelCreated);
                reached(resolver.entered);
                var resolution = resolver.pending.get();
                assertNotNull(resolution);
                assertEquals(1, channels.size());
                assertFalse(resolution.isDone());
                stop(lease, deadline);
                assertReason(deadline, result.get(3, TimeUnit.SECONDS));

                await().atMost(WAIT).until(() -> channels.getFirst().closeFuture().isDone());
                assertFalse(channels.getFirst().isOpen());
                assertFalse(resolution.isDone(), "early channel closure does not finish DNS");
                assertFalse(resolution.isCancelled(), "the real acquisition is still observed");
                unavailable(runner);
                assertEquals(0, preparedRequests.get());
                assertEquals(0, server.getRequestCount());

                var settled = new CountDownLatch(1);
                resolution.addListener(ignored -> settled.countDown());
                if (resolutionSucceeds) {
                    assertTrue(
                            resolution.trySuccess(
                                    List.of(
                                            new InetSocketAddress(
                                                    InetAddress.getLoopbackAddress(),
                                                    server.getPort()))));
                } else {
                    assertTrue(
                            resolution.tryFailure(
                                    new UnknownHostException(
                                            "controlled actual resolution failure")));
                }
                reached(settled);
                assertEquals(resolutionSucceeds, resolution.isSuccess());
                assertFalse(resolution.isCancelled());
                available(runner, 1);
                assertTrue(channels.stream().allMatch(channel -> channel.closeFuture().isDone()));
                assertTrue(channels.stream().noneMatch(Channel::isOpen));
                assertEquals(0, preparedRequests.get(), "late DNS must not start an HTTP request");
                assertEquals(0, server.getRequestCount());
            } finally {
                resolver.finishPending();
                client.destroy();
            }
        }
    }

    @ParameterizedTest(name = "deadline={0}")
    @ValueSource(booleans = {false, true})
    void cancelledPoolWaiterDoesNotKillTheBorrowerOrSendALateHttpRequest(boolean deadline)
            throws Exception {
        var metrics = new PoolMetrics();
        var provider = singleConnectionPool(metrics);
        var channels = new CopyOnWriteArrayList<Channel>();
        var firstEntered = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        try (var server = new MockWebServer();
                var callers = Executors.newFixedThreadPool(2);
                var runner = runner(2)) {
            server.setDispatcher(
                    new Dispatcher() {
                        @Override
                        public MockResponse dispatch(RecordedRequest request)
                                throws InterruptedException {
                            var body = request.getBody().clone().readUtf8();
                            if (body.contains("\"model\":\"first\"")) {
                                firstEntered.countDown();
                                if (!releaseFirst.await(15, TimeUnit.SECONDS))
                                    return new MockResponse().setResponseCode(504);
                                return new MockResponse().setBody("complete first response");
                            }
                            if (body.contains("\"model\":\"third\""))
                                return new MockResponse().setBody("third response");
                            return new MockResponse()
                                    .setResponseCode(500)
                                    .setBody("a cancelled waiter must not reach HTTP");
                        }
                    });
            server.start();
            var client =
                    new OpenAiCompatibleChatClient(
                            settings(server),
                            provider,
                            http ->
                                    http.doOnRequest(
                                            (request, connection) ->
                                                    channels.add(connection.channel())));
            try {
                var first = new ChatExecutionBoundary(runner).admit(ANCHOR);
                var firstResult =
                        callers.submit(
                                () ->
                                        first.finishValue(
                                                first.call(
                                                        () ->
                                                                client.completeRaw(
                                                                        request("first"),
                                                                        "test-key"))));
                reached(firstEntered);
                assertEquals(1, channels.size());
                var originalChannel = channels.getFirst();
                var second = new ChatExecutionBoundary(runner).admit(ANCHOR);
                var secondResult =
                        callers.submit(
                                () ->
                                        assertThrows(
                                                TaskDeadlineExceededException.class,
                                                () ->
                                                        second.call(
                                                                () ->
                                                                        client.completeRaw(
                                                                                request(
                                                                                        "cancelled"),
                                                                                "test-key"))));
                await().atMost(WAIT).until(() -> metrics.pending() == 1);
                assertEquals(1, metrics.current.get().acquiredSize());
                unavailable(runner);

                stop(second, deadline);
                assertReason(deadline, secondResult.get(3, TimeUnit.SECONDS));
                assertEquals(1, metrics.pending(), "cancelled acquire awaits its natural result");
                unavailable(runner);
                assertTrue(originalChannel.isOpen(), "a pool waiter cannot close the borrower");
                assertFalse(originalChannel.closeFuture().isDone());
                assertFalse(firstResult.isDone(), "the first response is still deliberately held");
                assertEquals(1, channels.size(), "the cancelled waiter did not prepare HTTP");
                assertEquals(1, server.getRequestCount());

                releaseFirst.countDown();
                assertEquals("complete first response", firstResult.get(5, TimeUnit.SECONDS));
                await().atMost(WAIT).until(() -> originalChannel.closeFuture().isDone());
                await().atMost(WAIT).until(() -> metrics.pending() == 0);
                available(runner, 2);
                assertEquals(1, server.getRequestCount(), "late acquisition is closed before HTTP");
                assertEquals(1, channels.size());

                var third = new ChatExecutionBoundary(runner).admit(ANCHOR);
                assertEquals(
                        "third response",
                        third.finishValue(
                                third.call(
                                        () -> client.completeRaw(request("third"), "test-key"))));
                available(runner, 2);
                assertEquals(2, channels.size());
                assertNotSame(originalChannel, channels.getLast());
                assertTrue(channels.getLast().isOpen());
                assertFalse(channels.getLast().closeFuture().isDone());
                assertEquals(2, server.getRequestCount());
                var firstHttp = server.takeRequest(3, TimeUnit.SECONDS);
                var thirdHttp = server.takeRequest(3, TimeUnit.SECONDS);
                assertNotNull(firstHttp);
                assertNotNull(thirdHttp);
                assertTrue(firstHttp.getBody().readUtf8().contains("\"model\":\"first\""));
                assertTrue(thirdHttp.getBody().readUtf8().contains("\"model\":\"third\""));
                assertEquals(
                        0, thirdHttp.getSequenceNumber(), "the old borrowed channel was closed");
            } finally {
                releaseFirst.countDown();
                client.destroy();
            }
        } finally {
            releaseFirst.countDown();
            provider.disposeLater().block(WAIT);
        }
    }

    @Test
    void threeSuccessfulRequestsUseTheSameSharedPoolChannel() throws Exception {
        var provider = singleConnectionPool(new PoolMetrics());
        var channels = new CopyOnWriteArrayList<Channel>();
        try (var server = new MockWebServer();
                var runner = runner(1)) {
            server.start();
            var client =
                    new OpenAiCompatibleChatClient(
                            settings(server),
                            provider,
                            http ->
                                    http.doOnRequest(
                                            (request, connection) ->
                                                    channels.add(connection.channel())));
            try {
                for (int index = 0; index < 3; index++) {
                    var expected = "complete response " + index;
                    server.enqueue(new MockResponse().setBody(expected));
                    var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
                    assertEquals(
                            expected,
                            lease.finishValue(
                                    lease.call(
                                            () ->
                                                    client.completeRaw(
                                                            request(expected), "test-key"))));
                    available(runner, 1);
                    var sent = server.takeRequest(3, TimeUnit.SECONDS);
                    assertNotNull(sent);
                    assertEquals(index, sent.getSequenceNumber());
                    assertTrue(channels.getFirst().isOpen());
                    assertFalse(channels.getFirst().closeFuture().isDone());
                }
                assertEquals(3, server.getRequestCount());
                assertEquals(3, channels.size());
                assertTrue(channels.stream().allMatch(channel -> channel == channels.getFirst()));
            } finally {
                client.destroy();
            }
        } finally {
            provider.disposeLater().block(WAIT);
        }
    }

    private static ConnectionProvider singleConnectionPool(PoolMetrics metrics) {
        return ConnectionProvider.builder("native-acquisition-exit-" + UUID.randomUUID())
                .maxConnections(1)
                .pendingAcquireMaxCount(2)
                .pendingAcquireTimeout(Duration.ofSeconds(20))
                .metrics(true, () -> metrics)
                .build();
    }

    private static void reached(CountDownLatch latch) throws InterruptedException {
        assertTrue(
                latch.await(5, TimeUnit.SECONDS), "expected real acquisition boundary not reached");
    }

    private static void stop(ChatTaskLease lease, boolean deadline) {
        if (deadline) lease.control().expire();
        else lease.cancel();
    }

    private static void assertReason(boolean deadline, TaskDeadlineExceededException failure) {
        assertEquals(
                deadline
                        ? TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED
                        : TaskDeadlineExceededException.Reason.CLIENT_CANCELLED,
                failure.reason());
    }

    private static void unavailable(TaskExecutionRunner runner) {
        assertThrows(
                RejectedExecutionException.class,
                () -> new ChatExecutionBoundary(runner).admit(ANCHOR),
                "unsettled physical acquisition must retain admission");
    }

    private static void available(TaskExecutionRunner runner, int capacity) {
        // Acquire every slot together: one free slot would not prove both pool-test leases exited.
        await().atMost(WAIT)
                .until(
                        () -> {
                            var probes = new ArrayList<ChatTaskLease>();
                            try {
                                for (int index = 0; index < capacity; index++)
                                    probes.add(new ChatExecutionBoundary(runner).admit(ANCHOR));
                                return true;
                            } catch (RejectedExecutionException stillOwned) {
                                return false;
                            } finally {
                                for (var probe : probes)
                                    probe.finishValue("capacity probe complete");
                            }
                        });
    }

    private static TaskExecutionRunner runner(int workers) {
        var properties = new TaskExecutionProperties();
        properties.setEnabled(true);
        properties.setChatEnabled(true);
        properties.setTimeout(Duration.ofSeconds(30));
        properties.setWorkers(workers);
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

    private static ObjectNode request(String model) {
        var request = new ObjectMapper().createObjectNode().put("model", model);
        request.putArray("messages").addObject().put("role", "user").put("content", "question");
        return request;
    }

    private static final class PoolMetrics implements ConnectionProvider.MeterRegistrar {
        final AtomicReference<ConnectionPoolMetrics> current = new AtomicReference<>();

        @Override
        public void registerMetrics(
                String poolName,
                String id,
                SocketAddress remoteAddress,
                ConnectionPoolMetrics metrics) {
            current.set(metrics);
        }

        int pending() {
            var metrics = current.get();
            return metrics == null ? -1 : metrics.pendingAcquireSize();
        }
    }

    private static final class HeldResolverGroup extends AddressResolverGroup<InetSocketAddress> {
        final AtomicReference<Promise<List<InetSocketAddress>>> pending = new AtomicReference<>();
        final CountDownLatch entered = new CountDownLatch(1);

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
                            new AssertionError("Native acquisition must call resolveAll"));
                }

                @Override
                protected void doResolveAll(
                        InetSocketAddress address, Promise<List<InetSocketAddress>> promise) {
                    if (!"native-acquisition-exit.test".equals(address.getHostString())
                            || !pending.compareAndSet(null, promise)) {
                        promise.tryFailure(new AssertionError("Unexpected or repeated resolution"));
                        return;
                    }
                    entered.countDown();
                }
            };
        }

        void finishPending() {
            var promise = pending.get();
            if (promise != null) promise.tryFailure(new UnknownHostException("Test cleanup"));
        }
    }
}
