package com.aiassistant.service;

/** Independent output/structure bounds, not a hard CPU or heap sandbox for third-party parsers. */
public record ExtractionLimits(
        int maxChars,
        int maxPages,
        int maxSheets,
        int maxRows,
        int maxColumns,
        int maxCells,
        int maxBlocks,
        int maxMetadataChars) {
    public ExtractionLimits {
        if (maxChars < 1
                || maxChars > 1_000_000
                || maxPages < 1
                || maxPages > 1_000_000
                || maxSheets < 1
                || maxSheets > 1024
                || maxRows < 1
                || maxRows > 1_048_576
                || maxColumns < 1
                || maxColumns > 16_384
                || maxCells < 1
                || maxCells > 2_000_000
                || maxBlocks < 1
                || maxBlocks > 1_000_000
                || maxMetadataChars < 1
                || maxMetadataChars > 64_000_000) {
            throw new IllegalArgumentException("Invalid structured-extraction resource limits");
        }
    }

    public static ExtractionLimits knowledge(int maxChars) {
        return new ExtractionLimits(maxChars, 2048, 64, 20_000, 256, 100_000, 24_000, 1_000_000);
    }
}
