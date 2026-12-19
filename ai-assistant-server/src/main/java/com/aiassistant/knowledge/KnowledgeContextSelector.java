package com.aiassistant.knowledge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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

/**
 * Bounded selection of exact stored children. Answer selection also binds model-time validation.
 */
public final class KnowledgeContextSelector {
    private static final int MAX_SOURCES = 50;
    private static final int MAX_LIMITATIONS = 64;
    private static final int MAX_LIMITATION_CHARS = 2048;
    private static final String ATOMIC_ONLY =
            "Legacy or unsupported chunking profiles retain atomic retrieval evidence; parent and neighbor expansion is unavailable";
    private static final String PLAN_MISMATCH =
            "Stored children do not match the declared chunking plan; only atomic retrieval evidence was retained";
    private static final String SOURCE_LIMIT =
            "Context selection reached its source bound; some retrieved or neighboring evidence was omitted";
    private static final String PARTIAL_PARENT =
            "Parent context is incomplete under the source or neighbor bounds; listed child evidence must not be presented as the complete parent";
    private static final String CONTEXT_LIMIT =
            "Some evidence was omitted to satisfy the serialized JSON context budget; the listed context may be incomplete";
    private static final String OMITTED_LIMITATIONS =
            "Additional context limitations were omitted or shortened to bound the response";

    private KnowledgeContextSelector() {}

    /**
     * Interleave each ranked anchor with at most one nearby child before visiting the next anchor.
     * Subsequent passes add one context child per anchor. Expanded children are never concatenated,
     * re-scored as search hits, or taken from a different structural boundary.
     */
    public static KnowledgeModels.SearchResult expand(
            KnowledgeModels.SearchResult anchors,
            List<KnowledgeModels.Document> currentDocuments,
            int finalLimit) {
        Objects.requireNonNull(anchors, "Anchors are required");
        Objects.requireNonNull(currentDocuments, "Current documents are required");
        int limit = boundedLimit(finalLimit);
        Set<String> notes = new LinkedHashSet<>();
        Map<EvidenceKey, KnowledgeModels.Evidence> ranked = new LinkedHashMap<>();
        int inspected = Math.min(MAX_SOURCES, anchors.evidence().size());
        for (int index = 0; index < inspected; index++) {
            var evidence = anchors.evidence().get(index);
            ranked.putIfAbsent(EvidenceKey.of(evidence), evidence);
        }
        if (inspected < anchors.evidence().size()) notes.add(SOURCE_LIMIT);
        if (limit == 0 || ranked.isEmpty()) {
            if (!ranked.isEmpty()) notes.add(SOURCE_LIMIT);
            return result(anchors, List.of(), notes);
        }
        Map<String, KnowledgeModels.Document> documents = new HashMap<>();
        Set<String> wanted = new HashSet<>();
        for (var evidence : ranked.values()) wanted.add(evidence.documentId());
        for (var document : currentDocuments) {
            if (!wanted.contains(document.id())) continue;
            var prior = documents.putIfAbsent(document.id(), document);
            if (prior != null && !prior.equals(document)) throw invalidAnchor();
        }
        Map<String, DocumentPlan> plans = new HashMap<>();
        List<AnchorContext> contexts = new ArrayList<>();
        for (var anchor : ranked.values()) {
            var document = documents.get(anchor.documentId());
            requireCurrentAnchor(document, anchor);
            var plan = plans.get(document.id());
            if (plan == null) {
                plan = documentPlan(document, notes);
                plans.put(document.id(), plan);
            }
            contexts.add(new AnchorContext(anchor, nearby(plan, anchor), plan));
        }
        List<KnowledgeModels.Evidence> selected = new ArrayList<>();
        Set<EvidenceKey> emitted = new HashSet<>();
        for (var context : contexts) {
            if (selected.size() == limit) break;
            emit(context.anchor, selected, emitted);
            if (selected.size() < limit) emitNext(context, ranked.keySet(), selected, emitted);
        }
        boolean advanced = true;
        while (selected.size() < limit && advanced) {
            advanced = false;
            for (var context : contexts) {
                if (selected.size() == limit) break;
                advanced |= emitNext(context, ranked.keySet(), selected, emitted);
            }
        }
        if (ranked.keySet().stream().anyMatch(key -> !emitted.contains(key)))
            notes.add(SOURCE_LIMIT);
        for (var context : contexts) {
            if (context.remaining.stream()
                    .anyMatch(chunk -> !emitted.contains(key(context.plan.document, chunk))))
                notes.add(SOURCE_LIMIT);
        }
        for (var plan : plans.values()) {
            for (var parent : plan.parents) {
                boolean touched = false;
                boolean complete = true;
                for (String childId : parent.childIds()) {
                    boolean present =
                            emitted.contains(
                                    new EvidenceKey(
                                            plan.document.id(), plan.document.version(), childId));
                    touched |= present;
                    complete &= present;
                }
                if (touched && !complete) notes.add(PARTIAL_PARENT);
            }
        }
        return result(anchors, selected, notes);
    }

