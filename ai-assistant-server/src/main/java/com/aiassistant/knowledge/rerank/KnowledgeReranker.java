package com.aiassistant.knowledge.rerank;

import java.util.List;

/**
 * Optional host-supplied relevance scorer. Candidates are already authorized by the caller;
 * implementations must not fetch additional evidence or replace candidate text.
 *
 * <p>Implementations must return each input ID exactly once with a finite score. Higher scores mean
 * greater relevance; scores need not be probabilities. Callers own sorting, tie breaking,
 * authorization revalidation and canonical evidence construction. A host implementation must
 * cooperate with interruption without clearing the interrupt flag.
 */
public interface KnowledgeReranker {

    /** Stable, non-sensitive provider/model revision fingerprint; never evidence text. */
    String identity();

    /** Scores at most 50 candidates without rewriting their IDs or text. */
    List<Ranking> rerank(String question, List<Candidate> candidates);

    /** An opaque request-local ID and the canonical text authorized by the caller. */
    record Candidate(String id, String text) {}

    /** A score for an unchanged input ID, not provider-authored evidence. */
    record Ranking(String id, double score) {}
}
