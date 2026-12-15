package com.aiassistant.service;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.hwpf.usermodel.ParagraphProperties;
import org.apache.poi.hwpf.usermodel.Range;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.FormulaError;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STFldCharType;
import org.springframework.mock.web.MockMultipartFile;

/**
 * Real PDFBox/POI fixtures for strict source locators, bounded output and unchanged legacy parsing.
 */
class StructuredFileParserTest {
    private static final ExtractionLimits DEFAULTS = ExtractionLimits.knowledge(100_000);
    private final FileParserService parser = new FileParserService();

    static Stream<UploadedFileType> plainTextTypes() {
        return Stream.of(UploadedFileType.values()).filter(UploadedFileType::isText);
    }

    @ParameterizedTest(name = "text type={0}")
    @MethodSource("plainTextTypes")
    void everyExistingTextFormatRetainsNormalizedUnicodeWithoutInventingPhysicalPages(
            UploadedFileType type) throws Exception {
        String input = "标题\r\n华东😀\r尾段\n";
        var parsed =
                parser.extractDocument(
                        textFile("notes" + type.extension().toUpperCase(Locale.ROOT), input),
                        DEFAULTS,
                        () -> {});
        assertEquals("标题\n华东😀\n尾段\n", parsed.normalizedText());
        assertEquals(1, parsed.blocks().size());
        var block = parsed.blocks().getFirst();
        assertEquals(ParsedDocument.Kind.TEXT, block.kind());
        assertEquals(0, block.charStart());
        assertEquals(parsed.normalizedText().length(), block.charEnd());
        assertNull(block.physicalPage());
        assertNull(block.sheetIndex());
        assertTrue(block.cells().isEmpty());
        assertTrue(
                parsed.extractionProfile()
                        .startsWith(FileParserService.STRUCTURED_EXTRACTION_PROFILE));
        assertConsistent(parsed);
        if (type == UploadedFileType.CSV || type == UploadedFileType.TSV)
            assertTrue(parsed.limitations().stream().anyMatch(s -> s.contains("plain text")));
    }

    @Test
    void crlfSplitAcrossReaderBuffersCountsNormalizedCharactersAndRejectsTheWholeOversizeSource()
            throws Exception {
        String source = "x".repeat(2047) + "\r\n😀";
        String expected = "x".repeat(2047) + "\n😀";
        var file = textFile("boundary.txt", source);
        var exact =
                parser.extractDocument(
                        file, limits(expected.length(), 8, 8, 8, 8, 8, 8, 100_000), () -> {});
        assertEquals(expected, exact.normalizedText());
        assertThrows(
                ExtractionLimitException.class,
                () ->
                        parser.extractDocument(
                                file,
                                limits(expected.length() - 1, 8, 8, 8, 8, 8, 8, 100_000),
                                () -> {}));
    }

    static Stream<byte[]> malformedUtf8() {
        return Stream.of(
                new byte[] {(byte) 0xC3, 0x28},
                new byte[] {(byte) 0xE4, (byte) 0xB8},
                new byte[] {(byte) 0xED, (byte) 0xA0, (byte) 0x80},
                new byte[] {(byte) 0xC0, (byte) 0xAF});
    }

    @ParameterizedTest
    @MethodSource("malformedUtf8")
    void strictUtf8RejectsMalformedBytesWhileLegacyTextStillUsesItsExistingReplacementBehavior(
            byte[] bytes) throws Exception {
        var file = binary("invalid.txt", bytes);
        assertThrows(
                CharacterCodingException.class,
                () -> parser.extractDocument(file, DEFAULTS, () -> {}));
        assertTrue(parser.extractText(file).contains("\uFFFD"));
    }

    @Test
    void aLiteralReplacementCharacterIsValidUtf8AndIsNotConfusedWithAReadFailure()
            throws Exception {
        String value = "literal \uFFFD marker 😀";
        assertEquals(
                value,
                parser.extractDocument(textFile("valid.txt", value), DEFAULTS, () -> {})
                        .normalizedText());
    }

    @Test
    void threePagePdfKeepsTheBlankMiddlePageAndUniqueTailAmountOnPhysicalPageThree()
            throws Exception {
        var parsed = parser.extractDocument(pdf(), DEFAULTS, () -> {});
        assertEquals(3, parsed.blocks().size());
        for (int index = 0; index < 3; index++) {
            var page = parsed.blocks().get(index);
            assertEquals(ParsedDocument.Kind.PDF_PAGE, page.kind());
            assertEquals(index + 1, page.physicalPage());
            assertNull(page.sheetIndex());
        }
        assertTrue(span(parsed, parsed.blocks().get(0)).contains("FIRST policy 12.50"));
        assertTrue(span(parsed, parsed.blocks().get(1)).isBlank());
        assertTrue(span(parsed, parsed.blocks().get(2)).contains("TAIL reimbursement 37.25"));
        assertFalse(span(parsed, parsed.blocks().get(0)).contains("37.25"));
        assertConsistent(parsed);
    }

