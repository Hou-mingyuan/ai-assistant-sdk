package com.aiassistant.knowledge;

import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.knowledge.embedding.DocumentEmbeddings;
import com.aiassistant.knowledge.embedding.EmbeddingProvider;
import com.aiassistant.knowledge.embedding.KnowledgeSemanticRetrieval;
import com.aiassistant.knowledge.rerank.KnowledgeReranker;
import com.aiassistant.observability.ExecutionProgress;
import com.aiassistant.service.ExtractionLimitException;
import com.aiassistant.service.ExtractionLimits;
import com.aiassistant.service.FileParserService;
import com.aiassistant.service.ParsedDocument;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.text.Normalizer;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

/** Authorized persistent retrieval with lexical search and an optional real embedding provider. */
public class KnowledgeService {
    private static final ObjectMapper CONTEXT_MAPPER = new ObjectMapper();
    static final Pattern TERMS = Pattern.compile("[a-z0-9]+(?:[-_./][a-z0-9]+)*|\\p{IsHan}+");
    private static final Set<String> STOP_TERMS = Set.of("the", "is", "a", "an", "of", "to", "and");
    private static final String OMITTED_LIMITATIONS =
            "Additional source extraction limitations were omitted to bound the response";
    private static final String COMPARISON_LIMITATION =
            "Current retrieval or context limits did not retain declared sources for both employee audiences; the collection may contain additional applicable sources";
    private static final String COMPARISON_CONTEXT_LIMITATION =
            "Declared comparison anchors were retained before neighboring context under the source limit; the selected context may be incomplete";
    private static final List<String> LIMITATIONS =
            List.of(
                    "Raw hybrid search uses reciprocal rank fusion. Answer candidates can also use relative scores or reranking. Scores only order evidence within a single request.",
                    "Sources use normalized UTF-16 offsets with physical PDF pages or original spreadsheet coordinates for structured uploads; visual layout and OCR are not preserved",
                    "Legacy stored documents require reupload for reliable page or sheet locations; source positions are never inferred from document text",
                    "No OCR; scanned or empty documents require a text extraction source",
                    "Single-node storage and revision-aware lexical index; no cross-node coordination");
    private final KnowledgeProperties properties;
    private final KnowledgeStore store;
    private final KnowledgeChunker chunker;
    private final FileParserService parser;
    private final KnowledgeSemanticRetrieval semantic;
    private final KnowledgeReranker reranker;
    private final Map<IndexKey, CachedIndex> indexes = new LinkedHashMap<>(16, 0.75f, true);
    private long cachedChars;

    public KnowledgeService(KnowledgeProperties properties, KnowledgeStore store) {
        this(properties, store, createParser(properties), null, null);
    }

    public KnowledgeService(
            KnowledgeProperties properties, KnowledgeStore store, EmbeddingProvider embeddings) {
        this(properties, store, createParser(properties), embeddings, null);
    }

    public KnowledgeService(
            KnowledgeProperties properties,
            KnowledgeStore store,
            EmbeddingProvider embeddings,
            KnowledgeReranker reranker) {
        this(properties, store, createParser(properties), embeddings, reranker);
    }

    KnowledgeService(
            KnowledgeProperties properties, KnowledgeStore store, FileParserService parser) {
        this(properties, store, parser, null, null);
    }

    KnowledgeService(
            KnowledgeProperties properties,
            KnowledgeStore store,
            FileParserService parser,
            EmbeddingProvider embeddings) {
        this(properties, store, parser, embeddings, null);
    }

    KnowledgeService(
            KnowledgeProperties properties,
            KnowledgeStore store,
            FileParserService parser,
            EmbeddingProvider embeddings,
            KnowledgeReranker reranker) {
        properties.validate();
        this.properties = properties;
        this.store = store;
        this.chunker = new KnowledgeChunker(properties);
        this.parser = parser;
        if (properties.getReranking().isEnabled() && reranker == null) {
            throw new IllegalArgumentException("Knowledge reranking requires a provider");
        }
        this.reranker = reranker;
        this.semantic =
                embeddings == null
                        ? null
                        : new KnowledgeSemanticRetrieval(
                                embeddings,
                                properties.getEmbedding(),
                                properties.getMaxCachedIndexes(),
                                properties.getMaxCachedIndexChars());
    }

    private static FileParserService createParser(KnowledgeProperties properties) {
        AiAssistantProperties parserProperties = new AiAssistantProperties();
        // Extract one extra character so an over-limit source is rejected instead of silently
        // treating its prefix as a complete indexed document.
        parserProperties.setFileMaxExtractedChars(properties.getMaxDocumentChars() + 1);
        return new FileParserService(parserProperties);
    }

    public KnowledgeModels.Capabilities capabilities() {
        return new KnowledgeModels.Capabilities(
                semantic != null && !properties.getRetrievalMode().equals("lexical")
                        ? "hybrid"
                        : "lexical",
                store.storageMode(),
                semantic != null,
                rerankingEnabled(),
                store.persistent(),
                true,
                properties.getMaxDocumentChars(),
                properties.getMaxDocumentsPerScope(),
                LIMITATIONS);
    }

    public KnowledgeModels.DocumentSummary upload(
            KnowledgeModels.Scope scope, String collection, MultipartFile file, String replaceId) {
        return upload(scope, collection, file, replaceId, null);
    }

