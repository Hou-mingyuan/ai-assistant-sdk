package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.service.ExtractionLimitException;
import com.aiassistant.service.ExtractionLimits;
import com.aiassistant.service.FileParserService;
import com.aiassistant.service.ParsedDocument;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockMultipartFile;

class KnowledgeStructuralChunkerTest {
    private static final String PROFILE = "structural-v1:100:10:256";

    @Test
    void profileCapturesOnlyTheVersionedChunkSettingsAndRecognizesItsOwnStoredValues() {
        var properties = settings(100, 10, 256);
        assertEquals(PROFILE, KnowledgeChunker.structuralProfile(properties));
        assertTrue(KnowledgeChunker.supports(plain("source", PROFILE, "host-text-v1")));
        assertFalse(KnowledgeChunker.supports(null));
        properties.setChunkChars(8000);
        properties.setChunkOverlapChars(3999);
        properties.setMaxChunksPerDocument(4096);
        assertEquals(
                "structural-v1:8000:3999:4096", KnowledgeChunker.structuralProfile(properties));
    }

    static Stream<String> invalidProfiles() {
        return Stream.of(
                "legacy-v1",
                "structural-v2:100:10:256",
                "structural-v1:100:10",
                "structural-v1:100:10:256:1",
                "structural-v1:99:10:256",
                "structural-v1:8001:10:256",
                "structural-v1:100:-1:256",
                "structural-v1:100:50:256",
                "structural-v1:101:50:256",
                "structural-v1:100:10:0",
                "structural-v1:100:10:4097",
                "structural-v1:0100:10:256",
                "structural-v1:100:00:256",
                "structural-v1:100:10:0256",
                "structural-v1:2147483647:10:256",
                " structural-v1:100:10:256",
                "structural-v1:100:10:256\n",
                "");
    }

    @ParameterizedTest
    @MethodSource("invalidProfiles")
    void invalidAndUnknownStoredProfilesAreRejectedWithoutLegacyFallback(String profile) {
        var source = plain("source", profile, "host-text-v1");
        assertFalse(KnowledgeChunker.supports(source));
        var error =
                assertThrows(IllegalArgumentException.class, () -> KnowledgeChunker.plan(source));
        assertTrue(error.getMessage().contains("profile"));
    }

