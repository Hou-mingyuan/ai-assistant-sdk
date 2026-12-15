package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.execution.TaskDeadlineExceededException;
import com.aiassistant.execution.TaskExecutionControl;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Actual lexical retrieval over a controlled host store; host I/O may outlive cancellation. */
class TaskDeadlineKnowledgeCacheTest {
    private static final KnowledgeModels.Scope ALICE = new KnowledgeModels.Scope("tenant", "alice");
    private static final KnowledgeModels.Scope BOB = new KnowledgeModels.Scope("tenant", "bob");
    private static final String COLLECTION = "policies";
    private static final String QUERY = "CACHE-DEADLINE-73";
    private static final String TEXT = QUERY + " 住宿报销上限600元";

    private enum StoreBoundary {
        INITIAL_REVISION,
        LIST,
        FINAL_REVISION
    }

    private enum CapacityBoundary {
        CHARACTERS,
        INDEX_COUNT
    }

    @ParameterizedTest
    @EnumSource(StoreBoundary.class)
    void expiryInsideAStoreCallbackCannotPublishAfterTheCallbackClearsInterrupt(
            StoreBoundary boundary) throws Exception {
        var store = new ControlledStore();
        var knowledge = knowledge(store, 8);
        var control = control();
        var swallowed = new AtomicInteger();
        store.at(
                boundary,
                () -> {
                    Thread.currentThread().interrupt();
                    control.expire();
                    if (Thread.interrupted()) swallowed.incrementAndGet();
                });
        try (var ignored = control.install()) {
            var failure =
                    assertThrows(
                            TaskDeadlineExceededException.class, () -> search(knowledge, ALICE));
            assertEquals(TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED, failure.reason());
            assertFalse(Thread.currentThread().isInterrupted());
            assertThrows(TaskDeadlineExceededException.class, control::check);
        }
        assertEquals(1, swallowed.get());
        assertTrue(cache(knowledge).isEmpty(), "expired store work cannot seed a lexical index");
        assertEquals(0, cachedChars(knowledge));
        assertEquals(
                boundary == StoreBoundary.FINAL_REVISION ? 2 : 1,
                store.revisionCount(ALICE),
                "expired list work must not start a subsequent revision read");
        if (boundary == StoreBoundary.INITIAL_REVISION)
            assertEquals(0, store.loads.get(), "expiry during the first revision forbids list");

        store.clearCallbacks();
        int beforeRebuild = store.loads.get();
        try (var ignored = control().install()) {
            assertEvidence(search(knowledge, ALICE), "alice-source");
            assertEquals(
                    beforeRebuild + 1,
                    store.loads.get(),
                    "valid work must rebuild the missing index");
            assertEquals(1, cache(knowledge).size());
            assertTrue(cachedChars(knowledge) > 0);
            for (int attempt = 0; attempt < 3; attempt++)
                assertEvidence(search(knowledge, ALICE), "alice-source");
            assertEquals(
                    beforeRebuild + 1,
                    store.loads.get(),
                    "subsequent valid searches reuse the rebuilt index");
        }
    }

