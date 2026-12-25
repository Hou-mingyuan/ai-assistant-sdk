package com.aiassistant.knowledge;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Immutable per-collection inverted BM25 index. Documents are tokenized only on revision changes.
 */
final class KnowledgeLexicalIndex {
    private final List<Candidate> candidates;
    private final Map<String, List<Integer>> postings;
    private final double averageLength;
    private final long chars;

    KnowledgeLexicalIndex(List<KnowledgeModels.Document> documents, String collection) {
        candidates = new ArrayList<>();
        postings = new HashMap<>();
        long totalLength = 0;
        long totalChars = 0;
        for (var document : documents) {
            if (!document.collection().equals(collection)) continue;
            // Lexical cache budgets count text. Vector arrays belong exclusively to the bounded
            // semantic cache, rather than being retained a second time through document references.
            var source =
                    new KnowledgeModels.Document(
                            document.id(),
                            document.collection(),
                            document.sourceName(),
                            document.version(),
                            document.createdAt(),
                            document.updatedAt(),
                            document.contentHash(),
                            document.extractedChars(),
                            document.chunks(),
                            document.lastIngestionId(),
                            null,
                            document.structure(),
                            document.policy());
            totalChars += KnowledgeSourceStructure.retainedChars(source);
            for (var chunk : document.chunks()) {
                var frequencies = KnowledgeService.frequencies(chunk.text());
                int length =
                        Math.max(
                                1, frequencies.values().stream().mapToInt(Integer::intValue).sum());
                int ordinal = candidates.size();
                candidates.add(
                        new Candidate(
                                source,
                                chunk,
                                frequencies,
                                length,
                                KnowledgeService.canonical(chunk.heading())));
                for (String term : frequencies.keySet())
                    postings.computeIfAbsent(term, ignored -> new ArrayList<>()).add(ordinal);
                totalLength += length;
            }
        }
        averageLength = candidates.isEmpty() ? 1 : (double) totalLength / candidates.size();
        chars = totalChars;
    }

    long chars() {
        return chars;
    }

    /**
     * Build the dense acceptance set from the same exact postings as the lexical path. No second
     * full-text scan, and a candidate from a different version cannot match.
     */
    Predicate<KnowledgeModels.Evidence> exactEvidence(
            String key, Predicate<KnowledgeModels.Document> eligibility) {
        record Reference(String id, int version, String chunkId) {}
        Set<Reference> allowed = new HashSet<>();
        for (int ordinal : postings.getOrDefault(key, List.of())) {
            KnowledgeService.checkContextCancellation();
            var item = candidates.get(ordinal);
            var doc = item.document();
            if (eligibility.test(doc) && KnowledgeDocumentLookup.wholeToken(doc, item.chunk(), key))
                allowed.add(new Reference(doc.id(), doc.version(), item.chunk().id()));
        }
        return e -> allowed.contains(new Reference(e.documentId(), e.version(), e.chunkId()));
    }

    /** Inspect the entire posting before top-k truncation. Even a second mention is ambiguous. */
    Optional<KnowledgeModels.Document> uniqueMention(
            String key, Predicate<KnowledgeModels.Document> eligibility) {
        KnowledgeModels.Document found = null;
        var term = KnowledgeService.canonical(key);
        for (int ordinal : postings.getOrDefault(term, List.of())) {
            var candidate = candidates.get(ordinal);
            var document = candidate.document();
            if (!eligibility.test(document)) continue;
            if (found != null || candidate.frequencies().get(term) != 1) return Optional.empty();
            found = document;
        }
        return Optional.ofNullable(found);
    }

    List<KnowledgeModels.Evidence> search(Set<String> terms, int limit) {
        return search(terms, limit, ignored -> true);
    }

    List<KnowledgeModels.Evidence> search(
            Set<String> terms, int limit, Predicate<KnowledgeModels.Document> eligibility) {
        return search(terms, limit, eligibility, null);
    }

