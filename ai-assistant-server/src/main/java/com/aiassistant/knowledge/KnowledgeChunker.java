package com.aiassistant.knowledge;

import com.aiassistant.service.ExtractionLimitException;
import com.aiassistant.service.ParsedDocument;
import com.aiassistant.util.Utf16;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.regex.Pattern;

/** Bounded overlapping chunks that retain heading and exact offsets in normalized source text. */
public final class KnowledgeChunker {
    private static final Pattern HEADING = Pattern.compile("(?m)^#{1,6}\\s+(.+)$");
    private static final Pattern STRUCTURAL_PROFILE =
            Pattern.compile("structural-v1:([0-9]{1,4}):([0-9]{1,4}):([0-9]{1,4})");
    private static final int PARENT_MULTIPLIER = 4;
    private static final int MAX_STRUCTURAL_CHARS = 1_000_000;
    private static final int MAX_NATIVE_BLOCKS = 24_000;
    private final KnowledgeProperties properties;

    public KnowledgeChunker(KnowledgeProperties properties) {
        properties.validate();
        this.properties = properties;
    }

    public String normalize(String text) {
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    public List<KnowledgeModels.Chunk> split(String text) {
        List<KnowledgeModels.Chunk> chunks = new ArrayList<>();
        var headings = HEADING.matcher(text);
        List<Integer> positions = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        while (headings.find()) {
            positions.add(headings.start());
            String label = headings.group(1).trim();
            labels.add(Utf16.prefix(label, 200));
        }
        int start = 0;
        int headingIndex = -1;
        while (start < text.length()) {
            int end = Math.min(text.length(), start + properties.getChunkChars());
            if (end < text.length()) {
                int lineBreak = text.lastIndexOf('\n', end - 1);
                if (lineBreak > start + properties.getChunkChars() / 2) end = lineBreak + 1;
                if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
            }
            while (headingIndex + 1 < positions.size() && positions.get(headingIndex + 1) <= start)
                headingIndex++;
            String heading = headingIndex < 0 ? "" : labels.get(headingIndex);
            if (!text.substring(start, end).isBlank()) {
                if (chunks.size() >= properties.getMaxChunksPerDocument()) {
                    throw new IllegalArgumentException("Document exceeds knowledge chunk limit");
                }
                int ordinal = chunks.size();
                chunks.add(
                        new KnowledgeModels.Chunk(
                                "chunk-" + (ordinal + 1),
                                ordinal,
                                heading,
                                start,
                                end,
                                text.substring(start, end)));
            }
            if (end == text.length()) break;
            start = Math.max(start + 1, end - properties.getChunkOverlapChars());
            if (Character.isLowSurrogate(text.charAt(start))) start++;
        }
        return List.copyOf(chunks);
    }

    /** The version also fixes paragraph grouping, parent budgets and UTF-16 boundary behavior. */
    public static String structuralProfile(KnowledgeProperties properties) {
        Objects.requireNonNull(properties, "Knowledge properties are required").validate();
        return "structural-v1:"
                + properties.getChunkChars()
                + ":"
                + properties.getChunkOverlapChars()
                + ":"
                + properties.getMaxChunksPerDocument();
    }

    /** Recognition is deliberately independent of the host's current chunk configuration. */
    public static boolean supports(KnowledgeSourceStructure source) {
        if (source == null) return false;
        try {
            Settings.parse(source.chunkingProfile());
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    /**
     * Rebuild a deterministic plan from immutable canonical source text and its stored profile.
     * Parents retain offsets only; no copied parent body or synthetic table heading is produced.
     */
    public static Plan plan(KnowledgeSourceStructure source) {
        checkCancelled();
        if (source == null) throw invalidStructure();
        Settings settings = Settings.parse(source.chunkingProfile());
        validateSource(source);
        var builder = new PlanBuilder(source.normalizedText(), settings);
        var family = source.blocks().getFirst().kind();
        switch (family) {
            case TEXT -> {
                if (source.extractionProfile().equals("host-text-v1")
                        || source.extractionProfile()
                                .equals("structured-source-v1/text-newlines-v1")) {
                    new Paragraphs(builder, true)
                            .accept(0, source.normalizedText().length(), "text");
                } else {
                    // Native Word paragraphs are authoritative. A literal '# ...' in Word is
                    // ordinary text, rather than evidence of a Markdown heading or section.
                    for (var block : source.blocks()) {
                        checkCancelled();
                        builder.offer(block.charStart(), block.charEnd(), "word", "word", "");
                    }
                }
            }
            case PDF_PAGE -> {
                for (var block : source.blocks()) {
                    checkCancelled();
                    builder.flush();
                    new Paragraphs(builder, false)
                            .accept(block.charStart(), block.charEnd(), "pdf");
                    builder.flush();
                }
            }
            case SHEET -> {
                int priorRow = 0;
                for (var block : source.blocks()) {
                    checkCancelled();
                    String key = "sheet:" + block.sheetIndex();
                    if (block.kind() == ParsedDocument.Kind.SHEET) {
                        builder.flush();
                        builder.offer(block.charStart(), block.charEnd(), key, key + ":marker", "");
                        builder.flush();
                        priorRow = 0;
                    } else {
                        if (block.rowNumber() != priorRow + 1) builder.flush();
                        builder.offer(block.charStart(), block.charEnd(), key, key + ":rows", "");
                        priorRow = block.rowNumber();
                    }
                }
            }
            default -> throw invalidStructure();
        }
        builder.flush();
        checkCancelled();
        if (builder.children.isEmpty()) throw invalidStructure();
        return new Plan(builder.parents, builder.children);
    }

    public record Plan(List<Parent> parents, List<KnowledgeModels.Chunk> children) {
        public Plan {
            parents = List.copyOf(parents);
            children = List.copyOf(children);
        }
    }

    public record Parent(
            String id, int charStart, int charEnd, List<String> childIds, String boundaryKey) {
        public Parent {
            childIds = List.copyOf(childIds);
        }
    }

    private record Settings(int childChars, int overlap, int maxChunks) {
        private static Settings parse(String profile) {
            if (profile == null || profile.length() > 64) throw invalidProfile();
            var matcher = STRUCTURAL_PROFILE.matcher(profile);
            if (!matcher.matches()) throw invalidProfile();
            int chars = Integer.parseInt(matcher.group(1));
            int overlap = Integer.parseInt(matcher.group(2));
            int chunks = Integer.parseInt(matcher.group(3));
            if (chars < 100
                    || chars > 8000
                    || overlap < 0
                    || overlap >= chars / 2
                    || chunks < 1
                    || chunks > 4096
                    || !profile.equals("structural-v1:" + chars + ":" + overlap + ":" + chunks))
                throw invalidProfile();
            return new Settings(chars, overlap, chunks);
        }
    }

    private static final class PlanBuilder {
        private final String text;
        private final Settings settings;
        private final List<Parent> parents = new ArrayList<>();
        private final List<KnowledgeModels.Chunk> children = new ArrayList<>();
        private int start = -1;
        private int end;
        private String key;
        private String group;
        private String heading;

        private PlanBuilder(String text, Settings settings) {
            this.text = text;
            this.settings = settings;
        }

        private void offer(
                int unitStart, int unitEnd, String unitKey, String unitGroup, String unitHeading) {
            checkCancelled();
            if (unitStart == unitEnd || text.substring(unitStart, unitEnd).isBlank()) return;
            int budget = PARENT_MULTIPLIER * settings.childChars();
            if (start >= 0 && (!group.equals(unitGroup) || unitEnd - start > budget)) flush();
            while (unitEnd - unitStart > budget) {
                checkCancelled();
                flush();
                int pieceEnd = safeEnd(text, unitStart + budget);
                start = unitStart;
                end = pieceEnd;
                key = unitKey;
                group = unitGroup;
                heading = unitHeading;
                flush();
                unitStart = pieceEnd;
            }
            if (start < 0) {
                start = unitStart;
                key = unitKey;
                group = unitGroup;
                heading = unitHeading;
            }
            end = unitEnd;
        }

        private void flush() {
            checkCancelled();
            if (start < 0) return;
            var childIds = new ArrayList<String>();
            int position = start;
            while (position < end) {
                checkCancelled();
                int childEnd = Math.min(end, position + settings.childChars());
                if (childEnd < end) {
                    // Search only inside this child's latter half, rather than repeatedly walking
                    // the entire already-consumed document when a long source has no newlines.
                    for (int cursor = childEnd - 1;
                            cursor > position + settings.childChars() / 2;
                            cursor--) {
                        if ((childEnd - cursor) % 256 == 0) checkCancelled();
                        if (text.charAt(cursor) == '\n') {
                            childEnd = cursor + 1;
                            break;
                        }
                    }
                    childEnd = safeEnd(text, childEnd);
                }
                String value = text.substring(position, childEnd);
                if (!value.isBlank()) {
                    if (children.size() >= settings.maxChunks())
                        throw new ExtractionLimitException(
                                "Document exceeds knowledge chunk limit");
                    int ordinal = children.size();
                    String id = "chunk-" + (ordinal + 1);
                    children.add(
                            new KnowledgeModels.Chunk(
                                    id, ordinal, heading, position, childEnd, value));
                    childIds.add(id);
                }
                if (childEnd == end) break;
                position = Math.max(position + 1, childEnd - settings.overlap());
                if (!boundary(text, position)) position++;
            }
            if (!childIds.isEmpty())
                parents.add(
                        new Parent("parent-" + (parents.size() + 1), start, end, childIds, key));
            start = -1;
            checkCancelled();
        }
    }

    /**
     * Native PDF pages can contain paragraphs; Markdown sections apply only to plain-text input.
     */
    private static final class Paragraphs {
        private final PlanBuilder builder;
        private final boolean markdown;
        private String heading = "";
        private int section;

        private Paragraphs(PlanBuilder builder, boolean markdown) {
            this.builder = builder;
            this.markdown = markdown;
        }

        private void accept(int rangeStart, int rangeEnd, String baseKey) {
            int paragraphStart = -1;
            int paragraphEnd = rangeStart;
            char fence = 0;
            int fenceWidth = 0;
            for (int position = rangeStart; position < rangeEnd; ) {
                checkCancelled();
                int contentEnd = position;
                while (contentEnd < rangeEnd && builder.text.charAt(contentEnd) != '\n') {
                    if ((contentEnd - position) % 256 == 0) checkCancelled();
                    contentEnd++;
                }
                int lineEnd = contentEnd < rangeEnd ? contentEnd + 1 : contentEnd;
                String line = builder.text.substring(position, contentEnd);
                String trimmed = line.stripLeading();
                int indentation = line.length() - trimmed.length();
                int markerWidth = 0;
                char marker = trimmed.isEmpty() ? 0 : trimmed.charAt(0);
                if (markdown && indentation <= 3 && (marker == '`' || marker == '~'))
                    while (markerWidth < trimmed.length()
                            && trimmed.charAt(markerWidth) == marker) {
                        if (markerWidth % 256 == 0) checkCancelled();
                        markerWidth++;
                    }
                boolean opensFence = fence == 0 && markerWidth >= 3;
                boolean closesFence =
                        fence != 0
                                && marker == fence
                                && markerWidth >= fenceWidth
                                && trimmed.substring(markerWidth).isBlank();
                int titleStart = markdown && fence == 0 && !opensFence ? headingStart(line) : -1;
                boolean newSection = titleStart >= 0;
                if ((line.isBlank() && fence == 0) || newSection || opensFence) {
                    if (paragraphStart >= 0) offer(paragraphStart, paragraphEnd, baseKey);
                    paragraphStart = -1;
                }
                if (newSection) {
                    builder.flush();
                    section++;
                    String label = line.substring(titleStart).strip();
                    int hashStart = label.length();
                    while (hashStart > 0 && label.charAt(hashStart - 1) == '#') {
                        if ((label.length() - hashStart) % 256 == 0) checkCancelled();
                        hashStart--;
                    }
                    if (hashStart > 0
                            && hashStart < label.length()
                            && (label.charAt(hashStart - 1) == ' '
                                    || label.charAt(hashStart - 1) == '\t'))
                        label = label.substring(0, hashStart).stripTrailing();
                    heading = Utf16.prefix(label, 200);
                }
                if (!line.isBlank() || fence != 0) {
                    if (paragraphStart < 0) paragraphStart = position;
                    paragraphEnd = lineEnd;
                }
                if (opensFence) {
                    fence = marker;
                    fenceWidth = markerWidth;
                } else if (closesFence) {
                    fence = 0;
                    offer(paragraphStart, paragraphEnd, baseKey);
                    paragraphStart = -1;
                }
                position = lineEnd;
            }
            if (paragraphStart >= 0) offer(paragraphStart, paragraphEnd, baseKey);
        }

        private void offer(int start, int end, String baseKey) {
            String key = markdown ? baseKey + ":section:" + section : baseKey;
            builder.offer(start, end, key, key, heading);
        }
    }

    /**
     * Recognize the existing ATX prefix without overlapping regex quantifiers. A candidate can
     * contain nearly the whole document's space budget, so both separator and label scans are
     * linear, bounded by that line, and cancellable. Preserve the old default-dot treatment of
     * Unicode line separators: those candidates remain ordinary canonical text, not headings.
     */
    private static int headingStart(String line) {
        checkCancelled();
        int position = 0;
        while (position < line.length() && position < 3 && line.charAt(position) == ' ') position++;
        int hashes = 0;
        while (position < line.length() && line.charAt(position) == '#') {
            if (++hashes > 6) return -1;
            position++;
        }
        if (hashes == 0) return -1;
        if (position == line.length()) return position;
        if (line.charAt(position) != ' ' && line.charAt(position) != '\t') return -1;
        int separatorStart = position;
        while (position < line.length()
                && (line.charAt(position) == ' ' || line.charAt(position) == '\t')) {
            if ((position - separatorStart) % 256 == 0) checkCancelled();
            position++;
        }
        for (int cursor = position; cursor < line.length(); cursor++) {
            if ((cursor - position) % 256 == 0) checkCancelled();
            char value = line.charAt(cursor);
            if (value == '\n'
                    || value == '\r'
                    || value == '\u0085'
                    || value == '\u2028'
                    || value == '\u2029') return -1;
        }
        checkCancelled();
        return position;
    }

    private static void validateSource(KnowledgeSourceStructure source) {
        checkCancelled();
        String text = source.normalizedText();
        if (source.schemaVersion() != 1
                || source.extractionProfile() == null
                || text == null
                || source.blocks().isEmpty()) throw invalidStructure();
        if (text.length() > MAX_STRUCTURAL_CHARS || source.blocks().size() > MAX_NATIVE_BLOCKS)
            throw new ExtractionLimitException(
                    "Knowledge structural source exceeds resource limit");
        if (text.isBlank() || text.indexOf('\r') >= 0) throw invalidStructure();
        for (int position = 0; position < text.length(); position++) {
            if (position % 256 == 0) checkCancelled();
            char value = text.charAt(position);
            if (Character.isHighSurrogate(value)) {
                if (++position >= text.length() || !Character.isLowSurrogate(text.charAt(position)))
                    throw invalidStructure();
            } else if (Character.isLowSurrogate(value)) throw invalidStructure();
        }
        ParsedDocument.Kind family = null;
        int previousEnd = 0;
        int page = 0;
        int sheet = -1;
        int row = 0;
        String sheetName = null;
        var ids = new HashSet<String>();
        for (var block : source.blocks()) {
            checkCancelled();
            if (block == null
                    || block.kind() == null
                    || block.id() == null
                    || block.id().isEmpty()
                    || block.id().length() > 128
                    || !ids.add(block.id())
                    || block.charStart() < previousEnd
                    || block.charEnd() < block.charStart()
                    || block.charEnd() > text.length()
                    || !boundary(text, block.charStart())
                    || !boundary(text, block.charEnd())
                    || !text.substring(previousEnd, block.charStart()).isBlank())
                throw invalidStructure();
            var current =
                    block.kind() == ParsedDocument.Kind.SHEET_ROW
                            ? ParsedDocument.Kind.SHEET
                            : block.kind();
            if (family == null) family = current;
            if (family != current) throw invalidStructure();
            switch (block.kind()) {
                case TEXT -> {
                    if (block.physicalPage() != null
                            || block.sheetIndex() != null
                            || block.sheetName() != null
                            || block.rowNumber() != null
                            || !block.cells().isEmpty()) throw invalidStructure();
                }
                case PDF_PAGE -> {
                    if (block.physicalPage() == null
                            || block.physicalPage() != ++page
                            || page > 2048
                            || block.sheetIndex() != null
                            || block.sheetName() != null
                            || block.rowNumber() != null
                            || !block.cells().isEmpty()) throw invalidStructure();
                }
                case SHEET -> {
                    if (block.sheetIndex() == null
                            || block.sheetIndex() != sheet + 1
                            || block.sheetIndex() >= 64
                            || block.sheetName() == null
                            || block.sheetName().isEmpty()
                            || block.sheetName().length() > 256
                            || block.physicalPage() != null
                            || block.rowNumber() != null
                            || !block.cells().isEmpty()) throw invalidStructure();
                    sheet = block.sheetIndex();
                    sheetName = block.sheetName();
                    row = 0;
                }
                case SHEET_ROW -> {
                    if (sheet < 0
                            || block.sheetIndex() == null
                            || block.sheetIndex() != sheet
                            || !Objects.equals(block.sheetName(), sheetName)
                            || block.rowNumber() == null
                            || block.rowNumber() <= row
                            || block.rowNumber() > 1_048_576
                            || block.physicalPage() != null) throw invalidStructure();
                    row = block.rowNumber();
                }
            }
            previousEnd = block.charEnd();
        }
        if (!text.substring(previousEnd).isBlank()) throw invalidStructure();
    }

    private static int safeEnd(String text, int end) {
        return boundary(text, end) ? end : end - 1;
    }

    private static boolean boundary(String text, int offset) {
        return offset == 0
                || offset == text.length()
                || !Character.isHighSurrogate(text.charAt(offset - 1))
                || !Character.isLowSurrogate(text.charAt(offset));
    }

    private static IllegalArgumentException invalidProfile() {
        return new IllegalArgumentException(
                "Unsupported or invalid knowledge structural chunking profile");
    }

    private static IllegalArgumentException invalidStructure() {
        return new IllegalArgumentException("Invalid knowledge structural chunking source");
    }

    private static void checkCancelled() {
        if (Thread.currentThread().isInterrupted())
            throw new CancellationException("Knowledge structural chunking cancelled");
    }
}
