package com.aiassistant.service.llm;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.config.TaskExecutionProperties;
import com.aiassistant.execution.ChatExecutionBoundary;
import com.aiassistant.execution.TaskDeadlineExceededException;
import com.aiassistant.execution.TaskExecutionRunner;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.resolver.AddressResolverGroup;
import java.net.SocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;
import reactor.netty.Connection;
import reactor.netty.ConnectionObserver;
import reactor.netty.resources.ConnectionProvider;
import reactor.netty.transport.TransportConfig;
import reactor.util.context.Context;

/** Hold the real pool between delivering the connection and forwarding its HTTP start signal. */
class NativeChatHttpAcquisitionRaceTest {
    private static final Instant ANCHOR = Instant.parse("2026-12-08T00:00:00Z");

    @ParameterizedTest(name = "deadline={0}")
    @ValueSource(booleans = {false, true})
    void cancellingAnAlreadyDeliveredConnectionCannotReturnItToThePoolOrStartLateHttp(
            boolean deadline) throws Exception {
        var provider = new BeforeConfiguredProvider();
        var settings = new TaskExecutionProperties();
        settings.setEnabled(true);
        settings.setChatEnabled(true);
        settings.setWorkers(1);
        settings.setQueueCapacity(0);
        settings.setTimeout(Duration.ofSeconds(30));
        try (var server = new MockWebServer();
                var callers = Executors.newSingleThreadExecutor();
                var runner = new TaskExecutionRunner(settings)) {
            server.start();
            var properties = new AiAssistantProperties();
            properties.setBaseUrl(server.url("/v1").toString());
            properties.setTimeoutSeconds(30);
            properties.setLlmMaxRetries(0);
            var client =
                    new OpenAiCompatibleChatClient(properties, provider, UnaryOperator.identity());
            try {
                var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
                var request = new ObjectMapper().createObjectNode().put("model", "cancelled");
                request.putArray("messages").addObject().put("role", "user").put("content", "q");
                var result =
                        callers.submit(
                                () ->
                                        assertThrows(
                                                TaskDeadlineExceededException.class,
                                                () ->
                                                        lease.call(
                                                                () ->
                                                                        client.completeRaw(
                                                                                request, "key"))));
                assertTrue(provider.configured.await(5, TimeUnit.SECONDS));
                var channel = provider.delivered.get().channel();
                assertTrue(channel.isActive());
                assertEquals(0, server.getRequestCount());
                if (deadline) lease.control().expire();
                else lease.cancel();
                assertEquals(
                        deadline
                                ? TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED
                                : TaskDeadlineExceededException.Reason.CLIENT_CANCELLED,
                        result.get(3, TimeUnit.SECONDS).reason());
                assertThrows(
                        RejectedExecutionException.class,
                        () -> new ChatExecutionBoundary(runner).admit(ANCHOR));
                assertFalse(channel.closeFuture().isDone(), "the actual IO loop is still held");
                assertEquals(0, server.getRequestCount());

                provider.allow.countDown();
                await().atMost(Duration.ofSeconds(5)).until(() -> channel.closeFuture().isDone());
                await().atMost(Duration.ofSeconds(5))
                        .until(
                                () -> {
                                    try {
                                        var next = new ChatExecutionBoundary(runner).admit(ANCHOR);
                                        next.finishValue("closed acquisition");
                                        return true;
                                    } catch (RejectedExecutionException stillOwned) {
                                        return false;
                                    }
                                });
                assertEquals(0, server.getRequestCount(), "cancelled CONFIGURED cannot start HTTP");

                server.enqueue(new MockResponse().setBody("next response"));
                var next = new ChatExecutionBoundary(runner).admit(ANCHOR);
                assertEquals(
                        "next response",
                        next.finishValue(next.call(() -> client.completeRaw(request, "key"))));
                assertEquals(1, server.getRequestCount());
                assertEquals(0, server.takeRequest(3, TimeUnit.SECONDS).getSequenceNumber());
            } finally {
                provider.allow.countDown();
                client.destroy();
            }
        } finally {
            provider.allow.countDown();
            provider.disposeLater().block(Duration.ofSeconds(5));
        }
    }

    private static final class BeforeConfiguredProvider implements ConnectionProvider {
        private final ConnectionProvider pool = ConnectionProvider.create("configured-race", 1);
        private final AtomicBoolean first = new AtomicBoolean(true);
        final CountDownLatch configured = new CountDownLatch(1);
        final CountDownLatch allow = new CountDownLatch(1);
        final AtomicReference<Connection> delivered = new AtomicReference<>();

        @Override
        public Mono<? extends Connection> acquire(
                TransportConfig config,
                ConnectionObserver observer,
                Supplier<? extends SocketAddress> address,
                AddressResolverGroup<?> resolver) {
            return pool.acquire(
                    config,
                    new ConnectionObserver() {
                        @Override
                        public Context currentContext() {
                            return observer.currentContext();
                        }

                        @Override
                        public void onStateChange(Connection connection, State state) {
                            if (state == State.CONFIGURED && first.compareAndSet(true, false)) {
                                delivered.set(connection);
                                configured.countDown();
                                try {
                                    if (!allow.await(10, TimeUnit.SECONDS))
                                        throw new AssertionError("release CONFIGURED test gate");
                                } catch (InterruptedException interrupted) {
                                    Thread.currentThread().interrupt();
                                    throw new AssertionError(interrupted);
                                }
                            }
                            observer.onStateChange(connection, state);
                        }

                        @Override
                        public void onUncaughtException(Connection connection, Throwable failure) {
                            observer.onUncaughtException(connection, failure);
                        }
                    },
                    address,
                    resolver);
        }

        @Override
        public Mono<Void> disposeLater() {
            return pool.disposeLater();
        }
    }
}
