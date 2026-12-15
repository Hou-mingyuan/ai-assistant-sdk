package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.server.ResponseStatusException;

class KnowledgeServiceTest {
    @TempDir Path directory;
    private KnowledgeProperties properties;
    private KnowledgeService service;
    private static final KnowledgeModels.Scope ALICE =
            new KnowledgeModels.Scope("company-a", "alice");

    @BeforeEach
    void setUp() {
        properties = new KnowledgeProperties();
        properties.setDirectory(directory.toString());
        properties.setChunkChars(240);
        properties.setChunkOverlapChars(30);
        service = createService();
    }

    private KnowledgeService createService() {
        return new KnowledgeService(
                properties, new FileKnowledgeStore(properties, new ObjectMapper()));
    }

    @Test
    void uploadsRealTextAndFindsChinesePolicyWithSourceEvidenceAfterRestart() {
        var file =
                new MockMultipartFile(
                        "file",
                        "差旅制度.md",
                        "text/markdown",
                        "# 住宿报销\n上海住宿报销上限每天600元，须提供住宿发票。\n# 交通报销\n高铁二等座实报实销。"
                                .getBytes(StandardCharsets.UTF_8));
        var document = service.upload(ALICE, "policies", file, null);
        service = createService();

        var result = service.search(ALICE, "policies", "上海住宿报销上限", 5);

        assertEquals("lexical", result.retrievalMode());
        assertFalse(result.evidence().isEmpty());
        var source = result.evidence().getFirst();
        assertEquals(document.id(), source.documentId());
        assertEquals("差旅制度.md", source.sourceName());
        assertEquals(1, source.version());
        assertTrue(source.text().contains("600元"));
        assertEquals(source.text().length(), source.charEnd() - source.charStart());
        assertFalse(service.capabilities().vectorSearch());
        assertFalse(service.capabilities().reranking());
        assertTrue(service.capabilities().persistent());
    }

    @Test
    void findsTailAndExactIdentifiersWithoutMatchingNeighboringId() {
        String text =
                "# 普通说明\n" + "这是一般说明，不包含业务答案。\n".repeat(160) + "\n# 尾部型号\nZX-2026-B 的保修期为37个月。";
        var document = service.ingest(ALICE, "products", "型号.md", text, null);

        var result = service.search(ALICE, "products", "ZX-2026-B", 3);

        assertTrue(document.chunkCount() > 10);
        assertFalse(result.evidence().isEmpty());
        assertTrue(result.evidence().getFirst().text().contains("37个月"));
        assertTrue(result.evidence().getFirst().charStart() > text.length() - 500);
        assertTrue(service.search(ALICE, "products", "ZX-2026-C", 3).evidence().isEmpty());
    }

    @Test
    void replacementRemovesOldEvidenceAndIncrementsVersion() {
        var before = service.ingest(ALICE, null, "policy.txt", "Alpha-2025 报销限额500元。", null);
        var after = service.ingest(ALICE, null, "policy.txt", "Beta-2026 报销限额700元。", before.id());

        assertEquals(before.id(), after.id());
        assertEquals(2, after.version());
        assertTrue(service.search(ALICE, null, "Alpha-2025", 5).evidence().isEmpty());
        assertEquals(
                2, service.search(ALICE, null, "Beta-2026", 5).evidence().getFirst().version());
        assertEquals(1, service.list(ALICE, null).size());
    }

    @Test
    void duplicateUploadIsIdempotentAndDeletionCannotLeaveSearchableCache() {
        var first = service.ingest(ALICE, null, "terms.txt", "撤销规则TOKEN-019：申请必须由本人提交。", null);
        var duplicate = service.ingest(ALICE, null, "terms.txt", "撤销规则TOKEN-019：申请必须由本人提交。", null);
        assertEquals(first.id(), duplicate.id());
        assertEquals(1, duplicate.version());
        assertTrue(service.delete(ALICE, null, first.id()));
        assertFalse(service.delete(ALICE, null, first.id()));
        assertTrue(createService().search(ALICE, null, "TOKEN-019", 5).evidence().isEmpty());
    }

