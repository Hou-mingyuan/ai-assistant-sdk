package com.aiassistant.knowledge.embedding;

import com.aiassistant.execution.TaskExecutionControl;
import com.aiassistant.knowledge.KnowledgeDocumentRef;
import com.aiassistant.knowledge.KnowledgeModels;
import com.aiassistant.knowledge.KnowledgeProperties.AnswerFusion;
import com.aiassistant.knowledge.KnowledgeSourceStructure;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Real embedding ingestion and cosine search, with bounded owner/version/model-aware caches. */
public final class KnowledgeSemanticRetrieval {
    private final EmbeddingProvider provider;
    private final EmbeddingProperties properties;
    private final String queryPrefix;
    private final String documentPrefix;
    private final int maxIndexes;
    private final long maxCachedChars;
    private final Map<CacheKey, Cached> cache = new LinkedHashMap<>(16, .75f, true);
    private long cachedValues;
    private long cachedChars;

    public KnowledgeSemanticRetrieval(
            EmbeddingProvider provider,
            EmbeddingProperties properties,
            int maxIndexes,
            long maxCachedChars) {
        properties.validate();
        this.provider = provider;
        this.properties = properties;
        this.queryPrefix = properties.getQueryPrefix();
        this.documentPrefix = properties.getDocumentPrefix();
        this.maxIndexes = maxIndexes;
        this.maxCachedChars = maxCachedChars;
        model();
    }

    /** Embeddings and source text share the same atomic document record and quota. */
    public KnowledgeModels.Document prepare(KnowledgeModels.Document document) {
        return prepare(document, null, model());
    }

    /** The caller must load previous within the same authenticated scope and collection. */
    public KnowledgeModels.Document prepare(
            KnowledgeModels.Document document, KnowledgeModels.Document previous) {
        return prepare(document, previous, model());
    }

    private KnowledgeModels.Document prepare(
            KnowledgeModels.Document document, EmbeddingProvider.Model model) {
        return prepare(document, null, model);
    }

    private KnowledgeModels.Document prepare(
            KnowledgeModels.Document document,
            KnowledgeModels.Document previous,
            EmbeddingProvider.Model model) {
        return prepare(document, previous, model, null);
    }

    private KnowledgeModels.Document prepare(
            KnowledgeModels.Document document,
            KnowledgeModels.Document previous,
            EmbeddingProvider.Model model,
            TaskExecutionControl parent) {
        checkCancelled(parent);
        String identity = identity(model);
        if (valid(document, identity, model.dimensions())) {
            unchanged(model, parent);
            checkCancelled(parent);
            return document;
        }
        if ((long) document.chunks().size() * model.dimensions()
                > properties.getMaxDocumentVectorValues())
            throw new ResponseStatusException(
                    HttpStatus.PAYLOAD_TOO_LARGE,
                    "Knowledge document exceeds embedding vector limit");
        Map<ChunkText, List<Double>> valuesByText = new HashMap<>();
        if (previous != null
                && document.id().equals(previous.id())
                && document.collection().equals(previous.collection())
                && previous.version() <= document.version()
                && valid(previous, identity, model.dimensions())) {
            for (int i = 0; i < previous.chunks().size(); i++) {
                checkCancelled(parent);
                var source = previous.chunks().get(i);
                var vector = previous.embeddings().chunks().get(i);
                valuesByText.putIfAbsent(
                        new ChunkText(vector.contentHash(), source.text()), vector.values());
            }
        }
        List<ChunkText> sources = new ArrayList<>();
        Set<ChunkText> requested = new HashSet<>();
        List<ChunkText> batch = new ArrayList<>();
        int batchChars = 0;
        for (var chunk : document.chunks()) {
            checkCancelled(parent);
            int inputLength = chunk.text().length() + documentPrefix.length();
            if (inputLength > properties.getMaxBatchChars())
                throw new ResponseStatusException(
                        HttpStatus.PAYLOAD_TOO_LARGE,
                        "Knowledge chunk exceeds embedding batch limit");
            var source = new ChunkText(hash(chunk.text()), chunk.text());
            sources.add(source);
            if (valuesByText.containsKey(source) || !requested.add(source)) continue;
            if (!batch.isEmpty()
                    && (batch.size() >= properties.getBatchSize()
                            || batchChars + inputLength > properties.getMaxBatchChars())) {
                append(model, valuesByText, batch, parent);
                batch = new ArrayList<>();
                batchChars = 0;
            }
            batch.add(source);
            batchChars += inputLength;
        }
        if (!batch.isEmpty()) append(model, valuesByText, batch, parent);
        List<DocumentEmbeddings.ChunkVector> vectors = new ArrayList<>();
        for (int i = 0; i < document.chunks().size(); i++) {
            checkCancelled(parent);
            var chunk = document.chunks().get(i);
            var source = sources.get(i);
            vectors.add(
                    new DocumentEmbeddings.ChunkVector(
                            chunk.id(), source.contentHash(), valuesByText.get(source)));
        }
        unchanged(model, parent);
        checkCancelled(parent);
        return new KnowledgeModels.Document(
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
                new DocumentEmbeddings(
                        identity,
                        model.dimensions(),
                        document.id(),
                        document.version(),
                        document.contentHash(),
                        vectors),
                document.structure(),
                document.policy());
    }

