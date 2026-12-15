package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class KnowledgeChunkerTest {
    @Test
    void chunksCoverLongSourceAndOffsetsPreserveHeadingsAndUnicode() {
        KnowledgeProperties properties = new KnowledgeProperties();
        properties.setChunkChars(100);
        properties.setChunkOverlapChars(10);
        var chunker = new KnowledgeChunker(properties);
        String text =
                chunker.normalize("# 报销制度\r\n" + "出差住宿😀需要原始票据。\r\n".repeat(20) + "尾部唯一答案731元");
        var chunks = chunker.split(text);
        boolean[] covered = new boolean[text.length()];
        for (var chunk : chunks) {
            assertEquals(text.substring(chunk.charStart(), chunk.charEnd()), chunk.text());
            assertFalse(Character.isLowSurrogate(chunk.text().charAt(0)));
            assertFalse(Character.isHighSurrogate(chunk.text().charAt(chunk.text().length() - 1)));
            assertEquals("报销制度", chunk.heading());
            for (int i = chunk.charStart(); i < chunk.charEnd(); i++) covered[i] = true;
        }
        for (boolean characterCovered : covered) assertTrue(characterCovered);
        assertTrue(chunks.getLast().text().contains("731元"));
    }

    @Test
    void headingBudgetDoesNotSplitANameOrChangeSourceOffsets() {
        var chunker = new KnowledgeChunker(new KnowledgeProperties());
        String prefix = "甲".repeat(199);
        String fits = "乙".repeat(198) + "𠮷";
        for (var label : List.of(prefix + "𠮷野", fits, fits + "市")) {
            String source = "# " + label + "\n原始制度。";
            var chunk = chunker.split(source).getFirst();
            assertEquals(label.startsWith(prefix) ? prefix : fits, chunk.heading());
            assertEquals(source, source.substring(chunk.charStart(), chunk.charEnd()));
            assertEquals(source, chunk.text());
        }
    }

    @Test
    void excessiveChunkCountIsRejectedRatherThanTruncated() {
        KnowledgeProperties properties = new KnowledgeProperties();
        properties.setChunkChars(100);
        properties.setChunkOverlapChars(10);
        properties.setMaxChunksPerDocument(2);
        assertThrows(
                IllegalArgumentException.class,
                () -> new KnowledgeChunker(properties).split("测试材料".repeat(100)));
    }

    @Test
    void validatesChunkSettingsAndRetainsIdentifiers() {
        KnowledgeProperties properties = new KnowledgeProperties();
        properties.setChunkOverlapChars(properties.getChunkChars());
        assertThrows(IllegalArgumentException.class, properties::validate);
        assertTrue(KnowledgeService.terms("请查ZX-2026_B，住宿报销").contains("zx-2026_b"));
        assertTrue(KnowledgeService.terms("住宿报销").contains("报销"));
        assertFalse(KnowledgeService.terms("住宿报销").contains("住宿报销"));
    }
}
