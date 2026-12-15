package com.aiassistant.service.llm;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscription;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

class RequestContextFluxCancelOnceTest {
    @Test
    void cancellingWhileSseBufferDrainIsInFlightMakesOnlyOneHostCancellationAttempt()
            throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var cancellations = new AtomicInteger();
        var emitter = new AtomicReference<FluxSink<String>>();
        var failure = new AtomicReference<Throwable>();
        var source = Flux.<String>create(emitter::set).doOnCancel(cancellations::incrementAndGet);
        var subscriber =
                new BaseSubscriber<String>() {
                    @Override
                    protected void hookOnSubscribe(Subscription subscription) {
                        requestUnbounded();
                    }

                    @Override
                    protected void hookOnNext(String value) {
                        entered.countDown();
                        try {
                            assertTrue(release.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(interrupted);
                        }
                    }

                    @Override
                    protected void hookOnError(Throwable error) {
                        failure.set(error);
                    }
                };
        try (var producer = Executors.newSingleThreadExecutor()) {
            RequestContextFlux.cancelOnce(source).onBackpressureBuffer(256).subscribe(subscriber);
            var emission = producer.submit(() -> emitter.get().next("business chunk"));
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                subscriber.cancel();
                assertEquals(1, cancellations.get());
            } finally {
                release.countDown();
            }
            emission.get(3, TimeUnit.SECONDS);
            // The buffer also cancels its source while the active drain unwinds. The owned
            // provider callback must still be a single attempt after that frame has returned.
            assertEquals(1, cancellations.get());
            assertNull(failure.get());
        } finally {
            release.countDown();
            subscriber.cancel();
        }
    }
}
