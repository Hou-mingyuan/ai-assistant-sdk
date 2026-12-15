package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.knowledge.embedding.EmbeddingProperties;
import com.aiassistant.knowledge.embedding.EmbeddingProvider;
import com.aiassistant.knowledge.embedding.KnowledgeSemanticRetrieval;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Date selection happens before ranking limits without changing revision-only cache contents. */
class KnowledgePolicyRetrievalTest {
    private static final KnowledgeModels.Scope SCOPE =
            new KnowledgeModels.Scope("company", "alice");
    private static final KnowledgePolicy OLD =
            new KnowledgePolicy("travel", "2024-01-01", "2025-01-01");
    private static final KnowledgePolicy CURRENT =
            new KnowledgePolicy("travel", "2025-01-01", null);

    @AfterEach
    void clearInterruption() {
        Thread.interrupted();
    }

    @Test
    void lexicalEligibilityPrecedesLimitEvenWhenTheExpiredDocumentRanksFirst() {
        var expired = document("a-old", "accommodation", OLD);
        var current = document("z-current", "accommodation", CURRENT);
        var index = new KnowledgeLexicalIndex(List.of(expired, current), "default");
        assertEquals("a-old", index.search(Set.of("accommodation"), 1).getFirst().documentId());
        var selected =
                index.search(Set.of("accommodation"), 1, doc -> doc.policy().applies("2025-01-01"));
        assertEquals(1, selected.size());
        assertEquals("z-current", selected.getFirst().documentId());
        assertEquals(CURRENT, selected.getFirst().policy());
    }

    @Test
    void oneLexicalSnapshotSupportsAlternatingDatesAndAnEmptyEligibilitySet() {
        var index =
                new KnowledgeLexicalIndex(
                        List.of(
                                document("a-old", "accommodation", OLD),
                                document("z-current", "accommodation", CURRENT)),
                        "default");
        for (String date : List.of("2024-06-01", "2026-06-01", "2024-06-01")) {
            var selected =
                    index.search(Set.of("accommodation"), 1, doc -> doc.policy().applies(date));
            assertEquals(date.startsWith("2024") ? OLD : CURRENT, selected.getFirst().policy());
        }
        assertTrue(
                index.search(Set.of("accommodation"), 1, doc -> doc.policy().applies("2023-12-31"))
                        .isEmpty());
        assertEquals(2, index.search(Set.of("accommodation"), 5).size());
    }

    @Test
    void lexicalPredicateSeesPolicyInTheVectorFreeDocumentCopy() {
        var source = document("a-old", "accommodation", OLD);
        var index = new KnowledgeLexicalIndex(List.of(source), "default");
        var seen = new ArrayList<KnowledgeModels.Document>();
        index.search(
                Set.of("accommodation"),
                1,
                doc -> {
                    seen.add(doc);
                    return true;
                });
        assertEquals(1, seen.size());
        assertEquals(source.policy(), seen.getFirst().policy());
        assertEquals(source.chunks(), seen.getFirst().chunks());
        assertNull(seen.getFirst().embeddings());
    }

    @Test
    void vectorEligibilityPrecedesTopOneDespiteAHigherExpiredCosineScore() {
        var provider = new CountingProvider();
        var semantic = semantic(provider);
        var documents = prepared(semantic);
        provider.batches.clear();
        var selected = search(semantic, documents, new AtomicInteger(), currentAt("2025-01-01"));
        assertEquals("z-current", selected.evidence().getFirst().documentId());
        assertEquals(CURRENT, selected.evidence().getFirst().policy());
        assertEquals(List.of(List.of("question")), provider.batches);
    }

    @Test
    void fullVectorCacheIsReusedAcrossAlternatingDatesWithoutLosingOtherRows() {
        var provider = new CountingProvider();
        var semantic = semantic(provider);
        var documents = prepared(semantic);
        provider.batches.clear();
        var loads = new AtomicInteger();
        assertEquals(
                OLD,
                search(semantic, documents, loads, currentAt("2024-06-01"))
                        .evidence()
                        .getFirst()
                        .policy());
        assertEquals(
                CURRENT,
                search(semantic, documents, loads, currentAt("2026-06-01"))
                        .evidence()
                        .getFirst()
                        .policy());
        assertEquals(
                OLD,
                search(semantic, documents, loads, currentAt("2024-06-01"))
                        .evidence()
                        .getFirst()
                        .policy());
        assertEquals(
                1,
                loads.get(),
                "Changing query dates must not rebuild or shrink the full revision cache");
        assertEquals(3, provider.batches.size());
        assertEquals(
                "a-old",
                semantic.searchSnapshot(
                                SCOPE,
                                "default",
                                "question",
                                1,
                                () -> {
                                    fail("Legacy snapshot must reuse the full cache");
                                    return documents;
                                },
                                ignored -> fail("Prepared vectors must not be rewritten"),
                                () -> Optional.of("revision-1"))
                        .evidence()
                        .getFirst()
                        .documentId());
    }

