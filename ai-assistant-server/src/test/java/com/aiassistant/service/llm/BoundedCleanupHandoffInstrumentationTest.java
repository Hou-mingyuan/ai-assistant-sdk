package com.aiassistant.service.llm;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.TenantContext;
import com.aiassistant.observability.ExecutionProgress;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import reactor.core.scheduler.Schedulers;

/** Application instrumentation must not block cancellation or lose an admitted cleanup attempt. */
class BoundedCleanupHandoffInstrumentationTest {
    private static final Duration DEADLINE = Duration.ofSeconds(3);

    @ParameterizedTest
    @ValueSource(strings = {"creation", "before-callback", "after-callback"})
    void blockedHookCreationOrExecutionNeverBlocksSubmitAndRetainsCapacity(String phase)
            throws Exception {
        String hook = "cleanup-instrumentation-block-" + UUID.randomUUID();
        var entered = new CountDownLatch(1);
        var unblock = new CountDownLatch(1);
        var hookThread = new AtomicReference<Thread>();
        var submitThread = new AtomicReference<Thread>();
        var callbacks = new AtomicInteger();
        Schedulers.onScheduleHook(
                hook,
                task -> {
                    if ("creation".equals(phase)) {
                        block(entered, unblock, hookThread);
                    }
                    return () -> {
                        if ("before-callback".equals(phase)) {
                            block(entered, unblock, hookThread);
                        }
                        task.run();
                        if ("after-callback".equals(phase)) {
                            block(entered, unblock, hookThread);
                        }
                    };
                });
        try (var handoff = new BoundedCleanupHandoff("cleanup-blocked-hook", 1, 1);
                var submitter = Executors.newSingleThreadExecutor()) {
            var lease = handoff.reserve();
            try {
                var submitted =
                        submitter.submit(
                                () -> {
                                    submitThread.set(Thread.currentThread());
                                    return lease.submit(callbacks::incrementAndGet);
                                });
                reached(entered);
                assertTrue(
                        submitted.get(1, TimeUnit.SECONDS),
                        "submit must not await application instrumentation");
                assertNotSame(submitThread.get(), hookThread.get());
                assertTrue(hookThread.get().isDaemon());
                assertEquals("after-callback".equals(phase) ? 1 : 0, callbacks.get());
                lease.close();
                assertEquals(
                        0,
                        handoff.availablePermits(),
                        "both host and decorator must finish before returning capacity");
                assertThrows(RejectedExecutionException.class, handoff::reserve);
                unblock.countDown();
                allPermitsReturned(handoff);
                assertEquals(1, callbacks.get());
                assertFalse(lease.submit(callbacks::incrementAndGet));
            } finally {
                unblock.countDown();
                lease.close();
            }
        } finally {
            unblock.countDown();
            Schedulers.resetOnScheduleHook(hook);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"creation-throws", "throws-before", "throws-after", "no-op", "replay"})
    void brokenInstrumentationCannotDropOrReplayAnAdmittedCallback(String behavior) {
        String hook = "cleanup-instrumentation-failure-" + UUID.randomUUID();
        var hooks = new AtomicInteger();
        var callbacks = new AtomicInteger();
        Schedulers.onScheduleHook(
                hook,
                task -> {
                    hooks.incrementAndGet();
                    if ("creation-throws".equals(behavior)) {
                        throw new IllegalStateException("controlled hook construction failure");
                    }
                    return () -> {
                        if ("throws-before".equals(behavior)) {
                            throw new IllegalStateException("controlled before failure");
                        }
                        if ("no-op".equals(behavior)) {
                            return;
                        }
                        task.run();
                        if ("throws-after".equals(behavior)) {
                            throw new IllegalStateException("controlled after failure");
                        }
                        if ("replay".equals(behavior)) {
                            task.run();
                        }
                    };
                });
        try (var handoff = new BoundedCleanupHandoff("cleanup-broken-hook", 1, 1)) {
            var lease = handoff.reserve();
            assertTrue(assertDoesNotThrow(() -> lease.submit(callbacks::incrementAndGet)));
            allPermitsReturned(handoff);
            assertEquals(1, hooks.get());
            assertEquals(
                    1,
                    callbacks.get(),
                    "cleanup requires one attempt despite a skipped or failed decorator");
            lease.close();
            assertFalse(lease.submit(callbacks::incrementAndGet));
            assertEquals(1, handoff.availablePermits());
        } finally {
            Schedulers.resetOnScheduleHook(hook);
        }
    }

