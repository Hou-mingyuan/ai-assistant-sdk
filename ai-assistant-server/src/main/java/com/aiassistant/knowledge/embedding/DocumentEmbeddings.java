package com.aiassistant.knowledge.embedding;

import java.util.List;

/**
 * Stored atomically inside its owning document, so replacement/deletion removes its old vectors.
 */
public record DocumentEmbeddings(
        String providerKey,
        int dimensions,
        String documentId,
        int documentVersion,
        String contentHash,
        List<ChunkVector> chunks) {
    public DocumentEmbeddings {
        chunks = List.copyOf(chunks);
    }

    public record ChunkVector(String chunkId, String contentHash, List<Double> values) {
        public ChunkVector {
            values = List.copyOf(values);
        }
    }
}
