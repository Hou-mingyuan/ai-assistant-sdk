package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.knowledge.rerank.KnowledgeReranker;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

class KnowledgePolicyServiceTest {
    private static final KnowledgeModels.Scope OWNER = new KnowledgeModels.Scope("tenant", "owner");
    private static final String DATE = "2025-06-01";
    @TempDir Path directory;

    private KnowledgeProperties properties() {
        var properties = new KnowledgeProperties();
        properties.setDirectory(directory.toString());
        return properties;
    }

    @Test
    void oneCachedIndexAnswersAlternatingHistoricalDatesWithoutFutureOrExpiredTopOneCrowding() {
        var properties = properties();
        var service =
                new KnowledgeService(
                        properties, new FileKnowledgeStore(properties, new ObjectMapper()));
        var old =
                service.ingest(
                        OWNER,
                        null,
                        "old.txt",
                        "TOKEN-71 old amount 100",
                        null,
                        new KnowledgePolicy("travel", "2024-01-01", "2025-01-01"));
        var current =
                service.ingest(
                        OWNER,
                        null,
                        "current.txt",
                        "TOKEN-71 current amount 200",
                        null,
                        new KnowledgePolicy("travel", "2025-01-01", "2026-01-01"));
        var future =
                service.ingest(
                        OWNER,
                        null,
                        "future.txt",
                        "TOKEN-71 future amount 300",
                        null,
                        new KnowledgePolicy("travel", "2026-01-01", null));
        for (int iteration = 0; iteration < 3; iteration++) {
            assertEquals(
                    old.id(),
                    service.search(OWNER, null, "TOKEN-71", 1, null, "2024-06-01")
                            .evidence()
                            .getFirst()
                            .documentId());
            assertEquals(
                    current.id(),
                    service.search(OWNER, null, "TOKEN-71", 1, null, DATE)
                            .evidence()
                            .getFirst()
                            .documentId());
            assertEquals(
                    future.id(),
                    service.search(OWNER, null, "TOKEN-71", 1, null, "2026-01-01")
                            .evidence()
                            .getFirst()
                            .documentId());
        }
    }

    @Test
    void aConflictingWholeCollectionDocumentCannotHideBelowTopOneOrOutsideQueryMatches() {
        var properties = properties();
        var service =
                new KnowledgeService(
                        properties, new FileKnowledgeStore(properties, new ObjectMapper()));
        service.ingest(
                OWNER,
                null,
                "answer.txt",
                "TOKEN-71 specific answer",
                null,
                new KnowledgePolicy("travel", "2024-01-01", null));
        service.ingest(
                OWNER,
                null,
                "hidden.txt",
                "unrelated wording without the query anchor",
                null,
                new KnowledgePolicy("travel", "2025-01-01", null));
        assertThrows(
                KnowledgePolicyConflictException.class,
                () -> service.search(OWNER, null, "TOKEN-71", 1, null, DATE));
    }

    @Test
    void conflictsRemainOwnerAndCollectionScopedAndDoNotInventPolicyForLegacyRecords() {
        var properties = properties();
        var service =
                new KnowledgeService(
                        properties, new FileKnowledgeStore(properties, new ObjectMapper()));
        var source =
                service.ingest(
                        OWNER,
                        "policies",
                        "answer.txt",
                        "TOKEN-71 valid answer",
                        null,
                        new KnowledgePolicy("travel", "2024-01-01", null));
        service.ingest(
                new KnowledgeModels.Scope("tenant", "other"),
                "policies",
                "other-owner.txt",
                "irrelevant",
                null,
                new KnowledgePolicy("travel", "2024-01-01", null));
        service.ingest(
                OWNER,
                "different",
                "other-collection.txt",
                "irrelevant",
                null,
                new KnowledgePolicy("travel", "2024-01-01", null));
        service.ingest(OWNER, "policies", "legacy.txt", "legacy unrelated text", null);
        assertEquals(
                source.id(),
                service.search(OWNER, "policies", "TOKEN-71", 1, null, DATE)
                        .evidence()
                        .getFirst()
                        .documentId());
    }

    @Test
    void lateInsertionIsCaughtByEveryValidationEvenWhenAHostStoreHasNoRevision() {
        var properties = properties();
        var delegate = new FileKnowledgeStore(properties, new ObjectMapper());
        KnowledgeStore noRevision =
                new KnowledgeStore() {
                    public List<KnowledgeModels.Document> list(KnowledgeModels.Scope scope) {
                        return delegate.list(scope);
                    }

                    public Optional<KnowledgeModels.Document> get(
                            KnowledgeModels.Scope scope, String id) {
                        return delegate.get(scope, id);
                    }

                    public void save(
                            KnowledgeModels.Scope scope, KnowledgeModels.Document document) {
                        delegate.save(scope, document);
                    }

                    public boolean delete(KnowledgeModels.Scope scope, String id) {
                        return delegate.delete(scope, id);
                    }
                };
        var service = new KnowledgeService(properties, noRevision);
        service.ingest(
                OWNER,
                null,
                "answer.txt",
                "TOKEN-71 valid answer",
                null,
                new KnowledgePolicy("travel", "2024-01-01", null));
        var selected = service.search(OWNER, null, "TOKEN-71", 1, null, DATE).evidence();
        service.ingest(
                OWNER,
                null,
                "new-overlap.txt",
                "unrelated overlap",
                null,
                new KnowledgePolicy("travel", "2025-01-01", null));
        assertThrows(
                KnowledgePolicyConflictException.class,
                () -> service.validateEvidence(OWNER, null, selected, DATE));
    }