    /** Admit all sections of a short document together, or retain only the original hit. */
    public static AnswerSelection selectForAnswer(
            KnowledgeService knowledge,
            KnowledgeModels.Scope scope,
            String collection,
            KnowledgeApplicability applicability,
            ObjectMapper mapper,
            ObjectNode context,
            KnowledgeModels.SearchResult search,
            int finalLimit,
            int maxContextChars) {
        var lookup = questionLookup(search);
        var document =
                finalLimit <= 0 || KnowledgeDocumentLookup.lookupKey(lookup) == null
                        ? java.util.Optional.<KnowledgeService.DocumentMatch>empty()
                        : knowledge.documentContext(scope, collection, lookup, applicability);
        var selected =
                document.isEmpty()
                        ? select(mapper, context, search, finalLimit, maxContextChars)
                        : selectDocument(
                                mapper,
                                context,
                                search,
                                document.get().group(),
                                knowledge.answerSourceLimit(finalLimit),
                                maxContextChars);
        return new AnswerSelection(
                selected,
                () -> {
                    knowledge.validateApplicableEvidence(
                            scope, collection, selected.evidence(), applicability);
                    if (document.isPresent() && selected.evidence().size() > 1)
                        document.get().checkRevision().run();
                });
    }

    // Use only the exact key for the bounded document lookup. Preserve the original
    // question for the reranker and the model, as well as all actual retrieval scores.
    private static KnowledgeModels.SearchResult questionLookup(
            KnowledgeModels.SearchResult search) {
        String query = search.query();
        if (KnowledgeDocumentLookup.questionKey(query) != null) return search;
        if (query == null
                || query.length() < 2
                || query.length() > 129
                || !(query.endsWith("?") || query.endsWith("？"))) return search;
        String key = query.substring(0, query.length() - 1);
        if (!key.equals(key.strip())) return search;
        return new KnowledgeModels.SearchResult(
                search.retrievalMode(), key, search.evidence(), search.limitations());
    }

    public record AnswerSelection(Selection selection, Runnable validation) {
        public List<KnowledgeModels.Evidence> evidence() {
            return selection.evidence();
        }

        public List<String> limitations() {
            return selection.limitations();
        }
    }

    private static Selection selectDocument(
            ObjectMapper mapper,
            ObjectNode context,
            KnowledgeModels.SearchResult search,
            KnowledgeModels.SearchResult group,
            int limit,
            int maxContextChars) {
        if (group.evidence().size() <= limit) {
            var trial = context.deepCopy();
            var full = select(mapper, trial, group, limit, maxContextChars);
            if (full.evidence().size() == group.evidence().size()) {
                context.set("sources", trial.get("sources"));
                return full;
            }
        }
        var anchor = select(mapper, context, search, limit, maxContextChars);
        return new Selection(
                anchor.evidence(),
                limitations(
                        anchor.limitations(),
                        Set.of(
                                "Full document context exceeds the source or JSON budget; only the original hit was considered")));
    }

    /**
     * Add only complete model-source objects that fit the actual serialized JSON character budget.
     * The question/database fields are retained verbatim. The caller handles an empty selection.
     */
    public static Selection select(
            ObjectMapper mapper,
            ObjectNode context,
            KnowledgeModels.SearchResult expanded,
            int finalLimit,
            int maxContextChars) {
        Objects.requireNonNull(mapper, "Object mapper is required");
        Objects.requireNonNull(context, "Context is required");
        Objects.requireNonNull(expanded, "Expanded evidence is required");
        if (context.has("sources"))
            throw new IllegalArgumentException("Context must not already contain sources");
        if (maxContextChars < 0)
            throw new IllegalArgumentException("Context character budget must not be negative");
        int limit = boundedLimit(finalLimit);
        var sources = context.putArray("sources");
        List<KnowledgeModels.Evidence> selected = new ArrayList<>();
        Set<EvidenceKey> emitted = new HashSet<>();
        Set<String> notes = new LinkedHashSet<>();
        int inspected = Math.min(MAX_SOURCES, expanded.evidence().size());
        for (int index = 0; index < inspected; index++) {
            var evidence = expanded.evidence().get(index);
            var identity = EvidenceKey.of(evidence);
            if (emitted.contains(identity)) continue;
            if (selected.size() == limit) {
                notes.add(SOURCE_LIMIT);
                break;
            }
            sources.add(
                    KnowledgeSourceFormatter.modelSource(mapper, evidence, selected.size() + 1));
            if (context.toString().length() > maxContextChars) {
                sources.remove(sources.size() - 1);
                notes.add(CONTEXT_LIMIT);
                continue;
            }
            selected.add(evidence);
            emitted.add(identity);
        }
        if (inspected < expanded.evidence().size()) notes.add(SOURCE_LIMIT);
        if (context.toString().length() > maxContextChars) notes.add(CONTEXT_LIMIT);
        return new Selection(selected, limitations(expanded.limitations(), notes));
    }