    @Test
    void importedSinglePageExtractionRetainsFontsInheritedFromTheOriginalParentPageTree()
            throws Exception {
        var file = inheritedFontPdf();
        try (var source = Loader.loadPDF(file.getBytes())) {
            assertNotNull(source.getPages().getCOSObject().getDictionaryObject(COSName.RESOURCES));
            for (var page : source.getPages()) {
                assertFalse(page.getCOSObject().containsKey(COSName.RESOURCES));
                assertNotNull(page.getResources());
                assertEquals(
                        "Symbol", page.getResources().getFont(COSName.getPDFName("F1")).getName());
            }
        }
        var parsed = parser.extractDocument(file, DEFAULTS, () -> {});
        assertEquals(
                List.of(1, 2, 3),
                parsed.blocks().stream().map(ParsedDocument.Block::physicalPage).toList());
        assertTrue(span(parsed, parsed.blocks().get(0)).contains("αβγ"));
        assertTrue(span(parsed, parsed.blocks().get(1)).isBlank());
        assertTrue(span(parsed, parsed.blocks().get(2)).contains("πσ 37.25"));
        assertConsistent(parsed);
    }

    @Test
    void pdfPageAndBlockLimitsRejectRatherThanRelabelOrDropTheTail() throws Exception {
        var file = pdf();
        assertEquals(
                3,
                parser.extractDocument(file, limits(100_000, 3, 8, 8, 8, 8, 3, 100_000), () -> {})
                        .blocks()
                        .size());
        assertThrows(
                ExtractionLimitException.class,
                () ->
                        parser.extractDocument(
                                file, limits(100_000, 2, 8, 8, 8, 8, 8, 100_000), () -> {}));
        assertThrows(
                ExtractionLimitException.class,
                () ->
                        parser.extractDocument(
                                file, limits(100_000, 3, 8, 8, 8, 8, 2, 100_000), () -> {}));
    }

    @Test
    void aPdfWriterLimitIsNotHiddenInsideAReflectiveGenericParserFailure() throws Exception {
        var error =
                assertThrows(
                        ExtractionLimitException.class,
                        () ->
                                parser.extractDocument(
                                        pdf(), limits(5, 8, 8, 8, 8, 8, 8, 100_000), () -> {}));
        assertTrue(error.getMessage().contains("Extracted-text"));
    }

    @Test
    void cancellationThrownFromInsidePdfTextWriterKeepsItsOriginalIdentity() throws Exception {
        var expected = new CancellationException("PDF writer cancelled");
        var enteredWriter = new AtomicBoolean();
        Runnable check =
                () -> {
                    boolean inPdfText =
                            StackWalker.getInstance()
                                    .walk(
                                            frames ->
                                                    frames.anyMatch(
                                                            frame ->
                                                                    frame.getClassName()
                                                                            .startsWith(
                                                                                    "org.apache.pdfbox.text.")));
                    if (inPdfText) {
                        enteredWriter.set(true);
                        throw expected;
                    }
                };
        assertSame(
                expected,
                assertThrows(
                        CancellationException.class,
                        () -> parser.extractDocument(pdf(), DEFAULTS, check)));
        assertTrue(enteredWriter.get());
    }

    @ParameterizedTest(name = "xlsx={0}")
    @ValueSource(booleans = {true, false})
    void worksheetsPreserveSparseOriginalCoordinatesAndDisplayValues(boolean modern)
            throws Exception {
        var parsed = parser.extractDocument(workbook(modern), DEFAULTS, () -> {});
        var fifth = row(parsed, 0, 5);
        assertEquals("订单", fifth.sheetName());
        assertEquals("华东\t\t1,234.50\n", span(parsed, fifth));
        assertEquals(
                List.of(1, 3), fifth.cells().stream().map(ParsedDocument.Cell::column).toList());
        assertEquals("华东", cell(parsed, fifth, 1));
        assertEquals("1,234.50", cell(parsed, fifth, 3));
        var ninth = row(parsed, 0, 9);
        assertEquals("\t\t\t72%\n", span(parsed, ninth));
        assertEquals("72%", cell(parsed, ninth, 4));
        var twelfth = row(parsed, 0, 12);
        assertEquals("2026-12-06", cell(parsed, twelfth, 2));
        assertEquals("0012", cell(parsed, twelfth, 3));
        var other = row(parsed, 1, 2);
        assertEquals("退款", other.sheetName());
        assertEquals("98.25", cell(parsed, other, 3));
        assertTrue(parsed.limitations().stream().anyMatch(s -> s.contains("Hidden")));
        assertTrue(parsed.limitations().stream().anyMatch(s -> s.contains("Merged")));
        var merged = row(parsed, 0, 15);
        assertEquals(1, merged.cells().size());
        assertEquals("Merged original", cell(parsed, merged, 1));
        assertConsistent(parsed);
    }

