package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

class KnowledgeScopedContextTest {
    private static final KnowledgeModels.Scope OWNER = new KnowledgeModels.Scope("team", "alice");
    private static final KnowledgeApplicability DAY =
            new KnowledgeApplicability("2026-01-15", null);
    private static final String MANUAL =
            """
            # 差旅短手册

            文档编号：TRIP-204

            ## 适用范围
            上海市内出差

            ## 报销标准
            住宿每晚500元。
            """;
    private KnowledgeService service;
    private String id;

    @BeforeEach
    void prepare(@TempDir Path directory) {
        var config = new KnowledgeProperties();
        config.setDirectory(directory.toString());
        service = new KnowledgeService(config, new FileKnowledgeStore(config, new ObjectMapper()));
        id = service.ingest(OWNER, "policies", "travel.md", MANUAL, null).id();
    }

    @ParameterizedTest
    @ValueSource(strings = {"TRIP-204", "TRIP-204?", "TRIP-204？"})
    void addsVerifiedSectionsWithoutChangingRawRankingOrReadingOtherScopes(String query) {
        var foreign = MANUAL.replace("500元", "禁止跨范围");
        service.ingest(
                new KnowledgeModels.Scope("team", "bob"), "policies", "other.md", foreign, null);
        service.ingest(
                new KnowledgeModels.Scope("else", "alice"), "policies", "other.md", foreign, null);
        service.ingest(OWNER, "other", "other.md", foreign, null);
        service.ingest(
                OWNER,
                "policies",
                "expired.md",
                foreign,
                null,
                new KnowledgePolicy("old", "2024-01-01", "2025-01-01"));
        var raw = service.searchApplicable(OWNER, "policies", query, 5, "lexical", DAY);
        assertEquals(1, raw.evidence().size());
        assertFalse(raw.evidence().getFirst().text().contains("500元"));
        var context = service.searchWithContext(OWNER, "policies", query, 5, DAY);
        assertEquals(3, context.evidence().size());
        assertEquals(raw.evidence().getFirst(), context.evidence().getFirst());
        assertTrue(
                context.evidence().stream()
                        .allMatch(
                                e ->
                                        id.equals(e.documentId())
                                                && e.text()
                                                        .equals(
                                                                MANUAL.substring(
                                                                        e.charStart(),
                                                                        e.charEnd()))));
        assertTrue(
                context.evidence().stream()
                        .anyMatch(e -> e.score() == 0 && e.text().contains("500元")));
        assertEquals(raw, service.searchApplicable(OWNER, "policies", query, 5, "lexical", DAY));
        assertTrue(service.delete(OWNER, "policies", id));
        assertThrows(ResponseStatusException.class, context.validation()::run);
        assertTrue(
                service.searchWithContext(OWNER, "policies", query, 5, DAY).evidence().isEmpty());
    }

    @Test
    void noPartialManualAndNoStaleSelectionAfterDuplicateAppears() {
        var limited = service.searchWithContext(OWNER, "policies", "TRIP-204", 2, DAY);
        assertEquals(1, limited.evidence().size());
        assertTrue(limited.limitations().stream().anyMatch(s -> s.contains("budget")));
        var prior = service.searchWithContext(OWNER, "policies", "TRIP-204", 5, DAY);
        service.ingest(OWNER, "policies", "other.md", MANUAL.replace("500元", "400元"), null);
        assertThrows(ResponseStatusException.class, prior.validation()::run);
        var current = service.searchWithContext(OWNER, "policies", "TRIP-204", 5, DAY);
        assertEquals(2, current.evidence().size());
        assertTrue(current.evidence().stream().noneMatch(e -> e.text().contains("元")));
    }
}
