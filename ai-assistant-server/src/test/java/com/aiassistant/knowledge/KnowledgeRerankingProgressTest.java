package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.TenantContext;
import com.aiassistant.knowledge.rerank.KnowledgeReranker;
import com.aiassistant.observability.ExecutionProgress;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

/** Real retrieval and ranking pipelines with a controlled host SPI, never synthetic phase emits. */
class KnowledgeRerankingProgressTest {
    private static final KnowledgeModels.Scope ALICE =
            new KnowledgeModels.Scope("trusted-tenant", "alice");
    private static final String QUERY = "POLICY-KB-17";
    @TempDir Path directory;
    private KnowledgeProperties properties;
    private FileKnowledgeStore store;
    private KnowledgeService knowledge;
    private final List<ExecutionProgress.Event> events = new ArrayList<>();
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger identities = new AtomicInteger();
    private Runnable onIdentity = () -> {};
    private Consumer<List<KnowledgeReranker.Candidate>> onCall = input -> {};
    private Function<List<KnowledgeReranker.Candidate>, List<KnowledgeReranker.Ranking>> ranking =
            input -> input.stream().map(c -> new KnowledgeReranker.Ranking(c.id(), 1d)).toList();
    private final KnowledgeReranker provider =
            new KnowledgeReranker() {
                @Override
                public String identity() {
                    identities.incrementAndGet();
                    onIdentity.run();
                    return "controlled-reranker-v1";
                }

                @Override
                public List<Ranking> rerank(String question, List<Candidate> input) {
                    assertEquals(QUERY, question);
                    assertFalse(Thread.holdsLock(knowledge));
                    assertFalse(Thread.holdsLock(store));
                    calls.incrementAndGet();
                    onCall.accept(input);
                    return ranking.apply(input);
                }
            };

    @BeforeEach
    void setup() {
        properties = new KnowledgeProperties();
        properties.setDirectory(directory.toString());
        properties.setContextExpansionEnabled(false);
        properties.getReranking().setEnabled(true);
        store = new FileKnowledgeStore(properties, new ObjectMapper());
        knowledge = new KnowledgeService(properties, store, null, provider);
    }

