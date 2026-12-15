package com.aiassistant.knowledge;

import com.aiassistant.service.ExtractionLimitException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

/**
 * Bounded durable single-node ingestion. Cancellation and document commit have one linearization
 * lock.
 */
public final class KnowledgeIngestionService implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(KnowledgeIngestionService.class);
    private final KnowledgeProperties properties;
    private final KnowledgeService knowledge;
    private final FileKnowledgeJobStore store;
    private final ThreadPoolExecutor executor;
    private final Map<String, Task> tasks = new LinkedHashMap<>();
    private boolean closed;

    public KnowledgeIngestionService(KnowledgeProperties properties, KnowledgeService knowledge) {
        this(properties, knowledge, new FileKnowledgeJobStore(properties, new ObjectMapper()));
    }

    KnowledgeIngestionService(
            KnowledgeProperties properties,
            KnowledgeService knowledge,
            FileKnowledgeJobStore store) {
        properties.validate();
        this.properties = properties;
        this.knowledge = knowledge;
        this.store = store;
        AtomicInteger sequence = new AtomicInteger();
        executor =
                new ThreadPoolExecutor(
                        properties.getIngestionWorkers(),
                        properties.getIngestionWorkers(),
                        0,
                        TimeUnit.SECONDS,
                        new ArrayBlockingQueue<>(properties.getIngestionQueueCapacity()),
                        runnable -> {
                            Thread thread =
                                    new Thread(
                                            runnable,
                                            "knowledge-ingest-" + sequence.incrementAndGet());
                            thread.setDaemon(true);
                            return thread;
                        },
                        new ThreadPoolExecutor.AbortPolicy());
        for (var stored : store.load()) {
            Task task = new Task(stored);
            if (!task.state().terminal()) {
                var recovered =
                        task.state() == KnowledgeModels.IngestionState.indexing
                                ? knowledge.recoverStructuredJob(
                                        stored.scope(),
                                        stored.plan(),
                                        stored.extractedHash(),
                                        stored.structureDigest(),
                                        stored.job().id())
                                : null;
                transition(
                        task,
                        recovered == null
                                ? KnowledgeModels.IngestionState.failed
                                : KnowledgeModels.IngestionState.succeeded,
                        recovered,
                        recovered == null
                                ? (task.state() == KnowledgeModels.IngestionState.indexing
                                        ? "commit_uncertain"
                                        : "worker_restarted")
                                : null,
                        stored.extractedHash());
            }
            if (task.state().terminal()) store.removeSource(stored.scope(), stored.job().id());
            tasks.put(key(stored.scope(), stored.job().id()), task);
        }
    }

    public synchronized KnowledgeModels.IngestionJob submit(
            KnowledgeModels.Scope scope,
            String collection,
            MultipartFile file,
            String replaceId,
            String idempotencyKey) {
        return submit(scope, collection, file, replaceId, idempotencyKey, null);
    }

    public synchronized KnowledgeModels.IngestionJob submit(
            KnowledgeModels.Scope scope,
            String collection,
            MultipartFile file,
            String replaceId,
            String idempotencyKey,
            KnowledgePolicy policy) {
        if (closed)
            throw status(HttpStatus.SERVICE_UNAVAILABLE, "Knowledge ingestion worker is stopped");
        String selected = KnowledgeService.collection(collection);
        String name = KnowledgeService.sourceName(file == null ? null : file.getOriginalFilename());
        String replacement = replaceId == null || replaceId.isBlank() ? null : replaceId;
        if (idempotencyKey != null && !idempotencyKey.matches("[a-zA-Z0-9._:-]{1,128}"))
            throw status(HttpStatus.BAD_REQUEST, "Invalid knowledge idempotency key");
        if (file == null || file.isEmpty())
            throw status(HttpStatus.BAD_REQUEST, "Knowledge upload is empty");
        if (file.getSize() > properties.getMaxUploadBytes())
            throw status(HttpStatus.PAYLOAD_TOO_LARGE, "Knowledge upload exceeds size limit");
        byte[] bytes;
        try (InputStream input = file.getInputStream()) {
            bytes = input.readNBytes((int) properties.getMaxUploadBytes() + 1);
        } catch (IOException ex) {
            throw status(HttpStatus.BAD_REQUEST, "Knowledge document cannot be read");
        }
        if (bytes.length == 0) throw status(HttpStatus.BAD_REQUEST, "Knowledge upload is empty");
        if (bytes.length > properties.getMaxUploadBytes())
            throw status(HttpStatus.PAYLOAD_TOO_LARGE, "Knowledge upload exceeds size limit");
        String fingerprint =
                FileKnowledgeStore.hash(
                        selected
                                + "\n"
                                + name
                                + "\n"
                                + replacement
                                + "\n"
                                + digest(bytes)
                                + "\n"
                                + knowledge.ingestionProfile()
                                + policyFingerprint(policy));
        String idempotencyHash =
                idempotencyKey == null ? fingerprint : FileKnowledgeStore.hash(idempotencyKey);
        for (Task task : tasks.values()) {
            var stored = task.stored;
            if (!stored.scope().equals(scope) || !stored.idempotencyHash().equals(idempotencyHash))
                continue;
            if (!stored.fingerprint().equals(fingerprint))
                throw status(
                        HttpStatus.CONFLICT,
                        "Knowledge idempotency key was used for another upload");
            return stored.job();
        }
        var plan = knowledge.plan(scope, selected, name, replacement, policy);
        long active = tasks.values().stream().filter(t -> !t.state().terminal()).count();
        if (active >= properties.getIngestionWorkers() + properties.getIngestionQueueCapacity())
            throw status(HttpStatus.TOO_MANY_REQUESTS, "Knowledge ingestion queue is full");
        evictTerminal();
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        var job =
                new KnowledgeModels.IngestionJob(
                        id,
                        selected,
                        name,
                        replacement,
                        KnowledgeModels.IngestionState.queued,
                        now,
                        now,
                        null,
                        null);
        Task task =
                new Task(
                        new FileKnowledgeJobStore.StoredJob(
                                scope, job, plan, fingerprint, idempotencyHash, null));
        try {
            store.spool(scope, id, bytes);
            store.save(task.stored);
            tasks.put(key(scope, id), task);
            task.future =
                    new FutureTask<>(
                            () -> {
                                run(task);
                                return null;
                            });
            executor.execute(task.future);
        } catch (RejectedExecutionException ex) {
            tasks.remove(key(scope, id));
            cleanupSubmission(task);
            throw status(HttpStatus.TOO_MANY_REQUESTS, "Knowledge ingestion queue is full");
        } catch (RuntimeException ex) {
            tasks.remove(key(scope, id));
            cleanupSubmission(task);
            throw ex;
        }
        return job;
    }

    public synchronized List<KnowledgeModels.IngestionJob> list(
            KnowledgeModels.Scope scope, String collection) {
        String selected = KnowledgeService.collection(collection);
        return tasks.values().stream()
                .map(task -> task.stored)
                .filter(
                        stored ->
                                stored.scope().equals(scope)
                                        && stored.job().collection().equals(selected))
                .map(FileKnowledgeJobStore.StoredJob::job)
                .sorted(Comparator.comparing(KnowledgeModels.IngestionJob::createdAt).reversed())
                .toList();
    }

    public synchronized KnowledgeModels.IngestionJob get(KnowledgeModels.Scope scope, String id) {
        return task(scope, id).stored.job();
    }

    public synchronized KnowledgeModels.IngestionJob cancel(
            KnowledgeModels.Scope scope, String id) {
        Task task = task(scope, id);
        if (!task.state().terminal()) {
            RuntimeException failure = null;
            try {
                transition(
                        task,
                        KnowledgeModels.IngestionState.cancelled,
                        null,
                        null,
                        task.stored.extractedHash());
            } catch (RuntimeException ex) {
                failure = ex;
            }
            if (task.future != null) {
                task.future.cancel(true);
                executor.remove(task.future);
            }
            try {
                store.removeSource(scope, id);
            } catch (RuntimeException ex) {
                if (failure == null) failure = ex;
            }
            if (failure != null) throw failure;
        }
        return task.stored.job();
    }

    private void run(Task task) {
        try {
            synchronized (this) {
                if (task.state().terminal()) return;
                transition(task, KnowledgeModels.IngestionState.parsing, null, null, null);
            }
            var stored = task.stored;
            byte[] bytes = store.source(stored.scope(), stored.job().id());
            var parsed =
                    knowledge.extractDocument(
                            new Upload(stored.job().sourceName(), bytes),
                            () -> {
                                if (task.state().terminal()
                                        || Thread.currentThread().isInterrupted())
                                    throw new java.util.concurrent.CancellationException(
                                            "Knowledge ingestion cancelled");
                            });
            var structure = knowledge.sourceStructure(parsed);
            synchronized (this) {
                if (task.state().terminal() || Thread.currentThread().isInterrupted()) return;
                String hash = FileKnowledgeStore.hash(structure.normalizedText());
                transition(
                        task,
                        KnowledgeModels.IngestionState.indexing,
                        null,
                        null,
                        hash,
                        structure.structureDigest());
            }
            // Chunk preparation and remote embedding must not hold the lifecycle lock. A provider
            // may ignore interrupts; the final check still prevents a cancelled job from
            // committing.
            var prepared =
                    knowledge.prepareStructuredJob(
                            stored.scope(), stored.plan(), structure, stored.job().id());
            synchronized (this) {
                if (task.state().terminal() || Thread.currentThread().isInterrupted()) return;
                knowledge.commitPrepared(
                        prepared,
                        result ->
                                transition(
                                        task,
                                        KnowledgeModels.IngestionState.succeeded,
                                        result,
                                        null,
                                        task.stored.extractedHash()));
            }
        } catch (Exception ex) {
            synchronized (this) {
                if (!task.state().terminal()) {
                    String code = failureCode(ex);
                    try {
                        transition(
                                task,
                                KnowledgeModels.IngestionState.failed,
                                null,
                                code,
                                task.stored.extractedHash());
                    } catch (RuntimeException journalFailure) {
                        log.warn("Knowledge ingestion journal update failed");
                    }
                    log.warn("Knowledge ingestion failed (code={})", code);
                }
            }
        } finally {
            synchronized (this) {
                if (task.state().terminal()) {
                    try {
                        store.removeSource(task.stored.scope(), task.stored.job().id());
                    } catch (RuntimeException ex) {
                        log.warn("Knowledge ingestion source cleanup failed");
                    }
                }
            }
        }
    }

    private void transition(
            Task task,
            KnowledgeModels.IngestionState state,
            KnowledgeModels.DocumentSummary document,
            String failure,
            String extractedHash) {
        transition(task, state, document, failure, extractedHash, task.stored.structureDigest());
    }

    private void transition(
            Task task,
            KnowledgeModels.IngestionState state,
            KnowledgeModels.DocumentSummary document,
            String failure,
            String extractedHash,
            String structureDigest) {
        var previous = task.stored;
        var job = previous.job();
        var updated =
                new KnowledgeModels.IngestionJob(
                        job.id(),
                        job.collection(),
                        job.sourceName(),
                        job.replaceId(),
                        state,
                        job.createdAt(),
                        Instant.now().toString(),
                        document,
                        failure);
        var stored =
                new FileKnowledgeJobStore.StoredJob(
                        previous.scope(),
                        updated,
                        previous.plan(),
                        previous.fingerprint(),
                        previous.idempotencyHash(),
                        extractedHash,
                        structureDigest);
        try {
            store.save(stored);
        } catch (RuntimeException ex) {
            if (state == KnowledgeModels.IngestionState.succeeded) {
                // The document write happened, but the durable job outcome is not confirmed.
                // Preserve the known result and expose uncertainty even if later mutations remove
                // the document's commit marker before restart.
                var uncertain =
                        new KnowledgeModels.IngestionJob(
                                job.id(),
                                job.collection(),
                                job.sourceName(),
                                job.replaceId(),
                                KnowledgeModels.IngestionState.failed,
                                job.createdAt(),
                                Instant.now().toString(),
                                document,
                                "commit_uncertain");
                task.stored =
                        new FileKnowledgeJobStore.StoredJob(
                                previous.scope(),
                                uncertain,
                                previous.plan(),
                                previous.fingerprint(),
                                previous.idempotencyHash(),
                                extractedHash,
                                structureDigest);
                try {
                    store.save(task.stored);
                } catch (RuntimeException ignored) {
                    log.warn("Knowledge ingestion commit outcome requires recovery");
                }
                return;
            }
            if (state.terminal()) task.stored = stored;
            throw ex;
        }
        task.stored = stored;
    }

    private void cleanupSubmission(Task task) {
        try {
            store.remove(task.stored);
        } catch (RuntimeException ex) {
            log.warn("Knowledge ingestion rejected-upload cleanup failed");
        }
    }

    private Task task(KnowledgeModels.Scope scope, String id) {
        FileKnowledgeJobStore.validateId(id);
        Task result = tasks.get(key(scope, id));
        if (result == null) throw status(HttpStatus.NOT_FOUND, "Knowledge ingestion not found");
        return result;
    }

    private void evictTerminal() {
        if (tasks.size() < properties.getMaxRetainedJobs()) return;
        var oldest =
                tasks.entrySet().stream()
                        .filter(entry -> entry.getValue().state().terminal())
                        .min(
                                Comparator.comparing(
                                        entry -> entry.getValue().stored.job().updatedAt()));
        if (oldest.isEmpty())
            throw status(HttpStatus.TOO_MANY_REQUESTS, "Knowledge ingestion queue is full");
        store.remove(oldest.get().getValue().stored);
        tasks.remove(oldest.get().getKey());
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        for (Task task : tasks.values()) {
            if (!task.state().terminal()) {
                try {
                    cancel(task.stored.scope(), task.stored.job().id());
                } catch (RuntimeException ex) {
                    log.warn("Knowledge ingestion shutdown journal update failed");
                }
            }
        }
        executor.shutdownNow();
    }

    boolean awaitStopped(long timeout, TimeUnit unit) throws InterruptedException {
        return executor.awaitTermination(timeout, unit);
    }

    private static String key(KnowledgeModels.Scope scope, String id) {
        return FileKnowledgeStore.hash(scope.tenantId())
                + ":"
                + FileKnowledgeStore.hash(scope.userId())
                + ":"
                + id;
    }

    private static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String policyFingerprint(KnowledgePolicy policy) {
        if (policy == null) return "";
        // A canonical JSON tuple is unambiguous even when a key contains separators.
        try {
            if (policy.audience() != null) {
                return "\npolicy-v2:"
                        + new ObjectMapper()
                                .writeValueAsString(
                                        new String[] {
                                            policy.key(),
                                            policy.effectiveFrom(),
                                            policy.effectiveUntil(),
                                            policy.audience().value()
                                        });
            }
            // Preserve historical request fingerprints and journal replay byte for byte.
            return "\npolicy-v1:"
                    + new ObjectMapper()
                            .writeValueAsString(
                                    new String[] {
                                        policy.key(),
                                        policy.effectiveFrom(),
                                        policy.effectiveUntil()
                                    });
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException("Knowledge policy cannot be serialized", ex);
        }
    }

    private static String failureCode(Exception ex) {
        if (ex instanceof ExtractionLimitException) return "resource_limit";
        if (ex instanceof ResponseStatusException status) {
            return switch (status.getStatusCode().value()) {
                case 409, 404 -> "document_changed";
                case 413 -> "resource_limit";
                case 502, 504 -> "embedding_failed";
                case 503 -> "storage_unavailable";
                default -> "invalid_document";
            };
        }
        if (ex instanceof IllegalStateException) return "parser_unavailable";
        return "invalid_document";
    }

    private static ResponseStatusException status(HttpStatus status, String reason) {
        return new ResponseStatusException(status, reason);
    }

    private static final class Task {
        private volatile FileKnowledgeJobStore.StoredJob stored;
        private FutureTask<Void> future;

        private Task(FileKnowledgeJobStore.StoredJob stored) {
            this.stored = stored;
        }

        private KnowledgeModels.IngestionState state() {
            return stored.job().state();
        }
    }

    private record Upload(String filename, byte[] bytes) implements MultipartFile {
        public String getName() {
            return "file";
        }

        public String getOriginalFilename() {
            return filename;
        }

        public String getContentType() {
            return "application/octet-stream";
        }

        public boolean isEmpty() {
            return bytes.length == 0;
        }

        public long getSize() {
            return bytes.length;
        }

        public byte[] getBytes() {
            return bytes;
        }

        public InputStream getInputStream() {
            return new ByteArrayInputStream(bytes);
        }

        public void transferTo(File destination) throws IOException {
            Files.write(destination.toPath(), bytes);
        }
    }
}