    @Test
    void isolatesTenantUserAndCollectionBeforeRanking() {
        var document = service.ingest(ALICE, "private", "private.txt", "SECRET-472 保密工资规则。", null);
        var bob = new KnowledgeModels.Scope("company-a", "bob");
        var otherTenant = new KnowledgeModels.Scope("company-b", "alice");
        assertTrue(service.list(bob, "private").isEmpty());
        assertTrue(service.search(bob, "private", "SECRET-472", 5).evidence().isEmpty());
        assertTrue(service.search(otherTenant, "private", "SECRET-472", 5).evidence().isEmpty());
        assertTrue(service.search(ALICE, "different", "SECRET-472", 5).evidence().isEmpty());
        assertFalse(service.delete(bob, "private", document.id()));
        assertFalse(service.delete(ALICE, "different", document.id()));
        assertEquals(
                404,
                assertThrows(
                                ResponseStatusException.class,
                                () ->
                                        service.ingest(
                                                bob, "private", "x.txt", "伪造修改", document.id()))
                        .getStatusCode()
                        .value());
        assertFalse(service.search(ALICE, "private", "SECRET-472", 5).evidence().isEmpty());
    }

    @Test
    void refusesOversizedExtractedTextInsteadOfSilentlyIndexingPrefix() {
        properties.setMaxDocumentChars(100);
        service = createService();
        var file =
                new MockMultipartFile(
                        "file",
                        "long.txt",
                        "text/plain",
                        "a".repeat(101).getBytes(StandardCharsets.UTF_8));
        assertEquals(
                413,
                assertThrows(
                                ResponseStatusException.class,
                                () -> service.upload(ALICE, null, file, null))
                        .getStatusCode()
                        .value());
        assertTrue(service.list(ALICE, null).isEmpty());
    }

    @Test
    void enforcesDocumentAndStorageLimitsWithoutDestroyingExistingData() {
        properties.setMaxDocumentsPerScope(1);
        service = createService();
        var first = service.ingest(ALICE, null, "first.txt", "FIRST-01 数据保留", null);
        assertEquals(
                413,
                assertThrows(
                                ResponseStatusException.class,
                                () ->
                                        service.ingest(
                                                ALICE, null, "second.txt", "SECOND-02 数据", null))
                        .getStatusCode()
                        .value());
        properties.setMaxStoreBytes(10);
        assertEquals(
                413,
                assertThrows(
                                ResponseStatusException.class,
                                () ->
                                        service.ingest(
                                                ALICE,
                                                null,
                                                "first.txt",
                                                "CHANGED-03 新数据",
                                                first.id()))
                        .getStatusCode()
                        .value());
        assertFalse(service.search(ALICE, null, "FIRST-01", 3).evidence().isEmpty());
    }

    @Test
    void rejectsInvalidPathsQueriesEmptyFilesAndFalseBinaryFiles() {
        assertEquals(
                400,
                assertThrows(ResponseStatusException.class, () -> service.list(ALICE, "../escape"))
                        .getStatusCode()
                        .value());
        assertEquals(
                400,
                assertThrows(
                                ResponseStatusException.class,
                                () -> service.delete(ALICE, null, "../../escape"))
                        .getStatusCode()
                        .value());
        assertThrows(ResponseStatusException.class, () -> service.search(ALICE, null, " ", 3));
        assertThrows(
                ResponseStatusException.class,
                () -> service.search(ALICE, null, "q".repeat(513), 3));
        assertThrows(
                ResponseStatusException.class,
                () -> service.ingest(ALICE, null, "empty.txt", " ", null));
        var invalid =
                new MockMultipartFile(
                        "file",
                        "fake.pdf",
                        "application/pdf",
                        "not a PDF".getBytes(StandardCharsets.UTF_8));
        assertEquals(
                400,
                assertThrows(
                                ResponseStatusException.class,
                                () -> service.upload(ALICE, null, invalid, null))
                        .getStatusCode()
                        .value());
    }

    @Test
    void queryLimitIsBoundedAndUnmatchedQuestionReturnsNoEvidence() {
        service.ingest(ALICE, null, "rules.md", ("# 报销\n报销流程必须提交原始票据。\n").repeat(40), null);
        assertEquals(1, service.search(ALICE, null, "报销", 1).evidence().size());
        assertTrue(
                service.search(ALICE, null, "报销", Integer.MAX_VALUE).evidence().size()
                        <= properties.getMaxSearchResults());
        assertTrue(service.search(ALICE, null, "不存在的火星政策", 3).evidence().isEmpty());
    }

    @Test
    void filenamesAreMetadataOnlyAndDoNotBecomeFilesystemPaths() {
        var document = service.ingest(ALICE, null, "../../机密\r\n文件.txt", "PATH-01 内部内容", null);
        assertEquals("机密文件.txt", document.sourceName());
        assertFalse(directory.resolve("机密文件.txt").toFile().exists());
        assertTrue(service.delete(ALICE, null, document.id()));
    }
}
