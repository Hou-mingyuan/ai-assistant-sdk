package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Source applicability survives structural expansion, prompt budgeting and source presentation. */
class KnowledgePolicyContextTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final KnowledgePolicy POLICY =
            new KnowledgePolicy("travel_policy.CN", "2025-01-01", "2026-01-01");

    @Test
    void everyExpandedChildRetainsTheExactDeclaredPolicy() {
        var document = document(POLICY);
        var expanded =
                KnowledgeContextSelector.expand(
                        search(hit(document, POLICY)), List.of(document), 20);
        assertTrue(expanded.evidence().size() > 1);
        for (var evidence : expanded.evidence()) {
            assertSame(POLICY, evidence.policy());
            assertTrue(
                    document.chunks().stream()
                            .anyMatch(
                                    chunk ->
                                            chunk.id().equals(evidence.chunkId())
                                                    && chunk.text().equals(evidence.text())
                                                    && chunk.charStart() == evidence.charStart()
                                                    && chunk.charEnd() == evidence.charEnd()));
        }
    }

    @Test
    void anAnchorCannotDropPolicyWithoutChangingItsOtherSourceFields() {
        var document = document(POLICY);
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        KnowledgeContextSelector.expand(
                                search(hit(document, null)), List.of(document), 20));
    }

    @Test
    void anAnchorCannotSubstituteAnotherApplicabilityInterval() {
        var document = document(POLICY);
        var wrong = new KnowledgePolicy(POLICY.key(), "2024-01-01", null);
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        KnowledgeContextSelector.expand(
                                search(hit(document, wrong)), List.of(document), 20));
    }

    @Test
    void modelSourceRetainsDeclaredPolicyButWithholdsLocationNumbers() {
        var source = hit(document(POLICY), POLICY);
        var json = KnowledgeSourceFormatter.modelSource(MAPPER, source, 1);
        assertEquals(MAPPER.valueToTree(POLICY), json.get("policy"));
        assertEquals("来源1", json.path("citation").asText());
        assertFalse(json.has("location"));
        assertEquals(source.text(), json.path("text").asText());
        assertEquals(source.charStart(), json.path("charStart").asInt());
    }

    @Test
    void serializedContextBudgetIncludesPolicyInsteadOfSilentlyDroppingIt() {
        var source = hit(document(POLICY), POLICY);
        var legacy =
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
                        source.location());
        var legacyContext = MAPPER.createObjectNode().put("question", "住宿标准");
        assertEquals(
                1,
                KnowledgeContextSelector.select(MAPPER, legacyContext, search(legacy), 1, 100_000)
                        .evidence()
                        .size());
        int exactLegacyBudget = legacyContext.toString().length();
        var policyContext = MAPPER.createObjectNode().put("question", "住宿标准");
        var selected =
                KnowledgeContextSelector.select(
                        MAPPER, policyContext, search(source), 1, exactLegacyBudget);
        assertTrue(selected.evidence().isEmpty());
        assertTrue(policyContext.path("sources").isEmpty());
        assertTrue(
                selected.limitations().stream()
                        .anyMatch(value -> value.contains("context budget")));
    }

    @Test
    void sourceListDeclaresEscapedPolicyKeyAndExclusiveEndInExistingText() {
        var text = KnowledgeSourceFormatter.sourceList(List.of(hit(document(POLICY), POLICY)));
        assertTrue(text.contains(" · 制度 travel\\_policy.CN · 生效 2025-01-01 · 失效（不含） 2026-01-01"));
        assertEquals(1, text.lines().filter(line -> line.startsWith("- [来源")).count());
        assertTrue(text.contains("正文字符 0–"));
    }

    @Test
    void openPolicyDoesNotInventAnExpirationAndLegacySourcesDoNotInventPolicy() {
        var open = new KnowledgePolicy("travel", "2025-01-01", null);
        var source = hit(document(open), open);
        var text = KnowledgeSourceFormatter.sourceList(List.of(source));
        assertTrue(text.contains(" · 制度 travel · 生效 2025-01-01"));
        assertFalse(text.contains("失效"));
        var legacy = hit(document(null), null);
        assertFalse(KnowledgeSourceFormatter.sourceList(List.of(legacy)).contains(" · 制度"));
        assertFalse(KnowledgeSourceFormatter.modelSource(MAPPER, legacy, 1).has("policy"));
    }

    @Test
    void documentCacheAccountingIncludesExactDeclaredPolicyOverhead() {
        long legacyChars = KnowledgeSourceStructure.retainedChars(document(null));
        for (var policy :
                List.of(
                        new KnowledgePolicy("k".repeat(128), "0001-01-01", "9999-12-31"),
                        new KnowledgePolicy("travel", "2025-01-01", null))) {
            long policyChars =
                    64L
                            + policy.key().length()
                            + policy.effectiveFrom().length()
                            + (policy.effectiveUntil() == null
                                    ? 0
                                    : policy.effectiveUntil().length());
            assertEquals(
                    legacyChars + policyChars,
                    KnowledgeSourceStructure.retainedChars(document(policy)));
        }
    }

    @Test
    void evidenceCacheAccountingIncludesExactDeclaredPolicyOverhead() {
        long legacyChars = KnowledgeSourceStructure.retainedChars(hit(document(null), null));
        for (var policy :
                List.of(
                        new KnowledgePolicy("k".repeat(128), "0001-01-01", "9999-12-31"),
                        new KnowledgePolicy("travel", "2025-01-01", null))) {
            long policyChars =
                    64L
                            + policy.key().length()
                            + policy.effectiveFrom().length()
                            + (policy.effectiveUntil() == null
                                    ? 0
                                    : policy.effectiveUntil().length());
            assertEquals(
                    legacyChars + policyChars,
                    KnowledgeSourceStructure.retainedChars(hit(document(policy), policy)));
        }
    }

    @ParameterizedTest
    @EnumSource(KnowledgePolicy.Audience.class)
    void audienceRemainsInExpandedSourcesAndCountsTowardBothCacheBudgets(
            KnowledgePolicy.Audience audience) {
        var declared =
                new KnowledgePolicy(
                        POLICY.key(), POLICY.effectiveFrom(), POLICY.effectiveUntil(), audience);
        var document = document(declared);
        var source = hit(document, declared);
        long audienceChars = 32L + audience.value().length();
        assertEquals(
                KnowledgeSourceStructure.retainedChars(document(POLICY)) + audienceChars,
                KnowledgeSourceStructure.retainedChars(document));
        assertEquals(
                KnowledgeSourceStructure.retainedChars(hit(document(POLICY), POLICY))
                        + audienceChars,
                KnowledgeSourceStructure.retainedChars(source));
        var expanded = KnowledgeContextSelector.expand(search(source), List.of(document), 20);
        assertTrue(expanded.evidence().size() > 1);
        for (var evidence : expanded.evidence()) {
            assertEquals(declared, evidence.policy());
            assertEquals(
                    audience.value(),
                    KnowledgeSourceFormatter.modelSource(MAPPER, evidence, 1)
                            .path("policy")
                            .path("audience")
                            .asText());
        }
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        KnowledgeContextSelector.expand(
                                search(hit(document, POLICY)), List.of(document), 20));
    }

    private static KnowledgeModels.Document document(KnowledgePolicy policy) {
        String text = "政策条件".repeat(70);
        var structure =
                KnowledgeSourceStructure.from(
                        KnowledgeStructuredFixtures.plain(text), "structural-v1:100:10:256");
        return new KnowledgeModels.Document(
                "12345678-1234-1234-1234-123456789abc",
                "default",
                "policy.md",
                1,
                "created",
                "updated",
                FileKnowledgeStore.hash(text),
                text.length(),
                KnowledgeChunker.plan(structure).children(),
                null,
                null,
                structure,
                policy);
    }

    private static KnowledgeModels.Evidence hit(
            KnowledgeModels.Document document, KnowledgePolicy policy) {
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
                1,
                KnowledgeSourceStructure.location(document, chunk.charStart(), chunk.charEnd()),
                policy);
    }

    private static KnowledgeModels.SearchResult search(KnowledgeModels.Evidence evidence) {
        return new KnowledgeModels.SearchResult("lexical", "住宿标准", List.of(evidence), List.of());
    }
}
