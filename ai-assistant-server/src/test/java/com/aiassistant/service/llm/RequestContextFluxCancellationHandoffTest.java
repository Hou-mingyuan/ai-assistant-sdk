package com.aiassistant.service.llm;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.TenantContext;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.reactivestreams.Subscription;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Flux;
import reactor.util.context.Context;

class RequestContextFluxCancellationHandoffTest {
    @Test
    void queuedCancelDropsLateSignalsAndMakesExactlyOneContextBoundHostAttempt() throws Exception {
        var previousTenant = TenantContext.get();
        var previousRequest = RequestContextHolder.getRequestAttributes();
        var previousMdc = MDC.getCopyOfContextMap();
        var release = new CountDownLatch(1);
        try (var handoff = new BoundedCleanupHandoff("test-context-cancel", 1, 3);
                var callers = Executors.newFixedThreadPool(4)) {
            var blocked = new CountDownLatch(1);
            handoff.reserve()
                    .submit(
                            () -> {
                                blocked.countDown();
                                awaitGate(release);
                            });
            assertTrue(blocked.await(2, TimeUnit.SECONDS));
            var lease = handoff.reserve();
            var marker = handoff.reserve();
            TenantContext.set(new TenantContext.TenantInfo("request-tenant"));
            var request = new MockHttpServletRequest();
            request.setUserPrincipal(() -> "alice");
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
            MDC.put("requestId", "captured-request");
            var context = StreamRequestContext.capture();
            TenantContext.set(new TenantContext.TenantInfo("caller-tenant"));
            RequestContextHolder.resetRequestAttributes();
            MDC.clear();
            var provider = new ManualFlux();
            var actual = new Recorder();
            RequestContextFlux.wrapAsyncCancellation(provider, context, lease).subscribe(actual);
            for (int i = 0; i < 4; i++)
                callers.submit(actual.subscription::cancel).get(1, TimeUnit.SECONDS);
            assertEquals(0, provider.cancelCalls.get(), "physical cancel must still be queued");
            provider.actual.onNext("late");
            provider.actual.onComplete();
            provider.actual.onError(new IllegalStateException("late error"));
            actual.subscription.request(1);
            assertEquals(0, actual.signals.get());
            assertEquals(0, provider.requests.get());
            assertEquals("caller-tenant", TenantContext.tenantId());
            assertNull(RequestContextHolder.getRequestAttributes());
            assertNull(MDC.get("requestId"));
            var restored = new CountDownLatch(1);
            var restorationFailure = new AtomicReference<Throwable>();
            marker.submit(
                    () -> {
                        try {
                            assertNull(TenantContext.get());
                            assertNull(RequestContextHolder.getRequestAttributes());
                            assertNull(MDC.get("requestId"));
                        } catch (Throwable failure) {
                            restorationFailure.set(failure);
                        } finally {
                            restored.countDown();
                        }
                    });
            release.countDown();
            assertTrue(restored.await(3, TimeUnit.SECONDS));
            assertNull(provider.failure.get());
            assertNull(restorationFailure.get());
            assertEquals(1, provider.cancelCalls.get());
            await().atMost(Duration.ofSeconds(2))
                    .untilAsserted(() -> assertEquals(3, handoff.availablePermits()));
        } finally {
            release.countDown();
            if (previousTenant == null) {
                TenantContext.clear();
            } else {
                TenantContext.set(previousTenant);
            }
            if (previousRequest == null) {
                RequestContextHolder.resetRequestAttributes();
            } else {
                RequestContextHolder.setRequestAttributes(previousRequest);
            }
            if (previousMdc == null) {
                MDC.clear();
            } else {
                MDC.setContextMap(previousMdc);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void normalCompleteOrErrorReturnsUnusedCancelCapacityWithoutCallingHostCancel(boolean error) {
        try (var handoff = new BoundedCleanupHandoff("test-terminal", 1, 1)) {
            var source = new ManualFlux();
            var actual = new Recorder();
            RequestContextFlux.wrapAsyncCancellation(
                            source, StreamRequestContext.capture(), handoff.reserve())
                    .subscribe(actual);
            if (error) {
                source.actual.onError(new IllegalStateException("expected"));
            } else {
                source.actual.onComplete();
            }
            actual.subscription.cancel();
            assertEquals(1, actual.signals.get());
            assertEquals(0, source.cancelCalls.get());
            assertEquals(1, handoff.availablePermits());
        }
    }

    @Test
    void exhaustedOrClosedAdmissionNeverSubscribesProvider() {
        try (var handoff = new BoundedCleanupHandoff("test-rejection", 1, 1)) {
            var occupied = handoff.reserve();
            var subscribed = new AtomicInteger();
            Flux<String> source =
                    Flux.defer(
                            () -> {
                                subscribed.incrementAndGet();
                                return Flux.never();
                            });
            for (int attempt = 0; attempt < 2; attempt++) {
                assertThrows(
                        RejectedExecutionException.class,
                        () ->
                                RequestContextFlux.wrapAsyncCancellation(
                                                source,
                                                StreamRequestContext.capture(),
                                                handoff.reserve())
                                        .subscribe());
                handoff.close();
            }
            occupied.close();
            assertEquals(0, subscribed.get());
        }
    }

    private static final class ManualFlux extends Flux<String> {
        CoreSubscriber<? super String> actual;
        final AtomicInteger cancelCalls = new AtomicInteger();
        final AtomicInteger requests = new AtomicInteger();
        final AtomicReference<Throwable> failure = new AtomicReference<>();

        public void subscribe(CoreSubscriber<? super String> actual) {
            this.actual = actual;
            actual.onSubscribe(
                    new Subscription() {
                        public void request(long count) {
                            requests.incrementAndGet();
                        }

                        public void cancel() {
                            try {
                                cancelCalls.incrementAndGet();
                                assertEquals("request-tenant", TenantContext.tenantId());
                                var attributes =
                                        (ServletRequestAttributes)
                                                RequestContextHolder.currentRequestAttributes();
                                assertEquals(
                                        "alice",
                                        attributes.getRequest().getUserPrincipal().getName());
                                assertEquals("captured-request", MDC.get("requestId"));
                                TenantContext.set(new TenantContext.TenantInfo("host-mutated"));
                                MDC.put("requestId", "host-mutated");
                            } catch (Throwable failed) {
                                failure.set(failed);
                            }
                        }
                    });
        }
    }

    private static final class Recorder implements CoreSubscriber<String> {
        Subscription subscription;
        final AtomicInteger signals = new AtomicInteger();

        public Context currentContext() {
            return Context.empty();
        }

        public void onSubscribe(Subscription subscription) {
            this.subscription = subscription;
        }

        public void onNext(String value) {
            signals.incrementAndGet();
        }

        public void onError(Throwable failure) {
            signals.incrementAndGet();
        }

        public void onComplete() {
            signals.incrementAndGet();
        }
    }

    private static void awaitGate(CountDownLatch release) {
        try {
            assertTrue(release.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }
}
