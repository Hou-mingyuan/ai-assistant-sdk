package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.knowledge.embedding.EmbeddingProvider;
import com.aiassistant.observability.ExecutionProgress;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

/** Actual file-store retrieval; phase counts alone cannot establish that a lookup ran. */
class KnowledgeRetrievalProgressTest {
    private static final KnowledgeModels.Scope ALICE =
            new KnowledgeModels.Scope("trusted-tenant", "alice");
    private static final KnowledgeModels.Scope BOB =
            new KnowledgeModels.Scope("trusted-tenant", "bob");
    private static final String QUERY = "POLICY-KB-17";
    private static final String SOURCE = QUERY + " approved lodging amount 600元。";
    @TempDir Path directory;
    private KnowledgeProperties properties;
    private FileKnowledgeStore store;
    private KnowledgeService knowledge;
    private final List<ExecutionProgress.Event> events = new ArrayList<>();
    private final AtomicInteger embeddings = new AtomicInteger();
    private Runnable onEmbedding = () -> {};

    @BeforeEach
    void setup() {
        properties = new KnowledgeProperties();
        properties.setDirectory(directory.toString());
        properties.setContextExpansionEnabled(false);
        store = new FileKnowledgeStore(properties, new ObjectMapper());
    }

    @ParameterizedTest
    @ValueSource(strings = {"lexical", "hybrid"})
    void actualAnswerLookupEmitsOnePairAndRetainsAuthorizedOriginalEvidence(String mode) {
        create(mode);
        var source = knowledge.ingest(ALICE, "policies", "private-policy.txt", SOURCE, null);
        knowledge.ingest(BOB, "policies", "bob.txt", QUERY + " SECRET-BOB", null);
        knowledge.ingest(ALICE, "other", "other.txt", QUERY + " SECRET-COLLECTION", null);
        embeddings.set(0);
        onEmbedding = () -> assertStartedOnly();

        KnowledgeModels.SearchResult result;
        try (var observer = ExecutionProgress.attach(this::record)) {
            result = knowledge.searchForAnswer(ALICE, "policies", QUERY, 3);
        }

        assertEquals(mode, result.retrievalMode());
        assertEquals(1, result.evidence().size());
        var evidence = result.evidence().getFirst();
        assertEquals(source.id(), evidence.documentId());
        assertEquals(SOURCE, evidence.text());
        assertEquals("private-policy.txt", evidence.sourceName());
        assertEquals(mode.equals("hybrid") ? 1 : 0, embeddings.get());
        assertPair();
        assertFalse(events.toString().contains(QUERY));
        assertFalse(events.toString().contains("SECRET"));
        assertFalse(events.toString().contains("private-policy.txt"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"lexical", "hybrid"})
    void actualLookupOfAnEmptyStoreStillFinishesOneRetrieval(String mode) {
        create(mode);
        try (var observer = ExecutionProgress.attach(this::record)) {
            assertTrue(knowledge.searchForAnswer(ALICE, null, QUERY, 3).evidence().isEmpty());
        }
        assertEquals(0, embeddings.get());
        assertPair();
    }

    @Test
    void realLexicalMissInAnIndexedStoreStillFinishesOneRetrieval() {
        create("lexical");
        knowledge.ingest(ALICE, null, "policy.txt", SOURCE, null);
        try (var observer = ExecutionProgress.attach(this::record)) {
            assertTrue(knowledge.search(ALICE, null, "MISSING-KB-99", 3).evidence().isEmpty());
        }
        assertPair();
    }

    @ParameterizedTest
    @MethodSource("invalidRequests")
    void prevalidationDoesNotAnnounceOrCallRetrieval(
            String collection, String query, String requestedMode, int status) {
        create("lexical");
        try (var observer = ExecutionProgress.attach(this::record)) {
            var failure =
                    assertThrows(
                            ResponseStatusException.class,
                            () -> knowledge.search(ALICE, collection, query, 3, requestedMode));
            assertEquals(status, failure.getStatusCode().value());
        }
        assertTrue(events.isEmpty());
        assertEquals(0, embeddings.get());
    }

    static Stream<Arguments> invalidRequests() {
        return Stream.of(
                Arguments.of(null, null, null, 400),
                Arguments.of(null, " ", null, 400),
                Arguments.of(null, "x".repeat(513), null, 400),
                Arguments.of(null, QUERY, "unsupported", 400),
                Arguments.of(null, QUERY, "auto", 400),
                Arguments.of("../private", QUERY, "lexical", 400),
                Arguments.of(null, QUERY, "hybrid", 503));
    }

    @ParameterizedTest
    @ValueSource(strings = {"lexical", "hybrid"})
    void entryCancellationHasNoPhaseOrProviderWork(String mode) {
        create(mode);
        try (var observer = ExecutionProgress.attach(this::record)) {
            Thread.currentThread().interrupt();
            try {
                assertThrows(
                        CancellationException.class,
                        () -> knowledge.searchForAnswer(ALICE, null, QUERY, 3));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }
        assertTrue(events.isEmpty());
        assertEquals(0, embeddings.get());
    }

    @Test
    void aCancellingStartedObserverPreventsEmbeddingWorkAndStillFinishesThePhase() {
        create("hybrid");
        knowledge.ingest(ALICE, null, "policy.txt", SOURCE, null);
        embeddings.set(0);
        try (var observer =
                ExecutionProgress.attach(
                        event -> {
                            record(event);
                            if (event.state() == ExecutionProgress.State.STARTED)
                                Thread.currentThread().interrupt();
                        })) {
            try {
                assertThrows(
                        CancellationException.class, () -> knowledge.search(ALICE, null, QUERY, 3));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }
        assertEquals(0, embeddings.get());
        assertPair();
    }

    @Test
    void aRealEmbeddingFailureFinishesRetrievalWithoutLeakingTheProviderBody() {
        create("hybrid");
        knowledge.ingest(ALICE, null, "policy.txt", SOURCE, null);
        embeddings.set(0);
        onEmbedding =
                () -> {
                    assertStartedOnly();
                    throw new IllegalStateException("SECRET embedding response body");
                };
        try (var observer = ExecutionProgress.attach(this::record)) {
            var failure =
                    assertThrows(
                            ResponseStatusException.class,
                            () -> knowledge.search(ALICE, null, QUERY, 3));
            assertEquals(502, failure.getStatusCode().value());
            assertFalse(failure.toString().contains("SECRET"));
            assertNull(failure.getCause());
        }
        assertEquals(1, embeddings.get());
        assertPair();
    }

    @ParameterizedTest
    @ValueSource(strings = {"lexical", "hybrid"})
    void aFinishedObserverCannotPublishASourceItJustRevoked(String mode) {
        create(mode);
        var source = knowledge.ingest(ALICE, null, "policy.txt", SOURCE, null);
        try (var observer =
                ExecutionProgress.attach(
                        event -> {
                            record(event);
                            if (event.state() == ExecutionProgress.State.FINISHED)
                                assertTrue(knowledge.delete(ALICE, null, source.id()));
                        })) {
            var failure =
                    assertThrows(
                            ResponseStatusException.class,
                            () -> knowledge.search(ALICE, null, QUERY, 3));
            assertEquals(503, failure.getStatusCode().value());
        }
        assertTrue(store.get(ALICE, source.id()).isEmpty());
        assertPair();
    }

    private void create(String mode) {
        properties.setRetrievalMode(mode);
        knowledge =
                new KnowledgeService(
                        properties,
                        store,
                        mode.equals("hybrid")
                                ? new EmbeddingProvider() {
                                    @Override
                                    public Model model() {
                                        return new Model("controlled", "embedding", "1", 2);
                                    }

                                    @Override
                                    public List<List<Double>> embed(List<String> inputs) {
                                        embeddings.incrementAndGet();
                                        onEmbedding.run();
                                        return inputs.stream()
                                                .map(text -> List.of(1d, 0d))
                                                .toList();
                                    }
                                }
                                : null);
    }

    private void record(ExecutionProgress.Event event) {
        assertFalse(Thread.holdsLock(knowledge));
        assertFalse(Thread.holdsLock(store));
        events.add(event);
    }

    private void assertStartedOnly() {
        assertEquals(1, events.size());
        assertEquals(ExecutionProgress.Stage.RETRIEVAL, events.getFirst().stage());
        assertEquals(ExecutionProgress.State.STARTED, events.getFirst().state());
        assertFalse(Thread.holdsLock(knowledge));
        assertFalse(Thread.holdsLock(store));
    }

    private void assertPair() {
        assertEquals(2, events.size());
        assertEquals(
                List.of(ExecutionProgress.State.STARTED, ExecutionProgress.State.FINISHED),
                events.stream().map(ExecutionProgress.Event::state).toList());
        assertTrue(events.stream().allMatch(e -> e.stage() == ExecutionProgress.Stage.RETRIEVAL));
        assertEquals(0, events.getFirst().durationMs());
        assertTrue(events.getLast().durationMs() >= 0);
        assertTrue(events.stream().allMatch(e -> e.timestampMs() > 0));
    }
}
