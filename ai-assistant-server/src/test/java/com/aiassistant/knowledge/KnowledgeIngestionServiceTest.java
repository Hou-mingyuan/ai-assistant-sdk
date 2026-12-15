package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.aiassistant.service.FileParserService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.server.ResponseStatusException;

class KnowledgeIngestionServiceTest {
    @TempDir Path directory;
    private static final KnowledgeModels.Scope ALICE =
            new KnowledgeModels.Scope("company-a", "alice");
    private static final KnowledgeModels.Scope BOB = new KnowledgeModels.Scope("company-a", "bob");
    private KnowledgeProperties properties;
    private KnowledgeService knowledge;
    private KnowledgeIngestionService jobs;
    private final CountDownLatch release = new CountDownLatch(1);

    @BeforeEach
    void setup() {
        properties = new KnowledgeProperties();
        properties.setDirectory(directory.toString());
        properties.setIngestionWorkers(1);
        properties.setIngestionQueueCapacity(1);
        properties.setChunkChars(240);
        properties.setChunkOverlapChars(30);
        knowledge =
                new KnowledgeService(
                        properties, new FileKnowledgeStore(properties, new ObjectMapper()));
    }

    @AfterEach
    void close() {
        release.countDown();
        if (jobs != null) jobs.close();
    }

    private MockMultipartFile file(String text) {
        return new MockMultipartFile(
                "file", "policy.md", "text/markdown", text.getBytes(StandardCharsets.UTF_8));
    }

    private void start() {
        jobs = new KnowledgeIngestionService(properties, knowledge);
    }

    private CountDownLatch blockParser(String extracted, boolean ignoreInterruption)
            throws Exception {
        FileParserService parser = mock(FileParserService.class);
        CountDownLatch started = new CountDownLatch(1);
        when(parser.extractDocument(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            started.countDown();
                            while (true) {
                                try {
                                    assertTrue(release.await(5, TimeUnit.SECONDS));
                                    return KnowledgeStructuredFixtures.plain(extracted);
                                } catch (InterruptedException ex) {
                                    if (!ignoreInterruption) throw ex;
                                }
                            }
                        });
        knowledge =
                new KnowledgeService(
                        properties, new FileKnowledgeStore(properties, new ObjectMapper()), parser);
        start();
        return started;
    }

