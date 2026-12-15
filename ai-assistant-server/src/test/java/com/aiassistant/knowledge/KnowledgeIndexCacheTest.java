package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KnowledgeIndexCacheTest {
    @TempDir Path directory;
    private static final KnowledgeModels.Scope ALICE =
            new KnowledgeModels.Scope("company", "alice");
    private KnowledgeProperties properties;
    private CountingStore store;
    private KnowledgeService knowledge;

    @BeforeEach
    void setup() {
        properties = new KnowledgeProperties();
        properties.setDirectory(directory.toString());
        store = new CountingStore(new FileKnowledgeStore(properties, new ObjectMapper()));
        knowledge = new KnowledgeService(properties, store);
    }

    @Test
    void repeatedQueriesReuseTokenizedIndexAndMutationInvalidatesImmediately() {
        var old = knowledge.ingest(ALICE, null, "policy.md", "OLD-21 住宿报销上限500元", null);
        assertEquals(1, knowledge.search(ALICE, null, "OLD-21", 3).evidence().size());
        int loaded = store.loads;
        for (int i = 0; i < 20; i++) knowledge.search(ALICE, null, "住宿报销", 3);
        assertEquals(loaded, store.loads, "Cached queries must not reload/tokenize every document");
        knowledge.ingest(ALICE, null, "policy.md", "NEW-21 住宿报销上限700元", old.id());
        assertTrue(knowledge.search(ALICE, null, "OLD-21", 3).evidence().isEmpty());
        assertEquals(2, knowledge.search(ALICE, null, "NEW-21", 3).evidence().getFirst().version());
        assertTrue(knowledge.delete(ALICE, null, old.id()));
        assertTrue(knowledge.search(ALICE, null, "NEW-21", 3).evidence().isEmpty());
    }

    @Test
    void storageRevisionFindsReplacementFromAnotherStoreInstance() {
        var old = knowledge.ingest(ALICE, null, "policy.md", "EXTERNAL-OLD policy", null);
        knowledge.search(ALICE, null, "EXTERNAL-OLD", 3);
        var writer =
                new KnowledgeService(
                        properties, new FileKnowledgeStore(properties, new ObjectMapper()));
        writer.ingest(ALICE, null, "policy.md", "EXTERNAL-NEW policy", old.id());
        assertTrue(knowledge.search(ALICE, null, "EXTERNAL-OLD", 3).evidence().isEmpty());
        assertEquals(
                2,
                knowledge.search(ALICE, null, "EXTERNAL-NEW", 3).evidence().getFirst().version());
        writer.delete(ALICE, null, old.id());
        assertTrue(knowledge.search(ALICE, null, "EXTERNAL-NEW", 3).evidence().isEmpty());
    }

    @Test
    void boundedLruSeparatesCollectionsAndOwners() {
        properties.setMaxCachedIndexes(1);
        knowledge.ingest(ALICE, "one", "one.md", "SHARED-11 private", null);
        knowledge.ingest(ALICE, "two", "two.md", "SHARED-11 collection two", null);
        assertEquals(1, knowledge.search(ALICE, "one", "SHARED-11", 3).evidence().size());
        int loaded = store.loads;
        knowledge.search(ALICE, "two", "SHARED-11", 3);
        knowledge.search(ALICE, "one", "SHARED-11", 3);
        assertEquals(loaded + 2, store.loads);
        assertTrue(
                knowledge
                        .search(new KnowledgeModels.Scope("company", "bob"), "one", "SHARED-11", 3)
                        .evidence()
                        .isEmpty());
        assertTrue(
                knowledge
                        .search(new KnowledgeModels.Scope("other", "alice"), "one", "SHARED-11", 3)
                        .evidence()
                        .isEmpty());
    }

    @Test
    void hostStoreWithoutRevisionNeverServesStaleCachedEvidence() {
        store.revisions = false;
        var old = knowledge.ingest(ALICE, null, "policy.md", "UNCACHED-11 private", null);
        knowledge.search(ALICE, null, "UNCACHED-11", 3);
        int loaded = store.loads;
        knowledge.search(ALICE, null, "UNCACHED-11", 3);
        assertEquals(loaded + 1, store.loads);
        store.delegate.delete(ALICE, old.id());
        assertTrue(knowledge.search(ALICE, null, "UNCACHED-11", 3).evidence().isEmpty());
    }

    private static final class CountingStore implements KnowledgeStore {
        private final KnowledgeStore delegate;
        private int loads;
        private boolean revisions = true;

        private CountingStore(KnowledgeStore delegate) {
            this.delegate = delegate;
        }

        public List<KnowledgeModels.Document> list(KnowledgeModels.Scope scope) {
            loads++;
            return delegate.list(scope);
        }

        public Optional<KnowledgeModels.Document> get(KnowledgeModels.Scope scope, String id) {
            return delegate.get(scope, id);
        }

        public void save(KnowledgeModels.Scope scope, KnowledgeModels.Document doc) {
            delegate.save(scope, doc);
        }

        public boolean delete(KnowledgeModels.Scope scope, String id) {
            return delegate.delete(scope, id);
        }

        public Optional<String> revision(KnowledgeModels.Scope scope) {
            return revisions ? delegate.revision(scope) : Optional.empty();
        }
    }
}
