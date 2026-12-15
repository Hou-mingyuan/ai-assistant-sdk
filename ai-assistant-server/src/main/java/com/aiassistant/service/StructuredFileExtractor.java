package com.aiassistant.service;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Writer;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import org.springframework.web.multipart.MultipartFile;

/**
 * Strict extraction behind the legacy parser's validation. PDFBox and POI stay optional reflective
 * dependencies. Bounds govern traversed/output structure; loading a compressed source is not a
 * separate-process heap or CPU sandbox.
 */
final class StructuredFileExtractor {
    private static final Class<?>[] NO_PARAMETERS = {};
    private static final long MAX_FILE_BYTES = 10 * 1024 * 1024;
    private static final int MAX_WORD_NESTING = 64;

    private StructuredFileExtractor() {}

    static ParsedDocument extract(
            MultipartFile file, UploadedFileType type, ExtractionLimits limits, Runnable check)
            throws IOException {
        String format =
                type.isText()
                        ? "text-newlines-v1"
                        : switch (type) {
                            case PDF -> "pdf-physical-pages-v1";
                            case XLSX -> "xlsx-original-grid-root-locale-v1";
                            case XLS -> "xls-original-grid-root-locale-v1";
                            case DOCX -> "docx-story-paragraphs-v1";
                            case DOC -> "doc-story-field-results-v2";
                            default -> throw new IllegalArgumentException("Unsupported source");
                        };
        var output =
                new Output(
                        limits,
                        check,
                        FileParserService.STRUCTURED_EXTRACTION_PROFILE + "/" + format);
        try {
            check.run();
            if (type.isText()) {
                readText(file, output);
                if (type == UploadedFileType.CSV || type == UploadedFileType.TSV)
                    output.notice(
                            "CSV and TSV are extracted as plain text; quoted fields and multiline records are not interpreted");
            } else {
                byte[] bytes = readBytes(file, check);
                switch (type) {
                    case PDF -> readPdf(bytes, output);
                    case XLSX, XLS -> readWorkbook(bytes, type, output);
                    case DOCX -> readDocx(bytes, output);
                    case DOC -> readDoc(bytes, output);
                    default -> throw new IllegalArgumentException("Unsupported source");
                }
            }
            check.run();
            return output.document();
        } catch (ClassNotFoundException | NoClassDefFoundError ex) {
            throw new IllegalStateException(
                    "Structured "
                            + type.name()
                            + " extraction requires its PDFBox or POI dependency",
                    ex);
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException(
                    "Installed document parser does not support structured "
                            + type.name()
                            + " extraction",
                    ex);
        } catch (IOException | RuntimeException ex) {
            check.run();
            throw ex;
        } catch (Exception ex) {
            check.run();
            throw new IOException("Cannot extract document", ex);
        }
    }

