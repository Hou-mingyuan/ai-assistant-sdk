package com.aiassistant.knowledge;

import com.aiassistant.knowledge.embedding.DocumentEmbeddings;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/** Immutable stored records and source evidence; offsets refer to normalized extracted text. */
public final class KnowledgeModels {
    private KnowledgeModels() {}

    public record Scope(String tenantId, String userId) {
        public Scope {
            if (!validId(tenantId) || !validId(userId)) {
                throw new IllegalArgumentException("A trusted tenant and user are required");
            }
        }

        // Reject unpaired surrogates before a UTF-8 store can replace them with a shared key.
        // Well-formed pairs form a single supplementary code point and are allowed.
        private static boolean validId(String value) {
            return value != null
                    && !value.isBlank()
                    && value.length() <= 256
                    && value.codePoints()
                            .noneMatch(
                                    c ->
                                            c >= Character.MIN_SURROGATE
                                                    && c <= Character.MAX_SURROGATE);
        }
    }

    public record Chunk(
            String id, int ordinal, String heading, int charStart, int charEnd, String text) {}

    public record Document(
            String id,
            String collection,
            String sourceName,
            int version,
            String createdAt,
            String updatedAt,
            String contentHash,
            int extractedChars,
            List<Chunk> chunks,
            String lastIngestionId,
            DocumentEmbeddings embeddings,
            @JsonInclude(JsonInclude.Include.NON_NULL) KnowledgeSourceStructure structure,
            @JsonInclude(JsonInclude.Include.NON_NULL) KnowledgePolicy policy) {
        public Document {
            chunks = List.copyOf(chunks);
        }

        public Document(
                String id,
                String collection,
                String sourceName,
                int version,
                String createdAt,
                String updatedAt,
                String contentHash,
                int extractedChars,
                List<Chunk> chunks,
                String lastIngestionId,
                DocumentEmbeddings embeddings,
                KnowledgeSourceStructure structure) {
            this(
                    id,
                    collection,
                    sourceName,
                    version,
                    createdAt,
                    updatedAt,
                    contentHash,
                    extractedChars,
                    chunks,
                    lastIngestionId,
                    embeddings,
                    structure,
                    null);
        }

        public Document(
                String id,
                String collection,
                String sourceName,
                int version,
                String createdAt,
                String updatedAt,
                String contentHash,
                int extractedChars,
                List<Chunk> chunks,
                String lastIngestionId,
                DocumentEmbeddings embeddings) {
            this(
                    id,
                    collection,
                    sourceName,
                    version,
                    createdAt,
                    updatedAt,
                    contentHash,
                    extractedChars,
                    chunks,
                    lastIngestionId,
                    embeddings,
                    null);
        }

        public Document(
                String id,
                String collection,
                String sourceName,
                int version,
                String createdAt,
                String updatedAt,
                String contentHash,
                int extractedChars,
                List<Chunk> chunks,
                String lastIngestionId) {
            this(
                    id,
                    collection,
                    sourceName,
                    version,
                    createdAt,
                    updatedAt,
                    contentHash,
                    extractedChars,
                    chunks,
                    lastIngestionId,
                    null);
        }

        public Document(
                String id,
                String collection,
                String sourceName,
                int version,
                String createdAt,
                String updatedAt,
                String contentHash,
                int extractedChars,
                List<Chunk> chunks) {
            this(
                    id,
                    collection,
                    sourceName,
                    version,
                    createdAt,
                    updatedAt,
                    contentHash,
                    extractedChars,
                    chunks,
                    null);
        }

        public DocumentSummary summary() {
            return new DocumentSummary(
                    id,
                    collection,
                    sourceName,
                    version,
                    createdAt,
                    updatedAt,
                    extractedChars,
                    chunks.size(),
                    policy);
        }
    }

    public record DocumentSummary(
            String id,
            String collection,
            String sourceName,
            int version,
            String createdAt,
            String updatedAt,
            int extractedChars,
            int chunkCount,
            @JsonInclude(JsonInclude.Include.NON_NULL) KnowledgePolicy policy) {
        public DocumentSummary(
                String id,
                String collection,
                String sourceName,
                int version,
                String createdAt,
                String updatedAt,
                int extractedChars,
                int chunkCount) {
            this(
                    id,
                    collection,
                    sourceName,
                    version,
                    createdAt,
                    updatedAt,
                    extractedChars,
                    chunkCount,
                    null);
        }
    }

    public enum IngestionState {
        queued,
        parsing,
        indexing,
        succeeded,
        failed,
        cancelled;

