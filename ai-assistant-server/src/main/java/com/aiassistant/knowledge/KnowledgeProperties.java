package com.aiassistant.knowledge;

import com.aiassistant.knowledge.embedding.EmbeddingProperties;
import com.aiassistant.knowledge.grounding.GroundingProperties;
import com.aiassistant.knowledge.rerank.RerankingProperties;
import java.nio.file.Path;
import java.time.ZoneId;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Limits for the opt-in, single-node persistent lexical knowledge base. */
@Getter
@Setter
@ConfigurationProperties("ai-assistant.knowledge")
public class KnowledgeProperties {
    /** Server-owned choice for hybrid answer candidates. Raw search always uses rank fusion. */
    public enum AnswerFusion {
        RANK,
        RELATIVE_SCORE
    }

    private boolean enabled;

    /** Private evidence stays on the host's configured route unless explicitly opted in. */
    private boolean allowClientUpstream;

    private String directory =
            Path.of(System.getProperty("user.home"), ".ai-assistant", "knowledge").toString();
    private int maxDocumentsPerScope = 32;
    private int maxDocumentChars = 100_000;
    private int maxChunksPerDocument = 256;
    private int chunkChars = 900;
    private int chunkOverlapChars = 120;
    private boolean structuralChunkingEnabled = true;
    private boolean contextExpansionEnabled = true;
    private boolean incrementalEmbeddingEnabled = true;
    private long maxUploadBytes = 5 * 1024 * 1024;
    private long maxStoreBytes = 256 * 1024 * 1024;
    private int maxStoredDocuments = 10_000;
    private int maxSearchResults = 12;
    private int answerMaxContextChars = 16_000;
    private int answerMaxChars = 24_000;
    private int ingestionWorkers = 2;
    private int ingestionQueueCapacity = 8;
    private int maxRetainedJobs = 1000;
    private int maxCachedIndexes = 16;
    private long maxCachedIndexChars = 4_000_000;
    private String retrievalMode = "auto";
    private AnswerFusion answerFusion = AnswerFusion.RANK;
    private String businessTimezone = "UTC";
    private EmbeddingProperties embedding = new EmbeddingProperties();
    private RerankingProperties reranking = new RerankingProperties();
    private GroundingProperties grounding = new GroundingProperties();

    public void validate() {
        if (directory == null
                || directory.isBlank()
                || maxDocumentsPerScope < 1
                || maxDocumentsPerScope > 256
                || maxDocumentChars < 100
                || maxDocumentChars > 1_000_000
                || maxChunksPerDocument < 1
                || maxChunksPerDocument > 4096
                || chunkChars < 100
                || chunkChars > 8000
                || chunkOverlapChars < 0
                || chunkOverlapChars >= chunkChars / 2
                || maxUploadBytes < 1
                || maxUploadBytes > 10 * 1024 * 1024
                || maxStoreBytes < 1
                || maxStoreBytes > 10L * 1024 * 1024 * 1024
                || maxStoredDocuments < 1
                || maxStoredDocuments > 100_000
                || maxSearchResults < 1
                || maxSearchResults > 50
                || answerMaxContextChars < 2000
                || answerMaxContextChars > 64_000
                || answerMaxChars < 100
                || answerMaxChars > 100_000
                || ingestionWorkers < 1
                || ingestionWorkers > 8
                || ingestionQueueCapacity < 1
                || ingestionQueueCapacity > 128
                || maxRetainedJobs < 1
                || maxRetainedJobs > 10_000
                || maxRetainedJobs < ingestionWorkers + ingestionQueueCapacity
                || maxCachedIndexes < 1
                || maxCachedIndexes > 256
                || maxCachedIndexChars < 1000
                || maxCachedIndexChars > 64_000_000
                || retrievalMode == null
                || answerFusion == null
                || !java.util.Set.of("auto", "lexical", "hybrid").contains(retrievalMode)
                || businessTimezone == null
                || !ZoneId.getAvailableZoneIds().contains(businessTimezone)
                || embedding == null
                || reranking == null
                || grounding == null) {
            throw new IllegalArgumentException("Invalid knowledge-base resource limits");
        }
        embedding.validate();
        reranking.validate();
        grounding.validate();
    }
}
