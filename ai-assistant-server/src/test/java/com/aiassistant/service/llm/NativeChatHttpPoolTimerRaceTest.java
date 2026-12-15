package com.aiassistant.service.llm;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.config.TaskExecutionProperties;
import com.aiassistant.execution.ChatExecutionBoundary;
import com.aiassistant.execution.ChatTaskLease;
import com.aiassistant.execution.TaskExecutionRunner;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;
import reactor.netty.resources.ConnectionPoolMetrics;
import reactor.netty.resources.ConnectionProvider;

/**
 * A real pool timeout can win immediately before the drain thread starts an allocator. The timeout
 * is not an acquisition exit receipt; this test deliberately requires conservative retention even
 * after the subsequently created channel and resolver have finished. Complete reclamation of this
 * timeout race remains unsupported.
 */
class NativeChatHttpPoolTimerRaceTest {
    private static final Instant ANCHOR = Instant.parse("2026-12-08T00:00:00Z");
    private static final Duration WAIT = Duration.ofSeconds(5);

    @Test
    void realPendingTimerCanFailBeforeLateAllocationAndCannotReturnItsAdmission() throws Exception {
        var metrics = new PoolMetrics();
        var timerRegistered = new CountDownLatch(1);
        var timeoutReturned = new AtomicBoolean();
        var timerCalls = new AtomicInteger();
        var provider =
                ConnectionProvider.builder("native-timer-race-" + UUID.randomUUID())
                        .maxConnections(1)
                        .pendingAcquireMaxCount(2)
                        .pendingAcquireTimeout(Duration.ofSeconds(20))
                        .metrics(true, () -> metrics)
                        .pendingAcquireTimer(
                                (timeout, delay) -> {
                                    timerRegistered.countDown();
                                    var fired = new AtomicBoolean();
                                    // stopPendingCountdown disposes this task after checking the
                                    // borrower's cancelled flag but before starting allocation.
                                    // Calling the actual pool Runnable here fixes the ordering of
                                    // an already-running timer; no acquire result is fabricated.
                                    return () -> {
                                        if (fired.compareAndSet(false, true)) {
                                            timerCalls.incrementAndGet();
                                            timeout.run();
                                            timeoutReturned.set(true);
                                        }
                                    };
                                })
                        .build();
        var channels = new CopyOnWriteArrayList<Channel>();
        var closeGate = new CloseGate();
        var lateChannelObservedAfterTimeout = new AtomicBoolean();
        var lateResolveObservedAfterTimeout = new AtomicBoolean();
        var preparedRequests = new AtomicInteger();
        var firstEntered = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        try (var server = new MockWebServer();
                var resolver = new FirstImmediateThenHeldResolver();
                var callers = Executors.newFixedThreadPool(2);
                var runner = runner()) {
            server.setDispatcher(
                    new Dispatcher() {
                        @Override
                        public MockResponse dispatch(RecordedRequest request)
                                throws InterruptedException {
                            firstEntered.countDown();
                            if (!releaseFirst.await(15, TimeUnit.SECONDS))
                                return new MockResponse().setResponseCode(504);
                            // Closing this borrower returns an allocation permit. The pending
                            // request must take the allocator path, rather than reuse its socket.
                            return new MockResponse()
                                    .setHeader("Connection", "close")
                                    .setBody("complete first response");
                        }
                    });
            server.start();
            resolver.port = server.getPort();
            resolver.timeoutReturned = timeoutReturned;
            resolver.lateResolveObservedAfterTimeout = lateResolveObservedAfterTimeout;
            var settings = new AiAssistantProperties();
            settings.setBaseUrl("http://native-pool-timer-race.test:" + server.getPort() + "/v1");
            settings.setTimeoutSeconds(30);
            settings.setLlmMaxRetries(0);
            var client =
                    new OpenAiCompatibleChatClient(
                            settings,
                            provider,
                            http ->
                                    http.resolver(resolver)
                                            .doOnChannelInit(
                                                    (observer, channel, address) -> {
                                                        channels.add(channel);
                                                        if (channels.size() == 2) {
                                                            lateChannelObservedAfterTimeout.set(
                                                                    timeoutReturned.get());
                                                            // The real close future is held so
                                                            // late DNS can also be observed before
                                                            // cleanup, even if tracking immediately
                                                            // requests that the channel close.
                                                            channel.pipeline()
                                                                    .addFirst(
                                                                            "hold-late-close",
                                                                            closeGate);
                                                        }
                                                    })
                                            .doOnRequest(
                                                    (request, connection) ->
                                                            preparedRequests.incrementAndGet()));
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
                assertEquals(1, preparedRequests.get());
                assertEquals(1, channels.size());

                var second = new ChatExecutionBoundary(runner).admit(ANCHOR);
                var secondResult =
                        callers.submit(
                                () ->
                                        assertThrows(
                                                IllegalStateException.class,
                                                () ->
                                                        second.call(
                                                                () ->
                                                                        client.completeRaw(
                                                                                request("second"),
                                                                                "test-key"))));
                reached(timerRegistered);
                await().atMost(WAIT).until(() -> metrics.pending() == 1);
                assertFalse(timeoutReturned.get());
                assertEquals(1, channels.size());
                releaseFirst.countDown();

                assertEquals("complete first response", firstResult.get(5, TimeUnit.SECONDS));
                var failure = secondResult.get(5, TimeUnit.SECONDS);
                assertTrue(
                        hasCauseNamed(
                                failure,
                                "reactor.netty.internal.shaded.reactor.pool.PoolAcquireTimeoutException"),
                        "the actual pool timer must produce the acquisition error");
                reached(resolver.entered);
                reached(closeGate.entered);
                assertEquals(1, timerCalls.get());
                assertTrue(timeoutReturned.get());
                assertEquals(2, channels.size());
                assertTrue(lateChannelObservedAfterTimeout.get());
                assertTrue(lateResolveObservedAfterTimeout.get());
                var resolution = resolver.pending.get();
                assertNotNull(resolution);
                assertFalse(resolution.isDone());
                assertFalse(channels.getLast().closeFuture().isDone());
                onlyOneSlotAvailable(runner);
                assertEquals(1, server.getRequestCount());
                assertEquals(1, preparedRequests.get());

                closeGate.allow();
                await().atMost(WAIT)
                        .until(() -> channels.stream().allMatch(c -> c.closeFuture().isDone()));
                assertFalse(resolution.isDone(), "socket close does not settle held DNS");
                onlyOneSlotAvailable(runner);

                var resolved = new CountDownLatch(1);
                resolution.addListener(ignored -> resolved.countDown());
                assertTrue(resolution.tryFailure(new UnknownHostException("finish late DNS")));
                reached(resolved);
                // Drain the resolver's channel event loop after its actual result was delivered.
                channels.getLast().eventLoop().submit(() -> {}).get(3, TimeUnit.SECONDS);
                assertFalse(resolution.isCancelled());
                onlyOneSlotAvailable(runner);
                assertTrue(channels.stream().noneMatch(Channel::isOpen));
                assertEquals(1, preparedRequests.get(), "the late allocator must not send HTTP");
                assertEquals(1, server.getRequestCount());
            } finally {
                releaseFirst.countDown();
                closeGate.allow();
                resolver.finishPending();
                client.destroy();
            }
        } finally {
            releaseFirst.countDown();
            closeGate.allow();
            provider.disposeLater().block(WAIT);
        }
    }

    private static boolean hasCauseNamed(Throwable failure, String name) {
        for (int depth = 0; failure != null && depth < 32; depth++, failure = failure.getCause())
            if (failure.getClass().getName().equals(name)) return true;
        return false;
    }

    private static void reached(CountDownLatch latch) throws InterruptedException {
        assertTrue(latch.await(5, TimeUnit.SECONDS), "expected actual pool boundary not reached");
    }

    private static void onlyOneSlotAvailable(TaskExecutionRunner runner) {
        await().atMost(WAIT)
                .ignoreException(RejectedExecutionException.class)
                .untilAsserted(
                        () -> {
                            var probes = new ArrayList<ChatTaskLease>();
                            try {
                                probes.add(new ChatExecutionBoundary(runner).admit(ANCHOR));
                                try {
                                    probes.add(new ChatExecutionBoundary(runner).admit(ANCHOR));
                                    fail("the timed-out acquisition must still hold its admission");
                                } catch (RejectedExecutionException expected) {
                                    assertEquals(1, probes.size());
                                }
                            } finally {
                                for (var probe : probes) probe.finishValue("probe complete");
                            }
                        });
    }

    private static TaskExecutionRunner runner() {
        var properties = new TaskExecutionProperties();
        properties.setEnabled(true);
        properties.setChatEnabled(true);
        properties.setTimeout(Duration.ofSeconds(30));
        properties.setWorkers(2);
        properties.setQueueCapacity(0);
        return new TaskExecutionRunner(properties);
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
                String name,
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

    private static final class FirstImmediateThenHeldResolver
            extends AddressResolverGroup<InetSocketAddress> {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicReference<Promise<List<InetSocketAddress>>> pending = new AtomicReference<>();
        final CountDownLatch entered = new CountDownLatch(1);
        int port;
        AtomicBoolean timeoutReturned;
        AtomicBoolean lateResolveObservedAfterTimeout;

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
                    promise.tryFailure(new AssertionError("Expected actual resolveAll"));
                }

                @Override
                protected void doResolveAll(
                        InetSocketAddress address, Promise<List<InetSocketAddress>> promise) {
                    int call = calls.incrementAndGet();
                    if (!"native-pool-timer-race.test".equals(address.getHostString())) {
                        promise.tryFailure(new AssertionError("Unexpected resolution host"));
                    } else if (call == 1) {
                        promise.trySuccess(
                                List.of(
                                        new InetSocketAddress(
                                                InetAddress.getLoopbackAddress(), port)));
                    } else if (call == 2 && pending.compareAndSet(null, promise)) {
                        lateResolveObservedAfterTimeout.set(timeoutReturned.get());
                        entered.countDown();
                    } else {
                        promise.tryFailure(new AssertionError("Unexpected additional allocation"));
                    }
                }
            };
        }

        void finishPending() {
            var promise = pending.get();
            if (promise != null) promise.tryFailure(new UnknownHostException("Test cleanup"));
        }
    }

    private static final class CloseGate extends ChannelOutboundHandlerAdapter {
        final CountDownLatch entered = new CountDownLatch(1);
        private final List<ChannelPromise> promises = new ArrayList<>();
        private ChannelHandlerContext context;
        private boolean allowed;

        @Override
        public synchronized void close(ChannelHandlerContext value, ChannelPromise promise) {
            if (allowed) value.close(promise);
            else {
                context = value;
                promises.add(promise);
                entered.countDown();
            }
        }

        synchronized void allow() {
            allowed = true;
            if (context == null || promises.isEmpty()) return;
            var current = context;
            var pending = List.copyOf(promises);
            promises.clear();
            current.executor().execute(() -> pending.forEach(current::close));
        }
    }
}
