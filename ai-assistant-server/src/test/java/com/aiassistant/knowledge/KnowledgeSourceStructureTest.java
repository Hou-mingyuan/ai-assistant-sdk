package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.knowledge.embedding.DocumentEmbeddings;
import com.aiassistant.knowledge.embedding.EmbeddingProvider;
import com.aiassistant.knowledge.embedding.KnowledgeSemanticRetrieval;
import com.aiassistant.service.ParsedDocument;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

class KnowledgeSourceStructureTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final KnowledgeModels.Scope OWNER =
            new KnowledgeModels.Scope("source-tenant", "source-user");
    @TempDir Path directory;

    private KnowledgeProperties properties() {
        var properties = new KnowledgeProperties();
        properties.setDirectory(directory.toString());
        return properties;
    }

    private Path path(String id) {
        return directory
                .resolve(FileKnowledgeStore.hash(OWNER.tenantId()))
                .resolve(FileKnowledgeStore.hash(OWNER.userId()))
                .resolve(id + ".json");
    }

    private static ParsedDocument pdf() {
        String text = "first\n\nthird amount 700🙂\n";
        return new ParsedDocument(
                text,
                "pdf-physical-v1",
                List.of(
                        new ParsedDocument.Block(
                                "page-1",
                                ParsedDocument.Kind.PDF_PAGE,
                                0,
                                6,
                                1,
                                null,
                                null,
                                null,
                                List.of()),
                        new ParsedDocument.Block(
                                "page-2",
                                ParsedDocument.Kind.PDF_PAGE,
                                7,
                                7,
                                2,
                                null,
                                null,
                                null,
                                List.of()),
                        new ParsedDocument.Block(
                                "page-3",
                                ParsedDocument.Kind.PDF_PAGE,
                                7,
                                text.length(),
                                3,
                                null,
                                null,
                                null,
                                List.of())),
                List.of("No OCR"));
    }

    private static ParsedDocument sheet(int firstRow, int secondRow) {
        String header = "--- Sheet: 财务 ---\n";
        String one = "项目\t\t0012\n";
        String two = "余额\t\t700\n";
        int first = header.length();
        int second = first + one.length();
        return new ParsedDocument(
                header + one + two,
                "spreadsheet-grid-v1",
                List.of(
                        new ParsedDocument.Block(
                                "sheet-0",
                                ParsedDocument.Kind.SHEET,
                                0,
                                first,
                                null,
                                0,
                                "财务",
                                null,
                                List.of()),
                        new ParsedDocument.Block(
                                "row-0-" + firstRow,
                                ParsedDocument.Kind.SHEET_ROW,
                                first,
                                second,
                                null,
                                0,
                                "财务",
                                firstRow,
                                List.of(
                                        new ParsedDocument.Cell(1, first, first + 2, "TEXT"),
                                        new ParsedDocument.Cell(
                                                3, first + 4, first + 8, "NUMERIC"))),
                        new ParsedDocument.Block(
                                "row-0-" + secondRow,
                                ParsedDocument.Kind.SHEET_ROW,
                                second,
                                second + two.length(),
                                null,
                                0,
                                "财务",
                                secondRow,
                                List.of(
                                        new ParsedDocument.Cell(1, second, second + 2, "TEXT"),
                                        new ParsedDocument.Cell(
                                                3, second + 4, second + 7, "NUMERIC")))),
                List.of("Stored formula caches are not recalculated"));
    }

    private static KnowledgeModels.Document document(ParsedDocument parsed) {
        return document(
                UUID.randomUUID().toString(),
                KnowledgeSourceStructure.from(parsed, "fixed-window-v1:900:120:256"));
    }

    private static KnowledgeModels.Document document(
            String id, KnowledgeSourceStructure structure) {
        String text = structure.normalizedText();
        return new KnowledgeModels.Document(
                id,
                "default",
                "source.pdf",
                1,
                "2026-12-06T00:00:00Z",
                "2026-12-06T00:00:00Z",
                FileKnowledgeStore.hash(text),
                text.length(),
                List.of(new KnowledgeModels.Chunk("chunk-1", 0, "", 0, text.length(), text)),
                null,
                null,
                structure);
    }

    @Test
    void digestIsDeterministicAndIncludesProfilesAndOriginalCoordinates() {
        var first = KnowledgeSourceStructure.from(sheet(5, 9), "fixed-v1");
        assertEquals(first, KnowledgeSourceStructure.from(sheet(5, 9), "fixed-v1"));
        var relocated = KnowledgeSourceStructure.from(sheet(6, 10), "fixed-v1");
        assertEquals(first.normalizedText(), relocated.normalizedText());
        assertNotEquals(first.structureDigest(), relocated.structureDigest());
        assertNotEquals(
                first.structureDigest(),
                KnowledgeSourceStructure.from(sheet(5, 9), "fixed-v2").structureDigest());
        first.validate(document(UUID.randomUUID().toString(), first), properties());
    }

    @Test
    void blankPhysicalMiddlePageAndUtf16OffsetsRemainAuthoritative() {
        var doc = document(pdf());
        doc.structure().validate(doc, properties());
        var all = KnowledgeSourceStructure.location(doc, 0, doc.extractedChars());
        assertEquals(
                List.of(1, 3),
                all.spans().stream().map(KnowledgeSourceStructure.Span::physicalPage).toList());
        assertEquals(3, doc.structure().blocks().size());
        assertEquals(2, doc.structure().blocks().get(1).physicalPage());
        assertEquals(
                doc.structure().blocks().get(1).charStart(),
                doc.structure().blocks().get(1).charEnd());
        int third = pdf().normalizedText().indexOf("third");
        var tail = KnowledgeSourceStructure.location(doc, third, doc.extractedChars());
        assertEquals(1, tail.spans().size());
        assertEquals(3, tail.spans().getFirst().physicalPage());
        assertFalse(tail.truncated());
    }

    @Test
    void sparseRowsAndColumnsAreNotRenumberedAndRemainDistinct() {
        var parsed = sheet(5, 9);
        var doc = document(parsed);
        doc.structure().validate(doc, properties());
        int start = parsed.normalizedText().indexOf("0012");
        var precise = KnowledgeSourceStructure.location(doc, start, start + 4).spans().getFirst();
        assertEquals("财务", precise.sheetName());
        assertEquals(0, precise.sheetIndex());
        assertEquals(5, precise.rowStart());
        assertEquals(5, precise.rowEnd());
        assertEquals(3, precise.columnStart());
        assertEquals(3, precise.columnEnd());
        var rows =
                KnowledgeSourceStructure.location(
                        doc, parsed.blocks().get(1).charStart(), doc.extractedChars());
        assertEquals(
                List.of(5, 9),
                rows.spans().stream().map(KnowledgeSourceStructure.Span::rowStart).toList());
    }

    @Test
    void onlyGenuinelyConsecutiveRowsWithTheSameColumnsAreCoalesced() {
        var parsed = sheet(5, 6);
        var doc = document(parsed);
        doc.structure().validate(doc, properties());
        var rows =
                KnowledgeSourceStructure.location(
                        doc, parsed.blocks().get(1).charStart(), doc.extractedChars());
        assertEquals(1, rows.spans().size());
        assertEquals(5, rows.spans().getFirst().rowStart());
        assertEquals(6, rows.spans().getFirst().rowEnd());
        assertEquals(1, rows.spans().getFirst().columnStart());
        assertEquals(3, rows.spans().getFirst().columnEnd());
    }

    @Test
    void locatorResourceLimitIsExplicitRatherThanClaimingAllSpansArePresent() {
        String text = "x\n".repeat(70);
        List<ParsedDocument.Block> blocks = new ArrayList<>();
        for (int i = 0; i < 70; i++)
            blocks.add(
                    new ParsedDocument.Block(
                            "text-" + i,
                            ParsedDocument.Kind.TEXT,
                            i * 2,
                            i * 2 + 2,
                            null,
                            null,
                            null,
                            null,
                            List.of()));
        var doc = document(new ParsedDocument(text, "text-v1", blocks, List.of()));
        doc.structure().validate(doc, properties());
        var location = KnowledgeSourceStructure.location(doc, 0, text.length());
        assertEquals(64, location.spans().size());
        assertTrue(location.truncated());
    }

    static Stream<Arguments> legacyFields() {
        return Stream.of("omitted", "null", "present")
                .flatMap(
                        embedding ->
                                Stream.of("omitted", "null", "present")
                                        .map(ingestion -> Arguments.of(embedding, ingestion)));
    }

    @ParameterizedTest(name = "embedding={0}, ingestion={1}")
    @MethodSource("legacyFields")
    void legacyJsonOptionalFieldsRemainReadableAndReadingDoesNotRewriteTheRecord(
            String embedding, String ingestion) throws Exception {
        var structured = document(pdf());
        var json = (ObjectNode) MAPPER.valueToTree(structured);
        json.remove("structure");
        switch (embedding) {
            case "omitted" -> json.remove("embeddings");
            case "null" -> json.putNull("embeddings");
            case "present" ->
                    json.set(
                            "embeddings",
                            MAPPER.valueToTree(
                                    new DocumentEmbeddings(
                                            "legacy-provider",
                                            2,
                                            structured.id(),
                                            structured.version(),
                                            structured.contentHash(),
                                            List.of(
                                                    new DocumentEmbeddings.ChunkVector(
                                                            "chunk-1",
                                                            FileKnowledgeStore.hash(
                                                                    structured
                                                                            .chunks()
                                                                            .getFirst()
                                                                            .text()),
                                                            List.of(1d, 0d))))));
            default -> fail();
        }
        switch (ingestion) {
            case "omitted" -> json.remove("lastIngestionId");
            case "null" -> json.putNull("lastIngestionId");
            case "present" -> json.put("lastIngestionId", "legacy-ingestion");
            default -> fail();
        }
        Path file = path(structured.id());
        Files.createDirectories(file.getParent());
        byte[] original = MAPPER.writeValueAsBytes(json);
        Files.write(file, original);
        var timestamp = Files.getLastModifiedTime(file);
        var loaded =
                new FileKnowledgeStore(properties(), MAPPER)
                        .get(OWNER, structured.id())
                        .orElseThrow();
        assertNull(loaded.structure());
        assertNull(KnowledgeSourceStructure.location(loaded, 0, loaded.extractedChars()));
        assertEquals("present".equals(embedding), loaded.embeddings() != null);
        assertEquals(
                "present".equals(ingestion) ? "legacy-ingestion" : null, loaded.lastIngestionId());
        assertArrayEquals(original, Files.readAllBytes(file));
        assertEquals(timestamp, Files.getLastModifiedTime(file));
    }

    @Test
    void legacyConstructorsDoNotAddNullLocationOrStructureFieldsToJson() throws Exception {
        var doc =
                new KnowledgeModels.Document(
                        UUID.randomUUID().toString(),
                        "default",
                        "legacy.txt",
                        1,
                        "now",
                        "now",
                        "hash",
                        1,
                        List.of(new KnowledgeModels.Chunk("chunk-1", 0, "", 0, 1, "x")));
        var evidence =
                new KnowledgeModels.Evidence(
                        doc.id(), doc.sourceName(), 1, "chunk-1", "", 0, 1, "x", 1);
        assertFalse(MAPPER.readTree(MAPPER.writeValueAsBytes(doc)).has("structure"));
        assertFalse(MAPPER.readTree(MAPPER.writeValueAsBytes(evidence)).has("location"));
    }

    static Stream<Arguments> corruptions() {
        return Stream.of(
                Arguments.of(
                        "unknown schema",
                        (Consumer<ObjectNode>)
                                j -> j.withObject("structure").put("schemaVersion", 99)),
                Arguments.of(
                        "wrong digest",
                        (Consumer<ObjectNode>)
                                j -> j.withObject("structure").put("structureDigest", "wrong")),
                Arguments.of(
                        "wrong profile",
                        (Consumer<ObjectNode>)
                                j -> j.withObject("structure").put("extractionProfile", "")),
                Arguments.of(
                        "wrong body hash",
                        (Consumer<ObjectNode>) j -> j.put("contentHash", "wrong")),
                Arguments.of(
                        "wrong extracted count",
                        (Consumer<ObjectNode>) j -> j.put("extractedChars", 1)),
                Arguments.of(
                        "wrong child text",
                        (Consumer<ObjectNode>)
                                j ->
                                        ((ObjectNode) j.withArray("chunks").get(0))
                                                .put("text", "invented")),
                Arguments.of(
                        "outside child offset",
                        (Consumer<ObjectNode>)
                                j ->
                                        ((ObjectNode) j.withArray("chunks").get(0))
                                                .put("charEnd", 999)),
                Arguments.of(
                        "outside block offset",
                        (Consumer<ObjectNode>)
                                j ->
                                        ((ObjectNode)
                                                        j.withObject("structure")
                                                                .withArray("blocks")
                                                                .get(2))
                                                .put("charEnd", 999)),
                Arguments.of(
                        "missing physical page",
                        (Consumer<ObjectNode>)
                                j ->
                                        ((ObjectNode)
                                                        j.withObject("structure")
                                                                .withArray("blocks")
                                                                .get(2))
                                                .put("physicalPage", 4)),
                Arguments.of(
                        "duplicate block id",
                        (Consumer<ObjectNode>)
                                j ->
                                        ((ObjectNode)
                                                        j.withObject("structure")
                                                                .withArray("blocks")
                                                                .get(2))
                                                .put("id", "page-1")),
                Arguments.of(
                        "null structure blocks",
                        (Consumer<ObjectNode>) j -> j.withObject("structure").putNull("blocks")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("corruptions")
    void corruptedNewRecordsFailClosedWithoutChangingTheirBytes(
            String name, Consumer<ObjectNode> corrupt) throws Exception {
        var doc = document(pdf());
        var store = new FileKnowledgeStore(properties(), MAPPER);
        store.save(OWNER, doc);
        var json = (ObjectNode) MAPPER.valueToTree(doc);
        corrupt.accept(json);
        byte[] bad = MAPPER.writeValueAsBytes(json);
        Files.write(path(doc.id()), bad);
        assertEquals(
                503,
                assertThrows(ResponseStatusException.class, () -> store.get(OWNER, doc.id()))
                        .getStatusCode()
                        .value(),
                name);
        assertArrayEquals(bad, Files.readAllBytes(path(doc.id())));
    }

    @ParameterizedTest(name = "resource={0}")
    @ValueSource(booleans = {false, true})
    void rejectedReplacementDoesNotOverwriteThePreviousAtomicRecord(boolean resource)
            throws Exception {
        var properties = properties();
        properties.setMaxDocumentChars(100);
        var store = new FileKnowledgeStore(properties, MAPPER);
        var doc = document(pdf());
        store.save(OWNER, doc);
        byte[] original = Files.readAllBytes(path(doc.id()));
        KnowledgeSourceStructure rejected;
        if (resource) {
            String text = "x".repeat(101);
            rejected =
                    KnowledgeSourceStructure.from(
                            new ParsedDocument(
                                    text,
                                    "text-v1",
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
                                    List.of()),
                            "fixed-v1");
        } else {
            var source = doc.structure();
            rejected =
                    new KnowledgeSourceStructure(
                            source.schemaVersion(),
                            source.extractionProfile(),
                            source.chunkingProfile(),
                            "wrong",
                            source.normalizedText(),
                            source.blocks(),
                            source.limitations());
        }
        var candidate = document(doc.id(), rejected);
        assertEquals(
                resource ? 413 : 400,
                assertThrows(ResponseStatusException.class, () -> store.save(OWNER, candidate))
                        .getStatusCode()
                        .value());
        assertArrayEquals(original, Files.readAllBytes(path(doc.id())));
        assertEquals(doc, store.get(OWNER, doc.id()).orElseThrow());
    }

    @Test
    void sourceTextAndMetadataParticipateInTheActualStoreByteQuota() throws Exception {
        var doc = document(sheet(5, 9));
        long bytes = MAPPER.writeValueAsBytes(doc).length;
        var properties = properties();
        properties.setMaxStoreBytes(bytes - 1);
        var store = new FileKnowledgeStore(properties, MAPPER);
        assertEquals(
                413,
                assertThrows(ResponseStatusException.class, () -> store.save(OWNER, doc))
                        .getStatusCode()
                        .value());
        assertFalse(Files.exists(path(doc.id())));
    }

    @Test
    void lexicalSnapshotRetainsCoordinatesAndChargesTheCanonicalBodyAndMetadata() {
        var doc = document(sheet(5, 9));
        var index = new KnowledgeLexicalIndex(List.of(doc), "default");
        assertEquals(KnowledgeSourceStructure.retainedChars(doc), index.chars());
        assertTrue(index.chars() > doc.chunks().getFirst().text().length() + doc.extractedChars());
        var found = index.search(KnowledgeService.terms("0012"), 1).getFirst();
        assertEquals(doc.chunks().getFirst().text(), found.text());
        assertEquals(
                KnowledgeSourceStructure.location(doc, 0, doc.extractedChars()), found.location());
    }

    @Test
    void semanticPreparationSearchAndFusionKeepTheSameLocationAndExactChildText() {
        var doc = document(sheet(5, 9));
        EmbeddingProvider provider =
                new EmbeddingProvider() {
                    @Override
                    public Model model() {
                        return new Model("controlled", "coordinates", "v1", 2);
                    }

                    @Override
                    public List<List<Double>> embed(List<String> inputs) {
                        return inputs.stream().map(text -> List.of(1d, 0d)).toList();
                    }
                };
        var properties = properties();
        var semantic =
                new KnowledgeSemanticRetrieval(provider, properties.getEmbedding(), 2, 1_000_000);
        var prepared = semantic.prepare(doc);
        assertSame(doc.structure(), prepared.structure());
        var vectors =
                semantic.search(
                        OWNER,
                        "default",
                        "0012",
                        1,
                        () -> List.of(prepared),
                        ignored -> fail("Unexpected rewrite"),
                        () -> Optional.of("revision-one"));
        var lexical =
                new KnowledgeLexicalIndex(List.of(prepared), "default")
                        .search(KnowledgeService.terms("0012"), 1);
        var combined = KnowledgeSemanticRetrieval.fuse(lexical, vectors, 1).getFirst();
        assertEquals(
                KnowledgeSourceStructure.location(doc, 0, doc.extractedChars()),
                vectors.getFirst().location());
        assertEquals(vectors.getFirst().location(), combined.location());
        assertEquals(doc.chunks().getFirst().text(), combined.text());
    }

    @Test
    void invalidBlockCoordinatesAreRejectedEvenWhenTheirDigestWasRecomputed() {
        var parsed = pdf();
        var blocks = new ArrayList<>(parsed.blocks());
        var tail = blocks.getLast();
        blocks.set(
                2,
                new ParsedDocument.Block(
                        tail.id(),
                        tail.kind(),
                        tail.charStart(),
                        tail.charEnd(),
                        4,
                        null,
                        null,
                        null,
                        List.of()));
        var bad =
                KnowledgeSourceStructure.from(
                        new ParsedDocument(
                                parsed.normalizedText(),
                                parsed.extractionProfile(),
                                blocks,
                                parsed.limitations()),
                        "fixed-v1");
        assertThrows(
                IllegalArgumentException.class,
                () -> bad.validate(document(UUID.randomUUID().toString(), bad), properties()));
    }

    private enum InvalidCoordinate {
        ROW_ORDER,
        SHEET_ID,
        OUTSIDE_CELL,
        UNKNOWN_CELL_KIND,
        OVERLAPPING_BLOCK,
        DUPLICATE_COLUMN,
        UNMAPPED_BODY,
        NULL_KIND
    }

    @ParameterizedTest
    @EnumSource(InvalidCoordinate.class)
    void recomputedDigestDoesNotBypassStructuralRelationships(InvalidCoordinate invalid) {
        var parsed = sheet(5, 9);
        var blocks = new ArrayList<>(parsed.blocks());
        var original = blocks.get(1);
        var last = blocks.get(2);
        switch (invalid) {
            case ROW_ORDER ->
                    blocks.set(
                            2,
                            new ParsedDocument.Block(
                                    last.id(),
                                    last.kind(),
                                    last.charStart(),
                                    last.charEnd(),
                                    null,
                                    0,
                                    "财务",
                                    4,
                                    last.cells()));
            case SHEET_ID ->
                    blocks.set(
                            1,
                            new ParsedDocument.Block(
                                    original.id(),
                                    original.kind(),
                                    original.charStart(),
                                    original.charEnd(),
                                    null,
                                    1,
                                    "财务",
                                    5,
                                    original.cells()));
            case OUTSIDE_CELL ->
                    blocks.set(
                            1,
                            new ParsedDocument.Block(
                                    original.id(),
                                    original.kind(),
                                    original.charStart(),
                                    original.charEnd(),
                                    null,
                                    0,
                                    "财务",
                                    5,
                                    List.of(
                                            new ParsedDocument.Cell(
                                                    1,
                                                    original.charStart(),
                                                    original.charEnd() + 1,
                                                    "TEXT"))));
            case UNKNOWN_CELL_KIND ->
                    blocks.set(
                            1,
                            new ParsedDocument.Block(
                                    original.id(),
                                    original.kind(),
                                    original.charStart(),
                                    original.charEnd(),
                                    null,
                                    0,
                                    "财务",
                                    5,
                                    List.of(
                                            new ParsedDocument.Cell(
                                                    1,
                                                    original.charStart(),
                                                    original.charEnd() - 1,
                                                    "UNKNOWN"))));
            case OVERLAPPING_BLOCK ->
                    blocks.set(
                            2,
                            new ParsedDocument.Block(
                                    last.id(),
                                    last.kind(),
                                    original.charEnd() - 1,
                                    last.charEnd(),
                                    null,
                                    0,
                                    "财务",
                                    9,
                                    last.cells()));
            case DUPLICATE_COLUMN ->
                    blocks.set(
                            1,
                            new ParsedDocument.Block(
                                    original.id(),
                                    original.kind(),
                                    original.charStart(),
                                    original.charEnd(),
                                    null,
                                    0,
                                    "财务",
                                    5,
                                    List.of(
                                            original.cells().getFirst(),
                                            new ParsedDocument.Cell(
                                                    1,
                                                    original.charStart() + 4,
                                                    original.charStart() + 8,
                                                    "NUMERIC"))));
            case UNMAPPED_BODY -> blocks.removeFirst();
            case NULL_KIND ->
                    blocks.set(
                            1,
                            new ParsedDocument.Block(
                                    original.id(),
                                    null,
                                    original.charStart(),
                                    original.charEnd(),
                                    null,
                                    0,
                                    "财务",
                                    5,
                                    original.cells()));
        }
        var bad =
                KnowledgeSourceStructure.from(
                        new ParsedDocument(
                                parsed.normalizedText(),
                                parsed.extractionProfile(),
                                blocks,
                                parsed.limitations()),
                        "fixed-v1");
        assertThrows(
                IllegalArgumentException.class,
                () -> bad.validate(document(UUID.randomUUID().toString(), bad), properties()));
    }

    @Test
    void farSparsePhysicalRowsAreAllowedWithoutChargingEveryMissingRow() {
        var doc = document(sheet(1_048_575, 1_048_576));
        assertDoesNotThrow(() -> doc.structure().validate(doc, properties()));
        var location =
                KnowledgeSourceStructure.location(
                        doc, doc.structure().blocks().get(1).charStart(), doc.extractedChars());
        assertEquals(1_048_575, location.spans().getFirst().rowStart());
        assertEquals(1_048_576, location.spans().getFirst().rowEnd());
    }

    @Test
    void emptyExplicitCellsDoNotRequireInventedValues() {
        String header = "--- Sheet: Empty ---\n";
        String text = header + "\t\tvalue\n\n";
        int start = header.length();
        var parsed =
                new ParsedDocument(
                        text,
                        "spreadsheet-grid-v1",
                        List.of(
                                new ParsedDocument.Block(
                                        "sheet-0",
                                        ParsedDocument.Kind.SHEET,
                                        0,
                                        start,
                                        null,
                                        0,
                                        "Empty",
                                        null,
                                        List.of()),
                                new ParsedDocument.Block(
                                        "row-1",
                                        ParsedDocument.Kind.SHEET_ROW,
                                        start,
                                        text.length() - 1,
                                        null,
                                        0,
                                        "Empty",
                                        1,
                                        List.of(
                                                new ParsedDocument.Cell(1, start, start, "BLANK"),
                                                new ParsedDocument.Cell(
                                                        3, start + 2, start + 7, "TEXT"))),
                                new ParsedDocument.Block(
                                        "row-2",
                                        ParsedDocument.Kind.SHEET_ROW,
                                        text.length() - 1,
                                        text.length(),
                                        null,
                                        0,
                                        "Empty",
                                        2,
                                        List.of())),
                        List.of());
        var doc = document(parsed);
        assertDoesNotThrow(() -> doc.structure().validate(doc, properties()));
        var location =
                KnowledgeSourceStructure.location(doc, start + 2, start + 7).spans().getFirst();
        assertEquals(3, location.columnStart());
        assertEquals(3, location.columnEnd());
    }

    @Test
    void emptyInteriorCellsDoNotAssignColumnsToSeparatorOnlyEvidence() throws Exception {
        String header = "--- Sheet: Empty ---\n";
        String text = header + "A\t\tC\n";
        int start = header.length();
        var parsed =
                new ParsedDocument(
                        text,
                        "spreadsheet-grid-v1",
                        List.of(
                                new ParsedDocument.Block(
                                        "sheet-0",
                                        ParsedDocument.Kind.SHEET,
                                        0,
                                        start,
                                        null,
                                        0,
                                        "Empty",
                                        null,
                                        List.of()),
                                new ParsedDocument.Block(
                                        "row-1",
                                        ParsedDocument.Kind.SHEET_ROW,
                                        start,
                                        text.length(),
                                        null,
                                        0,
                                        "Empty",
                                        1,
                                        List.of(
                                                new ParsedDocument.Cell(
                                                        1, start, start + 1, "TEXT"),
                                                new ParsedDocument.Cell(
                                                        2, start + 2, start + 2, "BLANK"),
                                                new ParsedDocument.Cell(
                                                        3, start + 3, start + 4, "TEXT")))),
                        List.of());
        var doc = document(parsed);
        var store = new FileKnowledgeStore(properties(), MAPPER);
        store.save(OWNER, doc);
        var loaded = store.get(OWNER, doc.id()).orElseThrow();
        assertEquals(parsed.blocks(), loaded.structure().blocks());
        var location = KnowledgeSourceStructure.location(loaded, start + 1, start + 3);
        assertFalse(location.truncated());
        assertEquals(1, location.spans().size());
        var span = location.spans().getFirst();
        assertEquals("SHEET_ROW", span.kind());
        assertEquals(start + 1, span.charStart());
        assertEquals(start + 3, span.charEnd());
        assertEquals(1, span.rowStart());
        assertEquals(1, span.rowEnd());
        assertNull(span.columnStart());
        assertNull(span.columnEnd());
        var firstCell =
                KnowledgeSourceStructure.location(loaded, start, start + 3).spans().getFirst();
        assertEquals(1, firstCell.columnStart());
        assertEquals(1, firstCell.columnEnd());
        var lastCell =
                KnowledgeSourceStructure.location(loaded, start + 3, start + 4).spans().getFirst();
        assertEquals(3, lastCell.columnStart());
        assertEquals(3, lastCell.columnEnd());
    }

    @Test
    void surrogatePairBoundariesCannotBeReinterpretedAsWholeEvidence() {
        var doc = document(pdf());
        int lowSurrogate = doc.structure().normalizedText().indexOf("🙂") + 1;
        assertThrows(
                IllegalArgumentException.class,
                () -> KnowledgeSourceStructure.location(doc, lowSurrogate, doc.extractedChars()));
    }
}
