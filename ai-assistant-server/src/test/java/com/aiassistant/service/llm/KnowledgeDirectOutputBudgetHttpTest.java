package com.aiassistant.service.llm;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.model.ChatRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ResponseStatusException;

class KnowledgeDirectOutputBudgetHttpTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int GLOBAL_OUTPUT_TOKENS = 733;

    @ParameterizedTest(name = "Responses global budget: streaming={0}, reasoning={1}")
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void responsesPreservesGlobalOutputBudgetOnRealBlockingAndStreamingHttp(
            boolean streaming, boolean reasoning) throws Exception {
        try (var provider = new Provider()) {
            AiAssistantProperties properties = new AiAssistantProperties();
            properties.setClientUpstreamAllowPrivate(true);
            properties.setTimeoutSeconds(5);
            properties.setMaxTokens(GLOBAL_OUTPUT_TOKENS);
            DirectUpstreamRelayClient client =
                    new DirectUpstreamRelayClient(
                            WebClient.builder().build(), properties, null, MAPPER);
            UpstreamTarget target =
                    new UpstreamTarget(
                            "openai-responses",
                            provider.baseUri(),
                            "direct-budget-key",
                            reasoning ? "gpt-5-mini" : "gpt-4o-mini",
                            reasoning ? "high" : null);

            if (streaming) {
                assertEquals(
                        List.of("ok"),
                        client.stream(target, "system", "question", List.of(), List.of())
                                .collectList()
                                .block(Duration.ofSeconds(10)));
            } else {
                assertEquals(
                        "ok", client.complete(target, "system", "question", List.of(), List.of()));
            }

            Captured request = provider.request.get();
            assertNotNull(request);
            assertEquals(1, provider.calls.get());
            assertEquals("/v1/responses", request.path());
            assertEquals("Bearer direct-budget-key", request.authorization());
            JsonNode body = request.body();
            assertEquals(target.model(), body.path("model").asText());
            assertEquals(streaming, body.path("stream").asBoolean());
            assertFalse(body.path("store").asBoolean(true));
            assertEquals("system", body.path("instructions").asText());
            if (reasoning) {
                assertEquals("high", body.path("reasoning").path("effort").asText());
            } else {
                assertFalse(body.has("reasoning"));
            }
            assertEquals(
                    GLOBAL_OUTPUT_TOKENS,
                    body.path("max_output_tokens").asInt(),
                    "The actual Responses HTTP body must preserve the configured global output cap");
            assertFalse(body.has("max_tokens"));
            assertFalse(body.has("max_completion_tokens"));
        }
    }

    @ParameterizedTest(name = "trusted effective snapshot survives lower globals: {0}")
    @MethodSource("protocols")
    void keepsTheServiceEffectiveSnapshotAfterHostAndSourceCallbacksLowerTheGlobal(WireCase wire)
            throws Exception {
        try (var provider = new Provider()) {
            AiAssistantProperties properties = properties();
            var client = client(properties);
            int serviceSnapshot =
                    KnowledgeModelPolicy.effectiveMaxOutputTokens(properties.getMaxTokens(), 113);

            String answer =
                    KnowledgeModelPolicy.withEffectiveMaxOutputTokens(
                            serviceSnapshot,
                            () -> {
                                Runnable hostCallback = () -> properties.setMaxTokens(41);
                                hostCallback.run();
                                try (var ignored =
                                        KnowledgeModelAttemptScope.open(
                                                () -> {
                                                    assertNull(
                                                            KnowledgeModelPolicy
                                                                    .currentMaxOutputTokens());
                                                    assertNull(
                                                            KnowledgeModelPolicy
                                                                    .currentEffectiveMaxOutputTokens());
                                                    properties.setMaxTokens(17);
                                                })) {
                                    String result =
                                            client.complete(
                                                    wire.target(provider, "fixed-snapshot-model"),
                                                    "system",
                                                    "question",
                                                    List.of(),
                                                    List.of());
                                    assertEquals(
                                            serviceSnapshot,
                                            KnowledgeModelPolicy.currentEffectiveMaxOutputTokens());
                                    return result;
                                }
                            });

            assertEquals("ok", answer);
            assertEquals(1, provider.calls.get());
            assertWire(provider.request.get(), wire, "fixed-snapshot-model", false, 113);
            assertNull(KnowledgeModelPolicy.currentMaxOutputTokens());
            assertNull(KnowledgeModelPolicy.currentEffectiveMaxOutputTokens());
            assertEquals(
                    "ok",
                    KnowledgeModelPolicy.withMaxOutputTokens(
                            1200,
                            () ->
                                    client.complete(
                                            wire.target(provider, "ordinary-requested-model"),
                                            "system",
                                            "question",
                                            List.of(),
                                            List.of())));
            assertWire(provider.request.get(), wire, "ordinary-requested-model", false, 17);
        }
    }

    @ParameterizedTest(name = "{0}, requested cap={1}")
    @MethodSource("protocolBudgets")
    void sendsCapturedBudgetInTheFinalProtocolField(WireCase wire, Integer requestedCap)
            throws Exception {
        try (var provider = new Provider()) {
            AiAssistantProperties properties = properties();
            var client = client(properties);
            UpstreamTarget target = wire.target(provider, "provider-selected-model");
            String answer =
                    requestedCap == null
                            ? client.complete(target, "system", "question", List.of(), List.of())
                            : KnowledgeModelPolicy.withMaxOutputTokens(
                                    requestedCap,
                                    () ->
                                            client.complete(
                                                    target,
                                                    "system",
                                                    "question",
                                                    List.of(),
                                                    List.of()));

            assertEquals("ok", answer);
            assertEquals(1, provider.calls.get());
            assertWire(
                    provider.request.get(),
                    wire,
                    target.model(),
                    false,
                    requestedCap == null
                            ? GLOBAL_OUTPUT_TOKENS
                            : Math.min(GLOBAL_OUTPUT_TOKENS, requestedCap));
            assertNull(KnowledgeModelPolicy.currentMaxOutputTokens());
            assertEquals(GLOBAL_OUTPUT_TOKENS, properties.getMaxTokens());
        }
    }

    @ParameterizedTest(name = "ordinary stream ignores lexical KB caps: {0}")
    @MethodSource("protocols")
    void ordinaryStreamKeepsItsGlobalSnapshotAcrossForeignSubscriberBindings(WireCase wire)
            throws Exception {
        try (var provider = new Provider();
                var subscriber = Executors.newSingleThreadExecutor()) {
            AiAssistantProperties properties = properties();
            var client =
                    new DirectUpstreamRelayClient(
                            WebClient.builder().build(), properties, null, MAPPER) {
                        @Override
                        String buildChatUrl(UpstreamTarget target, boolean stream) {
                            assertNull(KnowledgeModelPolicy.currentMaxOutputTokens());
                            return super.buildChatUrl(target, stream);
                        }
                    };
            UpstreamTarget target = wire.target(provider, "ordinary-stream-model");
            var stream =
                    KnowledgeModelPolicy.withMaxOutputTokens(
                            113,
                            () ->
                                    client.stream(
                                            target, "system", "question", List.of(), List.of()));
            properties.setMaxTokens(991);
            var result =
                    CompletableFuture.supplyAsync(
                            () ->
                                    KnowledgeModelPolicy.withMaxOutputTokens(
                                            227,
                                            () -> {
                                                var answer =
                                                        stream.collectList()
                                                                .block(Duration.ofSeconds(10));
                                                assertEquals(
                                                        227,
                                                        KnowledgeModelPolicy
                                                                .currentMaxOutputTokens());
                                                return answer;
                                            }),
                            subscriber);

            assertEquals(List.of("ok"), result.get(10, TimeUnit.SECONDS));
            assertEquals(1, provider.calls.get());
            assertWire(provider.request.get(), wire, target.model(), true, GLOBAL_OUTPUT_TOKENS);
            assertNull(KnowledgeModelPolicy.currentMaxOutputTokens());
        }
    }

    @ParameterizedTest(name = "nested ordinary call and config mutation: {0}")
    @MethodSource("protocols")
    void suspendsTheLexicalBudgetAndKeepsTheOuterSnapshotDuringHostCallbacks(WireCase wire)
            throws Exception {
        try (var provider = new Provider()) {
            AiAssistantProperties properties = properties();
            AtomicBoolean nested = new AtomicBoolean();
            var client =
                    new DirectUpstreamRelayClient(
                            WebClient.builder().build(), properties, null, MAPPER) {
                        @Override
                        String buildChatUrl(UpstreamTarget target, boolean stream) {
                            assertNull(KnowledgeModelPolicy.currentMaxOutputTokens());
                            if (target.model().equals("outer-model")
                                    && nested.compareAndSet(false, true)) {
                                assertEquals(
                                        "ok",
                                        complete(
                                                wire.target(provider, "nested-model"),
                                                "system",
                                                "nested question",
                                                List.of(),
                                                List.of()));
                                properties.setMaxTokens(41);
                            }
                            return super.buildChatUrl(target, stream);
                        }
                    };

            String answer =
                    KnowledgeModelPolicy.withMaxOutputTokens(
                            113,
                            () -> {
                                String result =
                                        client.complete(
                                                wire.target(provider, "outer-model"),
                                                "system",
                                                "question",
                                                List.of(),
                                                List.of());
                                assertEquals(113, KnowledgeModelPolicy.currentMaxOutputTokens());
                                return result;
                            });

            assertEquals("ok", answer);
            assertEquals(2, provider.calls.get());
            assertWire(provider.requests.get(0), wire, "nested-model", false, GLOBAL_OUTPUT_TOKENS);
            assertWire(provider.requests.get(1), wire, "outer-model", false, 113);
            assertNull(KnowledgeModelPolicy.currentMaxOutputTokens());
            assertEquals(
                    "ok",
                    client.complete(
                            wire.target(provider, "subsequent-model"),
                            "system",
                            "question",
                            List.of(),
                            List.of()));
            assertWire(provider.requests.get(2), wire, "subsequent-model", false, 41);
        }
    }

    @ParameterizedTest(name = "final cap follows existing virtual builder: {0}")
    @MethodSource("openAiProtocols")
    void reappliesTheCapturedCapAfterExistingVirtualBuilders(WireCase wire) throws Exception {
        try (var provider = new Provider()) {
            var client =
                    new DirectUpstreamRelayClient(
                            WebClient.builder().build(), properties(), null, MAPPER) {
                        @Override
                        ObjectNode buildOpenAiBody(
                                UpstreamTarget target,
                                String systemPrompt,
                                String userMessage,
                                List<ChatRequest.MessageItem> history,
                                List<String> images,
                                boolean stream) {
                            return replaceBudgetFields(
                                    super.buildOpenAiBody(
                                            target,
                                            systemPrompt,
                                            userMessage,
                                            history,
                                            images,
                                            stream));
                        }

                        @Override
                        ObjectNode buildResponsesBody(
                                UpstreamTarget target,
                                String systemPrompt,
                                String userMessage,
                                List<ChatRequest.MessageItem> history,
                                List<String> images,
                                boolean stream) {
                            return replaceBudgetFields(
                                    super.buildResponsesBody(
                                            target,
                                            systemPrompt,
                                            userMessage,
                                            history,
                                            images,
                                            stream));
                        }
                    };

            assertEquals(
                    "ok",
                    KnowledgeModelPolicy.withMaxOutputTokens(
                            113,
                            () ->
                                    client.complete(
                                            wire.target(provider, "virtual-builder-model"),
                                            "system",
                                            "question",
                                            List.of(),
                                            List.of())));
            assertWire(provider.request.get(), wire, "virtual-builder-model", false, 113);
        }
    }

    @Test
    void sourceValidatorCanMakeAnIndependentOrdinaryCallWithoutInheritingTheCap() throws Exception {
        try (var provider = new Provider()) {
            var wire = new WireCase("openai-responses", true);
            var client = client(properties());
            AtomicBoolean nested = new AtomicBoolean();
            Runnable validator =
                    () -> {
                        assertNull(KnowledgeModelPolicy.currentMaxOutputTokens());
                        if (nested.compareAndSet(false, true)) {
                            assertEquals(
                                    "ok",
                                    client.complete(
                                            wire.target(provider, "validator-model"),
                                            "system",
                                            "nested question",
                                            List.of(),
                                            List.of()));
                        }
                    };

            String answer =
                    KnowledgeModelPolicy.withMaxOutputTokens(
                            113,
                            () -> {
                                try (var ignored = KnowledgeModelAttemptScope.open(validator)) {
                                    return client.complete(
                                            wire.target(provider, "outer-model"),
                                            "system",
                                            "question",
                                            List.of(),
                                            List.of());
                                }
                            });

            assertEquals("ok", answer);
            assertEquals(2, provider.calls.get());
            assertWire(
                    provider.requests.get(0), wire, "validator-model", false, GLOBAL_OUTPUT_TOKENS);
            assertWire(provider.requests.get(1), wire, "outer-model", false, 113);
            assertNull(KnowledgeModelPolicy.currentMaxOutputTokens());
        }
    }

    @ParameterizedTest
    @CsvSource({"source", "builder"})
    void restoresTheBudgetAfterTheOriginalSourceOrHostFailure(String failureHook) throws Exception {
        try (var provider = new Provider()) {
            IllegalStateException original = new IllegalStateException("original " + failureHook);
            var client =
                    new DirectUpstreamRelayClient(
                            WebClient.builder().build(), properties(), null, MAPPER) {
                        @Override
                        String buildChatUrl(UpstreamTarget target, boolean stream) {
                            assertNull(KnowledgeModelPolicy.currentMaxOutputTokens());
                            if (failureHook.equals("builder")) {
                                throw original;
                            }
                            return super.buildChatUrl(target, stream);
                        }
                    };
            var wire = new WireCase("openai-responses", false);

            KnowledgeModelPolicy.withMaxOutputTokens(
                    113,
                    () -> {
                        try (var ignored =
                                failureHook.equals("source")
                                        ? KnowledgeModelAttemptScope.open(
                                                () -> {
                                                    assertNull(
                                                            KnowledgeModelPolicy
                                                                    .currentMaxOutputTokens());
                                                    throw original;
                                                })
                                        : null) {
                            assertSame(
                                    original,
                                    assertThrows(
                                            IllegalStateException.class,
                                            () ->
                                                    client.complete(
                                                            wire.target(provider, "failed-model"),
                                                            "system",
                                                            "question",
                                                            List.of(),
                                                            List.of())));
                            assertEquals(113, KnowledgeModelPolicy.currentMaxOutputTokens());
                            return null;
                        }
                    });

            assertEquals(0, provider.calls.get());
            assertNull(KnowledgeModelPolicy.currentMaxOutputTokens());
        }
    }

    @Test
    void concurrentDirectCallsKeepTheirOwnCapturedCaps() throws Exception {
        try (var provider = new Provider();
                var callers = Executors.newFixedThreadPool(2)) {
            CyclicBarrier assembledTogether = new CyclicBarrier(2);
            var wire = new WireCase("openai-responses", true);
            AiAssistantProperties properties = properties();
            var client =
                    new DirectUpstreamRelayClient(
                            WebClient.builder().build(), properties, null, MAPPER) {
                        @Override
                        String buildChatUrl(UpstreamTarget target, boolean stream) {
                            assertNull(KnowledgeModelPolicy.currentMaxOutputTokens());
                            try {
                                assembledTogether.await(5, TimeUnit.SECONDS);
                            } catch (Exception failure) {
                                throw new IllegalStateException(failure);
                            }
                            return super.buildChatUrl(target, stream);
                        }
                    };
            var first =
                    CompletableFuture.supplyAsync(
                            () ->
                                    KnowledgeModelPolicy.withMaxOutputTokens(
                                            113,
                                            () ->
                                                    client.complete(
                                                            wire.target(provider, "first-model"),
                                                            "system",
                                                            "question",
                                                            List.of(),
                                                            List.of())),
                            callers);
            var second =
                    CompletableFuture.supplyAsync(
                            () ->
                                    KnowledgeModelPolicy.withMaxOutputTokens(
                                            227,
                                            () ->
                                                    client.complete(
                                                            wire.target(provider, "second-model"),
                                                            "system",
                                                            "question",
                                                            List.of(),
                                                            List.of())),
                            callers);

            assertEquals("ok", first.get(10, TimeUnit.SECONDS));
            assertEquals("ok", second.get(10, TimeUnit.SECONDS));
            assertEquals(2, provider.calls.get());
            for (Captured request : provider.requests) {
                String model = request.body().path("model").asText();
                assertTrue(model.equals("first-model") || model.equals("second-model"));
                assertWire(request, wire, model, false, model.equals("first-model") ? 113 : 227);
            }
            assertEquals(GLOBAL_OUTPUT_TOKENS, properties.getMaxTokens());
            assertNull(KnowledgeModelPolicy.currentMaxOutputTokens());
        }
    }

    @ParameterizedTest(name = "global getter failure priority: {0}")
    @ValueSource(
            strings = {
                "ordinary-unscoped",
                "ordinary-scoped",
                "latched-source",
                "latched-cancel",
                "owner-interrupted",
                "getter-interrupts",
                "getter-cancels",
                "getter-wraps-cancel"
            })
    void globalBudgetGetterKeepsTrustedFailureAndCancellationPriority(String scenario)
            throws Exception {
        try (var provider = new Provider()) {
            var cancelled =
                    new java.util.concurrent.CancellationException("original getter cancellation");
            RuntimeException getterFailure =
                    scenario.equals("getter-cancels")
                            ? cancelled
                            : scenario.equals("getter-wraps-cancel")
                                    ? new IllegalStateException(
                                            "wrapped getter cancellation", cancelled)
                                    : new IllegalStateException("original global getter failure");
            var sourceFailure =
                    new ResponseStatusException(
                            HttpStatus.SERVICE_UNAVAILABLE, "original latched source failure");
            AtomicInteger getterCalls = new AtomicInteger();
            AtomicInteger sourceChecks = new AtomicInteger();
            AiAssistantProperties properties =
                    new AiAssistantProperties() {
                        @Override
                        public int getMaxTokens() {
                            getterCalls.incrementAndGet();
                            assertNull(KnowledgeModelPolicy.currentMaxOutputTokens());
                            assertNull(KnowledgeModelPolicy.currentEffectiveMaxOutputTokens());
                            if (scenario.equals("getter-interrupts")) {
                                Thread.currentThread().interrupt();
                            }
                            throw getterFailure;
                        }
                    };
            properties.setClientUpstreamAllowPrivate(true);
            properties.setTimeoutSeconds(5);
            var client = client(properties);
            var wire = new WireCase("openai-responses", false);
            Runnable validator =
                    scenario.equals("latched-source")
                            ? () -> {
                                sourceChecks.incrementAndGet();
                                throw sourceFailure;
                            }
                            : null;

            try (var attempts =
                    scenario.equals("ordinary-unscoped")
                            ? null
                            : KnowledgeModelAttemptScope.open(validator)) {
                if (scenario.equals("latched-source")) {
                    assertSame(
                            sourceFailure,
                            assertThrows(ResponseStatusException.class, attempts::check));
                } else if (scenario.equals("latched-cancel")) {
                    assertSame(
                            cancelled,
                            assertThrows(
                                    java.util.concurrent.CancellationException.class,
                                    () -> attempts.recordCancellation(cancelled)));
                } else if (scenario.equals("owner-interrupted")) {
                    Thread.currentThread().interrupt();
                }

                RuntimeException actual =
                        assertThrows(
                                RuntimeException.class,
                                () ->
                                        KnowledgeModelPolicy.withMaxOutputTokens(
                                                113,
                                                () ->
                                                        client.complete(
                                                                wire.target(
                                                                        provider, "getter-model"),
                                                                "system",
                                                                "question",
                                                                List.of(),
                                                                List.of())));
                if (scenario.equals("latched-source")) {
                    assertSame(sourceFailure, actual);
                    assertSame(sourceFailure, attempts.terminalFailure());
                    assertEquals(1, sourceChecks.get());
                    assertEquals(0, getterCalls.get());
                } else if (scenario.equals("latched-cancel")) {
                    assertSame(cancelled, actual);
                    assertSame(cancelled, attempts.terminalFailure());
                    assertEquals(0, getterCalls.get());
                } else if (scenario.equals("owner-interrupted")
                        || scenario.equals("getter-interrupts")) {
                    assertInstanceOf(java.util.concurrent.CancellationException.class, actual);
                    assertSame(actual, attempts.terminalFailure());
                    assertTrue(Thread.currentThread().isInterrupted());
                    assertEquals(scenario.equals("owner-interrupted") ? 0 : 1, getterCalls.get());
                } else if (scenario.equals("getter-cancels")
                        || scenario.equals("getter-wraps-cancel")) {
                    assertSame(cancelled, actual);
                    assertSame(cancelled, attempts.terminalFailure());
                    assertEquals(1, getterCalls.get());
                } else {
                    assertSame(getterFailure, actual);
                    assertEquals(1, getterCalls.get());
                    if (attempts != null) {
                        assertNull(attempts.terminalFailure());
                    }
                }
                assertEquals(0, provider.calls.get());
                assertNull(KnowledgeModelPolicy.currentMaxOutputTokens());
                assertNull(KnowledgeModelPolicy.currentEffectiveMaxOutputTokens());
            }
        } finally {
            Thread.interrupted();
        }
    }

    private static Stream<Arguments> protocolBudgets() {
        return wireCases()
                .flatMap(
                        wire ->
                                Stream.of(
                                        Arguments.of(wire, null),
                                        Arguments.of(wire, 113),
                                        Arguments.of(wire, 1200)));
    }

    private static Stream<Arguments> protocols() {
        return wireCases().map(Arguments::of);
    }

    private static Stream<Arguments> openAiProtocols() {
        return wireCases().filter(wire -> wire.protocol().startsWith("openai")).map(Arguments::of);
    }

    private static Stream<WireCase> wireCases() {
        return Stream.of(
                new WireCase("openai", false),
                new WireCase("openai", true),
                new WireCase("openai-responses", false),
                new WireCase("openai-responses", true),
                new WireCase("anthropic", false),
                new WireCase("gemini", false));
    }

    private static AiAssistantProperties properties() {
        AiAssistantProperties properties = new AiAssistantProperties();
        properties.setClientUpstreamAllowPrivate(true);
        properties.setTimeoutSeconds(5);
        properties.setMaxTokens(GLOBAL_OUTPUT_TOKENS);
        return properties;
    }

    private static DirectUpstreamRelayClient client(AiAssistantProperties properties) {
        return new DirectUpstreamRelayClient(WebClient.builder().build(), properties, null, MAPPER);
    }

    private static ObjectNode replaceBudgetFields(ObjectNode body) {
        body.put("max_tokens", 12000);
        body.put("max_completion_tokens", 12001);
        body.put("max_output_tokens", 12002);
        return body;
    }

    private static void assertWire(
            Captured request, WireCase wire, String model, boolean streaming, int cap) {
        assertNotNull(request);
        JsonNode body = request.body();
        String budgetField =
                switch (wire.protocol()) {
                    case "openai-responses" -> "max_output_tokens";
                    case "gemini" -> null;
                    default -> wire.reasoning() ? "max_completion_tokens" : "max_tokens";
                };
        for (String field : List.of("max_tokens", "max_completion_tokens", "max_output_tokens")) {
            if (field.equals(budgetField)) {
                assertEquals(cap, body.path(field).asInt());
            } else {
                assertFalse(body.has(field), "Unexpected final output budget field " + field);
            }
        }
        switch (wire.protocol()) {
            case "gemini" -> {
                assertEquals(cap, body.path("generationConfig").path("maxOutputTokens").asInt());
                assertEquals(
                        "/v1/models/"
                                + model
                                + (streaming
                                        ? ":streamGenerateContent?alt=sse"
                                        : ":generateContent"),
                        request.path());
                assertEquals("direct-budget-key", request.geminiKey());
                assertNull(request.authorization());
            }
            case "anthropic" -> {
                assertEquals("/v1/messages", request.path());
                assertEquals("direct-budget-key", request.anthropicKey());
                assertEquals("2023-06-01", request.anthropicVersion());
                assertNull(request.authorization());
            }
            default -> {
                assertEquals(
                        wire.protocol().equals("openai-responses")
                                ? "/v1/responses"
                                : "/v1/chat/completions",
                        request.path());
                assertEquals("Bearer direct-budget-key", request.authorization());
            }
        }
        if (!wire.protocol().equals("gemini")) {
            assertEquals(model, body.path("model").asText());
            assertEquals(streaming, body.path("stream").asBoolean());
        }
        if (wire.protocol().equals("openai-responses")) {
            assertFalse(body.path("store").asBoolean(true));
            assertEquals("system", body.path("instructions").asText());
            if (wire.reasoning()) {
                assertEquals("high", body.path("reasoning").path("effort").asText());
            } else {
                assertFalse(body.has("reasoning"));
            }
            assertFalse(body.has("reasoning_effort"));
        } else if (wire.protocol().equals("openai")) {
            if (wire.reasoning()) {
                assertEquals("high", body.path("reasoning_effort").asText());
                assertFalse(body.has("temperature"));
            } else {
                assertFalse(body.has("reasoning_effort"));
            }
        }
    }

    private record WireCase(String protocol, boolean reasoning) {
        private UpstreamTarget target(Provider provider, String model) {
            return new UpstreamTarget(
                    protocol,
                    provider.baseUri(),
                    "direct-budget-key",
                    model,
                    reasoning ? "high" : null);
        }

        @Override
        public String toString() {
            return protocol + (reasoning ? " reasoning" : "");
        }
    }

    private record Captured(
            String path,
            String authorization,
            String anthropicKey,
            String anthropicVersion,
            String geminiKey,
            JsonNode body) {}

    private static final class Provider implements AutoCloseable {
        private final HttpServer server;
        private final AtomicReference<Captured> request = new AtomicReference<>();
        private final List<Captured> requests = new CopyOnWriteArrayList<>();
        private final AtomicInteger calls = new AtomicInteger();

        private Provider() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(
                    "/",
                    exchange -> {
                        try {
                            JsonNode body =
                                    MAPPER.readTree(exchange.getRequestBody().readAllBytes());
                            calls.incrementAndGet();
                            var captured =
                                    new Captured(
                                            exchange.getRequestURI().toString(),
                                            exchange.getRequestHeaders().getFirst("Authorization"),
                                            exchange.getRequestHeaders().getFirst("x-api-key"),
                                            exchange.getRequestHeaders()
                                                    .getFirst("anthropic-version"),
                                            exchange.getRequestHeaders().getFirst("x-goog-api-key"),
                                            body);
                            request.set(captured);
                            requests.add(captured);
                            String path = exchange.getRequestURI().getPath();
                            String protocol =
                                    path.endsWith("/responses")
                                            ? "openai-responses"
                                            : path.endsWith("/messages")
                                                    ? "anthropic"
                                                    : path.contains("GenerateContent")
                                                                    || path.contains(
                                                                            "generateContent")
                                                            ? "gemini"
                                                            : "openai";
                            boolean streaming =
                                    body.path("stream").asBoolean()
                                            || path.contains(":streamGenerateContent");
                            String response = response(protocol, streaming);
                            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                            exchange.getResponseHeaders()
                                    .set(
                                            "Content-Type",
                                            streaming ? "text/event-stream" : "application/json");
                            exchange.sendResponseHeaders(200, bytes.length);
                            exchange.getResponseBody().write(bytes);
                        } finally {
                            exchange.close();
                        }
                    });
            server.start();
        }

        private URI baseUri() {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
        }

        private static String response(String protocol, boolean streaming) {
            if (streaming) {
                return switch (protocol) {
                    case "openai-responses" ->
                            "event: response.output_text.delta\ndata: {\"type\":\"response.output_text.delta\",\"delta\":\"ok\"}\n\n"
                                    + "event: response.completed\ndata: {\"type\":\"response.completed\"}\n\n";
                    case "anthropic" ->
                            "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\n";
                    case "gemini" ->
                            "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"ok\"}]}}]}\n\n";
                    default -> "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\n";
                };
            }
            return switch (protocol) {
                case "openai-responses" ->
                        "{\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"ok\"}]}]}";
                case "anthropic" -> "{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}]}";
                case "gemini" -> "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"ok\"}]}}]}";
                default -> "{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}";
            };
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
