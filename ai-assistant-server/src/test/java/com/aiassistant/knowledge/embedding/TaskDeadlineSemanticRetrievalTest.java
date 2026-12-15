package com.aiassistant.knowledge.embedding;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.execution.TaskDeadlineExceededException;
import com.aiassistant.execution.TaskExecutionControl;
import com.aiassistant.knowledge.KnowledgeModels;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class TaskDeadlineSemanticRetrievalTest {
    private static final KnowledgeModels.Scope ALICE = new KnowledgeModels.Scope("tenant", "alice");
    private static final KnowledgeModels.Scope BOB = new KnowledgeModels.Scope("tenant", "bob");

    @Test
    void controlledSearchMaterializesMissingVectorsInMemoryWithoutCallingPersist()
            throws Exception {
        var provider = new Provider();
        var semantic = semantic(provider, settings());
        var original = document("document-a", "private source");
        var writes = new AtomicInteger();
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        try (var ignored = control.install()) {
            var result =
                    semantic.searchSnapshot(
                            ALICE,
                            "policies",
                            "question",
                            4,
                            () -> List.of(original),
                            prepared -> writes.incrementAndGet(),
                            () -> Optional.of("revision-a"));
            assertEquals(1, result.evidence().size());
            assertEquals(2, provider.embeds.get(), "document materialization plus query embedding");
            assertEquals(0, writes.get());
            assertNull(original.embeddings());
            assertEquals(1, cache(semantic).size());
            var cached =
                    semantic.searchSnapshot(
                            ALICE,
                            "policies",
                            "next question",
                            4,
                            () -> {
                                throw new AssertionError("cache hit must not load documents");
                            },
                            prepared -> writes.incrementAndGet(),
                            () -> Optional.of("revision-a"));
            assertEquals(1, cached.evidence().size());
            assertEquals(3, provider.embeds.get());
            assertEquals(0, writes.get());
        }
    }

    @Test
    void lateDocumentEmbeddingCannotPersistOrPublishAnIndex() throws Exception {
        var provider = new Provider();
        var semantic = semantic(provider, settings());
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        provider.duringEmbed =
                () -> {
                    control.expire();
                    Thread.interrupted();
                };
        var writes = new AtomicInteger();
        try (var ignored = control.install()) {
            var error =
                    assertThrows(
                            TaskDeadlineExceededException.class,
                            () ->
                                    semantic.searchSnapshot(
                                            ALICE,
                                            "policies",
                                            "question",
                                            4,
                                            () -> List.of(document("document-a", "source")),
                                            prepared -> writes.incrementAndGet(),
                                            () -> Optional.of("revision-a")));
            assertEquals(TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED, error.reason());
        }
        assertEquals(1, provider.embeds.get(), "no subsequent query embedding");
        assertEquals(0, writes.get());
        assertTrue(cache(semantic).isEmpty());
    }

    @Test
    void lateQueryEmbeddingCannotPublishOrEvictAnotherOwnersCachedIndex() throws Exception {
        var provider = new Provider();
        var semantic = semantic(provider, settings());
        var prepared = semantic.prepare(document("document-a", "source"));
        semantic.searchSnapshot(
                BOB,
                "policies",
                "warm query",
                4,
                () -> List.of(prepared),
                ignored -> fail("already prepared"),
                () -> Optional.of("revision-b"));
        var before = Map.copyOf(cache(semantic));
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        provider.duringEmbed =
                () -> {
                    control.expire();
                    Thread.interrupted();
                };
        try (var ignored = control.install()) {
            assertThrows(
                    TaskDeadlineExceededException.class,
                    () ->
                            semantic.searchSnapshot(
                                    ALICE,
                                    "policies",
                                    "late query",
                                    4,
                                    () -> List.of(prepared),
                                    item -> fail("controlled query cannot persist"),
                                    () -> Optional.of("revision-a")));
        }
        assertEquals(before, cache(semantic));
        provider.duringEmbed = () -> {};
        assertEquals(
                1,
                semantic.searchSnapshot(
                                BOB,
                                "policies",
                                "recovery",
                                4,
                                () -> {
                                    throw new AssertionError("another owner's cache was evicted");
                                },
                                ignored -> fail("already prepared"),
                                () -> Optional.of("revision-b"))
                        .evidence()
                        .size());
    }

    @Test
    void expiryImmediatelyBeforeCachePublicationCannotInsertOrRemoveEntries() throws Exception {
        var provider = new Provider();
        var current = new AtomicReference<TaskExecutionControl>();
        var props =
                new EmbeddingProperties() {
                    @Override
                    public int getMaxCachedVectorValues() {
                        if (current.get() != null) current.get().expire();
                        return 2_000_000;
                    }
                };
        props.setDimensions(2);
        var semantic = semantic(provider, props);
        var prepared = semantic.prepare(document("document-a", "source"));
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        current.set(control);
        try (var ignored = control.install()) {
            assertThrows(
                    TaskDeadlineExceededException.class,
                    () ->
                            semantic.searchSnapshot(
                                    ALICE,
                                    "policies",
                                    "question",
                                    4,
                                    () -> List.of(prepared),
                                    item -> fail("controlled persist"),
                                    () -> Optional.of("revision-a")));
        }
        assertTrue(cache(semantic).isEmpty());
    }

    @Test
    void modelCallbackThatExpiresAndThrowsKeepsTheTaskReason() throws Exception {
        var provider = new Provider();
        var semantic = semantic(provider, settings());
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        provider.duringModel =
                () -> {
                    control.cancel();
                    throw new IllegalStateException("host details");
                };
        try (var ignored = control.install()) {
            var error =
                    assertThrows(
                            TaskDeadlineExceededException.class,
                            () ->
                                    semantic.searchSnapshot(
                                            ALICE,
                                            "policies",
                                            "question",
                                            4,
                                            () -> {
                                                throw new AssertionError("expired source callback");
                                            },
                                            item -> fail("controlled persist"),
                                            () -> Optional.of("revision-a")));
            assertEquals(TaskDeadlineExceededException.Reason.CLIENT_CANCELLED, error.reason());
        }
        assertEquals(0, provider.embeds.get());
        assertTrue(cache(semantic).isEmpty());
    }

    @Test
    void storeAndEmbeddingCallbacksRunOutsideParentAndCachePublicationLocks() throws Exception {
        var provider = new Provider();
        var semantic = semantic(provider, settings());
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        var callbacks = new AtomicInteger();
        try (var worker = Executors.newSingleThreadExecutor();
                var ignored = control.install()) {
            Runnable assertUnlocked =
                    () -> {
                        assertFalse(Thread.holdsLock(semantic));
                        assertDoesNotThrow(
                                () ->
                                        worker.submit(
                                                        () ->
                                                                control.commit(
                                                                        callbacks::incrementAndGet))
                                                .get(2, TimeUnit.SECONDS));
                    };
            provider.duringEmbed = assertUnlocked;
            provider.duringModel = assertUnlocked;
            var result =
                    semantic.searchSnapshot(
                            ALICE,
                            "policies",
                            "question",
                            4,
                            () -> {
                                assertUnlocked.run();
                                return List.of(document("document-a", "source"));
                            },
                            item -> fail("controlled query cannot persist"),
                            () -> {
                                assertUnlocked.run();
                                return Optional.of("revision-a");
                            });
            assertEquals(1, result.evidence().size());
            assertTrue(callbacks.get() > 3);
        }
    }

    @Test
    void uncontrolledSearchStillPersistsLazyDocumentVectorsAndReloadsTheStore() {
        var provider = new Provider();
        var semantic = semantic(provider, settings());
        var stored = new AtomicReference<>(document("document-a", "source"));
        var writes = new AtomicInteger();
        var result =
                semantic.searchSnapshot(
                        ALICE,
                        "policies",
                        "question",
                        4,
                        () -> List.of(stored.get()),
                        prepared -> {
                            writes.incrementAndGet();
                            stored.set(prepared);
                        },
                        () -> Optional.of("revision-" + writes.get()));
        assertEquals(1, writes.get());
        assertNotNull(stored.get().embeddings());
        assertEquals(1, result.evidence().size());
    }

    @Test
    void expiryWhileWaitingForCacheLookupCannotChangeItsLruOrder() throws Exception {
        var provider = new Provider();
        var semantic = new KnowledgeSemanticRetrieval(provider, settings(), 2, 1_000_000);
        var prepared = semantic.prepare(document("document-a", "source"));
        for (var owner : List.of(ALICE, BOB)) {
            semantic.searchSnapshot(
                    owner,
                    "policies",
                    "warm",
                    4,
                    () -> List.of(prepared),
                    item -> fail("already prepared"),
                    () -> Optional.of("revision"));
        }
        var originalOrder = List.copyOf(cache(semantic).keySet());
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        var entered = new CountDownLatch(1);
        var thread = new AtomicReference<Thread>();
        try (var worker = Executors.newSingleThreadExecutor()) {
            java.util.concurrent.Future<TaskDeadlineExceededException> future;
            synchronized (semantic) {
                future =
                        worker.submit(
                                () -> {
                                    thread.set(Thread.currentThread());
                                    try (var ignored = control.install()) {
                                        return assertThrows(
                                                TaskDeadlineExceededException.class,
                                                () ->
                                                        semantic.searchSnapshot(
                                                                ALICE,
                                                                "policies",
                                                                "question",
                                                                4,
                                                                () -> {
                                                                    throw new AssertionError(
                                                                            "warm cache");
                                                                },
                                                                item -> fail("controlled persist"),
                                                                () -> {
                                                                    entered.countDown();
                                                                    return Optional.of("revision");
                                                                }));
                                    }
                                });
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                awaitCacheMonitor(thread.get());
                control.expire();
            }
            assertEquals(
                    TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED,
                    future.get(2, TimeUnit.SECONDS).reason());
        }
        assertEquals(originalOrder, List.copyOf(cache(semantic).keySet()));
    }

    @Test
    void expiryWhileWaitingToRetainCannotEvictAnotherOwnerOrPublishTheNewIndex() throws Exception {
        var provider = new Provider();
        var beforePublish = new CountDownLatch(1);
        var allowPublish = new CountDownLatch(1);
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        var props =
                new EmbeddingProperties() {
                    @Override
                    public int getMaxCachedVectorValues() {
                        if (armed.get()) {
                            beforePublish.countDown();
                            assertDoesNotThrow(
                                    () -> assertTrue(allowPublish.await(2, TimeUnit.SECONDS)));
                        }
                        return 2_000_000;
                    }
                };
        props.setDimensions(2);
        var semantic = semantic(provider, props);
        var prepared = semantic.prepare(document("document-a", "source"));
        semantic.searchSnapshot(
                BOB,
                "policies",
                "warm",
                4,
                () -> List.of(prepared),
                item -> fail("already prepared"),
                () -> Optional.of("revision-b"));
        var before = Map.copyOf(cache(semantic));
        armed.set(true);
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        var thread = new AtomicReference<Thread>();
        try (var worker = Executors.newSingleThreadExecutor()) {
            var future =
                    worker.submit(
                            () -> {
                                thread.set(Thread.currentThread());
                                try (var ignored = control.install()) {
                                    return assertThrows(
                                            TaskDeadlineExceededException.class,
                                            () ->
                                                    semantic.searchSnapshot(
                                                            ALICE,
                                                            "policies",
                                                            "question",
                                                            4,
                                                            () -> List.of(prepared),
                                                            item -> fail("controlled persist"),
                                                            () -> Optional.of("revision-a")));
                                }
                            });
            assertTrue(beforePublish.await(2, TimeUnit.SECONDS));
            synchronized (semantic) {
                allowPublish.countDown();
                awaitCacheMonitor(thread.get());
                control.expire();
            }
            assertEquals(
                    TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED,
                    future.get(2, TimeUnit.SECONDS).reason());
        }
        assertEquals(before, cache(semantic));
    }

    private static void awaitCacheMonitor(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (thread.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
            java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        assertEquals(
                Thread.State.BLOCKED,
                thread.getState(),
                "worker must be waiting on the cache monitor");
    }

    private static EmbeddingProperties settings() {
        var settings = new EmbeddingProperties();
        settings.setDimensions(2);
        return settings;
    }

    private static KnowledgeSemanticRetrieval semantic(
            Provider provider, EmbeddingProperties settings) {
        return new KnowledgeSemanticRetrieval(provider, settings, 1, 1_000_000);
    }

    private static Map<?, ?> cache(KnowledgeSemanticRetrieval semantic) throws Exception {
        var field = KnowledgeSemanticRetrieval.class.getDeclaredField("cache");
        field.setAccessible(true);
        return (Map<?, ?>) field.get(semantic);
    }

    private static KnowledgeModels.Document document(String id, String text) {
        String hash;
        try {
            hash =
                    HexFormat.of()
                            .formatHex(
                                    MessageDigest.getInstance("SHA-256")
                                            .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception impossible) {
            throw new AssertionError(impossible);
        }
        return new KnowledgeModels.Document(
                id,
                "policies",
                "policy.txt",
                1,
                "2026-12-07T00:00:00Z",
                "2026-12-07T00:00:00Z",
                hash,
                text.length(),
                List.of(new KnowledgeModels.Chunk("chunk-1", 0, "heading", 0, text.length(), text)),
                "ingestion-1");
    }

    private static final class Provider implements EmbeddingProvider {
        private final AtomicInteger embeds = new AtomicInteger();
        private Runnable duringEmbed = () -> {};
        private Runnable duringModel = () -> {};

        @Override
        public Model model() {
            duringModel.run();
            return new Model("controlled", "test", "1", 2);
        }

        @Override
        public List<List<Double>> embed(List<String> inputs) {
            embeds.incrementAndGet();
            duringEmbed.run();
            return inputs.stream().map(ignored -> List.of(1d, 0d)).toList();
        }
    }
}