        public boolean terminal() {
            return this == succeeded || this == failed || this == cancelled;
        }
    }

    public record IngestionJob(
            String id,
            String collection,
            String sourceName,
            String replaceId,
            IngestionState state,
            String createdAt,
            String updatedAt,
            DocumentSummary document,
            String failureCode) {}

    public record Evidence(
            String documentId,
            String sourceName,
            int version,
            String chunkId,
            String heading,
            int charStart,
            int charEnd,
            String text,
            double score,
            @JsonInclude(JsonInclude.Include.NON_NULL) KnowledgeSourceStructure.Location location,
            @JsonInclude(JsonInclude.Include.NON_NULL) KnowledgePolicy policy) {
        public Evidence(
                String documentId,
                String sourceName,
                int version,
                String chunkId,
                String heading,
                int charStart,
                int charEnd,
                String text,
                double score,
                KnowledgeSourceStructure.Location location) {
            this(
                    documentId,
                    sourceName,
                    version,
                    chunkId,
                    heading,
                    charStart,
                    charEnd,
                    text,
                    score,
                    location,
                    null);
        }

        public Evidence(
                String documentId,
                String sourceName,
                int version,
                String chunkId,
                String heading,
                int charStart,
                int charEnd,
                String text,
                double score) {
            this(
                    documentId,
                    sourceName,
                    version,
                    chunkId,
                    heading,
                    charStart,
                    charEnd,
                    text,
                    score,
                    null);
        }
    }

    public record SearchResult(
            String retrievalMode, String query, List<Evidence> evidence, List<String> limitations) {
        public SearchResult {
            evidence = List.copyOf(evidence);
            limitations = List.copyOf(limitations);
        }
    }

    public record Capabilities(
            String retrievalMode,
            String storageMode,
            boolean vectorSearch,
            boolean reranking,
            boolean persistent,
            boolean privatePerUser,
            int maxDocumentChars,
            int maxDocumentsPerScope,
            List<String> limitations) {}

    /** Exact quote coordinates in normalized source text, or in the preserved database table. */
    public record ClaimCitation(
            String source, String quote, int quoteCharStart, int quoteCharEnd) {}

    /**
     * One displayed claim and its server-validated exact quotes; semantic review remains fallible.
     */
    public record Claim(String id, String text, List<ClaimCitation> citations) {
        public Claim {
            citations = List.copyOf(citations);
        }
    }

    /** User-editable text and calendar selection. Contains no document text or identity. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AnswerRefinement(
            String query,
            String asOf,
            String basis,
            Integer effectiveYear,
            Integer sourceListStart) {}

    /** Grounding status reports the check performed, not a guarantee of answer correctness. */
    public record AnswerResult(
            String answer,
            List<Evidence> evidence,
            String retrievalMode,
            String groundingStatus,
            boolean modelCalled,
            List<String> limitations,
            @JsonInclude(JsonInclude.Include.NON_NULL) List<Claim> claims,
            @JsonInclude(JsonInclude.Include.NON_NULL) AnswerRefinement refinement) {
        public AnswerResult {
            evidence = List.copyOf(evidence);
            limitations = List.copyOf(limitations);
            claims = claims == null ? null : List.copyOf(claims);
        }

        public AnswerResult(
                String answer,
                List<Evidence> evidence,
                String retrievalMode,
                String groundingStatus,
                boolean modelCalled,
                List<String> limitations,
                List<Claim> claims) {
            this(
                    answer,
                    evidence,
                    retrievalMode,
                    groundingStatus,
                    modelCalled,
                    limitations,
                    claims,
                    null);
        }

        AnswerResult withRefinement(KnowledgeDateResolver.Resolution resolution) {
            // Never locate the appendix by searching arbitrary model text for a source label.
            Integer suffix = null;
            if (!evidence.isEmpty()) {
                String list = KnowledgeSourceFormatter.sourceList(evidence);
                if (answer.endsWith(list)) suffix = answer.length() - list.length();
            }
            var next =
                    new AnswerRefinement(
                            resolution.query(),
                            resolution.asOf(),
                            resolution.basis(),
                            resolution.effectiveYear(),
                            suffix);
            return new AnswerResult(
                    answer,
                    evidence,
                    retrievalMode,
                    groundingStatus,
                    modelCalled,
                    limitations,
                    claims,
                    next);
        }

        public AnswerResult(
                String answer,
                List<Evidence> evidence,
                String retrievalMode,
                String groundingStatus,
                boolean modelCalled,
                List<String> limitations) {
            this(answer, evidence, retrievalMode, groundingStatus, modelCalled, limitations, null);
        }
    }
}
