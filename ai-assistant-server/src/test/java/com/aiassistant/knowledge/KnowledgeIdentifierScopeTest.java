package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.aiassistant.knowledge.embedding.EmbeddingProvider;
import com.aiassistant.knowledge.rerank.KnowledgeReranker;
import com.aiassistant.service.LlmService;
import com.aiassistant.service.llm.UpstreamConfigResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

/** Synthetic manuals. No external model or other service. */
class KnowledgeIdentifierScopeTest {
    private static final KnowledgeModels.Scope ALICE = new KnowledgeModels.Scope("team", "alice");
    private static final KnowledgeApplicability DAY =
            new KnowledgeApplicability("2026-01-15", null);
    private static final String KEY = "KITE-XR-204-A";
    private static final String TOPIC = "KITE-XR-204-A 的保修期是多久？";
    private static final String MANUAL =
            """
            # 净水器产品说明

            产品编号：KITE-XR-204-A

            ## 适用范围
            家庭用机。

            ## 保修期限
            整机保修37个月。

            ## 办理材料
            请携带购买凭证。
            """;
    private final ObjectMapper json = new ObjectMapper();
    private final KnowledgeProperties config = new KnowledgeProperties();
    private final LlmService model = mock(LlmService.class);
    private final AtomicReference<String> prompt = new AtomicReference<>();
    private KnowledgeService knowledge;
    private KnowledgeAnswerService answers;
    private String id;