    @Test
    void hostFailureCannotBeRetriedByEitherDecoratorOrFallback() {
        String hook = "cleanup-host-failure-" + UUID.randomUUID();
        var attempts = new AtomicInteger();
        Schedulers.onScheduleHook(
                hook,
                task ->
                        () -> {
                            try {
                                task.run();
                            } finally {
                                task.run();
                            }
                        });
        try (var handoff = new BoundedCleanupHandoff("cleanup-failing-host", 1, 1)) {
            assertTrue(
                    handoff.reserve()
                            .submit(
                                    () -> {
                                        attempts.incrementAndGet();
                                        throw new IllegalStateException(
                                                "host mutated state before failing");
                                    }));
            allPermitsReturned(handoff);
            assertEquals(1, attempts.get(), "once means one attempt even when that attempt throws");
        } finally {
            Schedulers.resetOnScheduleHook(hook);
        }
    }

    @Test
    void asynchronouslyDelegatedCallbackRetainsCapacityAfterItsDecoratorReturns() throws Exception {
        String hook = "cleanup-async-decorator-" + UUID.randomUUID();
        var callbackEntered = new CountDownLatch(1);
        var unblockCallback = new CountDownLatch(1);
        var markerEntered = new CountDownLatch(1);
        var unblockMarker = new CountDownLatch(1);
        var decorated = new AtomicInteger();
        var attempts = new AtomicInteger();
        try (var delegated = Executors.newSingleThreadExecutor();
                var handoff = new BoundedCleanupHandoff("cleanup-async-hook", 1, 2)) {
            Schedulers.onScheduleHook(
                    hook,
                    task -> {
                        if (decorated.incrementAndGet() != 1) {
                            return task;
                        }
                        return () -> {
                            delegated.submit(task);
                            try {
                                reached(callbackEntered);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new AssertionError(interrupted);
                            }
                        };
                    });
            try {
                var first = handoff.reserve();
                var marker = handoff.reserve();
                assertTrue(
                        first.submit(
                                () -> {
                                    attempts.incrementAndGet();
                                    block(
                                            callbackEntered,
                                            unblockCallback,
                                            new AtomicReference<>());
                                }));
                assertTrue(
                        marker.submit(
                                () ->
                                        block(
                                                markerEntered,
                                                unblockMarker,
                                                new AtomicReference<>())));
                reached(markerEntered);
                assertEquals(
                        0,
                        handoff.availablePermits(),
                        "the same cleanup worker advanced but the delegated callback still owns its permit");
                assertEquals(1, attempts.get());
                assertThrows(RejectedExecutionException.class, handoff::reserve);
                unblockCallback.countDown();
                await().atMost(DEADLINE)
                        .untilAsserted(() -> assertEquals(1, handoff.availablePermits()));
                unblockMarker.countDown();
                await().atMost(DEADLINE)
                        .untilAsserted(() -> assertEquals(2, handoff.availablePermits()));
                assertEquals(1, attempts.get());
            } finally {
                unblockCallback.countDown();
                unblockMarker.countDown();
                Schedulers.resetOnScheduleHook(hook);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void instrumentationObservesRequestRestorationAndRestoresItsOwnWorkerBaseline(boolean failHost)
            throws Exception {
        String hook = "cleanup-context-restoration-" + UUID.randomUUID();
        var caller = Snapshot.capture();
        var workerBaseline = Snapshot.named("instrumented-worker");
        var requestIdentity = Snapshot.named("trusted-request");
        var polluted = Snapshot.named("host-mutated");
        StreamRequestContext captured;
        try {
            requestIdentity.restore();
            captured = StreamRequestContext.capture();
        } finally {
            caller.restore();
        }
        var workerOriginal = new AtomicReference<Snapshot>();
        var callbackAttempts = new AtomicInteger();
        var hooksFinished = new AtomicInteger();
        var observedFailure = new AtomicReference<Throwable>();
        Schedulers.onScheduleHook(
                hook,
                task ->
                        () -> {
                            var original = Snapshot.capture();
                            workerOriginal.set(original);
                            workerBaseline.restore();
                            try {
                                task.run();
                            } finally {
                                remember(observedFailure, workerBaseline::assertCurrent);
                                original.restore();
                                remember(observedFailure, original::assertCurrent);
                                hooksFinished.incrementAndGet();
                            }
                        });
        try (var handoff = new BoundedCleanupHandoff("cleanup-observed-context", 1, 1)) {
            assertTrue(
                    handoff.reserve()
                            .submit(
                                    () -> {
                                        callbackAttempts.incrementAndGet();
                                        try (var ignored = captured.attach()) {
                                            remember(
                                                    observedFailure,
                                                    () -> {
                                                        assertSame(
                                                                requestIdentity.tenant(),
                                                                TenantContext.get());
                                                        assertEquals(
                                                                requestIdentity.mdc(),
                                                                MDC.getCopyOfContextMap());
                                                        assertSame(
                                                                requestIdentity.progress(),
                                                                ExecutionProgress.capture());
                                                        var attributes =
                                                                (ServletRequestAttributes)
                                                                        RequestContextHolder
                                                                                .currentRequestAttributes();
                                                        assertEquals(
                                                                "trusted-request",
                                                                attributes
                                                                        .getRequest()
                                                                        .getUserPrincipal()
                                                                        .getName());
                                                    });
                                            polluted.restore();
                                            if (failHost) {
                                                throw new IllegalStateException(
                                                        "controlled host context mutation");
                                            }
                                        }
                                    }));
            allPermitsReturned(handoff);
            assertEquals(1, callbackAttempts.get());
            assertEquals(1, hooksFinished.get());
            assertNull(observedFailure.get(), () -> String.valueOf(observedFailure.get()));
            caller.assertCurrent();

            // Reuse the same physical worker without instrumentation to prove its original state,
            // not merely that one hook's baseline was present before that hook returned.
            Schedulers.resetOnScheduleHook(hook);
            var reused = new CountDownLatch(1);
            assertTrue(
                    handoff.reserve()
                            .submit(
                                    () -> {
                                        remember(
                                                observedFailure,
                                                () -> workerOriginal.get().assertCurrent());
                                        reused.countDown();
                                    }));
            reached(reused);
            allPermitsReturned(handoff);
            assertNull(observedFailure.get(), () -> String.valueOf(observedFailure.get()));
        } finally {
            Schedulers.resetOnScheduleHook(hook);
            caller.restore();
        }
    }

    private static void block(
            CountDownLatch entered, CountDownLatch release, AtomicReference<Thread> thread) {
        thread.set(Thread.currentThread());
        entered.countDown();
        for (; ; ) {
            try {
                release.await();
                return;
            } catch (InterruptedException consumed) {
                // Instrumentation may be uncooperative; cancellation cannot wait for it.
            }
        }
    }

    private static void reached(CountDownLatch signal) throws InterruptedException {
        assertTrue(
                signal.await(3, TimeUnit.SECONDS), "controlled worker did not reach its boundary");
    }

    private static void allPermitsReturned(BoundedCleanupHandoff handoff) {
        await().atMost(DEADLINE).untilAsserted(() -> assertEquals(1, handoff.availablePermits()));
    }

    private static void remember(AtomicReference<Throwable> failure, Runnable assertion) {
        try {
            assertion.run();
        } catch (RuntimeException | Error problem) {
            failure.compareAndSet(null, problem);
        }
    }

    private record Snapshot(
            TenantContext.TenantInfo tenant,
            RequestAttributes attributes,
            Map<String, String> mdc,
            Consumer<ExecutionProgress.Event> progress) {
        static Snapshot capture() {
            return new Snapshot(
                    TenantContext.get(),
                    RequestContextHolder.getRequestAttributes(),
                    MDC.getCopyOfContextMap(),
                    ExecutionProgress.capture());
        }

        static Snapshot named(String name) {
            var request = new MockHttpServletRequest();
            request.setUserPrincipal(() -> name);
            return new Snapshot(
                    new TenantContext.TenantInfo(name),
                    new ServletRequestAttributes(request),
                    Map.of("requestId", name),
                    event -> request.setAttribute("observed-progress", event));
        }

        void restore() {
            if (tenant == null) {
                TenantContext.clear();
            } else {
                TenantContext.set(tenant);
            }
            if (attributes == null) {
                RequestContextHolder.resetRequestAttributes();
            } else {
                RequestContextHolder.setRequestAttributes(attributes);
            }
            if (mdc == null) {
                MDC.clear();
            } else {
                MDC.setContextMap(mdc);
            }
            ExecutionProgress.attach(progress);
        }

        void assertCurrent() {
            assertSame(tenant, TenantContext.get());
            assertSame(attributes, RequestContextHolder.getRequestAttributes());
            assertEquals(mdc, MDC.getCopyOfContextMap());
            assertSame(progress, ExecutionProgress.capture());
        }
    }
}
