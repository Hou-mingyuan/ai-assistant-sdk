package com.aiassistant.knowledge;

import com.aiassistant.knowledge.rerank.KnowledgeReranker;
import com.aiassistant.observability.ExecutionProgress;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Applies one strict, bounded ranking without retaining source data between calls. */
public final class KnowledgeReranking {
    private static final int MAX_CANDIDATES = 50;
    private static final int MAX_IDENTITY_CHARS = 512;
    private static final int MAX_LIMITATIONS = 64;
    private static final int MAX_LIMITATION_CHARS = 2048;
    private static final int REQUEST_PUNCTUATION_CHARS =
            "{\"question\":".length() + ",\"candidates\":[]}".length();
    private static final int CANDIDATE_PUNCTUATION_CHARS =
            "{\"id\":".length() + ",\"text\":".length() + "}".length();
    private static final String APPLIED =
            "A configured reranking model reordered the supplied authorized candidates; this does not verify claim support or answer correctness";
    private static final String ORIGINAL_SCORES =
            "Evidence.score retains its original lexical or reciprocal-rank-fusion meaning; transient reranking scores are not returned";
    private static final String DISABLED =
            "No reranking provider is configured; original retrieval order and evidence scores were retained within the final source bound";
    private static final String NO_CANDIDATES =
            "No reranking was applied because there were no retrieved candidates";
    private static final String ZERO_LIMIT =
            "No reranking was applied because the final source limit is zero";
    private static final String CANDIDATE_BOUND =
            "Candidate selection considered at most the first 50 retrieved entries";
    private static final String INPUT_BOUND =
            "Some complete candidates were omitted to satisfy the logical JSON reranking input character budget; no candidate text was truncated";
    private static final String OUTPUT_BOUND =
            "Only the requested final number of sources was retained; remaining candidates were omitted";
    private static final String DUPLICATES =
            "Identical repeated occurrences of the same document version and child were collapsed to one candidate";
    private static final String OMITTED_LIMITATIONS =
            "Additional reranking limitations were omitted or shortened to bound the response";

    private KnowledgeReranking() {}

    /**
     * The input budget counts UTF-16 characters in the logical JSON request {@code
     * {"question":...,"candidates":[{"id":...,"text":...}]}} including escaping. It does not
     * replace a provider's own complete wire-envelope or byte limits. The provider receives only
     * opaque call-local IDs and complete source texts, never Evidence objects or their metadata.
     * Callers must recheck authorization and source revisions before publishing the returned
     * evidence.
     */
    public static KnowledgeModels.SearchResult rerank(
            KnowledgeReranker provider,
            KnowledgeModels.SearchResult candidates,
            int finalLimit,
            int maxInputChars) {
        return rerank(provider, candidates, finalLimit, maxInputChars, () -> {});
    }

