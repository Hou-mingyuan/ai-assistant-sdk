package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.aiassistant.execution.TaskDeadlineExceededException;
import com.aiassistant.execution.TaskExecutionControl;
import com.aiassistant.observability.ExecutionProgress;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

class KnowledgeEvidenceReadTest {
    private static final KnowledgeModels.Scope OWNER = new KnowledgeModels.Scope("tenant", "alice");
    @TempDir Path directory;
    private KnowledgeProperties properties;
    private FileKnowledgeStore files;
    private KnowledgeService service;
    private List<KnowledgeModels.Evidence> evidence;
    private String id;

    @BeforeEach
    void setup() {
        properties = new KnowledgeProperties();
        properties.setDirectory(directory.toString());
        properties.setChunkChars(120);
        properties.setChunkOverlapChars(0);
        files = spy(new FileKnowledgeStore(properties, new ObjectMapper()));
        service = new KnowledgeService(properties, files);
        var text = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            text.append("TOKEN-76 ").append(i).append("x".repeat(80)).append("\n\n");
        }
        id = service.ingest(OWNER, null, "fixture.txt", text.toString(), null).id();
        evidence = service.search(OWNER, null, "TOKEN-76", 6).evidence();
        assertEquals(
                6, evidence.stream().map(KnowledgeModels.Evidence::chunkId).distinct().count());
        clearInvocations(files);
    }

    @Test
    void aPinnedVersionChecksEachFileOnlyOncePerValidation() {
        var filter =
                new KnowledgeApplicability("2025-08-10", null)
                        .within(new KnowledgeDocumentRef(id, 1));
        service.validateApplicableEvidence(OWNER, null, evidence, filter);
        verify(files, times(1)).get(OWNER, id);
        service.validateApplicableEvidence(OWNER, null, evidence, filter);
        verify(files, times(2)).get(OWNER, id);
    }

    @Test
    void adjacentChunksOfOneFileNeedOneReadPerValidation() {
        service.validateEvidence(OWNER, null, evidence);
        verify(files, times(1)).get(OWNER, id);
        service.validateEvidence(OWNER, null, evidence);
        verify(files, times(2)).get(OWNER, id);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 5, 6})
    void warmLexicalSearchRevalidatesAfterTheFinishedObserver(int limit) {
        var beforeFinish = new AtomicLong(-1);
        try (var ignored =
                ExecutionProgress.attach(
                        event -> {
                            if (event.stage() == ExecutionProgress.Stage.RETRIEVAL
                                    && event.state() == ExecutionProgress.State.FINISHED) {
                                beforeFinish.set(calls("get"));
                            }
                        })) {
            assertEquals(
                    evidence.subList(0, limit),
                    service.search(OWNER, null, "TOKEN-76", limit, "lexical").evidence());
        }
        int readsPerCheck = Math.min(2, limit);
        assertEquals(readsPerCheck, beforeFinish.get());
        assertEquals(2L * readsPerCheck, calls("get"));
        assertEquals(1, calls("revision"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" "})
    void lexicalSearchPreservesUnstructuredLegacySourcesWithoutADigest(String hash) {
        var original = files.get(OWNER, id).orElseThrow();
        files.save(
                OWNER,
                new KnowledgeModels.Document(
                        id,
                        original.collection(),
                        original.sourceName(),
                        original.version(),
                        original.createdAt(),
                        original.updatedAt(),
                        hash,
                        original.extractedChars(),
                        original.chunks()));
        var knowledge = new KnowledgeService(properties, files);
        for (int pass = 0; pass < 2; pass++) {
            clearInvocations(files);
            var found = knowledge.search(OWNER, null, "TOKEN-76", 6, "lexical").evidence();
            assertEquals(6, found.size());
            assertTrue(found.stream().allMatch(chunk -> chunk.location() == null));
            verify(files, times(12)).get(OWNER, id);
        }
    }

    @ParameterizedTest
    @CsvSource({"2,false", "2,true", "6,false", "6,true"})
    void lexicalSearchDoesNotTrustMatchingVersionAfterHashChanges(int limit, boolean removed) {
        var original = files.get(OWNER, id).orElseThrow();
        var changed =
                new KnowledgeModels.Document(
                        original.id(),
                        original.collection(),
                        original.sourceName(),
                        original.version(),
                        original.createdAt(),
                        original.updatedAt(),
                        removed ? null : "0".repeat(64),
                        original.extractedChars(),
                        original.chunks(),
                        original.lastIngestionId(),
                        original.embeddings(),
                        original.structure(),
                        original.policy());
        clearInvocations(files);
        doReturn(Optional.of(original)).doReturn(Optional.of(changed)).when(files).get(OWNER, id);
        var failure =
                assertThrows(
                        ResponseStatusException.class,
                        () -> service.search(OWNER, null, "TOKEN-76", limit, "lexical"));
        assertEquals(503, failure.getStatusCode().value());
        verify(files, times(2)).get(OWNER, id);
    }

    @Test
    void lexicalSearchChecksEndpointsSeparatelyWhenTheDocumentChanges() {
        String text = ("THREE77 " + "x".repeat(80) + "\n\n").repeat(3);
        var first = service.ingest(OWNER, null, "one.txt", text, null);
        var second = service.ingest(OWNER, null, "two.txt", text, null);
        clearInvocations(files);
        var found = service.search(OWNER, null, "THREE77", 6, "lexical").evidence();
        assertEquals(6, found.size());
        assertNotEquals(first.id(), second.id());
        assertNotEquals(found.get(2).documentId(), found.get(3).documentId());
        verify(files, times(4)).get(OWNER, first.id());
        verify(files, times(4)).get(OWNER, second.id());
    }

    @Test
    void lexicalSearchStillChecksEveryHostRead() {
        var host = mock(KnowledgeStore.class);
        var source = files.get(OWNER, id).orElseThrow();
        when(host.list(OWNER)).thenReturn(List.of(source));
        when(host.revision(OWNER)).thenReturn(Optional.of("stable"));
        when(host.get(OWNER, id)).thenReturn(Optional.of(source));
        var knowledge = new KnowledgeService(properties, host);
        assertEquals(evidence, knowledge.search(OWNER, null, "TOKEN-76", 6, "lexical").evidence());
        verify(host, times(12)).get(OWNER, id);
        clearInvocations(host);
        when(host.get(OWNER, id)).thenReturn(Optional.of(source)).thenReturn(Optional.empty());
        var failure =
                assertThrows(
                        ResponseStatusException.class,
                        () -> knowledge.search(OWNER, null, "TOKEN-76", 6, "lexical"));
        assertEquals(503, failure.getStatusCode().value());
        verify(host, times(2)).get(OWNER, id);
    }

    private long calls(String method) {
        return mockingDetails(files).getInvocations().stream()
                .filter(call -> call.getMethod().getName().equals(method))
                .count();
    }

    @Test
    void switchingDocumentsDropsThePreviousFileAndPreservesOrder() {
        var other = service.ingest(OWNER, null, "other.txt", "SECOND-76", null);
        var middle = service.search(OWNER, null, "SECOND-76", 1).evidence().getFirst();
        assertEquals(other.id(), middle.documentId());
        clearInvocations(files);
        service.validateEvidence(
                OWNER,
                null,
                List.of(
                        evidence.get(0),
                        evidence.get(1),
                        middle,
                        evidence.get(2),
                        evidence.get(3)));
        var order = inOrder(files);
        order.verify(files).get(OWNER, id);
        order.verify(files).get(OWNER, other.id());
        order.verify(files).get(OWNER, id);
        verify(files, times(3)).get(any(), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"text", "offset", "version", "policy", "location"})
    void laterChunksStillRequireTheExactStoredSource(String change) {
        var second = evidence.get(1);
        assertNotNull(second.location());
        var forged =
                new KnowledgeModels.Evidence(
                        id,
                        second.sourceName(),
                        second.version() + (change.equals("version") ? 1 : 0),
                        second.chunkId(),
                        second.heading(),
                        second.charStart() + (change.equals("offset") ? 1 : 0),
                        second.charEnd(),
                        change.equals("text") ? "altered" : second.text(),
                        second.score(),
                        change.equals("location") ? null : second.location(),
                        change.equals("policy")
                                ? new KnowledgePolicy("synthetic", "2020-01-01", null)
                                : second.policy());
        assertChanged(service, List.of(evidence.getFirst(), forged));
        verify(files).get(OWNER, id);
    }

    @Test
    void replacementBetweenValidationCallsCannotReuseAnEarlierVersion() {
        service.validateEvidence(OWNER, null, evidence);
        var writer =
                new KnowledgeService(
                        properties, new FileKnowledgeStore(properties, new ObjectMapper()));
        writer.ingest(OWNER, null, "fixture.txt", "replacement", id);
        assertChanged(service, evidence);
        verify(files, times(2)).get(OWNER, id);
    }

    @Test
    void removalDuringTheReadStillFailsTheClosingRevisionCheck() {
        doAnswer(
                        call -> {
                            var read = call.callRealMethod();
                            assertTrue(files.delete(OWNER, id));
                            return read;
                        })
                .when(files)
                .get(OWNER, id);
        assertChanged(service, evidence);
        verify(files).get(OWNER, id);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void hostStoreCanDenyTheSecondReadEvenWithAStableRevision(boolean versioned) {
        var host = mock(KnowledgeStore.class);
        when(host.revision(OWNER)).thenReturn(versioned ? Optional.of("stable") : Optional.empty());
        var document = files.get(OWNER, id);
        when(host.get(OWNER, id)).thenReturn(document).thenReturn(Optional.empty());
        assertChanged(new KnowledgeService(properties, host), evidence);
        verify(host, times(2)).get(OWNER, id);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void hostCannotSubstituteAnIdenticalChunkFromAnotherOrUnidentifiedDocument(boolean missingId) {
        var host = mock(KnowledgeStore.class);
        var source = files.get(OWNER, id).orElseThrow();
        var substitute =
                new KnowledgeModels.Document(
                        missingId ? null : "another-source",
                        source.collection(),
                        source.sourceName(),
                        source.version(),
                        source.createdAt(),
                        source.updatedAt(),
                        source.contentHash(),
                        source.extractedChars(),
                        source.chunks(),
                        source.lastIngestionId(),
                        source.embeddings(),
                        source.structure(),
                        source.policy());
        when(host.get(OWNER, id)).thenReturn(Optional.of(substitute));
        assertChanged(new KnowledgeService(properties, host), evidence);
    }

    @Test
    void fileStoreRequiresRevisionTrackingForReuse() {
        doReturn(Optional.empty()).when(files).revision(OWNER);
        service.validateEvidence(OWNER, null, evidence);
        verify(files, times(6)).get(OWNER, id);
    }

    @Test
    void cancellationDuringAReadStopsBeforeTheNextEvidence() {
        var task = TaskExecutionControl.start(Duration.ofSeconds(30));
        doAnswer(
                        call -> {
                            var read = call.callRealMethod();
                            task.cancel();
                            return read;
                        })
                .when(files)
                .get(OWNER, id);
        try (var installed = task.install()) {
            var failure =
                    assertThrows(
                            TaskDeadlineExceededException.class,
                            () -> service.validateEvidence(OWNER, null, evidence));
            assertEquals(TaskDeadlineExceededException.Reason.CLIENT_CANCELLED, failure.reason());
        }
        verify(files).get(OWNER, id);
        verify(files, times(2)).revision(OWNER);
    }

    private static void assertChanged(
            KnowledgeService service, List<KnowledgeModels.Evidence> evidence) {
        var failure =
                assertThrows(
                        ResponseStatusException.class,
                        () -> service.validateEvidence(OWNER, null, evidence));
        assertEquals(503, failure.getStatusCode().value());
    }
}
