package com.aiassistant.knowledge;

import java.util.List;
import java.util.Optional;

/** Tenant/user-scoped storage SPI; implementations must make replacements and deletions atomic. */
public interface KnowledgeStore {
    List<KnowledgeModels.Document> list(KnowledgeModels.Scope scope);

    Optional<KnowledgeModels.Document> get(KnowledgeModels.Scope scope, String id);

    void save(KnowledgeModels.Scope scope, KnowledgeModels.Document document);

    boolean delete(KnowledgeModels.Scope scope, String id);

    /** A cheap scope revision; empty disables caching for stores without revision tracking. */
    default Optional<String> revision(KnowledgeModels.Scope scope) {
        return Optional.empty();
    }

    default String storageMode() {
        return "host-provided";
    }

    default boolean persistent() {
        return false;
    }
}