    @Test
    void actualProviderAndScoreValidationRunInsideOneRerankingPair() {
        var first = ingest("first.txt", " approved first source");
        var wanted = ingest("wanted.txt", " approved selected source");
        var baseline = knowledge.search(ALICE, null, QUERY, 5);
        var expected =
                baseline.evidence().stream()
                        .filter(e -> e.documentId().equals(wanted.id()))
                        .findFirst()
                        .orElseThrow();
        onCall =
                input -> {
                    assertActiveRanking();
                    assertEquals(2, input.size());
                    assertTrue(input.stream().noneMatch(c -> c.id().contains(first.id())));
                    assertTrue(input.stream().noneMatch(c -> c.id().contains(wanted.id())));
                };
        ranking =
                input ->
                        new java.util.AbstractList<>() {
                            @Override
                            public KnowledgeReranker.Ranking get(int index) {
                                assertActiveRanking();
                                var candidate = input.get(index);
                                return new KnowledgeReranker.Ranking(
                                        candidate.id(),
                                        candidate.text().equals(expected.text()) ? 9 : 0);
                            }

                            @Override
                            public int size() {
                                assertActiveRanking();
                                return input.size();
                            }
                        };
        KnowledgeModels.SearchResult result;
        try (var observer = ExecutionProgress.attach(this::record)) {
            result = knowledge.searchForAnswer(ALICE, null, QUERY, 1);
        }
        assertEquals(List.of(expected), result.evidence());
        assertEquals(1, calls.get());
        assertEquals(2, identities.get());
        assertPipeline();
        assertFalse(events.toString().contains(QUERY));
        assertFalse(events.toString().contains("first.txt"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"throws", "nonfinite", "incomplete"})
    void providerFailureOrInvalidScoresFinishTheActualPhaseAndKeepFailureSanitized(String kind) {
        ingest("policy.txt", " approved policy");
        ranking =
                input -> {
                    assertActiveRanking();
                    if (kind.equals("throws"))
                        throw new IllegalStateException("SECRET provider response");
                    if (kind.equals("incomplete")) return List.of();
                    return List.of(
                            new KnowledgeReranker.Ranking(input.getFirst().id(), Double.NaN));
                };
        try (var observer = ExecutionProgress.attach(this::record)) {
            var failure =
                    assertThrows(
                            ResponseStatusException.class,
                            () -> knowledge.searchForAnswer(ALICE, null, QUERY, 1));
            assertEquals(502, failure.getStatusCode().value());
            assertFalse(failure.toString().contains("SECRET"));
            assertNull(failure.getCause());
        }
        assertEquals(1, calls.get());
        assertPipeline();
    }

    @ParameterizedTest
    @ValueSource(strings = {"delete", "replace"})
    void sourceMutationDuringTheActualProviderCannotPublishOldEvidence(String mutation) {
        var original = ingest("policy.txt", " approved original policy");
        onCall = input -> mutate(original, mutation);
        try (var observer = ExecutionProgress.attach(this::record)) {
            assertSourceChanged(() -> knowledge.searchForAnswer(ALICE, null, QUERY, 1));
        }
        assertEquals(1, calls.get());
        assertPipeline();
    }

    @Test
    void aSourceRevokedByIdentityPreflightHasRetrievalButNoRerankingOrProviderCall() {
        var original = ingest("policy.txt", " approved policy");
        onIdentity = () -> assertTrue(knowledge.delete(ALICE, null, original.id()));
        try (var observer = ExecutionProgress.attach(this::record)) {
            assertSourceChanged(() -> knowledge.searchForAnswer(ALICE, null, QUERY, 1));
        }
        assertEquals(0, calls.get());
        assertEquals(1, identities.get());
        assertOnlyRetrieval();
    }

    @ParameterizedTest
    @ValueSource(strings = {"disabled", "empty"})
    void actualRetrievalBypassPathsNeverAnnounceReranking(String kind) {
        if (kind.equals("disabled")) {
            ingest("policy.txt", " approved policy");
            properties.getReranking().setEnabled(false);
        }
        try (var observer = ExecutionProgress.attach(this::record)) {
            var result = knowledge.searchForAnswer(ALICE, null, QUERY, 1);
            assertEquals(kind.equals("empty"), result.evidence().isEmpty());
        }
        assertEquals(0, calls.get());
        assertEquals(0, identities.get());
        assertOnlyRetrieval();
    }

    @ParameterizedTest
    @ValueSource(strings = {"no-provider", "empty", "zero-limit", "budget", "cancelled"})
    void directBypassOrPrevalidationNeverAnnouncesOrCallsRanking(String kind) {
        ingest("policy.txt", " approved policy");
        var candidates = knowledge.search(ALICE, null, QUERY, 1);
        var selected =
                kind.equals("empty")
                        ? new KnowledgeModels.SearchResult("lexical", QUERY, List.of(), List.of())
                        : candidates;
        var checks = new AtomicInteger();
        try (var observer = ExecutionProgress.attach(this::record)) {
            if (kind.equals("cancelled")) Thread.currentThread().interrupt();
            try {
                Runnable action =
                        () ->
                                KnowledgeReranking.rerank(
                                        kind.equals("no-provider") ? null : provider,
                                        selected,
                                        kind.equals("zero-limit") ? 0 : 1,
                                        kind.equals("budget") ? 1 : 10_000,
                                        checks::incrementAndGet);
                if (kind.equals("budget")) {
                    assertEquals(
                            413,
                            assertThrows(ResponseStatusException.class, action::run)
                                    .getStatusCode()
                                    .value());
                } else if (kind.equals("cancelled")) {
                    assertThrows(CancellationException.class, action::run);
                    assertTrue(Thread.currentThread().isInterrupted());
                } else {
                    action.run();
                }
            } finally {
                if (kind.equals("cancelled")) Thread.interrupted();
            }
        }
        assertEquals(0, checks.get());
        assertEquals(0, calls.get());
        assertEquals(0, identities.get());
        assertTrue(events.isEmpty());
    }

    @Test
    void trustedPreflightRejectionIsUnchangedAndHasNoRerankingEvents() {
        ingest("policy.txt", " approved policy");
        var candidates = knowledge.search(ALICE, null, QUERY, 1);
        var expected = new ResponseStatusException(HttpStatus.FORBIDDEN, "Source access revoked");
        try (var observer = ExecutionProgress.attach(this::record)) {
            assertSame(
                    expected,
                    assertThrows(
                            ResponseStatusException.class,
                            () ->
                                    KnowledgeReranking.rerank(
                                            provider,
                                            candidates,
                                            1,
                                            10_000,
                                            () -> {
                                                throw expected;
                                            })));
        }
        assertEquals(0, calls.get());
        assertTrue(events.isEmpty());
    }

    @Test
    void observerBoundaryRepeatsTheTrustedCheckAndPreservesTrustedFailureWithoutSanitizing() {
        ingest("policy.txt", " approved policy");
        var candidates = knowledge.search(ALICE, null, QUERY, 1);
        var checks = new AtomicInteger();
        var expected = new ResponseStatusException(HttpStatus.CONFLICT, "Source version changed");
        try (var observer = ExecutionProgress.attach(this::record)) {
            assertSame(
                    expected,
                    assertThrows(
                            ResponseStatusException.class,
                            () ->
                                    KnowledgeReranking.rerank(
                                            provider,
                                            candidates,
                                            1,
                                            10_000,
                                            () -> {
                                                if (checks.incrementAndGet() == 2) throw expected;
                                            })));
        }
        assertEquals(2, checks.get());
        assertEquals(0, calls.get());
        assertPair(ExecutionProgress.Stage.RERANKING, events);
    }

    @Test
    void cancellingStartedObserverPreventsTheActualProviderCallAndStillFinishes() {
        ingest("policy.txt", " approved policy");
        try (var observer =
                ExecutionProgress.attach(
                        event -> {
                            record(event);
                            if (event.stage() == ExecutionProgress.Stage.RERANKING
                                    && event.state() == ExecutionProgress.State.STARTED)
                                Thread.currentThread().interrupt();
                        })) {
            try {
                assertThrows(
                        CancellationException.class,
                        () -> knowledge.searchForAnswer(ALICE, null, QUERY, 1));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }
        assertEquals(0, calls.get());
        assertPipeline();
    }

    @Test
    void actualProviderCancellationPropagatesUnchangedAndFinishes() {
        ingest("policy.txt", " approved policy");
        var expected = new CancellationException("controlled provider cancellation");
        ranking =
                input -> {
                    throw expected;
                };
        try (var observer = ExecutionProgress.attach(this::record)) {
            assertSame(
                    expected,
                    assertThrows(
                            CancellationException.class,
                            () -> knowledge.searchForAnswer(ALICE, null, QUERY, 1)));
        }
        assertEquals(1, calls.get());
        assertPipeline();
    }

    @ParameterizedTest
    @ValueSource(strings = {"delete", "replace"})
    void startedObserverSourceMutationIsRecheckedBeforeAnyProviderSeesText(String mutation) {
        var original = ingest("policy.txt", " approved original policy");
        try (var observer =
                ExecutionProgress.attach(
                        event -> {
                            record(event);
                            if (event.stage() == ExecutionProgress.Stage.RERANKING
                                    && event.state() == ExecutionProgress.State.STARTED)
                                mutate(original, mutation);
                        })) {
            assertSourceChanged(() -> knowledge.searchForAnswer(ALICE, null, QUERY, 1));
        }
        assertEquals(0, calls.get());
        assertPipeline();
    }

    @Test
    void finishedObserverCannotRevokeAnUnselectedCandidateAndPublishTheWinner() {
        var wanted = ingest("wanted.txt", " approved selected source");
        var omitted = ingest("omitted.txt", " approved omitted source");
        ranking =
                input ->
                        input.stream()
                                .map(
                                        c ->
                                                new KnowledgeReranker.Ranking(
                                                        c.id(),
                                                        c.text().contains("selected") ? 9 : 0))
                                .toList();
        try (var observer =
                ExecutionProgress.attach(
                        event -> {
                            record(event);
                            if (event.stage() == ExecutionProgress.Stage.RERANKING
                                    && event.state() == ExecutionProgress.State.FINISHED)
                                assertTrue(knowledge.delete(ALICE, null, omitted.id()));
                        })) {
            assertSourceChanged(() -> knowledge.searchForAnswer(ALICE, null, QUERY, 1));
        }
        assertTrue(store.get(ALICE, wanted.id()).isPresent());
        assertTrue(store.get(ALICE, omitted.id()).isEmpty());
        assertEquals(1, calls.get());
        assertPipeline();
    }

    @Test
    void throwingObserversRestoreTrustedContextBeforeActualProviderAndFinalReturn() {
        ingest("policy.txt", " approved policy");
        var previousTenant = TenantContext.get();
        var previousRequest = RequestContextHolder.getRequestAttributes();
        var previousMdc = MDC.getCopyOfContextMap();
        var previousObserver = ExecutionProgress.capture();
        var tenant = new TenantContext.TenantInfo(ALICE.tenantId());
        var request = new MockHttpServletRequest();
        request.setUserPrincipal(() -> ALICE.userId());
        var attributes = new ServletRequestAttributes(request);
        var observerReference = new AtomicReference<Consumer<ExecutionProgress.Event>>();
        var unexpectedNotifications = new AtomicInteger();
        Consumer<ExecutionProgress.Event> observer =
                event -> {
                    record(event);
                    TenantContext.set(new TenantContext.TenantInfo("untrusted-observer"));
                    RequestContextHolder.setRequestAttributes(
                            new ServletRequestAttributes(new MockHttpServletRequest()));
                    MDC.put("request-id", "untrusted-observer");
                    ExecutionProgress.attach(ignored -> unexpectedNotifications.incrementAndGet());
                    throw new IllegalStateException("observer failure must remain isolated");
                };
        observerReference.set(observer);
        onCall =
                input -> {
                    assertSame(tenant, TenantContext.get());
                    assertEquals("trusted-request", MDC.get("request-id"));
                    var current =
                            assertInstanceOf(
                                    ServletRequestAttributes.class,
                                    RequestContextHolder.getRequestAttributes());
                    assertEquals(ALICE.userId(), current.getRequest().getUserPrincipal().getName());
                    assertSame(observerReference.get(), ExecutionProgress.capture());
                    assertActiveRanking();
                };
        try {
            TenantContext.set(tenant);
            RequestContextHolder.setRequestAttributes(attributes);
            MDC.put("request-id", "trusted-request");
            try (var scope = ExecutionProgress.attach(observer)) {
                var result = knowledge.searchForAnswer(ALICE, null, QUERY, 1);
                assertEquals(1, result.evidence().size());
                assertSame(tenant, TenantContext.get());
                assertSame(attributes, RequestContextHolder.getRequestAttributes());
                assertEquals("trusted-request", MDC.get("request-id"));
                assertSame(observer, ExecutionProgress.capture());
            }
            assertSame(previousObserver, ExecutionProgress.capture());
        } finally {
            if (previousTenant == null) TenantContext.clear();
            else TenantContext.set(previousTenant);
            if (previousRequest == null) RequestContextHolder.resetRequestAttributes();
            else RequestContextHolder.setRequestAttributes(previousRequest);
            if (previousMdc == null) MDC.clear();
            else MDC.setContextMap(previousMdc);
        }
        assertEquals(0, unexpectedNotifications.get());
        assertEquals(1, calls.get());
        assertPipeline();
    }

    private KnowledgeModels.DocumentSummary ingest(String name, String suffix) {
        return knowledge.ingest(ALICE, null, name, QUERY + suffix, null);
    }

    private void mutate(KnowledgeModels.DocumentSummary source, String mutation) {
        if (mutation.equals("replace"))
            knowledge.ingest(
                    ALICE, null, source.sourceName(), QUERY + " revised policy", source.id());
        else assertTrue(knowledge.delete(ALICE, null, source.id()));
    }

    private void record(ExecutionProgress.Event event) {
        assertFalse(Thread.holdsLock(knowledge));
        assertFalse(Thread.holdsLock(store));
        events.add(event);
    }

    private void assertActiveRanking() {
        assertEquals(3, events.size());
        assertEquals(ExecutionProgress.Stage.RERANKING, events.getLast().stage());
        assertEquals(ExecutionProgress.State.STARTED, events.getLast().state());
    }

    private void assertOnlyRetrieval() {
        assertPair(ExecutionProgress.Stage.RETRIEVAL, events);
    }

    private void assertPipeline() {
        assertEquals(4, events.size());
        assertPair(ExecutionProgress.Stage.RETRIEVAL, events.subList(0, 2));
        assertPair(ExecutionProgress.Stage.RERANKING, events.subList(2, 4));
    }

    private static void assertPair(
            ExecutionProgress.Stage stage, List<ExecutionProgress.Event> phase) {
        assertEquals(2, phase.size());
        assertEquals(
                List.of(stage, stage), phase.stream().map(ExecutionProgress.Event::stage).toList());
        assertEquals(
                List.of(ExecutionProgress.State.STARTED, ExecutionProgress.State.FINISHED),
                phase.stream().map(ExecutionProgress.Event::state).toList());
        assertEquals(0, phase.getFirst().durationMs());
        assertTrue(phase.getLast().durationMs() >= 0);
        assertTrue(phase.stream().allMatch(e -> e.timestampMs() > 0));
    }

    private static void assertSourceChanged(Runnable action) {
        assertEquals(
                503,
                assertThrows(ResponseStatusException.class, action::run).getStatusCode().value());
    }
}
