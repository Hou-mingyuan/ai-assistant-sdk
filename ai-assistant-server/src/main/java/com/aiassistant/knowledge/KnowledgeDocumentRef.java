package com.aiassistant.knowledge;

/** An explicit, version-pinned document choice. Identity and access still come from the host. */
public record KnowledgeDocumentRef(String id, int version) {
    public KnowledgeDocumentRef {
        if (id == null || !id.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}") || version < 1)
            throw new IllegalArgumentException("Invalid knowledge document reference");
    }

    public boolean matches(KnowledgeModels.Document document) {
        return id.equals(document.id()) && version == document.version();
    }

    public boolean matches(KnowledgeModels.Evidence evidence) {
        return id.equals(evidence.documentId()) && version == evidence.version();
    }

    @Override
    public String toString() {
        return "KnowledgeDocumentRef[redacted]";
    }
}
