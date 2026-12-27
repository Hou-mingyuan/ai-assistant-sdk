package com.aiassistant.knowledge.grounding;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.knowledge.KnowledgeModels;
import com.aiassistant.knowledge.grounding.KnowledgeGroundingContract.Proposal;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

class KnowledgeGroundingContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SOURCE_TEXT = "前言🙂：报销须审批。重复：报销须审批。";
    private static final String QUOTE = "报销须审批";
    private static final String CLAIM = "报销需要审批。";
    private static final String TABLE = "| 客户 | 金额 |\n| --- | --- |\n| 客户甲 | 123.45 |";
    private static final List<KnowledgeModels.Evidence> EVIDENCE =
            List.of(evidence(SOURCE_TEXT, 37));

    @Test
    void generatedClaimIdsSurviveTheDefaultInputAndOutputFilters() throws Exception {
        var filter = new com.aiassistant.security.ContentFilter(true, true);
        var digits = java.util.UUID.fromString("f41bb120-d7cb-4483-8cd2-a13800000000");
        var safe = java.util.UUID.fromString("fe9b6485-6ae3-4f37-a48d-26337cfbd7c2");
        Proposal current;
        try (var ids = org.mockito.Mockito.mockStatic(java.util.UUID.class)) {
            ids.when(java.util.UUID::randomUUID).thenReturn(digits, safe);
            current = proposal();
        }
        String context =
                KnowledgeGroundingContract.verificationContext(
                        "核对报销", current, EVIDENCE, null, settings());
        var filtered = JSON.readTree(filter.filterInput(context).text());
        var submitted = filtered.at("/proposal/claims/0/id").asText();
        var verdict = reviewNode(current, "supported");
        ((ObjectNode) verdict.at("/claims/0")).put("id", submitted);
        var assessment =
                KnowledgeGroundingContract.parseAssessment(
                        filter.filterOutput(verdict.toString()), current, settings());
        assertEquals("supported", assessment.verdict());
        assertEquals(current.claims().getFirst().id(), submitted);
        assertEquals("[手机号已脱敏]", filter.filterInput("13800000000").text());
    }

    @Test
    void anUnusableClaimIdSourceFailsClosedRatherThanLooping() {
        var digits = java.util.UUID.fromString("f41bb120-d7cb-4483-8cd2-13800000000d");
        try (var ids = org.mockito.Mockito.mockStatic(java.util.UUID.class)) {
            ids.when(java.util.UUID::randomUUID).thenReturn(digits);
            bad(KnowledgeGroundingContractTest::proposal);
            ids.verify(java.util.UUID::randomUUID, org.mockito.Mockito.times(8));
        }
    }

    @Test
    void exactQuotesUseAbsoluteUtf16CoordinatesAndFirstOccurrence() {
        var proposal = proposal();
        var claim = proposal.claims().getFirst();
        assertEquals("answered", proposal.status());
        assertEquals(CLAIM, claim.text());
        assertTrue(claim.id().matches("[0-9a-f-]{36}-c1"));
        var citation = claim.citations().getFirst();
        assertEquals("来源1", citation.source());
        assertEquals(QUOTE, citation.quote());
        assertEquals(37 + SOURCE_TEXT.indexOf(QUOTE), citation.quoteCharStart());
        assertEquals(citation.quoteCharStart() + QUOTE.length(), citation.quoteCharEnd());
    }

    @Test
    void supplementaryCharactersRetainBothUtf16UnitsAndExactCoordinates() {
        var proposal = parse(raw("收到🙂", "来源1", "🙂"), EVIDENCE, null);
        var citation = proposal.claims().getFirst().citations().getFirst();
        assertEquals(39, citation.quoteCharStart());
        assertEquals(41, citation.quoteCharEnd());
        assertEquals("收到🙂 [来源1]", KnowledgeGroundingContract.render(proposal));
    }

    @Test
    void databaseQuotesReferToThePreservedTableString() {
        var proposal = parse(raw("金额为123.45。", "database", "123.45"), List.of(), TABLE);
        var citation = proposal.claims().getFirst().citations().getFirst();
        assertEquals(TABLE.indexOf("123.45"), citation.quoteCharStart());
        assertEquals(citation.quoteCharStart() + 6, citation.quoteCharEnd());
        assertEquals("金额为123\\.45。 [数据表]", KnowledgeGroundingContract.render(proposal));
    }

    @Test
    void proposalAndCitationListsAreImmutableSnapshots() {
        var citations = new ArrayList<>(proposal().claims().getFirst().citations());
        var claim =
                new KnowledgeModels.Claim(proposal().claims().getFirst().id(), CLAIM, citations);
        var claims = new ArrayList<>(List.of(claim));
        var snapshot = new Proposal("answered", claims);
        claims.clear();
        citations.clear();
        assertEquals(1, snapshot.claims().size());
        assertEquals(1, snapshot.claims().getFirst().citations().size());
        assertThrows(UnsupportedOperationException.class, snapshot.claims()::clear);
        assertThrows(
                UnsupportedOperationException.class,
                snapshot.claims().getFirst().citations()::clear);
    }

    @Test
    void everyProposalReceivesDifferentCallLocalClaimIds() {
        var first = proposal();
        var second = proposal();
        assertNotEquals(first.claims().getFirst().id(), second.claims().getFirst().id());
        bad(
                () ->
                        KnowledgeGroundingContract.parseAssessment(
                                review(first, "supported"), second, settings()));
    }

    @Test
    void multipleClaimsHaveOrderedIdsWithinOneProposal() {
        var input = node(CLAIM, "来源1", QUOTE);
        input.withArray("claims").add(input.withArray("claims").get(0).deepCopy());
        var proposal = parse(input.toString(), EVIDENCE, null);
        var firstId = proposal.claims().get(0).id();
        assertEquals(
                firstId.substring(0, firstId.length() - 1) + "2", proposal.claims().get(1).id());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " ", "\n"})
    void databaseCitationRequiresANonblankActualTable(String table) {
        bad(() -> parse(raw(CLAIM, "database", QUOTE), EVIDENCE, table));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "来源0",
                "来源2",
                "来源01",
                "来源51",
                "[来源1]",
                "数据表",
                "source-1",
                "private-document-id"
            })
    void modelCannotNameAnUnavailableOrForgedSource(String source) {
        assertInstanceOf(
                KnowledgeCitationMismatchException.class,
                bad(() -> parse(raw(CLAIM, source, QUOTE), EVIDENCE, TABLE)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"报销必须审批", "报销 须审批", "报销须审批！", "前言:报销须审批", "报销审批"})
    void generatedQuoteMustBeAnExactContinuousSubstring(String quote) {
        assertInstanceOf(
                KnowledgeCitationMismatchException.class,
                bad(() -> parse(raw(CLAIM, "来源1", quote), EVIDENCE, null)));
    }

    @Test
    void blankAndOversizedQuotesRemainGenericContractFailures() {
        for (var quote : List.of("", " ", "\n", "字".repeat(settings().getMaxQuoteChars() + 1))) {
            var failure = bad(() -> parse(raw(CLAIM, "来源1", quote), EVIDENCE, null));
            assertEquals(ResponseStatusException.class, failure.getClass());
        }
    }

    @Test
    void identicalQuotesAreAllowedAcrossSourcesButNotRepeatedWithinOneClaim() {
        var input = node(CLAIM, "来源1", QUOTE);
        var citations = claimNode(input).withArray("citations");
        citations.addObject().put("source", "来源2").put("quote", QUOTE);
        var evidence = List.of(evidence(SOURCE_TEXT, 37), evidence(SOURCE_TEXT, 100));
        var accepted = parse(input.toString(), evidence, null);
        assertEquals(2, accepted.claims().getFirst().citations().size());
        citations.add(citations.get(0).deepCopy());
        bad(() -> parse(input.toString(), evidence, null));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                " ",
                "第一行\n第二行",
                "\t缩进",
                "\r",
                "a\u0000b",
                "a\u007fb",
                "a\u0085b",
                "a\u2028b",
                "a\u2029b",
                "a\u202Eb",
                "有引用[来源1]",
                "有引用[ 来源2]",
                "有引用[数据表]"
            })
    void claimsRejectEmptyMultilineControlAndForgedCitationText(String claim) {
        bad(() -> parse(raw(claim, "来源1", QUOTE), EVIDENCE, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\uDB40\uDC01", "\uDB40\uDC20", "\uDB40\uDC7F"})
    void supplementaryFormatCharactersAreRejectedOnlyFromClaimText(String hidden) {
        assertEquals(Character.FORMAT, Character.getType(hidden.codePointAt(0)));
        String quoted = QUOTE + hidden;
        var evidence = List.of(evidence(quoted, 37));
        var accepted = parse(raw(CLAIM, "来源1", quoted), evidence, null);
        assertEquals(quoted, accepted.claims().getFirst().citations().getFirst().quote());
        bad(() -> parse(raw(CLAIM + hidden, "来源1", quoted), evidence, null));
    }

    @Test
    void claimAndQuoteLengthsRespectInclusiveConfiguredBounds() {
        var props = settings();
        props.setMaxClaimChars(100);
        props.setMaxQuoteChars(20);
        var evidence = List.of(evidence("q".repeat(21), 0));
        assertDoesNotThrow(
                () ->
                        KnowledgeGroundingContract.parseProposal(
                                raw("c".repeat(100), "来源1", "q".repeat(20)),
                                evidence,
                                null,
                                props));
        bad(
                () ->
                        KnowledgeGroundingContract.parseProposal(
                                raw("c".repeat(101), "来源1", "q"), evidence, null, props));
        bad(
                () ->
                        KnowledgeGroundingContract.parseProposal(
                                raw("c", "来源1", "q".repeat(21)), evidence, null, props));
    }

    @Test
    void claimAndCitationCountsRespectConfiguredBounds() {
        var props = settings();
        props.setMaxClaims(1);
        props.setMaxQuotesPerClaim(1);
        var input = node(CLAIM, "来源1", QUOTE);
        assertDoesNotThrow(
                () ->
                        KnowledgeGroundingContract.parseProposal(
                                input.toString(), EVIDENCE, null, props));
        claimNode(input).withArray("citations").addObject().put("source", "来源1").put("quote", "前言");
        bad(
                () ->
                        KnowledgeGroundingContract.parseProposal(
                                input.toString(), EVIDENCE, null, props));
        claimNode(input).withArray("citations").remove(1);
        input.withArray("claims").add(input.withArray("claims").get(0).deepCopy());
        bad(
                () ->
                        KnowledgeGroundingContract.parseProposal(
                                input.toString(), EVIDENCE, null, props));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidProposalShapes")
    void rejectsUnknownKeysMissingFieldsAndWrongTypesAtEveryLevel(
            String ignored, Consumer<ObjectNode> mutate) {
        var input = node(CLAIM, "来源1", QUOTE);
        mutate.accept(input);
        bad(() -> parse(input.toString(), EVIDENCE, null));
    }

    private static Stream<Arguments> invalidProposalShapes() {
        return Stream.of(
                shape("free answer", n -> n.put("answer", "private-secret")),
                shape("missing status", n -> n.remove("status")),
                shape("unknown status", n -> n.put("status", "ok")),
                shape("numeric status", n -> n.put("status", 1)),
                shape("claims object", n -> n.putObject("claims")),
                shape("claims null", n -> n.putNull("claims")),
                shape("answered empty", n -> n.withArray("claims").removeAll()),
                shape("no answer nonempty", n -> n.put("status", "no_answer")),
                shape("claim null", n -> n.withArray("claims").set(0, JSON.nullNode())),
                shape("claim id", n -> claimNode(n).put("id", "model-owned")),
                shape("claim answer", n -> claimNode(n).put("answer", "private-secret")),
                shape("claim text null", n -> claimNode(n).putNull("text")),
                shape("claim text array", n -> claimNode(n).putArray("text")),
                shape("missing text", n -> claimNode(n).remove("text")),
                shape("citations null", n -> claimNode(n).putNull("citations")),
                shape("citations empty", n -> claimNode(n).withArray("citations").removeAll()),
                shape(
                        "citation null",
                        n -> claimNode(n).withArray("citations").set(0, JSON.nullNode())),
                shape("citation offset", n -> citationNode(n).put("quoteCharStart", 37)),
                shape(
                        "citation unknown key",
                        n -> citationNode(n).put("documentId", "private-secret")),
                shape("citation missing quote", n -> citationNode(n).remove("quote")),
                shape("source numeric", n -> citationNode(n).put("source", 1)),
                shape("quote boolean", n -> citationNode(n).put("quote", true)));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(
            strings = {
                "",
                " ",
                "null",
                "[]",
                "42",
                "true",
                "\"private-secret\"",
                "{",
                "```json\n{}\n```",
                "preamble {}",
                "{\"status\":\"no_answer\",\"claims\":[]} {}",
                "{\"status\":\"no_answer\",\"claims\":[]} true",
                "{\"status\":\"no_answer\",\"status\":\"no_answer\",\"claims\":[]}",
                "{\"status\":\"no_answer\",\"claims\":[],\"claims\":[]}"
            })
    void parsesExactlyOneStrictJsonObjectWithoutDuplicateKeys(String raw) {
        bad(() -> parse(raw, EVIDENCE, null));
    }

    @Test
    void nestedDuplicateKeysAreRejectedEvenWhenValuesAgree() {
        bad(
                () ->
                        parse(
                                raw(CLAIM, "来源1", QUOTE)
                                        .replace(
                                                "\"text\":",
                                                "\"text\":\"private-secret\",\"text\":"),
                                EVIDENCE,
                                null));
        bad(
                () ->
                        parse(
                                raw(CLAIM, "来源1", QUOTE)
                                        .replace("\"source\":", "\"source\":\"来源1\",\"source\":"),
                                EVIDENCE,
                                null));
    }

    @Test
    void rawAndEscapedUnpairedSurrogatesAreRejected() {
        bad(() -> parse(raw(CLAIM, "来源1", QUOTE) + '\uD83D', EVIDENCE, null));
        bad(() -> parse(raw(CLAIM, "来源1", QUOTE).replace(CLAIM, "\\uD83D"), EVIDENCE, null));
        bad(() -> parse(raw(CLAIM, "来源1", QUOTE).replace(QUOTE, "\\uDE42"), EVIDENCE, null));
        bad(() -> parse(raw(CLAIM, "来源1", QUOTE), List.of(evidence("broken\uD83D", 0)), null));
        bad(() -> parse(raw(CLAIM, "来源1", QUOTE), EVIDENCE, "broken\uDE42"));
    }

    @Test
    void proposalRawBudgetCountsTheWholeEnvelopeAndWhitespace() {
        var props = settings();
        props.setMaxProposalChars(1000);
        String base = raw(CLAIM, "来源1", QUOTE);
        String exact = base + " ".repeat(1000 - base.length());
        assertDoesNotThrow(
                () -> KnowledgeGroundingContract.parseProposal(exact, EVIDENCE, null, props));
        bad(() -> KnowledgeGroundingContract.parseProposal(exact + " ", EVIDENCE, null, props));
    }

    @Test
    void invalidEvidenceRangesAndTooManySourcesFailClosed() {
        var badRange =
                new KnowledgeModels.Evidence(
                        "doc", "name", 1, "chunk", "heading", 10, 11, SOURCE_TEXT, 1);
        bad(() -> parse(raw(CLAIM, "来源1", QUOTE), List.of(badRange), null));
        bad(() -> parse(raw(CLAIM, "来源1", QUOTE), List.of(evidence(SOURCE_TEXT, -1)), null));
        bad(() -> parse(raw(CLAIM, "来源1", QUOTE), null, null));
        bad(
                () ->
                        parse(
                                raw(CLAIM, "来源1", QUOTE),
                                java.util.Collections.nCopies(51, EVIDENCE.getFirst()),
                                null));
        bad(() -> parse(raw(CLAIM, "来源1", QUOTE), java.util.Collections.singletonList(null), null));
    }

    @Test
    void maximumFiftySourcesRemainAddressable() {
        var evidence = java.util.Collections.nCopies(50, EVIDENCE.getFirst());
        var result = parse(raw(CLAIM, "来源50", QUOTE), evidence, null);
        assertEquals("来源50", result.claims().getFirst().citations().getFirst().source());
    }

    @Test
    void noAnswerIsAnEmptyProposalWhoseReviewStillHasAnExplicitVerdict() {
        var proposal = parse("{\"status\":\"no_answer\",\"claims\":[]}", EVIDENCE, null);
        assertEquals("no_answer", proposal.status());
        assertTrue(proposal.claims().isEmpty());
        assertEquals("", KnowledgeGroundingContract.render(proposal));
        for (String verdict : List.of("supported", "unsupported", "uncertain")) {
            assertEquals(
                    verdict,
                    KnowledgeGroundingContract.parseAssessment(
                                    review(proposal, verdict), proposal, settings())
                            .verdict());
        }
        bad(
                () ->
                        KnowledgeGroundingContract.parseAssessment(
                                "{\"claims\":[]}", proposal, settings()));
        bad(
                () ->
                        KnowledgeGroundingContract.parseAssessment(
                                "{\"verdict\":\"supported\"}", proposal, settings()));
    }

    @Test
    void verifierReceivesCompleteTextsAndClaimQuotesWithoutInternalMetadataOrCoordinates()
            throws Exception {
        var proposal = proposal();
        String context =
                KnowledgeGroundingContract.verificationContext(
                        "原始问题🙂", proposal, EVIDENCE, TABLE, settings());
        var parsed = JSON.readTree(context);
        assertEquals(4, parsed.size());
        assertEquals("原始问题🙂", parsed.path("question").asText());
        assertEquals(SOURCE_TEXT, parsed.path("sources").get(0).path("text").asText());
        assertEquals(2, parsed.path("sources").get(0).size());
        assertEquals("来源1", parsed.path("sources").get(0).path("citation").asText());
        assertEquals(TABLE, parsed.path("databaseResult").asText());
        var claim = parsed.path("proposal").path("claims").get(0);
        assertEquals(proposal.claims().getFirst().id(), claim.path("id").asText());
        assertEquals(CLAIM, claim.path("text").asText());
        assertEquals(2, claim.path("citations").get(0).size());
        assertEquals(QUOTE, claim.path("citations").get(0).path("quote").asText());
        for (String forbidden :
                List.of(
                        "documentId",
                        "sourceName",
                        "score",
                        "location",
                        "charStart",
                        "quoteCharStart",
                        "quoteCharEnd",
                        "private-document-id")) {
            assertFalse(context.contains(forbidden), forbidden);
        }
    }

    @Test
    void verifierOmitsAbsentDatabaseAndRetainsUncitedCurrentSources() throws Exception {
        var evidence = List.of(EVIDENCE.getFirst(), evidence("完整但未引用的上下文", 500));
        var parsed =
                JSON.readTree(
                        KnowledgeGroundingContract.verificationContext(
                                "问题", proposal(), evidence, " ", settings()));
        assertFalse(parsed.has("databaseResult"));
        assertEquals(2, parsed.path("sources").size());
        assertEquals("完整但未引用的上下文", parsed.path("sources").get(1).path("text").asText());
    }

    @Test
    void optionalOriginalTaskKeepsLegacyOverloadsByteForByteCompatible() {
        var proposal = new Proposal("no_answer", List.of());
        var props = settings();
        String table = "金额123.45";
        String tail =
                "\"sources\":[],\"databaseResult\":\"金额123.45\","
                        + "\"proposal\":{\"status\":\"no_answer\",\"claims\":[]}}";
        String five = "{\"question\":\"问题\"," + tail;
        String six = "{\"question\":\"问题\",\"asOf\":\"2026-07-03\"," + tail;
        String seven =
                "{\"question\":\"问题\",\"asOf\":\"2026-07-03\",\"effectiveYear\":2026," + tail;

        assertEquals(
                five,
                KnowledgeGroundingContract.verificationContext(
                        "问题", proposal, List.of(), table, props));
        assertEquals(
                five,
                KnowledgeGroundingContract.verificationContext(
                        "问题", proposal, List.of(), table, props, null, null, null));
        assertEquals(
                six,
                KnowledgeGroundingContract.verificationContext(
                        "问题", proposal, List.of(), table, props, "2026-07-03"));
        assertEquals(
                six,
                KnowledgeGroundingContract.verificationContext(
                        "问题", proposal, List.of(), table, props, "2026-07-03", null, null));
        assertEquals(
                seven,
                KnowledgeGroundingContract.verificationContext(
                        "问题", proposal, List.of(), table, props, "2026-07-03", 2026));
        assertEquals(
                seven,
                KnowledgeGroundingContract.verificationContext(
                        "问题", proposal, List.of(), table, props, "2026-07-03", 2026, null));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " ", "\n"})
    void absentOriginalTaskRetainsTheLegacyAbsentDatabaseContract(String table) {
        var proposal = new Proposal("no_answer", List.of());
        var props = settings();
        String expected =
                "{\"question\":\"问题\",\"sources\":[],\"proposal\":{\"status\":\"no_answer\",\"claims\":[]}}";
        assertEquals(
                expected,
                KnowledgeGroundingContract.verificationContext(
                        "问题", proposal, List.of(), table, props));
        assertEquals(
                expected,
                KnowledgeGroundingContract.verificationContext(
                        "问题", proposal, List.of(), table, props, null));
        assertEquals(
                expected,
                KnowledgeGroundingContract.verificationContext(
                        "问题", proposal, List.of(), table, props, null, null));
        assertEquals(
                expected,
                KnowledgeGroundingContract.verificationContext(
                        "问题", proposal, List.of(), table, props, null, null, null));
    }

    @Test
    void verifierRetainsOriginalMixedTaskPurposeBesideIndependentCurrentQuestions()
            throws Exception {
        String question = "数据库问题：本月报销金额\n知识库问题：正式员工去上海出差餐补限额";
        String originalTask = "  核对试用期员工报销与制度差异，给出三项操作建议。\n保留表格及\"来源\"🙂  ";
        var parsed =
                JSON.readTree(
                        KnowledgeGroundingContract.verificationContext(
                                question,
                                proposal(),
                                EVIDENCE,
                                TABLE,
                                settings(),
                                "2026-07-03",
                                2026,
                                originalTask));

        assertEquals(7, parsed.size());
        assertEquals(question, parsed.path("question").asText());
        assertEquals(originalTask, parsed.path("originalTask").asText());
        assertEquals(TABLE, parsed.path("databaseResult").asText());
        assertEquals(SOURCE_TEXT, parsed.path("sources").get(0).path("text").asText());
        assertEquals("2026-07-03", parsed.path("asOf").asText());
        assertEquals(2026, parsed.path("effectiveYear").asInt());
    }

    @Test
    void optionalOriginalTaskAcceptsTheExactUtf16BoundaryWithoutTrimmingOrTruncation()
            throws Exception {
        assertDoesNotThrow(() -> KnowledgeGroundingContract.validateOriginalTask(null));
        var proposal = proposal();
        for (String originalTask :
                List.of("目的🙂", "A".repeat(4000), "🙂".repeat(2000), "A".repeat(3998) + "🙂")) {
            assertDoesNotThrow(() -> KnowledgeGroundingContract.validateOriginalTask(originalTask));
            var parsed =
                    JSON.readTree(
                            KnowledgeGroundingContract.verificationContext(
                                    "问题",
                                    proposal,
                                    EVIDENCE,
                                    TABLE,
                                    settings(),
                                    null,
                                    null,
                                    originalTask));
            assertEquals(originalTask, parsed.path("originalTask").asText());
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidOriginalTasks")
    void originalTaskValidationRejectsBlankMalformedUnicodeAndOversizeWithoutExposingContent(
            String ignored, String originalTask) {
        var validation = bad(() -> KnowledgeGroundingContract.validateOriginalTask(originalTask));
        var context =
                bad(
                        () ->
                                KnowledgeGroundingContract.verificationContext(
                                        "问题",
                                        proposal(),
                                        EVIDENCE,
                                        TABLE,
                                        settings(),
                                        null,
                                        null,
                                        originalTask));
        for (var failure : List.of(validation, context)) {
            assertEquals("Invalid knowledge grounding response", failure.getReason());
            assertFalse(failure.toString().contains("private-task"));
        }
    }

    private static Stream<Arguments> invalidOriginalTasks() {
        return Stream.of(
                Arguments.of("empty", ""),
                Arguments.of("spaces", " "),
                Arguments.of("line whitespace", "\n\t"),
                Arguments.of("ideographic whitespace", "\u3000"),
                Arguments.of("unpaired high surrogate", "private-task\uD83D"),
                Arguments.of("unpaired low surrogate", "private-task\uDE42"),
                Arguments.of("high surrogate before ascii", "private-task\uD83Dx"),
                Arguments.of("4001 utf16 units", "A".repeat(4001)),
                Arguments.of("supplementary character beyond boundary", "A".repeat(3999) + "🙂"),
                Arguments.of("oversize private task", "private-task".repeat(400)));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " ", "\n"})
    void originalTaskRequiresANonblankActualDatabaseResult(String table) {
        bad(
                () ->
                        KnowledgeGroundingContract.verificationContext(
                                "问题",
                                proposal(),
                                EVIDENCE,
                                table,
                                settings(),
                                null,
                                null,
                                "给出三项建议"));
    }

    @Test
    void originalTaskEscapingCountsTowardTheExactCompleteSerializedBudget() throws Exception {
        var proposal = proposal();
        var props = settings();
        String originalTask = "private-task\n\"\\".repeat(200);
        String complete =
                KnowledgeGroundingContract.verificationContext(
                        "问题", proposal, EVIDENCE, TABLE, props, null, null, originalTask);
        assertTrue(complete.length() > 2000);
        assertTrue(complete.length() > originalTask.length());
        assertEquals(originalTask, JSON.readTree(complete).path("originalTask").asText());
        props.setMaxVerifierContextChars(complete.length());
        assertEquals(
                complete,
                KnowledgeGroundingContract.verificationContext(
                        "问题", proposal, EVIDENCE, TABLE, props, null, null, originalTask));
        props.setMaxVerifierContextChars(complete.length() - 1);
        assertDoesNotThrow(
                () ->
                        KnowledgeGroundingContract.verificationContext(
                                "问题", proposal, EVIDENCE, TABLE, props));
        var failure =
                assertThrows(
                        ResponseStatusException.class,
                        () ->
                                KnowledgeGroundingContract.verificationContext(
                                        "问题",
                                        proposal,
                                        EVIDENCE,
                                        TABLE,
                                        props,
                                        null,
                                        null,
                                        originalTask));
        assertEquals(413, failure.getStatusCode().value());
        assertNull(failure.getCause());
        assertFalse(failure.toString().contains("private-task"));
    }

    @Test
    void fullSerializedVerifierBudgetIncludesEscapingEnvelopeAndIdsWithoutTruncation()
            throws Exception {
        String text = SOURCE_TEXT + "\n\"\\".repeat(700);
        var evidence = List.of(evidence(text, 0));
        var proposal = parse(raw(CLAIM, "来源1", QUOTE), evidence, TABLE);
        var props = settings();
        String complete =
                KnowledgeGroundingContract.verificationContext(
                        "问题", proposal, evidence, TABLE, props);
        assertTrue(complete.length() > text.length());
        props.setMaxVerifierContextChars(complete.length());
        assertEquals(
                complete,
                KnowledgeGroundingContract.verificationContext(
                        "问题", proposal, evidence, TABLE, props));
        assertEquals(text, JSON.readTree(complete).path("sources").get(0).path("text").asText());
        props.setMaxVerifierContextChars(complete.length() - 1);
        var failure =
                assertThrows(
                        ResponseStatusException.class,
                        () ->
                                KnowledgeGroundingContract.verificationContext(
                                        "问题", proposal, evidence, TABLE, props));
        assertEquals(413, failure.getStatusCode().value());
        assertNull(failure.getCause());
        assertFalse(failure.toString().contains(QUOTE));
    }

    @Test
    void oneLargeCompleteSourceCannotBeSilentlyDroppedFromVerifierContext() {
        var evidence = List.of(evidence(SOURCE_TEXT + "private-source-".repeat(4000), 0));
        var proposal = parse(raw(CLAIM, "来源1", QUOTE), evidence, null);
        var failure =
                assertThrows(
                        ResponseStatusException.class,
                        () ->
                                KnowledgeGroundingContract.verificationContext(
                                        "问题", proposal, evidence, null, settings()));
        assertEquals(413, failure.getStatusCode().value());
        assertFalse(failure.toString().contains("private-source"));
    }

    @Test
    void verifierRejectsStaleCoordinatesOrSourceContentsBeforeReview() {
        var proposal = proposal();
        var original = proposal.claims().getFirst();
        var quote = original.citations().getFirst();
        var changed =
                new KnowledgeModels.ClaimCitation(
                        quote.source(),
                        quote.quote(),
                        quote.quoteCharStart() + 1,
                        quote.quoteCharEnd() + 1);
        var stale =
                new Proposal(
                        "answered",
                        List.of(
                                new KnowledgeModels.Claim(
                                        original.id(), original.text(), List.of(changed))));
        bad(
                () ->
                        KnowledgeGroundingContract.verificationContext(
                                "问题", stale, EVIDENCE, null, settings()));
        for (var sources :
                List.of(List.<KnowledgeModels.Evidence>of(), List.of(evidence("证据已变化", 37)))) {
            var failure =
                    bad(
                            () ->
                                    KnowledgeGroundingContract.verificationContext(
                                            "问题", proposal, sources, null, settings()));
            assertEquals(ResponseStatusException.class, failure.getClass());
        }
        bad(
                () ->
                        KnowledgeGroundingContract.verificationContext(
                                "问题",
                                proposal,
                                List.of(evidence(SOURCE_TEXT, 38)),
                                null,
                                settings()));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " ", "broken\uD83D"})
    void verifierRequiresAValidOriginalQuestion(String question) {
        bad(
                () ->
                        KnowledgeGroundingContract.verificationContext(
                                question, proposal(), EVIDENCE, null, settings()));
    }

    @Test
    void reviewAcceptsCompleteMappingInAnyOrder() {
        var input = node(CLAIM, "来源1", QUOTE);
        input.withArray("claims").add(input.withArray("claims").get(0).deepCopy());
        var proposal = parse(input.toString(), EVIDENCE, null);
        var review = reviewNode(proposal, "supported");
        var first = review.withArray("claims").remove(0);
        review.withArray("claims").add(first);
        assertEquals(
                "supported",
                KnowledgeGroundingContract.parseAssessment(review.toString(), proposal, settings())
                        .verdict());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidReviews")
    void reviewRejectsIncompleteForgedOrMalformedMappings(
            String ignored, Consumer<ObjectNode> mutate) {
        var proposal = proposal();
        var review = reviewNode(proposal, "supported");
        mutate.accept(review);
        bad(
                () ->
                        KnowledgeGroundingContract.parseAssessment(
                                review.toString(), proposal, settings()));
    }

    private static Stream<Arguments> invalidReviews() {
        return Stream.of(
                shape("unknown root key", n -> n.put("reason", "private-secret")),
                shape("missing verdict", n -> n.remove("verdict")),
                shape("invalid verdict", n -> n.put("verdict", "correct")),
                shape("upper case verdict", n -> n.put("verdict", "SUPPORTED")),
                shape("claims null", n -> n.putNull("claims")),
                shape("claims empty", n -> n.withArray("claims").removeAll()),
                shape(
                        "duplicate claim",
                        n -> n.withArray("claims").add(n.withArray("claims").get(0).deepCopy())),
                shape(
                        "unknown id",
                        n -> claimNode(n).put("id", "00000000-0000-0000-0000-000000000000-c1")),
                shape("claim id number", n -> claimNode(n).put("id", 1)),
                shape("claim id missing", n -> claimNode(n).remove("id")),
                shape("claim verdict missing", n -> claimNode(n).remove("verdict")),
                shape("claim unknown key", n -> claimNode(n).put("text", "private-secret")),
                shape("claim verdict unknown", n -> claimNode(n).put("verdict", "yes")),
                shape("claim unsupported", n -> claimNode(n).put("verdict", "unsupported")),
                shape("claim uncertain", n -> claimNode(n).put("verdict", "uncertain")));
    }

    @Test
    void duplicateIdsCannotHideAMissingClaimInAnEqualSizedReview() {
        var input = node(CLAIM, "来源1", QUOTE);
        input.withArray("claims").add(input.withArray("claims").get(0).deepCopy());
        var proposal = parse(input.toString(), EVIDENCE, null);
        var review = reviewNode(proposal, "supported");
        review.withArray("claims").set(1, review.withArray("claims").get(0).deepCopy());
        bad(
                () ->
                        KnowledgeGroundingContract.parseAssessment(
                                review.toString(), proposal, settings()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"unsupported", "uncertain"})
    void negativeOrUncertainTopVerdictsMayContainAnyCompleteLegalClaimVerdict(String verdict) {
        var proposal = proposal();
        for (String claimVerdict : List.of("supported", "unsupported", "uncertain")) {
            var review = reviewNode(proposal, verdict);
            claimNode(review).put("verdict", claimVerdict);
            assertEquals(
                    verdict,
                    KnowledgeGroundingContract.parseAssessment(
                                    review.toString(), proposal, settings())
                            .verdict());
        }
    }

    @Test
    void reviewRequiresStrictJsonAndCountsItsWholeCharacterBudget() {
        var proposal = proposal();
        String base = review(proposal, "supported");
        bad(() -> KnowledgeGroundingContract.parseAssessment(base + " {}", proposal, settings()));
        bad(
                () ->
                        KnowledgeGroundingContract.parseAssessment(
                                base.replace(
                                        "\"verdict\":", "\"verdict\":\"supported\",\"verdict\":"),
                                proposal,
                                settings()));
        bad(
                () ->
                        KnowledgeGroundingContract.parseAssessment(
                                base.replace("\"id\":", "\"id\":\"private-secret\",\"id\":"),
                                proposal,
                                settings()));
        var props = settings();
        props.setMaxReviewChars(1000);
        String exact = base + " ".repeat(1000 - base.length());
        assertDoesNotThrow(
                () -> KnowledgeGroundingContract.parseAssessment(exact, proposal, props));
        bad(() -> KnowledgeGroundingContract.parseAssessment(exact + " ", proposal, props));
    }

    @Test
    void renderShowsLinksHtmlEntitiesAndMarkupAsVisibleText() {
        String text =
                "# **粗体** [标签](https://x.invalid) ![图](data:secret) <img src=x> &lt; `code` - 1. + ~ _ | { } \\";
        var proposal = parse(raw(text, "来源1", QUOTE), EVIDENCE, null);
        assertEquals(
                "\\# \\*\\*粗体\\*\\* \\[标签\\]\\(https\\:\\/\\/x\\.invalid\\) \\!\\[图\\]\\(data\\:secret\\) &lt;img src\\=x&gt; &amp;lt\\; \\`code\\` \\- 1\\. \\+ \\~ \\_ \\| \\{ \\} \\\\ [来源1]",
                KnowledgeGroundingContract.render(proposal));
    }

    @Test
    void renderUsesOrdinaryParagraphsAndDeduplicatesControlledSourceMarkers() {
        var input = node("    " + CLAIM + "   ", "来源1", QUOTE);
        claimNode(input).withArray("citations").addObject().put("source", "来源1").put("quote", "前言");
        claimNode(input)
                .withArray("citations")
                .addObject()
                .put("source", "database")
                .put("quote", "123.45");
        input.withArray("claims").add(node("第二条", "来源1", QUOTE).withArray("claims").get(0));
        var proposal = parse(input.toString(), EVIDENCE, TABLE);
        assertEquals(
                CLAIM + " [来源1] [数据表]\n\n第二条 [来源1]", KnowledgeGroundingContract.render(proposal));
        assertTrue(proposal.claims().getFirst().text().startsWith("    "));
        assertFalse(KnowledgeGroundingContract.render(proposal).contains(QUOTE));
    }

    @Test
    void modelContractFailuresAreSanitizedWithoutRawContentOrCauses() {
        String secret = "private-secret https://credential.invalid/token";
        var failure = bad(() -> parse(raw(secret, "来源1", secret), EVIDENCE, null));
        assertFalse(failure.toString().contains(secret));
        assertEquals("Invalid knowledge grounding response", failure.getReason());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "proposal",
                "context",
                "originalTask",
                "originalTaskContext",
                "assessment",
                "render"
            })
    void publicOperationsPreserveCancellationAndTheInterruptFlag(String operation) {
        var proposal = proposal();
        String raw = review(proposal, "supported");
        Thread.currentThread().interrupt();
        try {
            assertThrows(
                    CancellationException.class,
                    () -> {
                        switch (operation) {
                            case "proposal" ->
                                    KnowledgeGroundingContract.parseProposal(
                                            raw(CLAIM, "来源1", QUOTE), EVIDENCE, null, settings());
                            case "context" ->
                                    KnowledgeGroundingContract.verificationContext(
                                            "问题", proposal, EVIDENCE, null, settings());
                            case "originalTask" ->
                                    KnowledgeGroundingContract.validateOriginalTask("给出三项建议");
                            case "originalTaskContext" ->
                                    KnowledgeGroundingContract.verificationContext(
                                            "问题",
                                            proposal,
                                            EVIDENCE,
                                            TABLE,
                                            settings(),
                                            null,
                                            null,
                                            "给出三项建议");
                            case "assessment" ->
                                    KnowledgeGroundingContract.parseAssessment(
                                            raw, proposal, settings());
                            case "render" -> KnowledgeGroundingContract.render(proposal);
                            default -> fail("unexpected operation");
                        }
                    });
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void supplementaryCharacterScanDoesNotSkipCancellationCheckpointsAfterOddAsciiPrefix()
            throws Exception {
        var scanner =
                KnowledgeGroundingContract.class.getDeclaredMethod("wellFormed", String.class);
        scanner.setAccessible(true);
        var checks = new AtomicInteger();
        var failure = new AtomicReference<Throwable>();
        Thread worker =
                new Thread(
                        () -> {
                            try {
                                scanner.invoke(null, "A" + "🙂".repeat(1024));
                            } catch (InvocationTargetException caught) {
                                failure.set(caught.getCause());
                            } catch (Throwable caught) {
                                failure.set(caught);
                            }
                        }) {
                    @Override
                    public boolean isInterrupted() {
                        return checks.incrementAndGet() >= 2;
                    }
                };
        worker.start();
        worker.join(2000);
        assertFalse(worker.isAlive());
        assertInstanceOf(CancellationException.class, failure.get());
        assertEquals(2, checks.get());
    }

    @Test
    void missingOrInvalidHostSettingsRemainConfigurationFailures() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        KnowledgeGroundingContract.parseProposal(
                                raw(CLAIM, "来源1", QUOTE), EVIDENCE, null, null));
        var props = settings();
        props.setMaxClaims(0);
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        KnowledgeGroundingContract.parseProposal(
                                raw(CLAIM, "来源1", QUOTE), EVIDENCE, null, props));
    }

    private static GroundingProperties settings() {
        return new GroundingProperties();
    }

    private static Proposal proposal() {
        return parse(raw(CLAIM, "来源1", QUOTE), EVIDENCE, null);
    }

    private static Proposal parse(
            String raw, List<KnowledgeModels.Evidence> evidence, String table) {
        return KnowledgeGroundingContract.parseProposal(raw, evidence, table, settings());
    }

    private static KnowledgeModels.Evidence evidence(String text, int start) {
        return new KnowledgeModels.Evidence(
                "private-document-id",
                "private-source-name",
                1,
                "private-chunk-id",
                "private-heading",
                start,
                start + text.length(),
                text,
                0.75);
    }

    private static String raw(String text, String source, String quote) {
        return node(text, source, quote).toString();
    }

    private static ObjectNode node(String text, String source, String quote) {
        var root = JSON.createObjectNode().put("status", "answered");
        root.putArray("claims")
                .addObject()
                .put("text", text)
                .putArray("citations")
                .addObject()
                .put("source", source)
                .put("quote", quote);
        return root;
    }

    private static ObjectNode claimNode(ObjectNode root) {
        return (ObjectNode) root.withArray("claims").get(0);
    }

    private static ObjectNode citationNode(ObjectNode root) {
        return (ObjectNode) claimNode(root).withArray("citations").get(0);
    }

    private static ObjectNode reviewNode(Proposal proposal, String verdict) {
        var root = JSON.createObjectNode().put("verdict", verdict);
        var claims = root.putArray("claims");
        for (var claim : proposal.claims()) {
            claims.addObject().put("id", claim.id()).put("verdict", verdict);
        }
        return root;
    }

    private static String review(Proposal proposal, String verdict) {
        return reviewNode(proposal, verdict).toString();
    }

    private static Arguments shape(String name, Consumer<ObjectNode> mutate) {
        return Arguments.of(name, mutate);
    }

    private static ResponseStatusException bad(Runnable operation) {
        var failure = assertThrows(ResponseStatusException.class, operation::run);
        assertEquals(502, failure.getStatusCode().value());
        assertNull(failure.getCause());
        return failure;
    }
}