    @Test
    void noEligibleVectorRowsAvoidQueryEmbeddingAndDoNotPoisonTheNextDate() {
        var provider = new CountingProvider();
        var semantic = semantic(provider);
        var documents = prepared(semantic);
        provider.batches.clear();
        var loads = new AtomicInteger();
        assertTrue(
                search(semantic, documents, loads, currentAt("2023-12-31")).evidence().isEmpty());
        assertTrue(
                provider.batches.isEmpty(),
                "No eligible rows must cause zero query embedding calls");
        assertEquals(
                CURRENT,
                search(semantic, documents, loads, currentAt("2026-01-01"))
                        .evidence()
                        .getFirst()
                        .policy());
        assertEquals(1, loads.get());
        assertEquals(List.of(List.of("question")), provider.batches);
    }

    @Test
    void predicateFailuresPropagateWithoutQueryEmbeddingOrLosingTheFullCache() {
        var provider = new CountingProvider();
        var semantic = semantic(provider);
        var documents = prepared(semantic);
        provider.batches.clear();
        var loads = new AtomicInteger();
        var failure = new KnowledgePolicyConflictException();
        assertSame(
                failure,
                assertThrows(
                        KnowledgePolicyConflictException.class,
                        () ->
                                search(
                                        semantic,
                                        documents,
                                        loads,
                                        ignored -> {
                                            throw failure;
                                        })));
        assertTrue(provider.batches.isEmpty());
        assertEquals(
                CURRENT,
                search(semantic, documents, loads, currentAt("2026-01-01"))
                        .evidence()
                        .getFirst()
                        .policy());
        assertEquals(1, loads.get());
    }

    @Test
    void embeddingPreparationAndReciprocalRankScoreCopiesRetainPolicy() {
        var semantic = semantic(new CountingProvider());
        var source = document("z-current", "new source", CURRENT);
        var prepared = semantic.prepare(source);
        assertSame(CURRENT, prepared.policy());
        var hit = evidence(prepared, 0.7);
        var fused = KnowledgeSemanticRetrieval.fuse(List.of(hit), List.of(hit), 1);
        assertEquals(1, fused.size());
        assertEquals(CURRENT, fused.getFirst().policy());
        assertEquals(hit.text(), fused.getFirst().text());
        assertEquals(hit.location(), fused.getFirst().location());
        assertNotEquals(hit.score(), fused.getFirst().score());
    }

    @Test
    void legacySemanticSearchStillIncludesUnspecifiedDocuments() {
        var provider = new CountingProvider();
        var semantic = semantic(provider);
        var document = semantic.prepare(document("legacy", "old source", null));
        var selected =
                semantic.search(
                        SCOPE,
                        "default",
                        "question",
                        1,
                        () -> List.of(document),
                        ignored -> fail("Prepared vectors must not be rewritten"),
                        () -> Optional.of("legacy-revision"));
        assertEquals("legacy", selected.getFirst().documentId());
        assertNull(selected.getFirst().policy());
    }

    private static KnowledgeSemanticRetrieval.SearchSnapshot search(
            KnowledgeSemanticRetrieval semantic,
            List<KnowledgeModels.Document> documents,
            AtomicInteger loads,
            Predicate<KnowledgeModels.Evidence> eligible) {
        return semantic.searchSnapshot(
                SCOPE,
                "default",
                "question",
                1,
                () -> {
                    loads.incrementAndGet();
                    return documents;
                },
                ignored -> fail("Prepared vectors must not be rewritten"),
                () -> Optional.of("revision-1"),
                eligible);
    }