    @ParameterizedTest(name = "hidden columns xlsx={0}")
    @ValueSource(booleans = {true, false})
    void reportStoredValuesInHiddenColumnsWithoutDisclosingTheirContent(boolean modern)
            throws Exception {
        try (Workbook workbook = modern ? new XSSFWorkbook() : new HSSFWorkbook();
                var output = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("表格");
            sheet.setColumnHidden(2, true);
            sheet.createRow(0).createCell(0).setCellValue("可见");
            var filename = modern ? "columns.xlsx" : "columns.xls";
            workbook.write(output);
            var visible =
                    parser.extractDocument(
                            binary(filename, output.toByteArray()), DEFAULTS, () -> {});
            assertFalse(visible.limitations().stream().anyMatch(s -> s.contains("Hidden")));
            output.reset();
            sheet.createRow(1).createCell(2).setCellValue("合成内容甲");
            sheet.createRow(2).createCell(2).setCellValue("合成内容乙");
            workbook.write(output);
            var parsed =
                    parser.extractDocument(
                            binary(filename, output.toByteArray()), DEFAULTS, () -> {});
            assertEquals("合成内容甲", cell(parsed, row(parsed, 0, 2), 3));
            assertEquals("合成内容乙", cell(parsed, row(parsed, 0, 3), 3));
            assertEquals(
                    1,
                    parsed.limitations().stream()
                            .filter(s -> s.contains("Hidden columns"))
                            .count());
            assertFalse(parsed.limitations().toString().contains("合成内容"));
        }
    }

    @ParameterizedTest(name = "xlsx={0}")
    @ValueSource(booleans = {true, false})
    void formulasUseUnverifiedStoredCachesAndNeverRecalculateThem(boolean modern) throws Exception {
        var parsed = parser.extractDocument(workbook(modern), DEFAULTS, () -> {});
        var formulas = row(parsed, 0, 18);
        var cached =
                formulas.cells().stream().filter(c -> c.column() == 1).findFirst().orElseThrow();
        assertEquals("FORMULA_CACHED", cached.valueKind());
        assertEquals("777", cell(parsed, formulas, 1));
        assertTrue(parsed.limitations().stream().anyMatch(s -> s.contains("never recalculated")));
        var error =
                formulas.cells().stream().filter(c -> c.column() == 5).findFirst().orElseThrow();
        assertEquals("ERROR", error.valueKind());
        assertEquals("#DIV/0!", cell(parsed, formulas, 5));
        if (modern) {
            var missing =
                    formulas.cells().stream()
                            .filter(c -> c.column() == 3)
                            .findFirst()
                            .orElseThrow();
            assertEquals("FORMULA_UNCACHED", missing.valueKind());
            assertEquals("[未计算公式]", cell(parsed, formulas, 3));
        } else {
            assertTrue(
                    parsed.limitations().stream().anyMatch(s -> s.contains("Legacy XLS formula")));
        }
    }

    @ParameterizedTest(name = "xlsx={0}")
    @ValueSource(booleans = {true, false})
    void aFarSparseRowDoesNotConsumeOrInventAllInterveningRows(boolean modern) throws Exception {
        int originalRow = modern ? 1_048_576 : 65_536;
        byte[] bytes;
        try (Workbook workbook = modern ? new XSSFWorkbook() : new HSSFWorkbook();
                var output = new ByteArrayOutputStream()) {
            workbook.createSheet("稀疏")
                    .createRow(originalRow - 1)
                    .createCell(2)
                    .setCellValue("tail-only");
            workbook.write(output);
            bytes = output.toByteArray();
        }
        var parsed =
                parser.extractDocument(
                        binary("sparse" + (modern ? ".xlsx" : ".xls"), bytes),
                        limits(100_000, 8, 1, 1, 3, 1, 2, 100_000),
                        () -> {});
        assertEquals(2, parsed.blocks().size());
        var row = row(parsed, 0, originalRow);
        assertEquals("\t\ttail-only\n", span(parsed, row));
        assertEquals(3, row.cells().getFirst().column());
        assertTrue(parsed.normalizedText().length() < 100);
        assertConsistent(parsed);
    }

    @ParameterizedTest(name = "xlsx={0}")
    @ValueSource(booleans = {true, false})
    void explicitBlankCellsHaveZeroLengthSpansWithoutCollapsingTheirColumn(boolean modern)
            throws Exception {
        byte[] bytes;
        try (Workbook workbook = modern ? new XSSFWorkbook() : new HSSFWorkbook();
                var output = new ByteArrayOutputStream()) {
            var row = workbook.createSheet("空列").createRow(0);
            row.createCell(0).setCellValue("name");
            row.createCell(1, CellType.BLANK);
            row.createCell(2).setCellValue("tail");
            workbook.write(output);
            bytes = output.toByteArray();
        }
        var parsed =
                parser.extractDocument(
                        binary("blank" + (modern ? ".xlsx" : ".xls"), bytes), DEFAULTS, () -> {});
        var row = row(parsed, 0, 1);
        assertEquals("name\t\ttail\n", span(parsed, row));
        assertEquals(3, row.cells().size());
        var blank = row.cells().get(1);
        assertEquals("BLANK", blank.valueKind());
        assertEquals(2, blank.column());
        assertEquals(blank.charStart(), blank.charEnd());
        assertConsistent(parsed);
    }

    static Stream<String> worksheetLimits() {
        return Stream.of("sheets", "rows", "columns", "cells", "blocks", "metadata", "chars");
    }

