package com.aiassistant.service.llm;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.execution.TaskDeadlineExceededException;
import com.aiassistant.execution.TaskExecutionControl;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscription;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

class TaskDeadlineScopeTest {
    @Test
    void capturedTaskCancelsOneSubscriptionWithoutAnAmbientBinding() {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        TaskDeadlineScope captured;
        try (var ignored = control.install()) {
            captured = TaskDeadlineScope.capture();
        }
        var subscriptions = new AtomicInteger();
        var cancellations = new AtomicInteger();
        var source =
                Flux.<String>never()
                        .doOnSubscribe(ignored -> subscriptions.incrementAndGet())
                        .doOnCancel(cancellations::incrementAndGet);
        StepVerifier.create(captured.guard(source))
                .then(control::cancel)
                .expectErrorSatisfies(
                        error -> {
                            assertInstanceOf(TaskDeadlineExceededException.class, error);
                            assertEquals(
                                    TaskDeadlineExceededException.Reason.CLIENT_CANCELLED,
                                    ((TaskDeadlineExceededException) error).reason());
                        })
                .verify(Duration.ofSeconds(2));
        assertEquals(1, subscriptions.get());
        assertEquals(1, cancellations.get());
        assertNull(TaskExecutionControl.current());
    }

    @Test
    void anAlreadyExpiredCaptureCannotSubscribeOrObtainANewBudget() {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        TaskDeadlineScope captured;
        try (var ignored = control.install()) {
            captured = TaskDeadlineScope.capture();
        }
        control.expire();
        var subscriptions = new AtomicInteger();
        var source =
                Flux.defer(
                        () -> {
                            subscriptions.incrementAndGet();
                            return Flux.just("late");
                        });
        StepVerifier.create(captured.guard(source))
                .expectError(TaskDeadlineExceededException.class)
                .verify(Duration.ofSeconds(2));
        assertEquals(0, subscriptions.get());
    }

    @Test
    void cancellationBeforeMainOnSubscribeCancelsTheLateSubscriptionExactlyOnce() {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        TaskDeadlineScope captured;
        try (var ignored = control.install()) {
            captured = TaskDeadlineScope.capture();
        }
        var subscriptions = new AtomicInteger();
        var requests = new AtomicInteger();
        var cancellations = new AtomicInteger();
        var source =
                Flux.<String>from(
                        subscriber -> {
                            subscriptions.incrementAndGet();
                            control.cancel();
                            subscriber.onSubscribe(
                                    new Subscription() {
                                        @Override
                                        public void request(long requested) {
                                            requests.incrementAndGet();
                                        }

                                        @Override
                                        public void cancel() {
                                            cancellations.incrementAndGet();
                                        }
                                    });
                        });
        StepVerifier.create(captured.guard(source))
                .expectErrorSatisfies(
                        error -> {
                            var terminal =
                                    assertInstanceOf(TaskDeadlineExceededException.class, error);
                            assertEquals(
                                    TaskDeadlineExceededException.Reason.CLIENT_CANCELLED,
                                    terminal.reason());
                        })
                .verify(Duration.ofSeconds(2));
        control.cancel();
        control.expire();
        assertEquals(1, subscriptions.get());
        assertEquals(0, requests.get());
        assertEquals(1, cancellations.get());
    }

    @Test
    void synchronousEmptyCompletionDisarmsCancellationWithoutCancellingTheMain() {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        TaskDeadlineScope captured;
        try (var ignored = control.install()) {
            captured = TaskDeadlineScope.capture();
        }
        var cancellations = new AtomicInteger();
        StepVerifier.create(
                        captured.guard(
                                Flux.<String>empty().doOnCancel(cancellations::incrementAndGet)))
                .expectComplete()
                .verify(Duration.ofSeconds(2));
        control.cancel();
        assertEquals(0, cancellations.get());
    }