    @Test
    void conflictIsRejectedBeforeAnyRerankingCallback() {
        var properties = properties();
        properties.getReranking().setEnabled(true);
        var calls = new AtomicInteger();
        KnowledgeReranker reranker =
                new KnowledgeReranker() {
                    public String identity() {
                        calls.incrementAndGet();
                        return "test";
                    }

                    public List<Ranking> rerank(String question, List<Candidate> input) {
                        calls.incrementAndGet();
                        return input.stream()
                                .map(candidate -> new Ranking(candidate.id(), 1))
                                .toList();
                    }
                };
        var service =
                new KnowledgeService(
                        properties,
                        new FileKnowledgeStore(properties, new ObjectMapper()),
                        null,
                        reranker);
        service.ingest(
                OWNER,
                null,
                "answer.txt",
                "TOKEN-71 valid answer",
                null,
                new KnowledgePolicy("travel", "2024-01-01", null));
        service.ingest(
                OWNER,
                null,
                "overlap.txt",
                "unrelated overlap",
                null,
                new KnowledgePolicy("travel", "2025-01-01", null));
        assertThrows(
                KnowledgePolicyConflictException.class,
                () -> service.searchForAnswer(OWNER, null, "TOKEN-71", 1, DATE));
        assertEquals(0, calls.get());
    }

    @Test
    void overlapInsertedDuringRerankingInvalidatesTheReturnedRankingWithoutReplayingTheProvider() {
        var properties = properties();
        properties.getReranking().setEnabled(true);
        var calls = new AtomicInteger();
        KnowledgeService[] current = new KnowledgeService[1];
        KnowledgeReranker reranker =
                new KnowledgeReranker() {
                    public String identity() {
                        return "test";
                    }

                    public List<Ranking> rerank(String question, List<Candidate> input) {
                        calls.incrementAndGet();
                        current[0].ingest(
                                OWNER,
                                null,
                                "late-overlap.txt",
                                "unrelated policy",
                                null,
                                new KnowledgePolicy("travel", "2025-01-01", null));
                        return input.stream()
                                .map(candidate -> new Ranking(candidate.id(), 1))
                                .toList();
                    }
                };
        current[0] =
                new KnowledgeService(
                        properties,
                        new FileKnowledgeStore(properties, new ObjectMapper()),
                        null,
                        reranker);
        current[0].ingest(
                OWNER,
                null,
                "answer.txt",
                "TOKEN-71 valid answer",
                null,
                new KnowledgePolicy("travel", "2024-01-01", null));
        assertEquals(
                503,
                assertThrows(
                                ResponseStatusException.class,
                                () -> current[0].searchForAnswer(OWNER, null, "TOKEN-71", 1, DATE))
                        .getStatusCode()
                        .value());
        assertEquals(1, calls.get());
        assertThrows(
                KnowledgePolicyConflictException.class,
                () -> current[0].searchForAnswer(OWNER, null, "TOKEN-71", 1, DATE));
        assertEquals(1, calls.get());
    }

    @Test
    void forgedPolicyCannotBeExpandedOrPassedToGenerationAndCancellationKeepsPriority() {
        var properties = properties();
        var service =
                new KnowledgeService(
                        properties, new FileKnowledgeStore(properties, new ObjectMapper()));
        service.ingest(
                OWNER,
                null,
                "answer.txt",
                "TOKEN-71 valid answer",
                null,
                new KnowledgePolicy("travel", "2024-01-01", null));
        var search = service.search(OWNER, null, "TOKEN-71", 1, null, DATE);
        var source = search.evidence().getFirst();
        var forged =
                new KnowledgeModels.Evidence(
                        source.documentId(),
                        source.sourceName(),
                        source.version(),
                        source.chunkId(),
                        source.heading(),
                        source.charStart(),
                        source.charEnd(),
                        source.text(),
                        source.score(),
                        source.location(),
                        null);
        assertEquals(
                503,
                assertThrows(
                                ResponseStatusException.class,
                                () -> service.validateEvidence(OWNER, null, List.of(forged), DATE))
                        .getStatusCode()
                        .value());
        assertThrows(
                ResponseStatusException.class,
                () ->
                        service.expandContext(
                                OWNER,
                                null,
                                new KnowledgeModels.SearchResult(
                                        search.retrievalMode(),
                                        search.query(),
                                        List.of(forged),
                                        search.limitations()),
                                1,
                                DATE));
        Thread.currentThread().interrupt();
        try {
            assertThrows(
                    CancellationException.class,
                    () -> service.search(OWNER, null, "TOKEN-71", 1, null, "invalid"));
            assertThrows(
                    CancellationException.class,
                    () -> service.validateEvidence(OWNER, null, search.evidence(), DATE));
        } finally {
            Thread.interrupted();
        }
    }
}
