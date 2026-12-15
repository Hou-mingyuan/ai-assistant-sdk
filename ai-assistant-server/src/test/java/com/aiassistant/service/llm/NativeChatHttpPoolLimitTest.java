package com.aiassistant.service.llm;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.config.TaskExecutionProperties;
import com.aiassistant.execution.ChatExecutionBoundary;
import com.aiassistant.execution.ChatTaskLease;
import com.aiassistant.execution.TaskExecutionRunner;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;
import reactor.netty.resources.ConnectionPoolMetrics;
import reactor.netty.resources.ConnectionProvider;

/** Actual pool rejection of an excess waiter must free only that chat's admission. */
class NativeChatHttpPoolLimitTest {
    @Test
    void pendingLimitRejectsTheThirdRequestWithoutCancellingTheBorrowerOrFirstWaiter()
            throws Exception {
        var metrics = new AtomicReference<ConnectionPoolMetrics>();
        var provider =
                ConnectionProvider.builder("native-pending-limit")
                        .maxConnections(1)
                        .pendingAcquireMaxCount(1)
                        .metrics(true, () -> (name, id, address, value) -> metrics.set(value))
                        .build();
        var settings = new TaskExecutionProperties();
        settings.setEnabled(true);
        settings.setChatEnabled(true);
        settings.setWorkers(3);
        settings.setQueueCapacity(0);
        settings.setTimeout(Duration.ofSeconds(30));
        var firstEntered = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        try (var server = new MockWebServer();
                var callers = Executors.newFixedThreadPool(3);
                var runner = new TaskExecutionRunner(settings)) {
            server.setDispatcher(
                    new Dispatcher() {
                        @Override
                        public MockResponse dispatch(RecordedRequest request)
                                throws InterruptedException {
                            if (request.getBody()
                                    .clone()
                                    .readUtf8()
                                    .contains("\"model\":\"first\"")) {
                                firstEntered.countDown();
                                if (!releaseFirst.await(15, TimeUnit.SECONDS))
                                    return new MockResponse().setResponseCode(504);
                            }
                            return new MockResponse().setBody("complete response");
                        }
                    });
            server.start();
            var properties = new AiAssistantProperties();
            properties.setBaseUrl(server.url("/v1").toString());
            properties.setTimeoutSeconds(30);
            properties.setLlmMaxRetries(0);
            var client =
                    new OpenAiCompatibleChatClient(properties, provider, UnaryOperator.identity());
            try {
                var first = new ChatExecutionBoundary(runner).admit(Instant.EPOCH);
                var firstResult = callers.submit(() -> complete(first, client, "first"));
                assertTrue(firstEntered.await(5, TimeUnit.SECONDS));
                var second = new ChatExecutionBoundary(runner).admit(Instant.EPOCH);
                var secondResult = callers.submit(() -> complete(second, client, "second"));
                await().atMost(Duration.ofSeconds(5))
                        .until(
                                () ->
                                        metrics.get() != null
                                                && metrics.get().pendingAcquireSize() == 1);
                var third = new ChatExecutionBoundary(runner).admit(Instant.EPOCH);
                var failure =
                        callers.submit(
                                        () ->
                                                assertThrows(
                                                        IllegalStateException.class,
                                                        () -> complete(third, client, "third")))
                                .get(5, TimeUnit.SECONDS);
                boolean actualLimit = false;
                for (Throwable cause = failure; cause != null; cause = cause.getCause())
                    if (cause.getClass()
                            .getName()
                            .equals(
                                    "reactor.netty.internal.shaded.reactor.pool.PoolAcquirePendingLimitException"))
                        actualLimit = true;
                assertTrue(actualLimit, "the real standard pool must reject the excess waiter");
                await().atMost(Duration.ofSeconds(5))
                        .ignoreException(RejectedExecutionException.class)
                        .untilAsserted(
                                () -> {
                                    var probe =
                                            new ChatExecutionBoundary(runner).admit(Instant.EPOCH);
                                    try {
                                        assertThrows(
                                                RejectedExecutionException.class,
                                                () ->
                                                        new ChatExecutionBoundary(runner)
                                                                .admit(Instant.EPOCH));
                                    } finally {
                                        probe.finishValue("rejected waiter exited");
                                    }
                                });
                assertFalse(firstResult.isDone());
                assertFalse(secondResult.isDone());
                assertEquals(1, metrics.get().pendingAcquireSize());
                assertEquals(1, server.getRequestCount());
                releaseFirst.countDown();
                assertEquals("complete response", firstResult.get(5, TimeUnit.SECONDS));
                assertEquals("complete response", secondResult.get(5, TimeUnit.SECONDS));
                await().atMost(Duration.ofSeconds(5))
                        .until(
                                () -> {
                                    var probes = new ArrayList<ChatTaskLease>();
                                    try {
                                        for (int i = 0; i < 3; i++)
                                            probes.add(
                                                    new ChatExecutionBoundary(runner)
                                                            .admit(Instant.EPOCH));
                                        return true;
                                    } catch (RejectedExecutionException stillOwned) {
                                        return false;
                                    } finally {
                                        for (var probe : probes)
                                            probe.finishValue("all acquisitions exited");
                                    }
                                });
                assertEquals(2, server.getRequestCount());
                assertEquals(0, server.takeRequest(3, TimeUnit.SECONDS).getSequenceNumber());
                assertEquals(1, server.takeRequest(3, TimeUnit.SECONDS).getSequenceNumber());
            } finally {
                releaseFirst.countDown();
                client.destroy();
            }
        } finally {
            releaseFirst.countDown();
            provider.disposeLater().block(Duration.ofSeconds(5));
        }
    }

    private static String complete(
            ChatTaskLease lease, OpenAiCompatibleChatClient client, String model) {
        var request = new ObjectMapper().createObjectNode().put("model", model);
        request.putArray("messages").addObject().put("role", "user").put("content", "q");
        return lease.finishValue(lease.call(() -> client.completeRaw(request, "test-key")));
    }
}