    @Test
    void nullStoredProfileIsRejected() {
        var source =
                new KnowledgeSourceStructure(
                        1,
                        "host-text-v1",
                        null,
                        "unused",
                        "source",
                        List.of(textBlock("body", 0, 6)),
                        List.of());
        assertFalse(KnowledgeChunker.supports(source));
        assertThrows(IllegalArgumentException.class, () -> KnowledgeChunker.plan(source));
        assertThrows(IllegalArgumentException.class, () -> KnowledgeChunker.plan(null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"host-text-v1", "structured-source-v1/text-newlines-v1"})
    void plainTextAndMarkdownKeepRealParagraphsAndExplicitSectionBoundaries(String extraction) {
        String preamble = "适用范围。\n\n";
        String first = "# 住宿标准\n\n" + "住宿原文。".repeat(30) + "\n\n";
        String second = "## 餐补标准\n\n" + "餐补原文。".repeat(30) + "尾部唯一答案731元";
        var source = plain(preamble + first + second, PROFILE, extraction);
        var plan = KnowledgeChunker.plan(source);
        assertEquals(3, plan.parents().size());
        assertEquals(
                3,
                plan.parents().stream()
                        .map(KnowledgeChunker.Parent::boundaryKey)
                        .distinct()
                        .count());
        var firstSection = plan.parents().get(1);
        var secondSection = plan.parents().get(2);
        assertEquals(preamble.length(), firstSection.charStart());
        assertEquals(preamble.length() + first.length(), secondSection.charStart());
        assertTrue(children(plan, firstSection).stream().allMatch(c -> c.heading().equals("住宿标准")));
        assertTrue(
                children(plan, secondSection).stream().allMatch(c -> c.heading().equals("餐补标准")));
        assertTrue(plan.children().getLast().text().contains("731元"));
        assertPlan(source, plan, 100, 256);
    }

    @Test
    void paragraphBudgetStartsANewParentBeforeTheNextWholeParagraph() {
        String first = "甲".repeat(280);
        String second = "乙".repeat(280);
        String tail = "尾段丙".repeat(15);
        String body = first + "\n\n" + second + "\n\n" + tail;
        var source = plain(body, PROFILE, "host-text-v1");
        var plan = KnowledgeChunker.plan(source);
        assertEquals(2, plan.parents().size());
        assertTrue(plan.parents().getFirst().charEnd() <= body.indexOf(second));
        assertEquals(body.indexOf(second), plan.parents().getLast().charStart());
        assertEquals(body.length(), plan.parents().getLast().charEnd());
        assertEquals(
                1,
                plan.parents().stream()
                        .map(KnowledgeChunker.Parent::boundaryKey)
                        .distinct()
                        .count());
        assertPlan(source, plan, 100, 256);
    }

    @Test
    void adjacentShortParagraphsShareABoundedParentWithoutChangingTheCanonicalBody() {
        String body = "首段\n\n第二段\n\n第三段";
        var source = plain(body, PROFILE, "host-text-v1");
        var originalBlocks = source.blocks();
        var plan = KnowledgeChunker.plan(source);
        assertEquals(1, plan.parents().size());
        assertEquals(body, plan.children().getFirst().text());
        assertEquals(body, source.normalizedText());
        assertSame(originalBlocks, source.blocks());
        assertPlan(source, plan, 100, 256);
    }

    @Test
    void markdownLookingLinesInsideFencedCodeDoNotInventNewSections() {
        String body = "# 真实标题\n\n```text\n# 代码中的字面值\n\n原始代码\n```\n\n尾段";
        var source = plain(body, PROFILE, "host-text-v1");
        var plan = KnowledgeChunker.plan(source);
        assertEquals(1, plan.parents().size());
        assertTrue(plan.children().stream().allMatch(c -> c.heading().equals("真实标题")));
        assertTrue(plan.children().stream().anyMatch(c -> c.text().contains("# 代码中的字面值")));
        assertPlan(source, plan, 100, 256);
    }

    private record HeadingCase(String line, String heading) {}

    static Stream<HeadingCase> validHeadings() {
        var cases = new ArrayList<HeadingCase>();
        for (int indentation = 0; indentation <= 3; indentation++)
            for (int depth = 1; depth <= 6; depth++) {
                String separator = List.of(" ", "\t", " \t ").get((indentation + depth) % 3);
                cases.add(
                        new HeadingCase(
                                " ".repeat(indentation) + "#".repeat(depth) + separator + "明确标题😀",
                                "明确标题😀"));
            }
        cases.add(new HeadingCase("#", ""));
        cases.add(new HeadingCase("   ######", ""));
        cases.add(new HeadingCase("## \t   ", ""));
        cases.add(new HeadingCase("# 明确标题😀 ###  ", "明确标题😀"));
        cases.add(new HeadingCase("# 明确标题#", "明确标题#"));
        return cases.stream();
    }

    @ParameterizedTest(name = "valid ATX heading={index}")
    @MethodSource("validHeadings")
    void linearHeadingRecognitionPreservesExistingIndentationDepthSeparatorAndClosingHashRules(
            HeadingCase example) {
        var source = plain(example.line() + "\n\n事实731元😀", PROFILE, "host-text-v1");
        var plan = KnowledgeChunker.plan(source);
        assertTrue(plan.children().stream().allMatch(c -> c.heading().equals(example.heading())));
        assertPlan(source, plan, 100, 256);
    }

    @ParameterizedTest(name = "ordinary ATX lookalike={index}")
    @ValueSource(
            strings = {
                "    # 四空格",
                "\t# tab缩进",
                "\u3000# 全角缩进",
                "####### 七个标记",
                "#紧贴文字",
                "#\u3000没有ASCII分隔",
                "#\u000B垂直制表",
                "###\u2028X",
                "##\u0085X",
                "#\u2029X",
                "普通文字# 内嵌标记"
            })
    void invalidHeadingPrefixesRemainOrdinaryCanonicalText(String line) {
        var source = plain(line + "\n\n事实731元😀", PROFILE, "host-text-v1");
        var plan = KnowledgeChunker.plan(source);
        assertTrue(plan.children().stream().allMatch(c -> c.heading().isEmpty()));
        assertPlan(source, plan, 100, 256);
    }

    private record HeadingSeparatorCase(String extraction, String separator) {}

    static Stream<HeadingSeparatorCase> unicodeHeadingSeparators() {
        return Stream.of("host-text-v1", "structured-source-v1/text-newlines-v1")
                .flatMap(
                        extraction ->
                                Stream.of("\u0085", "\u2028", "\u2029")
                                        .map(
                                                separator ->
                                                        new HeadingSeparatorCase(
                                                                extraction, separator)));
    }

    @ParameterizedTest(name = "long heading with Unicode separator={index}")
    @MethodSource("unicodeHeadingSeparators")
    void longSpacePrefixesAndUnicodeSeparatorsRetainOrdinaryTextAndTheFollowingRealSection(
            HeadingSeparatorCase example) throws Exception {
        String ordinary = "# " + " ".repeat(100_000) + example.separator() + "X\n\n";
        String body = ordinary + "# 正常标题\n事实731元😀";
        String profile = "structural-v1:8000:0:256";
        KnowledgeSourceStructure source;
        if (example.extraction().equals("host-text-v1")) {
            source = plain(body, profile, example.extraction());
        } else {
            var parsed =
                    new FileParserService()
                            .extractDocument(
                                    new MockMultipartFile(
                                            "file",
                                            "long-heading.txt",
                                            "text/plain",
                                            body.getBytes(StandardCharsets.UTF_8)),
                                    ExtractionLimits.knowledge(200_000),
                                    () -> {});
            source = KnowledgeSourceStructure.from(parsed, profile);
            assertEquals(example.extraction(), source.extractionProfile());
        }
        var plan = KnowledgeChunker.plan(source);
        assertEquals(body, source.normalizedText());
        assertTrue(
                plan.children().stream()
                        .filter(c -> c.charStart() < ordinary.length())
                        .allMatch(c -> c.heading().isEmpty()));
        assertTrue(
                plan.children().stream()
                        .anyMatch(c -> c.text().contains(example.separator() + "X")));
        assertTrue(
                plan.children().stream()
                        .filter(c -> c.charStart() >= ordinary.length())
                        .allMatch(c -> c.heading().equals("正常标题")));
        assertEquals("正常标题", plan.children().getLast().heading());
        assertTrue(plan.children().getLast().text().contains("731元😀"));
        assertPlan(source, plan, 8000, 256);
    }

    @Test
    void aLongValidHeadingSeparatorRetainsItsOriginalHeadingAndExactCanonicalText() {
        String body = "# " + " \t".repeat(50_000) + "有效标题😀 ###\n\n事实731元😀";
        var source = plain(body, "structural-v1:8000:0:256", "host-text-v1");
        var plan = KnowledgeChunker.plan(source);
        assertTrue(plan.children().stream().allMatch(c -> c.heading().equals("有效标题😀")));
        assertEquals(body, source.normalizedText());
        assertPlan(source, plan, 8000, 256);
    }

    @Test
    void actualDocxParagraphBlocksRetainEmptyParagraphsAndNeverGuessMarkdownHeadings()
            throws Exception {
        ParsedDocument parsed;
        try (var document = new XWPFDocument();
                var out = new ByteArrayOutputStream()) {
            document.createParagraph().createRun().setText("# Word字面文字");
            document.createParagraph();
            document.createParagraph().createRun().setText("实际原生段落，不带标题样式推测。");
            document.createParagraph().createRun().setText("尾段唯一答案731元😀");
            document.write(out);
            parsed = extract("paragraphs.docx", out.toByteArray());
        }
        var source = KnowledgeSourceStructure.from(parsed, PROFILE);
        var blocks = source.blocks();
        assertEquals(4, blocks.size());
        assertTrue(
                parsed.normalizedText()
                        .substring(blocks.get(1).charStart(), blocks.get(1).charEnd())
                        .isBlank());
        var plan = KnowledgeChunker.plan(source);
        assertTrue(plan.children().stream().allMatch(c -> c.heading().isEmpty()));
        assertEquals(
                1,
                plan.parents().stream()
                        .map(KnowledgeChunker.Parent::boundaryKey)
                        .distinct()
                        .count());
        assertSame(blocks, source.blocks());
        var plain = plain(parsed.normalizedText(), PROFILE, "host-text-v1");
        assertTrue(
                KnowledgeChunker.plan(plain).children().stream()
                        .anyMatch(c -> c.heading().equals("Word字面文字")));
        assertPlan(source, plan, 100, 256);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "structured-source-v1/doc-story-field-results-v2",
                "structured-source-v1/docx-story-paragraphs-v1"
            })
    void nativeWordParagraphsRemainUnitsEvenWhenTheyContainPlainMarkdownSyntax(String extraction) {
        String first = "# 字面值\n" + "甲".repeat(270) + "\n";
        String second = "乙".repeat(270) + "\n";
        String body = first + second;
        var source =
                structured(
                        body,
                        extraction,
                        PROFILE,
                        List.of(
                                textBlock("p1", 0, first.length()),
                                textBlock("empty", first.length(), first.length()),
                                textBlock("p2", first.length(), body.length())));
        var plan = KnowledgeChunker.plan(source);
        assertEquals(2, plan.parents().size());
        assertEquals(first.length(), plan.parents().getFirst().charEnd());
        assertEquals(first.length(), plan.parents().getLast().charStart());
        assertTrue(plan.children().stream().allMatch(c -> c.heading().isEmpty()));
        assertPlan(source, plan, 100, 256);
    }

