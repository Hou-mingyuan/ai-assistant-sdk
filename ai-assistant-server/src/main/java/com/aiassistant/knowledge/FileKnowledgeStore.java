package com.aiassistant.knowledge;

import com.aiassistant.service.ExtractionLimitException;
import com.aiassistant.service.ExtractionLimits;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Single-process durable store. No raw tenant, user, filename or collection becomes a path. */
public final class FileKnowledgeStore implements KnowledgeStore {
    private final KnowledgeProperties properties;
    private final ObjectMapper mapper;
    private final Path directory;

    public FileKnowledgeStore(KnowledgeProperties properties, ObjectMapper mapper) {
        properties.validate();
        this.properties = properties;
        this.mapper = mapper.copy();
        this.mapper
                .getFactory()
                .setStreamReadConstraints(
                        StreamReadConstraints.builder()
                                .maxNestingDepth(64)
                                .maxStringLength(
                                        Math.max(1_000_000, properties.getMaxDocumentChars() * 2))
                                .maxNumberLength(128)
                                .build());
        try {
            Path configured = Path.of(properties.getDirectory()).toAbsolutePath().normalize();
            Files.createDirectories(configured);
            this.directory = configured.toRealPath();
        } catch (IOException ex) {
            throw unavailable();
        }
    }

    @Override
    public synchronized List<KnowledgeModels.Document> list(KnowledgeModels.Scope scope) {
        Path owner = ownerDirectory(scope);
        if (!Files.exists(owner)) return List.of();
        try (var files = Files.list(owner)) {
            List<Path> paths =
                    files.filter(p -> p.getFileName().toString().endsWith(".json"))
                            .limit((long) properties.getMaxDocumentsPerScope() + 1)
                            .toList();
            if (paths.size() > properties.getMaxDocumentsPerScope()) throw unavailable();
            List<KnowledgeModels.Document> result = new ArrayList<>();
            for (Path path : paths) result.add(read(path));
            result.sort(Comparator.comparing(KnowledgeModels.Document::updatedAt).reversed());
            return List.copyOf(result);
        } catch (IOException ex) {
            throw unavailable();
        }
    }

    @Override
    public synchronized Optional<KnowledgeModels.Document> get(
            KnowledgeModels.Scope scope, String id) {
        Path file = documentPath(scope, id);
        return Files.exists(file, LinkOption.NOFOLLOW_LINKS)
                ? Optional.of(read(file))
                : Optional.empty();
    }

