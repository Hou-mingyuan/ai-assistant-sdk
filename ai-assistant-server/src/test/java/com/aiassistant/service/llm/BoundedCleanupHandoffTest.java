package com.aiassistant.service.llm;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Admission reserves cleanup capacity before host work; host completion returns that capacity. */
class BoundedCleanupHandoffTest {
    private static final Duration DEADLINE = Duration.ofSeconds(3);

    @Test
    void reservationsSaturateBeforeAnyHostCallbackCanRun() {
        try (var handoff = new BoundedCleanupHandoff("cleanup-reserved", 1, 2);
                var first = handoff.reserve();
                var second = handoff.reserve()) {
            var invoked = new AtomicInteger();
            assertEquals(0, handoff.availablePermits());
            assertThrows(
                    RejectedExecutionException.class,
                    () -> handoff.reserve().submit(invoked::incrementAndGet));
            assertEquals(0, invoked.get(), "rejected admission cannot run host cleanup inline");
            first.close();
            assertEquals(1, handoff.availablePermits());
            try (var replacement = handoff.reserve()) {
                assertEquals(0, handoff.availablePermits());
            }
            assertEquals(1, handoff.availablePermits());
        }
    }

    @Test
    void submittedAndQueuedTasksRetainCapacityAndNeverRunOnTheSubmittingThread() throws Exception {
        var first = new Gate();
        var second = new Gate();
        Thread caller = Thread.currentThread();
        try (var handoff = new BoundedCleanupHandoff("cleanup-queue", 1, 2);
                var running = handoff.reserve();
                var queued = handoff.reserve()) {
            try {
                assertTrue(running.submit(first::run));
                reached(first.entered);
                assertTrue(queued.submit(second::run));
                running.close();
                queued.close();
                assertEquals(0, handoff.availablePermits());
                assertEquals(
                        1L,
                        second.entered.getCount(),
                        "the sole worker is still inside first host");
                assertThrows(RejectedExecutionException.class, handoff::reserve);
                assertNotSame(caller, first.worker.get());
                assertTrue(first.worker.get().isDaemon());

                first.release.countDown();
                reached(second.entered);
                assertEquals(
                        1,
                        handoff.availablePermits(),
                        "first task returned before queued task entered");
                assertEquals(1, first.invocations.get());
                assertEquals(1, second.invocations.get());
                assertNotSame(caller, second.worker.get());
                assertTrue(second.worker.get().isDaemon());
                try (var replacement = handoff.reserve()) {
                    assertEquals(0, handoff.availablePermits());
                }
                assertEquals(1, handoff.availablePermits());
                second.release.countDown();
                allPermitsReturned(handoff, 2);
            } finally {
                first.release.countDown();
                second.release.countDown();
            }
        }
    }

    @Test
    void closingAnUnsubmittedLeaseReleasesOnceAndPermanentlyRejectsSubmission() {
        try (var handoff = new BoundedCleanupHandoff("cleanup-unused", 1, 1)) {
            var lease = handoff.reserve();
            var invoked = new AtomicInteger();
            assertEquals(0, handoff.availablePermits());
            lease.close();
            lease.close();
            assertEquals(1, handoff.availablePermits());
            assertFalse(lease.submit(invoked::incrementAndGet));
            assertFalse(lease.submit(invoked::incrementAndGet));
            assertEquals(0, invoked.get());
            assertEquals(1, handoff.availablePermits());
        }
    }

