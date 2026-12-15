package com.aiassistant.knowledge.embedding;

import java.util.List;

/**
 * Host extension point. Return one vector per input, preserving input order. Never log input text.
 */
public interface EmbeddingProvider {
    Model model();

    List<List<Double>> embed(List<String> inputs);

    /**
     * Revision identifies the embedding space, not the document version. Change it on model
     * upgrades.
     */
    record Model(String provider, String model, String revision, int dimensions) {}
}