    @ParameterizedTest(name = "limit={0}")
    @MethodSource("worksheetLimits")
    void eachIndependentWorksheetResourceLimitRejectsWithoutReturningAPartialDocument(String bound)
            throws Exception {
        var limits =
                switch (bound) {
                    case "sheets" -> limits(100_000, 8, 1, 8, 8, 32, 32, 100_000);
                    case "rows" -> limits(100_000, 8, 8, 1, 8, 32, 32, 100_000);
                    case "columns" -> limits(100_000, 8, 8, 8, 2, 32, 32, 100_000);
                    case "cells" -> limits(100_000, 8, 8, 8, 8, 1, 32, 100_000);
                    case "blocks" -> limits(100_000, 8, 8, 8, 8, 32, 1, 100_000);
                    case "metadata" -> limits(100_000, 8, 8, 8, 8, 32, 32, 1000);
                    case "chars" -> limits(5, 8, 8, 8, 8, 32, 32, 100_000);
                    default -> throw new AssertionError("Unknown bound");
                };
        assertThrows(
                ExtractionLimitException.class,
                () -> parser.extractDocument(resourceWorkbook(), limits, () -> {}));
    }

    @Test
    void exactWorksheetCountsIncludeOnlyOriginalRowsAndActualCells() throws Exception {
        var parsed =
                parser.extractDocument(
                        resourceWorkbook(), limits(100_000, 8, 2, 3, 3, 4, 5, 100_000), () -> {});
        assertEquals(5, parsed.blocks().size());
        assertEquals(
                3,
                parsed.blocks().stream()
                        .filter(b -> b.kind() == ParsedDocument.Kind.SHEET_ROW)
                        .count());
        assertEquals(4, parsed.blocks().stream().mapToLong(b -> b.cells().size()).sum());
    }

    @Test
    void metadataMeasurementHasAnInclusiveBoundaryAndImmutableSourceLists() throws Exception {
        var file = textFile("metadata.txt", "hello😀");
        var first = parser.extractDocument(file, DEFAULTS, () -> {});
        long budget =
                ParsedDocument.metadataChars(first.blocks())
                        + 128L
                        + 6L * first.extractionProfile().length();
        var exact =
                parser.extractDocument(
                        file, limits(100, 1, 1, 1, 1, 1, 1, Math.toIntExact(budget)), () -> {});
        assertEquals(first, exact);
        assertThrows(
                ExtractionLimitException.class,
                () ->
                        parser.extractDocument(
                                file,
                                limits(100, 1, 1, 1, 1, 1, 1, Math.toIntExact(budget - 1)),
                                () -> {}));
        assertThrows(UnsupportedOperationException.class, () -> exact.blocks().clear());
        assertThrows(
                UnsupportedOperationException.class,
                () -> exact.blocks().getFirst().cells().clear());
        assertThrows(UnsupportedOperationException.class, () -> exact.limitations().clear());
        var cells = new ArrayList<ParsedDocument.Cell>();
        var blocks = new ArrayList<ParsedDocument.Block>();
        var block =
                new ParsedDocument.Block(
                        "row", ParsedDocument.Kind.SHEET_ROW, 0, 0, null, 0, "表", 1, cells);
        blocks.add(block);
        var copy = new ParsedDocument("", "fixture-v1", blocks, new ArrayList<>());
        cells.add(new ParsedDocument.Cell(1, 0, 0, "BLANK"));
        blocks.clear();
        assertEquals(1, copy.blocks().size());
        assertTrue(copy.blocks().getFirst().cells().isEmpty());
    }

    @Test
    void docxParagraphsAndRealTableCellsStayReadableWithoutFakePageNumbers() throws Exception {
        byte[] bytes;
        try (var document = new XWPFDocument();
                var out = new ByteArrayOutputStream()) {
            document.createParagraph().createRun().setText("中文 policy 😀");
            var table = document.createTable(2, 2);
            table.getRow(0).getCell(0).setText("地区");
            table.getRow(0).getCell(1).setText("金额");
            table.getRow(1).getCell(0).setText("华东");
            table.getRow(1).getCell(1).setText("37.25");
            document.createParagraph().createRun().setText("Tail paragraph");
            document.write(out);
            bytes = out.toByteArray();
        }
        var parsed = parser.extractDocument(binary("paragraphs.docx", bytes), DEFAULTS, () -> {});
        assertTrue(parsed.normalizedText().contains("中文 policy 😀"));
        assertTrue(parsed.normalizedText().contains("金额"));
        assertTrue(parsed.normalizedText().contains("37.25"));
        assertTrue(parsed.normalizedText().contains("Tail paragraph"));
        assertTrue(
                parsed.blocks().stream()
                        .allMatch(
                                b ->
                                        b.kind() == ParsedDocument.Kind.TEXT
                                                && b.physicalPage() == null));
        assertConsistent(parsed);
        assertThrows(
                ExtractionLimitException.class,
                () ->
                        parser.extractDocument(
                                binary("paragraphs.docx", bytes),
                                limits(5, 8, 8, 8, 8, 32, 32, 100_000),
                                () -> {}));
    }