    private KnowledgeModels.IngestionJob terminal(String id) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            var result = jobs.get(ALICE, id);
            if (result.state().terminal()) return result;
            Thread.sleep(10);
        }
        fail("Knowledge ingestion did not finish");
        return null;
    }

    @Test
    void parserNeverInheritsTheFirstUploadersThreadState() throws Exception {
        var inherited = new InheritableThreadLocal<String>();
        var seen = new java.util.concurrent.LinkedBlockingQueue<String>();
        var parser = mock(FileParserService.class);
        when(parser.extractDocument(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            seen.add(java.util.Objects.toString(inherited.get(), "absent"));
                            return KnowledgeStructuredFixtures.plain("ROOM-100 合成资料");
                        });
        knowledge =
                new KnowledgeService(
                        properties, new FileKnowledgeStore(properties, new ObjectMapper()), parser);
        start();
        try {
            inherited.set("alice");
            var first = jobs.submit(ALICE, "travel", file("a"), null, null);
            assertEquals(KnowledgeModels.IngestionState.succeeded, terminal(first.id()).state());
            inherited.set("bob");
            jobs.submit(BOB, "travel", file("b"), null, null);
            String firstSeen = seen.poll(5, TimeUnit.SECONDS);
            String secondSeen = seen.poll(5, TimeUnit.SECONDS);
            assertEquals("absent", secondSeen);
            assertEquals("absent", firstSeen);
            assertEquals("bob", inherited.get());
        } finally {
            inherited.remove();
        }
    }

    @Test
    void asyncUploadPersistsEvidenceOffsetsAndIdempotencyAcrossRestart() throws Exception {
        start();
        String text = "# 尾部政策\r\n" + "普通说明。\n".repeat(80) + "TAIL-772 住宿上限600元。";
        var job = jobs.submit(ALICE, "policies", file(text), null, "upload-1");
        var finished = terminal(job.id());
        assertEquals(KnowledgeModels.IngestionState.succeeded, finished.state());
        assertNull(finished.failureCode());
        var result = knowledge.search(ALICE, "policies", "TAIL-772", 3).evidence().getFirst();
        String normalized = new KnowledgeChunker(properties).normalize(text);
        assertEquals(result.text(), normalized.substring(result.charStart(), result.charEnd()));
        assertEquals(finished.document().id(), result.documentId());
        jobs.close();
        start();
        assertEquals(job.id(), jobs.submit(ALICE, "policies", file(text), null, "upload-1").id());
        assertEquals(1, knowledge.list(ALICE, "policies").size());
        assertEquals(
                409,
                assertThrows(
                                ResponseStatusException.class,
                                () ->
                                        jobs.submit(
                                                ALICE,
                                                "policies",
                                                file("changed"),
                                                null,
                                                "upload-1"))
                        .getStatusCode()
                        .value());
        try (var files = Files.walk(directory.resolve(".jobs"))) {
            assertTrue(files.noneMatch(path -> path.toString().endsWith(".source")));
        }
    }

    @Test
    void boundedQueueAndQueuedCancellationDoNotStartExtraParserOrIndexCancelledSource()
            throws Exception {
        var started = blockParser("ACTIVE-01 current policy", false);
        var first = jobs.submit(ALICE, null, file("first"), null, "one");
        assertTrue(started.await(5, TimeUnit.SECONDS));
        assertEquals(KnowledgeModels.IngestionState.parsing, jobs.get(ALICE, first.id()).state());
        var queued = jobs.submit(ALICE, null, file("second"), null, "two");
        assertEquals(KnowledgeModels.IngestionState.queued, jobs.get(ALICE, queued.id()).state());
        assertEquals(
                429,
                assertThrows(
                                ResponseStatusException.class,
                                () -> jobs.submit(ALICE, null, file("third"), null, "three"))
                        .getStatusCode()
                        .value());
        assertEquals(
                KnowledgeModels.IngestionState.cancelled, jobs.cancel(ALICE, queued.id()).state());
        assertEquals(
                KnowledgeModels.IngestionState.cancelled, jobs.cancel(ALICE, queued.id()).state());
        var admitted = jobs.submit(ALICE, null, file("third"), null, "three");
        assertNotEquals(queued.id(), admitted.id());
        release.countDown();
        assertEquals(KnowledgeModels.IngestionState.succeeded, terminal(first.id()).state());
        assertEquals(KnowledgeModels.IngestionState.succeeded, terminal(admitted.id()).state());
        assertEquals(
                KnowledgeModels.IngestionState.cancelled, jobs.get(ALICE, queued.id()).state());
        assertEquals(1, knowledge.list(ALICE, null).size());
    }

    @Test
    void cancellationWinsEvenWhenParserIgnoresInterruptAndReturnsLater() throws Exception {
        var started = blockParser("CANCELLED-45 must never become searchable", true);
        var job = jobs.submit(ALICE, null, file("blocked"), null, null);
        assertTrue(started.await(5, TimeUnit.SECONDS));
        jobs.cancel(ALICE, job.id());
        release.countDown();
        jobs.close();
        assertTrue(jobs.awaitStopped(5, TimeUnit.SECONDS));
        assertEquals(KnowledgeModels.IngestionState.cancelled, jobs.get(ALICE, job.id()).state());
        assertTrue(knowledge.search(ALICE, null, "CANCELLED-45", 3).evidence().isEmpty());
        assertEquals(
                503,
                assertThrows(
                                ResponseStatusException.class,
                                () -> jobs.submit(ALICE, null, file("new"), null, null))
                        .getStatusCode()
                        .value());
    }

    @Test
    void replaceCannotResurrectDeletedTarget() throws Exception {
        var original = knowledge.ingest(ALICE, null, "old.md", "OLD-90 prior data", null);
        var started = blockParser("NEW-90 replacement data", false);
        var job = jobs.submit(ALICE, null, file("replacement"), original.id(), null);
        assertTrue(started.await(5, TimeUnit.SECONDS));
        assertTrue(knowledge.delete(ALICE, null, original.id()));
        release.countDown();
        var finished = terminal(job.id());
        assertEquals(KnowledgeModels.IngestionState.failed, finished.state());
        assertEquals("document_changed", finished.failureCode());
        assertTrue(knowledge.list(ALICE, null).isEmpty());
        assertTrue(knowledge.search(ALICE, null, "NEW-90", 3).evidence().isEmpty());
    }

    @Test
    void staleReplacementCannotOverwriteNewerSynchronousVersion() throws Exception {
        var original = knowledge.ingest(ALICE, null, "old.md", "OLD-91 prior data", null);
        var started = blockParser("STALE-91 background data", false);
        var job = jobs.submit(ALICE, null, file("replacement"), original.id(), "replace");
        assertTrue(started.await(5, TimeUnit.SECONDS));
        var newest =
                knowledge.ingest(ALICE, null, "new.md", "NEWEST-91 current data", original.id());
        release.countDown();
        assertEquals("document_changed", terminal(job.id()).failureCode());
        assertEquals(2, newest.version());
        assertTrue(knowledge.search(ALICE, null, "STALE-91", 3).evidence().isEmpty());
        assertEquals(
                2, knowledge.search(ALICE, null, "NEWEST-91", 3).evidence().getFirst().version());
    }

    @Test
    void ownerScopeAndCollectionApplyToJobReadListCancelAndIdempotency() throws Exception {
        var started = blockParser("PRIVATE-42 evidence", false);
        var alice = jobs.submit(ALICE, "private", file("same"), null, "same-key");
        assertTrue(started.await(5, TimeUnit.SECONDS));
        assertTrue(jobs.list(BOB, "private").isEmpty());
        assertTrue(jobs.list(ALICE, "different").isEmpty());
        for (var scope : java.util.List.of(BOB, new KnowledgeModels.Scope("other", "alice"))) {
            assertEquals(
                    404,
                    assertThrows(ResponseStatusException.class, () -> jobs.get(scope, alice.id()))
                            .getStatusCode()
                            .value());
            assertEquals(
                    404,
                    assertThrows(
                                    ResponseStatusException.class,
                                    () -> jobs.cancel(scope, alice.id()))
                            .getStatusCode()
                            .value());
        }
        var bob = jobs.submit(BOB, "private", file("same"), null, "same-key");
        assertNotEquals(alice.id(), bob.id());
        jobs.cancel(BOB, bob.id());
        assertEquals(KnowledgeModels.IngestionState.parsing, jobs.get(ALICE, alice.id()).state());
    }

    @Test
    void restartFailsUnfinishedWorkButRecoversAnAlreadyCommittedIndexingJob() throws Exception {
        var journal = new FileKnowledgeJobStore(properties, new ObjectMapper());
        String now = Instant.now().toString();
        String queuedId = UUID.randomUUID().toString();
        var queued =
                new KnowledgeModels.IngestionJob(
                        queuedId,
                        "default",
                        "q.md",
                        null,
                        KnowledgeModels.IngestionState.queued,
                        now,
                        now,
                        null,
                        null);
        journal.spool(ALICE, queuedId, "queued bytes".getBytes(StandardCharsets.UTF_8));
        journal.save(
                new FileKnowledgeJobStore.StoredJob(
                        ALICE,
                        queued,
                        knowledge.plan(ALICE, null, "q.md", null),
                        "fingerprint1",
                        "key1",
                        null));
        String committedText = "COMMITTED-12 recovery data";
        String committedId = UUID.randomUUID().toString();
        var committedPlan = knowledge.plan(ALICE, null, "committed.md", null);
        var committed =
                knowledge.commitJob(ALICE, committedPlan, committedText, committedId, result -> {});
        var indexing =
                new KnowledgeModels.IngestionJob(
                        committedId,
                        "default",
                        "committed.md",
                        null,
                        KnowledgeModels.IngestionState.indexing,
                        now,
                        now,
                        null,
                        null);
        journal.save(
                new FileKnowledgeJobStore.StoredJob(
                        ALICE,
                        indexing,
                        committedPlan,
                        "fingerprint2",
                        "key2",
                        FileKnowledgeStore.hash(committedText),
                        new FileKnowledgeStore(properties, new ObjectMapper())
                                .get(ALICE, committed.id())
                                .orElseThrow()
                                .structure()
                                .structureDigest()));
        start();
        assertEquals(KnowledgeModels.IngestionState.failed, jobs.get(ALICE, queuedId).state());
        assertEquals("worker_restarted", jobs.get(ALICE, queuedId).failureCode());
        assertEquals(
                KnowledgeModels.IngestionState.succeeded, jobs.get(ALICE, committedId).state());
        assertEquals(committed.id(), jobs.get(ALICE, committedId).document().id());
        assertEquals(1, knowledge.list(ALICE, null).size());
    }

    @Test
    void failureDoesNotExposeParserMessageAndRetentionRemainsBounded() throws Exception {
        properties.setMaxRetainedJobs(2);
        var parser = mock(FileParserService.class);
        when(parser.extractDocument(any(), any(), any()))
                .thenThrow(new IllegalArgumentException("secret document content or token"));
        knowledge =
                new KnowledgeService(
                        properties, new FileKnowledgeStore(properties, new ObjectMapper()), parser);
        start();
        var first = jobs.submit(ALICE, null, file("first"), null, "first");
        assertEquals("invalid_document", terminal(first.id()).failureCode());
        var second = jobs.submit(ALICE, null, file("second"), null, "second");
        terminal(second.id());
        var third = jobs.submit(ALICE, null, file("third"), null, "third");
        terminal(third.id());
        assertEquals(2, jobs.list(ALICE, null).size());
        assertEquals(
                404,
                assertThrows(ResponseStatusException.class, () -> jobs.get(ALICE, first.id()))
                        .getStatusCode()
                        .value());
        assertFalse(
                new ObjectMapper().writeValueAsString(jobs.list(ALICE, null)).contains("secret"));
        assertTrue(knowledge.list(ALICE, null).isEmpty());
    }

    @Test
    void boundedSourceNamePreservesParserExtensionForLongOriginalFilename() throws Exception {
        start();
        String original = "a".repeat(250) + ".txt";
        var upload =
                new MockMultipartFile(
                        "file",
                        original,
                        "text/plain",
                        "LONGNAME-88 preserved evidence".getBytes(StandardCharsets.UTF_8));
        var job = jobs.submit(ALICE, null, upload, null, null);
        var finished = terminal(job.id());
        assertEquals(KnowledgeModels.IngestionState.succeeded, finished.state());
        assertEquals(240, finished.sourceName().length());
        assertTrue(finished.sourceName().endsWith(".txt"));
        assertFalse(knowledge.search(ALICE, null, "LONGNAME-88", 3).evidence().isEmpty());
    }

    @Test
    void partialSpoolFailureCleansUnjournaledBytesAndEmptyOwnerDirectories() throws Exception {
        var journal = spy(new FileKnowledgeJobStore(properties, new ObjectMapper()));
        doAnswer(
                        invocation -> {
                            invocation.callRealMethod();
                            throw FileKnowledgeJobStore.unavailable();
                        })
                .when(journal)
                .spool(any(), any(), any());
        jobs = new KnowledgeIngestionService(properties, knowledge, journal);
        assertEquals(
                503,
                assertThrows(
                                ResponseStatusException.class,
                                () -> jobs.submit(ALICE, null, file("partial source"), null, null))
                        .getStatusCode()
                        .value());
        assertTrue(jobs.list(ALICE, null).isEmpty());
        try (var files = Files.walk(directory.resolve(".jobs"))) {
            assertEquals(1, files.count());
        }
    }

    @Test
    void failedJournalWriteCannotLeaveDeadTaskOccupyingAnActiveSlot() throws Exception {
        var journal = spy(new FileKnowledgeJobStore(properties, new ObjectMapper()));
        doAnswer(
                        invocation -> {
                            FileKnowledgeJobStore.StoredJob record = invocation.getArgument(0);
                            if (record.job().state() == KnowledgeModels.IngestionState.failed)
                                throw FileKnowledgeJobStore.unavailable();
                            return invocation.callRealMethod();
                        })
                .when(journal)
                .save(any());
        var parser = mock(FileParserService.class);
        when(parser.extractDocument(any(), any(), any()))
                .thenThrow(new IllegalArgumentException("invalid document"));
        knowledge =
                new KnowledgeService(
                        properties, new FileKnowledgeStore(properties, new ObjectMapper()), parser);
        jobs = new KnowledgeIngestionService(properties, knowledge, journal);
        var first = jobs.submit(ALICE, null, file("first"), null, "first");
        assertEquals(KnowledgeModels.IngestionState.failed, terminal(first.id()).state());
        var second = jobs.submit(ALICE, null, file("second"), null, "second");
        assertEquals(KnowledgeModels.IngestionState.failed, terminal(second.id()).state());
        jobs.close();
        assertTrue(jobs.awaitStopped(5, TimeUnit.SECONDS));
        try (var files = Files.walk(directory.resolve(".jobs"))) {
            assertTrue(files.noneMatch(path -> path.toString().endsWith(".source")));
        }
    }

    @Test
    void commitJournalFailureReportsUncertaintyEvenAfterDocumentDeletionAndRestart()
            throws Exception {
        var journal = spy(new FileKnowledgeJobStore(properties, new ObjectMapper()));
        doAnswer(
                        invocation -> {
                            FileKnowledgeJobStore.StoredJob record = invocation.getArgument(0);
                            if (record.job().state().terminal())
                                throw FileKnowledgeJobStore.unavailable();
                            return invocation.callRealMethod();
                        })
                .when(journal)
                .save(any());
        jobs = new KnowledgeIngestionService(properties, knowledge, journal);
        var job =
                jobs.submit(ALICE, null, file("COMMIT-UNCERTAIN-77 durable text"), null, "commit");
        var uncertain = terminal(job.id());
        assertEquals(KnowledgeModels.IngestionState.failed, uncertain.state());
        assertEquals("commit_uncertain", uncertain.failureCode());
        assertNotNull(uncertain.document());
        assertEquals(1, uncertain.document().version());
        assertFalse(knowledge.search(ALICE, null, "COMMIT-UNCERTAIN-77", 3).evidence().isEmpty());
        assertTrue(knowledge.delete(ALICE, null, uncertain.document().id()));
        jobs.close();
        assertTrue(jobs.awaitStopped(5, TimeUnit.SECONDS));
        start();
        assertEquals(KnowledgeModels.IngestionState.failed, jobs.get(ALICE, job.id()).state());
        assertEquals("commit_uncertain", jobs.get(ALICE, job.id()).failureCode());
        assertTrue(knowledge.list(ALICE, null).isEmpty());
    }
}