    @ParameterizedTest
    @EnumSource(StoreBoundary.class)
    void blockedStoreIoDoesNotHoldTheParentGateOrDelayCancellationDelivery(StoreBoundary boundary)
            throws Exception {
        var store = new ControlledStore();
        var knowledge = knowledge(store, 8);
        var control = control();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var swallowed = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        var workerThread = new AtomicReference<Thread>();
        store.at(
                boundary,
                () -> {
                    assertFalse(
                            Thread.holdsLock(knowledge),
                            "index-building store I/O must not hold the cache monitor");
                    entered.countDown();
                    awaitIgnoringInterrupt(release, swallowed);
                });
        try (var worker = Executors.newSingleThreadExecutor();
                var probe = Executors.newSingleThreadExecutor();
                var registration = control.register(cancelled::countDown)) {
            var result =
                    worker.submit(
                            () -> {
                                workerThread.set(Thread.currentThread());
                                try (var ignored = control.install()) {
                                    return search(knowledge, ALICE);
                                }
                            });
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                var parentGateEntered = new AtomicInteger();
                probe.submit(() -> control.commit(parentGateEntered::incrementAndGet))
                        .get(2, TimeUnit.SECONDS);
                assertEquals(
                        1,
                        parentGateEntered.get(),
                        "another thread must enter the parent gate while store I/O is blocked");
                workerThread.get().interrupt();
                assertTrue(
                        swallowed.await(2, TimeUnit.SECONDS),
                        "the host store actually swallowed the worker interrupt");
                probe.submit(control::expire).get(2, TimeUnit.SECONDS);
                assertTrue(
                        cancelled.await(2, TimeUnit.SECONDS),
                        "registered cancellation must be delivered before the store is released");
                assertFalse(
                        result.isDone(),
                        "logical cancellation does not pretend the blocked host callback exited");
                assertThrows(TaskDeadlineExceededException.class, control::check);
            } finally {
                release.countDown();
            }
            var failure =
                    assertThrows(ExecutionException.class, () -> result.get(2, TimeUnit.SECONDS));
            assertInstanceOf(TaskDeadlineExceededException.class, failure.getCause());
            assertEquals(
                    TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED,
                    ((TaskDeadlineExceededException) failure.getCause()).reason());
        }
        assertTrue(cache(knowledge).isEmpty());
        assertEquals(0, cachedChars(knowledge));
        assertEquals(boundary == StoreBoundary.FINAL_REVISION ? 2 : 1, store.revisionCount(ALICE));
    }

    @ParameterizedTest
    @EnumSource(CapacityBoundary.class)
    void capacityCallbacksRunOutsideTheParentGateAndCannotPublishAfterExpiry(
            CapacityBoundary boundary) throws Exception {
        var callback = new AtomicReference<Runnable>(() -> {});
        var secondGetterCalls = new AtomicInteger();
        var properties =
                new KnowledgeProperties() {
                    @Override
                    public long getMaxCachedIndexChars() {
                        if (boundary == CapacityBoundary.CHARACTERS) callback.get().run();
                        return super.getMaxCachedIndexChars();
                    }

                    @Override
                    public int getMaxCachedIndexes() {
                        secondGetterCalls.incrementAndGet();
                        if (boundary == CapacityBoundary.INDEX_COUNT) callback.get().run();
                        return super.getMaxCachedIndexes();
                    }
                };
        properties.setRetrievalMode("lexical");
        properties.setMaxCachedIndexes(1);
        var store = new ControlledStore();
        var knowledge = new KnowledgeService(properties, store);
        try (var ignored = control().install()) {
            assertEvidence(search(knowledge, BOB), "bob-source");
        }
        var before = cache(knowledge);
        long beforeChars = cachedChars(knowledge);
        var control = control();
        var probes = new AtomicInteger();
        int secondGetterBaseline = secondGetterCalls.get();
        try (var probe = Executors.newSingleThreadExecutor()) {
            callback.set(
                    () -> {
                        assertFalse(Thread.holdsLock(knowledge));
                        assertDoesNotThrow(
                                () ->
                                        probe.submit(() -> control.commit(probes::incrementAndGet))
                                                .get(2, TimeUnit.SECONDS));
                        control.expire();
                        Thread.interrupted();
                    });
            try (var ignored = control.install()) {
                assertThrows(TaskDeadlineExceededException.class, () -> search(knowledge, ALICE));
            }
        } finally {
            callback.set(() -> {});
        }
        assertEquals(1, probes.get());
        assertEquals(
                secondGetterBaseline + (boundary == CapacityBoundary.INDEX_COUNT ? 1 : 0),
                secondGetterCalls.get(),
                "expiry must stop the next host callback");
        assertEquals(before, cache(knowledge));
        assertEquals(beforeChars, cachedChars(knowledge));
        int beforeHit = store.loads.get();
        try (var ignored = control().install()) {
            assertEvidence(search(knowledge, BOB), "bob-source");
        }
        assertEquals(beforeHit, store.loads.get());
    }

    @Test
    void expiredRefreshCannotEvictAnotherOwnersIndexAtCapacity() throws Exception {
        var store = new ControlledStore();
        var knowledge = knowledge(store, 1);
        try (var ignored = control().install()) {
            assertEvidence(search(knowledge, BOB), "bob-source");
        }
        var before = cache(knowledge);
        long beforeChars = cachedChars(knowledge);
        var expired = control();
        store.at(
                StoreBoundary.FINAL_REVISION,
                () -> {
                    expired.expire();
                    Thread.interrupted();
                });
        try (var ignored = expired.install()) {
            assertThrows(TaskDeadlineExceededException.class, () -> search(knowledge, ALICE));
        }
        assertEquals(before, cache(knowledge));
        assertEquals(beforeChars, cachedChars(knowledge));
        store.clearCallbacks();
        int beforeHit = store.loads.get();
        try (var ignored = control().install()) {
            assertEvidence(search(knowledge, BOB), "bob-source");
        }
        assertEquals(
                beforeHit,
                store.loads.get(),
                "an expired owner cannot evict another owner's hot index");
    }

    @Test
    void expiryDuringTheRevisionOfACacheHitRejectsEvidenceAndKeepsTheAcceptedIndex()
            throws Exception {
        var store = new ControlledStore();
        var knowledge = knowledge(store, 8);
        try (var ignored = control().install()) {
            assertEvidence(search(knowledge, ALICE), "alice-source");
        }
        var before = cache(knowledge);
        long beforeChars = cachedChars(knowledge);
        int beforeHit = store.loads.get();
        var expired = control();
        store.at(
                StoreBoundary.INITIAL_REVISION,
                () -> {
                    Thread.currentThread().interrupt();
                    expired.expire();
                    assertTrue(Thread.interrupted());
                });
        try (var ignored = expired.install()) {
            assertThrows(TaskDeadlineExceededException.class, () -> search(knowledge, ALICE));
        }
        assertEquals(before, cache(knowledge));
        assertEquals(beforeChars, cachedChars(knowledge));
        assertEquals(beforeHit, store.loads.get());
        store.clearCallbacks();
        try (var ignored = control().install()) {
            assertEvidence(search(knowledge, ALICE), "alice-source");
        }
        assertEquals(
                beforeHit,
                store.loads.get(),
                "later valid work can reuse the already accepted index");
    }

    @Test
    void expiryWhilePublicationWaitsForTheCacheMonitorCannotInsertOrEvictAnIndex()
            throws Exception {
        var store = new ControlledStore();
        var knowledge = knowledge(store, 1);
        try (var ignored = control().install()) {
            assertEvidence(search(knowledge, BOB), "bob-source");
        }
        var before = cache(knowledge);
        long beforeChars = cachedChars(knowledge);
        var control = control();
        var finishedRead = new CountDownLatch(1);
        var mayReturn = new CountDownLatch(1);
        var workerThread = new AtomicReference<Thread>();
        store.at(
                StoreBoundary.FINAL_REVISION,
                () -> {
                    finishedRead.countDown();
                    awaitIgnoringInterrupt(mayReturn, new CountDownLatch(0));
                });
        try (var worker = Executors.newSingleThreadExecutor()) {
            var result =
                    worker.submit(
                            () -> {
                                workerThread.set(Thread.currentThread());
                                try (var ignored = control.install()) {
                                    return search(knowledge, ALICE);
                                }
                            });
            try {
                assertTrue(finishedRead.await(2, TimeUnit.SECONDS));
                synchronized (knowledge) {
                    mayReturn.countDown();
                    long waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                    while (!blockedOn(workerThread.get(), knowledge)
                            && System.nanoTime() < waitUntil) Thread.sleep(1);
                    assertTrue(blockedOn(workerThread.get(), knowledge));
                    control.expire();
                }
            } finally {
                mayReturn.countDown();
            }
            var failure =
                    assertThrows(ExecutionException.class, () -> result.get(2, TimeUnit.SECONDS));
            assertInstanceOf(TaskDeadlineExceededException.class, failure.getCause());
        }
        assertEquals(before, cache(knowledge));
        assertEquals(beforeChars, cachedChars(knowledge));
        store.clearCallbacks();
        int beforeHit = store.loads.get();
        try (var ignored = control().install()) {
            assertEvidence(search(knowledge, BOB), "bob-source");
        }
        assertEquals(beforeHit, store.loads.get());
    }

    private static TaskExecutionControl control() {
        return TaskExecutionControl.start(Duration.ofSeconds(30));
    }

    private static KnowledgeService knowledge(ControlledStore store, int capacity) {
        var properties = new KnowledgeProperties();
        properties.setRetrievalMode("lexical");
        properties.setMaxCachedIndexes(capacity);
        return new KnowledgeService(properties, store);
    }

    private static KnowledgeModels.SearchResult search(
            KnowledgeService knowledge, KnowledgeModels.Scope scope) {
        return knowledge.search(scope, COLLECTION, QUERY, 3, "lexical", "2026-12-07");
    }

    private static void assertEvidence(KnowledgeModels.SearchResult result, String documentId) {
        assertEquals("lexical", result.retrievalMode());
        assertEquals(1, result.evidence().size());
        assertEquals(documentId, result.evidence().getFirst().documentId());
        assertEquals(TEXT, result.evidence().getFirst().text());
    }

    private static Map<?, ?> cache(KnowledgeService knowledge) throws Exception {
        var field = KnowledgeService.class.getDeclaredField("indexes");
        field.setAccessible(true);
        synchronized (knowledge) {
            return Map.copyOf((Map<?, ?>) field.get(knowledge));
        }
    }

    private static long cachedChars(KnowledgeService knowledge) throws Exception {
        var field = KnowledgeService.class.getDeclaredField("cachedChars");
        field.setAccessible(true);
        synchronized (knowledge) {
            return field.getLong(knowledge);
        }
    }

    private static boolean blockedOn(Thread thread, Object monitor) {
        var info =
                java.lang.management.ManagementFactory.getThreadMXBean()
                        .getThreadInfo(thread.threadId());
        return info != null
                && info.getThreadState() == Thread.State.BLOCKED
                && info.getLockInfo() != null
                && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(monitor);
    }

    private static void awaitIgnoringInterrupt(CountDownLatch release, CountDownLatch swallowed) {
        boolean returned = false;
        while (!returned) {
            try {
                release.await();
                returned = true;
            } catch (InterruptedException ignored) {
                swallowed.countDown();
            }
        }
        Thread.interrupted();
    }

    private static KnowledgeModels.Document document(String id) {
        return new KnowledgeModels.Document(
                id,
                COLLECTION,
                id + ".md",
                1,
                "2026-12-07T00:00:00Z",
                "2026-12-07T00:00:00Z",
                "hash-" + id,
                TEXT.length(),
                List.of(
                        new KnowledgeModels.Chunk(
                                id + "-chunk", 0, "报销制度", 0, TEXT.length(), TEXT)),
                "ingestion-" + id);
    }

    private static final class ControlledStore implements KnowledgeStore {
        private final Map<KnowledgeModels.Scope, KnowledgeModels.Document> documents =
                new ConcurrentHashMap<>(
                        Map.of(ALICE, document("alice-source"), BOB, document("bob-source")));
        private final AtomicInteger loads = new AtomicInteger();
        private final Map<KnowledgeModels.Scope, AtomicInteger> revisionReads =
                new ConcurrentHashMap<>();
        private volatile Consumer<KnowledgeModels.Scope> beforeList = ignored -> {};
        private volatile BiConsumer<KnowledgeModels.Scope, Integer> beforeRevision =
                (scope, count) -> {};

        private void at(StoreBoundary boundary, Runnable callback) {
            clearCallbacks();
            revisionReads.clear();
            if (boundary == StoreBoundary.LIST) {
                beforeList =
                        scope -> {
                            if (scope.equals(ALICE)) callback.run();
                        };
            } else {
                int target = boundary == StoreBoundary.INITIAL_REVISION ? 1 : 2;
                beforeRevision =
                        (scope, count) -> {
                            if (scope.equals(ALICE) && count == target) callback.run();
                        };
            }
        }

        private void clearCallbacks() {
            beforeList = ignored -> {};
            beforeRevision = (scope, count) -> {};
        }

        private int revisionCount(KnowledgeModels.Scope scope) {
            var count = revisionReads.get(scope);
            return count == null ? 0 : count.get();
        }

        @Override
        public List<KnowledgeModels.Document> list(KnowledgeModels.Scope scope) {
            loads.incrementAndGet();
            beforeList.accept(scope);
            var document = documents.get(scope);
            return document == null ? List.of() : List.of(document);
        }

        @Override
        public Optional<KnowledgeModels.Document> get(KnowledgeModels.Scope scope, String id) {
            return Optional.ofNullable(documents.get(scope))
                    .filter(document -> document.id().equals(id));
        }

        @Override
        public void save(KnowledgeModels.Scope scope, KnowledgeModels.Document document) {
            throw new AssertionError("search must not persist documents");
        }

        @Override
        public boolean delete(KnowledgeModels.Scope scope, String id) {
            throw new AssertionError("search must not delete documents");
        }

        @Override
        public Optional<String> revision(KnowledgeModels.Scope scope) {
            int count =
                    revisionReads
                            .computeIfAbsent(scope, ignored -> new AtomicInteger())
                            .incrementAndGet();
            beforeRevision.accept(scope, count);
            return Optional.of("revision-" + scope.userId());
        }
    }
}