    @Test
    void legacyDocFixtureStillExtractsBoundedStoredParagraphs() throws Exception {
        try (var input = getClass().getResourceAsStream("/files/simple.doc")) {
            assertNotNull(input);
            var file = binary("legacy.doc", input.readAllBytes());
            var parsed = parser.extractDocument(file, DEFAULTS, () -> {});
            assertTrue(
                    parsed.normalizedText()
                            .contains("This is a simple file created with Word 97-SR2."));
            assertTrue(parsed.blocks().stream().allMatch(b -> b.physicalPage() == null));
            assertConsistent(parsed);
        }
    }

    private record DocFieldCase(List<String> paragraphs, String expected) {}

    static Stream<DocFieldCase> visibleDocFields() {
        return Stream.of(
                new DocFieldCase(
                        List.of("Limit: \u0013 IF 1 = 1 \"700\" \"500\" \u0014700\u0015 CNY"),
                        "Limit: 700 CNY\n"),
                new DocFieldCase(
                        List.of(
                                "Limit: \u0013 IF 1 = 1",
                                " \"700\" \"500\"",
                                "\u0014700\u0015 CNY"),
                        "Limit: 700 CNY\n"),
                new DocFieldCase(
                        List.of("Limit: \u0013 IF 1 = 1 \"700\" \"500\" \u0014700", "CNY\u0015"),
                        "Limit: 700\nCNY\n"),
                new DocFieldCase(
                        List.of(
                                "Limit: \u0013 IF 1 = 1 \"700\" \"500\" \u0014"
                                        + "\u0013 IF 1 = 1 \"700\" \"400\" \u0014700\u0015\u0015"),
                        "Limit: 700\n"),
                new DocFieldCase(
                        List.of(
                                "Limit: \u0013 IF \u0013 REF hidden \u0014999\u0015"
                                        + " = 1 \"700\" \"500\" \u0014700\u0015"),
                        "Limit: 700\n"),
                new DocFieldCase(
                        List.of(
                                "Limit: \u0013 IF 1 = 1 \"700\" \"500\" \u0014700\u0015"
                                        + " plus \u0013 IF 1 = 1 \"80\" \"50\" \u001480\u0015"),
                        "Limit: 700 plus 80\n"));
    }

    @ParameterizedTest(name = "DOC visible fields={index}")
    @MethodSource("visibleDocFields")
    void actualBinaryDocFieldsRetainOnlyEachStoredVisibleResultAcrossParagraphsAndNesting(
            DocFieldCase example) throws Exception {
        var file = legacyDoc(example.paragraphs());
        var parsed = parser.extractDocument(file, DEFAULTS, () -> {});
        assertEquals(example.expected(), parsed.normalizedText());
        assertEquals(1, parsed.normalizedText().split("700", -1).length - 1);
        for (String hidden :
                List.of("IF", "REF", "500", "400", "999", "\u0013", "\u0014", "\u0015"))
            assertFalse(parsed.normalizedText().contains(hidden), hidden);
        assertTrue(parsed.extractionProfile().endsWith("/doc-story-field-results-v2"));
        assertTrue(parsed.limitations().stream().anyMatch(s -> s.contains("may be stale")));
        assertConsistent(parsed);
        assertTrue(parser.extractText(file).contains("700"));
    }

    static Stream<String> malformedDocFields() {
        return Stream.of(
                "\u0013 IF 1 = 1 \"700\" \"500\" \u0015",
                "\u0013 IF 1 = 1 \"700\" \"500\" \u0014\u0015",
                "\u0013 IF 1 = 1 \"700\" \"500\" \u0014 \t\u0015",
                "\u0013 IF 1 = 1 \"700\" \"500\"",
                "\u0013 IF 1 = 1 \"700\" \"500\" \u0014700",
                "\u0014700",
                "700\u0015",
                "\u0013 IF 1 = 1 \"700\" \"500\" \u0014700\u0014500\u0015",
                "\u0013 outer \u0014\u0013 hidden \u0015\u0015",
                "\u0013 IF \u0013 REF hidden \u0014700\u0015\u0014\u0015");
    }