    @Override
    public synchronized void save(KnowledgeModels.Scope scope, KnowledgeModels.Document document) {
        Path file = documentPath(scope, document.id());
        Path temporary = null;
        try {
            if (document.structure() != null) document.structure().validate(document, properties);
            byte[] data = mapper.writeValueAsBytes(document);
            if (data.length > maxRecordBytes()) throw limit("Knowledge document is too large");
            boolean replacing = Files.exists(file, LinkOption.NOFOLLOW_LINKS);
            if (!replacing && list(scope).size() >= properties.getMaxDocumentsPerScope()) {
                throw limit("Knowledge document limit reached; delete unused documents first");
            }
            long totalBytes = 0;
            int count = 0;
            try (var stored = Files.walk(directory, 3)) {
                var iterator = stored.iterator();
                while (iterator.hasNext()) {
                    Path path = iterator.next();
                    if (Files.isSymbolicLink(path)) throw unavailable();
                    if (Files.isRegularFile(path) && path.toString().endsWith(".json")) {
                        totalBytes += Files.size(path);
                        count++;
                        if (count > properties.getMaxStoredDocuments()
                                || totalBytes > properties.getMaxStoreBytes()) {
                            throw limit("Knowledge storage quota exceeded");
                        }
                    }
                }
            }
            long oldSize = replacing ? Files.size(file) : 0;
            if ((!replacing && count >= properties.getMaxStoredDocuments())
                    || totalBytes - oldSize + data.length > properties.getMaxStoreBytes()) {
                throw limit("Knowledge storage quota exceeded");
            }
            Files.createDirectories(file.getParent());
            // Revalidate after directory creation; derived tenant/user directories may not be
            // links.
            ownerDirectory(scope);
            temporary = Files.createTempFile(file.getParent(), ".knowledge-", ".tmp");
            Files.write(temporary, data);
            try {
                Files.move(
                        temporary,
                        file,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                // Do not silently advertise atomic replacement on an unsupported filesystem.
                throw unavailable();
            }
        } catch (ExtractionLimitException ex) {
            throw limit("Knowledge source structure exceeds resource limit");
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "Invalid knowledge source structure");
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

    @Override
    public synchronized boolean delete(KnowledgeModels.Scope scope, String id) {
        try {
            return Files.deleteIfExists(documentPath(scope, id));
        } catch (IOException ex) {
            throw unavailable();
        }
    }

    @Override
    public synchronized Optional<String> revision(KnowledgeModels.Scope scope) {
        Path owner = ownerDirectory(scope);
        if (!Files.exists(owner)) return Optional.of("empty");
        try (var files = Files.list(owner)) {
            List<Path> paths =
                    files.filter(p -> p.getFileName().toString().endsWith(".json"))
                            .sorted()
                            .limit((long) properties.getMaxDocumentsPerScope() + 1)
                            .toList();
            if (paths.size() > properties.getMaxDocumentsPerScope()) throw unavailable();
            StringBuilder stamp = new StringBuilder();
            for (Path path : paths) {
                var attributes =
                        Files.readAttributes(
                                path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!attributes.isRegularFile() || attributes.size() > maxRecordBytes())
                    throw unavailable();
                stamp.append(path.getFileName())
                        .append(':')
                        .append(attributes.size())
                        .append(':')
                        .append(attributes.lastModifiedTime())
                        .append(':')
                        .append(attributes.fileKey())
                        .append(';');
            }
            return Optional.of(hash(stamp.toString()));
        } catch (IOException ex) {
            throw unavailable();
        }
    }

    @Override
    public String storageMode() {
        return "single-node-file";
    }

    @Override
    public boolean persistent() {
        return true;
    }

    private KnowledgeModels.Document read(Path file) {
        try {
            if (Files.isSymbolicLink(file)
                    || !Files.isRegularFile(file)
                    || Files.size(file) > maxRecordBytes()) throw unavailable();
            KnowledgeModels.Document result =
                    mapper.readValue(Files.readAllBytes(file), KnowledgeModels.Document.class);
            if (!file.getFileName().toString().equals(result.id() + ".json")
                    || result.chunks().size() > properties.getMaxChunksPerDocument()
                    || result.extractedChars() > properties.getMaxDocumentChars()
                    || (result.embeddings() != null
                            && (result.embeddings().chunks().size()
                                            > properties.getMaxChunksPerDocument()
                                    || result.embeddings().dimensions() < 1
                                    || result.embeddings().dimensions() > 4096
                                    || result.embeddings().chunks().stream()
                                                    .mapToLong(chunk -> chunk.values().size())
                                                    .sum()
                                            > properties
                                                    .getEmbedding()
                                                    .getMaxDocumentVectorValues())))
                throw unavailable();
            if (result.structure() != null) result.structure().validate(result, properties);
            return result;
        } catch (IOException | RuntimeException ex) {
            throw unavailable();
        }
    }

    private long maxRecordBytes() {
        return (long) properties.getMaxDocumentChars() * 16
                + (long) properties.getMaxDocumentChars() * 6
                + ExtractionLimits.knowledge(properties.getMaxDocumentChars()).maxMetadataChars()
                + 1024L * properties.getMaxChunksPerDocument()
                + 25L * properties.getEmbedding().getMaxDocumentVectorValues();
    }

    private Path documentPath(KnowledgeModels.Scope scope, String id) {
        try {
            if (!UUID.fromString(id).toString().equals(id)) throw new IllegalArgumentException();
        } catch (RuntimeException ex) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "Invalid knowledge document id");
        }
        Path path = ownerDirectory(scope).resolve(id + ".json");
        if (Files.isSymbolicLink(path)) throw unavailable();
        return path;
    }

    private Path ownerDirectory(KnowledgeModels.Scope scope) {
        Path tenant = directory.resolve(hash(scope.tenantId()));
        Path owner = tenant.resolve(hash(scope.userId()));
        if (Files.isSymbolicLink(tenant) || Files.isSymbolicLink(owner)) throw unavailable();
        return owner;
    }

    static String hash(String value) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static ResponseStatusException limit(String message) {
        return new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, message);
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE, "Knowledge storage unavailable");
    }
}
