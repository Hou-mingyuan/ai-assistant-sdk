package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.service.ParsedDocument;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class KnowledgeContextSelectorTest {
    private static final String PROFILE = "structural-v1:100:10:256";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void expandsAHitIntoOtherStoredChildrenOfTheSameParent() {
        var document = plain("政策条件".repeat(70));
        var anchor = hit(document, 0, 8);
        var expanded = expand(document, 10, anchor);
        assertTrue(expanded.evidence().size() > 1);
        assertEquals(document.chunks().size(), expanded.evidence().size());
        assertEquals(anchor, expanded.evidence().getFirst());
    }

    @Test
    void limitOnePreservesOnlyTheFirstRankedAnchor() {
        var document = plain("政策条件".repeat(70));
        var first = hit(document, 0, 8);
        assertEquals(List.of(first), expand(document, 1, first, hit(document, 1, 7)).evidence());
    }

    @Test
    void firstPassInterleavesAnchorsAndContextInsteadOfFillingEverySlotWithHits() {
        var first = plain("甲方约定".repeat(70));
        var second = plain("乙方约定".repeat(70));
        var anchorA = hit(first, 1, 8);
        var anchorB = hit(second, 1, 7);
        var expanded =
                KnowledgeContextSelector.expand(
                        search(anchorA, anchorB), List.of(first, second), 4);
        assertEquals(
                List.of(first.id(), first.id(), second.id(), second.id()),
                expanded.evidence().stream().map(KnowledgeModels.Evidence::documentId).toList());
        assertEquals(anchorA, expanded.evidence().get(0));
        assertEquals(anchorB, expanded.evidence().get(2));
    }

    @Test
    void additionalPassesGiveEachAnchorAnotherContextTurn() {
        var first = plain("甲方约定".repeat(85));
        var second = plain("乙方约定".repeat(85));
        var expanded =
                KnowledgeContextSelector.expand(
                        search(hit(first, 1, 8), hit(second, 1, 7)), List.of(first, second), 6);
        assertEquals(6, expanded.evidence().size());
        assertEquals(first.id(), expanded.evidence().get(4).documentId());
        assertEquals(second.id(), expanded.evidence().get(5).documentId());
    }

    @Test
    void actualRankedAnchorsRetainTheirOriginalScores() {
        var first = plain("甲方约定".repeat(70));
        var second = plain("乙方约定".repeat(70));
        var expanded =
                KnowledgeContextSelector.expand(
                        search(hit(first, 0, 8.5), hit(second, 0, 7.25)),
                        List.of(first, second),
                        4);
        assertEquals(8.5, expanded.evidence().get(0).score());
        assertEquals(7.25, expanded.evidence().get(2).score());
    }

    @Test
    void everyAddedContextChildHasZeroScore() {
        var document = plain("政策条件".repeat(70));
        var anchor = hit(document, 1, 8);
        var expanded = expand(document, 10, anchor);
        assertTrue(expanded.evidence().size() > 1);
        for (var evidence : expanded.evidence()) {
            if (!evidence.chunkId().equals(anchor.chunkId())) assertEquals(0, evidence.score());
        }
    }

    @Test
    void addedEvidenceKeepsExactChildTextOffsetsHeadingAndDerivedLocation() {
        var document = pdf("第一页🙂条件".repeat(40), "第二页金额700".repeat(35));
        var expanded = expand(document, 20, hit(document, 1, 8));
        assertTrue(expanded.evidence().size() > 1);
        for (var evidence : expanded.evidence()) {
            var child =
                    document.chunks().stream()
                            .filter(chunk -> chunk.id().equals(evidence.chunkId()))
                            .findFirst()
                            .orElseThrow();
            assertEquals(child.text(), evidence.text());
            assertEquals(child.heading(), evidence.heading());
            assertEquals(child.charStart(), evidence.charStart());
            assertEquals(child.charEnd(), evidence.charEnd());
            assertEquals(
                    document.structure()
                            .normalizedText()
                            .substring(evidence.charStart(), evidence.charEnd()),
                    evidence.text());
            assertEquals(
                    KnowledgeSourceStructure.location(document, child.charStart(), child.charEnd()),
                    evidence.location());
        }
    }

    @Test
    void expansionDoesNotCrossWorkbookSheets() {
        var document = workbook();
        int anchorIndex = firstRowChild(document, 0, 2);
        var expanded = expand(document, 50, hit(document, anchorIndex, 8));
        assertTrue(expanded.evidence().size() > 1);
        assertTrue(
                expanded.evidence().stream()
                        .flatMap(evidence -> evidence.location().spans().stream())
                        .allMatch(span -> Integer.valueOf(0).equals(span.sheetIndex())));
    }

    @Test
    void adjacentRowParentsWithinTheSameSheetCanSupplyContext() {
        var document = workbook();
        var expanded = expand(document, 50, hit(document, firstRowChild(document, 0, 1), 8));
        assertTrue(
                expanded.evidence().stream()
                        .flatMap(evidence -> evidence.location().spans().stream())
                        .anyMatch(
                                span ->
                                        Integer.valueOf(0).equals(span.sheetIndex())
                                                && Integer.valueOf(2).equals(span.rowStart())));
    }

    @Test
    void adjacentPhysicalPdfPagesCanSupplyIndependentEvidence() {
        var document = pdf("first page condition\n", "second page amount 700\n");
        var expanded = expand(document, 6, hit(document, 0, 8));
        Set<Integer> pages = new HashSet<>();
        for (var evidence : expanded.evidence())
            for (var span : evidence.location().spans()) pages.add(span.physicalPage());
        assertEquals(Set.of(1, 2), pages);
        assertTrue(expanded.evidence().stream().noneMatch(e -> e.location().spans().size() > 1));
    }

    @Test
    void expansionVisitsAtMostOneParentOnEitherSide() {
        var document =
                pdf(
                        "page-one ".repeat(35),
                        "page-two ".repeat(35),
                        "page-333 ".repeat(35),
                        "page-444 ".repeat(35),
                        "page-five".repeat(35));
        var anchor = hit(document, firstPageChild(document, 3), 8);
        var expanded = expand(document, 50, anchor);
        Set<Integer> pages = new HashSet<>();
        for (var evidence : expanded.evidence())
            for (var span : evidence.location().spans()) pages.add(span.physicalPage());
        assertEquals(Set.of(2, 3, 4), pages);
    }

    @Test
    void eachAdjacentParentContributesAtMostTwoChildren() {
        var document =
                pdf("first-page".repeat(35), "middlepage".repeat(35), "last--page".repeat(35));
        var expanded = expand(document, 50, hit(document, firstPageChild(document, 2), 8));
        assertEquals(2, countPage(expanded, 1));
        assertEquals(2, countPage(expanded, 3));
        assertTrue(countPage(expanded, 2) > 2);
    }

    @Test
    void distinctExplicitMarkdownSectionsAreNotBorrowedAsNeighbors() {
        var document = plain("# 第一节\n明确条件\n\n# 第二节\n另一规定\n");
        var expanded = expand(document, 20, hit(document, 0, 8));
        assertEquals(1, expanded.evidence().size());
        assertFalse(expanded.evidence().getFirst().text().contains("另一规定"));
    }

    @Test
    void unknownProfilesKeepAtomicEvidenceAndExplainTheBoundary() {
        var original = plain("政策条件".repeat(70));
        var structure =
                KnowledgeSourceStructure.from(
                        parsed(original.structure()), "structural-v999:100:10:256");
        var document = copy(original, original.chunks(), structure, original.version());
        var anchor = hit(document, 0, 8);
        var expanded = expand(document, 10, anchor);
        assertEquals(List.of(anchor), expanded.evidence());
        assertTrue(expanded.limitations().stream().anyMatch(s -> s.contains("unsupported")));
    }

    @Test
    void legacyRecordsWithoutStructureRemainAtomicAndDoNotInventLocations() {
        var original = plain("政策条件".repeat(70));
        var document = copy(original, original.chunks(), null, original.version());
        var anchor = hit(document, 0, 8);
        var expanded = expand(document, 10, anchor);
        assertEquals(List.of(anchor), expanded.evidence());
        assertNull(expanded.evidence().getFirst().location());
        assertTrue(expanded.limitations().stream().anyMatch(s -> s.contains("Legacy")));
    }

    @Test
    void fixedWindowRecordsDoNotBecomeStructuralMerelyBecauseTheyHaveCoordinates() {
        var original = plain("政策条件".repeat(70));
        var structure =
                KnowledgeSourceStructure.from(
                        parsed(original.structure()), "fixed-window-v1:100:10:256");
        var document = copy(original, original.chunks(), structure, original.version());
        var anchor = hit(document, 0, 8);
        assertEquals(List.of(anchor), expand(document, 10, anchor).evidence());
    }

    @Test
    void storedChildrenMustMatchTheWholeDeclaredPlanBeforeAnyExpansion() {
        var original = plain("政策条件".repeat(70));
        List<KnowledgeModels.Chunk> children = new ArrayList<>(original.chunks());
        var last = children.getLast();
        children.set(
                children.size() - 1,
                new KnowledgeModels.Chunk(
                        last.id(),
                        last.ordinal(),
                        "changed heading",
                        last.charStart(),
                        last.charEnd(),
                        last.text()));
        var document = copy(original, children, original.structure(), original.version());
        var anchor = hit(document, 0, 8);
        var expanded = expand(document, 10, anchor);
        assertEquals(List.of(anchor), expanded.evidence());
        assertTrue(
                expanded.limitations().stream()
                        .anyMatch(s -> s.contains("declared chunking plan")));
    }

    @Test
    void duplicateAnchorsAndSharedExpansionChildrenAreEmittedOnce() {
        var document = plain("政策条件".repeat(70));
        var anchor = hit(document, 0, 8);
        var expanded = expand(document, 50, anchor, anchor, hit(document, 1, 7));
        assertEquals(document.chunks().size(), expanded.evidence().size());
        assertEquals(
                expanded.evidence().size(),
                expanded.evidence().stream()
                        .map(KnowledgeModels.Evidence::chunkId)
                        .distinct()
                        .count());
    }

    @Test
    void aLaterRankedChildIsNotDemotedToZeroScoreByEarlierExpansion() {
        var document = plain("政策条件".repeat(70));
        var laterAnchor = hit(document, 1, 7.25);
        var expanded = expand(document, 50, hit(document, 0, 8), laterAnchor);
        assertEquals(
                laterAnchor,
                expanded.evidence().stream()
                        .filter(e -> e.chunkId().equals(laterAnchor.chunkId()))
                        .findFirst()
                        .orElseThrow());
    }

    @Test
    void sameChildNamesInDifferentDocumentsDoNotCollide() {
        var first = plain("甲方约定".repeat(70));
        var second = plain("乙方约定".repeat(70));
        var a = hit(first, 0, 8);
        var b = hit(second, 0, 7);
        assertEquals(a.chunkId(), b.chunkId());
        var expanded = KnowledgeContextSelector.expand(search(a, b), List.of(first, second), 50);
        assertEquals(first.chunks().size() + second.chunks().size(), expanded.evidence().size());
    }

    @Test
    void expansionPreservesQueryRetrievalModeAndExistingLimitations() {
        var document = plain("政策条件".repeat(70));
        var anchors =
                new KnowledgeModels.SearchResult(
                        "hybrid", "原问题", List.of(hit(document, 0, 8)), List.of("unverified"));
        var expanded = KnowledgeContextSelector.expand(anchors, List.of(document), 10);
        assertEquals("hybrid", expanded.retrievalMode());
        assertEquals("原问题", expanded.query());
        assertTrue(expanded.limitations().contains("unverified"));
        assertTrue(expanded.limitations().stream().noneMatch(s -> s.equals("verified")));
    }

    @Test
    void zeroAndNegativeFinalLimitsDoNotExceedTheCallersBudget() {
        var document = plain("政策条件".repeat(70));
        var anchor = hit(document, 0, 8);
        assertTrue(expand(document, 0, anchor).evidence().isEmpty());
        assertTrue(expand(document, -1, anchor).evidence().isEmpty());
    }

    @Test
    void finalSourceCountCannotExceedFifty() {
        List<KnowledgeModels.Document> documents = new ArrayList<>();
        List<KnowledgeModels.Evidence> anchors = new ArrayList<>();
        for (int index = 0; index < 55; index++) {
            var document = plain("single short paragraph " + index);
            documents.add(document);
            anchors.add(hit(document, 0, 100 - index));
        }
        var expanded =
                KnowledgeContextSelector.expand(
                        new KnowledgeModels.SearchResult("lexical", "query", anchors, List.of()),
                        documents,
                        1000);
        assertEquals(50, expanded.evidence().size());
        assertTrue(expanded.limitations().stream().anyMatch(s -> s.contains("source bound")));
    }

    @Test
    void aMissingCurrentDocumentCannotSupplyEvenAnAtomicAnchor() {
        var document = plain("政策条件".repeat(70));
        assertThrows(
                IllegalArgumentException.class,
                () -> KnowledgeContextSelector.expand(search(hit(document, 0, 8)), List.of(), 10));
    }

    @Test
    void aStaleDocumentVersionCannotBeExpanded() {
        var document = plain("政策条件".repeat(70));
        var current = copy(document, document.chunks(), document.structure(), 2);
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        KnowledgeContextSelector.expand(
                                search(hit(document, 0, 8)), List.of(current), 10));
    }

    @Test
    void anAlteredLocatorCannotSurviveThePureSelectionBoundary() {
        var document = pdf("physical page source\n");
        var anchor = hit(document, 0, 8);
        var altered =
                new KnowledgeModels.Evidence(
                        anchor.documentId(),
                        anchor.sourceName(),
                        anchor.version(),
                        anchor.chunkId(),
                        anchor.heading(),
                        anchor.charStart(),
                        anchor.charEnd(),
                        anchor.text(),
                        anchor.score(),
                        new KnowledgeSourceStructure.Location(List.of(), false));
        assertThrows(IllegalArgumentException.class, () -> expand(document, 10, altered));
    }

    @Test
    void omittingParentChildrenIsExplicitRatherThanClaimingCompleteContext() {
        var document = plain("政策条件".repeat(70));
        var expanded = expand(document, 1, hit(document, 0, 8));
        assertTrue(
                expanded.limitations().stream()
                        .anyMatch(s -> s.contains("Parent context is incomplete")));
    }

    @Test
    void aFullySelectedSingleParentDoesNotGetAnIncompleteParentNotice() {
        var document = plain("政策条件".repeat(70));
        var expanded = expand(document, 50, hit(document, 0, 8));
        assertEquals(document.chunks().size(), expanded.evidence().size());
        assertTrue(
                expanded.limitations().stream()
                        .noneMatch(s -> s.contains("Parent context is incomplete")));
    }

    @Test
    void contextDoesNotLabelAnyWorksheetRowAsAnAuthoritativeHeader() {
        var document = workbook();
        var expanded = expand(document, 20, hit(document, firstRowChild(document, 0, 1), 8));
        var context = MAPPER.createObjectNode().put("question", "有什么依据");
        var selected = KnowledgeContextSelector.select(MAPPER, context, expanded, 20, 100000);
        assertFalse(selected.evidence().isEmpty());
        for (var source : context.withArray("sources")) {
            assertFalse(source.has("header"));
            assertFalse(source.has("authoritativeHeader"));
            var child =
                    document.chunks().stream()
                            .filter(chunk -> chunk.id().equals(source.path("chunkId").asText()))
                            .findFirst()
                            .orElseThrow();
            assertEquals(child.text(), source.path("text").asText());
        }
    }

    @Test
    void aSourceFitsWhenItsCompleteSerializedContextExactlyMatchesTheBudget() {
        var evidence = raw("quoted \"amount\"\n700\\value", "source.txt");
        var expected = MAPPER.createObjectNode().put("question", "q");
        expected.putArray("sources").add(KnowledgeSourceFormatter.modelSource(MAPPER, evidence, 1));
        var context = MAPPER.createObjectNode().put("question", "q");
        var selected =
                KnowledgeContextSelector.select(
                        MAPPER, context, search(evidence), 1, expected.toString().length());
        assertEquals(List.of(evidence), selected.evidence());
        assertEquals(expected, context);
    }

    @Test
    void oneCharacterBelowTheSerializedBudgetRejectsTheWholeSourceWithoutTrimmingIt() {
        var evidence = raw("quoted \"amount\"\n700\\value", "source.txt");
        var expected = MAPPER.createObjectNode().put("question", "q");
        expected.putArray("sources").add(KnowledgeSourceFormatter.modelSource(MAPPER, evidence, 1));
        var context = MAPPER.createObjectNode().put("question", "q");
        var selected =
                KnowledgeContextSelector.select(
                        MAPPER, context, search(evidence), 1, expected.toString().length() - 1);
        assertTrue(selected.evidence().isEmpty());
        assertTrue(context.withArray("sources").isEmpty());
        assertTrue(
                selected.limitations().stream().anyMatch(s -> s.contains("JSON context budget")));
    }

    @Test
    void escapedJsonCostCanSkipALargeCandidateAndStillAdmitALaterSmallerOne() {
        var escaped = raw("condition " + "\n\"\\".repeat(60), "source.txt");
        var small = raw("amount 700", "source.txt");
        var expected = MAPPER.createObjectNode().put("question", "q");
        expected.putArray("sources").add(KnowledgeSourceFormatter.modelSource(MAPPER, small, 1));
        var context = MAPPER.createObjectNode().put("question", "q");
        var selected =
                KnowledgeContextSelector.select(
                        MAPPER, context, search(escaped, small), 2, expected.toString().length());
        assertEquals(List.of(small), selected.evidence());
        assertEquals(expected, context);
        assertEquals("来源1", context.withArray("sources").get(0).path("citation").asText());
    }

    @Test
    void emptySelectionLeavesQuestionAndDatabaseResultIntactEvenWhenBaseContextIsTooLarge() {
        var context =
                MAPPER.createObjectNode()
                        .put("question", "question that already exceeds the budget")
                        .put("databaseResult", "原始数据库金额700");
        var original = context.deepCopy();
        var selected =
                KnowledgeContextSelector.select(
                        MAPPER, context, search(raw("text", "source.txt")), 5, 1);
        assertTrue(selected.evidence().isEmpty());
        assertEquals(original.get("question"), context.get("question"));
        assertEquals(original.get("databaseResult"), context.get("databaseResult"));
        assertTrue(context.withArray("sources").isEmpty());
    }

    @Test
    void existingSourcesAreRejectedBeforeAnyContextMutation() {
        var context = MAPPER.createObjectNode().put("question", "q");
        context.putArray("sources").add("existing");
        var original = context.deepCopy();
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        KnowledgeContextSelector.select(
                                MAPPER, context, search(raw("text", "source.txt")), 1, 10000));
        assertEquals(original, context);
    }

    @Test
    void anExistingNullSourcesFieldIsAlsoRejectedInsteadOfOverwritten() {
        var context = MAPPER.createObjectNode().put("question", "q").putNull("sources");
        var original = context.deepCopy();
        assertThrows(
                IllegalArgumentException.class,
                () -> KnowledgeContextSelector.select(MAPPER, context, search(), 1, 10000));
        assertEquals(original, context);
    }

    @Test
    void selectionPreservesOtherNestedContextFields() {
        var context = MAPPER.createObjectNode().put("question", "q").put("databaseResult", "金额700");
        context.putObject("other").put("nested", true);
        var original = context.deepCopy();
        var selected =
                KnowledgeContextSelector.select(
                        MAPPER, context, search(raw("text", "source.txt")), 1, 10000);
        assertEquals(1, selected.evidence().size());
        for (String name : List.of("question", "databaseResult", "other"))
            assertEquals(original.get(name), context.get(name));
    }

    @Test
    void selectionHonorsTheFinalSourceLimitDespiteAvailableCharacterBudget() {
        var one = raw("first", "source.txt");
        var two = raw("second", "source.txt");
        var context = MAPPER.createObjectNode().put("question", "q");
        var selected =
                KnowledgeContextSelector.select(MAPPER, context, search(one, two), 1, 100000);
        assertEquals(List.of(one), selected.evidence());
        assertEquals(1, context.withArray("sources").size());
        assertTrue(selected.limitations().stream().anyMatch(s -> s.contains("source bound")));
    }

    @Test
    void selectionDeduplicatesOnlyTheSameDocumentVersionAndChildIdentity() {
        var one = raw("first", "source.txt");
        var two = raw("second", "source.txt");
        var context = MAPPER.createObjectNode().put("question", "q");
        var selected =
                KnowledgeContextSelector.select(MAPPER, context, search(one, one, two), 5, 100000);
        assertEquals(List.of(one, two), selected.evidence());
        assertEquals(2, context.withArray("sources").size());
    }

    @Test
    void modelSourcesWithholdLocatorNumbersButSelectionRetainsTheExactLocators() {
        var document = pdf("amount700\n");
        var evidence = hit(document, 0, 8);
        var context = MAPPER.createObjectNode().put("question", "q");
        var selected = KnowledgeContextSelector.select(MAPPER, context, search(evidence), 1, 10000);
        assertNotNull(selected.evidence().getFirst().location());
        assertFalse(context.withArray("sources").get(0).has("location"));
        assertEquals(evidence.text(), context.withArray("sources").get(0).path("text").asText());
    }

    @Test
    void citationsAreContiguousAndMatchOnlyActuallySelectedEvidence() {
        var one = raw("first", "source.txt");
        var two = raw("second", "source.txt");
        var context = MAPPER.createObjectNode().put("question", "q");
        var selected =
                KnowledgeContextSelector.select(MAPPER, context, search(one, one, two), 5, 100000);
        assertEquals(2, selected.evidence().size());
        assertEquals("来源1", context.withArray("sources").get(0).path("citation").asText());
        assertEquals("来源2", context.withArray("sources").get(1).path("citation").asText());
    }

    @Test
    void selectedEvidenceAndLimitationsAreImmutableSnapshots() {
        var context = MAPPER.createObjectNode().put("question", "q");
        var selected =
                KnowledgeContextSelector.select(
                        MAPPER, context, search(raw("text", "source.txt")), 1, 10000);
        assertThrows(UnsupportedOperationException.class, () -> selected.evidence().clear());
        assertThrows(
                UnsupportedOperationException.class, () -> selected.limitations().add("other"));
    }

    @Test
    void zeroSourceSelectionCreatesAnEmptySourcesArrayAndSendsNothing() {
        var context = MAPPER.createObjectNode().put("question", "q");
        var selected =
                KnowledgeContextSelector.select(
                        MAPPER, context, search(raw("text", "source.txt")), 0, 10000);
        assertTrue(selected.evidence().isEmpty());
        assertTrue(context.withArray("sources").isEmpty());
    }

    @Test
    void selectionAlsoCapsItsFinalOutputAtFiftySources() {
        List<KnowledgeModels.Evidence> evidence = new ArrayList<>();
        for (int index = 0; index < 55; index++) evidence.add(raw("text" + index, "source.txt"));
        var result = new KnowledgeModels.SearchResult("lexical", "q", evidence, List.of());
        var context = MAPPER.createObjectNode().put("question", "q");
        var selected = KnowledgeContextSelector.select(MAPPER, context, result, 1000, 1000000);
        assertEquals(50, selected.evidence().size());
        assertEquals(50, context.withArray("sources").size());
    }

    @Test
    void limitationsRemainBoundedWithoutDroppingTheIncompleteParentWarning() {
        var document = plain("政策条件".repeat(70));
        List<String> limitations = new ArrayList<>();
        for (int index = 0; index < 70; index++) limitations.add("source limitation " + index);
        limitations.add("🙂".repeat(2000));
        var anchors =
                new KnowledgeModels.SearchResult(
                        "lexical", "q", List.of(hit(document, 0, 8)), limitations);
        var expanded = KnowledgeContextSelector.expand(anchors, List.of(document), 1);
        assertTrue(expanded.limitations().size() <= 64);
        assertTrue(expanded.limitations().stream().allMatch(s -> s.length() <= 2048));
        assertTrue(
                expanded.limitations().stream()
                        .anyMatch(s -> s.contains("Parent context is incomplete")));
        assertTrue(
                expanded.limitations().stream()
                        .anyMatch(s -> s.contains("limitations were omitted")));
    }

    private static KnowledgeModels.SearchResult expand(
            KnowledgeModels.Document document, int limit, KnowledgeModels.Evidence... anchors) {
        return KnowledgeContextSelector.expand(search(anchors), List.of(document), limit);
    }

    private static KnowledgeModels.SearchResult search(KnowledgeModels.Evidence... evidence) {
        return new KnowledgeModels.SearchResult("lexical", "query", List.of(evidence), List.of());
    }

    private static KnowledgeModels.Evidence hit(
            KnowledgeModels.Document document, int ordinal, double score) {
        var child = document.chunks().get(ordinal);
        return new KnowledgeModels.Evidence(
                document.id(),
                document.sourceName(),
                document.version(),
                child.id(),
                child.heading(),
                child.charStart(),
                child.charEnd(),
                child.text(),
                score,
                KnowledgeSourceStructure.location(document, child.charStart(), child.charEnd()));
    }

    private static KnowledgeModels.Evidence raw(String text, String sourceName) {
        return new KnowledgeModels.Evidence(
                UUID.randomUUID().toString(),
                sourceName,
                1,
                "chunk-1",
                "",
                0,
                text.length(),
                text,
                1);
    }

    private static KnowledgeModels.Document plain(String text) {
        return document(
                new ParsedDocument(
                        text,
                        "structured-source-v1/text-newlines-v1",
                        List.of(
                                new ParsedDocument.Block(
                                        "text-1",
                                        ParsedDocument.Kind.TEXT,
                                        0,
                                        text.length(),
                                        null,
                                        null,
                                        null,
                                        null,
                                        List.of())),
                        List.of()));
    }

    private static KnowledgeModels.Document pdf(String... pages) {
        StringBuilder text = new StringBuilder();
        List<ParsedDocument.Block> blocks = new ArrayList<>();
        for (int index = 0; index < pages.length; index++) {
            int start = text.length();
            text.append(pages[index]);
            blocks.add(
                    new ParsedDocument.Block(
                            "page-" + (index + 1),
                            ParsedDocument.Kind.PDF_PAGE,
                            start,
                            text.length(),
                            index + 1,
                            null,
                            null,
                            null,
                            List.of()));
        }
        return document(
                new ParsedDocument(
                        text.toString(),
                        "structured-source-v1/pdf-physical-v1",
                        blocks,
                        List.of()));
    }

    private static KnowledgeModels.Document workbook() {
        StringBuilder text = new StringBuilder();
        List<ParsedDocument.Block> blocks = new ArrayList<>();
        for (int sheet = 0; sheet < 2; sheet++) {
            String name = "Sheet" + sheet;
            int start = text.length();
            text.append("--- Sheet: ").append(name).append(" ---\n");
            blocks.add(
                    new ParsedDocument.Block(
                            "sheet-" + sheet,
                            ParsedDocument.Kind.SHEET,
                            start,
                            text.length(),
                            null,
                            sheet,
                            name,
                            null,
                            List.of()));
            for (int row = 1; row <= 2; row++) {
                start = text.length();
                text.append("original row ").append(row).append(" ").append("value ".repeat(45));
                int cellEnd = text.length();
                text.append('\n');
                blocks.add(
                        new ParsedDocument.Block(
                                "sheet-" + sheet + "-row-" + row,
                                ParsedDocument.Kind.SHEET_ROW,
                                start,
                                text.length(),
                                null,
                                sheet,
                                name,
                                row,
                                List.of(new ParsedDocument.Cell(1, start, cellEnd, "TEXT"))));
            }
        }
        return document(
                new ParsedDocument(
                        text.toString(),
                        "structured-source-v1/spreadsheet-grid-v1",
                        blocks,
                        List.of()));
    }

    private static KnowledgeModels.Document document(ParsedDocument parsed) {
        var structure = KnowledgeSourceStructure.from(parsed, PROFILE);
        String text = parsed.normalizedText();
        return new KnowledgeModels.Document(
                UUID.randomUUID().toString(),
                "default",
                "original-source",
                1,
                "2026-12-06T00:00:00Z",
                "2026-12-06T00:00:00Z",
                FileKnowledgeStore.hash(text),
                text.length(),
                KnowledgeChunker.plan(structure).children(),
                null,
                null,
                structure);
    }

    private static KnowledgeModels.Document copy(
            KnowledgeModels.Document source,
            List<KnowledgeModels.Chunk> children,
            KnowledgeSourceStructure structure,
            int version) {
        return new KnowledgeModels.Document(
                source.id(),
                source.collection(),
                source.sourceName(),
                version,
                source.createdAt(),
                source.updatedAt(),
                source.contentHash(),
                source.extractedChars(),
                children,
                source.lastIngestionId(),
                null,
                structure);
    }

    private static ParsedDocument parsed(KnowledgeSourceStructure structure) {
        return new ParsedDocument(
                structure.normalizedText(),
                structure.extractionProfile(),
                structure.blocks(),
                structure.limitations());
    }

    private static int firstPageChild(KnowledgeModels.Document document, int page) {
        for (int index = 0; index < document.chunks().size(); index++) {
            if (hit(document, index, 0).location().spans().stream()
                    .anyMatch(span -> Integer.valueOf(page).equals(span.physicalPage())))
                return index;
        }
        throw new AssertionError("No source child for physical page " + page);
    }

    private static int firstRowChild(KnowledgeModels.Document document, int sheet, int row) {
        for (int index = 0; index < document.chunks().size(); index++) {
            if (hit(document, index, 0).location().spans().stream()
                    .anyMatch(
                            span ->
                                    Integer.valueOf(sheet).equals(span.sheetIndex())
                                            && Integer.valueOf(row).equals(span.rowStart())))
                return index;
        }
        throw new AssertionError("No source child for sheet/row " + sheet + "/" + row);
    }

    private static long countPage(KnowledgeModels.SearchResult result, int page) {
        return result.evidence().stream()
                .filter(
                        evidence ->
                                evidence.location().spans().stream()
                                        .anyMatch(
                                                span ->
                                                        Integer.valueOf(page)
                                                                .equals(span.physicalPage())))
                .count();
    }
}