    @Test
    void cancellationDuringSynchronousMainCompletionCannotBecomeSuccess() {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        TaskDeadlineScope captured;
        try (var ignored = control.install()) {
            captured = TaskDeadlineScope.capture();
        }
        var cancellations = new AtomicInteger();
        StepVerifier.create(
                        captured.guard(
                                Flux.<String>empty()
                                        .doOnComplete(control::cancel)
                                        .doOnCancel(cancellations::incrementAndGet)))
                .expectErrorSatisfies(
                        error -> {
                            var terminal =
                                    assertInstanceOf(TaskDeadlineExceededException.class, error);
                            assertEquals(
                                    TaskDeadlineExceededException.Reason.CLIENT_CANCELLED,
                                    terminal.reason());
                        })
                .verify(Duration.ofSeconds(2));
        assertEquals(1, cancellations.get());
    }

    @Test
    void completeDisarmsRegistrationBeforeAnotherTaskIsInstalled() {
        var first = TaskExecutionControl.start(Duration.ofSeconds(30));
        TaskDeadlineScope captured;
        try (var ignored = first.install()) {
            captured = TaskDeadlineScope.capture();
        }
        var cancelled = new AtomicInteger();
        StepVerifier.create(
                        captured.guard(Flux.just("answer").doOnCancel(cancelled::incrementAndGet)))
                .expectNext("answer")
                .expectComplete()
                .verify(Duration.ofSeconds(2));
        first.cancel();
        assertEquals(0, cancelled.get());
        var next = TaskExecutionControl.start(Duration.ofSeconds(30));
        try (var ignored = next.install()) {
            assertEquals("next", TaskDeadlineScope.capture().callback(() -> "next"));
            assertSame(next, TaskExecutionControl.current());
        }
    }

    @Test
    void backoffConsumesOriginalRemainingTimeAndDoesNotSleepTheFullLocalCap() {
        var control = TaskExecutionControl.start(Duration.ofMillis(100));
        try (var ignored = control.install()) {
            var captured = TaskDeadlineScope.capture();
            var error =
                    assertThrows(
                            TaskDeadlineExceededException.class,
                            () -> captured.pause(Duration.ofSeconds(10)));
            assertEquals(TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED, error.reason());
        }
    }

    @Test
    void callbackThatClearsInterruptStillCannotReturnALateResult() {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        try (var ignored = control.install()) {
            var captured = TaskDeadlineScope.capture();
            var error =
                    assertThrows(
                            TaskDeadlineExceededException.class,
                            () ->
                                    captured.callback(
                                            () -> {
                                                control.expire();
                                                Thread.interrupted();
                                                return "late";
                                            }));
            assertEquals(TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED, error.reason());
        }
    }

    @Test
    void capturedCallbackRestoresAnUnrelatedCurrentTaskAndDoesNotRenewItsOriginalBudget() {
        var first = TaskExecutionControl.start(Duration.ofSeconds(30));
        TaskDeadlineScope captured;
        try (var ignored = first.install()) {
            captured = TaskDeadlineScope.capture();
        }
        var next = TaskExecutionControl.start(Duration.ofSeconds(30));
        try (var ignored = next.install()) {
            assertSame(first, captured.callback(TaskExecutionControl::current));
            assertSame(next, TaskExecutionControl.current());
            first.expire();
            assertThrows(
                    TaskDeadlineExceededException.class, () -> captured.callback(() -> "late"));
            assertSame(next, TaskExecutionControl.current());
        }
    }

    @Test
    void emittingStreamStillExpiresAtTheOriginalDeadlineWithoutARunnerTimer() {
        var control = TaskExecutionControl.start(Duration.ofMillis(200));
        TaskDeadlineScope captured;
        try (var ignored = control.install()) {
            captured = TaskDeadlineScope.capture();
        }
        var cancelled = new AtomicInteger();
        StepVerifier.create(
                        captured.guard(
                                Flux.interval(Duration.ofMillis(5))
                                        .doOnCancel(cancelled::incrementAndGet)))
                .expectNextCount(1)
                .thenConsumeWhile(ignored -> true)
                .expectError(TaskDeadlineExceededException.class)
                .verify(Duration.ofSeconds(2));
        assertEquals(1, cancelled.get());
    }
}
