package com.aiassistant.service.llm;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.config.TenantContext;
import com.aiassistant.model.ChatRequest;
import com.aiassistant.observability.ExecutionProgress;
import com.aiassistant.service.LlmRequestBuilder;
import com.aiassistant.tool.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.ExchangeFunctions;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Real adapter HTTP with controlled filter, subscription-queue and source-state boundaries. */
class KnowledgeTransportAttemptTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String INPUT = "POLICY-TRANSPORT-18 amount 1234.56";
    private static final String RESPONSE =
            "{\"choices\":[{\"message\":{\"content\":\"accepted\"}}],"
                    + "\"content\":[{\"type\":\"text\",\"text\":\"accepted\"}],"
                    + "\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\","
                    + "\"text\":\"accepted\"}]}],"
                    + "\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"accepted\"}]}}]}";

    @AfterEach
    void clearCaller() {
        clearContext();
        Thread.interrupted();
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "openai-responses"})
    void directKnowledgeSkipsMetadataAndDropsToolFieldsFromHostOverrides(String protocol)
            throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(reply());
            var properties = properties(server);
            var reads = new AtomicInteger();
            var registry =
                    new ToolRegistry(List.of()) {
                        @Override
                        public boolean isEmpty() {
                            reads.incrementAndGet();
                            return true;
                        }
                    };
            var builder =
                    new LlmRequestBuilder(properties, JSON, registry) {
                        @Override
                        public ObjectNode buildRequestBody(
                                String system,
                                String user,
                                boolean stream,
                                List<ChatRequest.MessageItem> history,
                                String model,
                                List<String> images) {
                            var body =
                                    super.buildRequestBody(
                                            system, user, stream, history, model, images);
                            body.putArray("tools").addObject().put("type", "function");
                            body.put("tool_choice", "required");
                            return body;
                        }
                    };
            var relay = new DirectUpstreamRelayClient(null, properties, null, null, JSON, builder);
            try (var scope = KnowledgeModelAttemptScope.open(() -> {})) {
                assertEquals("accepted", complete(relay, server, protocol));
            }
            var body = JSON.readTree(server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8());
            assertEquals(0, reads.get());
            assertFalse(body.has("tools"));
            assertFalse(body.has("tool_choice"));
            builder.buildRequestBody("system", "ordinary", false, List.of(), "model", List.of());
            assertEquals(1, reads.get());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "openai-responses", "anthropic", "gemini"})
    void aFilterRevokingAfterBodyAssemblyCannotReachTheActualExchange(String protocol)
            throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(reply());
            var probe = new Probe();
            probe.install();
            var filterEntries = new AtomicInteger();
            var scheduler = Schedulers.newSingle("knowledge-filter-" + protocol);
            var web =
                    WebClient.builder()
                            .filter(
                                    (request, next) ->
                                            Mono.defer(
                                                            () -> {
                                                                filterEntries.incrementAndGet();
                                                                installForeign();
                                                                probe.revoked.set(true);
                                                                return next.exchange(request);
                                                            })
                                                    .subscribeOn(scheduler))
                            .build();
            var relay = new DirectUpstreamRelayClient(web, properties(server), null, JSON);
            try {
                try (var scope = KnowledgeModelAttemptScope.open(probe::check)) {
                    assertSame(
                            probe.changed,
                            assertThrows(
                                    ResponseStatusException.class,
                                    () -> complete(relay, server, protocol)));
                    assertSame(probe.changed, scope.terminalFailure());
                }
                probe.assertContext();
                assertEquals(1, filterEntries.get());
                assertTrue(probe.workerChecks.get() > 0);
                assertEquals(0, server.getRequestCount());
            } finally {
                scheduler.dispose();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "openai-responses", "anthropic", "gemini"})
    void aRetryingFilterRechecksTheSameFixedGuardAtEveryExchangeSubscription(String protocol)
            throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var probe = new Probe();
            probe.install();
            server.setDispatcher(
                    new Dispatcher() {
                        @Override
                        public MockResponse dispatch(RecordedRequest request) {
                            probe.revoked.set(true);
                            return new MockResponse().setResponseCode(503).setBody("unavailable");
                        }
                    });
            var web =
                    WebClient.builder()
                            .filter(
                                    (request, next) ->
                                            next.exchange(request)
                                                    .flatMap(
                                                            KnowledgeTransportAttemptTest
                                                                    ::successfulResponse)
                                                    .retry(2))
                            .build();
            var relay = new DirectUpstreamRelayClient(web, properties(server), null, JSON);
            try (var scope = KnowledgeModelAttemptScope.open(probe::check)) {
                assertSame(
                        probe.changed,
                        assertThrows(
                                ResponseStatusException.class,
                                () -> complete(relay, server, protocol)));
                assertSame(probe.changed, scope.terminalFailure());
            }
            assertEquals(1, server.getRequestCount(), "Filter retry must not resubmit stale input");
            var request = server.takeRequest(3, TimeUnit.SECONDS);
            assertNotNull(request);
            assertTrue(request.getBody().readUtf8().contains(INPUT));
            probe.assertContext();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void adapterExitClosesItsOwnLeaseBeforeTheParentScopeAndBlocksLateFilterWork(boolean success)
            throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(reply());
            var probe = new Probe();
            probe.install();
            var capturedNext = new AtomicReference<ExchangeFunction>();
            var capturedRequest = new AtomicReference<ClientRequest>();
            var rejected = new IllegalStateException("controlled filter rejection");
            var web =
                    WebClient.builder()
                            .filter(
                                    (request, next) -> {
                                        capturedNext.set(next);
                                        capturedRequest.set(request);
                                        return success
                                                ? next.exchange(request)
                                                : Mono.error(rejected);
                                    })
                            .build();
            var relay = new DirectUpstreamRelayClient(web, properties(server), null, JSON);
            try (var parent = KnowledgeModelAttemptScope.open(probe::check)) {
                if (success) assertEquals("accepted", complete(relay, server, "openai"));
                else
                    assertSame(
                            rejected,
                            assertThrows(
                                    IllegalStateException.class,
                                    () -> complete(relay, server, "openai")));
                assertNull(parent.terminalFailure());
                assertNotNull(capturedNext.get());
                assertNotNull(capturedRequest.get());
                assertThrows(
                        CancellationException.class,
                        () ->
                                capturedNext
                                        .get()
                                        .exchange(capturedRequest.get())
                                        .block(Duration.ofSeconds(2)));
                assertInstanceOf(CancellationException.class, parent.terminalFailure());
            }
            assertEquals(success ? 1 : 0, server.getRequestCount());
            probe.assertContext();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void wrappedFilterCancellationKeepsTheOriginalObjectAndNeverStartsHttp(boolean wrapped)
            throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var probe = new Probe();
            probe.install();
            var cancelled = new CancellationException("controlled filter cancellation");
            var web =
                    WebClient.builder()
                            .filter(
                                    (request, next) ->
                                            Mono.error(
                                                    wrapped
                                                            ? new CompletionException(cancelled)
                                                            : cancelled))
                            .build();
            var relay = new DirectUpstreamRelayClient(web, properties(server), null, JSON);
            try (var scope = KnowledgeModelAttemptScope.open(probe::check)) {
                assertSame(
                        cancelled,
                        assertThrows(
                                CancellationException.class,
                                () -> complete(relay, server, "openai")));
                assertSame(cancelled, scope.terminalFailure());
            }
            assertEquals(0, server.getRequestCount());
            probe.assertContext();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "openai-responses", "anthropic", "gemini"})
    void explicitDnsCancellationWinsOverRevocationDiscoveredWhileUnwindingTheSameCallback(
            String protocol) throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var probe = new Probe();
            probe.install();
            var properties = properties(server);
            properties.setClientUpstreamAllowPrivate(false);
            var cancelled = new CancellationException("controlled DNS cancellation");
            var dnsCalls = new AtomicInteger();
            var relay =
                    new DirectUpstreamRelayClient(
                            null,
                            properties,
                            ignored -> {},
                            host -> {
                                dnsCalls.incrementAndGet();
                                probe.revoked.set(true);
                                throw cancelled;
                            },
                            JSON,
                            null);
            try (var scope = KnowledgeModelAttemptScope.open(probe::check)) {
                assertSame(
                        cancelled,
                        assertThrows(
                                CancellationException.class,
                                () -> complete(relay, server, protocol)));
                assertSame(cancelled, scope.terminalFailure());
            }
            assertEquals(1, dnsCalls.get());
            assertEquals(0, server.getRequestCount());
            probe.assertContext();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "openai-responses", "anthropic", "gemini"})
    void theFinalExchangeMonoIsSubscribedUnderCapturedContextAfterAnOuterFilterPollutesItsWorker(
            String protocol) throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(reply());
            var probe = new Probe();
            probe.install();
            var scheduler = Schedulers.newSingle("knowledge-exchange-" + protocol);
            var subscriptions = new AtomicInteger();
            var exchange = ExchangeFunctions.create(new ReactorClientHttpConnector());
            var web =
                    WebClient.builder()
                            .filter(
                                    (request, next) ->
                                            Mono.defer(
                                                            () -> {
                                                                installForeign();
                                                                return next.exchange(request);
                                                            })
                                                    .subscribeOn(scheduler))
                            .exchangeFunction(
                                    request ->
                                            Mono.defer(
                                                    () -> {
                                                        probe.check();
                                                        subscriptions.incrementAndGet();
                                                        return exchange.exchange(request);
                                                    }))
                            .build();
            var relay = new DirectUpstreamRelayClient(web, properties(server), null, JSON);
            try {
                try (var scope = KnowledgeModelAttemptScope.open(probe::check)) {
                    assertEquals("accepted", complete(relay, server, protocol));
                    assertNull(scope.terminalFailure());
                }
                assertEquals(1, subscriptions.get());
                assertTrue(probe.workerChecks.get() > 0);
                assertEquals(1, server.getRequestCount());
                var request = server.takeRequest(3, TimeUnit.SECONDS);
                assertNotNull(request);
                assertTrue(request.getBody().readUtf8().contains(INPUT));
                assertEquals(
                        "transport-key",
                        request.getHeader(
                                        protocol.equals("anthropic")
                                                ? "x-api-key"
                                                : protocol.equals("gemini")
                                                        ? "x-goog-api-key"
                                                        : "Authorization")
                                .replace("Bearer ", ""));
                var restored = new CountDownLatch(1);
                var restorationFailure = new AtomicReference<Throwable>();
                scheduler.schedule(
                        () -> {
                            try {
                                assertEquals("foreign-transport", TenantContext.tenantId());
                                assertEquals("foreign", MDC.get("transport"));
                            } catch (Throwable failure) {
                                restorationFailure.set(failure);
                            } finally {
                                clearContext();
                                restored.countDown();
                            }
                        });
                await(restored);
                assertNull(restorationFailure.get());
                probe.assertContext();
            } finally {
                scheduler.dispose();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nativeParsedAndRawEntryBothBlockAnInternalRetryAfterTheFirstHttpRevokesSources(boolean raw)
            throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var probe = new Probe();
            probe.install();
            server.setDispatcher(
                    new Dispatcher() {
                        @Override
                        public MockResponse dispatch(RecordedRequest request) {
                            probe.revoked.set(true);
                            return new MockResponse().setResponseCode(503).setBody("unavailable");
                        }
                    });
            var properties = properties(server);
            properties.setLlmMaxRetries(2);
            var client = new OpenAiCompatibleChatClient(properties);
            try {
                try (var scope = KnowledgeModelAttemptScope.open(probe::check)) {
                    assertSame(
                            probe.changed,
                            assertThrows(
                                    ResponseStatusException.class,
                                    () -> {
                                        if (raw) client.completeRaw(requestBody(), "transport-key");
                                        else client.complete(requestBody(), "transport-key");
                                    }));
                    assertSame(probe.changed, scope.terminalFailure());
                }
                assertEquals(1, server.getRequestCount());
                probe.assertContext();
            } finally {
                client.destroy();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "openai-responses"})
    void virtualBodyBuilderMutationCannotLeakContextOrSubmitRevokedInput(String protocol)
            throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var probe = new Probe();
            probe.install();
            var properties = properties(server);
            var builds = new AtomicInteger();
            var builder =
                    new LlmRequestBuilder(properties, JSON, null) {
                        @Override
                        public ObjectNode buildRequestBody(
                                String system,
                                String user,
                                boolean stream,
                                List<ChatRequest.MessageItem> history,
                                String model,
                                List<String> images) {
                            builds.incrementAndGet();
                            installForeign();
                            probe.revoked.set(true);
                            return super.buildRequestBody(
                                    system, user, stream, history, model, images);
                        }
                    };
            var relay = new DirectUpstreamRelayClient(null, properties, null, null, JSON, builder);
            try (var scope = KnowledgeModelAttemptScope.open(probe::check)) {
                assertSame(
                        probe.changed,
                        assertThrows(
                                ResponseStatusException.class,
                                () -> complete(relay, server, protocol)));
            }
            assertEquals(1, builds.get());
            assertEquals(0, server.getRequestCount());
            probe.assertContext();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"policy", "builder"})
    void ordinaryHostPolicyAndBuilderHttpExceptionsRetainTheirOriginalObjects(String hook)
            throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var properties = properties(server);
            properties.setClientUpstreamAllowPrivate(!hook.equals("policy"));
            var calls = new AtomicInteger();
            var expected =
                    WebClientResponseException.create(
                            503,
                            "controlled host callback failure",
                            HttpHeaders.EMPTY,
                            "host diagnostic".getBytes(StandardCharsets.UTF_8),
                            StandardCharsets.UTF_8);
            var builder =
                    new LlmRequestBuilder(properties, JSON, null) {
                        @Override
                        public ObjectNode buildRequestBody(
                                String system,
                                String user,
                                boolean stream,
                                List<ChatRequest.MessageItem> history,
                                String model,
                                List<String> images) {
                            calls.incrementAndGet();
                            throw expected;
                        }
                    };
            var relay =
                    new DirectUpstreamRelayClient(
                            null,
                            properties,
                            ignored -> {
                                calls.incrementAndGet();
                                throw expected;
                            },
                            null,
                            JSON,
                            builder);
            assertSame(
                    expected,
                    assertThrows(
                            WebClientResponseException.class,
                            () -> complete(relay, server, "openai")));
            assertEquals(1, calls.get());
            assertEquals(0, server.getRequestCount());
        }
    }

    @ParameterizedTest
    @CsvSource({
        "false,success",
        "true,success",
        "false,revoke",
        "true,revoke",
        "false,cancel",
        "true,cancel",
        "false,foreign-principal",
        "true,foreign-principal"
    })
    void nativeQueuedSubscriptionUsesCapturedIdentityAndCannotStartAfterRevocationOrCancellation(
            boolean raw, String outcome) throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(reply());
            var client = new OpenAiCompatibleChatClient(properties(server));
            var probe = new Probe();
            var scheduled = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var finished = new CountDownLatch(1);
            var armed = new AtomicBoolean(true);
            var error = new AtomicReference<Throwable>();
            var result = new AtomicReference<String>();
            var workerRestored = new AtomicBoolean();
            var interruptRetained = new AtomicBoolean();
            var foreignPrincipalReads = new AtomicInteger();
            var caller =
                    new Thread(
                            () -> {
                                probe.install();
                                try (var scope = KnowledgeModelAttemptScope.open(probe::check)) {
                                    result.set(
                                            raw
                                                    ? client.completeRaw(
                                                            requestBody(), "transport-key")
                                                    : client.complete(
                                                            requestBody(), "transport-key"));
                                } catch (Throwable failure) {
                                    error.set(failure);
                                    interruptRetained.set(Thread.currentThread().isInterrupted());
                                } finally {
                                    try {
                                        probe.assertContext();
                                    } catch (Throwable failure) {
                                        error.compareAndSet(null, failure);
                                    }
                                    clearContext();
                                    Thread.interrupted();
                                }
                            },
                            "knowledge-transport-owner");
            String hook = "knowledge-transport-" + UUID.randomUUID();
            Schedulers.onScheduleHook(
                    hook,
                    task -> {
                        if (Thread.currentThread() != caller || !armed.compareAndSet(true, false))
                            return task;
                        return () -> {
                            scheduled.countDown();
                            try {
                                awaitIgnoringInterrupt(release);
                                installForeign(
                                        outcome.equals("foreign-principal")
                                                ? foreignPrincipalReads
                                                : null);
                                var workerAttributes = RequestContextHolder.getRequestAttributes();
                                var workerObserver = ExecutionProgress.capture();
                                task.run();
                                workerRestored.set(
                                        "foreign-transport".equals(TenantContext.tenantId())
                                                && "foreign".equals(MDC.get("transport"))
                                                && workerAttributes
                                                        == RequestContextHolder
                                                                .getRequestAttributes()
                                                && workerObserver == ExecutionProgress.capture());
                            } finally {
                                clearContext();
                                finished.countDown();
                            }
                        };
                    });
            try {
                caller.start();
                await(scheduled);
                if (outcome.equals("revoke")) probe.revoked.set(true);
                if (outcome.equals("cancel")) {
                    caller.interrupt();
                    caller.join(3_000);
                    assertFalse(
                            caller.isAlive(), "Caller must leave before queued work is released");
                }
                release.countDown();
                caller.join(5_000);
                assertFalse(caller.isAlive());
                await(finished);
                assertTrue(
                        workerRestored.get(),
                        "Explicit worker attachment must restore its baseline");
                if (outcome.equals("success") || outcome.equals("foreign-principal")) {
                    assertNull(error.get());
                    assertEquals(raw ? RESPONSE : "accepted", result.get());
                    assertEquals(1, server.getRequestCount());
                    var request = server.takeRequest(3, TimeUnit.SECONDS);
                    assertNotNull(request);
                    assertEquals("Bearer transport-key", request.getHeader("Authorization"));
                    assertEquals(requestBody(), JSON.readTree(request.getBody().readUtf8()));
                    assertTrue(probe.workerChecks.get() > 0);
                    assertEquals(0, foreignPrincipalReads.get());
                } else if (outcome.equals("revoke")) {
                    assertSame(probe.changed, error.get());
                    assertEquals(0, server.getRequestCount());
                    assertTrue(probe.workerChecks.get() > 0);
                } else {
                    assertInstanceOf(CancellationException.class, error.get());
                    assertTrue(interruptRetained.get());
                    assertEquals(0, server.getRequestCount());
                }
            } finally {
                release.countDown();
                caller.interrupt();
                caller.join(5_000);
                Schedulers.resetOnScheduleHook(hook);
                client.destroy();
            }
        }
    }

    private static final class Probe {
        private final TenantContext.TenantInfo tenant =
                new TenantContext.TenantInfo("transport-owner");
        private final ServletRequestAttributes attributes;
        private final Consumer<ExecutionProgress.Event> observer = ignored -> {};
        private final AtomicBoolean revoked = new AtomicBoolean();
        private final AtomicInteger workerChecks = new AtomicInteger();
        private final ResponseStatusException changed =
                new ResponseStatusException(
                        HttpStatus.SERVICE_UNAVAILABLE, "trusted source changed");
        private Thread owner;

        private Probe() {
            var request = new MockHttpServletRequest();
            request.setUserPrincipal(() -> "alice");
            attributes = new ServletRequestAttributes(request);
        }

        private void install() {
            owner = Thread.currentThread();
            TenantContext.set(tenant);
            RequestContextHolder.setRequestAttributes(attributes);
            MDC.setContextMap(Map.of("transport", "trusted"));
            ExecutionProgress.attach(observer);
        }

        private void check() {
            assertSame(tenant, TenantContext.get());
            assertEquals("trusted", MDC.get("transport"));
            assertSame(observer, ExecutionProgress.capture());
            var request =
                    assertInstanceOf(
                            ServletRequestAttributes.class,
                            RequestContextHolder.getRequestAttributes());
            assertEquals("alice", request.getRequest().getUserPrincipal().getName());
            if (Thread.currentThread() != owner) workerChecks.incrementAndGet();
            if (revoked.get()) throw changed;
        }

        private void assertContext() {
            assertSame(tenant, TenantContext.get());
            assertSame(attributes, RequestContextHolder.getRequestAttributes());
            assertEquals(Map.of("transport", "trusted"), MDC.getCopyOfContextMap());
            assertSame(observer, ExecutionProgress.capture());
        }
    }

    private static String complete(
            DirectUpstreamRelayClient relay, MockWebServer server, String protocol) {
        return relay.complete(
                new UpstreamTarget(
                        protocol, server.url("/v1").uri(), "transport-key", "transport-model"),
                "trusted system",
                INPUT,
                List.of(),
                List.of());
    }

    private static AiAssistantProperties properties(MockWebServer server) {
        var properties = new AiAssistantProperties();
        properties.setBaseUrl(server.url("/v1").toString());
        properties.setClientUpstreamAllowPrivate(true);
        properties.setTimeoutSeconds(5);
        properties.setLlmMaxRetries(0);
        return properties;
    }

    private static ObjectNode requestBody() {
        var body = JSON.createObjectNode().put("model", "transport-model");
        body.putArray("messages").addObject().put("role", "user").put("content", INPUT);
        return body;
    }

    private static MockResponse reply() {
        return new MockResponse().addHeader("Content-Type", "application/json").setBody(RESPONSE);
    }

    private static Mono<ClientResponse> successfulResponse(ClientResponse response) {
        return response.statusCode().isError()
                ? response.createException().flatMap(Mono::error)
                : Mono.just(response);
    }

    private static void installForeign() {
        installForeign(null);
    }

    private static void installForeign(AtomicInteger unavailablePrincipalReads) {
        TenantContext.set(new TenantContext.TenantInfo("foreign-transport"));
        var request =
                unavailablePrincipalReads == null
                        ? new MockHttpServletRequest()
                        : new MockHttpServletRequest() {
                            @Override
                            public java.security.Principal getUserPrincipal() {
                                unavailablePrincipalReads.incrementAndGet();
                                throw new IllegalStateException(
                                        "foreign request identity is unavailable");
                            }
                        };
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        MDC.setContextMap(Map.of("transport", "foreign"));
        ExecutionProgress.attach(ignored -> {});
    }

    private static void clearContext() {
        TenantContext.clear();
        RequestContextHolder.resetRequestAttributes();
        MDC.clear();
        ExecutionProgress.attach(null);
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertTrue(
                latch.await(5, TimeUnit.SECONDS), "Controlled transport boundary must be reached");
    }

    private static void awaitIgnoringInterrupt(CountDownLatch latch) {
        boolean interrupted = false;
        try {
            for (; ; ) {
                try {
                    await(latch);
                    return;
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
