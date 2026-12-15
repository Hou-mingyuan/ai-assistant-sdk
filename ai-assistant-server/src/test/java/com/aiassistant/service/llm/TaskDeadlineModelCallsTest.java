package com.aiassistant.service.llm;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.execution.TaskDeadlineExceededException;
import com.aiassistant.execution.TaskExecutionControl;
import com.aiassistant.routing.ModelRouter;
import com.aiassistant.security.SsrfPolicy;
import com.aiassistant.service.ApiKeyRotator;
import com.aiassistant.service.LlmRequestBuilder;
import com.aiassistant.service.OpenAiResponseParser;
import com.aiassistant.tool.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.InetAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

class TaskDeadlineModelCallsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String RAW = "{\"choices\":[{\"message\":{\"content\":\"late\"}}]}";

    @Test
    void expiredProviderFailureDoesNotMarkKeyBadOrStartOuterFallback() {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        var chat = mock(ChatCompletionClient.class);
        when(chat.completeRaw(any(), anyString()))
                .thenAnswer(
                        invocation -> {
                            control.expire();
                            throw new IllegalStateException("provider wrapper");
                        });
        var keys = mock(ApiKeyRotator.class);
        when(keys.nextKey()).thenReturn("synthetic-key");
        var router = mock(ModelRouter.class);
        when(router.nextFallback(anyString())).thenReturn("backup");
        var executor = executor(chat, keys, router);
        try (var ignored = control.install()) {
            assertThrows(
                    TaskDeadlineExceededException.class,
                    () ->
                            executor.execute(
                                    "system",
                                    "question",
                                    null,
                                    "database_plan",
                                    "primary",
                                    List.of()));
        }
        verify(chat, times(1)).completeRaw(any(), anyString());
        verify(keys, never()).markFailed(anyString());
        verify(keys, never()).markSuccess(anyString());
        verify(router, never()).nextFallback(anyString());
    }

    @Test
    void aSwallowedCancellationCannotPublishOrContinueANestedKnowledgeAttempt() {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        var chat = mock(ChatCompletionClient.class);
        when(chat.completeRaw(any(), anyString()))
                .thenAnswer(
                        invocation -> {
                            control.cancel();
                            Thread.interrupted();
                            return RAW;
                        });
        var keys = mock(ApiKeyRotator.class);
        when(keys.nextKey()).thenReturn("synthetic-key");
        var executor = executor(chat, keys, null);
        try (var ignored = control.install();
                var knowledge = KnowledgeModelAttemptScope.open(() -> {})) {
            var error =
                    assertThrows(
                            TaskDeadlineExceededException.class,
                            () ->
                                    executor.execute(
                                            "system",
                                            "question",
                                            null,
                                            "knowledge_answer",
                                            "primary",
                                            List.of()));
            assertEquals(TaskDeadlineExceededException.Reason.CLIENT_CANCELLED, error.reason());
        }
        verify(keys, never()).markFailed(anyString());
        verify(keys, never()).markSuccess(anyString());
    }

    @Test
    void ordinaryNestedOperationSuspendsOnlyKnowledgeLeaseAndRetainsTaskBudget() {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        var callbacks = new AtomicInteger();
        try (var ignored = control.install();
                var knowledge = KnowledgeModelAttemptScope.open(() -> {})) {
            try (var suspended = KnowledgeModelAttemptScope.suspend()) {
                control.expire();
                assertThrows(
                        TaskDeadlineExceededException.class,
                        () -> TaskDeadlineScope.capture().callback(callbacks::incrementAndGet));
            }
            assertThrows(TaskDeadlineExceededException.class, knowledge::throwIfTerminal);
        }
        assertEquals(0, callbacks.get());
    }

    @Test
    void directRelayCancellationCancelsTheActualExchangeSubscription() throws Exception {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        var subscribed = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        var settings = new AiAssistantProperties();
        settings.setClientUpstreamAllowPrivate(true);
        var web =
                WebClient.builder()
                        .exchangeFunction(
                                request ->
                                        Mono
                                                .<org.springframework.web.reactive.function.client
                                                                .ClientResponse>
                                                        never()
                                                .doOnSubscribe(ignored -> subscribed.countDown())
                                                .doOnCancel(cancelled::countDown))
                        .build();
        var relay = new DirectUpstreamRelayClient(web, settings, null, JSON);
        var target =
                new UpstreamTarget("openai", URI.create("http://127.0.0.1/v1"), "key", "model");
        try (var worker = Executors.newSingleThreadExecutor()) {
            var future =
                    worker.submit(
                            () -> {
                                try (var ignored = control.install()) {
                                    return assertThrows(
                                            TaskDeadlineExceededException.class,
                                            () ->
                                                    relay.complete(
                                                            target,
                                                            "system",
                                                            "question",
                                                            List.of(),
                                                            List.of()));
                                }
                            });
            assertTrue(subscribed.await(2, TimeUnit.SECONDS));
            control.expire();
            assertEquals(
                    TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED,
                    future.get(2, TimeUnit.SECONDS).reason());
            assertTrue(cancelled.await(2, TimeUnit.SECONDS));
        }
    }

    @Test
    void dnsCallbackThatExpiresAndReturnsCannotStartAnExchange() {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        var exchanges = new AtomicInteger();
        var web =
                WebClient.builder()
                        .exchangeFunction(
                                request -> {
                                    exchanges.incrementAndGet();
                                    return Mono.error(new AssertionError("late network"));
                                })
                        .build();
        SsrfPolicy policy = mock(SsrfPolicy.class);
        var relay =
                new DirectUpstreamRelayClient(
                        web,
                        new AiAssistantProperties(),
                        policy,
                        host -> {
                            control.expire();
                            return new InetAddress[] {InetAddress.getLoopbackAddress()};
                        },
                        JSON,
                        null);
        var target =
                new UpstreamTarget(
                        "openai", URI.create("https://controlled.invalid/v1"), "key", "model");
        try (var ignored = control.install()) {
            assertThrows(
                    TaskDeadlineExceededException.class,
                    () -> relay.complete(target, "system", "question", List.of(), List.of()));
        }
        assertEquals(0, exchanges.get());
    }

    private static BlockingLlmCallExecutor executor(
            ChatCompletionClient chat, ApiKeyRotator keys, ModelRouter router) {
        var settings = new AiAssistantProperties();
        var tools = new ToolRegistry(List.of());
        var parser = new ResponsePostProcessor(null, null, new OpenAiResponseParser(JSON));
        return new BlockingLlmCallExecutor(
                new LlmRequestBuilder(settings, JSON, tools),
                keys,
                chat,
                parser,
                new ToolCallingLoop(tools, chat, parser, JSON, 5),
                router,
                null,
                null);
    }
}