    /**
     * The trusted hook runs immediately before source text is supplied to the provider, outside
     * provider-error sanitization. Its authorization, revision and cancellation failures propagate
     * unchanged. The hook is not called on bypass paths. When an observer is attached, it is
     * repeated after the STARTED notification, since that external callback may revoke sources.
     */
    public static KnowledgeModels.SearchResult rerank(
            KnowledgeReranker provider,
            KnowledgeModels.SearchResult candidates,
            int finalLimit,
            int maxInputChars,
            Runnable beforeCall) {
        checkCancelled();
        Objects.requireNonNull(candidates, "Knowledge candidates are required");
        Objects.requireNonNull(beforeCall, "Trusted reranking hook is required");
        if (maxInputChars < 0) {
            throw new IllegalArgumentException("Reranking input budget must not be negative");
        }
        int limit = Math.min(MAX_CANDIDATES, Math.max(0, finalLimit));
        int inspected = Math.min(MAX_CANDIDATES, candidates.evidence().size());
        Set<String> notes = new LinkedHashSet<>();
        if (inspected < candidates.evidence().size()) {
            notes.add(CANDIDATE_BOUND);
        }
        Map<ChildIdentity, KnowledgeModels.Evidence> unique = new LinkedHashMap<>();
        for (int index = 0; index < inspected; index++) {
            checkCancelled();
            var evidence = candidates.evidence().get(index);
            var identity =
                    new ChildIdentity(
                            evidence.documentId(), evidence.version(), evidence.chunkId());
            var previous = unique.putIfAbsent(identity, evidence);
            if (previous == null) {
                continue;
            }
            if (!previous.equals(evidence)) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_GATEWAY,
                        "Knowledge reranking candidates contain conflicting child identities");
            }
            notes.add(DUPLICATES);
        }
        var bounded = List.copyOf(unique.values());
        if (provider == null) {
            notes.add(DISABLED);
            int retained = Math.min(limit, bounded.size());
            if (retained < bounded.size()) {
                notes.add(OUTPUT_BOUND);
            }
            return result(candidates, bounded.subList(0, retained), notes);
        }
        if (limit == 0 || inspected == 0) {
            notes.add(limit == 0 ? ZERO_LIMIT : NO_CANDIDATES);
            if (limit == 0 && inspected > 0) {
                notes.add(OUTPUT_BOUND);
            }
            return result(candidates, List.of(), notes);
        }
        String question = candidates.query();
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("A reranking question is required");
        }
        long used = REQUEST_PUNCTUATION_CHARS + jsonStringChars(question);
        String requestPrefix = UUID.randomUUID() + "-";
        List<KnowledgeModels.Evidence> originals = new ArrayList<>();
        List<KnowledgeReranker.Candidate> input = new ArrayList<>();
        for (int index = 0; index < bounded.size(); index++) {
            checkCancelled();
            var evidence = bounded.get(index);
            String text = evidence.text();
            if (text == null) {
                throw new IllegalArgumentException("Reranking candidates require source text");
            }
            String id = requestPrefix + "r" + (input.size() + 1);
            long punctuation =
                    CANDIDATE_PUNCTUATION_CHARS + jsonStringChars(id) + (input.isEmpty() ? 0 : 1);
            // JSON string encoding is never shorter than the original text. Reject large inputs
            // before scanning or allocating a serialized representation of their source body.
            if (used + punctuation + text.length() + 2L > maxInputChars) {
                notes.add(INPUT_BOUND);
                continue;
            }
            long required = punctuation + jsonStringChars(text);
            if (used + required > maxInputChars) {
                notes.add(INPUT_BOUND);
                continue;
            }
            used += required;
            originals.add(evidence);
            input.add(new KnowledgeReranker.Candidate(id, text));
        }
        checkCancelled();
        if (input.isEmpty()) {
            throw new ResponseStatusException(
                    HttpStatus.PAYLOAD_TOO_LARGE,
                    "No complete knowledge candidate fits the reranking input budget");
        }
        String identity;
        try {
            identity = identity(provider);
        } catch (Exception failure) {
            throw propagate(failure);
        }
        checkCancelled();
        beforeCall.run();
        checkCancelled();
        var supplied = List.copyOf(input);
        boolean observed = ExecutionProgress.capture() != null;
        KnowledgeModels.SearchResult reranked;
        try (var phase = ExecutionProgress.phase(ExecutionProgress.Stage.RERANKING)) {
            // A cancelling observer must not start a provider request. Recheck sources too, while
            // keeping trusted failures outside the provider-error sanitizer and all store locks.
            checkCancelled();
            if (observed) {
                beforeCall.run();
            }
            checkCancelled();
            List<Ranked> ranked;
            try {
                var response = provider.rerank(question, supplied);
                checkCancelled();
                if (response == null || response.size() != supplied.size()) {
                    throw invalid();
                }
                Map<String, Integer> positions = new HashMap<>();
                for (int index = 0; index < supplied.size(); index++) {
                    positions.put(supplied.get(index).id(), index);
                }
                Map<String, Double> scores = new HashMap<>();
                // Read at most the expected entry count, even for a custom List implementation.
                for (int index = 0; index < supplied.size(); index++) {
                    checkCancelled();
                    var row = response.get(index);
                    if (row == null
                            || row.id() == null
                            || !positions.containsKey(row.id())
                            || !Double.isFinite(row.score())
                            || scores.putIfAbsent(row.id(), row.score() == 0 ? 0d : row.score())
                                    != null) {
                        throw invalid();
                    }
                }
                checkCancelled();
                if (!identity.equals(identity(provider))) {
                    throw invalid();
                }
                checkCancelled();
                ranked = new ArrayList<>();
                for (int index = 0; index < supplied.size(); index++) {
                    ranked.add(
                            new Ranked(
                                    originals.get(index),
                                    index,
                                    scores.get(supplied.get(index).id())));
                }
                ranked.sort(
                        Comparator.comparingDouble(Ranked::score)
                                .reversed()
                                .thenComparingInt(Ranked::ordinal));
                checkCancelled();
            } catch (Exception failure) {
                throw propagate(failure);
            }
            notes.add(APPLIED);
            notes.add(ORIGINAL_SCORES);
            if (ranked.size() > limit) {
                notes.add(OUTPUT_BOUND);
            }
            List<KnowledgeModels.Evidence> evidence =
                    ranked.stream().limit(limit).map(Ranked::evidence).toList();
            checkCancelled();
            reranked = result(candidates, evidence, notes);
        }
        checkCancelled();
        return reranked;
    }

    private static String identity(KnowledgeReranker provider) {
        checkCancelled();
        String identity = provider.identity();
        checkCancelled();
        if (identity == null
                || identity.isBlank()
                || identity.length() > MAX_IDENTITY_CHARS
                || identity.chars().anyMatch(Character::isISOControl)
                || identity.indexOf('\u2028') >= 0
                || identity.indexOf('\u2029') >= 0) {
            throw invalid();
        }
        return identity;
    }

    /** Exact default JSON-string size without making a second copy of candidate source text. */
    private static long jsonStringChars(String value) {
        long chars = 2;
        for (int index = 0; index < value.length(); index++) {
            if ((index & 255) == 0) {
                checkCancelled();
            }
            char unit = value.charAt(index);
            chars +=
                    switch (unit) {
                        case '"', '\\', '\b', '\f', '\n', '\r', '\t' -> 2;
                        default -> unit < 0x20 ? 6 : 1;
                    };
        }
        return chars;
    }

    private static RuntimeException propagate(Exception failure) {
        Set<Throwable> visited = new HashSet<>();
        Throwable cause = failure;
        for (int depth = 0; cause != null && depth < 32 && visited.add(cause); depth++) {
            if (cause instanceof CancellationException cancellation) {
                return cancellation;
            }
            if (cause instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                return new CancellationException("Knowledge reranking interrupted");
            }
            cause = cause.getCause();
        }
        checkCancelled();
        return new ResponseStatusException(
                HttpStatus.BAD_GATEWAY,
                "Knowledge reranking provider failed or returned an invalid ranking");
    }

    private static void checkCancelled() {
        if (Thread.currentThread().isInterrupted()) {
            throw new CancellationException("Knowledge reranking cancelled");
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid knowledge ranking");
    }

    private static KnowledgeModels.SearchResult result(
            KnowledgeModels.SearchResult source,
            List<KnowledgeModels.Evidence> evidence,
            Set<String> notes) {
        checkCancelled();
        Set<String> limitations = new LinkedHashSet<>(notes);
        boolean omitted = false;
        for (String limitation : source.limitations()) {
            if (limitations.contains(limitation)) {
                continue;
            }
            if (limitations.size() >= MAX_LIMITATIONS - 1) {
                omitted = true;
                continue;
            }
            String bounded = limitation;
            if (bounded.length() > MAX_LIMITATION_CHARS) {
                int end = MAX_LIMITATION_CHARS - 1;
                if (Character.isHighSurrogate(bounded.charAt(end - 1))) {
                    end--;
                }
                bounded = bounded.substring(0, end) + "…";
                omitted = true;
            }
            limitations.add(bounded);
        }
        if (omitted) {
            limitations.add(OMITTED_LIMITATIONS);
        }
        checkCancelled();
        return new KnowledgeModels.SearchResult(
                source.retrievalMode(), source.query(), evidence, List.copyOf(limitations));
    }

    private record Ranked(KnowledgeModels.Evidence evidence, int ordinal, double score) {}

    private record ChildIdentity(String documentId, int version, String chunkId) {}
}