    @Test
    void actualPdfBlankMiddlePageRetainsItsPhysicalBlockAndTailPageCanBeExpandedAcrossPages()
            throws Exception {
        ParsedDocument parsed;
        try (var document = new PDDocument();
                var out = new ByteArrayOutputStream()) {
            for (String value : List.of("FIRST policy 12.50", "", "TAIL policy 731.00")) {
                var page = new PDPage();
                document.addPage(page);
                if (!value.isEmpty())
                    try (var content = new PDPageContentStream(document, page)) {
                        content.beginText();
                        content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                        content.newLineAtOffset(50, 700);
                        content.showText(value);
                        content.endText();
                    }
            }
            document.save(out);
            parsed = extract("three-pages.pdf", out.toByteArray());
        }
        var source = KnowledgeSourceStructure.from(parsed, PROFILE);
        var originalBlocks = source.blocks();
        var plan = KnowledgeChunker.plan(source);
        assertEquals(3, originalBlocks.size());
        assertEquals(2, originalBlocks.get(1).physicalPage());
        assertEquals(originalBlocks.get(1).charStart(), originalBlocks.get(1).charEnd());
        assertEquals(2, plan.parents().size());
        assertTrue(plan.parents().stream().allMatch(p -> p.boundaryKey().equals("pdf")));
        assertEquals(originalBlocks.get(2).charStart(), plan.parents().getLast().charStart());
        assertTrue(plan.children().getLast().text().contains("731.00"));
        assertSame(originalBlocks, source.blocks());
        assertPlan(source, plan, 100, 256);
    }