    private void append(
            EmbeddingProvider.Model model,
            Map<ChunkText, List<Double>> valuesByText,
            List<ChunkText> batch,
            TaskExecutionControl parent) {
        List<List<Double>> values =
                embed(
                        batch.stream().map(source -> documentPrefix + source.text()).toList(),
                        model,
                        parent);
        for (int i = 0; i < batch.size(); i++) {
            valuesByText.put(batch.get(i), values.get(i));
        }
    }

    /** Suppliers are closed over the already authenticated scope and selected collection. */
    public List<KnowledgeModels.Evidence> search(
            KnowledgeModels.Scope scope,
            String collection,
            String query,
            int limit,
            Supplier<List<KnowledgeModels.Document>> documents,
            Consumer<KnowledgeModels.Document> persist,
            Supplier<Optional<String>> revision) {
        return searchSnapshot(scope, collection, query, limit, documents, persist, revision)
                .evidence();
    }

    /**
     * Carries the source revision through lexical fusion for one final authorization/source check.
     */
    public SearchSnapshot searchSnapshot(
            KnowledgeModels.Scope scope,
            String collection,
            String query,
            int limit,
            Supplier<List<KnowledgeModels.Document>> documents,
            Consumer<KnowledgeModels.Document> persist,
            Supplier<Optional<String>> revision) {
        return searchSnapshot(
                scope, collection, query, limit, documents, persist, revision, ignored -> true);
    }

    /** Keep a complete revision cache and filter eligible rows before query embedding and top-N. */
    public SearchSnapshot searchSnapshot(
            KnowledgeModels.Scope scope,
            String collection,
            String query,
            int limit,
            Supplier<List<KnowledgeModels.Document>> documents,
            Consumer<KnowledgeModels.Document> persist,
            Supplier<Optional<String>> revision,
            Predicate<KnowledgeModels.Evidence> eligibility) {
        return searchSnapshot(
                scope, collection, query, limit, documents, persist, revision, eligibility, null);
    }

    /** A one-document index must never be reused for the collection or a different version. */
    public SearchSnapshot searchSnapshot(
            KnowledgeModels.Scope scope,
            String collection,
            String query,
            int limit,
            Supplier<List<KnowledgeModels.Document>> documents,
            Consumer<KnowledgeModels.Document> persist,
            Supplier<Optional<String>> revision,
            Predicate<KnowledgeModels.Evidence> eligibility,
            KnowledgeDocumentRef documentRef) {
        var parent = TaskExecutionControl.current();
        checkCancelled(parent);
        return callback(
                parent,
                () ->
                        searchAdmitted(
                                scope,
                                collection,
                                query,
                                limit,
                                documents,
                                persist,
                                revision,
                                eligibility,
                                documentRef,
                                parent));
    }

