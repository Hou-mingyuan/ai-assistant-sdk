package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.aiassistant.service.FileParserService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.server.ResponseStatusException;

class KnowledgePolicyIngestionTest {
    private static final KnowledgeModels.Scope OWNER = new KnowledgeModels.Scope("tenant", "owner");
    private static final KnowledgePolicy OLD =
            new KnowledgePolicy("travel", "2024-01-01", "2025-01-01");
    private static final KnowledgePolicy NEW = new KnowledgePolicy("travel", "2025-01-01", null);
    @TempDir Path directory;
    private KnowledgeProperties properties;
    private KnowledgeService knowledge;
    private KnowledgeIngestionService jobs;
    private final CountDownLatch release = new CountDownLatch(1);

    @BeforeEach
    void setup() {
        properties = new KnowledgeProperties();
        properties.setDirectory(directory.toString());
        properties.setIngestionWorkers(1);
        properties.setIngestionQueueCapacity(2);
        knowledge = service(null);
    }

    @AfterEach
    void close() throws Exception {
        release.countDown();
        if (jobs != null) {
            jobs.close();
            assertTrue(jobs.awaitStopped(5, TimeUnit.SECONDS));
        }
    }

    private KnowledgeService service(FileParserService parser) {
        var store = new FileKnowledgeStore(properties, new ObjectMapper());
        return parser == null
                ? new KnowledgeService(properties, store)
                : new KnowledgeService(properties, store, parser);
    }

    private MockMultipartFile file() {
        return new MockMultipartFile(
                "file",
                "policy.txt",
                "text/plain",
                "POLICY-123 original amount".getBytes(StandardCharsets.UTF_8));
    }

