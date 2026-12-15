package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Policy applicability is declared independently of storage version, timestamps and filenames. */
class KnowledgePolicyTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ID = "12345678-1234-1234-1234-123456789abc";
    private static final List<KnowledgeModels.Chunk> CHUNKS =
            List.of(new KnowledgeModels.Chunk("chunk-1", 0, "", 0, 4, "text"));

    @ParameterizedTest
    @ValueSource(strings = {"A", "travel_policy.CN:lodging-2025", "a_b:c.d-9"})
    void acceptsOnlyDeclaredIdentifierKeysWithoutRewritingThem(String key) {
        var policy = new KnowledgePolicy(key, "2025-01-01", null);
        assertEquals(key, policy.key());
        assertNull(policy.effectiveUntil());
    }

    @Test
    void keyBoundIsExactly128AsciiCharacters() {
        assertEquals(
                "a".repeat(128), new KnowledgePolicy("a".repeat(128), "2025-01-01", null).key());
        assertThrows(
                IllegalArgumentException.class,
                () -> new KnowledgePolicy("a".repeat(129), "2025-01-01", null));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(
            strings = {
                "",
                " ",
                " a",
                "a ",
                "travel policy",
                "报销",
                "a/b",
                "a\\b",
                "a\nb",
                "<x>",
                "Ａ"
            })
    void rejectsUnboundedOrUntrustedPolicyKeys(String key) {
        assertThrows(
                IllegalArgumentException.class, () -> new KnowledgePolicy(key, "2025-01-01", null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0001-01-01", "2024-02-29", "2000-02-29", "9999-12-31"})
    void acceptsCanonicalGregorianBoundaries(String date) {
        assertEquals(date, KnowledgePolicy.selectedAsOf(date));
        assertTrue(new KnowledgePolicy("policy", date, null).applies(date));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                " ",
                "2025-1-01",
                "2025-01-1",
                "2025-02-29",
                "1900-02-29",
                "2024-04-31",
                "2025-00-01",
                "2025-13-01",
                "0000-01-01",
                "10000-01-01",
                "+2025-01-01",
                "-0001-01-01",
                "2025-01-01T00:00:00Z",
                "2025-01-01 ",
                "２０２５-01-01"
            })
    void rejectsNoncanonicalOrImpossibleDatesAtEveryDateEntry(String date) {
        assertThrows(IllegalArgumentException.class, () -> KnowledgePolicy.selectedAsOf(date));
        assertThrows(
                IllegalArgumentException.class, () -> new KnowledgePolicy("policy", date, null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new KnowledgePolicy("policy", "0001-01-01", date));
        assertThrows(
                IllegalArgumentException.class,
                () -> new KnowledgePolicy("policy", "2025-01-01", null).applies(date));
    }

    @Test
    void nullIsAllowedOnlyForTheOmittedQueryDateOrOpenEnd() {
        assertThrows(
                IllegalArgumentException.class, () -> new KnowledgePolicy("policy", null, null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new KnowledgePolicy("policy", "2025-01-01", null).applies(null));
        LocalDate before = LocalDate.now(ZoneOffset.UTC);
        LocalDate selected = LocalDate.parse(KnowledgePolicy.selectedAsOf(null));
        LocalDate after = LocalDate.now(ZoneOffset.UTC);
        assertFalse(selected.isBefore(before));
        assertFalse(selected.isAfter(after));
    }

    @Test
    void intervalStartIsInclusiveAndEndIsExclusive() {
        var policy = new KnowledgePolicy("travel", "2024-01-01", "2025-01-01");
        assertFalse(policy.applies("2023-12-31"));
        assertTrue(policy.applies("2024-01-01"));
        assertTrue(policy.applies("2024-02-29"));
        assertTrue(policy.applies("2024-12-31"));
        assertFalse(policy.applies("2025-01-01"));
        assertFalse(policy.applies("2026-01-01"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2025-01-01", "2024-12-31", "0001-01-01"})
    void declaredEndMustBeStrictlyAfterStart(String end) {
        assertThrows(
                IllegalArgumentException.class,
                () -> new KnowledgePolicy("travel", "2025-01-01", end));
    }

    @Test
    void openEndedPolicyRemainsApplicableThroughTheLastSupportedDate() {
        var policy = new KnowledgePolicy("travel", "2025-01-01", null);
        assertFalse(policy.applies("2024-12-31"));
        assertTrue(policy.applies("9999-12-31"));
    }

    @Test
    void everyPreviouslyAvailableDocumentConstructorKeepsLegacyUnspecifiedPolicy()
            throws Exception {
        var documents =
                List.of(
                        new KnowledgeModels.Document(
                                ID,
                                "default",
                                "2027-new-policy.md",
                                8,
                                "created",
                                "updated",
                                "hash",
                                4,
                                CHUNKS),
                        new KnowledgeModels.Document(
                                ID,
                                "default",
                                "2027-new-policy.md",
                                8,
                                "created",
                                "updated",
                                "hash",
                                4,
                                CHUNKS,
                                "job"),
                        new KnowledgeModels.Document(
                                ID,
                                "default",
                                "2027-new-policy.md",
                                8,
                                "created",
                                "updated",
                                "hash",
                                4,
                                CHUNKS,
                                "job",
                                null),
                        new KnowledgeModels.Document(
                                ID,
                                "default",
                                "2027-new-policy.md",
                                8,
                                "created",
                                "updated",
                                "hash",
                                4,
                                CHUNKS,
                                "job",
                                null,
                                null));
        for (var document : documents) {
            assertNull(document.policy());
            assertNull(document.summary().policy());
            String json = MAPPER.writeValueAsString(document);
            assertFalse(MAPPER.readTree(json).has("policy"));
            assertEquals(document, MAPPER.readValue(json, KnowledgeModels.Document.class));
        }
    }

    @Test
    void oldSummaryAndBothOldEvidenceConstructorsOmitPolicyFromJson() {
        var summary =
                new KnowledgeModels.DocumentSummary(ID, "default", "policy.md", 1, "c", "u", 4, 1);
        var evidence =
                new KnowledgeModels.Evidence(ID, "policy.md", 1, "chunk-1", "", 0, 4, "text", 1);
        var fullEvidence =
                new KnowledgeModels.Evidence(
                        ID, "policy.md", 1, "chunk-1", "", 0, 4, "text", 1, null);
        assertNull(summary.policy());
        assertNull(evidence.policy());
        assertEquals(evidence, fullEvidence);
        assertFalse(MAPPER.valueToTree(summary).has("policy"));
        assertFalse(MAPPER.valueToTree(evidence).has("policy"));
    }

    @Test
    void policyRoundTripsInStoredDocumentSummaryAndPublicEvidence() throws Exception {
        var policy = new KnowledgePolicy("travel", "2025-01-01", "2026-01-01");
        var document =
                new KnowledgeModels.Document(
                        ID,
                        "default",
                        "policy.md",
                        9,
                        "c",
                        "u",
                        "hash",
                        4,
                        CHUNKS,
                        null,
                        null,
                        null,
                        policy);
        var evidence =
                new KnowledgeModels.Evidence(
                        ID, "policy.md", 9, "chunk-1", "", 0, 4, "text", 1, null, policy);
        assertSame(policy, document.summary().policy());
        assertEquals(
                document,
                MAPPER.readValue(
                        MAPPER.writeValueAsString(document), KnowledgeModels.Document.class));
        assertEquals(
                document.summary(),
                MAPPER.readValue(
                        MAPPER.writeValueAsString(document.summary()),
                        KnowledgeModels.DocumentSummary.class));
        assertEquals(
                evidence,
                MAPPER.readValue(
                        MAPPER.writeValueAsString(evidence), KnowledgeModels.Evidence.class));
        assertEquals(
                policy, MAPPER.readValue(MAPPER.writeValueAsString(policy), KnowledgePolicy.class));
    }

    @Test
    void jacksonCannotBypassPolicyValidation() {
        assertThrows(
                JsonProcessingException.class,
                () ->
                        MAPPER.readValue(
                                "{\"key\":\"travel\",\"effectiveFrom\":\"2025-02-29\",\"effectiveUntil\":null}",
                                KnowledgePolicy.class));
        assertThrows(
                JsonProcessingException.class,
                () ->
                        MAPPER.readValue(
                                "{\"key\":\"private policy\",\"effectiveFrom\":\"2025-01-01\",\"effectiveUntil\":null}",
                                KnowledgePolicy.class));
    }

    @ParameterizedTest
    @EnumSource(KnowledgePolicy.Audience.class)
    void declaredAudienceUsesOnlyItsWireValueAndSurvivesAllSourceModels(
            KnowledgePolicy.Audience audience) throws Exception {
        var policy = new KnowledgePolicy("travel", "2025-01-01", null, audience);
        assertEquals("\"" + audience.value() + "\"", MAPPER.writeValueAsString(audience));
        assertSame(audience, KnowledgePolicy.Audience.parse(audience.value()));
        assertEquals(
                policy, MAPPER.readValue(MAPPER.writeValueAsBytes(policy), KnowledgePolicy.class));
        var document =
                new KnowledgeModels.Document(
                        ID,
                        "default",
                        "policy.md",
                        1,
                        "c",
                        "u",
                        "hash",
                        4,
                        CHUNKS,
                        null,
                        null,
                        null,
                        policy);
        var evidence =
                new KnowledgeModels.Evidence(
                        ID, "policy.md", 1, "chunk-1", "", 0, 4, "text", 1, null, policy);
        assertEquals(
                document,
                MAPPER.readValue(
                        MAPPER.writeValueAsBytes(document), KnowledgeModels.Document.class));
        assertEquals(
                document.summary(),
                MAPPER.readValue(
                        MAPPER.writeValueAsBytes(document.summary()),
                        KnowledgeModels.DocumentSummary.class));
        assertEquals(
                evidence,
                MAPPER.readValue(
                        MAPPER.writeValueAsBytes(evidence), KnowledgeModels.Evidence.class));
        assertEquals(
                audience.value(),
                MAPPER.valueToTree(evidence).path("policy").path("audience").asText());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                " ",
                "PROBATION",
                "Permanent",
                " probation",
                "permanent ",
                "all-employees",
                "intern",
                "正式员工",
                "all\n",
                "all\u0000"
            })
    void invalidAudienceCannotBeCoercedOrReadAsAStoredDeclaration(String value) throws Exception {
        assertThrows(IllegalArgumentException.class, () -> KnowledgePolicy.Audience.parse(value));
        var json =
                MAPPER.createObjectNode()
                        .put("key", "travel")
                        .put("effectiveFrom", "2025-01-01")
                        .put("audience", value);
        assertThrows(
                JsonProcessingException.class,
                () -> MAPPER.treeToValue(json, KnowledgePolicy.class));
    }

    @Test
    void oldPolicyConstructorAndMissingOrNullAudienceKeepTheExactLegacyJson() throws Exception {
        var policy = new KnowledgePolicy("travel", "2025-01-01", null);
        String legacy =
                "{\"key\":\"travel\",\"effectiveFrom\":\"2025-01-01\",\"effectiveUntil\":null}";
        assertNull(policy.audience());
        assertNull(KnowledgePolicy.Audience.parse(null));
        assertEquals(legacy, MAPPER.writeValueAsString(policy));
        assertEquals(policy, MAPPER.readValue(legacy, KnowledgePolicy.class));
        assertEquals(
                policy,
                MAPPER.readValue(
                        legacy.substring(0, legacy.length() - 1) + ",\"audience\":null}",
                        KnowledgePolicy.class));
    }

    @Test
    void audienceJsonCannotUseEnumOrdinalsOrNonTextDeclarations() {
        for (String raw : List.of("0", "1", "true", "{}", "[]")) {
            assertThrows(
                    JsonProcessingException.class,
                    () ->
                            MAPPER.readValue(
                                    "{\"key\":\"travel\",\"effectiveFrom\":\"2025-01-01\",\"audience\":"
                                            + raw
                                            + "}",
                                    KnowledgePolicy.class));
        }
    }

    @Test
    void replacementPreservesOmittedAudienceAndOnlyExplicitDeclarationsChangeIt() {
        var previous =
                new KnowledgePolicy(
                        "travel", "2024-01-01", "2025-01-01", KnowledgePolicy.Audience.PROBATION);
        var requested = new KnowledgePolicy("travel", "2025-01-01", null);
        assertSame(previous, KnowledgePolicy.replacement(previous, null));
        assertNull(KnowledgePolicy.replacement(null, null));
        assertSame(requested, KnowledgePolicy.replacement(null, requested));
        assertEquals(
                new KnowledgePolicy(
                        "travel", "2025-01-01", null, KnowledgePolicy.Audience.PROBATION),
                KnowledgePolicy.replacement(previous, requested));
        for (var audience : KnowledgePolicy.Audience.values()) {
            var explicit = new KnowledgePolicy("travel", "2025-01-01", null, audience);
            assertSame(explicit, KnowledgePolicy.replacement(previous, explicit));
        }
    }

    @Test
    void initialConflictIsAnExplicitSafe409() {
        var failure = new KnowledgePolicyConflictException();
        assertEquals(409, failure.getStatusCode().value());
        assertEquals("同一制度存在多份同时有效的文档，请确认适用版本或调整查询日期。", failure.getReason());
        assertEquals(KnowledgePolicyConflictException.MESSAGE, failure.getReason());
    }
}