    @BeforeEach
    void setup(@TempDir Path dir) {
        config.setDirectory(dir.toString());
        config.setRetrievalMode("lexical");
        config.getGrounding().setEnabled(false);
        var store = new FileKnowledgeStore(config, json);
        knowledge = new KnowledgeService(config, store);
        id = knowledge.ingest(ALICE, "catalog", "water.md", MANUAL, null).id();
        for (int i = 0; i < 8; i++) {
            knowledge.ingest(
                    ALICE,
                    "catalog",
                    "air-" + i + ".md",
                    "KITE-XR-204-B" + i + " 的保修期是多久？保修期13个月，办理材料为其他型号。",
                    null);
        }
        answers =
                new KnowledgeAnswerService(
                        knowledge, model, mock(UpstreamConfigResolver.class), config);
        when(model.answerKnowledge(anyString(), anyString(), any(), any()))
                .thenAnswer(
                        call -> {
                            prompt.set(call.getArgument(1));
                            return "本地测试答复";
                        });
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                TOPIC,
                "请问KITE-XR-204-A具体规定是什么？",
                "产品编号：KITE-XR-204-A，保修期多久",
                "帮我核对 kite-xr-204-a 的办理材料",
                "ＫＩＴＥ－ＸＲ－２０４－Ａ 能保修多久？",
                "What is the warranty for KITE-XR-204-A?",
                "KITE-XR-204-A 保修材料"
            })
    void naturalQuestionKeepsTheExactKeyAndOnlyThatManual(String question) throws Exception {
        var raw = knowledge.searchApplicable(ALICE, "catalog", question, 6, "lexical", DAY);
        var reply = answers.answer(ALICE, "catalog", question, 6, null, null, DAY.asOf());
        assertEquals("evidence_provided_unverified", reply.groundingStatus());
        assertTrue(reply.modelCalled());
        assertEquals(question, json.readTree(prompt.get()).path("question").asText());
        assertEquals(4, reply.evidence().size(), question);
        assertTrue(
                reply.evidence().stream()
                        .allMatch(
                                e ->
                                        id.equals(e.documentId())
                                                && e.version() == 1
                                                && e.text()
                                                        .equals(
                                                                MANUAL.substring(
                                                                        e.charStart(),
                                                                        e.charEnd()))));
        assertTrue(reply.evidence().getFirst().score() > 0);
        assertTrue(reply.evidence().subList(1, 4).stream().allMatch(e -> e.score() == 0));
        assertTrue(prompt.get().contains("37个月"));
        assertFalse(prompt.get().contains("13个月"));
        assertEquals(
                raw, knowledge.searchApplicable(ALICE, "catalog", question, 6, "lexical", DAY));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "KITE-XR-204",
                "KITE-XR-204-X",
                "KITE-XR-204-A1",
                "KITE-XR-204-A-XL",
                "XKITE-XR-204-A"
            })
    void unavailableIdentifiersNeverBorrowOtherProducts(String code) {
        var result =
                answers.answer(ALICE, "catalog", code + " 的保修期是多久？", 6, null, null, DAY.asOf());
        assertEquals("no_evidence", result.groundingStatus());
        assertFalse(result.modelCalled());
        assertTrue(result.evidence().isEmpty());
        verifyNoInteractions(model);
    }

    @Test
    void publicSearchRemainsAnUnexpandedRankingAndAnswerLimitIsNotBroadened() {
        var publicSearch = knowledge.search(ALICE, "catalog", TOPIC, 6, "lexical", DAY.asOf());
        assertTrue(publicSearch.evidence().stream().anyMatch(e -> e.text().contains("13个月")));
        assertTrue(publicSearch.evidence().stream().allMatch(e -> e.score() > 0));
        var limited = knowledge.searchWithContext(ALICE, "catalog", TOPIC, 2, DAY);
        assertEquals(1, limited.evidence().size());
        assertEquals(id, limited.evidence().getFirst().documentId());
        assertTrue(limited.limitations().stream().anyMatch(s -> s.contains("budget")));
        config.setContextExpansionEnabled(false);
        var atomic = knowledge.searchWithContext(ALICE, "catalog", TOPIC, 6, DAY);
        assertEquals(1, atomic.evidence().size());
        assertEquals(id, atomic.evidence().getFirst().documentId());
    }

    @Test
    void ineligibleRecordsCannotProvePresenceOrBlockAnAuthorizedLookup() {
        for (var scope :
                List.of(
                        new KnowledgeModels.Scope("other", "alice"),
                        new KnowledgeModels.Scope("team", "bob"))) {
            knowledge.ingest(scope, "catalog", "other.md", MANUAL.replace("37个月", "不可见"), null);
            knowledge.ingest(
                    scope, "catalog", "private.md", MANUAL.replace(KEY, "PRIVATE-204"), null);
        }
        knowledge.ingest(ALICE, "private", "archive.md", MANUAL.replace(KEY, "PRIVATE-204"), null);
        knowledge.ingest(
                ALICE,
                "catalog",
                "expired.md",
                MANUAL.replace(KEY, "PRIVATE-204"),
                null,
                new KnowledgePolicy("expired", "2024-01-01", "2025-01-01"));
        var result = knowledge.searchWithContext(ALICE, "catalog", TOPIC, 6, DAY);
        assertEquals(4, result.evidence().size());
        assertTrue(result.evidence().stream().allMatch(e -> id.equals(e.documentId())));
        var absent = knowledge.searchWithContext(ALICE, "catalog", "PRIVATE-204 的保修期是多久？", 6, DAY);
        assertTrue(absent.evidence().isEmpty());
    }

    @Test
    void neverReusesAnOldGroupAfterReplacementOrDeletion() {
        var old = knowledge.searchWithContext(ALICE, "catalog", TOPIC, 6, DAY);
        assertTrue(old.evidence().stream().anyMatch(e -> e.text().contains("37个月")));
        knowledge.ingest(ALICE, "catalog", "water.md", MANUAL.replace("37个月", "41个月"), id);
        assertThrows(ResponseStatusException.class, old.validation()::run);
        var revised = knowledge.searchWithContext(ALICE, "catalog", TOPIC, 6, DAY);
        assertTrue(revised.evidence().stream().allMatch(e -> e.version() == 2));
        assertTrue(revised.evidence().stream().anyMatch(e -> e.text().contains("41个月")));
        assertTrue(knowledge.delete(ALICE, "catalog", id));
        assertThrows(ResponseStatusException.class, revised.validation()::run);
        assertTrue(
                knowledge.searchWithContext(ALICE, "catalog", TOPIC, 6, DAY).evidence().isEmpty());
    }

    @Test
    void repeatedCodeDoesNotJustifyJoiningTwoManualsOrExpandingOneByTopK() {
        knowledge.ingest(ALICE, "catalog", "different.md", MANUAL.replace("37个月", "17个月"), null);
        for (int limit : List.of(1, 6)) {
            var result = knowledge.searchWithContext(ALICE, "catalog", TOPIC, limit, DAY);
            assertEquals(Math.min(limit, 2), result.evidence().size());
            assertTrue(
                    result.evidence().stream()
                            .allMatch(e -> e.text().contains(KEY) && e.score() > 0));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"lexical", "hybrid"})
    void selectingOneOfTwoManualsWithTheSameCodeIncludesItsActualWarrantyOnly(String mode) {
        config.setRetrievalMode(mode);
        config.getEmbedding().setDimensions(2);
        var engine =
                new KnowledgeService(
                        config,
                        new FileKnowledgeStore(config, json),
                        mode.equals("hybrid") ? embeddings() : null);
        var second =
                engine.ingest(ALICE, "catalog", "other.md", MANUAL.replace("37个月", "17个月"), null);
        var selected = DAY.within(new KnowledgeDocumentRef(id, 1));
        var alternate = DAY.within(new KnowledgeDocumentRef(second.id(), second.version()));
        // Prime a collection index with an ambiguous key, then alternate the two selections.
        assertEquals(
                2, engine.searchWithContext(ALICE, "catalog", TOPIC, 6, DAY).evidence().size());
        for (var choice : List.of(selected, alternate, selected)) {
            var result = engine.searchWithContext(ALICE, "catalog", TOPIC, 6, choice);
            assertEquals(4, result.evidence().size());
            assertTrue(result.evidence().stream().allMatch(choice.document()::matches));
            String warranty = choice == selected ? "37个月" : "17个月";
            assertTrue(result.evidence().stream().anyMatch(e -> e.text().contains(warranty)));
            assertEquals(
                    1,
                    engine.searchWithContext(ALICE, "catalog", TOPIC, 2, choice).evidence().size());
        }
        assertEquals(
                2, engine.searchWithContext(ALICE, "catalog", TOPIC, 6, DAY).evidence().size());
        var retained = engine.searchWithContext(ALICE, "catalog", TOPIC, 6, selected);
        engine.ingest(ALICE, "catalog", "water.md", MANUAL.replace("37个月", "24个月"), id);
        var stale = assertThrows(ResponseStatusException.class, retained.validation()::run);
        assertEquals(409, stale.getStatusCode().value());
    }

    @ParameterizedTest
    @ValueSource(strings = {"lexical", "hybrid"})
    void rejectsAPrefixCutOutByAChunkBoundaryAndAnEmbeddedSuffix(String mode) {
        config.setRetrievalMode(mode);
        config.setChunkChars(100);
        config.setChunkOverlapChars(0);
        config.getEmbedding().setDimensions(2);
        var engine =
                new KnowledgeService(
                        config,
                        new FileKnowledgeStore(config, json),
                        mode.equals("hybrid") ? embeddings() : null);
        String prefix = "甲".repeat(100 - KEY.length()) + KEY + "-XL 额外保修条款。";
        String suffix = "乙".repeat(96) + "EXT-" + KEY + " 保修条款。";
        engine.ingest(ALICE, "edges", "prefix.txt", prefix, null);
        engine.ingest(ALICE, "edges", "suffix.txt", suffix, null);
        for (String q : List.of(TOPIC, KEY, KEY + "？")) {
            var result = engine.searchForAnswerApplicable(ALICE, "edges", q, 6, DAY);
            assertTrue(result.evidence().isEmpty(), () -> "Partial key read: " + result.evidence());
        }
        String complete = "甲".repeat(100 - KEY.length()) + KEY + " 普通型号。";
        var exact = engine.ingest(ALICE, "edges", "exact.txt", complete, null);
        var accepted = engine.searchForAnswerApplicable(ALICE, "edges", TOPIC, 6, DAY);
        assertEquals(
                List.of(exact.id()),
                accepted.evidence().stream().map(KnowledgeModels.Evidence::documentId).toList());
    }

    private static EmbeddingProvider embeddings() {
        return new EmbeddingProvider() {
            public Model model() {
                return new Model("controlled", "key-test", "1", 2);
            }

            public List<List<Double>> embed(List<String> inputs) {
                return inputs.stream()
                        .map(text -> List.of(1.0, text.contains(KEY) ? 0.25 : 0.0))
                        .toList();
            }
        };
    }

    @ParameterizedTest
    @ValueSource(strings = {"lexical", "hybrid"})
    void filtersBeforeRerankingAndOnlyExpandsAProvenHeader(String mode) {
        config.setRetrievalMode(mode);
        config.getEmbedding().setDimensions(2);
        config.getReranking().setEnabled(true);
        config.getReranking().setCandidateLimit(2);
        var seen = new AtomicReference<List<KnowledgeReranker.Candidate>>();
        var questions = new AtomicReference<String>();
        var reranker =
                new KnowledgeReranker() {
                    public String identity() {
                        return "local-test";
                    }

                    public List<Ranking> rerank(String question, List<Candidate> inputs) {
                        questions.set(question);
                        seen.set(List.copyOf(inputs));
                        return inputs.stream().map(input -> new Ranking(input.id(), 1)).toList();
                    }
                };
        var engine =
                new KnowledgeService(
                        config,
                        new FileKnowledgeStore(config, json),
                        mode.equals("hybrid") ? embeddings() : null,
                        reranker);
        var result = engine.searchWithContext(ALICE, "catalog", TOPIC, 6, DAY);
        result.validation().run();
        assertEquals(TOPIC, questions.get());
        assertEquals(1, seen.get().size());
        assertTrue(seen.get().getFirst().text().contains(KEY));
        assertEquals(4, result.evidence().size());
        assertTrue(result.evidence().stream().allMatch(e -> id.equals(e.documentId())));
        assertTrue(result.evidence().stream().anyMatch(e -> e.text().contains("37个月")));
        seen.set(null);
        var missing = engine.searchWithContext(ALICE, "catalog", "KITE-XR-204-D 的保修期是多久？", 6, DAY);
        assertTrue(missing.evidence().isEmpty());
        assertNull(seen.get(), "No unrelated candidates should reach the reranker");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "KITE-XR-204-A??",
                "KITE-XR-204-A？其他",
                "KITE-XR-204-A ?",
                "KITE-XR-204-A！",
                "KITE-XR-204-A.pdf 的保修期",
                "https://example.invalid/KITE-XR-204-A",
                "KITE-XR-204-A 和 KITE-XR-204-B 两者区别",
                "2025-06-01 的保修期",
                "2-3人同行的住宿标准"
            })
    void doesNotConvertUnsupportedQueriesToSingleManualLookups(String text) {
        assertNull(KnowledgeDocumentLookup.questionKey(text));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "查询 KITE-XR-204-A",
                "查看 KITE-XR-204-A",
                "请查 KITE-XR-204-A",
                "《KITE-XR-204-A》是文件名",
                "不要查 KITE-XR-204-A 的保修期",
                "别查这个型号 KITE-XR-204-A 的保修期",
                "除 KITE-XR-204-A 外的保修期",
                "除了KITE-XR-204-A的其他型号",
                "排除型号KITE-XR-204-A",
                "not KITE-XR-204-A warranty"
            })
    void aLabelOrAnExcludedReferenceCannotSelectAnEntireManual(String question) {
        var result = knowledge.searchWithContext(ALICE, "catalog", question, 6, DAY);
        assertFalse(
                result.evidence().stream()
                        .anyMatch(e -> e.score() == 0 && e.text().contains("37个月")));
    }

    @Test
    void aPositiveQueryCanAskAboutANegativeRule() throws Exception {
        var question = "KITE-XR-204-A 不在保修期内怎么办？";
        var answer = answers.answer(ALICE, "catalog", question, 6, null, null, DAY.asOf());
        assertEquals(question, json.readTree(prompt.get()).path("question").asText());
        assertTrue(answer.evidence().stream().allMatch(e -> id.equals(e.documentId())));
        assertTrue(prompt.get().contains("37个月"));
    }

    @Test
    void newlyAmbiguousKeyBetweenRetrievalAndDispatchRejectsTheStaleManual() {
        config.setAllowClientUpstream(true);
        var resolver = mock(UpstreamConfigResolver.class);
        when(resolver.resolveOptional(any(), any()))
                .thenAnswer(
                        invocation -> {
                            knowledge.ingest(
                                    ALICE,
                                    "catalog",
                                    "rewrite.md",
                                    MANUAL.replace("37个月", "8个月"),
                                    null);
                            return null;
                        });
        var service = new KnowledgeAnswerService(knowledge, model, resolver, config);
        var failure =
                assertThrows(
                        ResponseStatusException.class,
                        () -> service.answer(ALICE, "catalog", TOPIC, 6, null, null, DAY.asOf()));
        assertEquals(503, failure.getStatusCode().value());
        verify(resolver).resolveOptional(any(), any());
        assertEquals(2, knowledge.search(ALICE, "catalog", KEY, 5).evidence().size());
        verifyNoInteractions(model);
    }

    @Test
    void aModelCannotReceiveTheWrongProductWhenAnAlternativeTargetHasBeenDeleted() {
        assertTrue(knowledge.delete(ALICE, "catalog", id));
        var result = answers.answer(ALICE, "catalog", TOPIC, 6, null, null, DAY.asOf());
        assertEquals("no_evidence", result.groundingStatus());
        assertFalse(result.modelCalled());
        verifyNoInteractions(model);
    }
}
