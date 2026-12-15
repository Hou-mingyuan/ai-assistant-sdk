package com.aiassistant.execution;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.TaskExecutionProperties;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscription;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Flux;
import reactor.util.context.Context;

class ChatTaskLeaseTest {
    private static final Instant ANCHOR = Instant.parse("2026-12-07T00:00:00Z");

    @Test
    void closedByDefaultAndChatEnabledAloneIsRejected() {
        var properties = new TaskExecutionProperties();
        try (var runner = new TaskExecutionRunner(properties)) {
            assertFalse(new ChatExecutionBoundary(runner).enabled());
            assertThrows(
                    RejectedExecutionException.class,
                    () -> new ChatExecutionBoundary(runner).admit(ANCHOR));
        }
        properties.setChatEnabled(true);
        assertThrows(IllegalArgumentException.class, properties::validate);
    }

    @Test
    void preparationKeepsTheSameControlAnchorAndAdmissionUntilFinalAcceptance() {
        try (var runner = runner(1, 0, Duration.ofSeconds(3))) {
            var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
            var control = lease.control();
            assertEquals(ANCHOR, lease.admissionAnchor());
            assertSame(control, lease.call(TaskExecutionControl::current));
            assertSame(lease, lease.call(ChatTaskLease::current));
            assertEquals("prepared", lease.prepared("prepared"));
            assertEquals(1, runner.admittedCount());
            assertThrows(
                    RejectedExecutionException.class, () -> runner.execute(() -> "must not run"));
            assertEquals("done", lease.finishValue("done"));
            released(runner);
            assertNull(TaskExecutionControl.current());
            assertNull(ChatTaskLease.current());
        }
    }

    @Test
    void installingAControlOnTheCallerDoesNotGrantWorkerInlineOwnership() {
        var caller = Thread.currentThread();
        try (var runner = runner(1, 0, Duration.ofSeconds(3))) {
            var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
            try (var ignored = lease.install()) {
                assertNotSame(caller, lease.call(Thread::currentThread));
                assertNotSame(caller, runner.execute(lease.control(), Thread::currentThread));
            }
            lease.finishValue("done");
            released(runner);
        }
    }

    @Test
    void actualWorkerNestedCallsReuseTheWorkerAndOriginalControl() {
        try (var runner = runner(1, 0, Duration.ofSeconds(3))) {
            var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
            assertEquals(
                    "nested",
                    lease.call(
                            () -> {
                                var worker = Thread.currentThread();
                                return runner.execute(
                                        () ->
                                                lease.call(
                                                        () -> {
                                                            assertSame(
                                                                    worker, Thread.currentThread());
                                                            assertSame(
                                                                    lease.control(),
                                                                    TaskExecutionControl.current());
                                                            assertEquals(1, runner.admittedCount());
                                                            return "nested";
                                                        }));
                            }));
            lease.finishValue("done");
            released(runner);
        }
    }

    @Test
    void stageAndBodyAreEachSingleSubscriptionWithoutRepeatingSideEffects() {
        var stageCalls = new AtomicInteger();
        var factories = new AtomicInteger();
        try (var runner = runner(1, 0, Duration.ofSeconds(3))) {
            var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
            var stage = lease.submit(stageCalls::incrementAndGet);
            assertEquals(1, stage.block(Duration.ofSeconds(2)));
            assertThrows(IllegalStateException.class, () -> stage.block(Duration.ofSeconds(2)));
            var body =
                    lease.singleBody(
                            () -> {
                                factories.incrementAndGet();
                                return Flux.just("answer");
                            },
                            Optional.of("done"));
            assertEquals(
                    List.of("answer", "done"), body.collectList().block(Duration.ofSeconds(2)));
            assertThrows(IllegalStateException.class, () -> body.blockLast(Duration.ofSeconds(2)));
            assertThrows(
                    IllegalStateException.class,
                    () -> lease.singleBody(Flux::empty, Optional.empty()));
            assertEquals(1, stageCalls.get());
            assertEquals(1, factories.get());
            released(runner);
        }
    }

