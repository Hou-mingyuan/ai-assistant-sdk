package com.aiassistant.service.llm;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.config.TaskExecutionProperties;
import com.aiassistant.execution.ChatExecutionBoundary;
import com.aiassistant.execution.TaskDeadlineExceededException;
import com.aiassistant.execution.TaskExecutionRunner;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.channel.Channel;
import io.netty.resolver.AbstractAddressResolver;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Promise;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A real native connector and channel with a controlled, still-pending Netty resolution future. */
class NativeChatHttpAcquisitionTest {
    private static final Instant ANCHOR = Instant.parse("2026-12-08T00:00:00Z");

    @ParameterizedTest(name = "deadline={0}")
    @ValueSource(booleans = {false, true})
    void closedEarlyChannelDoesNotReturnAdmissionWhileResolutionRemainsPending(boolean deadline)
            throws Exception {
        var channels = new java.util.concurrent.CopyOnWriteArrayList<Channel>();
        var preparedRequests = new AtomicInteger();
        var channelCreated = new CountDownLatch(1);
        try (var server = new MockWebServer();
                var resolver = new HeldResolverGroup();
                var worker = Executors.newSingleThreadExecutor();
                var runner = runner()) {
            server.start();
            var properties = new AiAssistantProperties();
            // This name never reaches public DNS. HeldResolverGroup supplies only a loopback
            // result.
            properties.setBaseUrl("http://native-held-resolution.test:" + server.getPort() + "/v1");
            properties.setTimeoutSeconds(30);
            properties.setLlmMaxRetries(0);
            var client =
                    new OpenAiCompatibleChatClient(
                            properties,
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
                var request = new ObjectMapper().createObjectNode().put("model", "controlled-dns");
                request.putArray("messages")
                        .addObject()
                        .put("role", "user")
                        .put("content", "question");
                var pending =
                        worker.submit(
                                () ->
                                        assertThrows(
                                                TaskDeadlineExceededException.class,
                                                () ->
                                                        lease.call(
                                                                () ->
                                                                        client.completeRaw(
                                                                                request,
                                                                                "test-key"))));
                reached(channelCreated);
                reached(resolver.entered);
                assertEquals(1, channels.size());
                var resolution = resolver.pending.get();
                assertNotNull(resolution);
                assertFalse(resolution.isDone());
                assertEquals(0, preparedRequests.get());
                assertEquals(0, server.getRequestCount());

                if (deadline) lease.control().expire();
                else lease.cancel();
                assertEquals(
                        deadline
                                ? TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED
                                : TaskDeadlineExceededException.Reason.CLIENT_CANCELLED,
                        pending.get(3, TimeUnit.SECONDS).reason());
                await().atMost(Duration.ofSeconds(3))
                        .until(() -> channels.getFirst().closeFuture().isDone());
                assertFalse(channels.getFirst().isOpen());
                assertFalse(
                        resolution.isDone(), "closing the early socket does not settle resolveAll");
                assertFalse(resolution.isCancelled());
                unavailable(runner);

                var completed = new CountDownLatch(1);
                resolution.addListener(ignored -> completed.countDown());
                assertTrue(
                        resolution.trySuccess(
                                List.of(
                                        new InetSocketAddress(
                                                InetAddress.getLoopbackAddress(),
                                                server.getPort()))));
                reached(completed);
                assertTrue(resolution.isSuccess(), "the actual resolution future was completed");
                // DNS completion must flow through the actual acquire terminal and socket cleanup.
                // The independent acquisition observer now supplies that previously missing
                // receipt.
                await().atMost(Duration.ofSeconds(3))
                        .until(
                                () -> {
                                    try {
                                        var next = new ChatExecutionBoundary(runner).admit(ANCHOR);
                                        next.finishValue("acquisition actually exited");
                                        return true;
                                    } catch (RejectedExecutionException stillOwned) {
                                        return false;
                                    }
                                });
                assertTrue(channels.stream().allMatch(c -> c.closeFuture().isDone()));
                assertEquals(0, preparedRequests.get());
                assertEquals(0, server.getRequestCount());
            } finally {
                resolver.finishPending();
                client.destroy();
            }
        }
    }

    private static void reached(CountDownLatch latch) throws InterruptedException {
        assertTrue(
                latch.await(5, TimeUnit.SECONDS), "expected acquisition boundary was not reached");
    }

    private static void unavailable(TaskExecutionRunner runner) {
        assertThrows(
                RejectedExecutionException.class,
                () -> new ChatExecutionBoundary(runner).admit(ANCHOR),
                "a closed pre-request channel must not return the single admission");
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
                    promise.setFailure(
                            new AssertionError("Native acquisition must call resolveAll"));
                }

                @Override
                protected void doResolveAll(
                        InetSocketAddress address, Promise<List<InetSocketAddress>> promise) {
                    if (!"native-held-resolution.test".equals(address.getHostString())
                            || !pending.compareAndSet(null, promise)) {
                        promise.setFailure(new AssertionError("Unexpected or repeated resolution"));
                        return;
                    }
                    entered.countDown();
                }
            };
        }

        void finishPending() {
            var promise = pending.get();
            if (promise != null)
                promise.tryFailure(new java.net.UnknownHostException("Test cleanup"));
        }
    }
}
