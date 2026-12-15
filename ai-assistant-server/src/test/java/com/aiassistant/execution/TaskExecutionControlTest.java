package com.aiassistant.execution;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class TaskExecutionControlTest {
    @Test
    void remainingUsesTheOriginalMonotonicBudgetAndExpiresAtTheExactBoundary() {
        var now = new AtomicLong(100);
        var control = TaskExecutionControl.start(Duration.ofNanos(10), now::get);
        assertEquals(10, control.remainingNanos());
        now.set(106);
        assertEquals(Duration.ofNanos(3), control.remaining(Duration.ofNanos(3)));
        assertEquals(Duration.ofNanos(4), control.remaining(Duration.ofSeconds(1)));
        now.set(110);
        var terminal = assertThrows(TaskDeadlineExceededException.class, control::check);
        assertEquals(TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED, terminal.reason());
        assertSame(
                terminal,
                assertThrows(TaskDeadlineExceededException.class, control::remainingNanos));
    }

    @Test
    void oneRemainingReadDoesNotConsumeTheLastNanosecondByReadingTheClockTwice() {
        var now = new AtomicLong();
        var control = TaskExecutionControl.start(Duration.ofNanos(2), now::getAndIncrement);
        assertEquals(1, control.remainingNanos());
        assertThrows(TaskDeadlineExceededException.class, control::check);
    }

    @Test
    void monotonicSubtractionSurvivesSignedClockWrap() {
        var now = new AtomicLong(Long.MAX_VALUE - 2);
        var control = TaskExecutionControl.start(Duration.ofNanos(10), now::get);
        now.set(Long.MIN_VALUE + 2);
        assertEquals(5, control.remainingNanos());
    }

    @Test
    void timeoutAndLocalCapRejectInvalidDurations() {
        assertThrows(NullPointerException.class, () -> TaskExecutionControl.start(null));
        for (var invalid :
                List.of(Duration.ZERO, Duration.ofNanos(-1), Duration.ofSeconds(Long.MAX_VALUE))) {
            assertThrows(IllegalArgumentException.class, () -> TaskExecutionControl.start(invalid));
        }
        var control = TaskExecutionControl.start(Duration.ofSeconds(1));
        assertDoesNotThrow(() -> TaskExecutionControl.start(Duration.ofMinutes(10)));
        assertThrows(
                IllegalArgumentException.class,
                () -> TaskExecutionControl.start(Duration.ofMinutes(10).plusNanos(1)));
        assertThrows(NullPointerException.class, () -> control.remaining(null));
        assertThrows(IllegalArgumentException.class, () -> control.remaining(Duration.ZERO));
        assertThrows(
                IllegalArgumentException.class, () -> control.remaining(Duration.ofSeconds(-1)));
    }

    @Test
    void theFirstTerminalReasonAndExceptionRemainDurable() {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        control.cancel();
        var terminal = assertThrows(TaskDeadlineExceededException.class, control::check);
        control.expire();
        control.cancel();
        assertEquals(TaskDeadlineExceededException.Reason.CLIENT_CANCELLED, terminal.reason());
        assertSame(terminal, assertThrows(TaskDeadlineExceededException.class, control::check));
    }

    @Test
    void cancellationAtTheDeadlineUsesTheDeadlineReason() {
        var now = new AtomicLong();
        var control = TaskExecutionControl.start(Duration.ofNanos(10), now::get);
        now.set(10);
        control.cancel();
        var terminal = assertThrows(TaskDeadlineExceededException.class, control::check);
        assertEquals(TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED, terminal.reason());
    }

    @Test
    void callbacksRunOnceAndABrokenCallbackCannotSkipOtherResources() {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        var calls = new AtomicInteger();
        control.register(
                () -> {
                    throw new AssertionError("host cancellation failure");
                });
        control.register(calls::incrementAndGet);
        control.expire();
        control.cancel();
        assertEquals(1, calls.get());
        assertThrows(TaskDeadlineExceededException.class, control::check);
    }

    @Test
    void lateRegistrationCancelsOutsideTheGateBeforeThrowingTheOriginalException() {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        control.expire();
        var terminal = assertThrows(TaskDeadlineExceededException.class, control::check);
        var calls = new AtomicInteger();
        var received =
                assertThrows(
                        TaskDeadlineExceededException.class,
                        () ->
                                control.register(
                                        () -> {
                                            assertSame(
                                                    terminal,
                                                    assertThrows(
                                                            TaskDeadlineExceededException.class,
                                                            control::check));
                                            calls.incrementAndGet();
                                        }));
        assertSame(terminal, received);
        assertEquals(1, calls.get());
    }

    @Test
    void unregisterDisarmsEvenABatchAlreadyHandedOffButNotYetClaimed() {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        var queued = new ArrayList<Runnable>();
        control.dispatchCancellationWith(queued::add);
        var calls = new AtomicInteger();
        var registration = control.register(calls::incrementAndGet);
        control.expire();
        assertEquals(1, queued.size());
        registration.close();
        queued.getFirst().run();
        assertEquals(0, calls.get());
    }

    @Test
    void successDisarmsCallbacksAndAcceptsOnlyOneFinalResult() {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        var calls = new AtomicInteger();
        control.register(calls::incrementAndGet);
        assertEquals("accepted", control.finish(() -> "accepted"));
        control.expire();
        control.cancel();
        assertEquals(0, calls.get());
        assertThrows(IllegalStateException.class, () -> control.finish(() -> "second"));
        assertThrows(IllegalStateException.class, control::check);
    }

    @Test
    void ordinaryFailureDisarmsCallbacksAndPreservesTheOriginalFailure() {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        var calls = new AtomicInteger();
        control.register(calls::incrementAndGet);
        var failure = new IllegalArgumentException("invalid task");
        assertSame(
                failure,
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                control.finish(
                                        () -> {
                                            throw failure;
                                        })));
        control.expire();
        assertEquals(0, calls.get());
        assertThrows(IllegalStateException.class, control::check);
    }

    @Test
    void supplierCrossingTheDeadlineCannotPublishASuccessOrReplaceTheReason() {
        var now = new AtomicLong();
        var control = TaskExecutionControl.start(Duration.ofNanos(10), now::get);
        var calls = new AtomicInteger();
        control.register(calls::incrementAndGet);
        var terminal =
                assertThrows(
                        TaskDeadlineExceededException.class,
                        () ->
                                control.finish(
                                        () -> {
                                            now.set(10);
                                            return "late";
                                        }));
        assertEquals(TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED, terminal.reason());
        assertEquals(1, calls.get());
        assertSame(terminal, assertThrows(TaskDeadlineExceededException.class, control::check));
    }

    @Test
    void commitAllowsReentrantChecksWithoutFinishingTheTask() {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        var publications = new AtomicInteger();
        control.commit(
                () -> {
                    control.check();
                    publications.incrementAndGet();
                });
        control.commit(publications::incrementAndGet);
        control.check();
        assertEquals(2, publications.get());
        assertEquals("done", control.finish(() -> "done"));
    }

    @Test
    void nestedExpiryInvokesResourceCallbacksAfterTheOutermostGateExits() {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        var events = new ArrayList<String>();
        control.register(() -> events.add("cancel"));
        control.commit(
                () -> {
                    events.add("publication");
                    control.expire();
                    assertThrows(TaskDeadlineExceededException.class, control::check);
                    assertEquals(List.of("publication"), events);
                });
        assertEquals(List.of("publication", "cancel"), events);
    }

    @Test
    void logicalExpiryAndFastChecksDoNotWaitForABlockedPublicationGate() throws Exception {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var published = new AtomicInteger();
        var cancelled = new AtomicInteger();
        control.register(cancelled::incrementAndGet);
        try (var threads = Executors.newFixedThreadPool(2)) {
            try {
                var owner =
                        threads.submit(
                                () ->
                                        control.commit(
                                                () -> {
                                                    entered.countDown();
                                                    awaitUninterruptibly(release);
                                                    control.check();
                                                    published.incrementAndGet();
                                                }));
                reached(entered);
                assertTrue(
                        threads.submit(control::remainingNanos).get(1, TimeUnit.SECONDS) > 0,
                        "even an active budget read cannot queue behind a host publication");
                var terminal =
                        threads.submit(
                                        () -> {
                                            control.expire();
                                            return assertThrows(
                                                    TaskDeadlineExceededException.class,
                                                    control::check);
                                        })
                                .get(1, TimeUnit.SECONDS);
                assertEquals(
                        TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED, terminal.reason());
                assertEquals(0, cancelled.get(), "the resource batch awaits the outer gate");
                release.countDown();
                var failure =
                        assertThrows(
                                java.util.concurrent.ExecutionException.class,
                                () -> owner.get(2, TimeUnit.SECONDS));
                assertSame(terminal, failure.getCause());
                assertEquals(0, published.get());
                assertEquals(1, cancelled.get());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void cancelledEmptyBatchesStillClaimTheirReservationAfterTheGateExits() throws Exception {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        var batch = new AtomicReference<Runnable>();
        control.dispatchCancellationWith(batch::set);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var unusedRelease = new AtomicInteger();
        try (var threads = Executors.newSingleThreadExecutor()) {
            try {
                var owner =
                        threads.submit(
                                () ->
                                        control.commit(
                                                () -> {
                                                    entered.countDown();
                                                    awaitUninterruptibly(release);
                                                }));
                reached(entered);
                control.expire();
                control.releaseCancellationReservation(unusedRelease::incrementAndGet);
                assertNull(batch.get());
                assertEquals(0, unusedRelease.get());
                release.countDown();
                owner.get(2, TimeUnit.SECONDS);
                assertNotNull(batch.get(), "an empty batch must still claim the reserved lease");
                batch.get().run();
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void normalFinishReleasesTheUnusedCancellationReservation() {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        var dispatched = new AtomicInteger();
        var released = new AtomicInteger();
        control.dispatchCancellationWith(ignored -> dispatched.incrementAndGet());
        control.finish(() -> "done");
        control.releaseCancellationReservation(released::incrementAndGet);
        assertEquals(0, dispatched.get());
        assertEquals(1, released.get());
    }

    @Test
    void nestedBindingsRestoreTheirPredecessorAndEnforceScopeIdentity() {
        assertNull(TaskExecutionControl.current());
        var first = TaskExecutionControl.start(Duration.ofSeconds(30));
        var second = TaskExecutionControl.start(Duration.ofSeconds(30));
        var outer = first.install();
        var same = first.install();
        assertThrows(IllegalStateException.class, outer::close);
        same.close();
        try (var ignored = second.install()) {
            assertSame(second, TaskExecutionControl.current());
        }
        assertSame(first, TaskExecutionControl.current());
        outer.close();
        outer.close();
        assertNull(TaskExecutionControl.current());
        first.check();
        second.check();
    }

    @Test
    void bindingsAreNotInheritedAndCannotBeClosedFromAnotherThread() throws Exception {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        try (var scope = control.install();
                var threads = Executors.newSingleThreadExecutor()) {
            threads.submit(
                            () -> {
                                assertNull(TaskExecutionControl.current());
                                assertThrows(IllegalStateException.class, scope::close);
                            })
                    .get(2, TimeUnit.SECONDS);
            assertSame(control, TaskExecutionControl.current());
        }
        assertNull(TaskExecutionControl.current());
    }

    @Test
    void admissionsReceiveDistinctIncreasingOrders() {
        var first = TaskExecutionControl.start(Duration.ofSeconds(30));
        var second = TaskExecutionControl.start(Duration.ofSeconds(30));
        assertTrue(second.admissionOrder() > first.admissionOrder());
    }

    private static void reached(CountDownLatch signal) throws InterruptedException {
        assertTrue(signal.await(3, TimeUnit.SECONDS), "worker did not reach the expected boundary");
    }

    private static void awaitUninterruptibly(CountDownLatch release) {
        for (; ; ) {
            try {
                release.await();
                return;
            } catch (InterruptedException ignored) {
                // Model a host-owned monitor; the test always releases it in finally.
            }
        }
    }
}