    private KnowledgeModels.IngestionJob terminal(String id) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < end) {
            var result = jobs.get(OWNER, id);
            if (result.state().terminal()) return result;
            Thread.sleep(10);
        }
        throw new AssertionError("Policy ingestion did not finish");
    }

    @Test
    void synchronousPolicySurvivesRestartAndNullReplacementPreservesRestrictions() {
        var original = knowledge.upload(OWNER, "policies", file(), null, OLD);
        knowledge = service(null);
        assertEquals(OLD, knowledge.list(OWNER, "policies").getFirst().policy());
        var replacement = knowledge.upload(OWNER, "policies", file(), original.id());
        assertEquals(original.version(), replacement.version());
        assertEquals(OLD, replacement.policy());
        assertTrue(
                knowledge
                        .search(OWNER, "policies", "POLICY-123", 1, null, "2025-01-01")
                        .evidence()
                        .isEmpty());
        assertEquals(
                OLD,
                knowledge
                        .search(OWNER, "policies", "POLICY-123", 1, null, "2024-06-01")
                        .evidence()
                        .getFirst()
                        .policy());
    }

    @Test
    void changingOnlyPolicyIncrementsVersionAndRevokesOldEvidence() {
        var original =
                knowledge.ingest(
                        OWNER, null, "policy.txt", "POLICY-123 original amount", null, OLD);
        var evidence =
                knowledge.search(OWNER, null, "POLICY-123", 1, null, "2024-06-01").evidence();
        var changed =
                knowledge.ingest(
                        OWNER,
                        null,
                        "policy.txt",
                        "POLICY-123 original amount",
                        original.id(),
                        NEW);
        assertEquals(original.id(), changed.id());
        assertEquals(original.version() + 1, changed.version());
        assertEquals(NEW, changed.policy());
        assertEquals(
                503,
                assertThrows(
                                ResponseStatusException.class,
                                () ->
                                        knowledge.validateEvidence(
                                                OWNER, null, evidence, "2024-06-01"))
                        .getStatusCode()
                        .value());
    }

    @Test
    void sameBytesAndNameWithDifferentPoliciesRemainSeparateDocuments() {
        var old = knowledge.upload(OWNER, null, file(), null, OLD);
        var current = knowledge.upload(OWNER, null, file(), null, NEW);
        var duplicate = knowledge.upload(OWNER, null, file(), null, OLD);
        assertNotEquals(old.id(), current.id());
        assertEquals(old.id(), duplicate.id());
        assertEquals(2, knowledge.list(OWNER, null).size());
    }

    @Test
    void preparedUploadCommitRaceUsesPolicyAsPartOfDuplicateIdentity() {
        var first =
                knowledge.prepareJob(
                        OWNER,
                        knowledge.plan(OWNER, null, "policy.txt", null, OLD),
                        "POLICY-123 same prepared bytes",
                        "old-job");
        var second =
                knowledge.prepareJob(
                        OWNER,
                        knowledge.plan(OWNER, null, "policy.txt", null, NEW),
                        "POLICY-123 same prepared bytes",
                        "new-job");
        var duplicate =
                knowledge.prepareJob(
                        OWNER,
                        knowledge.plan(OWNER, null, "policy.txt", null, OLD),
                        "POLICY-123 same prepared bytes",
                        "duplicate-job");
        var old = knowledge.commitPrepared(first, ignored -> {});
        var current = knowledge.commitPrepared(second, ignored -> {});
        var collapsed = knowledge.commitPrepared(duplicate, ignored -> {});
        assertNotEquals(old.id(), current.id());
        assertEquals(old.id(), collapsed.id());
        assertEquals(OLD, collapsed.policy());
        assertEquals(2, knowledge.list(OWNER, null).size());
    }

    @Test
    void omittedPolicyKeepsTheLegacyAsyncFingerprintProfile() throws Exception {
        jobs = new KnowledgeIngestionService(properties, knowledge);
        var input = file();
        var submitted = jobs.submit(OWNER, null, input, null, null);
        terminal(submitted.id());
        String rawHash =
                HexFormat.of()
                        .formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes()));
        String legacy =
                FileKnowledgeStore.hash(
                        "default\npolicy.txt\nnull\n"
                                + rawHash
                                + "\n"
                                + knowledge.ingestionProfile());
        var stored = new FileKnowledgeJobStore(properties, new ObjectMapper()).load().getFirst();
        assertEquals(legacy, stored.fingerprint());
        assertEquals(legacy, stored.idempotencyHash());
        assertNull(stored.plan().policy());
    }

    @Test
    void asynchronousPolicyAndIdempotencySurviveJournalReload() throws Exception {
        jobs = new KnowledgeIngestionService(properties, knowledge);
        var initial = jobs.submit(OWNER, "policies", file(), null, "same-key", OLD);
        var finished = terminal(initial.id());
        assertEquals(KnowledgeModels.IngestionState.succeeded, finished.state());
        assertEquals(OLD, finished.document().policy());
        jobs.close();
        assertTrue(jobs.awaitStopped(5, TimeUnit.SECONDS));
        jobs = new KnowledgeIngestionService(properties, service(null));
        assertEquals(
                initial.id(), jobs.submit(OWNER, "policies", file(), null, "same-key", OLD).id());
        assertEquals(
                409,
                assertThrows(
                                ResponseStatusException.class,
                                () -> jobs.submit(OWNER, "policies", file(), null, "same-key", NEW))
                        .getStatusCode()
                        .value());
        var next = jobs.submit(OWNER, "policies", file(), null, "new-key", NEW);
        assertEquals(NEW, terminal(next.id()).document().policy());
        assertNotEquals(finished.document().id(), terminal(next.id()).document().id());
    }

    @Test
    void omittedAsyncPolicyCapturesTheExistingPolicyAtAdmission() throws Exception {
        var previous = knowledge.upload(OWNER, null, file(), null, OLD);
        jobs = new KnowledgeIngestionService(properties, knowledge);
        var replacement = jobs.submit(OWNER, null, file(), previous.id(), null);
        assertEquals(OLD, terminal(replacement.id()).document().policy());
        var journal = new FileKnowledgeJobStore(properties, new ObjectMapper());
        assertEquals(OLD, journal.load().getFirst().plan().policy());
    }

    @Test
    void replayingAnOldNullPolicyIdempotencyKeyReturnsItsOriginalJobWithoutUndoingNewRestrictions()
            throws Exception {
        var previous = knowledge.upload(OWNER, null, file(), null, OLD);
        jobs = new KnowledgeIngestionService(properties, knowledge);
        var original = jobs.submit(OWNER, null, file(), previous.id(), "legacy-replace");
        var finished = terminal(original.id());
        knowledge.ingest(
                OWNER, null, "policy.txt", "POLICY-123 original amount", previous.id(), NEW);
        var replayed = jobs.submit(OWNER, null, file(), previous.id(), "legacy-replace");
        assertEquals(original.id(), replayed.id());
        assertEquals(finished.document(), replayed.document());
        assertEquals(OLD, replayed.document().policy());
        assertEquals(NEW, knowledge.list(OWNER, null).getFirst().policy());
        assertTrue(
                knowledge
                        .search(OWNER, null, "POLICY-123", 1, null, "2024-06-01")
                        .evidence()
                        .isEmpty());
    }

    @Test
    void metadataOnlyMutationDuringAsyncPreparationCannotBeOverwritten() throws Exception {
        var previous = knowledge.upload(OWNER, null, file(), null, OLD);
        var started = new CountDownLatch(1);
        FileParserService parser = mock(FileParserService.class);
        when(parser.extractDocument(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            started.countDown();
                            assertTrue(release.await(5, TimeUnit.SECONDS));
                            return KnowledgeStructuredFixtures.plain("POLICY-123 changed content");
                        });
        knowledge = service(parser);
        jobs = new KnowledgeIngestionService(properties, knowledge);
        var queued = jobs.submit(OWNER, null, file(), previous.id(), "replace");
        assertTrue(started.await(5, TimeUnit.SECONDS));
        var latest =
                knowledge.ingest(
                        OWNER,
                        null,
                        "policy.txt",
                        "POLICY-123 original amount",
                        previous.id(),
                        NEW);
        release.countDown();
        assertEquals("document_changed", terminal(queued.id()).failureCode());
        assertEquals(NEW, knowledge.list(OWNER, null).getFirst().policy());
        assertEquals(latest.version(), knowledge.list(OWNER, null).getFirst().version());
    }

    @Test
    void cancelledPolicyUploadCannotCommitWhenParserReturnsLate() throws Exception {
        var started = new CountDownLatch(1);
        FileParserService parser = mock(FileParserService.class);
        when(parser.extractDocument(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            started.countDown();
                            boolean waiting = true;
                            while (waiting) {
                                try {
                                    assertTrue(release.await(5, TimeUnit.SECONDS));
                                    waiting = false;
                                } catch (InterruptedException ignored) {
                                    // Simulate a parser which consumes cancellation.
                                }
                            }
                            return KnowledgeStructuredFixtures.plain(
                                    "POLICY-123 should not commit");
                        });
        knowledge = service(parser);
        jobs = new KnowledgeIngestionService(properties, knowledge);
        var submitted = jobs.submit(OWNER, null, file(), null, "cancelled", OLD);
        assertTrue(started.await(5, TimeUnit.SECONDS));
        assertEquals(
                KnowledgeModels.IngestionState.cancelled,
                jobs.cancel(OWNER, submitted.id()).state());
        release.countDown();
        jobs.close();
        assertTrue(jobs.awaitStopped(5, TimeUnit.SECONDS));
        assertTrue(knowledge.list(OWNER, null).isEmpty());
    }

    @Test
    void crashRecoveryRequiresTheExactAdmittedPolicy() {
        var journal = new FileKnowledgeJobStore(properties, new ObjectMapper());
        String text = "POLICY-123 recovery evidence";
        var matchingPlan = knowledge.plan(OWNER, "policies", "match.txt", null, OLD);
        String matchingId = UUID.randomUUID().toString();
        var committed = knowledge.commitJob(OWNER, matchingPlan, text, matchingId, ignored -> {});
        String mismatchingId = UUID.randomUUID().toString();
        var actualPlan = knowledge.plan(OWNER, "policies", "mismatch.txt", null, NEW);
        knowledge.commitJob(OWNER, actualPlan, text, mismatchingId, ignored -> {});
        var claimedPlan =
                new KnowledgeService.JobPlan(
                        actualPlan.documentId(), 0, "policies", "mismatch.txt", OLD);
        String normalized = new KnowledgeChunker(properties).normalize(text);
        String structure =
                new FileKnowledgeStore(properties, new ObjectMapper())
                        .get(OWNER, committed.id())
                        .orElseThrow()
                        .structure()
                        .structureDigest();
        saveIndexing(journal, matchingId, matchingPlan, normalized, structure);
        saveIndexing(journal, mismatchingId, claimedPlan, normalized, structure);
        jobs = new KnowledgeIngestionService(properties, knowledge, journal);
        assertEquals(KnowledgeModels.IngestionState.succeeded, jobs.get(OWNER, matchingId).state());
        assertEquals(OLD, jobs.get(OWNER, matchingId).document().policy());
        assertEquals("commit_uncertain", jobs.get(OWNER, mismatchingId).failureCode());
        assertNull(jobs.get(OWNER, mismatchingId).document());
    }

    @ParameterizedTest
    @EnumSource(KnowledgePolicy.Audience.class)
    void declaredAudiencePersistsAcrossRestartAndUsesTheVersionedRequestFingerprint(
            KnowledgePolicy.Audience audience) throws Exception {
        var policy = new KnowledgePolicy("travel", "2025-01-01", null, audience);
        jobs = new KnowledgeIngestionService(properties, knowledge);
        var input = file();
        var submitted = jobs.submit(OWNER, null, input, null, "audience-key", policy);
        var finished = terminal(submitted.id());
        assertEquals(KnowledgeModels.IngestionState.succeeded, finished.state());
        assertEquals(policy, finished.document().policy());
        var stored = new FileKnowledgeJobStore(properties, new ObjectMapper()).load().getFirst();
        assertEquals(
                fingerprint(
                        input,
                        null,
                        "\npolicy-v2:[\"travel\",\"2025-01-01\",null,\""
                                + audience.value()
                                + "\"]"),
                stored.fingerprint());
        assertEquals(policy, stored.plan().policy());
        jobs.close();
        assertTrue(jobs.awaitStopped(5, TimeUnit.SECONDS));
        knowledge = service(null);
        jobs = new KnowledgeIngestionService(properties, knowledge);
        assertEquals(policy, knowledge.list(OWNER, null).getFirst().policy());
        assertEquals(
                submitted.id(), jobs.submit(OWNER, null, input, null, "audience-key", policy).id());
        var other =
                audience == KnowledgePolicy.Audience.ALL
                        ? KnowledgePolicy.Audience.PROBATION
                        : KnowledgePolicy.Audience.ALL;
        assertEquals(
                409,
                assertThrows(
                                ResponseStatusException.class,
                                () ->
                                        jobs.submit(
                                                OWNER,
                                                null,
                                                input,
                                                null,
                                                "audience-key",
                                                new KnowledgePolicy(
                                                        "travel", "2025-01-01", null, other)))
                        .getStatusCode()
                        .value());
    }

    @Test
    void anUndeclaredPolicyRetainsTheExactV1RequestFingerprintAfterReload() throws Exception {
        jobs = new KnowledgeIngestionService(properties, knowledge);
        var input = file();
        var submitted = jobs.submit(OWNER, null, input, null, "old-policy-key", OLD);
        terminal(submitted.id());
        var stored = new FileKnowledgeJobStore(properties, new ObjectMapper()).load().getFirst();
        assertEquals(
                fingerprint(input, null, "\npolicy-v1:[\"travel\",\"2024-01-01\",\"2025-01-01\"]"),
                stored.fingerprint());
        assertNull(stored.plan().policy().audience());
        jobs.close();
        assertTrue(jobs.awaitStopped(5, TimeUnit.SECONDS));
        jobs = new KnowledgeIngestionService(properties, service(null));
        assertEquals(
                submitted.id(), jobs.submit(OWNER, null, input, null, "old-policy-key", OLD).id());
    }

    @Test
    void legacySyncReplacementPreservesAudienceAndExplicitAllRevokesOldEvidence() {
        var probation =
                new KnowledgePolicy(
                        "travel", "2024-01-01", null, KnowledgePolicy.Audience.PROBATION);
        var previous = knowledge.upload(OWNER, null, file(), null, probation);
        var omitted = knowledge.upload(OWNER, null, file(), previous.id());
        assertEquals(previous.version(), omitted.version());
        assertEquals(probation, omitted.policy());
        var dated = knowledge.upload(OWNER, null, file(), previous.id(), NEW);
        assertEquals(previous.version() + 1, dated.version());
        assertEquals(
                new KnowledgePolicy(
                        "travel", "2025-01-01", null, KnowledgePolicy.Audience.PROBATION),
                dated.policy());
        var evidence =
                knowledge.search(OWNER, null, "POLICY-123", 1, null, "2025-06-01").evidence();
        var declaredAll =
                new KnowledgePolicy("travel", "2025-01-01", null, KnowledgePolicy.Audience.ALL);
        var changed = knowledge.upload(OWNER, null, file(), previous.id(), declaredAll);
        assertEquals(dated.version() + 1, changed.version());
        assertEquals(declaredAll, changed.policy());
        assertEquals(
                503,
                assertThrows(
                                ResponseStatusException.class,
                                () ->
                                        knowledge.validateEvidence(
                                                OWNER, null, evidence, "2025-06-01"))
                        .getStatusCode()
                        .value());
        knowledge = service(null);
        assertEquals(declaredAll, knowledge.list(OWNER, null).getFirst().policy());
    }

    @Test
    void asyncLegacyDateReplacementCapturesAudienceAndV1ReplayCannotEraseLaterAll()
            throws Exception {
        var probation =
                new KnowledgePolicy(
                        "travel", "2024-01-01", null, KnowledgePolicy.Audience.PROBATION);
        var previous = knowledge.upload(OWNER, null, file(), null, probation);
        jobs = new KnowledgeIngestionService(properties, knowledge);
        var submitted = jobs.submit(OWNER, null, file(), previous.id(), "old-date-replace", NEW);
        var finished = terminal(submitted.id());
        var retained =
                new KnowledgePolicy(
                        "travel", "2025-01-01", null, KnowledgePolicy.Audience.PROBATION);
        assertEquals(retained, finished.document().policy());
        var stored = new FileKnowledgeJobStore(properties, new ObjectMapper()).load().getFirst();
        assertEquals(retained, stored.plan().policy());
        assertEquals(
                fingerprint(file(), previous.id(), "\npolicy-v1:[\"travel\",\"2025-01-01\",null]"),
                stored.fingerprint());
        var declaredAll =
                new KnowledgePolicy("travel", "2025-01-01", null, KnowledgePolicy.Audience.ALL);
        knowledge.upload(OWNER, null, file(), previous.id(), declaredAll);
        jobs.close();
        assertTrue(jobs.awaitStopped(5, TimeUnit.SECONDS));
        jobs = new KnowledgeIngestionService(properties, service(null));
        var replayed = jobs.submit(OWNER, null, file(), previous.id(), "old-date-replace", NEW);
        assertEquals(submitted.id(), replayed.id());
        assertEquals(finished.document(), replayed.document());
        assertEquals(declaredAll, knowledge.list(OWNER, null).getFirst().policy());
    }

    @Test
    void theSameBytesWithDifferentDeclaredAudiencesRemainDistinct() {
        var probation =
                new KnowledgePolicy(
                        "travel", "2025-01-01", null, KnowledgePolicy.Audience.PROBATION);
        var permanent =
                new KnowledgePolicy(
                        "travel", "2025-01-01", null, KnowledgePolicy.Audience.PERMANENT);
        var first = knowledge.upload(OWNER, null, file(), null, probation);
        var second = knowledge.upload(OWNER, null, file(), null, permanent);
        var duplicate = knowledge.upload(OWNER, null, file(), null, probation);
        assertNotEquals(first.id(), second.id());
        assertEquals(first.id(), duplicate.id());
        assertEquals(2, knowledge.list(OWNER, null).size());
    }

    @Test
    void audienceOnlyMutationDuringAsyncParsingCannotBeOverwrittenByAnOldPlan() throws Exception {
        var probation =
                new KnowledgePolicy(
                        "travel", "2025-01-01", null, KnowledgePolicy.Audience.PROBATION);
        var previous = knowledge.upload(OWNER, null, file(), null, probation);
        var started = new CountDownLatch(1);
        var parser = mock(FileParserService.class);
        when(parser.extractDocument(any(), any(), any()))
                .thenAnswer(
                        call -> {
                            started.countDown();
                            assertTrue(release.await(5, TimeUnit.SECONDS));
                            return KnowledgeStructuredFixtures.plain("POLICY-123 changed content");
                        });
        knowledge = service(parser);
        jobs = new KnowledgeIngestionService(properties, knowledge);
        var submitted = jobs.submit(OWNER, null, file(), previous.id(), "audience-race");
        assertTrue(started.await(5, TimeUnit.SECONDS));
        var permanent =
                new KnowledgePolicy(
                        "travel", "2025-01-01", null, KnowledgePolicy.Audience.PERMANENT);
        var latest = service(null).upload(OWNER, null, file(), previous.id(), permanent);
        release.countDown();
        assertEquals("document_changed", terminal(submitted.id()).failureCode());
        assertEquals(latest, knowledge.list(OWNER, null).getFirst());
        assertEquals(permanent, latest.policy());
    }

    @Test
    void crashRecoveryRequiresTheExactAudienceEvenWithIdenticalPolicyDatesAndText() {
        var journal = new FileKnowledgeJobStore(properties, new ObjectMapper());
        var probation =
                new KnowledgePolicy(
                        "travel", "2025-01-01", null, KnowledgePolicy.Audience.PROBATION);
        var permanent =
                new KnowledgePolicy(
                        "travel", "2025-01-01", null, KnowledgePolicy.Audience.PERMANENT);
        String text = "POLICY-123 audience recovery";
        var plan = knowledge.plan(OWNER, "policies", "match.txt", null, probation);
        String matchingId = UUID.randomUUID().toString();
        var committed = knowledge.commitJob(OWNER, plan, text, matchingId, ignored -> {});
        String mismatchId = UUID.randomUUID().toString();
        var actual = knowledge.plan(OWNER, "policies", "mismatch.txt", null, permanent);
        knowledge.commitJob(OWNER, actual, text, mismatchId, ignored -> {});
        var wrong =
                new KnowledgeService.JobPlan(
                        actual.documentId(), 0, "policies", "mismatch.txt", probation);
        String normalized = new KnowledgeChunker(properties).normalize(text);
        String structure =
                new FileKnowledgeStore(properties, new ObjectMapper())
                        .get(OWNER, committed.id())
                        .orElseThrow()
                        .structure()
                        .structureDigest();
        saveIndexing(journal, matchingId, plan, normalized, structure);
        saveIndexing(journal, mismatchId, wrong, normalized, structure);
        jobs = new KnowledgeIngestionService(properties, knowledge, journal);
        assertEquals(KnowledgeModels.IngestionState.succeeded, jobs.get(OWNER, matchingId).state());
        assertEquals(probation, jobs.get(OWNER, matchingId).document().policy());
        assertEquals("commit_uncertain", jobs.get(OWNER, mismatchId).failureCode());
        assertNull(jobs.get(OWNER, mismatchId).document());
    }

    @Test
    void cancelledAudienceIngestionCannotPublishWhenAParserConsumesInterruption() throws Exception {
        var started = new CountDownLatch(1);
        var parser = mock(FileParserService.class);
        when(parser.extractDocument(any(), any(), any()))
                .thenAnswer(
                        call -> {
                            started.countDown();
                            boolean waiting = true;
                            while (waiting) {
                                try {
                                    assertTrue(release.await(5, TimeUnit.SECONDS));
                                    waiting = false;
                                } catch (InterruptedException ignored) {
                                }
                            }
                            return KnowledgeStructuredFixtures.plain(
                                    "POLICY-123 cancelled declaration");
                        });
        knowledge = service(parser);
        jobs = new KnowledgeIngestionService(properties, knowledge);
        var policy =
                new KnowledgePolicy("travel", "2025-01-01", null, KnowledgePolicy.Audience.ALL);
        var submitted = jobs.submit(OWNER, null, file(), null, "cancelled-audience", policy);
        assertTrue(started.await(5, TimeUnit.SECONDS));
        assertEquals(
                KnowledgeModels.IngestionState.cancelled,
                jobs.cancel(OWNER, submitted.id()).state());
        release.countDown();
        jobs.close();
        assertTrue(jobs.awaitStopped(5, TimeUnit.SECONDS));
        assertTrue(knowledge.list(OWNER, null).isEmpty());
    }

    private String fingerprint(MockMultipartFile input, String replaceId, String suffix)
            throws Exception {
        String rawHash =
                HexFormat.of()
                        .formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes()));
        return FileKnowledgeStore.hash(
                "default\npolicy.txt\n"
                        + replaceId
                        + "\n"
                        + rawHash
                        + "\n"
                        + knowledge.ingestionProfile()
                        + suffix);
    }

    private void saveIndexing(
            FileKnowledgeJobStore journal,
            String id,
            KnowledgeService.JobPlan plan,
            String text,
            String structure) {
        String now = Instant.now().toString();
        var job =
                new KnowledgeModels.IngestionJob(
                        id,
                        "policies",
                        plan.sourceName(),
                        null,
                        KnowledgeModels.IngestionState.indexing,
                        now,
                        now,
                        null,
                        null);
        journal.save(
                new FileKnowledgeJobStore.StoredJob(
                        OWNER, job, plan, id, id, FileKnowledgeStore.hash(text), structure));
    }
}
