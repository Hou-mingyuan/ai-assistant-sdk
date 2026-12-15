package com.aiassistant.service.llm;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.config.TenantContext;
import com.aiassistant.model.ChatRequest;
import com.aiassistant.observability.ExecutionProgress;
import com.aiassistant.routing.ModelRouter;
import com.aiassistant.service.ApiKeyRotator;
import com.aiassistant.service.LlmRequestBuilder;
import com.aiassistant.service.OpenAiResponseParser;
import com.aiassistant.tool.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

class KnowledgeBlockingAttemptTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String EVIDENCE = "授权证据：住宿上限600元，合计金额1234.56元。";
    private static final String RAW =
            "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"answer\"}}]}";

    @AfterEach
    void clearContext() {
        Thread.interrupted();
        TenantContext.clear();
        RequestContextHolder.resetRequestAttributes();
        MDC.clear();
        ExecutionProgress.attach(null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void bodyAssemblyRevocationOrInterruptionStopsBeforeKeyOrProvider(boolean interrupt) {
        var revoked = new AtomicBoolean();
        var fixture =
                new Fixture(
                        () -> {
                            if (interrupt) Thread.currentThread().interrupt();
                            else revoked.set(true);
                        });
        var changed = sourceChanged();
        try (var scope =
                KnowledgeModelAttemptScope.open(
                        () -> {
                            if (revoked.get()) throw changed;
                        })) {
            var failure = assertThrows(RuntimeException.class, fixture::knowledge);
            if (interrupt) {
                assertInstanceOf(CancellationException.class, failure);
                assertTrue(Thread.currentThread().isInterrupted());
            } else assertSame(changed, failure);
            verifyNoInteractions(fixture.client);
            verify(fixture.keys, never()).nextKey();
            verify(fixture.keys, never()).markFailed(anyString());
            verifyNoInteractions(fixture.router);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void sourceFailureAfterProviderErrorSkipsCooldownAndFallback() {
        var revoked = new AtomicBoolean();
        var fixture = new Fixture(() -> {});
        var changed = sourceChanged();
        when(fixture.client.completeRaw(any(), anyString()))
                .thenAnswer(
                        invocation -> {
                            revoked.set(true);
                            throw new IllegalStateException("HTTP 503");
                        });
        try (var scope =
                KnowledgeModelAttemptScope.open(
                        () -> {
                            if (revoked.get()) throw changed;
                        })) {
            assertSame(changed, assertThrows(ResponseStatusException.class, fixture::knowledge));
            assertSame(changed, scope.terminalFailure());
        }
        verify(fixture.client, times(1)).completeRaw(any(), anyString());
        verify(fixture.keys, never()).markFailed(anyString());
        verify(fixture.keys, never()).markSuccess(anyString());
        verifyNoInteractions(fixture.router);
    }

    @Test
    void fallbackCallbackRevocationStopsBeforeASecondProviderSubmission() {
        var revoked = new AtomicBoolean();
        var fixture = new Fixture(() -> {});
        var changed = sourceChanged();
        when(fixture.client.completeRaw(any(), anyString()))
                .thenThrow(new IllegalStateException("HTTP 503"));
        when(fixture.router.nextFallback("primary"))
                .thenAnswer(
                        invocation -> {
                            revoked.set(true);
                            return "fallback";
                        });
        try (var scope =
                KnowledgeModelAttemptScope.open(
                        () -> {
                            if (revoked.get()) throw changed;
                        })) {
            assertSame(changed, assertThrows(ResponseStatusException.class, fixture::knowledge));
        }
        verify(fixture.client, times(1)).completeRaw(any(), anyString());
        // The first genuine provider failure retains its existing accounting.
        verify(fixture.keys, times(1)).markFailed("key");
        verify(fixture.keys, times(1)).nextKey();
        verify(fixture.router, times(1)).nextFallback("primary");
    }

    @Test
    void keySelectionRevocationStopsBeforeProviderWithoutMarkingTheKeyFailed() {
        var revoked = new AtomicBoolean();
        var fixture = new Fixture(() -> {});
        var changed = sourceChanged();
        when(fixture.keys.nextKey())
                .thenAnswer(
                        invocation -> {
                            revoked.set(true);
                            return "key";
                        });
        try (var scope =
                KnowledgeModelAttemptScope.open(
                        () -> {
                            if (revoked.get()) throw changed;
                        })) {
            assertSame(changed, assertThrows(ResponseStatusException.class, fixture::knowledge));
        }
        verifyNoInteractions(fixture.client, fixture.router);
        verify(fixture.keys, never()).markFailed(anyString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void explicitProviderCancellationDoesNotCooldownOrFallbackEvenWithoutInterrupt(
            boolean wrapped) {
        var fixture = new Fixture(() -> {});
        var cancelled = new CancellationException("original SPI cancellation");
        when(fixture.client.completeRaw(any(), anyString()))
                .thenThrow(wrapped ? new IllegalStateException("wrapper", cancelled) : cancelled);
        try (var scope = KnowledgeModelAttemptScope.open(null)) {
            assertSame(cancelled, assertThrows(CancellationException.class, fixture::knowledge));
            assertSame(cancelled, scope.terminalFailure());
            assertFalse(Thread.currentThread().isInterrupted());
        }
        verify(fixture.keys, never()).markFailed(anyString());
        verifyNoInteractions(fixture.router);
    }

    @Test
    void genuineProviderFailureStillFallsBackAndPreservesTheCompleteKnowledgeBody() {
        var fixture = new Fixture(() -> {});
        when(fixture.client.completeRaw(any(), anyString()))
                .thenThrow(new IllegalStateException("HTTP 503"))
                .thenReturn(RAW);
        when(fixture.router.nextFallback("primary")).thenReturn("fallback");
        var bodies = org.mockito.ArgumentCaptor.forClass(ObjectNode.class);
        try (var scope = KnowledgeModelAttemptScope.open(() -> {})) {
            assertEquals("answer", fixture.knowledge());
            assertNull(scope.terminalFailure());
        }
        verify(fixture.client, times(2)).completeRaw(bodies.capture(), eq("key"));
        assertEquals(
                List.of("primary", "fallback"),
                bodies.getAllValues().stream().map(body -> body.path("model").asText()).toList());
        for (var body : bodies.getAllValues()) {
            assertEquals(EVIDENCE, body.path("messages").get(1).path("content").asText());
            assertFalse(body.has("tools"));
        }
        verify(fixture.keys, times(1)).markFailed("key");
        verify(fixture.keys, times(1)).markSuccess("key");
    }

    @ParameterizedTest
    @ValueSource(strings = {"chat", "translate", "summarize", "database_plan"})
    void nestedOrdinaryOperationsSuppressTheKnowledgeScopeForAssemblyAndProvider(String operation) {
        var assemblyCalls = new AtomicInteger();
        var fixture =
                new Fixture(
                        () -> {
                            assemblyCalls.incrementAndGet();
                            assertNull(KnowledgeModelAttemptScope.capture());
                        });
        when(fixture.client.completeRaw(any(), anyString()))
                .thenAnswer(
                        invocation -> {
                            assertNull(KnowledgeModelAttemptScope.capture());
                            return RAW;
                        });
        var validationCalls = new AtomicInteger();
        try (var scope =
                KnowledgeModelAttemptScope.open(
                        () -> {
                            validationCalls.incrementAndGet();
                            throw sourceChanged();
                        })) {
            assertEquals("answer", fixture.execute(operation));
            assertNull(scope.terminalFailure());
            assertEquals(0, validationCalls.get());
            try (var restored = KnowledgeModelAttemptScope.capture()) {
                assertNotNull(restored);
            }
        }
        assertEquals(1, assemblyCalls.get());
        verify(fixture.client, times(1)).completeRaw(any(), anyString());
    }

    @Test
    void metadataPoisonCannotChangeTheOldVirtualProviderEntryIdentity() {
        Principal alice = () -> "alice";
        var request = new MockHttpServletRequest();
        request.setUserPrincipal(alice);
        var tenant = new TenantContext.TenantInfo("trusted");
        Consumer<ExecutionProgress.Event> observer = event -> {};
        TenantContext.set(tenant);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        MDC.setContextMap(Map.of("trace", "trusted"));
        ExecutionProgress.attach(observer);
        var fixture =
                new Fixture(
                        () -> {
                            TenantContext.set(new TenantContext.TenantInfo("poison"));
                            RequestContextHolder.resetRequestAttributes();
                            MDC.setContextMap(Map.of("trace", "poison"));
                            ExecutionProgress.attach(null);
                        });
        when(fixture.client.completeRaw(any(), anyString()))
                .thenAnswer(
                        invocation -> {
                            assertSame(tenant, TenantContext.get());
                            var attributes =
                                    assertInstanceOf(
                                            ServletRequestAttributes.class,
                                            RequestContextHolder.currentRequestAttributes());
                            assertSame(alice, attributes.getRequest().getUserPrincipal());
                            assertEquals(Map.of("trace", "trusted"), MDC.getCopyOfContextMap());
                            assertSame(observer, ExecutionProgress.capture());
                            return RAW;
                        });
        try (var scope = KnowledgeModelAttemptScope.open(() -> {})) {
            assertEquals("answer", fixture.knowledge());
            assertSame(tenant, TenantContext.get());
            assertSame(observer, ExecutionProgress.capture());
            assertEquals(Map.of("trace", "trusted"), MDC.getCopyOfContextMap());
        }
        verify(fixture.client, times(1)).completeRaw(any(), anyString());
        verify(fixture.client, never()).complete(any(), anyString());
    }

    @Test
    void knowledgeNeverReadsToolMetadataAndOrdinaryChatStillDoes() {
        var registry = spy(new ToolRegistry(List.of()));
        var fixture = new Fixture(() -> {}, registry);
        assertEquals("answer", fixture.knowledge());
        verify(registry, never()).isEmpty();
        verify(registry, never()).toOpenAiToolsArray();
        assertEquals("answer", fixture.execute("chat"));
        verify(registry).isEmpty();
    }

    private static ResponseStatusException sourceChanged() {
        return new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE, "original source changed");
    }

    private static final class Fixture {
        private final ChatCompletionClient client = mock(ChatCompletionClient.class);
        private final ApiKeyRotator keys = mock(ApiKeyRotator.class);
        private final ModelRouter router = mock(ModelRouter.class);
        private final BlockingLlmCallExecutor executor;

        private Fixture(Runnable assembled) {
            this(assembled, new ToolRegistry(List.of()));
        }

        private Fixture(Runnable assembled, ToolRegistry registry) {
            var properties = new AiAssistantProperties();
            properties.setApiKey("key");
            var builder =
                    new LlmRequestBuilder(properties, JSON, registry) {
                        @Override
                        public ObjectNode buildRequestBody(
                                String systemPrompt,
                                String userMessage,
                                boolean stream,
                                List<ChatRequest.MessageItem> history,
                                String model,
                                List<String> images) {
                            var body =
                                    super.buildRequestBody(
                                            systemPrompt,
                                            userMessage,
                                            stream,
                                            history,
                                            model,
                                            images);
                            assembled.run();
                            return body;
                        }
                    };
            when(keys.nextKey()).thenReturn("key");
            when(client.completeRaw(any(), anyString())).thenReturn(RAW);
            var post = new ResponsePostProcessor(null, null, new OpenAiResponseParser(JSON));
            executor =
                    new BlockingLlmCallExecutor(
                            builder,
                            keys,
                            client,
                            post,
                            new ToolCallingLoop(new ToolRegistry(List.of()), client, post, JSON, 5),
                            router,
                            null,
                            null);
        }

        private String knowledge() {
            return execute("knowledge_answer");
        }

        private String execute(String operation) {
            return executor.execute(
                    "trusted system", EVIDENCE, null, operation, "primary", (List<String>) null);
        }
    }
}
