package com.aiassistant.knowledge;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Atomic local job journal and temporary upload spool. No user-controlled value becomes a path. */
final class FileKnowledgeJobStore {
    private final Path root;
    private final KnowledgeProperties properties;
    private final ObjectMapper mapper;

    FileKnowledgeJobStore(KnowledgeProperties properties, ObjectMapper mapper) {
        properties.validate();
        this.properties = properties;
        this.mapper = mapper;
        try {
            Path configured = Path.of(properties.getDirectory()).toAbsolutePath().normalize();
            Files.createDirectories(configured);
            Path parent = configured.toRealPath();
            root = parent.resolve(".jobs");
            if (Files.isSymbolicLink(root)) throw unavailable();
            Files.createDirectories(root);
        } catch (IOException ex) {
            throw unavailable();
        }
    }

    List<StoredJob> load() {
        try (var files = Files.walk(root, 3)) {
            List<Path> paths =
                    files.limit((long) properties.getMaxRetainedJobs() * 4 + 512).toList();
            if (paths.size() >= (long) properties.getMaxRetainedJobs() * 4 + 512)
                throw unavailable();
            List<StoredJob> records = new ArrayList<>();
            for (Path file : paths) {
                if (Files.isSymbolicLink(file)) throw unavailable();
                if (!file.getFileName().toString().endsWith(".json")) continue;
                if (!Files.isRegularFile(file) || Files.size(file) > 16_384) throw unavailable();
                StoredJob record = mapper.readValue(Files.readAllBytes(file), StoredJob.class);
                if (record.scope() == null
                        || record.job() == null
                        || record.plan() == null
                        || record.job().state() == null
                        || record.fingerprint() == null
                        || record.idempotencyHash() == null
                        || record.job().createdAt() == null
                        || record.job().updatedAt() == null
                        || !file.equals(path(record.scope(), record.job().id(), ".json")))
                    throw unavailable();
                records.add(record);
                if (records.size() > properties.getMaxRetainedJobs()) throw unavailable();
            }
            // A crash between spooling and journaling must not retain uploaded source bytes
            // forever.
            for (Path file : paths) {
                String name = file.getFileName().toString();
                if (name.endsWith(".tmp")
                        || (name.endsWith(".source")
                                && !Files.exists(
                                        file.resolveSibling(name.replace(".source", ".json")))))
                    Files.deleteIfExists(file);
            }
            return List.copyOf(records);
        } catch (IOException | IllegalArgumentException ex) {
            throw unavailable();
        }
    }

    void save(StoredJob job) {
        Path file = path(job.scope(), job.job().id(), ".json");
        Path temporary = null;
        try {
            byte[] bytes = mapper.writeValueAsBytes(job);
            if (bytes.length > 16_384) throw unavailable();
            Files.createDirectories(file.getParent());
            path(job.scope(), job.job().id(), ".json");
            temporary = Files.createTempFile(file.getParent(), ".job-", ".tmp");
            Files.write(temporary, bytes);
            Files.move(
                    temporary,
                    file,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ex) {
            throw unavailable();
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ignored) {
                    /* retry-safe */
                }
            }
        }
    }

    void spool(KnowledgeModels.Scope scope, String id, byte[] bytes) {
        Path file = path(scope, id, ".source");
        try {
            Files.createDirectories(file.getParent());
            path(scope, id, ".source");
            Files.write(file, bytes, java.nio.file.StandardOpenOption.CREATE_NEW);
        } catch (IOException ex) {
            throw unavailable();
        }
    }

    byte[] source(KnowledgeModels.Scope scope, String id) {
        Path file = path(scope, id, ".source");
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(file) > properties.getMaxUploadBytes()) throw unavailable();
            return Files.readAllBytes(file);
        } catch (IOException ex) {
            throw unavailable();
        }
    }

    void removeSource(KnowledgeModels.Scope scope, String id) {
        try {
            Files.deleteIfExists(path(scope, id, ".source"));
        } catch (IOException ex) {
            throw unavailable();
        }
    }

    void remove(StoredJob job) {
        removeSource(job.scope(), job.job().id());
        try {
            Path file = path(job.scope(), job.job().id(), ".json");
            Files.deleteIfExists(file);
            removeEmptyDirectory(file.getParent());
            removeEmptyDirectory(file.getParent().getParent());
        } catch (IOException ex) {
            throw unavailable();
        }
    }

    private static void removeEmptyDirectory(Path directory) throws IOException {
        try {
            Files.deleteIfExists(directory);
        } catch (java.nio.file.DirectoryNotEmptyException ignored) {
            /* still owned by another job */
        }
    }

    private Path path(KnowledgeModels.Scope scope, String id, String extension) {
        validateId(id);
        Path tenant = root.resolve(FileKnowledgeStore.hash(scope.tenantId()));
        Path owner = tenant.resolve(FileKnowledgeStore.hash(scope.userId()));
        Path file = owner.resolve(id + extension);
        if (Files.isSymbolicLink(root)
                || Files.isSymbolicLink(tenant)
                || Files.isSymbolicLink(owner)
                || Files.isSymbolicLink(file)) throw unavailable();
        return file;
    }

    static void validateId(String id) {
        try {
            if (!UUID.fromString(id).toString().equals(id)) throw new IllegalArgumentException();
        } catch (RuntimeException ex) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "Invalid knowledge ingestion id");
        }
    }

    static ResponseStatusException unavailable() {
        return new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE, "Knowledge ingestion storage unavailable");
    }

    record StoredJob(
            KnowledgeModels.Scope scope,
            KnowledgeModels.IngestionJob job,
            KnowledgeService.JobPlan plan,
            String fingerprint,
            String idempotencyHash,
            String extractedHash,
            String structureDigest) {
        StoredJob(
                KnowledgeModels.Scope scope,
                KnowledgeModels.IngestionJob job,
                KnowledgeService.JobPlan plan,
                String fingerprint,
                String idempotencyHash,
                String extractedHash) {
            this(scope, job, plan, fingerprint, idempotencyHash, extractedHash, null);
        }
    }
}
