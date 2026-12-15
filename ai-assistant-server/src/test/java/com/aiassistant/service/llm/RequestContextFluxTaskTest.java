package com.aiassistant.service.llm;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.TaskExecutionProperties;
import com.aiassistant.execution.ChatExecutionBoundary;
import com.aiassistant.execution.TaskExecutionControl;
import com.aiassistant.execution.TaskExecutionRunner;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.reactivestreams.Subscription;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

class RequestContextFluxTaskTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void synchronousSubscribeFailureReturnsUnusedResourceOrWaitsForHandedOffCancel(
            boolean handedOff) throws Exception {
        var properties = new TaskExecutionProperties();
        properties.setEnabled(true);
        properties.setChatEnabled(true);
        properties.setWorkers(1);
        properties.setQueueCapacity(0);
        properties.setTimeout(Duration.ofSeconds(30));
        var cancelled = new CountDownLatch(1);
        var releaseCancel = new CountDownLatch(1);
        var cancelCount = new AtomicInteger();
        var expected = new IllegalStateException("synthetic subscribe failure");
        Flux<String> source =
                new Flux<>() {
                    @Override
                    public void subscribe(CoreSubscriber<? super String> actual) {
                        if (handedOff)
                            actual.onSubscribe(
                                    new Subscription() {
                                        @Override
                                        public void request(long count) {}

                                        @Override
                                        public void cancel() {
                                            cancelCount.incrementAndGet();
                                            cancelled.countDown();
                                            for (; ; ) {
                                                try {
                                                    assertTrue(
                                                            releaseCancel.await(
                                                                    10, TimeUnit.SECONDS));
                                                    return;
                                                } catch (InterruptedException consumed) {
                                                    /* Deliberate host blocking. */
                                                }
                                            }
                                        }
                                    });
                        throw expected;
                    }
                };
        try (var runner = new TaskExecutionRunner(properties);
                var cancellation = new BoundedCleanupHandoff("test-subscribe-failure", 1, 1)) {
            var lease = new ChatExecutionBoundary(runner).admit(Instant.now());
            Flux<String> wrapped;
            try (var installed = lease.install()) {
                wrapped =
                        RequestContextFlux.wrapAsyncCancellation(
                                source, StreamRequestContext.capture(), cancellation.reserve());
            }
            var actual =
                    new CoreSubscriber<String>() {
                        @Override
                        public void onSubscribe(Subscription subscription) {}

                        @Override
                        public void onNext(String value) {
                            fail("no business signal expected");
                        }

                        @Override
                        public void onComplete() {
                            fail("no completion expected");
                        }

                        @Override
                        public void onError(Throwable failure) {
                            fail("synchronous subscribe throws directly");
                        }
                    };
            try {
                assertSame(
                        expected,
                        assertThrows(IllegalStateException.class, () -> wrapped.subscribe(actual)));
                lease.fail(expected);
                if (handedOff) {
                    assertTrue(cancelled.await(3, TimeUnit.SECONDS));
                    assertThrows(
                            RejectedExecutionException.class,
                            () -> runner.execute(() -> "too soon"));
                }
            } finally {
                releaseCancel.countDown();
            }
            await().atMost(Duration.ofSeconds(5))
                    .untilAsserted(
                            () -> {
                                assertEquals("fresh", runner.execute(() -> "fresh"));
                                assertEquals(1, cancellation.availablePermits());
                            });
            assertEquals(handedOff ? 1 : 0, cancelCount.get());
        }
    }

    @Test
    void upstreamSubscribeAndDemandUseCapturedTaskWhileSynchronousSignalsRestoreCaller() {
        var parent = TaskExecutionControl.start(Duration.ofSeconds(30));
        var caller = TaskExecutionControl.start(Duration.ofSeconds(30));
        var subscribes = new AtomicInteger();
        var requests = new AtomicInteger();
        Flux<String> wrapped;
        try (var ignored = parent.install()) {
            wrapped =
                    RequestContextFlux.wrap(
                            Flux.just("answer")
                                    .doOnSubscribe(
                                            subscription -> {
                                                assertSame(parent, TaskExecutionControl.current());
                                                subscribes.incrementAndGet();
                                            })
                                    .doOnRequest(
                                            demand -> {
                                                assertSame(parent, TaskExecutionControl.current());
                                                requests.incrementAndGet();
                                            }),
                            StreamRequestContext.capture());
        }
        try (var ignored = caller.install()) {
            StepVerifier.create(
                            wrapped.doOnNext(
                                            value ->
                                                    assertSame(
                                                            caller, TaskExecutionControl.current()))
                                    .doOnComplete(
                                            () ->
                                                    assertSame(
                                                            caller,
                                                            TaskExecutionControl.current())))
                    .expectNext("answer")
                    .verifyComplete();
            assertSame(caller, TaskExecutionControl.current());
        }
        assertEquals(1, subscribes.get());
        assertEquals(1, requests.get());
        parent.check();
        caller.check();
        assertNull(TaskExecutionControl.current());
    }

    @Test
    void noCallerTaskDoesNotInheritTheUpstreamTaskInSynchronousSignals() {
        var parent = TaskExecutionControl.start(Duration.ofSeconds(30));
        Flux<String> wrapped;
        try (var ignored = parent.install()) {
            wrapped = RequestContextFlux.wrap(Flux.just("answer"), StreamRequestContext.capture());
        }
        StepVerifier.create(wrapped.doOnNext(value -> assertNull(TaskExecutionControl.current())))
                .expectNext("answer")
                .verifyComplete();
        assertNull(TaskExecutionControl.current());
    }

    @Test
    void cancellationRestoresTheOriginalTaskWithoutTerminatingAnUnrelatedCaller() {
        var parent = TaskExecutionControl.start(Duration.ofSeconds(30));
        var caller = TaskExecutionControl.start(Duration.ofSeconds(30));
        var cancellations = new AtomicInteger();
        Flux<String> wrapped;
        try (var ignored = parent.install()) {
            wrapped =
                    RequestContextFlux.wrap(
                            Flux.<String>never()
                                    .doOnCancel(
                                            () -> {
                                                assertSame(parent, TaskExecutionControl.current());
                                                cancellations.incrementAndGet();
                                            }),
                            StreamRequestContext.capture());
        }
        try (var ignored = caller.install()) {
            StepVerifier.create(wrapped).thenCancel().verify(Duration.ofSeconds(2));
            assertSame(caller, TaskExecutionControl.current());
            caller.check();
        }
        assertEquals(1, cancellations.get());
        parent.check();
    }
}