    List<KnowledgeModels.Evidence> search(
            Set<String> terms,
            int limit,
            Predicate<KnowledgeModels.Document> eligibility,
            String requiredKey) {
        return search(terms, limit, eligibility, requiredKey, KnowledgeTravelExpense.ANY);
    }

    List<KnowledgeModels.Evidence> search(
            Set<String> terms,
            int limit,
            Predicate<KnowledgeModels.Document> eligibility,
            String requiredKey,
            KnowledgeTravelExpense expense) {
        java.util.Objects.requireNonNull(eligibility, "Knowledge document eligibility is required");
        if (limit < 0)
            throw new IllegalArgumentException("Knowledge result limit must be non-negative");
        if (limit == 0 || terms.isEmpty()) return List.of();
        Set<Integer> matches = new LinkedHashSet<>();
        List<WeightedTerm> weights = new ArrayList<>();
        for (String term : terms) {
            var posting = postings.get(term);
            if (posting == null) continue;
            // Topical terms still contribute to BM25 within the requested key's posting.
            // Intersecting after top-k could drop the only exact hit in a crowded collection.
            if (requiredKey == null || requiredKey.equals(term)) matches.addAll(posting);
            int df = posting.size();
            weights.add(
                    new WeightedTerm(
                            term, Math.log(1 + (candidates.size() - df + 0.5) / (df + 0.5))));
        }
        // The worst retained match is the only one a later candidate needs to beat.
        var best = new PriorityQueue<>(RANKING.reversed());
        int encounter = 0;
        for (int ordinal : matches) {
            if (requiredKey != null || expense != KnowledgeTravelExpense.ANY) {
                KnowledgeService.checkContextCancellation();
            }
            var candidate = candidates.get(ordinal);
            if (!eligibility.test(candidate.document())) continue;
            if (requiredKey != null
                    && !KnowledgeDocumentLookup.wholeToken(
                            candidate.document(), candidate.chunk(), requiredKey)) continue;
            if (!expense.matches(candidate.chunk().text(), candidate.chunk().heading())) continue;
            double score = 0;
            for (var term : weights) {
                int tf = candidate.frequencies().getOrDefault(term.text(), 0);
                if (tf == 0) continue;
                double idf = term.idf();
                score +=
                        idf
                                * tf
                                * 2.2
                                / (tf + 1.2 * (0.25 + 0.75 * candidate.length() / averageLength));
                if (candidate.heading().contains(term.text())) score += idf * 0.25;
            }
            var match = new RankedMatch(candidate, score, encounter++);
            if (best.size() == limit) {
                if (RANKING.compare(match, best.element()) >= 0) continue;
                best.remove();
            }
            best.add(match);
        }
        return best.stream().sorted(RANKING).map(RankedMatch::evidence).toList();
    }

    private record WeightedTerm(String text, double idf) {}

    private static final Comparator<RankedMatch> RANKING =
            Comparator.comparingDouble(RankedMatch::score)
                    .reversed()
                    .thenComparing(m -> m.candidate().document().id())
                    .thenComparingInt(m -> m.candidate().chunk().charStart())
                    // Preserve the old stable sort for otherwise identical ranking keys.
                    .thenComparingInt(RankedMatch::encounter);

    private record RankedMatch(Candidate candidate, double score, int encounter) {
        KnowledgeModels.Evidence evidence() {
            var document = candidate.document();
            var chunk = candidate.chunk();
            return new KnowledgeModels.Evidence(
                    document.id(),
                    document.sourceName(),
                    document.version(),
                    chunk.id(),
                    chunk.heading(),
                    chunk.charStart(),
                    chunk.charEnd(),
                    chunk.text(),
                    score,
                    KnowledgeSourceStructure.location(document, chunk.charStart(), chunk.charEnd()),
                    document.policy());
        }
    }

    private record Candidate(
            KnowledgeModels.Document document,
            KnowledgeModels.Chunk chunk,
            Map<String, Integer> frequencies,
            int length,
            String heading) {}
}