    @Test
    void closeReturnsWhileHostIsBlockedAndDrainsQueuedAndPreviouslyReservedTasks()
            throws Exception {
        var first = new Gate();
        var second = new Gate();
        var third = new Gate();
        try (var handoff = new BoundedCleanupHandoff("cleanup-drain", 1, 3);
                var running = handoff.reserve();
                var queued = handoff.reserve();
                var reserved = handoff.reserve();
                var closer = Executors.newSingleThreadExecutor()) {
            try {
                assertTrue(running.submit(first::run));
                reached(first.entered);
                assertTrue(queued.submit(second::run));
                closer.submit(handoff::close).get(1, TimeUnit.SECONDS);
                assertEquals(
                        1L,
                        first.exited.getCount(),
                        "close does not await a blocked host callback");
                assertFalse(first.interrupted.get(), "close cannot interrupt host-owned cleanup");
                assertThrows(RejectedExecutionException.class, handoff::reserve);
                assertTrue(
                        reserved.submit(third::run), "an accepted lease remains valid after close");
                handoff.close();
                assertEquals(0, handoff.availablePermits());

                first.release.countDown();
                reached(second.entered);
                assertEquals(1, handoff.availablePermits());
                assertEquals(1L, third.entered.getCount());
                second.release.countDown();
                reached(third.entered);
                assertEquals(2, handoff.availablePermits());
                third.release.countDown();
                allPermitsReturned(handoff, 3);
                assertEquals(
                        List.of(1, 1, 1),
                        List.of(
                                first.invocations.get(),
                                second.invocations.get(),
                                third.invocations.get()));
                assertFalse(first.interrupted.get());
                assertFalse(second.interrupted.get());
                assertFalse(third.interrupted.get());
                assertThrows(RejectedExecutionException.class, handoff::reserve);
            } finally {
                first.release.countDown();
                second.release.countDown();
                third.release.countDown();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"success", "runtime", "error"})
    void callbackTerminationReturnsItsPermitWithoutRetryingAndAllowsTheNextTask(String outcome)
            throws Exception {
        var firstEntered = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var next = new Gate();
        try (var handoff = new BoundedCleanupHandoff("cleanup-outcome", 1, 2);
                var first = handoff.reserve();
                var following = handoff.reserve()) {
            try {
                assertTrue(
                        first.submit(
                                () -> {
                                    calls.incrementAndGet();
                                    firstEntered.countDown();
                                    awaitHostRelease(releaseFirst, new AtomicBoolean());
                                    if ("runtime".equals(outcome))
                                        throw new IllegalStateException("controlled host failure");
                                    if ("error".equals(outcome))
                                        throw new AssertionError("controlled host error");
                                }));
                reached(firstEntered);
                assertTrue(following.submit(next::run));
                assertFalse(first.submit(() -> fail("a submitted lease cannot be replayed")));
                releaseFirst.countDown();
                reached(next.entered);
                assertEquals(
                        1,
                        calls.get(),
                        "a host exception cannot safely be retried after side effects");
                assertEquals(1, handoff.availablePermits());
                first.close();
                assertEquals(
                        1,
                        handoff.availablePermits(),
                        "closing a finished lease cannot return it twice");
                next.release.countDown();
                allPermitsReturned(handoff, 2);
                assertFalse(first.submit(calls::incrementAndGet));
                assertEquals(1, calls.get());
            } finally {
                releaseFirst.countDown();
                next.release.countDown();
            }
        }
    }

    @Test
    void concurrentSubmitTransfersTheSameLeaseAtMostOnce() throws Exception {
        var work = new Gate();
        var ready = new CountDownLatch(8);
        var start = new CountDownLatch(1);
        try (var handoff = new BoundedCleanupHandoff("cleanup-submit-race", 1, 1);
                var lease = handoff.reserve();
                var submitters = Executors.newFixedThreadPool(8)) {
            try {
                var submitted = new ArrayList<Future<Boolean>>();
                for (int index = 0; index < 8; index++) {
                    submitted.add(
                            submitters.submit(
                                    () -> {
                                        ready.countDown();
                                        reached(start);
                                        return lease.submit(work::run);
                                    }));
                }
                reached(ready);
                start.countDown();
                int accepted = 0;
                for (var attempt : submitted) {
                    if (attempt.get(3, TimeUnit.SECONDS)) {
                        accepted++;
                    }
                }
                reached(work.entered);
                assertEquals(1, accepted);
                assertEquals(1, work.invocations.get());
                lease.close();
                assertEquals(0, handoff.availablePermits());
                assertFalse(lease.submit(work::run));
                work.release.countDown();
                allPermitsReturned(handoff, 1);
                assertEquals(1, work.invocations.get());
            } finally {
                start.countDown();
                work.release.countDown();
            }
        }
    }

    @Test
    void closeAndSubmitRaceHasOneOwnerAndNeverLosesOrDuplicatesThePermit() throws Exception {
        var work = new Gate();
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var handoff = new BoundedCleanupHandoff("cleanup-close-race", 1, 1);
                var lease = handoff.reserve();
                var racers = Executors.newFixedThreadPool(2)) {
            try {
                var submission =
                        racers.submit(
                                () -> {
                                    ready.countDown();
                                    reached(start);
                                    return lease.submit(work::run);
                                });
                var closing =
                        racers.submit(
                                () -> {
                                    ready.countDown();
                                    reached(start);
                                    lease.close();
                                    return null;
                                });
                reached(ready);
                start.countDown();
                boolean accepted = submission.get(3, TimeUnit.SECONDS);
                closing.get(3, TimeUnit.SECONDS);
                if (accepted) {
                    reached(work.entered);
                    assertEquals(0, handoff.availablePermits());
                    assertEquals(1, work.invocations.get());
                } else {
                    assertEquals(1, handoff.availablePermits());
                    assertEquals(0, work.invocations.get());
                }
                assertFalse(lease.submit(work::run));
                work.release.countDown();
                allPermitsReturned(handoff, 1);
                assertEquals(accepted ? 1 : 0, work.invocations.get());
            } finally {
                start.countDown();
                work.release.countDown();
            }
        }
    }

    @Test
    void closedHandoffRejectsNewAdmissionWhileUnusedAcceptedLeasesCanStillBeReturned() {
        try (var handoff = new BoundedCleanupHandoff("cleanup-closed", 1, 1)) {
            var lease = handoff.reserve();
            handoff.close();
            assertThrows(RejectedExecutionException.class, handoff::reserve);
            assertEquals(0, handoff.availablePermits());
            lease.close();
            lease.close();
            assertEquals(1, handoff.availablePermits());
            assertThrows(RejectedExecutionException.class, handoff::reserve);
            assertFalse(lease.submit(() -> fail("closed lease must never execute")));
        }
    }

    private static void reached(CountDownLatch signal) throws InterruptedException {
        assertTrue(
                signal.await(3, TimeUnit.SECONDS),
                "controlled worker did not reach the expected boundary");
    }

    private static void allPermitsReturned(BoundedCleanupHandoff handoff, int capacity) {
        await().atMost(DEADLINE)
                .untilAsserted(() -> assertEquals(capacity, handoff.availablePermits()));
    }

    private static void awaitHostRelease(CountDownLatch release, AtomicBoolean interrupted) {
        for (; ; ) {
            try {
                release.await();
                return;
            } catch (InterruptedException consumed) {
                // Model an uncooperative host. The test's finally block always opens this gate.
                interrupted.set(true);
            }
        }
    }

    private static final class Gate {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch exited = new CountDownLatch(1);
        final AtomicInteger invocations = new AtomicInteger();
        final AtomicBoolean interrupted = new AtomicBoolean();
        final AtomicReference<Thread> worker = new AtomicReference<>();

        void run() {
            worker.set(Thread.currentThread());
            invocations.incrementAndGet();
            entered.countDown();
            try {
                awaitHostRelease(release, interrupted);
            } finally {
                exited.countDown();
            }
        }
    }
}