    @Test
    void neverSubscribedBodyExpiresWithoutStartingItsFactory() {
        var calls = new AtomicInteger();
        try (var runner = runner(1, 0, Duration.ofMillis(120))) {
            var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
            var body =
                    lease.singleBody(
                            () -> {
                                calls.incrementAndGet();
                                return Flux.just("late");
                            },
                            Optional.empty());
            released(runner);
            var expired =
                    assertThrows(
                            TaskDeadlineExceededException.class,
                            () -> body.blockLast(Duration.ofSeconds(2)));
            assertEquals(TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED, expired.reason());
            assertEquals(0, calls.get());
        }
    }

    @Test
    void queuedStageUsesAdmissionDeadlineAndNeverRunsAfterExpiry() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        try (var runner = runner(1, 1, Duration.ofMillis(200))) {
            var first = new ChatExecutionBoundary(runner).admit(ANCHOR);
            var running =
                    first.submit(
                                    () -> {
                                        entered.countDown();
                                        uninterruptible(release);
                                        return "late";
                                    })
                            .subscribe(v -> {}, e -> {});
            reached(entered);
            var second = new ChatExecutionBoundary(runner).admit(ANCHOR);
            var queued = second.submit(calls::incrementAndGet).toFuture();
            await().atMost(Duration.ofSeconds(2)).until(queued::isDone);
            assertThrows(TaskDeadlineExceededException.class, queued::get);
            assertEquals(0, calls.get());
            assertEquals(1, runner.admittedCount());
            release.countDown();
            released(runner);
            running.dispose();
        } finally {
            release.countDown();
        }
    }

    @Test
    void logicalDeadlineRejectsLateResultWhileNoncooperativeWorkerRetainsAdmission()
            throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var runner = runner(1, 0, Duration.ofMillis(150))) {
            var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
            var future =
                    lease.submit(
                                    () -> {
                                        entered.countDown();
                                        uninterruptible(release);
                                        return "late success";
                                    })
                            .toFuture();
            reached(entered);
            await().atMost(Duration.ofSeconds(2)).until(future::isDone);
            var error = assertThrows(TaskDeadlineExceededException.class, future::get);
            assertEquals(TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED, error.reason());
            assertEquals(1, runner.admittedCount());
            assertThrows(
                    RejectedExecutionException.class,
                    () -> new ChatExecutionBoundary(runner).admit(ANCHOR));
            release.countDown();
            released(runner);
        } finally {
            release.countDown();
        }
    }

    @Test
    void cancelBeforeResourceBindingStillRunsExactlyOneLateCancellation() {
        var calls = new AtomicInteger();
        try (var runner = runner(1, 0, Duration.ofSeconds(3))) {
            var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
            var ticket = lease.resource();
            lease.cancel();
            assertEquals(1, runner.admittedCount());
            ticket.bindCancellation(calls::incrementAndGet);
            await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertEquals(1, calls.get()));
            assertEquals(1, runner.admittedCount());
            ticket.physicalExit();
            ticket.physicalExit();
            released(runner);
        }
    }

    @Test
    void resourcePhysicalExitDoesNotReleaseAnInFlightCancellationCallback() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var runner = runner(1, 0, Duration.ofSeconds(3))) {
            var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
            var ticket = lease.resource();
            ticket.bindCancellation(
                    () -> {
                        entered.countDown();
                        uninterruptible(release);
                    });
            lease.cancel();
            reached(entered);
            ticket.physicalExit();
            assertEquals(1, runner.admittedCount());
            assertThrows(RejectedExecutionException.class, () -> runner.execute(() -> "late"));
            release.countDown();
            released(runner);
        } finally {
            release.countDown();
        }
    }

    @Test
    void resourcesWithoutPhysicalExitStayBoundedEvenAfterCancelReturns() {
        try (var runner = runner(1, 0, Duration.ofSeconds(3))) {
            var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
            var resources = new ArrayList<ChatTaskLease.ResourceTicket>();
            var cancellations = new AtomicInteger();
            for (int index = 0; index < 8; index++) {
                var resource = lease.resource();
                resource.bindCancellation(cancellations::incrementAndGet);
                resources.add(resource);
            }
            assertThrows(RejectedExecutionException.class, lease::resource);
            lease.cancel();
            await().atMost(Duration.ofSeconds(2))
                    .untilAsserted(() -> assertEquals(8, cancellations.get()));
            assertEquals(1, runner.admittedCount());
            resources.subList(0, 7).forEach(ChatTaskLease.ResourceTicket::physicalExit);
            assertEquals(1, runner.admittedCount());
            assertThrows(
                    RejectedExecutionException.class,
                    () -> new ChatExecutionBoundary(runner).admit(ANCHOR));
            resources.get(7).physicalExit();
            released(runner);
        }
    }

    @Test
    void eachAdmissionHasEightResourceReservationsAndPhysicalExitRestoresItsOwnCapacity() {
        try (var runner = runner(1, 1, Duration.ofSeconds(3))) {
            var first = new ChatExecutionBoundary(runner).admit(ANCHOR);
            var second = new ChatExecutionBoundary(runner).admit(ANCHOR);
            var resources = new ArrayList<ChatTaskLease.ResourceTicket>();
            for (int index = 0; index < 8; index++) {
                resources.add(first.resource());
                resources.add(second.resource());
            }
            assertThrows(RejectedExecutionException.class, first::resource);
            assertThrows(RejectedExecutionException.class, second::resource);
            resources.getFirst().physicalExit();
            var replacement = first.resource();
            assertThrows(RejectedExecutionException.class, first::resource);
            resources.forEach(ChatTaskLease.ResourceTicket::physicalExit);
            replacement.physicalExit();
            first.finishValue("first");
            second.finishValue("second");
            released(runner);
        }
    }

    @Test
    void blockedSubscriptionCancelRunsOffTheCallerAndRetainsAdmission() throws Exception {
        var subscribed = new CountDownLatch(1);
        var cancelling = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var cancellationThread = new AtomicReference<Thread>();
        var caller = Thread.currentThread();
        try (var runner = runner(1, 0, Duration.ofSeconds(3))) {
            var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
            var body =
                    lease.<String>singleBody(
                            () ->
                                    Flux.<String>never()
                                            .doOnSubscribe(s -> subscribed.countDown())
                                            .doOnCancel(
                                                    () -> {
                                                        cancellationThread.set(
                                                                Thread.currentThread());
                                                        cancelling.countDown();
                                                        uninterruptible(release);
                                                    }),
                            Optional.empty());
            var disposable = body.subscribe(v -> {}, e -> {});
            reached(subscribed);
            disposable.dispose();
            reached(cancelling);
            assertNotSame(caller, cancellationThread.get());
            assertEquals(1, runner.admittedCount());
            release.countDown();
            released(runner);
        } finally {
            release.countDown();
        }
    }

    @Test
    void continuouslyActiveBodyStillUsesOriginalDeadlineAndNeverEmitsDoneAfterError() {
        var values = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var failure = new AtomicReference<Throwable>();
        try (var runner = runner(1, 0, Duration.ofMillis(180))) {
            var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
            lease.singleBody(
                            () -> Flux.interval(Duration.ofMillis(10)).map(v -> "progress"),
                            Optional.of("done"))
                    .subscribe(values::add, failure::set);
            await().atMost(Duration.ofSeconds(2)).until(() -> failure.get() != null);
            assertInstanceOf(TaskDeadlineExceededException.class, failure.get());
            assertFalse(values.isEmpty());
            assertFalse(values.contains("done"));
            released(runner);
        }
    }

    @Test
    void oneAtATimeDemandKeepsOnlyTheAcceptedDonePendingUntilItsOwnRequest() {
        var subscriber = new ManualSubscriber<String>();
        var sourceCancellations = new AtomicInteger();
        try (var runner = runner(1, 0, Duration.ofSeconds(3))) {
            var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
            lease.singleBody(
                            () ->
                                    Flux.just("first", "second")
                                            .doOnCancel(sourceCancellations::incrementAndGet),
                            Optional.of("done"))
                    .subscribe(subscriber);
            subscriber.request(1);
            subscriber.awaitValues(List.of("first"));
            assertFalse(lease.control().succeeded());
            subscriber.request(1);
            subscriber.awaitValues(List.of("first", "second"));
            await().atMost(Duration.ofSeconds(2)).until(lease.control()::succeeded);
            assertFalse(subscriber.completed.get());
            assertNull(subscriber.failure.get());
            assertEquals(1, runner.admittedCount());
            // Success accepted the immutable frame under the original budget. A later expiry
            // cannot reopen business work or change that acceptance while delivery awaits demand.
            lease.control().expire();
            assertTrue(lease.control().succeeded());
            subscriber.request(1);
            subscriber.awaitValues(List.of("first", "second", "done"));
            await().atMost(Duration.ofSeconds(2)).until(subscriber.completed::get);
            assertNull(subscriber.failure.get());
            assertEquals(0, sourceCancellations.get());
            released(runner);
        }
    }

    @Test
    void cancellingAnAcceptedDoneWithoutDemandDiscardsItAndReleasesPhysicalOwnership() {
        var subscriber = new ManualSubscriber<String>();
        var sourceCancellations = new AtomicInteger();
        try (var runner = runner(1, 0, Duration.ofSeconds(3))) {
            var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
            lease.singleBody(
                            () ->
                                    Flux.just("first", "second")
                                            .doOnCancel(sourceCancellations::incrementAndGet),
                            Optional.of("done"))
                    .subscribe(subscriber);
            subscriber.request(1);
            subscriber.awaitValues(List.of("first"));
            subscriber.request(1);
            subscriber.awaitValues(List.of("first", "second"));
            await().atMost(Duration.ofSeconds(2)).until(lease.control()::succeeded);
            assertEquals(1, runner.admittedCount());
            subscriber.cancel();
            subscriber.cancel();
            released(runner);
            subscriber.request(1);
            assertEquals(List.of("first", "second"), subscriber.values);
            assertFalse(subscriber.completed.get());
            assertNull(subscriber.failure.get());
            assertEquals(0, sourceCancellations.get());
            assertTrue(lease.control().succeeded());
        }
    }

    @Test
    void slowDemandDoesNotExtendDeadlineOrDeliverBufferedBusinessAfterTimeout() {
        var subscriber = new ManualSubscriber<String>();
        var sourceCancellations = new AtomicInteger();
        try (var runner = runner(1, 0, Duration.ofMillis(180))) {
            var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
            lease.singleBody(
                            () ->
                                    Flux.concat(
                                                    Flux.just("business-0"),
                                                    Flux.interval(Duration.ofMillis(5))
                                                            .map(
                                                                    index ->
                                                                            "business-"
                                                                                    + (index + 1)))
                                            .doOnCancel(sourceCancellations::incrementAndGet)
                                            .onBackpressureBuffer(256)
                                            .timeout(Duration.ofMinutes(5)),
                            Optional.of("done"))
                    .subscribe(subscriber);
            subscriber.request(1);
            await().atMost(Duration.ofSeconds(2)).until(() -> subscriber.values.size() == 1);
            await().atMost(Duration.ofSeconds(2)).until(() -> subscriber.failure.get() != null);
            var failure =
                    assertInstanceOf(TaskDeadlineExceededException.class, subscriber.failure.get());
            assertEquals(TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED, failure.reason());
            subscriber.request(100);
            assertEquals(1, subscriber.values.size());
            assertFalse(subscriber.values.contains("done"));
            assertFalse(subscriber.completed.get());
            await().atMost(Duration.ofSeconds(2))
                    .untilAsserted(() -> assertEquals(1, sourceCancellations.get()));
            released(runner);
        }
    }

    @Test
    void anUpstreamTimeoutThatAlreadyCancelledItsSourceDoesNotCancelItAgain() {
        var sourceCancellations = new AtomicInteger();
        var subscriber = new ManualSubscriber<String>();
        try (var runner = runner(1, 0, Duration.ofSeconds(3))) {
            var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
            lease.<String>singleBody(
                            () ->
                                    Flux.<String>never()
                                            .doOnCancel(sourceCancellations::incrementAndGet)
                                            .onBackpressureBuffer(256)
                                            .timeout(Duration.ofMillis(50)),
                            Optional.of("done"))
                    .subscribe(subscriber);
            subscriber.request(1);
            await().atMost(Duration.ofSeconds(2)).until(() -> subscriber.failure.get() != null);
            assertInstanceOf(java.util.concurrent.TimeoutException.class, subscriber.failure.get());
            assertEquals(1, sourceCancellations.get());
            assertTrue(subscriber.values.isEmpty());
            assertFalse(subscriber.completed.get());
            released(runner);
        }
    }

    @Test
    void ordinaryFailureKeepsItsTypeAndCancelsResourcesWithoutCallingItClientCancellation() {
        var cancelled = new AtomicInteger();
        var original = new IllegalArgumentException("ordinary provider failure");
        try (var runner = runner(1, 0, Duration.ofSeconds(3))) {
            var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
            var ticket = lease.resource();
            ticket.bindCancellation(cancelled::incrementAndGet);
            var error =
                    assertThrows(
                            IllegalArgumentException.class,
                            () ->
                                    lease.call(
                                            () -> {
                                                throw original;
                                            }));
            assertSame(original, error);
            await().atMost(Duration.ofSeconds(2))
                    .untilAsserted(() -> assertEquals(1, cancelled.get()));
            ticket.physicalExit();
            released(runner);
        }
    }

    @Test
    void zeroExtraAdmissionsStillAllowsAPreacceptedSuccessorAfterActualWorkerRetirement()
            throws Exception {
        var observerEntered = new CountDownLatch(1);
        var observerRelease = new CountDownLatch(1);
        var secondCalls = new AtomicInteger();
        var firstWorker = new AtomicReference<Thread>();
        var firstError = new AtomicReference<Throwable>();
        try (var runner = runner(1, 0, Duration.ofSeconds(3))) {
            var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
            lease.submit(
                            () -> {
                                firstWorker.set(Thread.currentThread());
                                return "prepared";
                            })
                    .subscribe(
                            value -> {
                                observerEntered.countDown();
                                uninterruptible(observerRelease);
                            },
                            firstError::set);
            reached(observerEntered);
            // This observer is on a different thread from the caller. The first Runnable is
            // still inside sink.success, so this must be the bounded successor, never inline.
            var successor =
                    lease.submit(
                                    () -> {
                                        assertSame(firstWorker.get(), Thread.currentThread());
                                        assertSame(lease, ChatTaskLease.current());
                                        assertSame(lease.control(), TaskExecutionControl.current());
                                        return secondCalls.incrementAndGet();
                                    })
                            .toFuture();
            assertEquals(0, secondCalls.get());
            assertFalse(successor.isDone());
            assertEquals(1, runner.admittedCount());
            assertThrows(
                    RejectedExecutionException.class,
                    () -> new ChatExecutionBoundary(runner).admit(ANCHOR));
            observerRelease.countDown();
            assertEquals(1, successor.get(2, TimeUnit.SECONDS));
            assertNull(firstError.get());
            lease.finishValue("done");
            released(runner);
        } finally {
            observerRelease.countDown();
        }
    }

    @Test
    void zeroQueueSequentialCallAndBodyHandoffsDoNotCreateAnotherAdmission() {
        try (var runner = runner(1, 0, Duration.ofSeconds(3))) {
            var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
            // A call can wake before its previous executor Runnable has retired. Every following
            // stage is already admitted and must use bounded handoff rather than a new request.
            for (int index = 0; index < 40; index++) {
                int value = index;
                assertEquals(value, lease.call(() -> value));
                assertEquals(1, runner.admittedCount());
            }
            var body = lease.singleBody(() -> Flux.just("answer"), Optional.of("done"));
            assertEquals(
                    List.of("answer", "done"), body.collectList().block(Duration.ofSeconds(2)));
            released(runner);
        }
    }

    @Test
    void acceptedMetadataFrameRunsAfterFinalAcceptanceAndBeforeDone() {
        try (var runner = runner(1, 0, Duration.ofSeconds(3))) {
            var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
            var order = new java.util.concurrent.CopyOnWriteArrayList<String>();
            var body =
                    lease.singleBody(
                            () -> Flux.just("answer"),
                            Optional.of("done"),
                            () -> order.add("verified"),
                            () -> {
                                order.add("accepted");
                                return Optional.of("receipt");
                            });

            assertEquals(
                    List.of("answer", "receipt", "done"),
                    body.collectList().block(Duration.ofSeconds(2)));
            assertEquals(List.of("verified", "accepted"), order);
            released(runner);
        }
    }

    @Test
    void acceptedMetadataAndDoneFramesRespectSequentialDemand() throws Exception {
        var accepted = new CountDownLatch(1);
        var receiptSeen = new CountDownLatch(1);
        var doneSeen = new CountDownLatch(1);
        var values = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var subscription = new AtomicReference<Subscription>();
        var errors = new AtomicReference<Throwable>();
        try (var runner = runner(1, 0, Duration.ofSeconds(3))) {
            var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
            lease.singleBody(
                            () -> Flux.just("answer"),
                            Optional.of("done"),
                            () -> {},
                            () -> {
                                accepted.countDown();
                                return Optional.of("receipt");
                            })
                    .subscribe(
                            new CoreSubscriber<>() {
                                @Override
                                public Context currentContext() {
                                    return Context.empty();
                                }

                                @Override
                                public void onSubscribe(Subscription value) {
                                    subscription.set(value);
                                    value.request(1);
                                }

                                @Override
                                public void onNext(String value) {
                                    values.add(value);
                                    if ("receipt".equals(value)) receiptSeen.countDown();
                                    if ("done".equals(value)) doneSeen.countDown();
                                }

                                @Override
                                public void onError(Throwable failure) {
                                    errors.set(failure);
                                }

                                @Override
                                public void onComplete() {}
                            });

            assertTrue(accepted.await(2, TimeUnit.SECONDS));
            assertEquals(List.of("answer"), values);
            subscription.get().request(1);
            assertTrue(receiptSeen.await(2, TimeUnit.SECONDS));
            assertEquals(List.of("answer", "receipt"), values);
            subscription.get().request(1);
            assertTrue(doneSeen.await(2, TimeUnit.SECONDS));
            await().atMost(Duration.ofSeconds(2)).until(() -> runner.admittedCount() == 0);
            assertEquals(List.of("answer", "receipt", "done"), values);
            assertNull(errors.get());
        }
    }

    @Test
    void acceptedMetadataHookDoesNotRunOnBusinessFailureOrDownstreamCancellation() {
        try (var runner = runner(1, 0, Duration.ofSeconds(3))) {
            var failedLease = new ChatExecutionBoundary(runner).admit(ANCHOR);
            var failedCalls = new java.util.concurrent.atomic.AtomicInteger();
            assertThrows(
                    RuntimeException.class,
                    () ->
                            failedLease
                                    .singleBody(
                                            () -> Flux.error(new IllegalStateException("failed")),
                                            Optional.of("done"),
                                            failedCalls::incrementAndGet,
                                            () -> {
                                                failedCalls.incrementAndGet();
                                                return Optional.of("receipt");
                                            })
                                    .collectList()
                                    .block(Duration.ofSeconds(2)));
            assertEquals(0, failedCalls.get());
            released(runner);

            var cancelledLease = new ChatExecutionBoundary(runner).admit(ANCHOR);
            var cancelledCalls = new java.util.concurrent.atomic.AtomicInteger();
            assertEquals(
                    List.of("answer"),
                    cancelledLease
                            .singleBody(
                                    () -> Flux.just("answer").concatWith(Flux.never()),
                                    Optional.of("done"),
                                    cancelledCalls::incrementAndGet,
                                    () -> {
                                        cancelledCalls.incrementAndGet();
                                        return Optional.of("receipt");
                                    })
                            .take(1)
                            .collectList()
                            .block(Duration.ofSeconds(2)));
            assertEquals(0, cancelledCalls.get());
            cancelledLease.cancel();
            released(runner);
        }
    }

    @Test
    void acceptedDoneFrameObserverStillRetainsPhysicalAdmissionUntilItReturns() throws Exception {
        var doneEntered = new CountDownLatch(1);
        var doneRelease = new CountDownLatch(1);
        var errors = new AtomicReference<Throwable>();
        try (var runner = runner(1, 0, Duration.ofSeconds(3))) {
            var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
            lease.singleBody(() -> Flux.just("answer"), Optional.of("done"))
                    .subscribe(
                            value -> {
                                if ("done".equals(value)) {
                                    doneEntered.countDown();
                                    uninterruptible(doneRelease);
                                }
                            },
                            errors::set);
            reached(doneEntered);
            assertEquals(1, runner.admittedCount());
            assertThrows(
                    RejectedExecutionException.class,
                    () -> new ChatExecutionBoundary(runner).admit(ANCHOR));
            doneRelease.countDown();
            released(runner);
            assertNull(errors.get());
        } finally {
            doneRelease.countDown();
        }
    }

    @Test
    void suspensionRestoresNullBindingsAndRejectsOutOfOrderClosure() {
        try (var runner = runner(1, 0, Duration.ofSeconds(3))) {
            var lease = new ChatExecutionBoundary(runner).admit(ANCHOR);
            try (var ignored = lease.install()) {
                var leaseSuspended = ChatTaskLease.suspend();
                var controlSuspended = TaskExecutionControl.suspend();
                assertNull(ChatTaskLease.current());
                assertNull(TaskExecutionControl.current());
                var nested = lease.control().install();
                assertThrows(IllegalStateException.class, controlSuspended::close);
                nested.close();
                controlSuspended.close();
                leaseSuspended.close();
                assertSame(lease, ChatTaskLease.current());
                assertSame(lease.control(), TaskExecutionControl.current());
            }
            assertNull(ChatTaskLease.current());
            assertNull(TaskExecutionControl.current());
            lease.finishValue("done");
            released(runner);
        }
    }

    private static TaskExecutionRunner runner(int workers, int queue, Duration timeout) {
        var properties = new TaskExecutionProperties();
        properties.setEnabled(true);
        properties.setChatEnabled(true);
        properties.setWorkers(workers);
        properties.setQueueCapacity(queue);
        properties.setTimeout(timeout);
        return new TaskExecutionRunner(properties);
    }

    private static void released(TaskExecutionRunner runner) {
        await().atMost(Duration.ofSeconds(3))
                .untilAsserted(() -> assertEquals(0, runner.admittedCount()));
    }

    private static void reached(CountDownLatch latch) throws InterruptedException {
        assertTrue(latch.await(3, TimeUnit.SECONDS));
    }

    private static void uninterruptible(CountDownLatch latch) {
        boolean interrupted = false;
        while (latch.getCount() > 0) {
            try {
                latch.await();
            } catch (InterruptedException ignored) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private static final class ManualSubscriber<T> implements CoreSubscriber<T> {
        private final List<T> values = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final java.util.concurrent.atomic.AtomicBoolean completed =
                new java.util.concurrent.atomic.AtomicBoolean();
        private final AtomicReference<Subscription> subscription = new AtomicReference<>();

        @Override
        public Context currentContext() {
            return Context.empty();
        }

        @Override
        public void onSubscribe(Subscription value) {
            assertTrue(subscription.compareAndSet(null, value));
        }

        @Override
        public void onNext(T value) {
            values.add(value);
        }

        @Override
        public void onError(Throwable error) {
            failure.set(error);
        }

        @Override
        public void onComplete() {
            completed.set(true);
        }

        private void request(long amount) {
            await().atMost(Duration.ofSeconds(2)).until(() -> subscription.get() != null);
            subscription.get().request(amount);
        }

        private void cancel() {
            subscription.get().cancel();
        }

        private void awaitValues(List<T> expected) {
            await().atMost(Duration.ofSeconds(2))
                    .untilAsserted(() -> assertEquals(expected, values));
        }
    }
}