    private SearchSnapshot searchAdmitted(
            KnowledgeModels.Scope scope,
            String collection,
            String query,
            int limit,
            Supplier<List<KnowledgeModels.Document>> documents,
            Consumer<KnowledgeModels.Document> persist,
            Supplier<Optional<String>> revision,
            Predicate<KnowledgeModels.Evidence> eligibility,
            KnowledgeDocumentRef documentRef,
            TaskExecutionControl parent) {
        java.util.Objects.requireNonNull(eligibility, "Knowledge evidence eligibility is required");
        var model = model(parent);
        String identity = identity(model);
        var key = new CacheKey(scope, collection, identity, documentRef);
        var stamp = callback(parent, revision);
        var cached = cached(key, parent);
        boolean publishIndex = false;
        Optional<String> publishedRevision = Optional.empty();
        VectorIndex index;
        if (stamp.isPresent() && cached != null && cached.revision().equals(stamp.get())) {
            index = cached.index();
        } else {
            index = null;
            for (int attempt = 0; attempt < 3; attempt++) {
                checkCancelled(parent);
                stamp = callback(parent, revision);
                var selected =
                        callback(parent, documents).stream()
                                .filter(document -> document.collection().equals(collection))
                                .filter(
                                        document ->
                                                documentRef == null
                                                        || documentRef.matches(document))
                                .toList();
                boolean updated = false;
                List<KnowledgeModels.Document> preparedSelection = new ArrayList<>(selected.size());
                for (var document : selected) {
                    var prepared = prepare(document, null, model, parent);
                    preparedSelection.add(prepared);
                    if (prepared != document && parent == null) {
                        callback(
                                parent,
                                () -> {
                                    persist.accept(prepared);
                                    return null;
                                });
                        updated = true;
                    }
                }
                // Legacy searches may persist and reload model vectors. A controlled query keeps
                // materialization in memory so a late store callback cannot publish task work.
                if (updated) continue;
                if (parent != null) selected = List.copyOf(preparedSelection);
                var built = build(selected, parent);
                var after = callback(parent, revision);
                if (stamp.isPresent() && !stamp.equals(after)) continue;
                index = built;
                if (parent == null) retain(key, after, built);
                else {
                    publishIndex = true;
                    publishedRevision = after;
                }
                break;
            }
            if (index == null)
                throw new ResponseStatusException(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "Knowledge documents changed during semantic index refresh");
        }
        List<Row> eligible = new ArrayList<>();
        for (Row row : index.rows()) {
            checkCancelled(parent);
            if (callback(parent, () -> eligibility.test(row.evidence()))) eligible.add(row);
        }
        checkCancelled(parent);
        if (eligible.isEmpty()) {
            unchanged(model, parent);
            checkRevision(stamp, revision, parent);
            if (publishIndex) retain(key, publishedRevision, index, parent);
            checkCancelled(parent);
            return new SearchSnapshot(List.of(), stamp);
        }
        if (query.length() + queryPrefix.length() > properties.getMaxBatchChars())
            throw new ResponseStatusException(
                    HttpStatus.PAYLOAD_TOO_LARGE, "Knowledge query exceeds embedding batch limit");
        double[] question =
                unit(
                        embed(List.of(queryPrefix + query), model, parent).getFirst(),
                        model.dimensions());
        unchanged(model, parent);
        checkRevision(stamp, revision, parent);
        List<KnowledgeModels.Evidence> evidence = new ArrayList<>();
        for (Row row : eligible) {
            checkCancelled(parent);
            double score = 0;
            for (int i = 0; i < question.length; i++) score += question[i] * row.values()[i];
            if (score > 0) evidence.add(withScore(row.evidence(), score));
        }
        evidence.sort(
                Comparator.comparingDouble(KnowledgeModels.Evidence::score)
                        .reversed()
                        .thenComparing(KnowledgeModels.Evidence::documentId)
                        .thenComparingInt(KnowledgeModels.Evidence::charStart));
        if (parent != null) checkRevision(stamp, revision, parent);
        if (publishIndex) retain(key, publishedRevision, index, parent);
        checkCancelled(parent);
        return new SearchSnapshot(evidence.stream().limit(limit).toList(), stamp);
    }

