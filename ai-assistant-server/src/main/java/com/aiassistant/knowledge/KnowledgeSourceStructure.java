package com.aiassistant.knowledge;

import com.aiassistant.service.ExtractionLimitException;
import com.aiassistant.service.ExtractionLimits;
import com.aiassistant.service.ParsedDocument;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Versioned source coordinates over one immutable, normalized body. Coordinates are extraction
 * metadata, never additional document facts, and never replace a child chunk's exact text.
 */
public record KnowledgeSourceStructure(
        int schemaVersion,
        String extractionProfile,
        String chunkingProfile,
        String structureDigest,
        String normalizedText,
        List<ParsedDocument.Block> blocks,
        List<String> limitations) {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int SCHEMA_VERSION = 1;
    private static final int MAX_LOCATION_SPANS = 64;
    private static final Set<String> CELL_KINDS =
            Set.of(
                    "TEXT",
                    "NUMERIC",
                    "BOOLEAN",
                    "BLANK",
                    "FORMULA_CACHED",
                    "FORMULA_UNCACHED",
                    "ERROR");

    public KnowledgeSourceStructure {
        blocks = List.copyOf(blocks);
        limitations = List.copyOf(limitations);
    }

    /** Stable identity includes both processing profiles and all ordered extraction metadata. */
    public static KnowledgeSourceStructure from(ParsedDocument parsed, String chunkingProfile) {
        Objects.requireNonNull(parsed, "Parsed document is required");
        return new KnowledgeSourceStructure(
                SCHEMA_VERSION,
                parsed.extractionProfile(),
                chunkingProfile,
                digest(
                        SCHEMA_VERSION,
                        parsed.extractionProfile(),
                        chunkingProfile,
                        parsed.normalizedText(),
                        parsed.blocks(),
                        parsed.limitations()),
                parsed.normalizedText(),
                parsed.blocks(),
                parsed.limitations());
    }

    /**
     * Validate a new-format record before publication and after deserialization. A malformed or
     * unknown format must not silently become a legacy record with invented coordinates.
     */
    public void validate(KnowledgeModels.Document document, KnowledgeProperties properties) {
        if (schemaVersion != SCHEMA_VERSION
                || !profile(extractionProfile)
                || !profile(chunkingProfile)
                || normalizedText == null
                || normalizedText.isBlank()
                || normalizedText.indexOf('\r') >= 0
                || !wellFormed(normalizedText)
                || !Objects.equals(document.structure(), this)
                || document.extractedChars() != normalizedText.length()
                || document.chunks().isEmpty()
                || !FileKnowledgeStore.hash(normalizedText).equals(document.contentHash())) {
            throw invalid();
        }
        var limits = ExtractionLimits.knowledge(properties.getMaxDocumentChars());
        if (normalizedText.length() > properties.getMaxDocumentChars()
                || document.chunks().size() > properties.getMaxChunksPerDocument()
                || blocks.size() > limits.maxBlocks()
                || metadataChars() > limits.maxMetadataChars()) throw resourceLimit();
        if (blocks.isEmpty() || limitations.size() > 32) throw invalid();
        for (String limitation : limitations) {
            if (limitation == null || limitation.length() > 2048) throw invalid();
        }
        validateBlocks(limits);
        Set<String> chunkIds = new HashSet<>();
        int previousStart = -1;
        int ordinal = 0;
        for (var chunk : document.chunks()) {
            if (chunk == null
                    || !identifier(chunk.id())
                    || !chunkIds.add(chunk.id())
                    || chunk.ordinal() != ordinal++
                    || chunk.heading() == null
                    || chunk.charStart() < previousStart
                    || chunk.charStart() == chunk.charEnd()
                    || !range(normalizedText, chunk.charStart(), chunk.charEnd())
                    || !normalizedText
                            .substring(chunk.charStart(), chunk.charEnd())
                            .equals(chunk.text())) throw invalid();
            previousStart = chunk.charStart();
        }
        if (!Objects.equals(
                structureDigest,
                digest(
                        schemaVersion,
                        extractionProfile,
                        chunkingProfile,
                        normalizedText,
                        blocks,
                        limitations))) throw invalid();
    }

    private void validateBlocks(ExtractionLimits limits) {
        Set<String> ids = new HashSet<>();
        int previousEnd = 0;
        int page = 0;
        int sheet = -1;
        String sheetName = null;
        int row = 0;
        long rows = 0;
        long cells = 0;
        ParsedDocument.Kind family = null;
        for (var block : blocks) {
            if (block == null
                    || !identifier(block.id())
                    || !ids.add(block.id())
                    || block.kind() == null
                    || !range(normalizedText, block.charStart(), block.charEnd())
                    || block.charStart() < previousEnd
                    || !normalizedText.substring(previousEnd, block.charStart()).isBlank()) {
                throw invalid();
            }
            previousEnd = block.charEnd();
            var selectedFamily =
                    block.kind() == ParsedDocument.Kind.SHEET_ROW
                            ? ParsedDocument.Kind.SHEET
                            : block.kind();
            if (family == null) family = selectedFamily;
            if (family != selectedFamily) throw invalid();
            switch (block.kind()) {
                case TEXT -> {
                    if (block.physicalPage() != null
                            || block.sheetIndex() != null
                            || block.sheetName() != null
                            || block.rowNumber() != null
                            || !block.cells().isEmpty()) throw invalid();
                }
                case PDF_PAGE -> {
                    if (block.physicalPage() == null
                            || block.physicalPage() != ++page
                            || block.sheetIndex() != null
                            || block.sheetName() != null
                            || block.rowNumber() != null
                            || !block.cells().isEmpty()) throw invalid();
                    if (page > limits.maxPages()) throw resourceLimit();
                }
                case SHEET -> {
                    if (block.physicalPage() != null
                            || block.sheetIndex() == null
                            || block.sheetIndex() != sheet + 1
                            || block.sheetName() == null
                            || block.sheetName().isEmpty()
                            || block.sheetName().length() > 256
                            || block.rowNumber() != null
                            || !block.cells().isEmpty()) throw invalid();
                    if (block.sheetIndex() >= limits.maxSheets()) throw resourceLimit();
                    sheet = block.sheetIndex();
                    sheetName = block.sheetName();
                    row = 0;
                }
                case SHEET_ROW -> {
                    if (sheet < 0
                            || block.physicalPage() != null
                            || block.sheetIndex() == null
                            || block.sheetIndex() != sheet
                            || !Objects.equals(block.sheetName(), sheetName)
                            || block.rowNumber() == null
                            || block.rowNumber() <= row
                            || block.rowNumber() > 1_048_576) throw invalid();
                    if (++rows > limits.maxRows()) throw resourceLimit();
                    row = block.rowNumber();
                    int column = 0;
                    int cellEnd = block.charStart();
                    for (var cell : block.cells()) {
                        if (cell == null
                                || cell.column() <= column
                                || cell.valueKind() == null
                                || !CELL_KINDS.contains(cell.valueKind())
                                || !range(normalizedText, cell.charStart(), cell.charEnd())
                                || cell.charStart() < cellEnd
                                || cell.charEnd() > block.charEnd()) throw invalid();
                        if (cell.column() > limits.maxColumns() || ++cells > limits.maxCells())
                            throw resourceLimit();
                        column = cell.column();
                        cellEnd = cell.charEnd();
                    }
                }
            }
        }
        if (!normalizedText.substring(previousEnd).isBlank()) throw invalid();
    }

    /** A conservative metadata allocation/serialization estimate shared with strict extraction. */
    public long metadataChars() {
        long count =
                ParsedDocument.metadataChars(blocks)
                        + 128L
                        + 6L * length(extractionProfile)
                        + 6L * length(chunkingProfile);
        for (String limitation : limitations) count += 128L + 6L * length(limitation);
        return count;
    }

    /** Text and coordinate metadata actually retained by a lexical document snapshot. */
    public static long retainedChars(KnowledgeModels.Document document) {
        long count =
                256L
                        + length(document.id())
                        + length(document.collection())
                        + length(document.sourceName())
                        + length(document.contentHash())
                        + policyChars(document.policy());
        for (var chunk : document.chunks()) {
            count += 128L + length(chunk.id()) + length(chunk.heading()) + length(chunk.text());
        }
        if (document.structure() != null) {
            count += document.structure().normalizedText().length();
            count += document.structure().metadataChars();
        }
        return count;
    }

    /** A semantic row retains its evidence and locators, rather than the entire source document. */
    public static long retainedChars(KnowledgeModels.Evidence evidence) {
        long count =
                256L
                        + length(evidence.documentId())
                        + length(evidence.sourceName())
                        + length(evidence.chunkId())
                        + length(evidence.heading())
                        + length(evidence.text())
                        + policyChars(evidence.policy());
        if (evidence.location() != null) {
            for (var span : evidence.location().spans()) {
                count += 192L + 6L * length(span.kind()) + 6L * length(span.sheetName());
            }
        }
        return count;
    }

    private static long policyChars(KnowledgePolicy policy) {
        return policy == null
                ? 0
                : 64L
                        + length(policy.key())
                        + length(policy.effectiveFrom())
                        + length(policy.effectiveUntil())
                        + (policy.audience() == null ? 0 : 32L + length(policy.audience().value()));
    }

    /** Derive locations exclusively from the current source's validated extraction metadata. */
    public static Location location(KnowledgeModels.Document document, int start, int end) {
        var structure = document.structure();
        if (structure == null) return null;
        if (!range(structure.normalizedText(), start, end) || start == end) throw invalid();
        List<Span> spans = new ArrayList<>();
        boolean truncated = false;
        for (var block : structure.blocks()) {
            if (block.charStart() == block.charEnd()
                    || block.charEnd() <= start
                    || block.charStart() >= end) continue;
            int spanStart = Math.max(start, block.charStart());
            int spanEnd = Math.min(end, block.charEnd());
            Integer firstColumn = null;
            Integer lastColumn = null;
            for (var cell : block.cells()) {
                if (cell.charStart() < cell.charEnd()
                        && cell.charStart() < spanEnd
                        && cell.charEnd() > spanStart) {
                    if (firstColumn == null) firstColumn = cell.column();
                    lastColumn = cell.column();
                }
            }
            var span =
                    new Span(
                            block.kind().name(),
                            spanStart,
                            spanEnd,
                            block.physicalPage(),
                            block.sheetIndex(),
                            block.sheetName(),
                            block.rowNumber(),
                            block.rowNumber(),
                            firstColumn,
                            lastColumn);
            if (!spans.isEmpty() && adjacentRows(spans.getLast(), span)) {
                var prior = spans.removeLast();
                spans.add(
                        new Span(
                                prior.kind(),
                                prior.charStart(),
                                span.charEnd(),
                                null,
                                prior.sheetIndex(),
                                prior.sheetName(),
                                prior.rowStart(),
                                span.rowEnd(),
                                prior.columnStart(),
                                prior.columnEnd()));
            } else if (spans.size() < MAX_LOCATION_SPANS) {
                spans.add(span);
            } else {
                truncated = true;
                break;
            }
        }
        return new Location(spans, truncated);
    }

    private static boolean adjacentRows(Span left, Span right) {
        return left.kind().equals("SHEET_ROW")
                && right.kind().equals("SHEET_ROW")
                && Objects.equals(left.sheetIndex(), right.sheetIndex())
                && Objects.equals(left.sheetName(), right.sheetName())
                && left.rowEnd() != null
                && right.rowStart() != null
                && left.rowEnd() + 1 == right.rowStart()
                && Objects.equals(left.columnStart(), right.columnStart())
                && Objects.equals(left.columnEnd(), right.columnEnd());
    }

    public record Location(List<Span> spans, boolean truncated) {
        public Location {
            spans = List.copyOf(spans);
        }
    }

    public record Span(
            String kind,
            int charStart,
            int charEnd,
            Integer physicalPage,
            Integer sheetIndex,
            String sheetName,
            Integer rowStart,
            Integer rowEnd,
            Integer columnStart,
            Integer columnEnd) {}

    private record DigestInput(
            int schemaVersion,
            String extractionProfile,
            String chunkingProfile,
            String normalizedText,
            List<ParsedDocument.Block> blocks,
            List<String> limitations) {}

    private static String digest(
            int schema,
            String extraction,
            String chunking,
            String text,
            List<ParsedDocument.Block> blocks,
            List<String> limitations) {
        try {
            return FileKnowledgeStore.hash(
                    MAPPER.writeValueAsString(
                            new DigestInput(
                                    schema, extraction, chunking, text, blocks, limitations)));
        } catch (JsonProcessingException ex) {
            throw invalid();
        }
    }

    private static boolean profile(String value) {
        return value != null && value.matches("[a-zA-Z0-9_.:/=,+-]{1,128}");
    }

    private static boolean identifier(String value) {
        return value != null && value.matches("[a-zA-Z0-9_-]{1,128}");
    }

    private static boolean range(String text, int start, int end) {
        return start >= 0
                && start <= end
                && end <= text.length()
                && boundary(text, start)
                && boundary(text, end);
    }

    private static boolean boundary(String text, int offset) {
        return offset == 0
                || offset == text.length()
                || !Character.isHighSurrogate(text.charAt(offset - 1))
                || !Character.isLowSurrogate(text.charAt(offset));
    }

    private static boolean wellFormed(String text) {
        for (int i = 0; i < text.length(); i++) {
            char unit = text.charAt(i);
            if (Character.isHighSurrogate(unit)) {
                if (++i >= text.length() || !Character.isLowSurrogate(text.charAt(i))) return false;
            } else if (Character.isLowSurrogate(unit)) return false;
        }
        return true;
    }

    private static int length(String text) {
        return text == null ? 0 : text.length();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid knowledge source structure");
    }

    private static ExtractionLimitException resourceLimit() {
        return new ExtractionLimitException("Knowledge source structure exceeds resource limit");
    }
}
