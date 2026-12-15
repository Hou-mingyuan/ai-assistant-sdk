package com.aiassistant.knowledge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Shared server-rendered source locations; locator numbers never become model business evidence.
 */
public final class KnowledgeSourceFormatter {
    private static final int MAX_LOCATIONS = 64;
    private static final int MAX_LABEL_CHARS = 240;

    private KnowledgeSourceFormatter() {}

    /** Keep the existing atomic evidence JSON, while withholding server-only source coordinates. */
    public static ObjectNode modelSource(
            ObjectMapper mapper, KnowledgeModels.Evidence evidence, int citation) {
        ObjectNode result = mapper.valueToTree(evidence);
        result.remove("location");
        result.put("citation", "来源" + citation);
        return result;
    }

    /** A source list only for evidence actually supplied to the model, in its citation order. */
    public static String sourceList(List<KnowledgeModels.Evidence> evidence) {
        StringBuilder result = new StringBuilder("\n\n[来源]\n");
        for (int i = 0; i < evidence.size(); i++) {
            var source = evidence.get(i);
            result.append("- [来源")
                    .append(i + 1)
                    .append("] ")
                    .append(escapeMarkdown(source.sourceName()))
                    .append(" · v")
                    .append(source.version())
                    .append(" · ")
                    .append(escapeMarkdown(source.chunkId()))
                    .append(" · 正文字符 ")
                    .append(source.charStart())
                    .append('–')
                    .append(source.charEnd());
            appendPolicy(result, source.policy());
            appendLocation(result, source);
            result.append('\n');
        }
        return result.toString().stripTrailing();
    }

    private static void appendPolicy(StringBuilder result, KnowledgePolicy policy) {
        if (policy == null) return;
        result.append(" · 制度 ")
                .append(escapeMarkdown(policy.key()))
                .append(" · 生效 ")
                .append(escapeMarkdown(policy.effectiveFrom()));
        if (policy.effectiveUntil() != null) {
            result.append(" · 失效（不含） ").append(escapeMarkdown(policy.effectiveUntil()));
        }
    }

    private static void appendLocation(StringBuilder result, KnowledgeModels.Evidence evidence) {
        var location = evidence.location();
        if (location == null) return;
        Set<String> labels = new LinkedHashSet<>();
        int count = 0;
        for (var span : location.spans()) {
            if (count++ >= MAX_LOCATIONS) break;
            if (span.charStart() < evidence.charStart()
                    || span.charEnd() > evidence.charEnd()
                    || span.charEnd() < span.charStart()) continue;
            if ("PDF_PAGE".equals(span.kind())
                    && span.physicalPage() != null
                    && span.physicalPage() > 0) {
                labels.add("PDF物理第" + span.physicalPage() + "页");
            } else if (("SHEET".equals(span.kind()) || "SHEET_ROW".equals(span.kind()))
                    && span.sheetName() != null
                    && span.sheetIndex() != null
                    && span.sheetIndex() >= 0) {
                String label = "工作表「" + escapeMarkdown(span.sheetName()) + "」";
                if (validRows(span.rowStart(), span.rowEnd())) {
                    if (validColumns(span.columnStart(), span.columnEnd())) {
                        String start = columnName(span.columnStart()) + span.rowStart();
                        String end = columnName(span.columnEnd()) + span.rowEnd();
                        label += " · " + start + (start.equals(end) ? "" : ":" + end);
                    } else {
                        label +=
                                " · 原第"
                                        + span.rowStart()
                                        + (span.rowStart().equals(span.rowEnd())
                                                ? ""
                                                : "–" + span.rowEnd())
                                        + "行";
                    }
                }
                labels.add(label);
            }
        }
        if (!labels.isEmpty()) result.append(" · ").append(String.join("；", labels));
        if (location.truncated() || location.spans().size() > MAX_LOCATIONS)
            result.append(" · 定位仅列部分片段");
    }

    private static boolean validRows(Integer start, Integer end) {
        return start != null && end != null && start > 0 && end >= start && end <= 1_048_576;
    }

    private static boolean validColumns(Integer start, Integer end) {
        return start != null && end != null && start > 0 && end >= start && end <= 16_384;
    }

    private static String columnName(int column) {
        StringBuilder result = new StringBuilder();
        while (column > 0) {
            column--;
            result.append((char) ('A' + column % 26));
            column /= 26;
        }
        return result.reverse().toString();
    }

    private static String escapeMarkdown(String text) {
        if (text == null) return "";
        String value = text.replaceAll("[\\p{Cntrl}\\u2028\\u2029]", " ");
        if (value.length() > MAX_LABEL_CHARS) {
            int end = MAX_LABEL_CHARS - 1;
            if (Character.isHighSurrogate(value.charAt(end - 1))) end--;
            value = value.substring(0, end) + "…";
        }
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\\", "\\\\")
                .replace("[", "\\[")
                .replace("]", "\\]")
                .replace("*", "\\*")
                .replace("_", "\\_")
                .replace("`", "\\`");
    }
}
