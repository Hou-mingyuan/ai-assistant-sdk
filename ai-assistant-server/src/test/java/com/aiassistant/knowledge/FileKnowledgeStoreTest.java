package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

class FileKnowledgeStoreTest {
    @TempDir Path directory;
    private static final KnowledgeModels.Scope SCOPE =
            new KnowledgeModels.Scope("company-a", "alice");

    @Test
    void malformedTenantOrUserCannotAliasAnotherUtf8StorageKey() {
        String high = "id-" + (char) 0xd83d;
        String low = "id-" + (char) 0xdc64;
        for (var malformed : List.of(high, low, high + "x", low + high)) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new KnowledgeModels.Scope(malformed, "alice"));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new KnowledgeModels.Scope("company-a", malformed));
        }
    }

    @Test
    void supplementaryCharactersStayDistinctAcrossScopesAndReopens() {
        var props = properties();
        var store = new FileKnowledgeStore(props, new ObjectMapper());
        var owner = new KnowledgeModels.Scope("组织🌏", "员工👤");
        var id = UUID.randomUUID().toString();
        var doc =
                new KnowledgeModels.Document(
                        id,
                        "default",
                        "policy.txt",
                        1,
                        "now",
                        "now",
                        "hash",
                        5,
                        List.of(new KnowledgeModels.Chunk("chunk-1", 0, "", 0, 5, "hello")));
        store.save(owner, doc);
        var reopened = new FileKnowledgeStore(props, new ObjectMapper());
        for (var other :
                List.of(
                        new KnowledgeModels.Scope("组织🌏", "员工👥"),
                        new KnowledgeModels.Scope("组织🌎", "员工👤"),
                        new KnowledgeModels.Scope("组织?", "员工?"))) {
            assertTrue(reopened.get(other, id).isEmpty());
            assertTrue(reopened.list(other).isEmpty());
            assertFalse(reopened.delete(other, id));
        }
        assertEquals(doc, reopened.get(owner, id).orElseThrow());
    }

    private KnowledgeProperties properties() {
        var properties = new KnowledgeProperties();
        properties.setDirectory(directory.toString());
        return properties;
    }

    private Path owner() {
        return directory
                .resolve(FileKnowledgeStore.hash(SCOPE.tenantId()))
                .resolve(FileKnowledgeStore.hash(SCOPE.userId()));
    }

    @Test
    void malformedOrOversizedPersistedRecordsFailClosed() throws Exception {
        var store = new FileKnowledgeStore(properties(), new ObjectMapper());
        Files.createDirectories(owner());
        String id = UUID.randomUUID().toString();
        Path file = owner().resolve(id + ".json");
        Files.writeString(file, "{invalid-json");
        assertEquals(
                503,
                assertThrows(ResponseStatusException.class, () -> store.list(SCOPE))
                        .getStatusCode()
                        .value());
        assertEquals(
                503,
                assertThrows(ResponseStatusException.class, () -> store.get(SCOPE, id))
                        .getStatusCode()
                        .value());
        assertTrue(store.delete(SCOPE, id));
        assertTrue(store.list(SCOPE).isEmpty());
    }

    @Test
    void persistedRecordCannotRedirectToAnotherDocumentId() throws Exception {
        var store = new FileKnowledgeStore(properties(), new ObjectMapper());
        String id = UUID.randomUUID().toString();
        var doc =
                new KnowledgeModels.Document(
                        id,
                        "default",
                        "source.txt",
                        1,
                        "now",
                        "now",
                        "hash",
                        5,
                        List.of(new KnowledgeModels.Chunk("chunk-1", 0, "", 0, 5, "hello")));
        store.save(SCOPE, doc);
        Files.move(owner().resolve(id + ".json"), owner().resolve(UUID.randomUUID() + ".json"));
        assertEquals(
                503,
                assertThrows(ResponseStatusException.class, () -> store.list(SCOPE))
                        .getStatusCode()
                        .value());
    }

    @Test
    void globalQuotaAppliesAcrossUserScopes() {
        var properties = properties();
        properties.setMaxStoredDocuments(1);
        var store = new FileKnowledgeStore(properties, new ObjectMapper());
        var service = new KnowledgeService(properties, store);
        service.ingest(SCOPE, null, "one.txt", "QUOTA-01资料", null);
        assertEquals(
                413,
                assertThrows(
                                ResponseStatusException.class,
                                () ->
                                        service.ingest(
                                                new KnowledgeModels.Scope("other", "bob"),
                                                null,
                                                "two.txt",
                                                "QUOTA-02资料",
                                                null))
                        .getStatusCode()
                        .value());
        assertEquals(1, service.list(SCOPE, null).size());
    }
}
