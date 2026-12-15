package com.aiassistant.knowledge.rerank;

import lombok.Getter;
import lombok.Setter;

/** Disabled-by-default, bounded settings for optional host or HTTP reranking. */
@Getter
@Setter
public class RerankingProperties {

    private boolean enabled = false;
    private String endpoint = "";
    private String apiKey = "";
    private String model = "reranker";
    private String modelRevision = "1";
    private int candidateLimit = 40;
    private int maxInputChars = 64_000;
    private int timeoutMs = 10_000;
    private int maxResponseBytes = 65_536;
    private boolean trustedEndpoint = false;
    private int maxConcurrentRequests = 4;

    /** Validates bounds; host-provided implementations do not require an HTTP endpoint. */
    public void validate() {
        require(candidateLimit >= 1 && candidateLimit <= 50, "candidateLimit");
        require(maxInputChars >= 2_000 && maxInputChars <= 1_000_000, "maxInputChars");
        require(timeoutMs >= 100 && timeoutMs <= 120_000, "timeoutMs");
        require(maxResponseBytes >= 1_024 && maxResponseBytes <= 1_048_576, "maxResponseBytes");
        require(maxConcurrentRequests >= 1 && maxConcurrentRequests <= 32, "maxConcurrentRequests");
        require(endpoint != null && endpoint.length() <= 2_048, "endpoint");
        require(model != null && !model.isBlank() && model.length() <= 256, "model");
        require(
                modelRevision != null && !modelRevision.isBlank() && modelRevision.length() <= 128,
                "modelRevision");
        require(apiKey != null && apiKey.length() <= 8_192, "apiKey");
        for (int i = 0; i < apiKey.length(); i++) {
            char value = apiKey.charAt(i);
            require(value >= 0x20 && value <= 0x7e, "apiKey");
        }
    }

    private static void require(boolean valid, String field) {
        if (!valid) {
            throw new IllegalArgumentException("Invalid knowledge reranking " + field);
        }
    }
}
