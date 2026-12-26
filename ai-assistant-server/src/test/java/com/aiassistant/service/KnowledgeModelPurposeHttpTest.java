package com.aiassistant.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.aiassistant.autoconfigure.AiAssistantLlmAutoConfiguration;
import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.config.TenantContext;
import com.aiassistant.knowledge.FileKnowledgeStore;
import com.aiassistant.knowledge.KnowledgeAnswerService;
import com.aiassistant.knowledge.KnowledgeModels;
import com.aiassistant.knowledge.KnowledgeProperties;
import com.aiassistant.knowledge.KnowledgeService;
import com.aiassistant.observability.ExecutionProgress;
import com.aiassistant.routing.ModelRouter;
import com.aiassistant.service.llm.KnowledgeModelPolicy;
import com.aiassistant.service.llm.KnowledgeOutputLimitException;
import com.aiassistant.service.llm.OpenAiCompatibleChatClient;
import com.aiassistant.service.llm.UpstreamConfigResolver;
import com.aiassistant.service.llm.UpstreamTarget;
import com.aiassistant.spi.ChatInterceptor;
import com.aiassistant.stats.TokenUsageTracker;
import com.aiassistant.tool.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

/** Actual native request bodies for server-owned knowledge model selection. */
class KnowledgeModelPurposeHttpTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final KnowledgeModels.Scope ALICE =
            new KnowledgeModels.Scope("purpose-tenant", "alice");
    private static final String DEFAULT_MODEL = "provider-answer-model";
    private static final String CLIENT_MODEL = "approved-client-answer-model";
    private static final String REVIEW_MODEL = "server-private-review-model";
    private static final String PURPOSE_ANSWER_MODEL = "purpose-answer-model";
    private static final String PURPOSE_REVIEW_MODEL = "purpose-review-model";
    private static final String API_KEY = "purpose-native-secret";
    private static final String QUERY = "POLICY-PURPOSE-19";
    private static final String QUOTE = "报销金额为1234.56元，须经主管批准。";
    private static final String SOURCE = QUERY + " " + QUOTE;
    private static final String CLAIM = "报销金额为1234.56元，须经主管批准。";

    @TempDir Path directory;
    private MockHttpServletRequest request;

    @BeforeEach
    void installTrustedCaller() {
        TenantContext.set(new TenantContext.TenantInfo(ALICE.tenantId()));
        request = new MockHttpServletRequest();
        request.setUserPrincipal(ALICE::userId);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @AfterEach
    void clearCaller() {
        RequestContextHolder.resetRequestAttributes();
        TenantContext.clear();
        Thread.interrupted();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void explicitServerReviewModelOutsideClientAllowlistReachesTheActualReviewHttpBody(
            boolean approvedClientModel) throws Exception {
        try (var fixture = new Fixture()) {
            fixture.knowledgeProperties.getGrounding().setReviewModel(REVIEW_MODEL);
            String requestedModel = approvedClientModel ? CLIENT_MODEL : null;
            String answerModel = approvedClientModel ? CLIENT_MODEL : DEFAULT_MODEL;
            var clientModelsBefore = fixture.properties.listModelsForClient();
            assertEquals(List.of(CLIENT_MODEL), clientModelsBefore);
            assertEquals(DEFAULT_MODEL, fixture.properties.resolveEffectiveModel(REVIEW_MODEL));
            var events = new CopyOnWriteArrayList<ExecutionProgress.Event>();

            KnowledgeModels.AnswerResult result;
            try (var ignored = ExecutionProgress.attach(events::add)) {
                result = fixture.answers.answer(ALICE, null, QUERY, 1, requestedModel, request);
            }

            assertEquals("claims_model_checked", result.groundingStatus());
            assertTrue(result.modelCalled());
            assertEquals(CLAIM, result.claims().getFirst().text());
            assertTrue(result.answer().startsWith("报销金额为1234\\.56元，须经主管批准。 [来源1]"));
            assertEquals(1, result.evidence().size());
            assertEquals(SOURCE, result.evidence().getFirst().text());
            assertEquals(QUOTE, result.claims().getFirst().citations().getFirst().quote());
            assertEquals(
                    2, fixture.virtualCalls.size(), "Keep the old four-argument virtual entry");
            assertEquals(requestedModel, fixture.virtualCalls.getFirst().model());
            assertEquals(REVIEW_MODEL, fixture.virtualCalls.getLast().model());
            assertNull(fixture.virtualCalls.getFirst().upstream());
            assertNull(fixture.virtualCalls.getLast().upstream());
            assertFalse(fixture.virtualCalls.getFirst().context().has("proposal"));
            assertTrue(fixture.virtualCalls.getLast().context().has("proposal"));
            assertEquals(2, fixture.server.getRequestCount(), "No third repair or model call");
            var proposal = fixture.takeBody();
            var review = fixture.takeBody();
            assertEquals(answerModel, proposal.path("model").asText());
            assertFalse(proposal.has("tools"));
            assertFalse(review.has("tools"));
            assertEquals(
                    SOURCE, userContext(proposal).path("sources").get(0).path("text").asText());
            assertEquals(SOURCE, userContext(review).path("sources").get(0).path("text").asText());
            assertEquals(clientModelsBefore, fixture.properties.listModelsForClient());
            assertEquals(List.of(CLIENT_MODEL), fixture.properties.getAllowedModels());
            assertEquals(DEFAULT_MODEL, fixture.properties.resolveEffectiveModel(REVIEW_MODEL));
            assertEquals(
                    List.of(
                            ExecutionProgress.State.STARTED,
                            ExecutionProgress.State.FINISHED,
                            ExecutionProgress.State.STARTED,
                            ExecutionProgress.State.FINISHED),
                    events.stream()
                            .filter(event -> event.stage() == ExecutionProgress.Stage.GENERATION)
                            .map(ExecutionProgress.Event::state)
                            .toList());
            assertEquals(
                    REVIEW_MODEL,
                    review.path("model").asText(),
                    "A server review model must not be rejected by the client model allowlist");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resolvedDirectHeadersPreserveModelPriorityAndEntryCapsAcrossActualGroundingCalls(
            boolean explicitReviewModel) throws Exception {
        var owner = new AtomicReference<Fixture>();
        var before = new AtomicInteger();
        var interceptor =
                new ChatInterceptor() {
                    @Override
                    public ChatContext beforeChat(ChatContext context) {
                        assertEquals("knowledge_answer", context.operation());
                        if (before.incrementAndGet() == 1) {
                            owner.get().properties.setMaxTokens(70);
                        }
                        return context;
                    }
                };
        try (var fixture =
                new Fixture(
                        properties -> {
                            purposeSettings(properties);
                            properties.setClientUpstreamAllowPrivate(true);
                        },
                        properties -> new AiAssistantLlmAutoConfiguration().modelRouter(properties),
                        List.of(interceptor),
                        null)) {
            owner.set(fixture);
            // Provider reasoning is separate from both the proposal and the review JSON.
            fixture.replies = requestBody -> supportedReply(requestBody, true);
            fixture.knowledgeProperties
                    .getGrounding()
                    .setReviewModel(explicitReviewModel ? REVIEW_MODEL : "");
            String upstreamModel = "client-upstream-header-model";
            String directKey = "purpose-direct-secret";
            var endpoint = fixture.server.url("/v1").uri();
            request.addHeader(UpstreamConfigResolver.HEADER_PROTOCOL, "openai");
            request.addHeader(UpstreamConfigResolver.HEADER_BASE_URL, endpoint.toString());
            request.addHeader(UpstreamConfigResolver.HEADER_API_KEY, directKey);
            request.addHeader(UpstreamConfigResolver.HEADER_MODEL, upstreamModel);
            var events = new CopyOnWriteArrayList<ExecutionProgress.Event>();

            KnowledgeModels.AnswerResult result;
            try (var ignored = ExecutionProgress.attach(events::add)) {
                result = fixture.answer(CLIENT_MODEL);
            }

            assertEquals("claims_model_checked", result.groundingStatus());
            assertTrue(result.modelCalled());
            assertEquals(CLAIM, result.claims().getFirst().text());
            assertTrue(result.answer().startsWith("报销金额为1234\\.56元，须经主管批准。 [来源1]"));
            assertEquals(SOURCE, result.evidence().getFirst().text());
            assertEquals(QUOTE, result.claims().getFirst().citations().getFirst().quote());
            assertEquals(2, before.get());
            assertEquals(70, fixture.properties.getMaxTokens());
            assertEquals(2, fixture.server.getRequestCount());
            assertEquals(2, fixture.virtualCalls.size());
            assertEquals(CLIENT_MODEL, fixture.virtualCalls.getFirst().model());
            assertEquals(
                    explicitReviewModel ? REVIEW_MODEL : CLIENT_MODEL,
                    fixture.virtualCalls.getLast().model());
            var proposalTarget = fixture.virtualCalls.getFirst().upstream();
            var reviewTarget = fixture.virtualCalls.getLast().upstream();
            for (var target : List.of(proposalTarget, reviewTarget)) {
                assertNotNull(target);
                assertEquals("openai", target.protocol());
                assertEquals(endpoint, target.baseUri());
                assertEquals(directKey, target.apiKey());
                assertNull(target.reasoningEffort());
            }
            assertEquals(upstreamModel, proposalTarget.model());
            assertEquals(explicitReviewModel ? REVIEW_MODEL : upstreamModel, reviewTarget.model());
            var proposal = fixture.takeBody(directKey);
            var review = fixture.takeBody(directKey);
            assertModelAndCap(proposal, upstreamModel, 130);
            assertModelAndCap(review, explicitReviewModel ? REVIEW_MODEL : upstreamModel, 60);
            assertFalse(userContext(proposal).has("proposal"));
            assertTrue(userContext(review).has("proposal"));
            for (var body : List.of(proposal, review)) {
                assertEquals(QUERY, userContext(body).path("question").asText());
                assertEquals(
                        SOURCE, userContext(body).path("sources").get(0).path("text").asText());
            }
            assertEquals(
                    List.of(
                            ExecutionProgress.State.STARTED,
                            ExecutionProgress.State.FINISHED,
                            ExecutionProgress.State.STARTED,
                            ExecutionProgress.State.FINISHED),
                    events.stream()
                            .filter(event -> event.stage() == ExecutionProgress.Stage.GENERATION)
                            .map(ExecutionProgress.Event::state)
                            .toList());
        }
    }

    @ParameterizedTest
    @MethodSource("routingPriorities")
    void nativePurposeModelsKeepClientAndTrustedReviewPrioritiesInActualBodies(
            String requested, boolean trustedReview, String expectedAnswer, String expectedReview)
            throws Exception {
        try (var fixture = new Fixture(KnowledgeModelPurposeHttpTest::purposeSettings)) {
            fixture.knowledgeProperties
                    .getGrounding()
                    .setReviewModel(trustedReview ? REVIEW_MODEL : "");

            assertEquals("claims_model_checked", fixture.answer(requested).groundingStatus());

            assertModelAndCap(fixture.takeBody(), expectedAnswer, 130);
            assertModelAndCap(fixture.takeBody(), expectedReview, 60);
            assertEquals(2, fixture.server.getRequestCount());
            assertEquals(List.of(CLIENT_MODEL), fixture.properties.listModelsForClient());
        }
    }

    private static Stream<Arguments> routingPriorities() {
        return Stream.of(
                        new String[] {null, PURPOSE_ANSWER_MODEL, PURPOSE_REVIEW_MODEL},
                        new String[] {CLIENT_MODEL, CLIENT_MODEL, CLIENT_MODEL},
                        new String[] {DEFAULT_MODEL, DEFAULT_MODEL, DEFAULT_MODEL},
                        new String[] {
                            "unapproved-client-model", PURPOSE_ANSWER_MODEL, PURPOSE_REVIEW_MODEL
                        })
                .flatMap(
                        row ->
                                Stream.of(
                                        Arguments.of(row[0], false, row[1], row[2]),
                                        Arguments.of(row[0], true, row[1], REVIEW_MODEL)));
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void manualConstructionWithoutARouterUsesPurposeModelsAndStillHonorsApprovedClientModels(
            boolean approvedClient, boolean declaredReviewModel) throws Exception {
        try (var fixture =
                new Fixture(
                        properties -> {
                            purposeSettings(properties);
                            if (!declaredReviewModel) {
                                properties.getKnowledgeModels().getReview().setModel("");
                            }
                        },
                        ignored -> null,
                        List.of(),
                        null)) {
            assertEquals(
                    "claims_model_checked",
                    fixture.answer(approvedClient ? CLIENT_MODEL : null).groundingStatus());

            assertModelAndCap(
                    fixture.takeBody(), approvedClient ? CLIENT_MODEL : PURPOSE_ANSWER_MODEL, 130);
            assertModelAndCap(
                    fixture.takeBody(),
                    approvedClient
                            ? CLIENT_MODEL
                            : declaredReviewModel ? PURPOSE_REVIEW_MODEL : PURPOSE_ANSWER_MODEL,
                    60);
            assertEquals(2, fixture.server.getRequestCount());
        }
    }

    @ParameterizedTest
    @CsvSource({"inherit,inherit", "120,40", "2000,1500", "inherit,50", "70,inherit"})
    void effectiveOutputCapsInheritOrClampToGlobalWithoutChangingSharedConfiguration(
            String answerCap, String reviewCap) throws Exception {
        Integer answer = "inherit".equals(answerCap) ? null : Integer.valueOf(answerCap);
        Integer review = "inherit".equals(reviewCap) ? null : Integer.valueOf(reviewCap);
        try (var fixture =
                new Fixture(
                        properties -> {
                            properties.getKnowledgeModels().getAnswer().setMaxOutputTokens(answer);
                            properties.getKnowledgeModels().getReview().setMaxOutputTokens(review);
                        })) {
            assertEquals("claims_model_checked", fixture.answer(null).groundingStatus());

            assertModelAndCap(
                    fixture.takeBody(),
                    DEFAULT_MODEL,
                    answer == null ? 900 : Math.min(900, answer));
            assertModelAndCap(
                    fixture.takeBody(),
                    DEFAULT_MODEL,
                    review == null ? 900 : Math.min(900, review));
            assertEquals(900, fixture.properties.getMaxTokens());
            assertEquals(
                    answer,
                    fixture.properties.getKnowledgeModels().getAnswer().getMaxOutputTokens());
            assertEquals(
                    review,
                    fixture.properties.getKnowledgeModels().getReview().getMaxOutputTokens());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void emptyPurposeModelConfigurationPreservesTheLegacyCustomRouterKey(boolean reviewBudget)
            throws Exception {
        var routed = new CopyOnWriteArrayList<String>();
        var operations = new CopyOnWriteArrayList<String>();
        var interceptor =
                new ChatInterceptor() {
                    @Override
                    public ChatContext beforeChat(ChatContext context) {
                        operations.add(context.operation());
                        return context;
                    }
                };
        try (var fixture =
                new Fixture(
                        properties -> {
                            if (reviewBudget) {
                                properties.getKnowledgeModels().getReview().setMaxOutputTokens(88);
                            }
                        },
                        properties ->
                                new ModelRouter(DEFAULT_MODEL) {
                                    @Override
                                    public RoutingDecision route(
                                            String task, String tenant, int estimate) {
                                        routed.add(task);
                                        return new RoutingDecision(
                                                "legacy-router-answer", "host-rule", null);
                                    }
                                },
                        List.of(interceptor),
                        null)) {
            assertEquals("claims_model_checked", fixture.answer(null).groundingStatus());

            assertModelAndCap(fixture.takeBody(), "legacy-router-answer", 900);
            assertModelAndCap(fixture.takeBody(), "legacy-router-answer", reviewBudget ? 88 : 900);
            assertEquals(List.of("knowledge_answer", "knowledge_answer"), routed);
            assertEquals(List.of("knowledge_answer", "knowledge_answer"), operations);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void everyFallbackOrInternalRetryRetainsTheCapturedCapAndCompleteEvidence(boolean internalRetry)
            throws Exception {
        var calls = new AtomicInteger();
        try (var fixture =
                new Fixture(
                        properties -> {
                            purposeSettings(properties);
                            properties.setLlmMaxRetries(internalRetry ? 1 : 0);
                        })) {
            fixture.router.setFallbackChain(List.of("purpose-fallback-model"));
            fixture.replies =
                    request -> {
                        if (calls.incrementAndGet() == 1) {
                            fixture.properties.setMaxTokens(5000);
                            fixture.properties
                                    .getKnowledgeModels()
                                    .getAnswer()
                                    .setMaxOutputTokens(4000);
                            fixture.properties
                                    .getKnowledgeModels()
                                    .getAnswer()
                                    .setModel("mutated-answer-model");
                            return unavailable();
                        }
                        return supportedReply(request);
                    };
            var events = new CopyOnWriteArrayList<ExecutionProgress.Event>();

            try (var ignored = ExecutionProgress.attach(events::add)) {
                assertEquals("claims_model_checked", fixture.answer(null).groundingStatus());
            }

            var first = fixture.takeBody();
            var second = fixture.takeBody();
            assertModelAndCap(first, PURPOSE_ANSWER_MODEL, 130);
            assertModelAndCap(
                    second, internalRetry ? PURPOSE_ANSWER_MODEL : "purpose-fallback-model", 130);
            assertEquals(userContext(first), userContext(second));
            assertModelAndCap(fixture.takeBody(), PURPOSE_REVIEW_MODEL, 60);
            assertEquals(3, fixture.server.getRequestCount());
            assertEquals(
                    4,
                    events.stream()
                            .filter(event -> event.stage() == ExecutionProgress.Stage.GENERATION)
                            .count());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {5000, 70})
    void entryBudgetSnapshotStillConstrainsATrustedInterceptorChangingModelAndProperties(
            int changedGlobal) throws Exception {
        var owner = new AtomicReference<Fixture>();
        var before = new AtomicInteger();
        var interceptor =
                new ChatInterceptor() {
                    @Override
                    public ChatContext beforeChat(ChatContext context) {
                        if (before.incrementAndGet() == 1) {
                            var properties = owner.get().properties;
                            properties.setMaxTokens(changedGlobal);
                            properties.getKnowledgeModels().getAnswer().setMaxOutputTokens(4000);
                            return context.withModelId("trusted-interceptor-model");
                        }
                        return context;
                    }
                };
        try (var fixture =
                new Fixture(
                        KnowledgeModelPurposeHttpTest::purposeSettings,
                        properties -> new AiAssistantLlmAutoConfiguration().modelRouter(properties),
                        List.of(interceptor),
                        null)) {
            owner.set(fixture);

            assertEquals("claims_model_checked", fixture.answer(null).groundingStatus());

            assertModelAndCap(fixture.takeBody(), "trusted-interceptor-model", 130);
            assertModelAndCap(fixture.takeBody(), PURPOSE_REVIEW_MODEL, 60);
            assertEquals(2, before.get());
            assertEquals(2, fixture.server.getRequestCount());
        }
    }

    @Test
    void nestedIndependentKnowledgeAndOrdinaryCallsDoNotInheritTheOuterReviewPolicy()
            throws Exception {
        var owner = new AtomicReference<Fixture>();
        var nested = new AtomicBoolean();
        var interceptor =
                new ChatInterceptor() {
                    @Override
                    public ChatContext beforeChat(ChatContext context) {
                        if (context.userMessage().contains("\"proposal\"")
                                && nested.compareAndSet(false, true)) {
                            var fixture = owner.get();
                            String independent =
                                    fixture.llm.answerKnowledge(
                                            "Independent evidence-only answer",
                                            fixture.context("nested-answer"),
                                            null,
                                            null);
                            assertTrue(independent.contains("\"status\":\"answered\""));
                            assertEquals(
                                    "ordinary provider answer",
                                    fixture.llm.chat("ordinary nested question"));
                        }
                        return context;
                    }
                };
        try (var fixture =
                new Fixture(
                        KnowledgeModelPurposeHttpTest::purposeSettings,
                        properties -> new AiAssistantLlmAutoConfiguration().modelRouter(properties),
                        List.of(interceptor),
                        null)) {
            owner.set(fixture);

            assertEquals("claims_model_checked", fixture.answer(null).groundingStatus());
            fixture.llm.answerKnowledge(
                    "Later independent answer", fixture.context("later-answer"), null, null);

            assertModelAndCap(fixture.takeBody(), PURPOSE_ANSWER_MODEL, 130);
            var independent = fixture.takeBody();
            assertModelAndCap(independent, PURPOSE_ANSWER_MODEL, 130);
            assertEquals("nested-answer", userContext(independent).path("question").asText());
            assertModelAndCap(fixture.takeBody(), DEFAULT_MODEL, 900);
            assertModelAndCap(fixture.takeBody(), PURPOSE_REVIEW_MODEL, 60);
            var later = fixture.takeBody();
            assertModelAndCap(later, PURPOSE_ANSWER_MODEL, 130);
            assertEquals("later-answer", userContext(later).path("question").asText());
            assertEquals(5, fixture.server.getRequestCount());
        }
    }

    @Test
    void concurrentNativePurposesKeepTheirOwnModelAndCapAtActualSubmission() throws Exception {
        var entered = new CountDownLatch(2);
        var interceptor =
                new ChatInterceptor() {
                    @Override
                    public ChatContext beforeChat(ChatContext context) {
                        entered.countDown();
                        try {
                            assertTrue(
                                    entered.await(2, TimeUnit.SECONDS),
                                    "Both purpose requests must overlap");
                        } catch (InterruptedException failure) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(failure);
                        }
                        return context;
                    }
                };
        try (var fixture =
                        new Fixture(
                                KnowledgeModelPurposeHttpTest::purposeSettings,
                                properties ->
                                        new AiAssistantLlmAutoConfiguration()
                                                .modelRouter(properties),
                                List.of(interceptor),
                                null);
                var workers = Executors.newFixedThreadPool(2)) {
            String answerContext = fixture.context("parallel-answer");
            String reviewContext = fixture.context("parallel-review");
            var answer =
                    workers.submit(
                            () ->
                                    concurrentCall(
                                            fixture,
                                            KnowledgeModelPolicy.Purpose.ANSWER,
                                            answerContext));
            var review =
                    workers.submit(
                            () ->
                                    concurrentCall(
                                            fixture,
                                            KnowledgeModelPolicy.Purpose.REVIEW,
                                            reviewContext));
            assertTrue(answer.get(5, TimeUnit.SECONDS).contains("\"status\":\"answered\""));
            assertTrue(review.get(5, TimeUnit.SECONDS).contains("\"status\":\"answered\""));

            var first = fixture.takeBody();
            var second = fixture.takeBody();
            var bodies =
                    Map.of(
                            userContext(first).path("question").asText(), first,
                            userContext(second).path("question").asText(), second);
            assertModelAndCap(bodies.get("parallel-answer"), PURPOSE_ANSWER_MODEL, 130);
            assertModelAndCap(bodies.get("parallel-review"), PURPOSE_REVIEW_MODEL, 60);
            assertEquals(2, fixture.server.getRequestCount());
            assertEquals(900, fixture.properties.getMaxTokens());
        }
    }

    private static String concurrentCall(
            Fixture fixture, KnowledgeModelPolicy.Purpose purpose, String context) {
        var workerRequest = new MockHttpServletRequest();
        workerRequest.setUserPrincipal(ALICE::userId);
        TenantContext.set(new TenantContext.TenantInfo(ALICE.tenantId()));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(workerRequest));
        try {
            return KnowledgeModelPolicy.withPurpose(
                    purpose,
                    null,
                    () ->
                            fixture.llm.answerKnowledge(
                                    "Complete source context", context, null, null));
        } finally {
            RequestContextHolder.resetRequestAttributes();
            TenantContext.clear();
        }
    }

    @Test
    void originalSourceFailureAfterPolicySelectionStillPreventsHttpAndDoesNotLeakTheReviewPolicy()
            throws Exception {
        var revoked = new AtomicBoolean();
        var original =
                new ResponseStatusException(
                        HttpStatus.SERVICE_UNAVAILABLE, "original purpose source revoked");
        var interceptor =
                new ChatInterceptor() {
                    @Override
                    public ChatContext beforeChat(ChatContext context) {
                        revoked.set(true);
                        return context;
                    }
                };
        try (var fixture =
                new Fixture(
                        KnowledgeModelPurposeHttpTest::purposeSettings,
                        properties -> new AiAssistantLlmAutoConfiguration().modelRouter(properties),
                        List.of(interceptor),
                        null)) {
            String context = fixture.context(QUERY);
            var failed =
                    assertThrows(
                            ResponseStatusException.class,
                            () ->
                                    KnowledgeModelPolicy.withPurpose(
                                            KnowledgeModelPolicy.Purpose.REVIEW,
                                            REVIEW_MODEL,
                                            () ->
                                                    LlmService.withKnowledgeGenerationValidation(
                                                            () -> {
                                                                if (revoked.get()) throw original;
                                                            },
                                                            () ->
                                                                    fixture.llm.answerKnowledge(
                                                                            "Evidence-only review",
                                                                            context,
                                                                            null,
                                                                            null))));
            assertSame(original, failed);
            assertEquals(0, fixture.server.getRequestCount());
            fixture.llm.answerKnowledge("Independent answer after failure", context, null, null);
            assertModelAndCap(fixture.takeBody(), PURPOSE_ANSWER_MODEL, 130);
            assertEquals(1, fixture.server.getRequestCount());
        }
    }

    @Test
    void smallerPurposeCapsKeepConservativeGlobalQuotaReservationsAndActualUsageAccounting()
            throws Exception {
        var tracker = mock(TokenUsageTracker.class);
        when(tracker.tryReserveQuota(anyString(), anyInt())).thenReturn(true);
        try (var fixture =
                new Fixture(
                        KnowledgeModelPurposeHttpTest::purposeSettings,
                        properties -> new AiAssistantLlmAutoConfiguration().modelRouter(properties),
                        List.of(),
                        tracker)) {
            assertEquals("claims_model_checked", fixture.answer(null).groundingStatus());

            assertModelAndCap(fixture.takeBody(), PURPOSE_ANSWER_MODEL, 130);
            assertModelAndCap(fixture.takeBody(), PURPOSE_REVIEW_MODEL, 60);
            verify(tracker, times(2)).tryReserveQuota(ALICE.tenantId(), 900);
            verify(tracker, times(2)).releaseReservation(ALICE.tenantId(), 900);
            verify(tracker).recordUsage(ALICE.tenantId(), PURPOSE_ANSWER_MODEL, 7, 3);
            verify(tracker).recordUsage(ALICE.tenantId(), PURPOSE_REVIEW_MODEL, 7, 3);
            assertEquals(900, fixture.properties.getMaxTokens());
        }
    }

    @Test
    void purposeConfigurationDoesNotCreateAProviderCallWhenNoAuthorizedEvidenceExists()
            throws Exception {
        try (var fixture = new Fixture(KnowledgeModelPurposeHttpTest::purposeSettings)) {
            fixture.knowledge.delete(ALICE, null, fixture.document.id());

            var result = fixture.answer(null);

            assertEquals("no_evidence", result.groundingStatus());
            assertFalse(result.modelCalled());
            assertTrue(result.evidence().isEmpty());
            assertEquals(0, fixture.server.getRequestCount());
            assertTrue(fixture.virtualCalls.isEmpty());
        }
    }

    @ParameterizedTest
    @CsvSource({"false,1", "false,2", "true,1", "true,2"})
    void evenValidJsonCannotPublishWhenProviderReportsTruncation(boolean relay, int stage)
            throws Exception {
        try (var fixture = new Fixture(settings -> settings.setClientUpstreamAllowPrivate(relay))) {
            if (relay) {
                request.addHeader(UpstreamConfigResolver.HEADER_PROTOCOL, "openai");
                request.addHeader(
                        UpstreamConfigResolver.HEADER_BASE_URL,
                        fixture.server.url("/v1").toString());
                request.addHeader(UpstreamConfigResolver.HEADER_API_KEY, "simulator-key");
                request.addHeader(UpstreamConfigResolver.HEADER_MODEL, "simulator-model");
            }
            var turn = new AtomicInteger();
            fixture.replies =
                    request -> {
                        var response = supportedReply(request);
                        if (turn.incrementAndGet() == stage) {
                            response.setBody(
                                    response.getBody()
                                            .readUtf8()
                                            .replace("\"stop\"", "\"length\""));
                        }
                        return response;
                    };
            var failure =
                    assertThrows(KnowledgeOutputLimitException.class, () -> fixture.answer(null));
            assertEquals(HttpStatus.BAD_GATEWAY, failure.getStatusCode());
            assertFalse(failure.toString().contains(QUOTE));
            assertEquals(stage, fixture.server.getRequestCount());
            assertEquals("claims_model_checked", fixture.answer(null).groundingStatus());
            assertEquals(stage + 2, fixture.server.getRequestCount());
        }
    }

    private static void purposeSettings(AiAssistantProperties properties) {
        properties.getKnowledgeModels().getAnswer().setModel(PURPOSE_ANSWER_MODEL);
        properties.getKnowledgeModels().getReview().setModel(PURPOSE_REVIEW_MODEL);
        properties.getKnowledgeModels().getAnswer().setMaxOutputTokens(130);
        properties.getKnowledgeModels().getReview().setMaxOutputTokens(60);
    }

    private static void assertModelAndCap(JsonNode body, String model, int cap) {
        assertNotNull(body);
        assertEquals(model, body.path("model").asText());
        assertTrue(body.path("max_tokens").isIntegralNumber());
        assertEquals(cap, body.path("max_tokens").asInt());
        assertFalse(body.has("max_output_tokens"));
        assertFalse(body.has("max_completion_tokens"));
        assertFalse(body.has("tools"));
    }

    private static MockResponse unavailable() {
        return new MockResponse()
                .setResponseCode(503)
                .addHeader("Content-Type", "application/json")
                .setBody("{\"error\":{\"message\":\"controlled purpose retry\"}}");
    }

    private static String userText(JsonNode body) {
        for (var message : body.path("messages")) {
            if ("user".equals(message.path("role").asText())) {
                return message.path("content").asText();
            }
        }
        fail("Expected the complete structured knowledge context in the actual request");
        return null;
    }

    private static JsonNode userContext(JsonNode body) throws Exception {
        return JSON.readTree(userText(body));
    }

    private static MockResponse supportedReply(RecordedRequest request) {
        return supportedReply(request, false);
    }

    private static MockResponse supportedReply(RecordedRequest request, boolean reasoning) {
        try {
            var body = JSON.readTree(request.getBody().clone().readUtf8());
            if (!userText(body).startsWith("{")) {
                return textReply("ordinary provider answer");
            }
            var context = userContext(body);
            var content = JSON.createObjectNode();
            if (context.has("proposal")) {
                content.put("verdict", "supported");
                var claims = content.putArray("claims");
                for (var claim : context.path("proposal").path("claims")) {
                    claims.addObject()
                            .put("id", claim.path("id").asText())
                            .put("verdict", "supported");
                }
            } else {
                content.put("status", "answered")
                        .putArray("claims")
                        .addObject()
                        .put("text", CLAIM)
                        .putArray("citations")
                        .addObject()
                        .put("source", context.path("sources").get(0).path("citation").asText())
                        .put("quote", QUOTE);
            }
            return textReply(content.toString(), reasoning);
        } catch (Exception failure) {
            throw new AssertionError("Invalid actual knowledge model request", failure);
        }
    }

    private static MockResponse textReply(String content) {
        return textReply(content, false);
    }

    private static MockResponse textReply(String content, boolean reasoning) {
        var envelope = JSON.createObjectNode();
        var message =
                envelope.putArray("choices")
                        .addObject()
                        .put("finish_reason", "stop")
                        .putObject("message")
                        .put("content", content);
        if (reasoning) message.put("reasoning_content", "private-draft");
        envelope.putObject("usage").put("prompt_tokens", 7).put("completion_tokens", 3);
        return new MockResponse()
                .addHeader("Content-Type", "application/json")
                .setBody(envelope.toString());
    }

    private final class Fixture implements AutoCloseable {
        final MockWebServer server = new MockWebServer();
        final AiAssistantProperties properties = new AiAssistantProperties();
        final KnowledgeProperties knowledgeProperties = new KnowledgeProperties();
        final List<VirtualCall> virtualCalls = new CopyOnWriteArrayList<>();
        final OpenAiCompatibleChatClient nativeClient;
        final KnowledgeAnswerService answers;
        final KnowledgeService knowledge;
        final KnowledgeModels.DocumentSummary document;
        final LlmService llm;
        final ModelRouter router;
        volatile Function<RecordedRequest, MockResponse> replies =
                KnowledgeModelPurposeHttpTest::supportedReply;

        Fixture() throws Exception {
            this(ignored -> {});
        }

        Fixture(Consumer<AiAssistantProperties> configure) throws Exception {
            this(
                    configure,
                    settings -> new AiAssistantLlmAutoConfiguration().modelRouter(settings),
                    List.of(),
                    null);
        }

        Fixture(
                Consumer<AiAssistantProperties> configure,
                Function<AiAssistantProperties, ModelRouter> routerFactory,
                List<ChatInterceptor> interceptors,
                TokenUsageTracker tracker)
                throws Exception {
            server.setDispatcher(
                    new Dispatcher() {
                        @Override
                        public MockResponse dispatch(RecordedRequest request) {
                            return replies.apply(request);
                        }
                    });
            server.start();
            properties.setProvider("openai");
            properties.setApiKey(API_KEY);
            properties.setModel(DEFAULT_MODEL);
            properties.setAllowedModels(List.of(CLIENT_MODEL));
            properties.setBaseUrl(server.url("/v1").toString());
            properties.setTimeoutSeconds(3);
            properties.setLlmMaxRetries(0);
            properties.setMaxTokens(900);
            configure.accept(properties);
            router = routerFactory.apply(properties);
            knowledgeProperties.setDirectory(directory.resolve("sources").toString());
            knowledgeProperties.setContextExpansionEnabled(false);
            knowledgeProperties.getGrounding().setEnabled(true);
            knowledgeProperties.setAllowClientUpstream(true);
            knowledge =
                    new KnowledgeService(
                            knowledgeProperties, new FileKnowledgeStore(knowledgeProperties, JSON));
            document = knowledge.ingest(ALICE, null, "差旅制度.md", SOURCE, null);
            nativeClient = new OpenAiCompatibleChatClient(properties);
            llm =
                    new LlmService(
                            properties,
                            null,
                            nativeClient,
                            null,
                            new ToolRegistry(List.of()),
                            null,
                            tracker,
                            router,
                            null,
                            interceptors,
                            null) {
                        @Override
                        public String answerKnowledge(
                                String system,
                                String context,
                                String model,
                                UpstreamTarget upstream) {
                            try {
                                virtualCalls.add(
                                        new VirtualCall(model, upstream, JSON.readTree(context)));
                            } catch (Exception failure) {
                                throw new AssertionError(failure);
                            }
                            return super.answerKnowledge(system, context, model, upstream);
                        }
                    };
            answers =
                    new KnowledgeAnswerService(
                            knowledge,
                            llm,
                            new UpstreamConfigResolver(properties),
                            knowledgeProperties);
        }

        JsonNode takeBody() throws Exception {
            return takeBody(API_KEY);
        }

        JsonNode takeBody(String apiKey) throws Exception {
            var request = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(request, "Expected a real local provider HTTP request");
            assertEquals("/v1/chat/completions", request.getPath());
            assertEquals("Bearer " + apiKey, request.getHeader("Authorization"));
            return JSON.readTree(request.getBody().readUtf8());
        }

        KnowledgeModels.AnswerResult answer(String model) {
            return answers.answer(ALICE, null, QUERY, 1, model, request);
        }

        String context(String question) {
            var context = JSON.createObjectNode().put("question", question);
            var evidence = knowledge.searchForAnswer(ALICE, null, QUERY, 1).evidence().getFirst();
            var source = JSON.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(evidence);
            source.put("citation", "来源1");
            context.putArray("sources").add(source);
            return context.toString();
        }

        @Override
        public void close() throws Exception {
            nativeClient.destroy();
            server.close();
        }
    }

    private record VirtualCall(String model, UpstreamTarget upstream, JsonNode context) {}
}
