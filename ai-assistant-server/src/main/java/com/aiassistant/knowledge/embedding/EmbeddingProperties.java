package com.aiassistant.knowledge.embedding;

import lombok.Getter;
import lombok.Setter;

/**
 * Optional, server-owned embedding connection and resource bounds. Never accepted from requests.
 */
@Getter
@Setter
public class EmbeddingProperties {
    private boolean enabled;
    private String endpoint = "";
    private String apiKey = "";
    private String model = "text-embedding-3-small";
    private String modelRevision = "1";

    /** Literal prefixes required by asymmetric retrieval models. Spaces are significant. */
    private String queryPrefix = "";

    private String documentPrefix = "";
    private int dimensions = 1536;
    private int batchSize = 16;
    private int timeoutMs = 10_000;
    private int maxBatchChars = 64_000;
    private int maxResponseBytes = 8_388_608;
    private boolean trustedEndpoint;
    private int maxCachedVectorValues = 2_000_000;
    private int maxDocumentVectorValues = 1_048_576;

    public void validate() {
        if (dimensions < 1
                || dimensions > 4096
                || batchSize < 1
                || batchSize > 128
                || timeoutMs < 100
                || timeoutMs > 120_000
                || maxBatchChars < 512
                || maxBatchChars > 1_000_000
                || maxResponseBytes < 1024
                || maxResponseBytes > 33_554_432
                || maxCachedVectorValues < 1024
                || maxCachedVectorValues > 16_000_000
                || maxDocumentVectorValues < 1
                || maxDocumentVectorValues > 4_194_304
                || model == null
                || model.isBlank()
                || model.length() > 256
                || modelRevision == null
                || modelRevision.isBlank()
                || modelRevision.length() > 128
                || !validPrefix(queryPrefix)
                || !validPrefix(documentPrefix)
                || apiKey == null
                || apiKey.length() > 8192
                || apiKey.contains("\r")
                || apiKey.contains("\n")
                || endpoint == null
                || endpoint.length() > 2048) {
            throw new IllegalArgumentException("Invalid knowledge embedding configuration");
        }
    }

    private static boolean validPrefix(String prefix) {
        return prefix != null
                && prefix.length() <= 128
                && prefix.codePoints()
                        .noneMatch(
                                ch ->
                                        Character.isISOControl(ch)
                                                || Character.getType(ch) == Character.SURROGATE);
    }
}