    @ParameterizedTest(name = "DOC invalid fields={index}")
    @MethodSource("malformedDocFields")
    void actualBinaryDocWithMissingOrMalformedStoredResultsRejectsTheWholeDocument(String field)
            throws Exception {
        var file = legacyDoc(List.of("Ordinary prefix", "Limit: " + field));
        var error =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> parser.extractDocument(file, DEFAULTS, () -> {}));
        assertTrue(error.getMessage().contains("Word fields"));
        assertTrue(error.getMessage().contains("text export"));
    }

    @Test
    void actualBinaryDocFieldLimitsBoundHiddenInstructionsNestingAndVisibleOutput()
            throws Exception {
        var hidden = legacyDoc(List.of("\u0013 IF " + "x".repeat(5000) + "\u0014700\u0015"));
        var tiny = limits(16, 8, 8, 8, 8, 32, 32, 100_000);
        var traversal =
                assertThrows(
                        ExtractionLimitException.class,
                        () -> parser.extractDocument(hidden, tiny, () -> {}));
        assertTrue(traversal.getMessage().contains("field traversal"));
        var nested =
                legacyDoc(List.of("\u0013 IF \u0014".repeat(65) + "700" + "\u0015".repeat(65)));
        var nesting =
                assertThrows(
                        ExtractionLimitException.class,
                        () -> parser.extractDocument(nested, DEFAULTS, () -> {}));
        assertTrue(nesting.getMessage().contains("field nesting"));
        var visible = legacyDoc(List.of("\u0013 IF \"700\" \"500\" \u0014700\u0015"));
        assertThrows(
                ExtractionLimitException.class,
                () ->
                        parser.extractDocument(
                                visible, limits(2, 8, 8, 8, 8, 32, 32, 100_000), () -> {}));
    }

    @Test
    void actualBinaryDocHiddenFieldScanningRemainsCancellable() throws Exception {
        var file = legacyDoc(List.of("\u0013 IF " + "x".repeat(8192) + "\u0014700\u0015"));
        var checkpoints = new AtomicInteger();
        var cancelled = new CancellationException("cancel hidden field scanning");
        assertSame(
                cancelled,
                assertThrows(
                        CancellationException.class,
                        () ->
                                parser.extractDocument(
                                        file,
                                        DEFAULTS,
                                        () -> {
                                            boolean inScanner =
                                                    StackWalker.getInstance()
                                                            .walk(
                                                                    frames ->
                                                                            frames.filter(
                                                                                            frame ->
                                                                                                    frame.getClassName()
                                                                                                            .startsWith(
                                                                                                                    "com.aiassistant.service.StructuredFileExtractor"))
                                                                                    .findFirst()
                                                                                    .map(
                                                                                            frame ->
                                                                                                    frame.getClassName()
                                                                                                                    .endsWith(
                                                                                                                            "StructuredFileExtractor$DocFields")
                                                                                                            && frame.getMethodName()
                                                                                                                    .equals(
                                                                                                                            "paragraph"))
                                                                                    .orElse(false));
                                            if (inScanner && checkpoints.incrementAndGet() >= 3)
                                                throw cancelled;
                                        })));
        assertEquals(3, checkpoints.get());
    }

    @Test
    void docxFieldInstructionsAreExcludedWithoutDuplicatingTheirCachedVisibleAmounts()
            throws Exception {
        byte[] bytes;
        try (var document = new XWPFDocument();
                var out = new ByteArrayOutputStream()) {
            var paragraph = document.createParagraph();
            paragraph.createRun().setText("Limit: ");
            paragraph.createRun().getCTR().addNewFldChar().setFldCharType(STFldCharType.BEGIN);
            paragraph
                    .createRun()
                    .getCTR()
                    .addNewInstrText()
                    .setStringValue(" IF 1 = 1 \"700\" \"500\" ");
            paragraph.createRun().getCTR().addNewFldChar().setFldCharType(STFldCharType.SEPARATE);
            paragraph.createRun().setText("700");
            paragraph.createRun().getCTR().addNewFldChar().setFldCharType(STFldCharType.END);
            document.write(out);
            bytes = out.toByteArray();
        }
        var parsed = parser.extractDocument(binary("field.docx", bytes), DEFAULTS, () -> {});
        assertEquals("Limit: 700\n", parsed.normalizedText());
        assertConsistent(parsed);
    }

    @Test
    void unsupportedDocxBodyControlsAreRejectedWithoutSilentlyDroppingTheirText() throws Exception {
        byte[] bytes;
        try (var document = new XWPFDocument();
                var out = new ByteArrayOutputStream()) {
            document.createParagraph().createRun().setText("ordinary visible prefix");
            document.getDocument()
                    .getBody()
                    .addNewSdt()
                    .addNewSdtContent()
                    .addNewP()
                    .addNewR()
                    .addNewT()
                    .setStringValue("Must not silently disappear");
            document.write(out);
            bytes = out.toByteArray();
        }
        var error =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                parser.extractDocument(
                                        binary("controls.docx", bytes), DEFAULTS, () -> {}));
        assertTrue(error.getMessage().contains("structured content controls"));
    }

    @Test
    void cancellationBeforeInputPreventsAnyReadAndCancellationDuringTextClosesItsStream()
            throws Exception {
        var expected = new CancellationException("cancelled extraction");
        var unread =
                new MockMultipartFile("file", "never.txt", "text/plain", new byte[] {1}) {
                    @Override
                    public InputStream getInputStream() {
                        throw new AssertionError("Cancelled extraction must not open the source");
                    }
                };
        assertSame(
                expected,
                assertThrows(
                        CancellationException.class,
                        () ->
                                parser.extractDocument(
                                        unread,
                                        DEFAULTS,
                                        () -> {
                                            throw expected;
                                        })));
        var closed = new AtomicBoolean();
        var file =
                new MockMultipartFile("file", "stream.txt", "text/plain", new byte[] {1}) {
                    @Override
                    public InputStream getInputStream() {
                        return new ByteArrayInputStream(
                                "test content".getBytes(StandardCharsets.UTF_8)) {
                            @Override
                            public void close() throws IOException {
                                closed.set(true);
                                super.close();
                            }
                        };
                    }
                };
        assertSame(
                expected,
                assertThrows(
                        CancellationException.class,
                        () ->
                                parser.extractDocument(
                                        file,
                                        DEFAULTS,
                                        () -> {
                                            boolean inWriter =
                                                    StackWalker.getInstance()
                                                            .walk(
                                                                    frames ->
                                                                            frames.anyMatch(
                                                                                    frame ->
                                                                                            frame.getClassName()
                                                                                                    .contains(
                                                                                                            "StructuredFileExtractor$Output$NormalizedWriter")));
                                            if (inWriter) throw expected;
                                        })));
        assertTrue(closed.get());
    }

    @Test
    void strictEntryKeepsSignatureValidationAndRejectsInvalidLimits() {
        assertThrows(
                IllegalArgumentException.class,
                () -> parser.extractDocument(textFile("wrong.pdf", "not pdf"), DEFAULTS, () -> {}));
        assertThrows(
                IllegalArgumentException.class,
                () -> parser.extractDocument(textFile("unknown.exe", "text"), DEFAULTS, () -> {}));
        assertThrows(IllegalArgumentException.class, () -> ExtractionLimits.knowledge(0));
    }

    private static ExtractionLimits limits(
            int chars,
            int pages,
            int sheets,
            int rows,
            int columns,
            int cells,
            int blocks,
            int metadata) {
        return new ExtractionLimits(chars, pages, sheets, rows, columns, cells, blocks, metadata);
    }

    private static MockMultipartFile textFile(String name, String text) {
        return new MockMultipartFile(
                "file", name, "text/plain", text.getBytes(StandardCharsets.UTF_8));
    }

    private static MockMultipartFile binary(String name, byte[] bytes) {
        return new MockMultipartFile("file", name, "application/octet-stream", bytes);
    }

    private static MockMultipartFile legacyDoc(List<String> paragraphs) throws Exception {
        byte[] bytes;
        try (var input = StructuredFileParserTest.class.getResourceAsStream("/files/simple.doc")) {
            assertNotNull(input);
            try (var document = new HWPFDocument(input);
                    var output = new ByteArrayOutputStream()) {
                document.getRange()
                        .replaceText(
                                "This is a simple file created with Word 97-SR2.",
                                paragraphs.getLast());
                // HWPF has no public paragraph-creation API for binary DOC. Its existing paragraph
                // insertion method creates genuine PAPX entries instead of embedding CRs in one
                // paragraph, so cross-paragraph cases exercise separate reloaded Range objects.
                // Prepending also updates the MAIN story length in the FIB; HWPF's insertAfter
                // does not, and then a reloaded main-story range excludes the appended paragraphs.
                var insert =
                        Range.class.getDeclaredMethod(
                                "insertBefore", ParagraphProperties.class, int.class, String.class);
                insert.setAccessible(true);
                for (int index = paragraphs.size() - 2; index >= 0; index--)
                    insert.invoke(
                            document.getRange(),
                            new ParagraphProperties(),
                            0,
                            paragraphs.get(index) + "\r");
                assertEquals(
                        String.join("\r", paragraphs) + "\r",
                        document.getRange().text(),
                        "all fixture paragraphs must belong to the MAIN story before saving");
                document.write(output);
                bytes = output.toByteArray();
            }
        }
        try (var reloaded = new HWPFDocument(new ByteArrayInputStream(bytes))) {
            var range = reloaded.getRange();
            assertEquals(
                    paragraphs.size(),
                    range.numParagraphs(),
                    "fixture must retain real DOC paragraphs");
            for (int index = 0; index < paragraphs.size(); index++)
                assertEquals(
                        paragraphs.get(index) + "\r",
                        range.getParagraph(index).text(),
                        "fixture must retain raw field controls in separate binary DOC paragraphs");
        }
        return binary("fields.doc", bytes);
    }

    private static MockMultipartFile pdf() throws Exception {
        try (var document = new PDDocument();
                var out = new ByteArrayOutputStream()) {
            for (String value : List.of("FIRST policy 12.50", "", "TAIL reimbursement 37.25")) {
                var page = new PDPage();
                document.addPage(page);
                if (!value.isEmpty()) {
                    try (var content = new PDPageContentStream(document, page)) {
                        content.beginText();
                        content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                        content.newLineAtOffset(50, 700);
                        content.showText(value);
                        content.endText();
                    }
                }
            }
            document.save(out);
            return binary("three-pages.pdf", out.toByteArray());
        }
    }

    private static MockMultipartFile inheritedFontPdf() throws Exception {
        try (var document = new PDDocument();
                var out = new ByteArrayOutputStream()) {
            var font = new PDType1Font(Standard14Fonts.FontName.SYMBOL);
            for (String value : List.of("αβγ", "", "πσ 37.25")) {
                var page = new PDPage();
                document.addPage(page);
                if (!value.isEmpty()) {
                    try (var content = new PDPageContentStream(document, page)) {
                        content.beginText();
                        content.setFont(font, 12);
                        content.newLineAtOffset(50, 700);
                        content.showText(value);
                        content.endText();
                    }
                }
            }
            var inherited = document.getPage(0).getResources();
            document.getPages().getCOSObject().setItem(COSName.RESOURCES, inherited.getCOSObject());
            for (var page : document.getPages()) page.getCOSObject().removeItem(COSName.RESOURCES);
            document.save(out);
            return binary("inherited-font-pages.pdf", out.toByteArray());
        }
    }

    private static MockMultipartFile workbook(boolean modern) throws Exception {
        try (Workbook workbook = modern ? new XSSFWorkbook() : new HSSFWorkbook();
                var out = new ByteArrayOutputStream()) {
            var first = workbook.createSheet("订单");
            var fifth = first.createRow(4);
            fifth.createCell(0).setCellValue("华东");
            var amount = fifth.createCell(2);
            amount.setCellValue(1234.5);
            var amountFormat = workbook.createCellStyle();
            amountFormat.setDataFormat(workbook.createDataFormat().getFormat("#,##0.00"));
            amount.setCellStyle(amountFormat);
            var ninth = first.createRow(8);
            ninth.setZeroHeight(true);
            var percentage = ninth.createCell(3);
            percentage.setCellValue(0.72);
            var percentFormat = workbook.createCellStyle();
            percentFormat.setDataFormat(workbook.createDataFormat().getFormat("0%"));
            percentage.setCellStyle(percentFormat);
            var twelfth = first.createRow(11);
            var date = twelfth.createCell(1);
            date.setCellValue(java.time.LocalDate.of(2026, 12, 6));
            var dateFormat = workbook.createCellStyle();
            dateFormat.setDataFormat(workbook.createDataFormat().getFormat("yyyy-mm-dd"));
            date.setCellStyle(dateFormat);
            var identifier = twelfth.createCell(2);
            identifier.setCellValue(12);
            var identifierFormat = workbook.createCellStyle();
            identifierFormat.setDataFormat(workbook.createDataFormat().getFormat("0000"));
            identifier.setCellStyle(identifierFormat);
            first.createRow(14).createCell(0).setCellValue("Merged original");
            first.addMergedRegion(new CellRangeAddress(14, 14, 0, 2));
            var formulas = first.createRow(17);
            var cached = formulas.createCell(0);
            cached.setCellFormula("1+1");
            cached.setCellValue(777);
            assertEquals(CellType.FORMULA, cached.getCellType());
            var uncached = formulas.createCell(2);
            uncached.setCellFormula("2+2");
            if (modern) {
                var raw = ((org.apache.poi.xssf.usermodel.XSSFCell) uncached).getCTCell();
                if (raw.isSetV()) raw.unsetV();
                assertFalse(raw.isSetV());
            }
            formulas.createCell(4).setCellErrorValue(FormulaError.DIV0.getCode());
            var second = workbook.createSheet("退款");
            var other = second.createRow(1);
            other.createCell(0).setCellValue("华东");
            other.createCell(2).setCellValue(98.25);
            workbook.setSheetHidden(1, true);
            workbook.write(out);
            return binary("workbook" + (modern ? ".xlsx" : ".xls"), out.toByteArray());
        }
    }

    private static MockMultipartFile resourceWorkbook() throws Exception {
        try (var workbook = new XSSFWorkbook();
                var output = new ByteArrayOutputStream()) {
            var first = workbook.createSheet("first");
            var row = first.createRow(4);
            row.createCell(0).setCellValue("one");
            row.createCell(2).setCellValue("three");
            first.createRow(8).createCell(0).setCellValue("tail");
            workbook.createSheet("second").createRow(1).createCell(0).setCellValue("other");
            workbook.write(output);
            return binary("resources.xlsx", output.toByteArray());
        }
    }

    private static ParsedDocument.Block row(ParsedDocument parsed, int sheetIndex, int rowNumber) {
        return parsed.blocks().stream()
                .filter(
                        block ->
                                block.kind() == ParsedDocument.Kind.SHEET_ROW
                                        && block.sheetIndex() == sheetIndex
                                        && block.rowNumber() == rowNumber)
                .findFirst()
                .orElseThrow();
    }

    private static String cell(ParsedDocument parsed, ParsedDocument.Block row, int column) {
        var cell =
                row.cells().stream()
                        .filter(value -> value.column() == column)
                        .findFirst()
                        .orElseThrow();
        return parsed.normalizedText().substring(cell.charStart(), cell.charEnd());
    }

    private static String span(ParsedDocument parsed, ParsedDocument.Block block) {
        return parsed.normalizedText().substring(block.charStart(), block.charEnd());
    }

    private static void assertConsistent(ParsedDocument parsed) {
        assertFalse(parsed.normalizedText().contains("\r"));
        assertEquals(
                parsed.blocks().size(),
                parsed.blocks().stream().map(ParsedDocument.Block::id).distinct().count());
        int previousEnd = 0;
        for (var block : parsed.blocks()) {
            assertTrue(block.charStart() >= previousEnd);
            assertTrue(block.charEnd() >= block.charStart());
            assertTrue(block.charEnd() <= parsed.normalizedText().length());
            previousEnd = block.charEnd();
            int previousColumn = 0;
            for (var cell : block.cells()) {
                assertTrue(cell.column() > previousColumn);
                assertTrue(cell.charStart() >= block.charStart());
                assertTrue(cell.charEnd() >= cell.charStart());
                assertTrue(cell.charEnd() <= block.charEnd());
                previousColumn = cell.column();
            }
        }
    }
}