    private Cached cached(CacheKey key, TaskExecutionControl parent) {
        if (parent == null) return cached(key);
        var found = new Cached[1];
        parent.commit(
                () -> {
                    synchronized (this) {
                        // Expiry can win while this publication waits for a legacy cache owner.
                        parent.check();
                        found[0] = cache.get(key);
                    }
                });
        return found[0];
    }

    private synchronized Cached cached(CacheKey key) {
        return cache.get(key);
    }

    private static void checkRevision(
            Optional<String> before,
            Supplier<Optional<String>> revision,
            TaskExecutionControl parent) {
        checkCancelled(parent);
        if (before.isPresent() && !before.equals(callback(parent, revision)))
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "Knowledge documents changed during semantic search; retry the request");
    }

    public synchronized void invalidate(KnowledgeModels.Scope scope) {
        cache.entrySet()
                .removeIf(
                        entry -> {
                            if (!entry.getKey().scope().equals(scope)) return false;
                            cachedValues -= entry.getValue().index().values();
                            cachedChars -= entry.getValue().index().chars();
                            return true;
                        });
    }

    private record Anchor(String documentId, int version, String chunkId) {}

    /** Raw search and existing callers keep rank-only scoring. */
    public static List<KnowledgeModels.Evidence> fuse(
            List<KnowledgeModels.Evidence> lexical,
            List<KnowledgeModels.Evidence> semantic,
            int limit) {
        return fuse(lexical, semantic, limit, AnswerFusion.RANK);
    }

    /**
     * Merge already authorized, descending candidate lists. A score difference has meaning only
     * within one retrieval method, so normalize the two ranges separately. Retain reciprocal rank
     * contributions for the tail, including the lowest-scoring item in each list. Fall back to rank
     * alone when either list has no usable spread.
     */
    public static List<KnowledgeModels.Evidence> fuse(
            List<KnowledgeModels.Evidence> lexical,
            List<KnowledgeModels.Evidence> semantic,
            int limit,
            AnswerFusion fusion) {
        boolean relative =
                fusion == AnswerFusion.RELATIVE_SCORE && hasSpread(lexical) && hasSpread(semantic);
        Map<Anchor, KnowledgeModels.Evidence> evidence = new HashMap<>();
        Map<Anchor, Double> scores = new HashMap<>();
        for (var ranked : List.of(lexical, semantic)) {
            double floor = relative ? ranked.getLast().score() : 0;
            double range = relative ? ranked.getFirst().score() - floor : 1;
            for (int i = 0; i < ranked.size(); i++) {
                var source = ranked.get(i);
                var id = new Anchor(source.documentId(), source.version(), source.chunkId());
                evidence.putIfAbsent(id, source);
                double contribution = 1.0 / (60 + i + 1);
                if (relative) contribution += (source.score() - floor) / range;
                scores.merge(id, contribution, Double::sum);
            }
        }
        return evidence.entrySet().stream()
                .map(entry -> withScore(entry.getValue(), scores.get(entry.getKey())))
                .sorted(
                        Comparator.comparingDouble(KnowledgeModels.Evidence::score)
                                .reversed()
                                .thenComparing(KnowledgeModels.Evidence::documentId)
                                .thenComparingInt(KnowledgeModels.Evidence::charStart))
                .limit(limit)
                .toList();
    }

    private static boolean hasSpread(List<KnowledgeModels.Evidence> ranked) {
        if (ranked.size() < 2) return false;
        double previous = Double.POSITIVE_INFINITY;
        for (var hit : ranked) {
            if (!Double.isFinite(hit.score()) || hit.score() < 0 || hit.score() > previous)
                return false;
            previous = hit.score();
        }
        double range = ranked.getFirst().score() - ranked.getLast().score();
        return Double.isFinite(range) && range > 1e-8;
    }

    private List<List<Double>> embed(
            List<String> inputs, EmbeddingProvider.Model model, TaskExecutionControl parent) {
        checkCancelled(parent);
        try {
            unchanged(model, parent);
            var result = callback(parent, () -> provider.embed(List.copyOf(inputs)));
            if (result == null || result.size() != inputs.size()) throw failed();
            List<List<Double>> checked = new ArrayList<>();
            for (var values : result) {
                unit(values, model.dimensions());
                checked.add(List.copyOf(values));
            }
            unchanged(model, parent);
            checkCancelled(parent);
            return List.copyOf(checked);
        } catch (ResponseStatusException ex) {
            checkCancelled(parent);
            // Host providers may expose response bodies in exceptions. Keep the external error
            // fixed.
            throw failed();
        } catch (RuntimeException ex) {
            checkCancelled(parent);
            throw failed();
        }
    }

    private EmbeddingProvider.Model model() {
        return model(null);
    }

    private EmbeddingProvider.Model model(TaskExecutionControl parent) {
        if (parent != null) parent.check();
        try {
            var model = callback(parent, provider::model);
            if (model == null
                    || !identifier(model.provider(), 512)
                    || !identifier(model.model(), 256)
                    || !identifier(model.revision(), 128)
                    || model.dimensions() < 1
                    || model.dimensions() > 4096) throw failed();
            return model;
        } catch (RuntimeException ex) {
            checkCancelled(parent);
            throw failed();
        }
    }

    private void unchanged(EmbeddingProvider.Model expected, TaskExecutionControl parent) {
        if (!expected.equals(model(parent))) throw failed();
    }

    private static boolean identifier(String value, int max) {
        return value != null
                && !value.isBlank()
                && value.length() <= max
                && value.chars().noneMatch(Character::isISOControl);
    }

    private boolean valid(KnowledgeModels.Document document, String identity, int dimensions) {
        try {
            var stored = document.embeddings();
            if (stored == null
                    || !identity.equals(stored.providerKey())
                    || stored.dimensions() != dimensions
                    || !document.id().equals(stored.documentId())
                    || document.version() != stored.documentVersion()
                    || !document.contentHash().equals(stored.contentHash())
                    || stored.chunks().size() != document.chunks().size()) return false;
            if ((long) stored.chunks().size() * dimensions
                    > properties.getMaxDocumentVectorValues()) return false;
            for (int i = 0; i < stored.chunks().size(); i++) {
                var source = document.chunks().get(i);
                var vector = stored.chunks().get(i);
                if (!source.id().equals(vector.chunkId())
                        || !hash(source.text()).equals(vector.contentHash())) return false;
                unit(vector.values(), dimensions);
            }
        } catch (RuntimeException ex) {
            return false;
        }
        return true;
    }

    private static VectorIndex build(
            List<KnowledgeModels.Document> documents, TaskExecutionControl parent) {
        List<Row> rows = new ArrayList<>();
        long values = 0;
        long chars = 0;
        for (var document : documents) {
            checkCancelled(parent);
            for (int i = 0; i < document.chunks().size(); i++) {
                var chunk = document.chunks().get(i);
                double[] vector =
                        unit(
                                document.embeddings().chunks().get(i).values(),
                                document.embeddings().dimensions());
                var evidence =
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
                                document.policy());
                rows.add(new Row(evidence, vector));
                values += vector.length;
                chars += KnowledgeSourceStructure.retainedChars(evidence);
            }
        }
        return new VectorIndex(List.copyOf(rows), values, chars);
    }

    private void retain(
            CacheKey key,
            Optional<String> revision,
            VectorIndex index,
            TaskExecutionControl parent) {
        if (parent == null) {
            retain(key, revision, index);
            return;
        }
        long maxValues = callback(parent, properties::getMaxCachedVectorValues);
        parent.commit(
                () -> {
                    synchronized (this) {
                        parent.check();
                        retain(key, revision, index, maxValues);
                    }
                });
    }

    private synchronized void retain(CacheKey key, Optional<String> revision, VectorIndex index) {
        retain(key, revision, index, properties.getMaxCachedVectorValues());
    }

    private synchronized void retain(
            CacheKey key, Optional<String> revision, VectorIndex index, long maxValues) {
        var old = cache.remove(key);
        if (old != null) {
            cachedValues -= old.index().values();
            cachedChars -= old.index().chars();
        }
        if (revision.isEmpty() || index.values() > maxValues || index.chars() > maxCachedChars)
            return;
        while (!cache.isEmpty()
                && (cache.size() >= maxIndexes
                        || cachedValues + index.values() > maxValues
                        || cachedChars + index.chars() > maxCachedChars)) {
            var entries = cache.entrySet().iterator();
            var removed = entries.next().getValue();
            cachedValues -= removed.index().values();
            cachedChars -= removed.index().chars();
            entries.remove();
        }
        cache.put(key, new Cached(revision.get(), index));
        cachedValues += index.values();
        cachedChars += index.chars();
    }

    private static double[] unit(List<Double> values, int dimensions) {
        if (values == null || values.size() != dimensions) throw failed();
        double max = 0;
        for (Double value : values) {
            if (value == null || !Double.isFinite(value)) throw failed();
            max = Math.max(max, Math.abs(value));
        }
        if (max == 0) throw failed();
        double sum = 0;
        for (double value : values) sum += (value / max) * (value / max);
        double norm = Math.sqrt(sum);
        double[] result = new double[dimensions];
        for (int i = 0; i < dimensions; i++) result[i] = (values.get(i) / max) / norm;
        return result;
    }

    private String identity(EmbeddingProvider.Model model) {
        String space =
                model.provider()
                        + "\0"
                        + model.model()
                        + "\0"
                        + model.revision()
                        + "\0"
                        + model.dimensions();
        // Preserve existing indexes when no prefix is configured. Only a different document
        // encoding requires rebuilding stored vectors. Queries do not enter this cache.
        return hash(documentPrefix.isEmpty() ? space : space + "\0" + documentPrefix);
    }

    private static String hash(String text) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }

    private static KnowledgeModels.Evidence withScore(
            KnowledgeModels.Evidence source, double score) {
        return new KnowledgeModels.Evidence(
                source.documentId(),
                source.sourceName(),
                source.version(),
                source.chunkId(),
                source.heading(),
                source.charStart(),
                source.charEnd(),
                source.text(),
                score,
                source.location(),
                source.policy());
    }

    private static ResponseStatusException failed() {
        return new ResponseStatusException(
                HttpStatus.BAD_GATEWAY, "Knowledge embedding request failed");
    }

    private static void checkCancelled(TaskExecutionControl parent) {
        if (parent != null) parent.check();
        if (Thread.currentThread().isInterrupted()) throw failed();
    }

    private static <T> T callback(TaskExecutionControl parent, Supplier<T> action) {
        if (parent == null) return action.get();
        checkCancelled(parent);
        try {
            T result = action.get();
            checkCancelled(parent);
            return result;
        } catch (RuntimeException failure) {
            checkCancelled(parent);
            throw failure;
        }
    }

    private record ChunkText(String contentHash, String text) {}

    private record CacheKey(
            KnowledgeModels.Scope scope,
            String collection,
            String providerKey,
            KnowledgeDocumentRef document) {}

    private record Row(KnowledgeModels.Evidence evidence, double[] values) {}

    private record VectorIndex(List<Row> rows, long values, long chars) {}

    private record Cached(String revision, VectorIndex index) {}

    public record SearchSnapshot(
            List<KnowledgeModels.Evidence> evidence, Optional<String> revision) {
        public SearchSnapshot {
            evidence = List.copyOf(evidence);
        }
    }
}
