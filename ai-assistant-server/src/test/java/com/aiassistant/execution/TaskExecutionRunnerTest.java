package com.aiassistant.execution;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.TaskExecutionProperties;
import com.aiassistant.service.llm.BoundedCleanupHandoff;
import com.aiassistant.service.llm.StreamRequestContext;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class TaskExecutionRunnerTest {
    @Test
    void firstSubmitterCannotLeaveAnInheritablePrincipalOnTheNextRequest() {
        var request = new MockHttpServletRequest();
        request.setUserPrincipal(() -> "alice");
        var inherited = new InheritableThreadLocal<String>();
        try (var runner = runner(1, 1)) {
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request), true);
            inherited.set("tenant-a");
            var context = StreamRequestContext.capture();
            assertEquals(
                    "alice",
                    runner.execute(
                            () -> {
                                try (var ignored = context.attach()) {
                                    var current =
                                            (ServletRequestAttributes)
                                                    RequestContextHolder.currentRequestAttributes();
                                    return current.getRequest().getUserPrincipal().getName();
                                }
                            }));
            RequestContextHolder.resetRequestAttributes();
            inherited.remove();
            assertNull(runner.execute(RequestContextHolder::getRequestAttributes));
            assertNull(runner.execute(inherited::get));
        } finally {
            RequestContextHolder.resetRequestAttributes();
            inherited.remove();
        }
    }

    @Test
    void cleanupWorkersDoNotInheritTheThreadThatTriggeredCancellation() throws Exception {
        var inherited = new InheritableThreadLocal<String>();
        var observed = new AtomicReference<String>();
        var finished = new CountDownLatch(1);
        try (var handoff = new BoundedCleanupHandoff("test-isolation", 1, 1)) {
            inherited.set("tenant-a");
            assertTrue(
                    handoff.reserve()
                            .submit(
                                    () -> {
                                        observed.set(inherited.get());
                                        finished.countDown();
                                    }));
            reached(finished);
            assertNull(observed.get());
        } finally {
            inherited.remove();
        }
    }

    @Test
    void disabledExecutionRunsDirectlyWithoutCreatingOrReplacingABinding() {
        var properties = new TaskExecutionProperties();
        var caller = Thread.currentThread();
        var ambient = TaskExecutionControl.start(Duration.ofSeconds(30));
        var unused = TaskExecutionControl.start(Duration.ofSeconds(30));
        unused.expire();
        try (var runner = new TaskExecutionRunner(properties);
                var ignored = ambient.install()) {
            assertFalse(runner.isEnabled());
            assertSame(caller, runner.execute(() -> Thread.currentThread()));
            assertSame(ambient, runner.execute(unused, TaskExecutionControl::current));
            assertSame(ambient, TaskExecutionControl.current());
            ambient.check();
        }
        assertNull(TaskExecutionControl.current());
    }

    @Test
    void workerUsesTheSuppliedControlAndRestoresTheCallerBinding() {
        var ambient = TaskExecutionControl.start(Duration.ofSeconds(30));
        var supplied = TaskExecutionControl.start(Duration.ofSeconds(30));
        var caller = Thread.currentThread();
        try (var runner = runner(1, 0);
                var ignored = ambient.install()) {
            assertTrue(runner.isEnabled());
            assertEquals(
                    "answer",
                    runner.execute(
                            supplied,
                            () -> {
                                assertSame(supplied, TaskExecutionControl.current());
                                assertNotSame(caller, Thread.currentThread());
                                assertTrue(Thread.currentThread().isDaemon());
                                return "answer";
                            }));
            assertSame(ambient, TaskExecutionControl.current());
            ambient.check();
        }
        assertNull(TaskExecutionControl.current());
    }

    @Test
    void nestedExecutionReusesTheSameWorkerAndBudgetWithoutFinishingTheOuterTask() {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        try (var runner = runner(1, 0)) {
            assertEquals(
                    "inner-outer",
                    runner.execute(
                            control,
                            () -> {
                                var worker = Thread.currentThread();
                                String nested =
                                        runner.execute(
                                                () -> {
                                                    assertSame(worker, Thread.currentThread());
                                                    assertSame(
                                                            control,
                                                            TaskExecutionControl.current());
                                                    return "inner";
                                                });
                                control.check();
                                return nested + "-outer";
                            }));
        }
    }

    @Test
    void anAlreadyExpiredControlNeverAdmitsOrRunsTheOperation() {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        control.expire();
        var invocations = new AtomicInteger();
        try (var runner = runner(1, 0)) {
            var terminal =
                    assertThrows(
                            TaskDeadlineExceededException.class,
                            () -> runner.execute(control, invocations::incrementAndGet));
            assertEquals(TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED, terminal.reason());
            assertEquals(0, invocations.get());
            assertEquals(0, runner.admittedCount());
        }
    }

    @Test
    void runningPlusQueuedCapacityIsExactAndRejectsWithoutRunningBusinessCode() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var queuedCalls = new AtomicInteger();
        var rejectedCalls = new AtomicInteger();
        try (var callers = Executors.newFixedThreadPool(2);
                var runner = runner(1, 1)) {
            try {
                var running =
                        callers.submit(
                                () ->
                                        runner.execute(
                                                () -> {
                                                    entered.countDown();
                                                    reached(release);
                                                    return "first";
                                                }));
                reached(entered);
                var queued = callers.submit(() -> runner.execute(queuedCalls::incrementAndGet));
                await().atMost(Duration.ofSeconds(3))
                        .untilAsserted(() -> assertEquals(2, runner.admittedCount()));
                assertThrows(
                        RejectedExecutionException.class,
                        () -> runner.execute(rejectedCalls::incrementAndGet));
                assertEquals(0, queuedCalls.get());
                assertEquals(0, rejectedCalls.get());
                release.countDown();
                assertEquals("first", running.get(3, TimeUnit.SECONDS));
                assertEquals(1, queued.get(3, TimeUnit.SECONDS));
                await().atMost(Duration.ofSeconds(3))
                        .untilAsserted(() -> assertEquals(0, runner.admittedCount()));
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void aQueuedExpiryRemovesTheQueuedTaskAndNeverRunsItsBusinessCallback() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var queuedControl = TaskExecutionControl.start(Duration.ofSeconds(30));
        var calls = new AtomicInteger();
        try (var callers = Executors.newFixedThreadPool(2);
                var runner = runner(1, 1)) {
            try {
                var running =
                        callers.submit(
                                () ->
                                        runner.execute(
                                                () -> {
                                                    entered.countDown();
                                                    reached(release);
                                                    return "first";
                                                }));
                reached(entered);
                var queued =
                        callers.submit(() -> runner.execute(queuedControl, calls::incrementAndGet));
                await().atMost(Duration.ofSeconds(3))
                        .untilAsserted(() -> assertEquals(2, runner.admittedCount()));
                queuedControl.expire();
                var terminal =
                        assertInstanceOf(TaskDeadlineExceededException.class, failure(queued));
                assertEquals(
                        TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED, terminal.reason());
                await().atMost(Duration.ofSeconds(3))
                        .untilAsserted(() -> assertEquals(1, runner.admittedCount()));
                release.countDown();
                assertEquals("first", running.get(3, TimeUnit.SECONDS));
                assertEquals(0, calls.get());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void aHostIgnoringInterruptionKeepsItsWorkerPermitAfterTheLogicalDeadline() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var interrupted = new AtomicBoolean();
        var control = TaskExecutionControl.start(Duration.ofMillis(250));
        try (var callers = Executors.newSingleThreadExecutor();
                var runner = runner(1, 0)) {
            try {
                var task =
                        callers.submit(
                                () ->
                                        runner.execute(
                                                control,
                                                () -> {
                                                    entered.countDown();
                                                    awaitUninterruptibly(release, interrupted);
                                                    return "late";
                                                }));
                reached(entered);
                var terminal = assertInstanceOf(TaskDeadlineExceededException.class, failure(task));
                assertEquals(
                        TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED, terminal.reason());
                assertEquals(1, runner.admittedCount());
                assertThrows(
                        RejectedExecutionException.class, () -> runner.execute(() -> "overflow"));
                await().atMost(Duration.ofSeconds(3)).untilTrue(interrupted);
                release.countDown();
                await().atMost(Duration.ofSeconds(3))
                        .untilAsserted(() -> assertEquals(0, runner.admittedCount()));
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void aBlockedPublicationGateDoesNotDelayTheResponseOrLoseDeferredResourceCancellation()
            throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        var publications = new AtomicInteger();
        var cancellationThread = new AtomicReference<Thread>();
        var control = TaskExecutionControl.start(Duration.ofMillis(250));
        try (var callers = Executors.newSingleThreadExecutor();
                var runner = runner(1, 0)) {
            try {
                var task =
                        callers.submit(
                                () ->
                                        runner.execute(
                                                control,
                                                () -> {
                                                    control.register(
                                                            () -> {
                                                                cancellationThread.set(
                                                                        Thread.currentThread());
                                                                cancelled.countDown();
                                                            });
                                                    control.commit(
                                                            () -> {
                                                                entered.countDown();
                                                                awaitUninterruptibly(
                                                                        release,
                                                                        new AtomicBoolean());
                                                                control.check();
                                                                publications.incrementAndGet();
                                                            });
                                                    return "late";
                                                }));
                reached(entered);
                assertInstanceOf(TaskDeadlineExceededException.class, failure(task));
                assertEquals(1, runner.admittedCount());
                assertEquals(
                        1,
                        cancelled.getCount(),
                        "the callback batch is still behind the parent gate");
                release.countDown();
                reached(cancelled);
                assertTrue(cancellationThread.get().getName().startsWith("ai-task-cancel-"));
                assertEquals(0, publications.get());
                await().atMost(Duration.ofSeconds(3))
                        .untilAsserted(() -> assertEquals(0, runner.admittedCount()));
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void callerInterruptionKeepsTheClientReasonAndRestoresItsInterruptFlag() throws Exception {
        var entered = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        var workerInterrupted = new CountDownLatch(1);
        var observed = new AtomicReference<Throwable>();
        var callerFlag = new AtomicBoolean();
        try (var runner = runner(1, 0)) {
            var caller =
                    new Thread(
                            () -> {
                                try {
                                    runner.execute(
                                            () -> {
                                                entered.countDown();
                                                try {
                                                    new CountDownLatch(1).await();
                                                } catch (InterruptedException interrupted) {
                                                    workerInterrupted.countDown();
                                                    throw interrupted;
                                                }
                                                return "unreachable";
                                            });
                                } catch (Throwable failure) {
                                    observed.set(failure);
                                    callerFlag.set(Thread.currentThread().isInterrupted());
                                } finally {
                                    finished.countDown();
                                }
                            },
                            "task-caller-interruption-test");
            caller.setDaemon(true);
            try {
                caller.start();
                reached(entered);
                caller.interrupt();
                reached(finished);
                reached(workerInterrupted);
                var terminal =
                        assertInstanceOf(TaskDeadlineExceededException.class, observed.get());
                assertEquals(
                        TaskDeadlineExceededException.Reason.CLIENT_CANCELLED, terminal.reason());
                assertTrue(callerFlag.get());
            } finally {
                caller.interrupt();
            }
        }
    }

    @Test
    void blockedCancellationCleanupRetainsItsReservationAfterTheWorkerPhysicallyExits()
            throws Exception {
        var entered = new CountDownLatch(1);
        var cleanupEntered = new CountDownLatch(1);
        var releaseCleanup = new CountDownLatch(1);
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        try (var callers = Executors.newSingleThreadExecutor();
                var runner = runner(1, 0)) {
            try {
                var task =
                        callers.submit(
                                () ->
                                        runner.execute(
                                                control,
                                                () -> {
                                                    control.register(
                                                            () -> {
                                                                cleanupEntered.countDown();
                                                                awaitUninterruptibly(
                                                                        releaseCleanup,
                                                                        new AtomicBoolean());
                                                            });
                                                    entered.countDown();
                                                    new CountDownLatch(1).await();
                                                    return "unreachable";
                                                }));
                reached(entered);
                control.cancel();
                assertInstanceOf(TaskDeadlineExceededException.class, failure(task));
                reached(cleanupEntered);
                await().atMost(Duration.ofSeconds(3))
                        .untilAsserted(() -> assertEquals(0, runner.admittedCount()));
                assertThrows(
                        RejectedExecutionException.class,
                        () -> runner.execute(() -> "cleanup-overflow"));
                assertEquals(
                        0,
                        runner.admittedCount(),
                        "cleanup rejection must return its unsubmitted permit");
                releaseCleanup.countDown();
                await().atMost(Duration.ofSeconds(3))
                        .until(
                                () -> {
                                    try {
                                        return "recovered"
                                                .equals(runner.execute(() -> "recovered"));
                                    } catch (RejectedExecutionException stillCleaning) {
                                        return false;
                                    }
                                });
            } finally {
                releaseCleanup.countDown();
            }
        }
    }

    @Test
    void successAndFailureDisarmResourcesWithoutInvokingCancellation() {
        var calls = new AtomicInteger();
        var success = TaskExecutionControl.start(Duration.ofSeconds(30));
        var failure = TaskExecutionControl.start(Duration.ofSeconds(30));
        var original = new IllegalArgumentException("business failure");
        try (var runner = runner(1, 1)) {
            assertEquals(
                    "ok",
                    runner.execute(
                            success,
                            () -> {
                                success.register(calls::incrementAndGet);
                                return "ok";
                            }));
            assertSame(
                    original,
                    assertThrows(
                            IllegalArgumentException.class,
                            () ->
                                    runner.execute(
                                            failure,
                                            () -> {
                                                failure.register(calls::incrementAndGet);
                                                throw original;
                                            })));
            success.expire();
            failure.expire();
            assertEquals(0, calls.get());
        }
    }

    @Test
    void closeCancelsAcceptedWorkAndRejectsNewAdmission() throws Exception {
        var entered = new CountDownLatch(1);
        try (var callers = Executors.newSingleThreadExecutor();
                var runner = runner(1, 0)) {
            var task =
                    callers.submit(
                            () ->
                                    runner.execute(
                                            () -> {
                                                entered.countDown();
                                                new CountDownLatch(1).await();
                                                return "unreachable";
                                            }));
            reached(entered);
            runner.close();
            var terminal = assertInstanceOf(TaskDeadlineExceededException.class, failure(task));
            assertEquals(TaskDeadlineExceededException.Reason.CLIENT_CANCELLED, terminal.reason());
            assertThrows(
                    RejectedExecutionException.class, () -> runner.execute(() -> "after-close"));
            await().atMost(Duration.ofSeconds(3))
                    .untilAsserted(() -> assertEquals(0, runner.admittedCount()));
        }
    }

    private static TaskExecutionRunner runner(int workers, int queueCapacity) {
        var properties = new TaskExecutionProperties();
        properties.setEnabled(true);
        properties.setWorkers(workers);
        properties.setQueueCapacity(queueCapacity);
        properties.setTimeout(Duration.ofSeconds(30));
        return new TaskExecutionRunner(properties);
    }

    private static Throwable failure(Future<?> call) {
        return assertThrows(ExecutionException.class, () -> call.get(3, TimeUnit.SECONDS))
                .getCause();
    }

    private static void reached(CountDownLatch signal) throws InterruptedException {
        assertTrue(signal.await(3, TimeUnit.SECONDS), "worker did not reach the expected boundary");
    }

    private static void awaitUninterruptibly(CountDownLatch release, AtomicBoolean interrupted) {
        for (; ; ) {
            try {
                release.await();
                return;
            } catch (InterruptedException ignored) {
                interrupted.set(true);
            }
        }
    }
}