    @Test
    void pdfPageParagraphsAreNotMergedWithAnAdjacentPhysicalPage() {
        String first = "甲".repeat(280) + "\n\n" + "乙".repeat(280) + "\n";
        String body = first + "\n" + "尾页丙".repeat(10);
        var source =
                structured(
                        body,
                        "structured-source-v1/pdf-physical-pages-v1",
                        PROFILE,
                        List.of(
                                page("page1", 0, first.length(), 1),
                                page("page2", first.length() + 1, body.length(), 2)));
        var plan = KnowledgeChunker.plan(source);
        assertEquals(3, plan.parents().size());
        assertEquals(
                1,
                plan.parents().stream()
                        .map(KnowledgeChunker.Parent::boundaryKey)
                        .distinct()
                        .count());
        assertTrue(plan.parents().get(1).charEnd() <= first.length());
        assertEquals(first.length() + 1, plan.parents().get(2).charStart());
        assertPlan(source, plan, 100, 256);
    }

    @Test
    void actualWorkbookGroupsOnlyConsecutiveOriginalRowsAndKeepsSheetsAndLongRowsSeparate()
            throws Exception {
        ParsedDocument parsed;
        try (var workbook = new XSSFWorkbook();
                var out = new ByteArrayOutputStream()) {
            var first = workbook.createSheet("住宿");
            first.createRow(4).createCell(0).setCellValue("上海 700元");
            first.createRow(5).createCell(0).setCellValue("杭州 500元");
            first.createRow(8).createCell(0).setCellValue("稀疏原第9行 731元");
            first.createRow(14).createCell(2).setCellValue("长原行😀".repeat(160) + "尾格991元");
            workbook.createSheet("餐补").createRow(0).createCell(0).setCellValue("上海 80元");
            workbook.write(out);
            parsed = extract("sparse.xlsx", out.toByteArray());
        }
        var source = KnowledgeSourceStructure.from(parsed, PROFILE);
        var originalBlocks = source.blocks();
        var plan = KnowledgeChunker.plan(source);
        var row5 = row(source, 0, 5);
        var row6 = row(source, 0, 6);
        var row9 = row(source, 0, 9);
        var longRow = row(source, 0, 15);
        assertTrue(
                plan.parents().stream()
                        .anyMatch(
                                p ->
                                        p.charStart() == row5.charStart()
                                                && p.charEnd() == row6.charEnd()));
        assertFalse(
                plan.parents().stream().anyMatch(p -> intersects(p, row6) && intersects(p, row9)));
        assertTrue(plan.parents().stream().filter(p -> intersects(p, longRow)).count() >= 2);
        assertEquals(
                2,
                plan.parents().stream()
                        .map(KnowledgeChunker.Parent::boundaryKey)
                        .distinct()
                        .count());
        for (var parent : plan.parents()) {
            var sheetIndices =
                    originalBlocks.stream()
                            .filter(b -> intersects(parent, b))
                            .map(ParsedDocument.Block::sheetIndex)
                            .distinct()
                            .toList();
            assertEquals(1, sheetIndices.size());
            assertEquals("sheet:" + sheetIndices.getFirst(), parent.boundaryKey());
        }
        assertTrue(plan.children().stream().anyMatch(c -> c.text().contains("991元")));
        assertFalse(plan.children().stream().anyMatch(c -> c.text().contains("[表头]")));
        assertSame(originalBlocks, source.blocks());
        assertPlan(source, plan, 100, 256);
    }

