package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.knowledge.embedding.EmbeddingProvider;
import com.aiassistant.knowledge.embedding.KnowledgeSemanticRetrieval;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.web.server.ResponseStatusException;

class KnowledgeFusionTest {
    private static final KnowledgeModels.Scope OWNER = new KnowledgeModels.Scope("team", "reader");
    private static final KnowledgeModels.Scope DENIED = new KnowledgeModels.Scope("team", "other");
    @TempDir Path directory;

    private static final class LocalProvider implements EmbeddingProvider {
        private final List<List<String>> calls = new ArrayList<>();

        @Override
        public Model model() {
            return new Model("local", "test-vectors", "one", 2);
        }

        @Override
        public List<List<Double>> embed(List<String> inputs) {
            calls.add(List.copyOf(inputs));
            return inputs.stream()
                    .map(
                            text ->
                                    text.contains("blue")
                                            ? List.of(1d, 0d)
                                            : text.contains("green")
                                                    ? List.of(.8, .6)
                                                    : List.of(.2, .98))
                    .toList();
        }
    }

    private KnowledgeProperties config(Map<String, ?> overrides) {
        var settings =
                new Binder(new MapConfigurationPropertySource(overrides))
                        .bind("ai-assistant.knowledge", KnowledgeProperties.class)
                        .orElseGet(KnowledgeProperties::new);
        settings.setDirectory(directory.toString());
        settings.setRetrievalMode("hybrid");
        settings.getEmbedding().setDimensions(2);
        return settings;
    }

    private KnowledgeService service(LocalProvider p, KnowledgeProperties settings) {
        return new KnowledgeService(
                settings, new FileKnowledgeStore(settings, new ObjectMapper()), p);
    }

    private KnowledgeProperties tuned() {
        return config(
                Map.of(
                        "ai-assistant.knowledge.answer-fusion",
                        "relative-score",
                        "ai-assistant.knowledge.embedding.query-prefix",
                        "query: ",
                        "ai-assistant.knowledge.embedding.document-prefix",
                        "passage: "));
    }

    @Test
    void separatesQuestionAndPassageWithoutChangingEvidenceOrSendingUnownedText() {
        var provider = new LocalProvider();
        var svc = service(provider, tuned());
        svc.ingest(OWNER, "docs", "test.txt", "blue parking", null);
        var answer = svc.searchForAnswer(OWNER, "docs", "parking", 2);
        assertEquals("blue parking", answer.evidence().getFirst().text());
        assertEquals("parking", answer.query());
        assertEquals(0, answer.evidence().getFirst().charStart());
        assertEquals(12, answer.evidence().getFirst().charEnd());
        assertEquals(
                List.of(List.of("passage: blue parking"), List.of("query: parking")),
                provider.calls);
        assertTrue(svc.searchForAnswer(DENIED, "docs", "private", 2).evidence().isEmpty());
        assertEquals(2, provider.calls.size());
    }

    @Test
    void neverReusesPassageVectorsFromAnotherPrefix() {
        var provider = new LocalProvider();
        var legacy = service(provider, config(Map.of()));
        legacy.ingest(OWNER, "docs", "test.txt", "blue parking", null);
        assertEquals(List.of(List.of("blue parking")), provider.calls);
        provider.calls.clear();
        var tuned = service(provider, tuned());
        tuned.searchForAnswer(OWNER, "docs", "parking", 2);
        assertEquals(
                List.of(List.of("passage: blue parking"), List.of("query: parking")),
                provider.calls);
        provider.calls.clear();
        service(provider, tuned()).searchForAnswer(OWNER, "docs", "park", 2);
        assertEquals(List.of(List.of("query: park")), provider.calls);
    }

    @Test
    void configuredRelativeScoresAffectOnlyAnswerCandidates() {
        var provider = new LocalProvider();
        var svc = service(provider, tuned());
        for (String text :
                List.of(
                        "blue parking parking parking",
                        "green parking",
                        "red parking bus route map access hours opening garage")) {
            svc.ingest(OWNER, "docs", text.substring(0, text.indexOf(" ")) + ".txt", text, null);
        }
        var raw = svc.search(OWNER, "docs", "parking", 3, "hybrid");
        var answer = svc.searchForAnswer(OWNER, "docs", "parking", 3);
        assertTrue(
                raw.evidence().stream()
                        .allMatch(item -> item.score() > 0 && item.score() <= 2d / 61));
        assertTrue(answer.evidence().getFirst().score() > 0.9);
        assertTrue(answer.evidence().stream().allMatch(item -> item.score() > 0));
        assertEquals(3, answer.evidence().size());
        var classic = service(provider, config(Map.of()));
        assertEquals(
                classic.search(OWNER, "docs", "parking", 3, "hybrid").evidence(),
                classic.searchForAnswer(OWNER, "docs", "parking", 3).evidence());
    }