    @Test
    void audiencePredicatePrecedesVectorTopOneAndReusesTheFullSnapshotAcrossCorrections() {
        var provider = new CountingProvider();
        var semantic = semantic(provider);
        var probation =
                new KnowledgePolicy(
                        "travel", "2025-01-01", null, KnowledgePolicy.Audience.PROBATION);
        var permanent =
                new KnowledgePolicy(
                        "travel", "2025-01-01", null, KnowledgePolicy.Audience.PERMANENT);
        var documents =
                List.of(
                        semantic.prepare(document("a-permanent", "old source", permanent)),
                        semantic.prepare(document("z-probation", "new source", probation)));
        provider.batches.clear();
        var loads = new AtomicInteger();
        for (var audience :
                List.of(
                        KnowledgePolicy.Audience.PROBATION,
                        KnowledgePolicy.Audience.PERMANENT,
                        KnowledgePolicy.Audience.PROBATION)) {
            var applicability = new KnowledgeApplicability("2026-07-03", null, audience);
            var selected =
                    search(semantic, documents, loads, row -> applicability.applies(row.policy()));
            assertEquals(audience, selected.evidence().getFirst().policy().audience());
        }
        assertEquals(1, loads.get());
        assertEquals(3, provider.batches.size());
    }

    @Test
    void oppositeOnlyAudienceAvoidsQueryEmbeddingAndDoesNotPoisonTheNextSelection() {
        var provider = new CountingProvider();
        var semantic = semantic(provider);
        var document =
                semantic.prepare(
                        document(
                                "permanent",
                                "old source",
                                new KnowledgePolicy(
                                        "travel",
                                        "2025-01-01",
                                        null,
                                        KnowledgePolicy.Audience.PERMANENT)));
        provider.batches.clear();
        var loads = new AtomicInteger();
        var requested =
                new KnowledgeApplicability("2026-07-03", 2025, KnowledgePolicy.Audience.PROBATION);
        assertTrue(
                search(semantic, List.of(document), loads, row -> requested.applies(row.policy()))
                        .evidence()
                        .isEmpty());
        assertTrue(provider.batches.isEmpty());
        var corrected =
                new KnowledgeApplicability("2026-07-03", 2025, KnowledgePolicy.Audience.PERMANENT);
        assertEquals(
                "permanent",
                search(semantic, List.of(document), loads, row -> corrected.applies(row.policy()))
                        .evidence()
                        .getFirst()
                        .documentId());
        assertEquals(1, loads.get());
        assertEquals(List.of(List.of("question")), provider.batches);
    }

    private static Predicate<KnowledgeModels.Evidence> currentAt(String date) {
        return evidence -> evidence.policy() != null && evidence.policy().applies(date);
    }

    private static List<KnowledgeModels.Document> prepared(KnowledgeSemanticRetrieval semantic) {
        return List.of(
                semantic.prepare(document("a-old", "old source", OLD)),
                semantic.prepare(document("z-current", "new source", CURRENT)));
    }

    private static KnowledgeSemanticRetrieval semantic(CountingProvider provider) {
        var properties = new EmbeddingProperties();
        properties.setDimensions(2);
        return new KnowledgeSemanticRetrieval(provider, properties, 4, 1_000_000);
    }

    private static KnowledgeModels.Document document(
            String id, String text, KnowledgePolicy policy) {
        return new KnowledgeModels.Document(
                id,
                "default",
                id + ".md",
                1,
                "created",
                "updated",
                FileKnowledgeStore.hash(text),
                text.length(),
                List.of(new KnowledgeModels.Chunk("chunk-1", 0, "", 0, text.length(), text)),
                null,
                null,
                null,
                policy);
    }

    private static KnowledgeModels.Evidence evidence(
            KnowledgeModels.Document document, double score) {
        var chunk = document.chunks().getFirst();
        return new KnowledgeModels.Evidence(
                document.id(),
                document.sourceName(),
                document.version(),
                chunk.id(),
                chunk.heading(),
                chunk.charStart(),
                chunk.charEnd(),
                chunk.text(),
                score,
                null,
                document.policy());
    }

    private static final class CountingProvider implements EmbeddingProvider {
        private final List<List<String>> batches = new ArrayList<>();

        public Model model() {
            return new Model("controlled", "policy-vectors", "1", 2);
        }

        public List<List<Double>> embed(List<String> inputs) {
            batches.add(List.copyOf(inputs));
            return inputs.stream()
                    .map(text -> text.startsWith("new") ? List.of(0.8, 0.6) : List.of(1.0, 0.0))
                    .toList();
        }
    }
}