    public record Selection(List<KnowledgeModels.Evidence> evidence, List<String> limitations) {
        public Selection {
            evidence = List.copyOf(evidence);
            limitations = List.copyOf(limitations);
        }
    }

    private static DocumentPlan documentPlan(KnowledgeModels.Document document, Set<String> notes) {
        if (!KnowledgeChunker.supports(document.structure())) {
            notes.add(ATOMIC_ONLY);
            return new DocumentPlan(document, List.of(), Map.of(), Map.of());
        }
        try {
            var plan = KnowledgeChunker.plan(document.structure());
            if (!plan.children().equals(document.chunks())) throw new IllegalArgumentException();
            Map<String, KnowledgeModels.Chunk> chunks = new HashMap<>();
            for (var chunk : document.chunks()) {
                if (chunks.putIfAbsent(chunk.id(), chunk) != null)
                    throw new IllegalArgumentException();
            }
            Map<String, Integer> parents = new HashMap<>();
            Set<String> parentIds = new HashSet<>();
            int previousEnd = 0;
            for (int index = 0; index < plan.parents().size(); index++) {
                var parent = plan.parents().get(index);
                if (parent.id() == null
                        || !parentIds.add(parent.id())
                        || parent.boundaryKey() == null
                        || parent.charStart() < previousEnd
                        || parent.charEnd() < parent.charStart()
                        || parent.charEnd() > document.extractedChars())
                    throw new IllegalArgumentException();
                previousEnd = parent.charEnd();
                for (String childId : parent.childIds()) {
                    var chunk = chunks.get(childId);
                    if (chunk == null
                            || chunk.charStart() < parent.charStart()
                            || chunk.charEnd() > parent.charEnd()
                            || parents.putIfAbsent(childId, index) != null)
                        throw new IllegalArgumentException();
                }
            }
            if (parents.size() != chunks.size()) throw new IllegalArgumentException();
            return new DocumentPlan(document, plan.parents(), chunks, parents);
        } catch (IllegalArgumentException ex) {
            notes.add(PLAN_MISMATCH);
            return new DocumentPlan(document, List.of(), Map.of(), Map.of());
        }
    }

    private static List<KnowledgeModels.Chunk> nearby(
            DocumentPlan plan, KnowledgeModels.Evidence anchor) {
        Integer parentIndex = plan.parentByChild.get(anchor.chunkId());
        if (parentIndex == null) return List.of();
        var parent = plan.parents.get(parentIndex);
        var anchorChunk = plan.chunks.get(anchor.chunkId());
        List<KnowledgeModels.Chunk> candidates = new ArrayList<>();
        for (String id : parent.childIds()) {
            if (!id.equals(anchor.chunkId())) candidates.add(plan.chunks.get(id));
        }
        candidates.sort(
                Comparator.comparingInt(
                                (KnowledgeModels.Chunk chunk) ->
                                        Math.abs(chunk.ordinal() - anchorChunk.ordinal()))
                        .thenComparingInt(KnowledgeModels.Chunk::ordinal));
        List<KnowledgeModels.Chunk> before =
                adjacent(plan, parentIndex - 1, parent.boundaryKey(), true);
        List<KnowledgeModels.Chunk> after =
                adjacent(plan, parentIndex + 1, parent.boundaryKey(), false);
        for (int index = 0; index < 2; index++) {
            if (index < before.size()) candidates.add(before.get(index));
            if (index < after.size()) candidates.add(after.get(index));
        }
        return List.copyOf(candidates);
    }

    private static List<KnowledgeModels.Chunk> adjacent(
            DocumentPlan plan, int index, String boundary, boolean preceding) {
        if (index < 0 || index >= plan.parents.size()) return List.of();
        var parent = plan.parents.get(index);
        if (!boundary.equals(parent.boundaryKey())) return List.of();
        List<KnowledgeModels.Chunk> result = new ArrayList<>();
        int count = Math.min(2, parent.childIds().size());
        for (int offset = 0; offset < count; offset++) {
            int child = preceding ? parent.childIds().size() - 1 - offset : offset;
            result.add(plan.chunks.get(parent.childIds().get(child)));
        }
        return result;
    }

