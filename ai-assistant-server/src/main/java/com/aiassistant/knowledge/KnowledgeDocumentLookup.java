package com.aiassistant.knowledge;

import com.aiassistant.service.ParsedDocument;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * A document key in the introduction identifies a short, single-root text document. This is a
 * whole-document lookup. It does not change lexical scores or section adjacency.
 */
final class KnowledgeDocumentLookup {
    private static final int MAX_CHARS = 2048;
    private static final int MAX_CHILDREN = 6;
    private static final Pattern KEY =
            Pattern.compile("(?=.*[a-zA-Z])(?=.*[0-9])[a-zA-Z0-9]+(?:[-_][a-zA-Z0-9]+)+");
    private static final String SUBJECT = "(?:文档|文件|制度|政策|规范|服务|产品|商品|手册)";
    private static final String LABEL =
            "(?:"
                    + SUBJECT
                    + "(?:或"
                    + SUBJECT
                    + ")?(?:编号|编码)|"
                    + "(?:document|policy|service|product|manual)[ \\t]+(?:id|code|number|no\\.?))";
    private static final Pattern DECLARATION =
            Pattern.compile("(?i)" + LABEL + "[ \\t]*[:：][ \\t]*([a-z0-9_-]{1,128})[ \\t]*");
    // Also reject secondary declarations hidden in headings or list items. A fact such
    // as a container number in the body need not identify a second document.
    private static final Pattern LABEL_OR_ASSIGNMENT =
            Pattern.compile(
                    "(?im)(?:"
                            + LABEL
                            + "|^[^\\p{L}\\r\\n]*(?:[旧新原][版款]?)?(?:编号|编码))"
                            + "[ \\t*_~\\p{Pe}\\p{Pf}]*+(?:[:=是为]|is\\b|[a-z0-9]+[-_./][a-z0-9])");
    private static final Pattern HEADING_CODE =
            Pattern.compile("(?i)(?:[a-z][-_. /]*[0-9]|[0-9][-_. /]+[a-z])");
    private static final Pattern DISALLOWED =
            Pattern.compile("(?m)^[ \\t]*(?:\u0060{3,}|~{3,}|=+[ \\t]*$|-+[ \\t]*$)|[|<\\p{Cf}]");

    private KnowledgeDocumentLookup() {}

    static boolean candidate(KnowledgeModels.SearchResult search) {
        if (!"lexical".equals(search.retrievalMode())
                || search.evidence().size() != 1
                || search.query() == null
                || search.query().length() > 512) return false;
        String key = search.query().strip();
        var hit = search.evidence().getFirst();
        if (key.length() > 128
                || !KEY.matcher(key).matches()
                || !Double.isFinite(hit.score())
                || hit.score() <= 0
                || hit.charStart() != 0
                || hit.text().length() > MAX_CHARS
                || !hit.text().startsWith("# ")) return false;
        String[] lines = hit.text().split("\\n");
        int last = lines.length - 1;
        if (last < 1 || last > 1 && !lines[last - 1].isBlank()) return false;
        for (int i = 1; i < last; i++)
            if (!lines[i].isBlank() && !lines[i].startsWith("> ")) return false;
        var declaration = DECLARATION.matcher(lines[last]);
        return declaration.matches() && key.equalsIgnoreCase(declaration.group(1));
    }

    static Optional<KnowledgeModels.SearchResult> fromDocument(
            KnowledgeModels.SearchResult search, KnowledgeModels.Document document) {
        var structure = document.structure();
        var children = document.chunks();
        var anchor = search.evidence().getFirst();
        if (!document.id().equals(anchor.documentId())
                || document.version() != anchor.version()
                || children.size() < 2
                || children.size() > MAX_CHILDREN
                || !children.getFirst().id().equals(anchor.chunkId())
                || !children.getFirst().text().equals(anchor.text())
                || !plainText(document.sourceName(), structure)
                || !singleRecord(structure.normalizedText(), children)) return Optional.empty();
        try {
            var plan = KnowledgeChunker.plan(structure);
            if (!plan.children().equals(children)
                    || plan.parents().size() != children.size()
                    || plan.parents().stream().anyMatch(parent -> parent.childIds().size() != 1)
                    || plan.parents().stream()
                                    .map(KnowledgeChunker.Parent::boundaryKey)
                                    .distinct()
                                    .count()
                            != children.size()) return Optional.empty();
        } catch (IllegalArgumentException unsupported) {
            return Optional.empty();
        }

        List<KnowledgeModels.Evidence> evidence = new ArrayList<>();
        evidence.add(anchor);
        for (var child : children.subList(1, children.size())) {
            evidence.add(
                    new KnowledgeModels.Evidence(
                            document.id(),
                            document.sourceName(),
                            document.version(),
                            child.id(),
                            child.heading(),
                            child.charStart(),
                            child.charEnd(),
                            child.text(),
                            0,
                            KnowledgeSourceStructure.location(
                                    document, child.charStart(), child.charEnd()),
                            document.policy()));
        }
        return Optional.of(
                new KnowledgeModels.SearchResult(
                        search.retrievalMode(), search.query(), evidence, search.limitations()));
    }

    private static boolean plainText(String name, KnowledgeSourceStructure structure) {
        if (!KnowledgeChunker.supports(structure)
                || structure.schemaVersion() != 1
                || structure.normalizedText().length() > MAX_CHARS
                || !structure.limitations().isEmpty()
                || structure.blocks().size() != 1) return false;
        String file = name.toLowerCase(Locale.ROOT);
        if (!(file.endsWith(".md") || file.endsWith(".markdown") || file.endsWith(".txt")))
            return false;
        if (!"host-text-v1".equals(structure.extractionProfile())
                && !"structured-source-v1/text-newlines-v1".equals(structure.extractionProfile()))
            return false;
        var block = structure.blocks().getFirst();
        return block.kind() == ParsedDocument.Kind.TEXT
                && block.charStart() == 0
                && block.charEnd() == structure.normalizedText().length();
    }

    private static boolean headingContainsCode(KnowledgeModels.Chunk child) {
        // Inspect the full heading before display truncation. Digit-first codes can
        // contain a unit-like prefix, so apply the query grammar to whole tokens too.
        String line = child.text().lines().findFirst().orElse("");
        return HEADING_CODE.matcher(KnowledgeService.canonical(line)).find()
                || KnowledgeService.frequencies(line).keySet().stream()
                        .anyMatch(term -> KEY.matcher(term).matches());
    }

    private static boolean singleRecord(String text, List<KnowledgeModels.Chunk> children) {
        if (DISALLOWED.matcher(text).find()
                || text.lines().anyMatch(line -> line.startsWith("    ") || line.startsWith("\t")))
            return false;
        var declarations = LABEL_OR_ASSIGNMENT.matcher(KnowledgeService.canonical(text));
        if (!declarations.find() || declarations.find()) return false;
        // The introductory H1 and each subordinate H2 must be complete stored sections.
        // Reject peer roots, nested records, split sections and unaccounted nonblank gaps.
        int offset = 0;
        for (var child : children) {
            String prefix = offset == 0 ? "# " : "## ";
            if (!child.text().startsWith(prefix)
                    || child.heading().isBlank()
                    || headingContainsCode(child)
                    || child.charStart() < offset
                    || child.charEnd() > text.length()
                    || !text.substring(offset, child.charStart()).isBlank()) return false;
            offset = child.charEnd();
        }
        return text.substring(offset).isBlank();
    }
}
