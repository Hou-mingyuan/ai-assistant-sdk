package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.knowledge.embedding.EmbeddingProvider;
import com.aiassistant.knowledge.rerank.KnowledgeReranker;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

/** Real independent file-store readers; controlled providers establish retrieval wiring only. */
class KnowledgeEmployeeComparisonRetrievalTest {
    private static final KnowledgeModels.Scope OWNER = new KnowledgeModels.Scope("tenant", "alice");
    private static final KnowledgeModels.Scope OTHER = new KnowledgeModels.Scope("tenant", "bob");
    private static final String QUERY = "LODGING-42";
    private static final String DAY = "2025-07-01";
    private static final KnowledgePolicy.Audience PROBATION = KnowledgePolicy.Audience.PROBATION;
    private static final KnowledgePolicy.Audience PERMANENT = KnowledgePolicy.Audience.PERMANENT;
    private static final KnowledgePolicy.Audience ALL = KnowledgePolicy.Audience.ALL;
    @TempDir Path directory;
    private KnowledgeProperties properties;
    private KnowledgeService writer;

    @BeforeEach
    void setup() {
        properties = new KnowledgeProperties();
        properties.setDirectory(directory.toString());
        properties.setRetrievalMode("lexical");
        properties.setChunkChars(200);
        properties.setChunkOverlapChars(0);
        properties.setMaxDocumentsPerScope(64);
        writer = reader();
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 3, 6})
    void aCohortCannotOccupyEveryComparisonSlotWhenTheOtherHasMatchingEvidence(int limit) {
        for (int index = 0; index < 8; index++) {
            ingest(
                    "probation-" + index + ".md",
                    (QUERY + " ").repeat(12),
                    policy("p-" + index, PROBATION));
        }
        var permanent =
                ingest(
                        "permanent.md",
                        QUERY + " " + "ordinary condition ".repeat(10),
                        policy("permanent", PERMANENT));
        var service = reader();
        var ordinary = service.searchApplicable(OWNER, null, QUERY, limit, "lexical", comparison());
        assertEquals(limit, ordinary.evidence().size());
        assertTrue(
                ordinary.evidence().stream()
                        .allMatch(source -> source.policy().audience() == PROBATION),
                "The fixture must really saturate the ordinary top-K with probation evidence");
        var compared = service.searchForAnswerApplicable(OWNER, null, QUERY, limit, comparison());
        assertEquals(limit, compared.evidence().size());
        assertTrue(covered(compared));
        assertTrue(
                compared.evidence().stream()
                        .anyMatch(source -> source.documentId().equals(permanent.id())));
        assertEquals(PROBATION, compared.evidence().get(0).policy().audience());
        assertEquals(PERMANENT, compared.evidence().get(1).policy().audience());
        service.validateApplicableEvidence(OWNER, null, compared.evidence(), comparison());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void undeclaredPoliciesAndWholeLegacyDocumentsCannotConsumeDeclaredComparisonSlots(
            boolean noPolicy) {
        for (int index = 0; index < 8; index++) {
            ingest(
                    "legacy-" + index + ".md",
                    (QUERY + " ").repeat(12),
                    noPolicy ? null : policy("legacy-" + index, null));
        }
        var probation =
                ingest(
                        "probation.md",
                        QUERY + " probation condition",
                        policy("probation", PROBATION));
        var permanent =
                ingest(
                        "permanent.md",
                        QUERY + " permanent condition",
                        policy("permanent", PERMANENT));
        var service = reader();
        var ordinary = service.search(OWNER, null, QUERY, 2, "lexical", DAY);
        assertTrue(
                ordinary.evidence().stream()
                        .allMatch(
                                source ->
                                        source.policy() == null
                                                || source.policy().audience() == null));
        var compared = service.searchForAnswerApplicable(OWNER, null, QUERY, 2, comparison());
        assertEquals(Set.of(probation.id(), permanent.id()), ids(compared));
        assertTrue(covered(compared));
        assertFalse(
                compared.limitations().contains(KnowledgeEmployeeAudience.UNDECLARED_LIMITATION));
    }

    @Test
    void mutuallyExclusiveDeclarationsSharingThePolicyKeyCanBothBeCompared() {
        var probation = ingest("probation.md", QUERY + " probation", policy("travel", PROBATION));
        var permanent = ingest("permanent.md", QUERY + " permanent", policy("travel", PERMANENT));
        var service = reader();
        var compared = service.searchForAnswerApplicable(OWNER, null, QUERY, 2, comparison());
        assertEquals(Set.of(probation.id(), permanent.id()), ids(compared));
        assertTrue(covered(compared));
        service.validateApplicableEvidence(OWNER, null, compared.evidence(), comparison());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anActiveAllOrUnspecifiedSameKeyDeclarationStillConflictsWhenItIsNotRetrieved(
            boolean unspecified) {
        ingest("probation.md", QUERY + " probation", policy("travel", PROBATION));
        ingest("permanent.md", QUERY + " permanent", policy("travel", PERMANENT));
        ingest(
                "unmatched-conflict.md",
                "entirely different tokens",
                policy("travel", unspecified ? null : ALL));
        var service = reader();
        assertThrows(
                KnowledgePolicyConflictException.class,
                () -> service.searchForAnswerApplicable(OWNER, null, QUERY, 2, comparison()));
    }

    @ParameterizedTest
    @EnumSource(
            value = KnowledgePolicy.Audience.class,
            names = {"PROBATION", "PERMANENT"})
    void effectiveYearCannotHideAnEarlierStillActiveSameKeyDeclaration(
            KnowledgePolicy.Audience audience) {
        ingest("probation.md", QUERY + " probation", policy("travel", PROBATION));
        ingest("permanent.md", QUERY + " permanent", policy("travel", PERMANENT));
        ingest(
                "earlier.md",
                "different older words",
                new KnowledgePolicy("travel", "2024-01-01", null, audience));
        var service = reader();
        assertThrows(
                KnowledgePolicyConflictException.class,
                () ->
                        service.searchForAnswerApplicable(
                                OWNER,
                                null,
                                QUERY,
                                2,
                                new KnowledgeApplicability(DAY, 2025, ALL, true)));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 5})
    void aSingleAllDeclarationIsDeduplicatedWithoutExceedingTheFinalLimit(int limit) {
        var all = ingest("both.md", QUERY + " both employee cohorts", policy("travel", ALL));
        var compared = reader().searchForAnswerApplicable(OWNER, null, QUERY, limit, comparison());
        assertEquals(1, compared.evidence().size());
        assertEquals(Set.of(all.id()), ids(compared));
        assertTrue(covered(compared));
    }

    @Test
    void aOneSourceBoundCannotPublishTwoExclusiveAnchorsOrClaimCompleteCoverage() {
        ingest("probation.md", QUERY + " probation", policy("probation", PROBATION));
        ingest("permanent.md", QUERY + " permanent", policy("permanent", PERMANENT));
        properties.setMaxSearchResults(1);
        var compared = reader().searchForAnswerApplicable(OWNER, null, QUERY, 8, comparison());
        assertEquals(1, compared.evidence().size());
        assertFalse(covered(compared));
        assertTrue(
                compared.limitations().stream()
                        .anyMatch(note -> note.contains("did not retain declared sources")));
    }

    @Test
    void aMissingCohortCannotBeFilledByAnUnspecifiedSourceOrADeclarationOutsideItsDates() {
        ingest("probation.md", QUERY + " probation", policy("probation", PROBATION));
        ingest("legacy.md", QUERY + " legacy", policy("legacy", null));
        ingest(
                "future.md",
                QUERY + " future permanent",
                new KnowledgePolicy("future", "2025-07-02", null, PERMANENT));
        ingest(
                "expired.md",
                QUERY + " expired permanent",
                new KnowledgePolicy("expired", "2025-01-01", DAY, PERMANENT));
        var compared = reader().searchForAnswerApplicable(OWNER, null, QUERY, 6, comparison());
        assertEquals(1, compared.evidence().size());
        assertEquals(PROBATION, compared.evidence().getFirst().policy().audience());
        assertFalse(covered(compared));
    }

    @Test
    void scopeAndCollectionRestrictionsApplySeparatelyToEachCohortSearch() {
        var probation =
                ingest("probation.md", QUERY + " probation", policy("probation", PROBATION));
        var permanent =
                ingest("permanent.md", QUERY + " permanent", policy("permanent", PERMANENT));
        writer.ingest(
                OTHER,
                null,
                "secret-owner.md",
                (QUERY + " SECRET-OWNER ").repeat(5),
                null,
                policy("secret", ALL));
        writer.ingest(
                OWNER,
                "other",
                "secret-collection.md",
                (QUERY + " SECRET-COLLECTION ").repeat(5),
                null,
                policy("secret", ALL));
        var compared = reader().searchForAnswerApplicable(OWNER, null, QUERY, 6, comparison());
        assertEquals(Set.of(probation.id(), permanent.id()), ids(compared));
        assertFalse(compared.evidence().toString().contains("SECRET"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void comparisonRetrievalRetainsEachRealAnchorBeforeItsNeighborsCanConsumeTheBound(
            boolean expansion) {
        properties.setContextExpansionEnabled(expansion);
        var probation =
                ingest(
                        "probation.md",
                        QUERY + " probation " + "neighbor condition ".repeat(38),
                        policy("probation", PROBATION));
        var permanent =
                ingest("permanent.md", QUERY + " permanent", policy("permanent", PERMANENT));
        var service = reader();
        var anchors = service.searchForAnswerApplicable(OWNER, null, QUERY, 2, comparison());
        assertEquals(Set.of(probation.id(), permanent.id()), ids(anchors));
        var documents = new FileKnowledgeStore(properties, new ObjectMapper()).list(OWNER);
        assertTrue(
                documents.stream()
                                .filter(document -> document.id().equals(probation.id()))
                                .findFirst()
                                .orElseThrow()
                                .chunks()
                                .size()
                        > 1);
        if (expansion) {
            var ordinary = KnowledgeContextSelector.expand(anchors, documents, 2);
            assertFalse(
                    covered(ordinary),
                    "A real probation neighbor must reproduce the old anchor eviction");
            assertTrue(ordinary.evidence().stream().anyMatch(source -> source.score() == 0));
        }
        var expanded = service.expandApplicableContext(OWNER, null, anchors, 2, comparison());
        assertEquals(
                anchors.evidence(),
                expanded.evidence(),
                "Both original scored anchors must survive");
        assertTrue(covered(expanded));
        service.validateApplicableEvidence(OWNER, null, expanded.evidence(), comparison());
        if (expansion)
            assertTrue(
                    expanded.limitations().stream()
                            .anyMatch(note -> note.contains("comparison anchors")));
    }

    @Test
    void hybridComparisonUsesTheFixedDateAndDoesNotFailOnItsInitialEmbeddingPublication() {
        var probation =
                ingest("probation.md", QUERY + " probation", policy("probation", PROBATION));
        var permanent =
                ingest("permanent.md", QUERY + " permanent", policy("permanent", PERMANENT));
        ingest(
                "future.md",
                QUERY + " future",
                new KnowledgePolicy("future", "2025-07-02", null, ALL));
        properties.setRetrievalMode("hybrid");
        var embedded = new ArrayList<List<String>>();
        EmbeddingProvider provider =
                new EmbeddingProvider() {
                    public Model model() {
                        return new Model("controlled", "comparison", "v1", 2);
                    }

                    public List<List<Double>> embed(List<String> inputs) {
                        embedded.add(List.copyOf(inputs));
                        return inputs.stream().map(ignored -> List.of(1.0, 0.0)).toList();
                    }
                };
        var service =
                new KnowledgeService(
                        properties,
                        new FileKnowledgeStore(properties, new ObjectMapper()),
                        provider);
        var compared = service.searchForAnswerApplicable(OWNER, null, QUERY, 2, comparison());
        assertEquals("hybrid", compared.retrievalMode());
        assertEquals(Set.of(probation.id(), permanent.id()), ids(compared));
        assertTrue(covered(compared));
        assertEquals(2, embedded.stream().filter(batch -> batch.equals(List.of(QUERY))).count());
        var stamp = new FileKnowledgeStore(properties, new ObjectMapper()).revision(OWNER);
        assertEquals(
                ids(compared),
                ids(service.searchForAnswerApplicable(OWNER, null, QUERY, 2, comparison())));
        assertEquals(stamp, new FileKnowledgeStore(properties, new ObjectMapper()).revision(OWNER));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSecondCohortRerankingCallbackCannotPublishRevokedFirstCohortEvidence(boolean replace) {
        var probation =
                ingest(
                        "probation.md",
                        QUERY + " probation original",
                        policy("probation", PROBATION));
        ingest("permanent.md", QUERY + " permanent", policy("permanent", PERMANENT));
        var calls = new AtomicInteger();
        properties.getReranking().setEnabled(true);
        KnowledgeReranker provider =
                new KnowledgeReranker() {
                    public String identity() {
                        return "controlled-comparison";
                    }

                    public List<Ranking> rerank(String question, List<Candidate> candidates) {
                        assertEquals(QUERY, question);
                        if (calls.incrementAndGet() == 2) {
                            if (replace)
                                writer.ingest(
                                        OWNER,
                                        null,
                                        "probation.md",
                                        QUERY + " probation changed",
                                        probation.id(),
                                        policy("probation", PROBATION));
                            else writer.delete(OWNER, null, probation.id());
                        }
                        return candidates.stream()
                                .map(candidate -> new Ranking(candidate.id(), 1))
                                .toList();
                    }
                };
        var service =
                new KnowledgeService(
                        properties,
                        new FileKnowledgeStore(properties, new ObjectMapper()),
                        (EmbeddingProvider) null,
                        provider);
        var failure =
                assertThrows(
                        ResponseStatusException.class,
                        () ->
                                service.searchForAnswerApplicable(
                                        OWNER, null, QUERY, 2, comparison()));
        assertEquals(503, failure.getStatusCode().value());
        assertEquals(2, calls.get());
        if (replace)
            assertEquals(
                    2,
                    writer.list(OWNER, null).stream()
                            .filter(document -> document.id().equals(probation.id()))
                            .findFirst()
                            .orElseThrow()
                            .version());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void legacySingleCohortUseRetainsItsQualificationWithinTheSixtyFourLimitationBound(
            boolean noPolicy) {
        properties.setContextExpansionEnabled(false);
        ingest("legacy.md", QUERY + " original", noPolicy ? null : policy("legacy", null));
        var service = reader();
        var selected = new KnowledgeApplicability(DAY, null, PROBATION);
        var original = service.searchForAnswerApplicable(OWNER, null, QUERY, 2, selected);
        assertEquals(1, original.evidence().size());
        assertEquals(
                KnowledgeEmployeeAudience.UNDECLARED_QUALIFICATION,
                new KnowledgeEmployeeAudience.Selection(PROBATION, false)
                        .qualification(original.evidence()));
        var notes =
                new ArrayList<>(
                        IntStream.range(0, 63).mapToObj(index -> "limitation-" + index).toList());
        notes.add("Additional source extraction limitations were omitted to bound the response");
        var full =
                new KnowledgeModels.SearchResult(
                        original.retrievalMode(), original.query(), original.evidence(), notes);
        var bounded = service.expandApplicableContext(OWNER, null, full, 2, selected);
        assertEquals(64, bounded.limitations().size());
        assertTrue(bounded.limitations().contains(KnowledgeEmployeeAudience.UNDECLARED_LIMITATION));
        assertTrue(
                bounded.limitations()
                        .contains(
                                "Additional source extraction limitations were omitted to bound the response"));
        assertEquals(bounded, service.expandApplicableContext(OWNER, null, bounded, 2, selected));
    }

    private KnowledgeService reader() {
        return new KnowledgeService(
                properties, new FileKnowledgeStore(properties, new ObjectMapper()));
    }

    private KnowledgeModels.DocumentSummary ingest(
            String name, String text, KnowledgePolicy policy) {
        return writer.ingest(OWNER, null, name, text, null, policy);
    }

    private static KnowledgePolicy policy(String key, KnowledgePolicy.Audience audience) {
        return new KnowledgePolicy(key, "2025-01-01", null, audience);
    }

    private static KnowledgeApplicability comparison() {
        return new KnowledgeApplicability(DAY, null, ALL, true);
    }

    private static boolean covered(KnowledgeModels.SearchResult result) {
        return new KnowledgeEmployeeAudience.Selection(ALL, false).covered(result.evidence());
    }

    private static Set<String> ids(KnowledgeModels.SearchResult result) {
        return result.evidence().stream()
                .map(KnowledgeModels.Evidence::documentId)
                .collect(Collectors.toSet());
    }
}
