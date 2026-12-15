package com.aiassistant.service;

import java.util.List;
import java.util.Objects;

/** Extracted source text and physical locators; every offset uses normalized UTF-16 characters. */
public record ParsedDocument(
        String normalizedText,
        String extractionProfile,
        List<Block> blocks,
        List<String> limitations) {
    public ParsedDocument {
        Objects.requireNonNull(normalizedText, "normalizedText");
        Objects.requireNonNull(extractionProfile, "extractionProfile");
        blocks = List.copyOf(blocks);
        limitations = List.copyOf(limitations);
    }

    public enum Kind {
        TEXT,
        PDF_PAGE,
        SHEET,
        SHEET_ROW
    }

    /** Sheet indices are zero-based; physical pages and original worksheet rows are one-based. */
    public record Block(
            String id,
            Kind kind,
            int charStart,
            int charEnd,
            Integer physicalPage,
            Integer sheetIndex,
            String sheetName,
            Integer rowNumber,
            List<Cell> cells) {
        public Block {
            cells = List.copyOf(cells);
        }
    }

    /** Original one-based column and absolute source-text range, including empty explicit cells. */
    public record Cell(int column, int charStart, int charEnd, String valueKind) {}

    /** Conservative JSON-sized metadata estimate shared with storage and index-cache budgets. */
    public static long metadataChars(List<Block> blocks) {
        long count = 0;
        for (var block : blocks) {
            count +=
                    256L
                            + jsonChars(block.id())
                            + jsonChars(block.kind() == null ? null : block.kind().name())
                            + jsonChars(block.sheetName());
            for (var cell : block.cells()) count += 96L + jsonChars(cell.valueKind());
        }
        return count;
    }

    private static long jsonChars(String text) {
        return text == null ? 0 : 6L * text.length();
    }
}