    private static byte[] readBytes(MultipartFile file, Runnable check) throws IOException {
        try (InputStream in = file.getInputStream();
                var bytes = new ByteArrayOutputStream(8192)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                check.run();
                if ((long) bytes.size() + read > MAX_FILE_BYTES)
                    throw new ExtractionLimitException("File size exceeds 10MB limit");
                bytes.write(buffer, 0, read);
            }
            check.run();
            return bytes.toByteArray();
        }
    }

    private static void readText(MultipartFile file, Output output) throws IOException {
        var decoder =
                StandardCharsets.UTF_8
                        .newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT);
        try (var in = new InputStreamReader(file.getInputStream(), decoder)) {
            char[] buffer = new char[2048];
            int read;
            while ((read = in.read(buffer)) != -1) output.writer.write(buffer, 0, read);
        }
        output.block(
                new ParsedDocument.Block(
                        "text-1",
                        ParsedDocument.Kind.TEXT,
                        0,
                        output.length(),
                        null,
                        null,
                        null,
                        null,
                        List.of()));
    }

    private static void readPdf(byte[] bytes, Output output) throws Exception {
        Class<?> loader = Class.forName("org.apache.pdfbox.Loader");
        Class<?> documentType = Class.forName("org.apache.pdfbox.pdmodel.PDDocument");
        Class<?> pageType = Class.forName("org.apache.pdfbox.pdmodel.PDPage");
        Class<?> resourcesType = Class.forName("org.apache.pdfbox.pdmodel.PDResources");
        Class<?> stripperType = Class.forName("org.apache.pdfbox.text.PDFTextStripper");
        try (var opened =
                new Resource(
                        call(
                                loader,
                                null,
                                "loadPDF",
                                new Class<?>[] {byte[].class},
                                (Object) bytes))) {
            output.check.run();
            int pages = (int) call(documentType, opened.value, "getNumberOfPages", NO_PARAMETERS);
            if (pages > output.limits.maxPages()) throw limit("PDF page limit exceeded");
            Object stripper = construct(stripperType, NO_PARAMETERS);
            call(stripperType, stripper, "setLineSeparator", new Class<?>[] {String.class}, "\n");
            call(stripperType, stripper, "setPageStart", new Class<?>[] {String.class}, "");
            call(stripperType, stripper, "setPageEnd", new Class<?>[] {String.class}, "");
            int page = 0;
            // Visiting the original tree once avoids PDFTextStripper rescanning it for every page.
            for (Object sourcePage :
                    (Iterable<?>) call(documentType, opened.value, "getPages", NO_PARAMETERS)) {
                page++;
                output.check.run();
                if (page > output.limits.maxPages()) throw limit("PDF page limit exceeded");
                output.expectBlock();
                if (page > 1) output.append("\n");
                int start = output.length();
                try (var singlePage = new Resource(construct(documentType, NO_PARAMETERS))) {
                    // importPage copies the page/content rather than reparenting the original.
                    Object imported =
                            call(
                                    documentType,
                                    singlePage.value,
                                    "importPage",
                                    new Class<?>[] {pageType},
                                    sourcePage);
                    Object resources = call(pageType, sourcePage, "getResources", NO_PARAMETERS);
                    call(
                            pageType,
                            imported,
                            "setResources",
                            new Class<?>[] {resourcesType},
                            resources);
                    output.check.run();
                    call(
                            stripperType,
                            stripper,
                            "writeText",
                            new Class<?>[] {documentType, Writer.class},
                            singlePage.value,
                            output.writer);
                    output.check.run();
                }
                output.check.run();
                output.block(
                        new ParsedDocument.Block(
                                "pdf-page-" + page,
                                ParsedDocument.Kind.PDF_PAGE,
                                start,
                                output.length(),
                                page,
                                null,
                                null,
                                null,
                                List.of()));
            }
        }
        output.notice(
                "PDF locations are physical pages, not printed page labels; columns, table layout and page coordinates are not reconstructed");
        output.notice("No OCR is performed; blank or scanned pages retain their physical position");
    }

    private static void readWorkbook(byte[] bytes, UploadedFileType type, Output output)
            throws Exception {
        Class<?> workbookType =
                Class.forName(
                        type == UploadedFileType.XLSX
                                ? "org.apache.poi.xssf.usermodel.XSSFWorkbook"
                                : "org.apache.poi.hssf.usermodel.HSSFWorkbook");
        Class<?> workbookApi = Class.forName("org.apache.poi.ss.usermodel.Workbook");
        Class<?> sheetApi = Class.forName("org.apache.poi.ss.usermodel.Sheet");
        Class<?> rowApi = Class.forName("org.apache.poi.ss.usermodel.Row");
        Class<?> cellApi = Class.forName("org.apache.poi.ss.usermodel.Cell");
        Class<?> formatterType = Class.forName("org.apache.poi.ss.usermodel.DataFormatter");
        Object formatter = construct(formatterType, new Class<?>[] {Locale.class}, Locale.ROOT);
        call(
                formatterType,
                formatter,
                "setUseCachedValuesForFormulaCells",
                new Class<?>[] {boolean.class},
                true);
        try (var opened =
                new Resource(
                        construct(
                                workbookType,
                                new Class<?>[] {InputStream.class},
                                new ByteArrayInputStream(bytes)))) {
            output.check.run();
            int sheets = (int) call(workbookApi, opened.value, "getNumberOfSheets", NO_PARAMETERS);
            if (sheets > output.limits.maxSheets()) throw limit("Workbook sheet limit exceeded");
            for (int sheetIndex = 0; sheetIndex < sheets; sheetIndex++) {
                output.check.run();
                output.expectBlock();
                Object sheet =
                        call(
                                workbookApi,
                                opened.value,
                                "getSheetAt",
                                new Class<?>[] {int.class},
                                sheetIndex);
                String name = (String) call(sheetApi, sheet, "getSheetName", NO_PARAMETERS);
                int sheetStart = output.length();
                output.append("--- Sheet: ");
                output.append(name);
                output.append(" ---\n");
                output.block(
                        new ParsedDocument.Block(
                                "sheet-" + sheetIndex,
                                ParsedDocument.Kind.SHEET,
                                sheetStart,
                                output.length(),
                                null,
                                sheetIndex,
                                name,
                                null,
                                List.of()));
                if ((boolean)
                                call(
                                        workbookApi,
                                        opened.value,
                                        "isSheetHidden",
                                        new Class<?>[] {int.class},
                                        sheetIndex)
                        || (boolean)
                                call(
                                        workbookApi,
                                        opened.value,
                                        "isSheetVeryHidden",
                                        new Class<?>[] {int.class},
                                        sheetIndex))
                    output.notice(
                            "Hidden worksheets and rows are included; spreadsheet visibility is not an access-control boundary");
                int mergedRegions =
                        (int) call(sheetApi, sheet, "getNumMergedRegions", NO_PARAMETERS);
                if (mergedRegions > output.limits.maxBlocks())
                    throw limit("Workbook merged-region limit exceeded");
                if (mergedRegions > 0)
                    output.notice(
                            "Merged cells are not filled down or across; only original stored cell values are extracted");

                // Visibility belongs to the sheet. Check each populated column only once.
                var checkedColumns = new BitSet();
                for (Object row : (Iterable<?>) sheet) {
                    output.check.run();
                    output.row();
                    output.expectBlock();
                    int rowNumber = (int) call(rowApi, row, "getRowNum", NO_PARAMETERS) + 1;
                    int columns =
                            ((Number) call(rowApi, row, "getLastCellNum", NO_PARAMETERS))
                                    .intValue();
                    if (columns > output.limits.maxColumns())
                        throw limit("Workbook column limit exceeded");
                    if ((boolean) call(rowApi, row, "getZeroHeight", NO_PARAMETERS))
                        output.notice(
                                "Hidden worksheets and rows are included; spreadsheet visibility is not an access-control boundary");
                    int start = output.length();
                    var cells = new ArrayList<ParsedDocument.Cell>();
                    long pendingMetadata = 0;
                    for (int column = 0; column < columns; column++) {
                        output.check.run();
                        if (column > 0) output.append("\t");
                        Object cell =
                                call(rowApi, row, "getCell", new Class<?>[] {int.class}, column);
                        if (cell == null) continue;
                        output.cell();
                        if (!checkedColumns.get(column)) {
                            checkedColumns.set(column);
                            if ((boolean)
                                    call(
                                            sheetApi,
                                            sheet,
                                            "isColumnHidden",
                                            new Class<?>[] {int.class},
                                            column))
                                output.notice(
                                        "Hidden columns are included; spreadsheet visibility is not an access-control boundary");
                        }
                        String kind = valueKind(cell, cellApi, type);
                        pendingMetadata += 96L + 6L * kind.length();
                        output.metadataRoom(pendingMetadata + 512L + 6L * name.length());
                        int cellStart = output.length();
                        if (kind.equals("FORMULA_UNCACHED")) {
                            output.append("[未计算公式]");
                        } else {
                            String value =
                                    (String)
                                            call(
                                                    formatterType,
                                                    formatter,
                                                    "formatCellValue",
                                                    new Class<?>[] {cellApi},
                                                    cell);
                            output.append(value);
                        }
                        output.check.run();
                        cells.add(
                                new ParsedDocument.Cell(
                                        column + 1, cellStart, output.length(), kind));
                        if (kind.startsWith("FORMULA_"))
                            output.notice(
                                    "Formula values use stored caches which may be stale; formulas and external workbooks are never recalculated or fetched");
                        if (type == UploadedFileType.XLS && kind.startsWith("FORMULA_"))
                            output.notice(
                                    "Legacy XLS formula records do not certify when or whether their cached values were recalculated");
                        if (kind.equals("ERROR"))
                            output.notice(
                                    "Spreadsheet error cells are retained as displayed errors, not treated as numeric facts");
                    }
                    output.append("\n");
                    output.block(
                            new ParsedDocument.Block(
                                    "sheet-" + sheetIndex + "-row-" + rowNumber,
                                    ParsedDocument.Kind.SHEET_ROW,
                                    start,
                                    output.length(),
                                    null,
                                    sheetIndex,
                                    name,
                                    rowNumber,
                                    cells));
                }
            }
        }
        output.notice(
                "Spreadsheet coordinates use original sheets, rows and columns; no row is assumed to be an authoritative table header");
    }

    private static String valueKind(Object cell, Class<?> cellApi, UploadedFileType type)
            throws Exception {
        String kind = call(cellApi, cell, "getCellType", NO_PARAMETERS).toString();
        if (kind.equals("FORMULA")) {
            String cached =
                    call(cellApi, cell, "getCachedFormulaResultType", NO_PARAMETERS).toString();
            if (type == UploadedFileType.XLSX) {
                Class<?> xssf = Class.forName("org.apache.poi.xssf.usermodel.XSSFCell");
                Class<?> ctCell =
                        Class.forName("org.openxmlformats.schemas.spreadsheetml.x2006.main.CTCell");
                Object raw = call(xssf, cell, "getCTCell", NO_PARAMETERS);
                if (!(boolean) call(ctCell, raw, "isSetV", NO_PARAMETERS))
                    return "FORMULA_UNCACHED";
                String value = (String) call(ctCell, raw, "getV", NO_PARAMETERS);
                if (value == null || (value.isBlank() && !cached.equals("STRING")))
                    return "FORMULA_UNCACHED";
            }
            return cached.equals("BLANK") || cached.equals("_NONE")
                    ? "FORMULA_UNCACHED"
                    : "FORMULA_CACHED";
        }
        return switch (kind) {
            case "STRING" -> "TEXT";
            case "NUMERIC", "BOOLEAN", "BLANK", "ERROR" -> kind;
            case "_NONE" -> "BLANK";
            default -> throw new IllegalArgumentException("Unsupported spreadsheet cell type");
        };
    }

    private static void readDocx(byte[] bytes, Output output) throws Exception {
        Class<?> documentType = Class.forName("org.apache.poi.xwpf.usermodel.XWPFDocument");
        try (var opened =
                new Resource(
                        construct(
                                documentType,
                                new Class<?>[] {InputStream.class},
                                new ByteArrayInputStream(bytes)))) {
            output.check.run();
            for (Object header :
                    (List<?>) call(documentType, opened.value, "getHeaderList", NO_PARAMETERS))
                wordBody(header, output, 0);
            wordBody(opened.value, output, 0);
            // XWPFParagraph.getText already includes referenced note text. Walking note stories
            // again duplicates their business facts; unreferenced note parts are not body text.
            for (Object footer :
                    (List<?>) call(documentType, opened.value, "getFooterList", NO_PARAMETERS))
                wordBody(footer, output, 0);
        }
        output.notice(
                "Word text is extracted by stored paragraphs and table cells; rendered pages, floating shapes and visual table layout are not reconstructed");
    }

    private static void wordBody(Object body, Output output, int depth) throws Exception {
        output.check.run();
        if (depth > MAX_WORD_NESTING) throw limit("Word table nesting limit exceeded");
        Class<?> bodyApi = Class.forName("org.apache.poi.xwpf.usermodel.IBody");
        Class<?> elementApi = Class.forName("org.apache.poi.xwpf.usermodel.IBodyElement");
        Class<?> paragraphApi = Class.forName("org.apache.poi.xwpf.usermodel.XWPFParagraph");
        Class<?> tableApi = Class.forName("org.apache.poi.xwpf.usermodel.XWPFTable");
        Class<?> rowApi = Class.forName("org.apache.poi.xwpf.usermodel.XWPFTableRow");
        for (Object element : (List<?>) call(bodyApi, body, "getBodyElements", NO_PARAMETERS)) {
            output.check.run();
            String kind = call(elementApi, element, "getElementType", NO_PARAMETERS).toString();
            if (kind.equals("PARAGRAPH")) {
                output.expectBlock();
                String text = (String) call(paragraphApi, element, "getText", NO_PARAMETERS);
                output.check.run();
                output.paragraph(text);
            } else if (kind.equals("TABLE")) {
                for (Object row : (List<?>) call(tableApi, element, "getRows", NO_PARAMETERS)) {
                    output.row();
                    List<?> cells = (List<?>) call(rowApi, row, "getTableCells", NO_PARAMETERS);
                    if (cells.size() > output.limits.maxColumns())
                        throw limit("Word table column limit exceeded");
                    for (int index = 0; index < cells.size(); index++) {
                        output.cell();
                        if (index > 0) output.append("\t");
                        wordBody(cells.get(index), output, depth + 1);
                    }
                    output.append("\n");
                }
            } else if (kind.equals("CONTENTCONTROL")) {
                throw new IllegalArgumentException(
                        "Word structured content controls require a text export before knowledge ingestion");
            } else {
                throw new IllegalArgumentException(
                        "Unsupported Word body structure; provide a text export");
            }
        }
    }

    private static void readDoc(byte[] bytes, Output output) throws Exception {
        Class<?> documentType = Class.forName("org.apache.poi.hwpf.HWPFDocument");
        Class<?> rangeApi = Class.forName("org.apache.poi.hwpf.usermodel.Range");
        try (var opened =
                new Resource(
                        construct(
                                documentType,
                                new Class<?>[] {InputStream.class},
                                new ByteArrayInputStream(bytes)))) {
            output.check.run();
            Object range = call(documentType, opened.value, "getOverallRange", NO_PARAMETERS);
            int paragraphs = (int) call(rangeApi, range, "numParagraphs", NO_PARAMETERS);
            if (paragraphs > output.limits.maxBlocks())
                throw limit("Word paragraph limit exceeded");
            var fields = new DocFields(output, wordStoryEnds(documentType, opened.value));
            for (int index = 0; index < paragraphs; index++) {
                output.check.run();
                output.expectBlock();
                Object paragraph =
                        call(rangeApi, range, "getParagraph", new Class<?>[] {int.class}, index);
                String text = (String) call(rangeApi, paragraph, "text", NO_PARAMETERS);
                int offset = (int) call(rangeApi, paragraph, "getStartOffset", NO_PARAMETERS);
                output.check.run();
                int start = output.length();
                fields.paragraph(text, offset);
                if (fields.visible()
                        && (output.length() == start
                                || output.text.charAt(output.length() - 1) != '\n'))
                    output.append("\n");
                output.block(
                        new ParsedDocument.Block(
                                "text-" + (index + 1),
                                ParsedDocument.Kind.TEXT,
                                start,
                                output.length(),
                                null,
                                null,
                                null,
                                null,
                                List.of()));
            }
            fields.finish();
        }
        output.notice(
                "Legacy Word sources retain stored paragraph text; rendered pages and visual table structure are unavailable");
    }

    private static List<Integer> wordStoryEnds(Class<?> documentType, Object document)
            throws Exception {
        Class<?> storyApi = Class.forName("org.apache.poi.hwpf.model.SubdocumentType");
        Class<?> fibApi = Class.forName("org.apache.poi.hwpf.model.FileInformationBlock");
        Object fib = call(documentType, document, "getFileInformationBlock", NO_PARAMETERS);
        var ends = new ArrayList<Integer>();
        long end = 0;
        for (Object story : (List<?>) storyApi.getField("ORDERED").get(null)) {
            int length =
                    (int)
                            call(
                                    fibApi,
                                    fib,
                                    "getSubdocumentTextStreamLength",
                                    new Class<?>[] {storyApi},
                                    story);
            if (length < 0) throw invalidWordFields();
            end += length;
            if (end > Integer.MAX_VALUE) throw limit("Word story length limit exceeded");
            if (length > 0) ends.add((int) end);
        }
        return ends;
    }

    private static IllegalArgumentException invalidWordFields() {
        return new IllegalArgumentException(
                "Word fields contain a missing stored result or malformed delimiters; recalculate and save the document or provide a text export before knowledge ingestion");
    }

    /**
     * A field's instruction and cached result can span paragraphs. A nested field in an instruction
     * stays hidden even when that nested field has its own result. Never evaluate instructions.
     */
    private static final class DocFields {
        private final Output output;
        private final List<Integer> storyEnds;
        private final List<Field> stack = new ArrayList<>();
        private final long maxVisited;
        private long visited;
        private int hiddenInstructions;
        private int nextStory;

        private DocFields(Output output, List<Integer> storyEnds) {
            this.output = output;
            this.storyEnds = storyEnds;
            // Output limits alone do not bound a large hidden instruction. Keep scanning bounded
            // without retaining instructions, in addition to the existing file and paragraph caps.
            maxVisited = 4096L + 16L * output.limits.maxChars();
        }

        private void paragraph(String text, int offset) {
            output.check.run();
            if (text == null) return;
            for (int index = 0; index < text.length(); index++) {
                if (index % 256 == 0) output.check.run();
                while (nextStory < storyEnds.size()
                        && (long) offset + index >= storyEnds.get(nextStory)) {
                    finish();
                    nextStory++;
                }
                if (++visited > maxVisited) throw limit("Word field traversal limit exceeded");
                char value = text.charAt(index);
                switch (value) {
                    case '\u0013' -> {
                        if (stack.size() >= MAX_WORD_NESTING)
                            throw limit("Word field nesting limit exceeded");
                        output.notice(
                                "Legacy Word fields use only stored visible results, which may be stale; field instructions are excluded and never evaluated");
                        stack.add(new Field());
                        hiddenInstructions++;
                    }
                    case '\u0014' -> {
                        if (stack.isEmpty() || stack.getLast().inResult) throw invalidWordFields();
                        stack.getLast().inResult = true;
                        hiddenInstructions--;
                    }
                    case '\u0015' -> {
                        if (stack.isEmpty()
                                || !stack.getLast().inResult
                                || !stack.getLast().hasResult) throw invalidWordFields();
                        stack.removeLast();
                    }
                    default -> {
                        if (!Character.isWhitespace(value) && !Character.isISOControl(value)) {
                            for (int field = stack.size() - 1; field >= 0; field--) {
                                if (!stack.get(field).inResult) break;
                                stack.get(field).hasResult = true;
                            }
                        }
                        if (visible()) output.writer.character(value == '\u0007' ? '\t' : value);
                    }
                }
            }
            output.check.run();
        }

        private boolean visible() {
            return hiddenInstructions == 0;
        }

        private void finish() {
            output.check.run();
            if (!stack.isEmpty()) throw invalidWordFields();
        }

        private static final class Field {
            private boolean inResult;
            private boolean hasResult;
        }
    }

    private static Object construct(Class<?> type, Class<?>[] parameters, Object... values)
            throws Exception {
        try {
            return type.getConstructor(parameters).newInstance(values);
        } catch (InvocationTargetException ex) {
            throw unwrap(ex);
        }
    }

    private static Object call(
            Class<?> type, Object target, String method, Class<?>[] parameters, Object... values)
            throws Exception {
        try {
            return type.getMethod(method, parameters).invoke(target, values);
        } catch (InvocationTargetException ex) {
            throw unwrap(ex);
        }
    }

    private static Exception unwrap(InvocationTargetException wrapper) {
        Throwable cause = wrapper.getCause();
        if (cause instanceof Error error) throw error;
        if (cause instanceof Exception exception) return exception;
        return new IOException("Document parser invocation failed", cause);
    }

    private static ExtractionLimitException limit(String reason) {
        return new ExtractionLimitException(reason);
    }

    private static final class Resource implements AutoCloseable {
        private final Object value;

        private Resource(Object value) {
            this.value = value;
        }

        @Override
        public void close() throws Exception {
            call(value.getClass(), value, "close", NO_PARAMETERS);
        }
    }

    private static final class Output {
        private final ExtractionLimits limits;
        private final Runnable check;
        private final String profile;
        private final StringBuilder text = new StringBuilder();
        private final List<ParsedDocument.Block> blocks = new ArrayList<>();
        private final LinkedHashSet<String> notices = new LinkedHashSet<>();
        private final NormalizedWriter writer = new NormalizedWriter();
        private long metadata;
        private int rows;
        private int cells;

        private Output(ExtractionLimits limits, Runnable check, String profile) {
            this.limits = limits;
            this.check = check;
            this.profile = profile;
            metadata = 128L + 6L * profile.length();
            metadataRoom(0);
        }

        private int length() {
            return text.length();
        }

        private void append(String value) throws IOException {
            if (value != null) writer.write(value);
        }

        private void expectBlock() {
            check.run();
            if (blocks.size() >= limits.maxBlocks()) throw limit("Source block limit exceeded");
        }

        private void block(ParsedDocument.Block block) {
            expectBlock();
            long required = ParsedDocument.metadataChars(List.of(block));
            metadataRoom(required);
            blocks.add(block);
            metadata += required;
        }

        private void row() {
            check.run();
            if (++rows > limits.maxRows()) throw limit("Source row limit exceeded");
        }

        private void cell() {
            check.run();
            if (++cells > limits.maxCells()) throw limit("Source cell limit exceeded");
        }

        private void metadataRoom(long additional) {
            if (metadata + additional > limits.maxMetadataChars())
                throw limit("Source metadata limit exceeded");
        }

        private void notice(String value) {
            check.run();
            if (notices.contains(value)) return;
            if (value.length() > 2048 || notices.size() >= 32)
                throw limit("Source limitation metadata limit exceeded");
            long required = 128L + 6L * value.length();
            metadataRoom(required);
            notices.add(value);
            metadata += required;
        }

        private void paragraph(String value) throws IOException {
            expectBlock();
            int start = length();
            append(value);
            if (length() == start || text.charAt(length() - 1) != '\n') append("\n");
            block(
                    new ParsedDocument.Block(
                            "text-" + (blocks.size() + 1),
                            ParsedDocument.Kind.TEXT,
                            start,
                            length(),
                            null,
                            null,
                            null,
                            null,
                            List.of()));
        }

        private ParsedDocument document() {
            check.run();
            return new ParsedDocument(text.toString(), profile, blocks, List.copyOf(notices));
        }

        /** Normalize while writing, including CRLF split across separate library write calls. */
        private final class NormalizedWriter extends Writer {
            private boolean carriageReturn;

            @Override
            public void write(char[] source, int offset, int length) {
                java.util.Objects.checkFromIndexSize(offset, length, source.length);
                check.run();
                for (int index = offset; index < offset + length; index++) {
                    if ((index - offset) % 256 == 0) check.run();
                    character(source[index]);
                }
                check.run();
            }

            @Override
            public void write(String source, int offset, int length) {
                java.util.Objects.checkFromIndexSize(offset, length, source.length());
                check.run();
                for (int index = offset; index < offset + length; index++) {
                    if ((index - offset) % 256 == 0) check.run();
                    character(source.charAt(index));
                }
                check.run();
            }

            private void character(char value) {
                if (value == '\n' && carriageReturn) {
                    carriageReturn = false;
                    return;
                }
                carriageReturn = value == '\r';
                if (text.length() >= limits.maxChars())
                    throw limit("Extracted-text limit exceeded");
                text.append(value == '\r' ? '\n' : value);
            }

            @Override
            public void flush() {
                check.run();
            }

            @Override
            public void close() {
                // The owning Output and parser resource lifecycle remains responsible for data.
            }
        }
    }
}