    @Test
    void accountsForInputPrefixesBeforeCallingTheProvider() {
        var provider = new LocalProvider();
        var options = tuned();
        options.getEmbedding().setMaxBatchChars(512);
        var svc = service(provider, options);
        var err =
                assertThrows(
                        ResponseStatusException.class,
                        () -> svc.ingest(OWNER, "docs", "large.txt", "a".repeat(512), null));
        assertEquals(413, err.getStatusCode().value());
        assertTrue(provider.calls.isEmpty());
        svc.ingest(OWNER, "docs", "ok.txt", "blue parking", null);
        int before = provider.calls.size();
        err =
                assertThrows(
                        ResponseStatusException.class,
                        () -> svc.searchForAnswer(OWNER, "docs", "a".repeat(512), 2));
        assertEquals(413, err.getStatusCode().value());
        assertEquals(before, provider.calls.size());
    }

    @Test
    void adjustsForScoreGapsWithoutLosingTheTailOrChangingSourceRecords() {
        var lexical = List.of(evidence("first", 10), evidence("both", 9.9), evidence("third", 0.1));
        var semantic =
                List.of(evidence("third", 0.95), evidence("both", 0.94), evidence("fourth", 0.01));
        var byRank = KnowledgeSemanticRetrieval.fuse(lexical, semantic, 4);
        var adjusted =
                KnowledgeSemanticRetrieval.fuse(
                        lexical, semantic, 4, KnowledgeProperties.AnswerFusion.RELATIVE_SCORE);
        assertEquals("third", byRank.getFirst().documentId());
        assertEquals("both", adjusted.getFirst().documentId());
        assertEquals(4, adjusted.size());
        assertTrue(adjusted.stream().allMatch(v -> Double.isFinite(v.score()) && v.score() > 0));
        assertEquals("both", adjusted.getFirst().text());
        assertEquals(9.9, lexical.get(1).score());
        assertEquals(
                adjusted.subList(0, 2),
                KnowledgeSemanticRetrieval.fuse(
                        lexical, semantic, 2, KnowledgeProperties.AnswerFusion.RELATIVE_SCORE));
    }

    @Test
    void rankOnlyWhenEitherSignalIsFlatMissingOrDegenerate() {
        var ordinary = List.of(evidence("x", 2), evidence("y", 1));
        for (var other :
                List.of(
                        List.<KnowledgeModels.Evidence>of(),
                        List.of(evidence("x", 2)),
                        List.of(evidence("x", .7), evidence("y", .7)),
                        List.of(evidence("x", .700000001), evidence("y", .7)),
                        List.of(evidence("x", .7), evidence("y", Double.NaN), evidence("z", .1)))) {
            assertEquals(
                    KnowledgeSemanticRetrieval.fuse(ordinary, other, 5),
                    KnowledgeSemanticRetrieval.fuse(
                            ordinary, other, 5, KnowledgeProperties.AnswerFusion.RELATIVE_SCORE));
            assertEquals(
                    KnowledgeSemanticRetrieval.fuse(other, ordinary, 5),
                    KnowledgeSemanticRetrieval.fuse(
                            other, ordinary, 5, KnowledgeProperties.AnswerFusion.RELATIVE_SCORE));
        }
    }

    @Test
    void changingOnlyTheQuestionPrefixKeepsTheStoredDocumentVectors() {
        var provider = new LocalProvider();
        var first = service(provider, tuned());
        first.ingest(OWNER, "docs", "a.txt", "blue parking", null);
        var second = tuned();
        second.getEmbedding().setQueryPrefix("ask: ");
        provider.calls.clear();
        service(provider, second).searchForAnswer(OWNER, "docs", "parking", 1);
        assertEquals(List.of(List.of("ask: parking")), provider.calls);
    }

    @Test
    void multiChunkBatchBudgetIncludesEveryDocumentPrefix() {
        var options = tuned();
        options.setChunkChars(250);
        options.setChunkOverlapChars(0);
        options.setStructuralChunkingEnabled(false);
        options.getEmbedding().setMaxBatchChars(512);
        var provider = new LocalProvider();
        var svc = service(provider, options);
        svc.ingest(OWNER, "docs", "a.txt", "甲".repeat(250) + "乙".repeat(250), null);
        assertEquals(2, provider.calls.size());
        assertTrue(
                provider.calls.stream()
                        .allMatch(
                                batch ->
                                        batch.size() == 1
                                                && batch.getFirst().startsWith("passage: ")
                                                && batch.getFirst().length() <= 512));
    }

    @Test
    void noInvalidPrefixOrUnknownFusionConfigurationIsAccepted() {
        for (String prefix :
                java.util.Arrays.asList(
                        null, "query:\u0000", "bad\r\n", "x".repeat(129), "\uD800")) {
            var bad = tuned();
            bad.getEmbedding().setQueryPrefix(prefix);
            assertThrows(IllegalArgumentException.class, bad::validate);
            bad.getEmbedding().setQueryPrefix("");
            bad.getEmbedding().setDocumentPrefix(prefix);
            assertThrows(IllegalArgumentException.class, bad::validate);
        }
        var bad = tuned();
        bad.setAnswerFusion(null);
        assertThrows(IllegalArgumentException.class, bad::validate);
    }

    private KnowledgeModels.Evidence evidence(String doc, double score) {
        return new KnowledgeModels.Evidence(
                doc, doc + ".txt", 1, "anchor", "", 0, doc.length(), doc, score);
    }
}
