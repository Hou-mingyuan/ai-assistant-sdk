package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.knowledge.embedding.EmbeddingProvider;
import com.aiassistant.knowledge.rerank.KnowledgeReranker;
import com.aiassistant.service.LlmService;
import com.aiassistant.service.llm.UpstreamConfigResolver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

/** Actual persistent retrieval and grounding with controlled model output, not a quality score. */
class KnowledgeDateAnswerAcceptanceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final KnowledgeModels.Scope OWNER = new KnowledgeModels.Scope("tenant", "alice");
    private static final String QUERY = "住宿报销标准";
    private static final String OLD = "住宿报销上限为600.00元。";
    private static final String CURRENT = "住宿报销上限为800.00元。";
    @TempDir Path directory;

    @Test
    void standaloneSearchDefaultsToTheConfiguredBusinessDayWithoutParsingItsQuery() {
        boolean observedNonUtcDay = false;
        for (String zone : List.of("Pacific/Kiritimati", "Etc/GMT+12")) {
            var f = fixture(false, false, zone);
            LocalDate before = LocalDate.now(ZoneId.of(zone));
            observedNonUtcDay |= !before.equals(LocalDate.now(ZoneOffset.UTC));
            f.ingest(
                    "past.txt",
                    QUERY,
                    new KnowledgePolicy(
                            "lodging", before.minusDays(2).toString(), before.toString()));
            f.ingest(
                    "business-day.txt",
                    QUERY,
                    new KnowledgePolicy(
                            "lodging", before.toString(), before.plusDays(1).toString()));
            f.ingest(
                    "next-day.txt",
                    QUERY,
                    new KnowledgePolicy("lodging", before.plusDays(1).toString(), null));
            var selected = f.knowledge.search(OWNER, null, QUERY, 1);
            LocalDate after = LocalDate.now(ZoneId.of(zone));
            String day = selected.evidence().getFirst().policy().effectiveFrom();
            assertTrue(day.equals(before.toString()) || day.equals(after.toString()));
            assertEquals(QUERY, selected.query());
        }
        assertTrue(
                observedNonUtcDay,
                "The two host zones must exercise a different calendar day from UTC");
    }

    @Test
    void businessTimezoneChangesTheSelectedActualSourceAndBothModelContexts() {
        for (String zone : List.of("UTC", "Asia/Hong_Kong")) {
            var f = fixture(false, true, zone);
            var old =
                    f.ingest(
                            "old.txt",
                            OLD,
                            new KnowledgePolicy("lodging", "2024-01-01", "2025-07-01"));
            var current =
                    f.ingest(
                            "current.txt",
                            CURRENT,
                            new KnowledgePolicy("lodging", "2025-07-01", null));
            var answer = f.answers.answer(OWNER, null, "按今天的" + QUERY, 1, null, null);
            boolean hongKong = zone.equals("Asia/Hong_Kong");
            assertEquals(
                    hongKong ? current.id() : old.id(), answer.evidence().getFirst().documentId());
            assertTrue(answer.answer().replace("\\.", ".").contains(hongKong ? CURRENT : OLD));
            assertTrue(
                    answer.answer().contains("适用日期：" + (hongKong ? "2025-07-01" : "2025-06-30")));
            assertEquals("claims_model_checked", answer.groundingStatus());
            assertEquals(2, f.contexts.size());
            for (var context : f.contexts) {
                assertEquals(hongKong ? "2025-07-01" : "2025-06-30", context.path("asOf").asText());
                assertEquals(QUERY, context.path("question").asText());
                assertEquals(
                        hongKong ? CURRENT : OLD,
                        context.path("sources").get(0).path("text").asText());
            }
            var citation = answer.claims().getFirst().citations().getFirst();
            assertEquals(hongKong ? CURRENT : OLD, citation.quote());
            assertEquals(
                    citation.quote().length(), citation.quoteCharEnd() - citation.quoteCharStart());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cohortIsFilteredBeforeTopOneAndRerankingWhileTheFullIndexSurvives(boolean hybrid) {
        var f = fixture(hybrid, true, "Asia/Hong_Kong");
        f.ingest("legacy.txt", QUERY.repeat(12), null);
        f.ingest(
                "earlier.txt",
                QUERY.repeat(10),
                new KnowledgePolicy("earlier", "2024-01-01", null));
        f.ingest("future.txt", QUERY.repeat(8), new KnowledgePolicy("future", "2025-12-01", null));
        var current =
                f.ingest(
                        "current.txt", CURRENT, new KnowledgePolicy("current", "2025-01-01", null));
        var result = f.answers.answer(OWNER, null, "按今年的新制度，" + QUERY, 1, null, null);
        assertEquals(
                List.of(current.id()),
                result.evidence().stream().map(KnowledgeModels.Evidence::documentId).toList());
        assertEquals(1, f.ranked.getFirst().size());
        assertEquals(CURRENT, f.ranked.getFirst().getFirst().text());
        for (var context : f.contexts) {
            assertEquals("2025-07-01", context.path("asOf").asText());
            assertEquals(2025, context.path("effectiveYear").asInt());
        }
        assertTrue(result.answer().contains("仅限 2025 年生效的制度"));
        var legacySearch = f.knowledge.search(OWNER, null, QUERY, 10, null, "2025-07-01");
        assertEquals(
                3, legacySearch.evidence().size(), "The cohort must not shrink the revision cache");
        int embedded = f.embeddings.get();
        var next =
                f.knowledge.searchApplicable(
                        OWNER,
                        null,
                        QUERY,
                        1,
                        null,
                        new KnowledgeApplicability("2026-01-01", 2026));
        assertTrue(next.evidence().isEmpty());
        assertEquals(
                embedded, f.embeddings.get(), "An empty eligible cohort must not embed a query");
        assertEquals(
                3,
                f.knowledge.search(OWNER, null, QUERY, 10, null, "2025-07-01").evidence().size());
    }

    @Test
    void excludedEarlierYearPolicyCannotHideAnActiveSameKeyConflictFromCohortSelection() {
        var f = fixture(false, false, "Asia/Hong_Kong");
        f.ingest("new.txt", CURRENT, new KnowledgePolicy("lodging", "2025-01-01", null));
        f.ingest("hidden.txt", "完全不同的表述", new KnowledgePolicy("lodging", "2024-01-01", null));
        var result = f.answers.answer(OWNER, null, "按今年新制度，" + QUERY, 1, null, null);
        assertEquals("policy_conflict", result.groundingStatus());
        assertFalse(result.modelCalled());
        assertTrue(result.evidence().isEmpty());
        assertTrue(f.ranked.isEmpty());
        verifyNoInteractions(f.llm);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "按去年，住宿报销标准",
                "按2025年，住宿报销标准",
                "按2025-02-30，住宿报销标准",
                "按2025-06-01到2025-07-01，住宿报销标准",
                "按2025-06-30且截至2025-07-01，住宿报销标准"
            })
    void ambiguousOrInvalidNaturalDatesClarifyBeforeActualRetrieval(String question) {
        var f = fixture(true, true, "Asia/Hong_Kong");
        f.ingest("source.txt", CURRENT, new KnowledgePolicy("lodging", "2025-01-01", null));
        int embedded = f.embeddings.get();
        var result = f.answers.answer(OWNER, null, question, 1, null, null);
        assertEquals("date_clarification", result.groundingStatus());
        assertFalse(result.modelCalled());
        assertTrue(result.evidence().isEmpty());
        assertEquals(0, f.retrievals.get());
        assertEquals(embedded, f.embeddings.get());
        assertTrue(f.ranked.isEmpty());
        verifyNoInteractions(f.llm);
    }

    @Test
    void dateRangeOverridesStaleDayAndBothModelStepsKeepPartySize() {
        var f = fixture(false, true, "Asia/Hong_Kong");
        String rule = "2人同行的住宿标准为每晚680元。";
        f.ingest("stay.txt", rule, new KnowledgePolicy("stay", "2025-07-01", null));
        var range = f.answers.answer(OWNER, null, "昨天到今天的住宿标准", 1, null, null, "2024-01-01");
        assertEquals("date_clarification", range.groundingStatus());
        assertEquals(0, f.retrievals.get());
        verifyNoInteractions(f.llm);
        var answer = f.answers.answer(OWNER, null, "截至2025-07-01，2人同行的住宿标准", 1, null, null);
        assertEquals("claims_model_checked", answer.groundingStatus());
        assertEquals(2, f.contexts.size());
        for (var context : f.contexts) {
            assertEquals("2025-07-01", context.path("asOf").asText());
            assertEquals("2人同行的住宿标准", context.path("question").asText());
        }
        var citation = answer.claims().getFirst().citations().getFirst();
        assertEquals(rule, citation.quote());
        assertEquals(rule, rule.substring(citation.quoteCharStart(), citation.quoteCharEnd()));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "本月1日到15日",
                "周一到周五",
                "2025年7月1日至同月3日",
                "7月1日至次月3日",
                "7/1~7/3",
                "昨天下午到今天上午",
                "去年上半年到今年上半年",
                "近半年",
                "一季度到二季度",
                "元旦至春节",
                "上周到这周",
                "今年5月到7月",
                "上海2025/07/01至2025/07/03",
                "从昨天起到今天为止",
                "上个月初到本月末"
            })
    void noRequestOrRetrievalBeforeAWindowIsReplacedByAConfirmedDay(String window) {
        var f = fixture(true, true, "Asia/Hong_Kong");
        f.ingest("stay.txt", "上海2人同行的住宿标准每晚680元。", new KnowledgePolicy("stay", "2025-07-01", null));
        int embedded = f.embeddings.get();
        var result =
                f.answers.answer(OWNER, null, window + "，2人同行的住宿标准", 1, null, null, "2024-01-01");
        assertEquals("date_clarification", result.groundingStatus());
        assertFalse(result.modelCalled());
        assertTrue(result.evidence().isEmpty());
        assertNull(result.refinement().asOf());
        assertTrue(result.refinement().query().contains("2人同行的住宿标准"));
        assertEquals(0, f.retrievals.get());
        assertEquals(embedded, f.embeddings.get());
        assertTrue(f.ranked.isEmpty());
        verifyNoInteractions(f.llm);
    }

    @Test
    void confirmedDayRetainsAmountsAndDurationsDuringProposalAndReview() {
        var f = fixture(false, true, "Asia/Hong_Kong");
        String rule = "2人同行的住宿费报销规则：3天2晚，14日内报销，按1.5倍核算。";
        f.ingest("stay.txt", rule, new KnowledgePolicy("stay", "2025-07-01", null));
        String terms = "14日内报销，2人同行，3天2晚的住宿费按1.5倍核算";
        var range = f.answers.answer(OWNER, null, "周一到周五，" + terms, 1, null, null, "2024-05-01");
        assertEquals("date_clarification", range.groundingStatus());
        assertEquals(terms, range.refinement().query());
        assertNull(range.refinement().asOf());
        assertEquals(0, f.retrievals.get());
        verifyNoInteractions(f.llm);
        var answer =
                f.answers.answer(
                        OWNER, null, range.refinement().query(), 1, null, null, "2025-07-01");
        assertEquals("claims_model_checked", answer.groundingStatus());
        assertEquals(2, f.contexts.size());
        for (var context : f.contexts) {
            assertEquals(terms, context.path("question").asText());
            assertEquals("2025-07-01", context.path("asOf").asText());
        }
        assertEquals(rule, answer.claims().getFirst().citations().getFirst().quote());
    }

    @Test
    void structuredContradictionClarifiesButInvalidStructuredDateRemains400() {
        var f = fixture(false, false, "UTC");
        var result =
                f.answers.answer(OWNER, null, "按2025-07-01，" + QUERY, 1, null, null, "2025-06-30");
        assertEquals("date_clarification", result.groundingStatus());
        var failure =
                assertThrows(
                        ResponseStatusException.class,
                        () -> f.answers.answer(OWNER, null, QUERY, 1, null, null, "2025-02-30"));
        assertEquals(400, failure.getStatusCode().value());
        assertEquals(0, f.retrievals.get());
        verifyNoInteractions(f.llm);
    }

    @Test
    void standaloneDateOnlyAsksForATopicWithoutRetrievalOrConversationInheritance() {
        var f = fixture(false, false, "UTC");
        var result = f.answers.answer(OWNER, null, "2025-07-01", 1, null, null);
        assertEquals("date_clarification", result.groundingStatus());
        assertTrue(result.answer().contains("查询主题"));
        assertEquals(0, f.retrievals.get());
        verifyNoInteractions(f.llm);
    }

    @Test
    void resolvedAdmissionRetainsItsDateWhenTheBusinessClockAdvancesBeforeExecution() {
        var f = fixture(false, true, "Asia/Hong_Kong");
        f.clock.now = Instant.parse("2025-06-30T15:59:59Z");
        var old =
                f.ingest(
                        "old.txt", OLD, new KnowledgePolicy("lodging", "2024-01-01", "2025-07-01"));
        var current =
                f.ingest("new.txt", CURRENT, new KnowledgePolicy("lodging", "2025-07-01", null));
        var admission = f.dates.resolve("按今天的" + QUERY, null, null);
        f.clock.now = Instant.parse("2025-06-30T16:00:01Z");
        var result =
                f.answers.answerResolved(OWNER, null, admission.query(), 1, null, null, admission);
        assertEquals(old.id(), result.evidence().getFirst().documentId());
        for (var context : f.contexts) {
            assertEquals("2025-06-30", context.path("asOf").asText());
        }
        var next = f.answers.answer(OWNER, null, "按今天的" + QUERY, 1, null, null);
        assertEquals(current.id(), next.evidence().getFirst().documentId());
    }

    @Test
    void dateSnapshotStillRevalidatesLateSourceDeletionInsteadOfPublishingTheDraft() {
        var f = fixture(false, false, "Asia/Hong_Kong");
        var source =
                f.ingest("source.txt", CURRENT, new KnowledgePolicy("lodging", "2025-01-01", null));
        doAnswer(
                        call -> {
                            f.knowledge.delete(OWNER, null, source.id());
                            return "REVOKED-DRAFT";
                        })
                .when(f.llm)
                .answerKnowledge(anyString(), anyString(), nullable(String.class), any());
        var failure =
                assertThrows(
                        ResponseStatusException.class,
                        () -> f.answers.answer(OWNER, null, "按今天的" + QUERY, 1, null, null));
        assertEquals(503, failure.getStatusCode().value());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aMatchingTripCodeAndCityAloneNeverTurnLodgingIntoMealEvidence(boolean hybrid) {
        var f = fixture(hybrid, true, "Asia/Hong_Kong");
        f.ingest(
                "rooms.txt",
                "TRIP-710 试用期员工去上海出差，2人同行3晚，住宿费能报每晚680元。",
                new KnowledgePolicy("rooms", "2025-07-01", null));
        String question = "试用期员工去上海出差，2人同行3晚，餐补标准 TRIP-710";
        assertFalse(
                f.knowledge
                        .search(OWNER, null, question, 1, null, "2025-07-01")
                        .evidence()
                        .isEmpty());
        var answer = f.answers.answer(OWNER, null, question, 1, null, null, "2025-07-01");
        assertEquals("no_evidence", answer.groundingStatus());
        assertFalse(answer.modelCalled());
        assertTrue(answer.evidence().isEmpty());
        assertTrue(f.ranked.isEmpty());
        verifyNoInteractions(f.llm);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aTravelFollowUpChangesOnlyItsExpenseAudienceAndExplicitYear(boolean hybrid) {
        var f = fixture(hybrid, true, "Asia/Hong_Kong");
        var probation = KnowledgePolicy.Audience.PROBATION;
        var permanent = KnowledgePolicy.Audience.PERMANENT;
        String room = "TRIP-710 试用期员工去上海出差，2人同行3晚，住宿标准为每晚680元。";
        String meal = "TRIP-710 伙食补助费为每天70元。";
        String staff = "TRIP-710 正式员工餐补为每天85元。";
        f.ingest("rooms.txt", room, new KnowledgePolicy("rooms", "2025-01-01", null, probation));
        f.ingest("meal.txt", meal, new KnowledgePolicy("food", "2025-07-01", null, probation));
        f.ingest("staff.txt", staff, new KnowledgePolicy("staff", "2025-01-01", null, permanent));
        f.ingest(
                "other.txt",
                "TRIP-711 试用期员工去上海出差，2人同行3晚，餐补标准为每天300元。",
                new KnowledgePolicy("other", "2025-01-01", null, probation));
        f.ingest(
                "past.txt",
                "TRIP-710 试用期员工去上海出差，2人同行3晚，餐补标准为每天99元。",
                new KnowledgePolicy("food", "2024-01-01", "2025-07-01", probation));
        String lodging = "试用期员工去上海出差，2人同行3晚，住宿标准 TRIP-710";
        String food = lodging.replace("住宿", "餐补");
        String full = food.replace("试用期员工", "正式员工");
        for (var turn :
                List.of(
                        List.of(lodging, room),
                        List.of(food, meal),
                        List.of(full, staff),
                        List.of("按今年的新制度，" + food, meal))) {
            String question = turn.get(0);
            String expected = turn.get(1);
            boolean year = question.startsWith("按");
            f.contexts.clear();
            var answer =
                    f.answers.answer(
                            OWNER, null, question, 1, null, null, year ? null : "2025-07-01");
            assertEquals("claims_model_checked", answer.groundingStatus());
            assertEquals(expected, answer.evidence().getFirst().text());
            var citation = answer.claims().getFirst().citations().getFirst();
            assertEquals(expected, citation.quote());
            assertEquals(
                    expected,
                    expected.substring(citation.quoteCharStart(), citation.quoteCharEnd()));
            assertEquals(2, f.contexts.size());
            for (var context : f.contexts) {
                assertEquals(year ? food : question, context.path("question").asText());
                assertEquals("2025-07-01", context.path("asOf").asText());
                assertEquals(year ? 2025 : 0, context.path("effectiveYear").asInt());
                assertEquals(1, context.path("sources").size());
                assertEquals(expected, context.at("/sources/0/text").asText());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "住宿费每晚680元。",
                "680元",
                "住宿费每晚680元。伙食补助每天70元。",
                "住宿费每晚680元，伙食补助每天70元。",
                "伙食补助每天70元。"
            })
    void aWrongExpenseAmountCannotPassAnOverconfidentReview(String quote) {
        var f = fixture(false, true, "Asia/Hong_Kong");
        String source = quote.contains("，") ? "住宿费每晚680元，伙食补助每天70元。" : "住宿费每晚680元。伙食补助每天70元。";
        f.ingest("trip.txt", source, new KnowledgePolicy("trip", "2025-01-01", null));
        f.claim = "餐补为每天680元。";
        f.quotation = quote;
        var answer = f.answers.answer(OWNER, null, "试用期员工去上海出差，餐补能报多少？", 2, null, null);
        assertEquals("insufficient_support", answer.groundingStatus());
        assertTrue(answer.claims().isEmpty());
        assertFalse(answer.answer().contains("680"));
        assertEquals(1, answer.evidence().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"70元", "伙食补助每天70元。", "住宿费每晚680元。伙食补助每天70元。"})
    void anExactMealAmountInAMixedParagraphKeepsItsRealSourceOffsets(String quote) {
        var f = fixture(false, true, "Asia/Hong_Kong");
        String source = "住宿费每晚680元。伙食补助每天70元。";
        f.ingest("trip.txt", source, new KnowledgePolicy("trip", "2025-01-01", null));
        f.claim = "餐补为每天70.00元。";
        f.quotation = quote;
        var answer = f.answers.answer(OWNER, null, "试用期员工去上海出差，餐补能报多少？", 2, null, null);
        assertEquals("claims_model_checked", answer.groundingStatus());
        assertEquals(f.claim, answer.claims().getFirst().text());
        var citation = answer.claims().getFirst().citations().getFirst();
        assertEquals(quote, source.substring(citation.quoteCharStart(), citation.quoteCharEnd()));
    }

    @Test
    void reviewedDatePairStillNeedsTheTableHeaderAndBothSignedAmounts() {
        var f = fixture(false, true, "Asia/Hong_Kong");
        String header =
                "Item | Estimated at April 30, 2025 | Adjustments | Final as of August 31, 2025";
        String row = "Deferred tax adjustment to price | (47) | 16 | (31)";
        String table = header + "\n" + row;
        f.ingest("valuation.txt", table, null);
        String question =
                "What are the respective deferred tax adjustment at April 30 and August 31, 2025?";
        f.quotation = table;
        f.claim = "April 30, 2025: (31). August 31, 2025: (47).";
        var reversed = f.answers.answer(OWNER, null, question, 1, null, null);
        assertEquals("insufficient_support", reversed.groundingStatus());
        assertTrue(reversed.claims().isEmpty());
        assertFalse(reversed.answer().contains("(31)"));
        assertEquals(table, reversed.evidence().getFirst().text());
        f.claim = "April 30, 2025: (47). August 31, 2025: (31).";
        f.quotation = row;
        var partial = f.answers.answer(OWNER, null, question, 1, null, null);
        assertEquals("insufficient_support", partial.groundingStatus());
        f.quotation = table;
        var corrected = f.answers.answer(OWNER, null, question, 1, null, null);
        assertEquals("claims_model_checked", corrected.groundingStatus());
        var citation = corrected.claims().getFirst().citations().getFirst();
        assertEquals(table, table.substring(citation.quoteCharStart(), citation.quoteCharEnd()));
        assertEquals(6, f.contexts.size());
        assertTrue(f.contexts.getFirst().path("tableFocus").has("otherDate"));
        assertFalse(f.contexts.getLast().has("tableFocus"));
    }

    @Test
    void groupedHeaderGuidanceIsOnlyForGenerationAndDoesNotAlterExactQuotes() {
        var f = fixture(false, true, "Asia/Hong_Kong");
        String row = "Bonds | $122 | $130 | $101 | $104";
        String table =
                "Item | Jan 31, 2025 | | Jan 31, 2024 |\n"
                        + "(In thousands) | Book value | Fair value | Book value | Fair value\n"
                        + row;
        f.ingest("statement.txt", table, null);
        f.quotation = row;
        f.claim = "The fair value of bonds was $104 thousand.";
        var answer =
                f.answers.answer(
                        OWNER,
                        null,
                        "What was the fair value of bonds as of Jan 31, 2024?",
                        1,
                        null,
                        null);
        assertEquals("claims_model_checked", answer.groundingStatus());
        var citation = answer.claims().getFirst().citations().getFirst();
        assertEquals(row, table.substring(citation.quoteCharStart(), citation.quoteCharEnd()));
        assertEquals(2, f.contexts.size());
        assertEquals("$104", f.contexts.getFirst().path("tableFocus").path("value").asText());
        assertFalse(f.contexts.getLast().has("tableFocus"));
        verify(f.llm)
                .answerKnowledge(
                        argThat(
                                system ->
                                        system.contains("data cell 4")
                                                && !system.contains("Bonds")),
                        anyString(),
                        nullable(String.class),
                        any());

        f.claim = "The fair value of bonds was $130 thousand.";
        var wrongYear =
                f.answers.answer(
                        OWNER,
                        null,
                        "What was the fair value of bonds as of Jan 31, 2024?",
                        1,
                        null,
                        null);
        assertEquals("insufficient_support", wrongYear.groundingStatus());
        assertTrue(wrongYear.claims().isEmpty());
        assertFalse(wrongYear.answer().contains("$130"));
        assertEquals(4, f.contexts.size());
    }

    @Test
    void exactDigitsAndAPositiveReviewCannotOverrideTheTablesUnit() {
        var f = fixture(false, true, "Asia/Hong_Kong");
        String table = "(Dollars in thousands) | 2024 | 2023\nRevenue | $1,540 | $920";
        f.ingest("report.txt", table, null);
        f.quotation = "Revenue | $1,540 | $920";
        f.claim = "Revenue was $1,540.";
        var answer = f.answers.answer(OWNER, null, "What was the revenue in 2024?", 1, null, null);
        assertEquals("insufficient_support", answer.groundingStatus());
        assertTrue(answer.claims().isEmpty());
        assertFalse(answer.answer().contains("$1,540"));
        assertEquals(table, answer.evidence().getFirst().text());
        assertEquals(2, f.contexts.size());

        f.claim = "Revenue was $1,540 thousand.";
        var supported =
                f.answers.answer(OWNER, null, "What was the revenue in 2024?", 1, null, null);
        assertEquals("claims_model_checked", supported.groundingStatus());
        var quote = supported.claims().getFirst().citations().getFirst();
        assertEquals(f.quotation, table.substring(quote.quoteCharStart(), quote.quoteCharEnd()));
    }

    private Fixture fixture(boolean hybrid, boolean grounded, String zone) {
        return new Fixture(hybrid, grounded, zone);
    }

    private final class Fixture {
        final AtomicInteger retrievals = new AtomicInteger();
        final AtomicInteger embeddings = new AtomicInteger();
        final List<List<KnowledgeReranker.Candidate>> ranked = new ArrayList<>();
        final List<JsonNode> contexts = new ArrayList<>();
        String claim;
        String quotation;
        final MutableClock clock = new MutableClock();
        final KnowledgeDateResolver dates;
        final KnowledgeService knowledge;
        final LlmService llm = mock(LlmService.class);
        final KnowledgeAnswerService answers;

        Fixture(boolean hybrid, boolean grounded, String zone) {
            var properties = new KnowledgeProperties();
            properties.setDirectory(
                    directory
                            .resolve(zone.replace('/', '-') + (hybrid ? "-hybrid" : "-lexical"))
                            .toString());
            properties.setBusinessTimezone(zone);
            properties.setRetrievalMode(hybrid ? "hybrid" : "lexical");
            properties.setChunkChars(3000);
            properties.setChunkOverlapChars(0);
            properties.setStructuralChunkingEnabled(false);
            properties.setContextExpansionEnabled(false);
            properties.getGrounding().setEnabled(grounded);
            properties.getReranking().setEnabled(true);
            properties.getReranking().setCandidateLimit(1);
            properties.getEmbedding().setDimensions(2);
            EmbeddingProvider provider =
                    hybrid
                            ? new EmbeddingProvider() {
                                public Model model() {
                                    return new Model("controlled", "date-test", "1", 2);
                                }

                                public List<List<Double>> embed(List<String> inputs) {
                                    embeddings.incrementAndGet();
                                    return inputs.stream()
                                            .map(
                                                    text ->
                                                            List.of(
                                                                    1.0,
                                                                    text.contains("800.00")
                                                                            ? 0.5
                                                                            : 0.0))
                                            .toList();
                                }
                            }
                            : null;
            var reranker =
                    new KnowledgeReranker() {
                        public String identity() {
                            return "controlled-date-acceptance";
                        }

                        public List<Ranking> rerank(String query, List<Candidate> candidates) {
                            ranked.add(List.copyOf(candidates));
                            return candidates.stream()
                                    .map(candidate -> new Ranking(candidate.id(), 1))
                                    .toList();
                        }
                    };
            knowledge =
                    new KnowledgeService(
                            properties,
                            new FileKnowledgeStore(properties, JSON),
                            provider,
                            reranker) {
                        @Override
                        public KnowledgeModels.SearchResult searchForAnswerApplicable(
                                KnowledgeModels.Scope scope,
                                String collection,
                                String query,
                                int limit,
                                KnowledgeApplicability applicability) {
                            retrievals.incrementAndGet();
                            return super.searchForAnswerApplicable(
                                    scope, collection, query, limit, applicability);
                        }
                    };
            dates = new KnowledgeDateResolver(clock, ZoneId.of(zone));
            answers =
                    new KnowledgeAnswerService(
                            knowledge,
                            llm,
                            new UpstreamConfigResolver(new AiAssistantProperties()),
                            properties,
                            dates);
            when(llm.answerKnowledge(anyString(), anyString(), nullable(String.class), any()))
                    .thenAnswer(
                            call -> {
                                var context = JSON.readTree((String) call.getArgument(1));
                                contexts.add(context);
                                if (context.has("proposal")) {
                                    var review =
                                            JSON.createObjectNode().put("verdict", "supported");
                                    var rows = review.putArray("claims");
                                    for (var claim : context.path("proposal").path("claims")) {
                                        rows.addObject()
                                                .put("id", claim.path("id").asText())
                                                .put("verdict", "supported");
                                    }
                                    return review.toString();
                                }
                                String quote = context.path("sources").get(0).path("text").asText();
                                if (!grounded) {
                                    return quote + "[来源1]";
                                }
                                var proposal = JSON.createObjectNode().put("status", "answered");
                                proposal.putArray("claims")
                                        .addObject()
                                        .put("text", claim == null ? quote : claim)
                                        .putArray("citations")
                                        .addObject()
                                        .put("source", "来源1")
                                        .put("quote", quotation == null ? quote : quotation);
                                return proposal.toString();
                            });
        }

        KnowledgeModels.DocumentSummary ingest(String name, String text, KnowledgePolicy policy) {
            return knowledge.ingest(OWNER, null, name, text, null, policy);
        }
    }

    private static final class MutableClock extends Clock {
        volatile Instant now = Instant.parse("2025-06-30T16:00:01Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(now, zone);
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