    @Test
    void longParagraphsSplitIntoBoundedParentsWithOverlapOnlyInsideEachParent() {
        var source = plain("长文".repeat(600) + "尾部731元", PROFILE, "host-text-v1");
        var plan = KnowledgeChunker.plan(source);
        assertTrue(plan.parents().size() > 1);
        for (int i = 0; i < plan.parents().size(); i++) {
            var parent = plan.parents().get(i);
            var children = children(plan, parent);
            for (int j = 1; j < children.size(); j++)
                assertEquals(10, children.get(j - 1).charEnd() - children.get(j).charStart());
            if (i > 0) {
                var prior = plan.parents().get(i - 1);
                assertEquals(prior.charEnd(), parent.charStart());
                assertEquals(
                        children(plan, prior).getLast().charEnd(), children.getFirst().charStart());
            }
        }
        assertTrue(plan.children().getLast().text().contains("731元"));
        assertPlan(source, plan, 100, 256);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 10, 49})
    void allLegalOverlapExtremesKeepUnicodeSurrogatesIntactAndCoverTheTail(int overlap) {
        String body = "甲".repeat(99) + "😀" + "乙".repeat(296) + "😀" + "丙😀".repeat(210) + "尾😀";
        var source = plain(body, "structural-v1:100:" + overlap + ":256", "host-text-v1");
        var plan = KnowledgeChunker.plan(source);
        assertPlan(source, plan, 100, 256);
        assertEquals(body.length(), plan.children().getLast().charEnd());
    }

    @Test
    void headingLabelsTruncateWithoutCuttingASurrogatePair() {
        String label = "甲".repeat(199) + "😀尾";
        var source = plain("# " + label + "\n\n正文", PROFILE, "host-text-v1");
        var plan = KnowledgeChunker.plan(source);
        assertTrue(plan.children().stream().allMatch(c -> c.heading().equals("甲".repeat(199))));
        assertPlan(source, plan, 100, 256);
    }

    @Test
    void rehydratedPlansUseStoredParametersAndDoNotReadAMutatedHostConfiguration() {
        var properties = settings(200, 20, 32);
        String profile = KnowledgeChunker.structuralProfile(properties);
        var source = plain("业务原文😀".repeat(170), profile, "host-text-v1");
        var expected = KnowledgeChunker.plan(source);
        properties.setChunkChars(100);
        properties.setChunkOverlapChars(0);
        properties.setMaxChunksPerDocument(1);
        new KnowledgeChunker(properties);
        var rehydrated =
                new KnowledgeSourceStructure(
                        source.schemaVersion(),
                        source.extractionProfile(),
                        source.chunkingProfile(),
                        source.structureDigest(),
                        source.normalizedText(),
                        source.blocks(),
                        source.limitations());
        assertEquals(expected, KnowledgeChunker.plan(rehydrated));
        assertPlan(source, expected, 200, 32);
        assertTrue(expected.children().stream().anyMatch(c -> c.text().length() > 100));
    }

    @Test
    void changingStoredChunkSettingsRebuildsADifferentDeterministicPlan() {
        String body = "业务事实".repeat(220);
        var small = plain(body, PROFILE, "host-text-v1");
        var large = plain(body, "structural-v1:200:0:256", "host-text-v1");
        assertNotEquals(KnowledgeChunker.plan(small), KnowledgeChunker.plan(large));
        assertEquals(KnowledgeChunker.plan(small), KnowledgeChunker.plan(small));
        assertEquals(KnowledgeChunker.plan(large), KnowledgeChunker.plan(large));
    }

    @ParameterizedTest
    @ValueSource(strings = {"甲", "# 第一节\n事实\n\n# 第二节\n尾部唯一答案"})
    void aChunkLimitViolationRejectsTheWholePlanInsteadOfReturningATruncatedPrefix(String text) {
        String body = text.equals("甲") ? text.repeat(101) : text;
        var source = plain(body, "structural-v1:100:0:1", "host-text-v1");
        assertThrows(ExtractionLimitException.class, () -> KnowledgeChunker.plan(source));
        assertEquals(body, source.normalizedText());
    }

    @Test
    void hardSourceLimitRejectsBeforeConstructingUnboundedPlans() {
        var source = plain("甲".repeat(1_000_001), PROFILE, "host-text-v1");
        assertThrows(ExtractionLimitException.class, () -> KnowledgeChunker.plan(source));
    }

    @Test
    void theStoredChildCountLimitIsInclusive() {
        var source = plain("甲".repeat(100), "structural-v1:100:0:1", "host-text-v1");
        var plan = KnowledgeChunker.plan(source);
        assertEquals(1, plan.children().size());
        assertEquals(source.normalizedText(), plan.children().getFirst().text());
        assertPlan(source, plan, 100, 1);
    }

    @Test
    void nativeBlockCountHasAFixedReconstructionResourceBound() {
        var blocks = new ArrayList<ParsedDocument.Block>();
        for (int i = 0; i < 24_000; i++) blocks.add(textBlock("empty-" + i, 0, 0));
        blocks.add(textBlock("body", 0, 1));
        var source =
                structured("甲", "structured-source-v1/docx-story-paragraphs-v1", PROFILE, blocks);
        assertThrows(ExtractionLimitException.class, () -> KnowledgeChunker.plan(source));
    }

    @Test
    void interruptedPlanningThrowsCancellationAndPreservesTheThreadInterruptionFlag() {
        var source = plain("原始正文".repeat(200), PROFILE, "host-text-v1");
        assertFalse(Thread.currentThread().isInterrupted());
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> KnowledgeChunker.plan(source));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertPlan(source, KnowledgeChunker.plan(source), 100, 256);
    }

    @Test
    void aRunningParagraphTraversalObservesInterruptionBeforeFinishingThePlan() throws Exception {
        var source = plain("正文\n".repeat(300_000), "structural-v1:8000:0:4096", "host-text-v1");
        var finished = new CountDownLatch(1);
        var outcome = new AtomicReference<Throwable>();
        var worker =
                new Thread(
                        () -> {
                            try {
                                KnowledgeChunker.plan(source);
                            } catch (Throwable error) {
                                outcome.set(error);
                            } finally {
                                finished.countDown();
                            }
                        },
                        "knowledge-structural-cancellation-test");
        worker.setDaemon(true);
        worker.start();
        try {
            boolean traversing = false;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (finished.getCount() != 0 && System.nanoTime() < deadline) {
                for (var frame : worker.getStackTrace())
                    if (frame.getClassName().endsWith("KnowledgeChunker$Paragraphs")
                            && frame.getMethodName().equals("accept")) traversing = true;
                if (traversing) break;
                Thread.yield();
            }
            assertTrue(traversing, "must interrupt an actual running paragraph traversal");
            worker.interrupt();
            assertTrue(finished.await(5, TimeUnit.SECONDS));
            assertInstanceOf(CancellationException.class, outcome.get());
        } finally {
            worker.interrupt();
            worker.join(5000);
        }
        assertFalse(worker.isAlive());
    }

    @ParameterizedTest
    @ValueSource(strings = {"separator", "label"})
    void runningLongHeadingScansObserveInterruptionAndPreserveTheWorkerFlag(String phase)
            throws Exception {
        String line = "# " + (phase.equals("separator") ? " " : "字").repeat(900_000) + "\u2028X";
        var scan = KnowledgeChunker.class.getDeclaredMethod("headingStart", String.class);
        scan.setAccessible(true);
        var finished = new CountDownLatch(1);
        var outcome = new AtomicReference<Throwable>();
        var interrupted = new AtomicBoolean();
        var worker =
                new Thread(
                        () -> {
                            try {
                                // Keep the observed scanner active with bounded repeated
                                // invocations. This calls
                                // the exact production scanner without introducing test hooks into
                                // its hot loop.
                                for (int attempt = 0; attempt < 256; attempt++)
                                    scan.invoke(null, line);
                            } catch (InvocationTargetException error) {
                                outcome.set(error.getCause());
                            } catch (Throwable error) {
                                outcome.set(error);
                            } finally {
                                interrupted.set(Thread.currentThread().isInterrupted());
                                finished.countDown();
                            }
                        },
                        "knowledge-heading-cancellation-test");
        worker.setDaemon(true);
        worker.start();
        try {
            boolean scanning = false;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (finished.getCount() != 0 && System.nanoTime() < deadline) {
                for (var frame : worker.getStackTrace())
                    if (frame.getClassName().equals(KnowledgeChunker.class.getName())
                            && frame.getMethodName().equals("headingStart")) scanning = true;
                if (scanning) break;
                Thread.yield();
            }
            assertTrue(scanning, "must interrupt the actual running heading scanner");
            worker.interrupt();
            assertTrue(finished.await(5, TimeUnit.SECONDS));
            assertInstanceOf(CancellationException.class, outcome.get());
            assertTrue(interrupted.get());
        } finally {
            worker.interrupt();
            worker.join(5000);
        }
        assertFalse(worker.isAlive());
    }

    @Test
    void aNonWhitespaceTailOutsideNativeBlocksCannotBeSilentlyOmitted() {
        String body = "正文\n尾部答案731元";
        var source =
                structured(
                        body,
                        "structured-source-v1/docx-story-paragraphs-v1",
                        PROFILE,
                        List.of(textBlock("missing-tail", 0, 3)));
        assertThrows(IllegalArgumentException.class, () -> KnowledgeChunker.plan(source));
    }

    @Test
    void surrogateSplittingNativeOffsetsAndMixedNativeFamiliesAreRejected() {
        var split =
                structured(
                        "甲😀乙",
                        "host-text-v1",
                        PROFILE,
                        List.of(textBlock("unsafe", 0, 2), textBlock("tail", 2, 4)));
        assertThrows(IllegalArgumentException.class, () -> KnowledgeChunker.plan(split));
        var mixed =
                structured(
                        "甲\n乙",
                        "host-text-v1",
                        PROFILE,
                        List.of(textBlock("text", 0, 2), page("pdf", 2, 3, 1)));
        assertThrows(IllegalArgumentException.class, () -> KnowledgeChunker.plan(mixed));
    }

    @ParameterizedTest
    @ValueSource(strings = {"甲\uD83D", "\uDE00乙", "甲\r乙", " \n\t"})
    void malformedOrUnnormalizedCanonicalTextIsRejected(String body) {
        var source = plain(body, PROFILE, "host-text-v1");
        assertThrows(IllegalArgumentException.class, () -> KnowledgeChunker.plan(source));
    }

    @Test
    void parentChildPlansAndTheirIdsAreImmutableSnapshots() {
        var source = plain("源文".repeat(150), PROFILE, "host-text-v1");
        var plan = KnowledgeChunker.plan(source);
        assertThrows(UnsupportedOperationException.class, () -> plan.parents().clear());
        assertThrows(UnsupportedOperationException.class, () -> plan.children().clear());
        assertThrows(
                UnsupportedOperationException.class,
                () -> plan.parents().getFirst().childIds().clear());
        var ids = new ArrayList<>(List.of("chunk-1"));
        var parent = new KnowledgeChunker.Parent("parent", 0, 1, ids, "key");
        ids.clear();
        assertEquals(List.of("chunk-1"), parent.childIds());
        var parents = new ArrayList<>(List.of(parent));
        var children = new ArrayList<>(plan.children());
        var copy = new KnowledgeChunker.Plan(parents, children);
        parents.clear();
        children.clear();
        assertEquals(1, copy.parents().size());
        assertEquals(plan.children(), copy.children());
    }

    private static KnowledgeProperties settings(int chars, int overlap, int chunks) {
        var properties = new KnowledgeProperties();
        properties.setChunkChars(chars);
        properties.setChunkOverlapChars(overlap);
        properties.setMaxChunksPerDocument(chunks);
        return properties;
    }

    private static KnowledgeSourceStructure plain(String body, String profile, String extraction) {
        return structured(body, extraction, profile, List.of(textBlock("body", 0, body.length())));
    }

    private static KnowledgeSourceStructure structured(
            String body, String extraction, String profile, List<ParsedDocument.Block> blocks) {
        return KnowledgeSourceStructure.from(
                new ParsedDocument(body, extraction, blocks, List.of()), profile);
    }

    private static ParsedDocument.Block textBlock(String id, int start, int end) {
        return new ParsedDocument.Block(
                id, ParsedDocument.Kind.TEXT, start, end, null, null, null, null, List.of());
    }

    private static ParsedDocument.Block page(String id, int start, int end, int page) {
        return new ParsedDocument.Block(
                id, ParsedDocument.Kind.PDF_PAGE, start, end, page, null, null, null, List.of());
    }

    private static ParsedDocument extract(String name, byte[] bytes) throws Exception {
        return new FileParserService()
                .extractDocument(
                        new MockMultipartFile("file", name, "application/octet-stream", bytes),
                        ExtractionLimits.knowledge(100_000),
                        () -> {});
    }

    private static ParsedDocument.Block row(KnowledgeSourceStructure source, int sheet, int row) {
        return source.blocks().stream()
                .filter(
                        b ->
                                b.kind() == ParsedDocument.Kind.SHEET_ROW
                                        && b.sheetIndex() == sheet
                                        && b.rowNumber() == row)
                .findFirst()
                .orElseThrow();
    }

    private static boolean intersects(KnowledgeChunker.Parent parent, ParsedDocument.Block block) {
        return parent.charStart() < block.charEnd() && parent.charEnd() > block.charStart();
    }

    private static List<KnowledgeModels.Chunk> children(
            KnowledgeChunker.Plan plan, KnowledgeChunker.Parent parent) {
        return plan.children().stream().filter(c -> parent.childIds().contains(c.id())).toList();
    }

    private static void assertPlan(
            KnowledgeSourceStructure source,
            KnowledgeChunker.Plan plan,
            int childChars,
            int maxChunks) {
        String body = source.normalizedText();
        boolean[] covered = new boolean[body.length()];
        assertFalse(plan.parents().isEmpty());
        assertFalse(plan.children().isEmpty());
        assertTrue(plan.children().size() <= maxChunks);
        var assigned = new HashSet<String>();
        int priorParentEnd = 0;
        for (var parent : plan.parents()) {
            assertTrue(parent.charStart() >= priorParentEnd);
            assertTrue(parent.charEnd() > parent.charStart());
            assertTrue(parent.charEnd() - parent.charStart() <= 4 * childChars);
            assertTrue(boundary(body, parent.charStart()));
            assertTrue(boundary(body, parent.charEnd()));
            assertFalse(parent.boundaryKey().isBlank());
            assertFalse(parent.childIds().isEmpty());
            var children = children(plan, parent);
            assertEquals(
                    parent.childIds(), children.stream().map(KnowledgeModels.Chunk::id).toList());
            for (var child : children) {
                assertTrue(assigned.add(child.id()));
                assertTrue(child.charStart() >= parent.charStart());
                assertTrue(child.charEnd() <= parent.charEnd());
            }
            priorParentEnd = parent.charEnd();
        }
        assertEquals(plan.children().size(), assigned.size());
        int ordinal = 0;
        int priorStart = -1;
        for (var child : plan.children()) {
            assertEquals(ordinal, child.ordinal());
            assertEquals("chunk-" + (++ordinal), child.id());
            assertTrue(child.charStart() >= priorStart);
            assertTrue(child.charEnd() > child.charStart());
            assertTrue(child.charEnd() - child.charStart() <= childChars);
            assertTrue(boundary(body, child.charStart()));
            assertTrue(boundary(body, child.charEnd()));
            assertEquals(body.substring(child.charStart(), child.charEnd()), child.text());
            assertFalse(child.text().isBlank());
            assertTrue(child.heading().length() <= 200);
            if (!child.heading().isEmpty())
                assertFalse(
                        Character.isHighSurrogate(
                                child.heading().charAt(child.heading().length() - 1)));
            for (int position = child.charStart(); position < child.charEnd(); position++)
                covered[position] = true;
            priorStart = child.charStart();
        }
        for (int position = 0; position < body.length(); position++)
            if (!Character.isWhitespace(body.charAt(position)))
                assertTrue(
                        covered[position],
                        "Non-whitespace canonical character omitted at " + position);
    }

    private static boolean boundary(String text, int position) {
        return position == 0
                || position == text.length()
                || !Character.isHighSurrogate(text.charAt(position - 1))
                || !Character.isLowSurrogate(text.charAt(position));
    }
}