    private static boolean emitNext(
            AnchorContext context,
            Set<EvidenceKey> anchors,
            List<KnowledgeModels.Evidence> selected,
            Set<EvidenceKey> emitted) {
        while (context.cursor < context.remaining.size()) {
            var chunk = context.remaining.get(context.cursor++);
            var identity = key(context.plan.document, chunk);
            // Other ranked anchors keep their real hit score and their own turn.
            if (anchors.contains(identity) || emitted.contains(identity)) continue;
            var document = context.plan.document;
            emit(
                    new KnowledgeModels.Evidence(
                            document.id(),
                            document.sourceName(),
                            document.version(),
                            chunk.id(),
                            chunk.heading(),
                            chunk.charStart(),
                            chunk.charEnd(),
                            chunk.text(),
                            0,
                            KnowledgeSourceStructure.location(
                                    document, chunk.charStart(), chunk.charEnd()),
                            document.policy()),
                    selected,
                    emitted);
            return true;
        }
        return false;
    }

    private static void emit(
            KnowledgeModels.Evidence evidence,
            List<KnowledgeModels.Evidence> selected,
            Set<EvidenceKey> emitted) {
        if (emitted.add(EvidenceKey.of(evidence))) selected.add(evidence);
    }

    private static void requireCurrentAnchor(
            KnowledgeModels.Document document, KnowledgeModels.Evidence evidence) {
        if (document == null
                || document.version() != evidence.version()
                || !Objects.equals(document.sourceName(), evidence.sourceName())
                || !Objects.equals(document.policy(), evidence.policy())) throw invalidAnchor();
        boolean exact =
                document.chunks().stream()
                        .anyMatch(
                                chunk ->
                                        Objects.equals(chunk.id(), evidence.chunkId())
                                                && chunk.charStart() == evidence.charStart()
                                                && chunk.charEnd() == evidence.charEnd()
                                                && Objects.equals(
                                                        chunk.heading(), evidence.heading())
                                                && Objects.equals(chunk.text(), evidence.text()));
        if (!exact
                || !Objects.equals(
                        evidence.location(),
                        KnowledgeSourceStructure.location(
                                document, evidence.charStart(), evidence.charEnd())))
            throw invalidAnchor();
    }

    private static EvidenceKey key(KnowledgeModels.Document document, KnowledgeModels.Chunk chunk) {
        return new EvidenceKey(document.id(), document.version(), chunk.id());
    }

    private static int boundedLimit(int requested) {
        return Math.min(MAX_SOURCES, Math.max(0, requested));
    }

    private static KnowledgeModels.SearchResult result(
            KnowledgeModels.SearchResult anchors,
            List<KnowledgeModels.Evidence> evidence,
            Set<String> notes) {
        return new KnowledgeModels.SearchResult(
                anchors.retrievalMode(),
                anchors.query(),
                evidence,
                limitations(anchors.limitations(), notes));
    }

    private static List<String> limitations(List<String> original, Set<String> notes) {
        Set<String> result = new LinkedHashSet<>(notes);
        boolean omitted = false;
        for (String limitation : original) {
            if (result.contains(limitation)) continue;
            if (result.size() >= MAX_LIMITATIONS - 1) {
                omitted = true;
                continue;
            }
            String bounded = limitation;
            if (bounded.length() > MAX_LIMITATION_CHARS) {
                int end = MAX_LIMITATION_CHARS - 1;
                if (Character.isHighSurrogate(bounded.charAt(end - 1))) end--;
                bounded = bounded.substring(0, end) + "…";
                omitted = true;
            }
            result.add(bounded);
        }
        if (omitted) result.add(OMITTED_LIMITATIONS);
        return List.copyOf(result);
    }

    private static IllegalArgumentException invalidAnchor() {
        return new IllegalArgumentException("Knowledge anchor does not match a current document");
    }

    private record EvidenceKey(String documentId, int version, String chunkId) {
        private static EvidenceKey of(KnowledgeModels.Evidence evidence) {
            return new EvidenceKey(evidence.documentId(), evidence.version(), evidence.chunkId());
        }
    }

    private record DocumentPlan(
            KnowledgeModels.Document document,
            List<KnowledgeChunker.Parent> parents,
            Map<String, KnowledgeModels.Chunk> chunks,
            Map<String, Integer> parentByChild) {}

    private static final class AnchorContext {
        private final KnowledgeModels.Evidence anchor;
        private final List<KnowledgeModels.Chunk> remaining;
        private final DocumentPlan plan;
        private int cursor;

        private AnchorContext(
                KnowledgeModels.Evidence anchor,
                List<KnowledgeModels.Chunk> remaining,
                DocumentPlan plan) {
            this.anchor = anchor;
            this.remaining = remaining;
            this.plan = plan;
        }
    }
}