    public KnowledgeModels.DocumentSummary upload(
            KnowledgeModels.Scope scope,
            String collection,
            MultipartFile file,
            String replaceId,
            KnowledgePolicy policy) {
        collection(collection);
        if (file == null || file.isEmpty()) throw badRequest("Knowledge upload is empty");
        if (file.getSize() > properties.getMaxUploadBytes()) {
            throw new ResponseStatusException(
                    HttpStatus.PAYLOAD_TOO_LARGE, "Knowledge upload exceeds size limit");
        }
        try {
            var structure = sourceStructure(extractDocument(file, () -> {}));
            return commitPrepared(
                    prepareIngestion(
                            scope,
                            collection,
                            file.getOriginalFilename(),
                            structure,
                            replaceId,
                            null,
                            null,
                            policy),
                    ignored -> {});
        } catch (ExtractionLimitException ex) {
            throw new ResponseStatusException(
                    HttpStatus.PAYLOAD_TOO_LARGE,
                    "Knowledge document exceeds extraction resource limits");
        } catch (IllegalArgumentException ex) {
            throw badRequest(ex.getMessage());
        } catch (IOException ex) {
            throw badRequest("Knowledge document cannot be read");
        } catch (IllegalStateException ex) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "Knowledge document parser is unavailable");
        } catch (RuntimeException ex) {
            if (ex instanceof ResponseStatusException status) throw status;
            throw badRequest("Knowledge document cannot be parsed");
        }
    }

    String extractText(MultipartFile file) throws IOException {
        return parser.extractText(file);
    }

    ParsedDocument extractDocument(MultipartFile file, Runnable check) throws IOException {
        return parser.extractDocument(
                file, ExtractionLimits.knowledge(properties.getMaxDocumentChars()), check);
    }

    KnowledgeSourceStructure sourceStructure(ParsedDocument parsed) {
        if (parsed == null) throw badRequest("No extractable knowledge text");
        var limits = ExtractionLimits.knowledge(properties.getMaxDocumentChars());
        if (parsed.normalizedText().length() > limits.maxChars()
                || parsed.blocks().size() > limits.maxBlocks()
                || ParsedDocument.metadataChars(parsed.blocks()) > limits.maxMetadataChars()) {
            throw new ResponseStatusException(
                    HttpStatus.PAYLOAD_TOO_LARGE,
                    "Knowledge document exceeds extraction resource limits");
        }
        return KnowledgeSourceStructure.from(parsed, chunkingProfile());
    }

    private String chunkingProfile() {
        if (properties.isStructuralChunkingEnabled())
            return KnowledgeChunker.structuralProfile(properties);
        return "fixed-window-v1:"
                + properties.getChunkChars()
                + ":"
                + properties.getChunkOverlapChars()
                + ":"
                + properties.getMaxChunksPerDocument();
    }

    String ingestionProfile() {
        return FileParserService.STRUCTURED_EXTRACTION_PROFILE + ":" + chunkingProfile();
    }

    private KnowledgeSourceStructure hostText(String text) {
        if (text == null) throw badRequest("No extractable knowledge text; OCR is not enabled");
        String normalized = chunker.normalize(text);
        return sourceStructure(
                new ParsedDocument(
                        normalized,
                        "host-text-v1",
                        List.of(
                                new ParsedDocument.Block(
                                        "text-1",
                                        ParsedDocument.Kind.TEXT,
                                        0,
                                        normalized.length(),
                                        null,
                                        null,
                                        null,
                                        null,
                                        List.of())),
                        List.of()));
    }

    /** Host ingestion entry point; the host must resolve scope from verified identity. */
    public KnowledgeModels.DocumentSummary ingest(
            KnowledgeModels.Scope scope,
            String collection,
            String sourceName,
            String text,
            String replaceId) {
        return ingest(scope, collection, sourceName, text, replaceId, null);
    }

    public KnowledgeModels.DocumentSummary ingest(
            KnowledgeModels.Scope scope,
            String collection,
            String sourceName,
            String text,
            String replaceId,
            KnowledgePolicy policy) {
        var prepared =
                prepareIngestion(
                        scope,
                        collection,
                        sourceName,
                        hostText(text),
                        replaceId,
                        null,
                        null,
                        policy);
        return commitPrepared(prepared, ignored -> {});
    }

    private PreparedIngestion prepareIngestion(
            KnowledgeModels.Scope scope,
            String collection,
            String sourceName,
            KnowledgeSourceStructure structure,
            String replaceId,
            String ingestionId,
            JobPlan plan,
            KnowledgePolicy policy) {
        String selectedCollection = collection(collection);
        if (structure == null
                || structure.normalizedText() == null
                || structure.normalizedText().isBlank())
            throw badRequest("No extractable knowledge text; OCR is not enabled");
        String normalized = structure.normalizedText();
        if (normalized.length() > properties.getMaxDocumentChars()) {
            throw new ResponseStatusException(
                    HttpStatus.PAYLOAD_TOO_LARGE,
                    "Knowledge document exceeds extracted-text limit; split the source before ingestion");
        }
        String name = sourceName(sourceName);
        String hash = FileKnowledgeStore.hash(normalized);
        KnowledgeModels.Document previous = null;
        synchronized (this) {
            if (replaceId != null && !replaceId.isBlank()) {
                previous = store.get(scope, replaceId).orElseThrow(KnowledgeService::notFound);
                if (!previous.collection().equals(selectedCollection)) throw notFound();
                if (plan != null && previous.version() != plan.expectedVersion()) throw changed();
            } else {
                previous = duplicate(scope, selectedCollection, name, hash, policy);
            }
        }
        KnowledgePolicy selectedPolicy =
                KnowledgePolicy.replacement(previous == null ? null : previous.policy(), policy);
        boolean unchanged =
                previous != null
                        && previous.contentHash().equals(hash)
                        && previous.sourceName().equals(name)
                        && Objects.equals(previous.structure(), structure)
                        && Objects.equals(previous.policy(), selectedPolicy);
        KnowledgeModels.Document candidate;
        if (unchanged) {
            candidate = previous;
        } else {
            List<KnowledgeModels.Chunk> chunks;
            try {
                chunks =
                        properties.isStructuralChunkingEnabled()
                                ? KnowledgeChunker.plan(structure).children()
                                : chunker.split(normalized);
            } catch (ExtractionLimitException | IllegalArgumentException ex) {
                throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, ex.getMessage());
            }
            if (chunks.isEmpty()) throw badRequest("No extractable knowledge text");
            String now = Instant.now().toString();
            candidate =
                    new KnowledgeModels.Document(
                            previous == null
                                    ? (plan == null
                                            ? UUID.randomUUID().toString()
                                            : plan.documentId())
                                    : previous.id(),
                            selectedCollection,
                            name,
                            previous == null ? 1 : Math.addExact(previous.version(), 1),
                            previous == null ? now : previous.createdAt(),
                            now,
                            hash,
                            normalized.length(),
                            chunks,
                            ingestionId,
                            null,
                            structure,
                            selectedPolicy);
        }
        structure.validate(candidate, properties);
        // No lifecycle, document mutation, or cache monitor is held during provider calls.
        if (semantic != null)
            candidate =
                    properties.isIncrementalEmbeddingEnabled()
                            ? semantic.prepare(candidate, previous)
                            : semantic.prepare(candidate);
        return new PreparedIngestion(scope, candidate, previous, ingestionId);
    }

    private KnowledgeModels.Document duplicate(
            KnowledgeModels.Scope scope,
            String collection,
            String name,
            String hash,
            KnowledgePolicy policy) {
        return store.list(scope).stream()
                .filter(
                        document ->
                                document.collection().equals(collection)
                                        && document.sourceName().equals(name)
                                        && document.contentHash().equals(hash)
                                        && Objects.equals(document.policy(), policy))
                .findFirst()
                .orElse(null);
    }

    /** Short local commit: cancellation is checked by the caller before entering this method. */
    synchronized KnowledgeModels.DocumentSummary commitPrepared(
            PreparedIngestion prepared,
            java.util.function.Consumer<KnowledgeModels.DocumentSummary> committed) {
        var candidate = prepared.document();
        var previous = prepared.previous();
        var scope = prepared.scope();
        if (previous != null) {
            var current = store.get(scope, previous.id()).orElseThrow(KnowledgeService::changed);
            if (!sameSource(current, previous)) throw changed();
            if (candidate.version() == current.version())
                candidate = withEmbeddings(current, candidate.embeddings(), prepared.ingestionId());
        } else {
            // Two uploads can prepare concurrently. Collapse identical content again at commit.
            var current =
                    duplicate(
                            scope,
                            candidate.collection(),
                            candidate.sourceName(),
                            candidate.contentHash(),
                            candidate.policy());
            if (current != null) {
                if (!current.chunks().equals(candidate.chunks())
                        || !Objects.equals(current.structure(), candidate.structure())
                        || !Objects.equals(current.policy(), candidate.policy())) throw changed();
                candidate =
                        withEmbeddings(
                                current,
                                semantic == null ? current.embeddings() : candidate.embeddings(),
                                prepared.ingestionId());
            }
        }
        if (Thread.currentThread().isInterrupted()) throw changed();
        if (!candidate.equals(previous)) {
            store.save(scope, candidate);
            invalidate(scope);
        }
        var result = candidate.summary();
        // The journal is written before another source mutation may overwrite the commit marker.
        committed.accept(result);
        return result;
    }

    private static KnowledgeModels.Document withEmbeddings(
            KnowledgeModels.Document source, DocumentEmbeddings embeddings, String ingestionId) {
        var rebound =
                embeddings == null
                        ? null
                        : new DocumentEmbeddings(
                                embeddings.providerKey(),
                                embeddings.dimensions(),
                                source.id(),
                                source.version(),
                                source.contentHash(),
                                embeddings.chunks());
        return new KnowledgeModels.Document(
                source.id(),
                source.collection(),
                source.sourceName(),
                source.version(),
                source.createdAt(),
                source.updatedAt(),
                source.contentHash(),
                source.extractedChars(),
                source.chunks(),
                ingestionId == null ? source.lastIngestionId() : ingestionId,
                rebound,
                source.structure(),
                source.policy());
    }

    private static boolean sameSource(
            KnowledgeModels.Document left, KnowledgeModels.Document right) {
        return left.id().equals(right.id())
                && left.version() == right.version()
                && left.collection().equals(right.collection())
                && left.sourceName().equals(right.sourceName())
                && left.contentHash().equals(right.contentHash())
                && left.chunks().equals(right.chunks())
                && Objects.equals(left.structure(), right.structure())
                && Objects.equals(left.policy(), right.policy());
    }

    public synchronized List<KnowledgeModels.DocumentSummary> list(
            KnowledgeModels.Scope scope, String collection) {
        String selected = collection(collection);
        return store.list(scope).stream()
                .filter(d -> d.collection().equals(selected))
                .map(KnowledgeModels.Document::summary)
                .toList();
    }

    public synchronized boolean delete(KnowledgeModels.Scope scope, String collection, String id) {
        String selected = collection(collection);
        var document = store.get(scope, id);
        boolean deleted =
                document.isPresent()
                        && document.get().collection().equals(selected)
                        && store.delete(scope, id);
        if (deleted) invalidate(scope);
        return deleted;
    }

    public KnowledgeModels.SearchResult search(
            KnowledgeModels.Scope scope, String collection, String query, int requestedLimit) {
        return search(scope, collection, query, requestedLimit, null);
    }

    public KnowledgeModels.SearchResult search(
            KnowledgeModels.Scope scope,
            String collection,
            String query,
            int requestedLimit,
            String requestedMode) {
        return search(scope, collection, query, requestedLimit, requestedMode, null);
    }

    public KnowledgeModels.SearchResult search(
            KnowledgeModels.Scope scope,
            String collection,
            String query,
            int requestedLimit,
            String requestedMode,
            String asOf) {
        checkContextCancellation();
        return retrieve(
                scope,
                collection,
                query,
                Math.min(properties.getMaxSearchResults(), Math.max(1, requestedLimit)),
                requestedMode,
                new KnowledgeApplicability(selectedAsOf(asOf), null));
    }

    /** Applies a server-resolved day and optional effective-year cohort before candidate limits. */
    public KnowledgeModels.SearchResult searchApplicable(
            KnowledgeModels.Scope scope,
            String collection,
            String query,
            int requestedLimit,
            String requestedMode,
            KnowledgeApplicability applicability) {
        Objects.requireNonNull(applicability);
        if (applicability.dayOnly()) {
            return search(
                    scope, collection, query, requestedLimit, requestedMode, applicability.asOf());
        }
        return retrieve(
                scope,
                collection,
                query,
                Math.min(properties.getMaxSearchResults(), Math.max(1, requestedLimit)),
                requestedMode,
                applicability);
    }

    /**
     * Broaden only answer candidates, rank outside all lifecycle monitors, and retain exact current
     * records. The public search endpoint keeps its original result bound and scoring semantics.
     */
    public KnowledgeModels.SearchResult searchForAnswer(
            KnowledgeModels.Scope scope, String collection, String query, int requestedLimit) {
        return searchForAnswer(scope, collection, query, requestedLimit, null);
    }

    public KnowledgeModels.SearchResult searchForAnswer(
            KnowledgeModels.Scope scope,
            String collection,
            String query,
            int requestedLimit,
            String asOf) {
        return searchForAnswerAt(
                scope,
                collection,
                query,
                requestedLimit,
                new KnowledgeApplicability(selectedAsOf(asOf), null));
    }

    /**
     * Retrieve an authorized, bounded set of sources without calling a generation model. Re-run the
     * returned validation immediately before using retained sources. A source change requires a new
     * search. Supplemental sections have zero score and are not ranking hits.
     */
    public KnowledgeContextSelector.AnswerSelection searchWithContext(
            KnowledgeModels.Scope scope,
            String collection,
            String query,
            int requestedLimit,
            KnowledgeApplicability applicability) {
        int limit = answerSourceLimit(requestedLimit);
        var hits = searchForAnswerApplicable(scope, collection, query, limit, applicability);
        var expanded = expandApplicableContext(scope, collection, hits, limit, applicability);
        var context =
                CONTEXT_MAPPER
                        .createObjectNode()
                        .put("question", query)
                        .put("asOf", applicability.asOf());
        if (applicability.effectiveYear() != null) {
            context.put("effectiveYear", applicability.effectiveYear());
        }
        var result =
                KnowledgeContextSelector.selectForAnswer(
                        this,
                        scope,
                        collection,
                        applicability,
                        CONTEXT_MAPPER,
                        context,
                        expanded,
                        limit,
                        properties.getAnswerMaxContextChars());
        result.validation().run();
        return result;
    }

    public KnowledgeModels.SearchResult searchForAnswerApplicable(
            KnowledgeModels.Scope scope,
            String collection,
            String query,
            int requestedLimit,
            KnowledgeApplicability applicability) {
        Objects.requireNonNull(applicability);
        if (declaredComparison(applicability)) {
            return searchForComparison(scope, collection, query, requestedLimit, applicability);
        }
        if (applicability.dayOnly()) {
            return searchForAnswer(scope, collection, query, requestedLimit, applicability.asOf());
        }
        return searchForAnswerAt(scope, collection, query, requestedLimit, applicability);
    }

    private KnowledgeModels.SearchResult searchForComparison(
            KnowledgeModels.Scope scope,
            String collection,
            String query,
            int requestedLimit,
            KnowledgeApplicability applicability) {
        checkContextCancellation();
        String selected = collection(collection);
        int limit = Math.min(properties.getMaxSearchResults(), Math.max(1, requestedLimit));
        // Each bounded pool can fill unused slots when the other cohort has fewer matches or
        // contributes the same shared ALL sources. The merged answer still obeys one final bound.
        int cohortLimit = limit;
        var probation =
                searchForAnswerAt(
                        scope,
                        selected,
                        query,
                        cohortLimit,
                        new KnowledgeApplicability(
                                applicability.asOf(),
                                applicability.effectiveYear(),
                                KnowledgePolicy.Audience.PROBATION,
                                true,
                                applicability.document()));
        java.util.Optional<String> revision;
        synchronized (this) {
            // A first hybrid search may durably prepare embeddings. Capture the revision only
            // after that preparation, then protect both cohort searches with this same stamp.
            revision = store.revision(scope);
            checkedResult(scope, selected, probation, revision, applicability);
        }
        var permanent =
                searchForAnswerAt(
                        scope,
                        selected,
                        query,
                        cohortLimit,
                        new KnowledgeApplicability(
                                applicability.asOf(),
                                applicability.effectiveYear(),
                                KnowledgePolicy.Audience.PERMANENT,
                                true,
                                applicability.document()));
        Map<EvidenceKey, KnowledgeModels.Evidence> merged = new LinkedHashMap<>();
        // With one source slot, a shared ALL declaration is the only possible complete coverage.
        if (limit == 1) {
            for (var source :
                    java.util.stream.Stream.concat(
                                    probation.evidence().stream(), permanent.evidence().stream())
                            .toList()) {
                if (source.policy().audience() == KnowledgePolicy.Audience.ALL) {
                    appendEvidence(merged, source, limit);
                    break;
                }
            }
        }
        int count = Math.max(probation.evidence().size(), permanent.evidence().size());
        for (int index = 0; index < count && merged.size() < limit; index++) {
            if (index < probation.evidence().size())
                appendEvidence(merged, probation.evidence().get(index), limit);
            if (index < permanent.evidence().size())
                appendEvidence(merged, permanent.evidence().get(index), limit);
        }
        Set<String> limitations = new LinkedHashSet<>(probation.limitations());
        limitations.addAll(permanent.limitations());
        var evidence = List.copyOf(merged.values());
        if (!comparisonCovered(evidence)) limitations.add(COMPARISON_LIMITATION);
        var result =
                new KnowledgeModels.SearchResult(
                        probation.retrievalMode(), query, evidence, List.copyOf(limitations));
        synchronized (this) {
            // Recheck every submitted cohort candidate, including duplicates or evidence omitted
            // by the final bound. External embedding/reranking callbacks may revoke the first set.
            checkedResult(scope, selected, probation, revision, applicability);
            checkedResult(scope, selected, permanent, revision, applicability);
            return checkedResult(scope, selected, result, revision, applicability);
        }
    }

    private static boolean declaredComparison(KnowledgeApplicability applicability) {
        return applicability.audience() == KnowledgePolicy.Audience.ALL
                && applicability.declaredAudienceRequired();
    }

    private static boolean comparisonCovered(List<KnowledgeModels.Evidence> evidence) {
        return new KnowledgeEmployeeAudience.Selection(KnowledgePolicy.Audience.ALL, false)
                .covered(evidence);
    }

    private static void appendEvidence(
            Map<EvidenceKey, KnowledgeModels.Evidence> selected,
            KnowledgeModels.Evidence evidence,
            int limit) {
        if (selected.size() < limit) selected.putIfAbsent(EvidenceKey.of(evidence), evidence);
    }

    private KnowledgeModels.SearchResult searchForAnswerAt(
            KnowledgeModels.Scope scope,
            String collection,
            String query,
            int requestedLimit,
            KnowledgeApplicability applicability) {
        checkContextCancellation();
        String key = KnowledgeDocumentLookup.requiredKey(query);
        var expense = KnowledgeTravelExpense.forQuestion(query);
        if (!rerankingEnabled()) {
            return retrieve(
                    scope,
                    collection,
                    query,
                    Math.min(properties.getMaxSearchResults(), Math.max(1, requestedLimit)),
                    null,
                    applicability,
                    key,
                    expense,
                    properties.getAnswerFusion());
        }
        String selected = collection(collection);
        var candidates =
                retrieve(
                        scope,
                        selected,
                        query,
                        properties.getReranking().getCandidateLimit(),
                        null,
                        applicability,
                        key,
                        expense,
                        properties.getAnswerFusion());
        java.util.Optional<String> revision;
        synchronized (this) {
            revision = store.revision(scope);
            candidates = checkedResult(scope, selected, candidates, revision, applicability);
        }
        // Host callbacks and remote model calls must never hold the store/index lifecycle lock.
        var original = candidates;
        var ranked =
                KnowledgeReranking.rerank(
                        reranker,
                        original,
                        Math.min(properties.getMaxSearchResults(), Math.max(1, requestedLimit)),
                        properties.getReranking().getMaxInputChars(),
                        () -> {
                            synchronized (this) {
                                checkedResult(scope, selected, original, revision, applicability);
                            }
                        });
        synchronized (this) {
            // Recheck all submitted candidates, not only the winners, after an external callback.
            checkedResult(scope, selected, original, revision, applicability);
            checkContextCancellation();
            return checkedResult(scope, selected, ranked, revision, applicability);
        }
    }

    private boolean rerankingEnabled() {
        return properties.getReranking().isEnabled() && reranker != null;
    }

    private KnowledgeModels.SearchResult retrieve(
            KnowledgeModels.Scope scope,
            String collection,
            String query,
            int limit,
            String requestedMode,
            KnowledgeApplicability applicability) {
        return retrieve(
                scope,
                collection,
                query,
                limit,
                requestedMode,
                applicability,
                null,
                KnowledgeTravelExpense.ANY,
                KnowledgeProperties.AnswerFusion.RANK);
    }

    private KnowledgeModels.SearchResult retrieve(
            KnowledgeModels.Scope scope,
            String collection,
            String query,
            int limit,
            String requestedMode,
            KnowledgeApplicability applicability,
            String requiredKey,
            KnowledgeTravelExpense expense,
            KnowledgeProperties.AnswerFusion fusion) {
        checkContextCancellation();
        String selected = collection(collection);
        if (query == null || query.isBlank() || query.length() > 512)
            throw badRequest("Knowledge query must contain 1-512 characters");
        String mode = requestedMode == null ? properties.getRetrievalMode() : requestedMode;
        if (!Set.of("auto", "lexical", "hybrid").contains(mode)
                || (requestedMode != null && mode.equals("auto")))
            throw badRequest("Knowledge retrieval mode must be lexical or hybrid");
        boolean hybrid = mode.equals("hybrid") || (mode.equals("auto") && semantic != null);
        if (hybrid && semantic == null)
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "Knowledge hybrid retrieval requires an embedding provider");
        Set<String> queryTerms = terms(query);
        expense.includeAliases(queryTerms);
        KnowledgeModels.SearchResult retrieved;
        java.util.Optional<String> revision = java.util.Optional.empty();
        // Notifications are host callbacks and must run outside store/index lifecycle monitors.
        try (var phase = ExecutionProgress.phase(ExecutionProgress.Stage.RETRIEVAL)) {
            checkContextCancellation();
            var ref = applicability.document();
            // Check access even on cache hits. The document is part of both bounded index keys.
            var pinned = ref == null ? null : selectedDocument(scope, selected, ref);
            if (pinned != null && !applicability.applies(pinned.policy())) {
                retrieved =
                        new KnowledgeModels.SearchResult(
                                hybrid ? "hybrid" : "lexical", query, List.of(), LIMITATIONS);
            } else if (hybrid) {
                int candidates = Math.max(20, limit * 4);
                java.util.function.Predicate<KnowledgeModels.Evidence> exact =
                        requiredKey == null
                                ? evidence -> true
                                : index(scope, selected, ref)
                                        .exactEvidence(
                                                requiredKey,
                                                doc -> applicability.applies(doc.policy()));
                var vectors =
                        semantic.searchSnapshot(
                                scope,
                                selected,
                                query,
                                candidates,
                                () -> documents(scope, selected, ref),
                                prepared -> refreshEmbeddings(scope, prepared),
                                () -> store.revision(scope),
                                evidence ->
                                        applicability.applies(evidence.policy())
                                                && exact.test(evidence)
                                                && expense.matches(
                                                        evidence.text(), evidence.heading()),
                                ref);
                var lexical =
                        index(scope, selected, ref)
                                .search(
                                        queryTerms,
                                        candidates,
                                        document -> applicability.applies(document.policy()),
                                        requiredKey,
                                        expense);
                revision = vectors.revision();
                retrieved =
                        checkedResult(
                                scope,
                                selected,
                                new KnowledgeModels.SearchResult(
                                        "hybrid",
                                        query,
                                        KnowledgeSemanticRetrieval.fuse(
                                                lexical, vectors.evidence(), limit, fusion),
                                        LIMITATIONS),
                                revision,
                                applicability);
            } else {
                retrieved =
                        checkedResult(
                                scope,
                                selected,
                                new KnowledgeModels.SearchResult(
                                        "lexical",
                                        query,
                                        queryTerms.isEmpty()
                                                ? List.of()
                                                : index(scope, selected, ref)
                                                        .search(
                                                                queryTerms,
                                                                limit,
                                                                document ->
                                                                        applicability.applies(
                                                                                document.policy()),
                                                                requiredKey,
                                                                expense),
                                        LIMITATIONS),
                                revision,
                                applicability,
                                true);
            }
            checkContextCancellation();
        }
        // FINISHED is also an external callback; never publish sources it revoked or changed.
        checkContextCancellation();
        return checkedResult(scope, selected, retrieved, revision, applicability, !hybrid);
    }

    /** Expand only current authorized child records; never synthesize a parent as an old child. */
    public synchronized KnowledgeModels.SearchResult expandContext(
            KnowledgeModels.Scope scope,
            String collection,
            KnowledgeModels.SearchResult anchors,
            int requestedLimit) {
        return expandContext(scope, collection, anchors, requestedLimit, null);
    }

    public synchronized KnowledgeModels.SearchResult expandContext(
            KnowledgeModels.Scope scope,
            String collection,
            KnowledgeModels.SearchResult anchors,
            int requestedLimit,
            String asOf) {
        return expandApplicableContextAt(
                scope,
                collection,
                anchors,
                requestedLimit,
                new KnowledgeApplicability(selectedAsOf(asOf), null));
    }

    public synchronized KnowledgeModels.SearchResult expandApplicableContext(
            KnowledgeModels.Scope scope,
            String collection,
            KnowledgeModels.SearchResult anchors,
            int requestedLimit,
            KnowledgeApplicability applicability) {
        Objects.requireNonNull(applicability);
        if (applicability.dayOnly()) {
            return expandContext(scope, collection, anchors, requestedLimit, applicability.asOf());
        }
        return expandApplicableContextAt(scope, collection, anchors, requestedLimit, applicability);
    }

    int answerSourceLimit(int requestedLimit) {
        return Math.min(properties.getMaxSearchResults(), Math.max(1, requestedLimit));
    }

    record DocumentMatch(KnowledgeModels.SearchResult group, Runnable checkRevision) {}

    // Only reuse the built-in retrieval path's existing index. A cache miss or custom
    // host filter must not trigger a second index build or broaden its evidence.
    java.util.Optional<DocumentMatch> documentContext(
            KnowledgeModels.Scope scope,
            String collection,
            KnowledgeModels.SearchResult search,
            KnowledgeApplicability applicability) {
        String key = KnowledgeDocumentLookup.lookupKey(search);
        if (getClass() != KnowledgeService.class
                || !properties.isContextExpansionEnabled()
                || !(store instanceof FileKnowledgeStore)
                || declaredComparison(applicability)
                || key == null) return java.util.Optional.empty();
        checkContextCancellation();
        String selected = collection(collection);
        var revision = store.revision(scope);
        if (revision.isEmpty()) return java.util.Optional.empty();
        CachedIndex cached;
        synchronized (this) {
            cached = indexes.get(new IndexKey(scope, selected, applicability.document()));
        }
        if (cached == null || !revision.get().equals(cached.revision()))
            return java.util.Optional.empty();
        var match =
                cached.index()
                        .uniqueMention(key, document -> applicability.applies(document.policy()));
        checkContextCancellation();
        return match.flatMap(document -> KnowledgeDocumentLookup.fromDocument(search, document))
                .map(
                        result ->
                                new DocumentMatch(
                                        checkedResult(
                                                scope, selected, result, revision, applicability),
                                        () -> {
                                            checkContextCancellation();
                                            if (!revision.equals(store.revision(scope)))
                                                throw searchChanged();
                                        }));
    }

    private KnowledgeModels.SearchResult expandApplicableContextAt(
            KnowledgeModels.Scope scope,
            String collection,
            KnowledgeModels.SearchResult anchors,
            int requestedLimit,
            KnowledgeApplicability applicability) {
        checkContextCancellation();
        String selected = collection(collection);
        var revision = store.revision(scope);
        var checked = checkedResult(scope, selected, anchors, revision, applicability);
        int limit = answerSourceLimit(requestedLimit);
        var bounded =
                new KnowledgeModels.SearchResult(
                        checked.retrievalMode(),
                        checked.query(),
                        checked.evidence().stream().limit(limit).toList(),
                        checked.limitations());
        if (!properties.isContextExpansionEnabled() || bounded.evidence().isEmpty()) return bounded;
        var current =
                bounded.evidence().stream()
                        .map(KnowledgeModels.Evidence::documentId)
                        .distinct()
                        .map(
                                id ->
                                        store.get(scope, id)
                                                .orElseThrow(KnowledgeService::searchChanged))
                        .filter(document -> document.collection().equals(selected))
                        .toList();
        var expanded = KnowledgeContextSelector.expand(bounded, current, limit);
        if (declaredComparison(applicability)) {
            Map<EvidenceKey, KnowledgeModels.Evidence> retained = new LinkedHashMap<>();
            if (limit == 1) {
                bounded.evidence().stream()
                        .filter(
                                source ->
                                        source.policy().audience() == KnowledgePolicy.Audience.ALL)
                        .findFirst()
                        .ifPresent(source -> appendEvidence(retained, source, limit));
            }
            for (var audience :
                    List.of(
                            KnowledgePolicy.Audience.PROBATION,
                            KnowledgePolicy.Audience.PERMANENT)) {
                bounded.evidence().stream()
                        .filter(
                                source ->
                                        source.policy().audience() == audience
                                                || source.policy().audience()
                                                        == KnowledgePolicy.Audience.ALL)
                        .findFirst()
                        .ifPresent(source -> appendEvidence(retained, source, limit));
            }
            var expandedKeys =
                    expanded.evidence().stream()
                            .map(EvidenceKey::of)
                            .collect(java.util.stream.Collectors.toSet());
            boolean restoredAnchor =
                    retained.keySet().stream().anyMatch(key -> !expandedKeys.contains(key));
            for (var evidence : expanded.evidence()) appendEvidence(retained, evidence, limit);
            for (var evidence : bounded.evidence()) appendEvidence(retained, evidence, limit);
            Set<String> limitations = new LinkedHashSet<>(expanded.limitations());
            if (restoredAnchor) limitations.add(COMPARISON_CONTEXT_LIMITATION);
            if (!comparisonCovered(List.copyOf(retained.values())))
                limitations.add(COMPARISON_LIMITATION);
            expanded =
                    new KnowledgeModels.SearchResult(
                            expanded.retrievalMode(),
                            expanded.query(),
                            List.copyOf(retained.values()),
                            List.copyOf(limitations));
        }
        checkContextCancellation();
        return checkedResult(scope, selected, expanded, revision, applicability);
    }

    /** Recheck sources immediately before model submission and before returning its answer. */
    public synchronized void validateEvidence(
            KnowledgeModels.Scope scope,
            String collection,
            List<KnowledgeModels.Evidence> evidence) {
        validateEvidence(scope, collection, evidence, null);
    }

    public synchronized void validateEvidence(
            KnowledgeModels.Scope scope,
            String collection,
            List<KnowledgeModels.Evidence> evidence,
            String asOf) {
        validateApplicableEvidenceAt(
                scope, collection, evidence, new KnowledgeApplicability(selectedAsOf(asOf), null));
    }

    public synchronized void validateApplicableEvidence(
            KnowledgeModels.Scope scope,
            String collection,
            List<KnowledgeModels.Evidence> evidence,
            KnowledgeApplicability applicability) {
        Objects.requireNonNull(applicability);
        if (applicability.dayOnly()) {
            validateEvidence(scope, collection, evidence, applicability.asOf());
            return;
        }
        validateApplicableEvidenceAt(scope, collection, evidence, applicability);
    }

    private void validateApplicableEvidenceAt(
            KnowledgeModels.Scope scope,
            String collection,
            List<KnowledgeModels.Evidence> evidence,
            KnowledgeApplicability applicability) {
        checkContextCancellation();
        checkedResult(
                scope,
                collection(collection),
                new KnowledgeModels.SearchResult("lexical", "", evidence, List.of()),
                store.revision(scope),
                applicability);
        checkContextCancellation();
    }

    static void checkContextCancellation() {
        var control = com.aiassistant.execution.TaskExecutionControl.current();
        if (control != null) control.check();
        if (Thread.currentThread().isInterrupted())
            throw new java.util.concurrent.CancellationException("Knowledge context cancelled");
    }

    private synchronized KnowledgeModels.Document selectedDocument(
            KnowledgeModels.Scope scope, String collection, KnowledgeDocumentRef reference) {
        checkContextCancellation();
        var read = store.get(scope, reference.id());
        checkContextCancellation();
        var current =
                read.filter(
                                document ->
                                        document.collection().equals(collection)
                                                && reference.id().equals(document.id()))
                        .orElseThrow(KnowledgeService::notFound);
        if (!reference.matches(current))
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Knowledge document version changed. Select the current version before asking again.");
        return current;
    }

    private synchronized List<KnowledgeModels.Document> documents(
            KnowledgeModels.Scope scope, String collection, KnowledgeDocumentRef reference) {
        if (reference != null) return List.of(selectedDocument(scope, collection, reference));
        return store.list(scope).stream()
                .filter(document -> document.collection().equals(collection))
                .toList();
    }

    private synchronized void refreshEmbeddings(
            KnowledgeModels.Scope scope, KnowledgeModels.Document prepared) {
        var current = store.get(scope, prepared.id()).orElseThrow(KnowledgeService::searchChanged);
        if (!sameSource(current, prepared)) throw searchChanged();
        store.save(scope, withEmbeddings(current, prepared.embeddings(), null));
        invalidate(scope);
    }

    private KnowledgeModels.SearchResult checkedResult(
            KnowledgeModels.Scope scope,
            String collection,
            KnowledgeModels.SearchResult result,
            java.util.Optional<String> revision,
            KnowledgeApplicability applicability) {
        return checkedResult(scope, collection, result, revision, applicability, false);
    }

    private synchronized KnowledgeModels.SearchResult checkedResult(
            KnowledgeModels.Scope scope,
            String collection,
            KnowledgeModels.SearchResult result,
            java.util.Optional<String> revision,
            KnowledgeApplicability applicability,
            boolean directLexicalLookup) {
        checkContextCancellation();
        var ref = applicability.document();
        var pinned = ref == null ? null : selectedDocument(scope, collection, ref);
        if (ref != null && result.evidence().stream().anyMatch(e -> !ref.matches(e)))
            throw searchChanged();
        if (revision.isPresent() && !revision.equals(store.revision(scope))) throw searchChanged();
        Set<String> limitations = new LinkedHashSet<>();
        Set<String> policyKeys = new LinkedHashSet<>();
        boolean omittedLimitations = false;
        boolean undeclaredAudience =
                result.limitations().contains(KnowledgeEmployeeAudience.UNDECLARED_LIMITATION);
        for (String limitation : result.limitations()) {
            if (OMITTED_LIMITATIONS.equals(limitation)) omittedLimitations = true;
            else if (limitations.contains(limitation)) continue;
            else if (limitations.size() < 63) limitations.add(limitation);
            else omittedLimitations = true;
        }
        // Host stores may reauthorize each get. Only the built-in file store can reuse a
        // document within this check. Direct lexical lookup has no scope revision here:
        // read both ends of a run of adjacent chunks and compare the complete source.
        // Never carry a document across the RETRIEVAL finished callback.
        boolean reuseAdjacent = store instanceof FileKnowledgeStore && revision.isPresent();
        boolean checkEndpoints =
                directLexicalLookup && !reuseAdjacent && store instanceof FileKnowledgeStore;
        KnowledgeModels.Document current = null;
        var sources = result.evidence();
        for (int i = 0; i < sources.size(); i++) {
            checkContextCancellation();
            var evidence = sources.get(i);
            String documentId = evidence.documentId();
            if (documentId == null || documentId.isBlank()) throw searchChanged();
            boolean adjacent = current != null && documentId.equals(current.id());
            // Older unstructured files may have no digest. Retain per-chunk reads for them.
            boolean sameRun =
                    checkEndpoints
                            && adjacent
                            && current.contentHash() != null
                            && !current.contentHash().isBlank();
            boolean interior =
                    sameRun
                            && i + 1 < sources.size()
                            && documentId.equals(sources.get(i + 1).documentId());
            if (i == 0 && pinned != null && store instanceof FileKnowledgeStore) {
                // Selection already read exactly this version within the current validation.
                current = pinned;
            } else if (!interior && !(reuseAdjacent && adjacent)) {
                var read =
                        store.get(scope, documentId).orElseThrow(KnowledgeService::searchChanged);
                checkContextCancellation();
                if (sameRun && !sameSource(current, read)) throw searchChanged();
                current = read;
            }
            if (!documentId.equals(current.id())
                    || current.version() != evidence.version()
                    || !current.collection().equals(collection)
                    || !current.sourceName().equals(evidence.sourceName())
                    || !Objects.equals(current.policy(), evidence.policy())
                    || !applicability.applies(current.policy())
                    || current.chunks().stream()
                            .noneMatch(
                                    chunk ->
                                            chunk.id().equals(evidence.chunkId())
                                                    && chunk.charStart() == evidence.charStart()
                                                    && chunk.charEnd() == evidence.charEnd()
                                                    && chunk.heading().equals(evidence.heading())
                                                    && chunk.text().equals(evidence.text()))
                    || !Objects.equals(
                            evidence.location(),
                            KnowledgeSourceStructure.location(
                                    current, evidence.charStart(), evidence.charEnd())))
                throw searchChanged();
            if (current.policy() != null) policyKeys.add(current.policy().key());
            if (applicability.audience() != null
                    && (current.policy() == null || current.policy().audience() == null)) {
                undeclaredAudience = true;
            }
            if (current.structure() != null) {
                for (String limitation : current.structure().limitations()) {
                    if (limitations.contains(limitation)) continue;
                    if (limitations.size() < 63) limitations.add(limitation);
                    else omittedLimitations = true;
                }
            }
        }
        if (undeclaredAudience
                && !limitations.contains(KnowledgeEmployeeAudience.UNDECLARED_LIMITATION)) {
            if (limitations.size() == 63) {
                String last = null;
                for (String limitation : limitations) last = limitation;
                limitations.remove(last);
                omittedLimitations = true;
            }
            limitations.add(KnowledgeEmployeeAudience.UNDECLARED_LIMITATION);
        }
        if (omittedLimitations) limitations.add(OMITTED_LIMITATIONS);
        if (!policyKeys.isEmpty()) {
            // Unknown audience declarations still overlap explicit cohorts. Candidate eligibility
            // and effective-start-year filters must never hide an active same-key conflict.
            var conflictApplicability =
                    new KnowledgeApplicability(
                            applicability.asOf(), null, applicability.audience());
            Map<String, List<KnowledgePolicy>> applicable = new LinkedHashMap<>();
            for (var document : store.list(scope)) {
                checkContextCancellation();
                var policy = document.policy();
                if (document.collection().equals(collection)
                        && policy != null
                        && policyKeys.contains(policy.key())
                        && conflictApplicability.applies(policy)) {
                    var sameKey =
                            applicable.computeIfAbsent(policy.key(), ignored -> new ArrayList<>());
                    if (sameKey.stream()
                            .anyMatch(
                                    prior ->
                                            KnowledgeApplicability.overlappingAudiences(
                                                    prior, policy))) {
                        throw new KnowledgePolicyConflictException();
                    }
                    sameKey.add(policy);
                }
            }
        }
        if (revision.isPresent() && !revision.equals(store.revision(scope))) throw searchChanged();
        checkContextCancellation();
        return new KnowledgeModels.SearchResult(
                result.retrievalMode(),
                result.query(),
                result.evidence(),
                List.copyOf(limitations));
    }

    private String selectedAsOf(String asOf) {
        try {
            return asOf == null
                    ? LocalDate.now(ZoneId.of(properties.getBusinessTimezone())).toString()
                    : KnowledgePolicy.selectedAsOf(asOf);
        } catch (IllegalArgumentException ex) {
            throw badRequest("Knowledge asOf must be a valid YYYY-MM-DD date");
        }
    }

    private KnowledgeLexicalIndex index(
            KnowledgeModels.Scope scope, String collection, KnowledgeDocumentRef ref) {
        var control = com.aiassistant.execution.TaskExecutionControl.current();
        if (control == null) return indexLegacy(scope, collection, ref);
        control.check();
        var key = new IndexKey(scope, collection, ref);
        var revision = store.revision(scope);
        control.check();
        var initialRevision = revision;
        var cachedIndex = new java.util.concurrent.atomic.AtomicReference<KnowledgeLexicalIndex>();
        control.commit(
                () -> {
                    synchronized (this) {
                        control.check();
                        var cached = indexes.get(key);
                        if (initialRevision.isPresent()
                                && cached != null
                                && cached.revision().equals(initialRevision.get()))
                            cachedIndex.set(cached.index());
                    }
                });
        if (cachedIndex.get() != null) return cachedIndex.get();
        for (int attempt = 0; attempt < 2; attempt++) {
            control.check();
            var documents =
                    ref == null
                            ? store.list(scope)
                            : List.of(selectedDocument(scope, collection, ref));
            control.check();
            var built = new KnowledgeLexicalIndex(documents, collection);
            control.check();
            var after = store.revision(scope);
            control.check();
            if (revision.isPresent() && !revision.equals(after)) {
                revision = after;
                continue;
            }
            var acceptedRevision = revision;
            long maxCachedChars = properties.getMaxCachedIndexChars();
            control.check();
            int maxCachedIndexes = properties.getMaxCachedIndexes();
            control.check();
            control.commit(
                    () -> {
                        synchronized (this) {
                            control.check();
                            var old = indexes.remove(key);
                            if (old != null) cachedChars -= old.index().chars();
                            if (acceptedRevision.isPresent() && built.chars() <= maxCachedChars) {
                                while (!indexes.isEmpty()
                                        && (indexes.size() >= maxCachedIndexes
                                                || cachedChars + built.chars() > maxCachedChars)) {
                                    var first = indexes.entrySet().iterator();
                                    cachedChars -= first.next().getValue().index().chars();
                                    first.remove();
                                }
                                indexes.put(key, new CachedIndex(acceptedRevision.get(), built));
                                cachedChars += built.chars();
                            }
                        }
                    });
            return built;
        }
        throw searchChanged();
    }

    private synchronized KnowledgeLexicalIndex indexLegacy(
            KnowledgeModels.Scope scope, String collection, KnowledgeDocumentRef ref) {
        var key = new IndexKey(scope, collection, ref);
        var revision = store.revision(scope);
        var cached = indexes.get(key);
        if (revision.isPresent() && cached != null && cached.revision().equals(revision.get()))
            return cached.index();
        for (int attempt = 0; attempt < 2; attempt++) {
            var built =
                    new KnowledgeLexicalIndex(
                            ref == null
                                    ? store.list(scope)
                                    : List.of(selectedDocument(scope, collection, ref)),
                            collection);
            var after = store.revision(scope);
            if (revision.isPresent() && !revision.equals(after)) {
                revision = after;
                continue;
            }
            if (cached != null) {
                indexes.remove(key);
                cachedChars -= cached.index().chars();
                cached = null;
            }
            if (revision.isPresent() && built.chars() <= properties.getMaxCachedIndexChars()) {
                while (!indexes.isEmpty()
                        && (indexes.size() >= properties.getMaxCachedIndexes()
                                || cachedChars + built.chars()
                                        > properties.getMaxCachedIndexChars())) {
                    var first = indexes.entrySet().iterator();
                    var removed = first.next();
                    cachedChars -= removed.getValue().index().chars();
                    first.remove();
                }
                indexes.put(key, new CachedIndex(revision.get(), built));
                cachedChars += built.chars();
            }
            return built;
        }
        throw new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "Knowledge documents changed during index refresh; retry the request");
    }

    private void invalidate(KnowledgeModels.Scope scope) {
        if (semantic != null) semantic.invalidate(scope);
        indexes.entrySet()
                .removeIf(
                        entry -> {
                            if (!entry.getKey().scope().equals(scope)) return false;
                            cachedChars -= entry.getValue().index().chars();
                            return true;
                        });
    }

    synchronized JobPlan plan(
            KnowledgeModels.Scope scope, String collection, String source, String replaceId) {
        return plan(scope, collection, source, replaceId, null);
    }

    synchronized JobPlan plan(
            KnowledgeModels.Scope scope,
            String collection,
            String source,
            String replaceId,
            KnowledgePolicy policy) {
        String selected = collection(collection);
        if (replaceId == null || replaceId.isBlank())
            return new JobPlan(
                    UUID.randomUUID().toString(), 0, selected, sourceName(source), policy);
        var previous = store.get(scope, replaceId).orElseThrow(KnowledgeService::notFound);
        if (!previous.collection().equals(selected)) throw notFound();
        return new JobPlan(
                previous.id(),
                previous.version(),
                selected,
                sourceName(source),
                KnowledgePolicy.replacement(previous.policy(), policy));
    }

    KnowledgeModels.DocumentSummary commitJob(
            KnowledgeModels.Scope scope,
            JobPlan plan,
            String text,
            String jobId,
            java.util.function.Consumer<KnowledgeModels.DocumentSummary> committed) {
        return commitPrepared(prepareJob(scope, plan, text, jobId), committed);
    }

    PreparedIngestion prepareJob(
            KnowledgeModels.Scope scope, JobPlan plan, String text, String jobId) {
        return prepareStructuredJob(scope, plan, hostText(text), jobId);
    }

    PreparedIngestion prepareStructuredJob(
            KnowledgeModels.Scope scope,
            JobPlan plan,
            KnowledgeSourceStructure structure,
            String jobId) {
        return prepareIngestion(
                scope,
                plan.collection(),
                plan.sourceName(),
                structure,
                plan.expectedVersion() == 0 ? null : plan.documentId(),
                jobId,
                plan,
                plan.policy());
    }

    synchronized KnowledgeModels.DocumentSummary recoverJob(
            KnowledgeModels.Scope scope, JobPlan plan, String hash, String jobId) {
        return recoverStructuredJob(scope, plan, hash, null, jobId);
    }

    synchronized KnowledgeModels.DocumentSummary recoverStructuredJob(
            KnowledgeModels.Scope scope,
            JobPlan plan,
            String hash,
            String structureDigest,
            String jobId) {
        if (hash == null) return null;
        return store.list(scope).stream()
                .filter(
                        document ->
                                document.collection().equals(plan.collection())
                                        && document.sourceName().equals(plan.sourceName())
                                        && document.contentHash().equals(hash)
                                        && Objects.equals(document.policy(), plan.policy())
                                        && Objects.equals(
                                                structureDigest,
                                                document.structure() == null
                                                        ? null
                                                        : document.structure().structureDigest())
                                        && jobId.equals(document.lastIngestionId())
                                        && (plan.expectedVersion() == 0
                                                || (document.id().equals(plan.documentId())
                                                        && (document.version()
                                                                        == plan.expectedVersion()
                                                                                + 1
                                                                || document.version()
                                                                        == plan
                                                                                .expectedVersion()))))
                .map(KnowledgeModels.Document::summary)
                .findFirst()
                .orElse(null);
    }

    record JobPlan(
            String documentId,
            int expectedVersion,
            String collection,
            String sourceName,
            KnowledgePolicy policy) {
        JobPlan(String documentId, int expectedVersion, String collection, String sourceName) {
            this(documentId, expectedVersion, collection, sourceName, null);
        }
    }

    record PreparedIngestion(
            KnowledgeModels.Scope scope,
            KnowledgeModels.Document document,
            KnowledgeModels.Document previous,
            String ingestionId) {}

    private record IndexKey(
            KnowledgeModels.Scope scope, String collection, KnowledgeDocumentRef document) {}

    private record CachedIndex(String revision, KnowledgeLexicalIndex index) {}

    private record EvidenceKey(String documentId, int version, String chunkId) {
        static EvidenceKey of(KnowledgeModels.Evidence evidence) {
            return new EvidenceKey(evidence.documentId(), evidence.version(), evidence.chunkId());
        }
    }

    static Set<String> terms(String text) {
        return new LinkedHashSet<>(frequencies(text).keySet());
    }

    static Map<String, Integer> frequencies(String text) {
        Map<String, Integer> result = new LinkedHashMap<>();
        var matcher = TERMS.matcher(canonical(text));
        while (matcher.find()) {
            String token = matcher.group();
            if (STOP_TERMS.contains(token)) continue;
            int[] points = token.codePoints().toArray();
            if (Character.UnicodeScript.of(points[0]) == Character.UnicodeScript.HAN
                    && points.length > 1) {
                for (int i = 0; i < points.length - 1; i++)
                    result.merge(new String(points, i, 2), 1, Integer::sum);
            } else if (token.length() <= 128) {
                result.merge(token, 1, Integer::sum);
            }
        }
        return result;
    }

    static String canonical(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    static String collection(String value) {
        String result = value == null || value.isBlank() ? "default" : value.trim();
        if (!result.matches("[a-zA-Z0-9_-]{1,64}"))
            throw badRequest("Invalid knowledge collection");
        return result;
    }

    static String sourceName(String value) {
        String result = value == null ? "uploaded-document" : value.replace('\\', '/');
        result =
                result.substring(result.lastIndexOf('/') + 1)
                        .replaceAll("[\\p{Cntrl}]", "")
                        .strip();
        if (result.isBlank()) result = "uploaded-document";
        if (result.length() <= 240) return result;
        int dot = result.lastIndexOf('.');
        String extension =
                dot >= 0 && result.substring(dot).matches("\\.[a-zA-Z0-9]{1,12}")
                        ? result.substring(dot)
                        : "";
        int end = 240 - extension.length();
        if (Character.isHighSurrogate(result.charAt(end - 1))) end--;
        return result.substring(0, end) + extension;
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Knowledge document not found");
    }

    private static ResponseStatusException changed() {
        return new ResponseStatusException(
                HttpStatus.CONFLICT, "Knowledge document changed during ingestion");
    }

    private static ResponseStatusException searchChanged() {
        return new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "Knowledge documents changed during search; retry the request");
    }
}
