package com.aiassistant.service.llm;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.TenantContext;
import com.aiassistant.observability.ExecutionProgress;
import java.security.Principal;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class KnowledgeModelAttemptScopeTest {
    @AfterEach
    void clearCallerContext() {
        Thread.interrupted();
        clearContext();
    }

    @Test
    void explicitWorkerHandleUsesTrustedValidatorAndProviderIdentityAndRestoresWorker()
            throws Exception {
        Principal alice = () -> "alice";
        var request = new MockHttpServletRequest();
        request.setUserPrincipal(alice);
        var trustedTenant = new TenantContext.TenantInfo("trusted");
        Consumer<ExecutionProgress.Event> trustedProgress = event -> {};
        TenantContext.set(trustedTenant);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        MDC.setContextMap(Map.of("trace", "trusted"));
        ExecutionProgress.attach(trustedProgress);
        var validations = new AtomicInteger();
        Runnable validate =
                () -> {
                    assertIdentity(trustedTenant, alice, "trusted", trustedProgress);
                    assertNull(
                            KnowledgeModelAttemptScope.capture(),
                            "validator callbacks are isolated");
                    validations.incrementAndGet();
                    TenantContext.set(new TenantContext.TenantInfo("validator-poison"));
                    MDC.setContextMap(Map.of("trace", "validator-poison"));
                    RequestContextHolder.resetRequestAttributes();
                    ExecutionProgress.attach(null);
                };
        try (var root = KnowledgeModelAttemptScope.open(validate);
                var lease = KnowledgeModelAttemptScope.capture();
                var worker = Executors.newSingleThreadExecutor()) {
            assertNotNull(lease);
            worker.submit(
                            () -> {
                                Principal bob = () -> "bob";
                                var workerRequest = new MockHttpServletRequest();
                                workerRequest.setUserPrincipal(bob);
                                var workerAttributes = new ServletRequestAttributes(workerRequest);
                                var workerTenant = new TenantContext.TenantInfo("worker");
                                Consumer<ExecutionProgress.Event> workerProgress = event -> {};
                                TenantContext.set(workerTenant);
                                RequestContextHolder.setRequestAttributes(workerAttributes);
                                MDC.setContextMap(Map.of("trace", "worker"));
                                ExecutionProgress.attach(workerProgress);
                                try {
                                    assertEquals(
                                            "provider-answer",
                                            lease.callback(
                                                    () -> {
                                                        assertIdentity(
                                                                trustedTenant,
                                                                alice,
                                                                "trusted",
                                                                trustedProgress);
                                                        try (var nested =
                                                                KnowledgeModelAttemptScope
                                                                        .capture()) {
                                                            assertNotNull(nested);
                                                        }
                                                        return "provider-answer";
                                                    }));
                                    assertIdentity(workerTenant, bob, "worker", workerProgress);
                                    assertSame(
                                            workerAttributes,
                                            RequestContextHolder.getRequestAttributes());
                                    assertNull(KnowledgeModelAttemptScope.capture());
                                } finally {
                                    clearContext();
                                }
                            })
                    .get(3, TimeUnit.SECONDS);
            assertTrue(validations.get() >= 2);
            assertIdentity(trustedTenant, alice, "trusted", trustedProgress);
        }
        assertNull(KnowledgeModelAttemptScope.capture());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closingLeaseWhileValidatorIsBlockedPreventsTheProviderFromStarting(boolean closeRoot)
            throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var submissions = new AtomicInteger();
        var root =
                KnowledgeModelAttemptScope.open(
                        () -> {
                            entered.countDown();
                            await(release);
                        });
        var lease = KnowledgeModelAttemptScope.capture();
        assertNotNull(lease);
        try (var worker = Executors.newSingleThreadExecutor()) {
            var pending = worker.submit(() -> lease.callback(submissions::incrementAndGet));
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                if (closeRoot) root.close();
                else lease.close();
                release.countDown();
                var failure =
                        assertThrows(
                                ExecutionException.class, () -> pending.get(3, TimeUnit.SECONDS));
                assertInstanceOf(CancellationException.class, failure.getCause());
                assertSame(root.terminalFailure(), failure.getCause());
                assertSame(lease.terminalFailure(), failure.getCause());
                assertEquals(0, submissions.get());
            } finally {
                release.countDown();
                lease.close();
                root.close();
            }
        }
        assertNull(KnowledgeModelAttemptScope.capture());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void firstSourceOrCancellationFailureIsSharedAndCannotBeReplaced(boolean sourceFirst) {
        var revoked = new AtomicBoolean();
        var source = sourceChanged();
        var cancelled = new CancellationException("original host cancellation");
        var first = new AtomicReference<RuntimeException>();
        try (var root =
                        KnowledgeModelAttemptScope.open(
                                () -> {
                                    if (revoked.get()) throw source;
                                },
                                first);
                var lease = KnowledgeModelAttemptScope.capture()) {
            assertNotNull(lease);
            RuntimeException expected;
            if (sourceFirst) {
                revoked.set(true);
                assertSame(source, assertThrows(ResponseStatusException.class, lease::check));
                expected = source;
            } else {
                assertSame(
                        cancelled,
                        assertThrows(
                                CancellationException.class,
                                () -> lease.recordCancellation(cancelled)));
                revoked.set(true);
                expected = cancelled;
            }
            assertSame(expected, assertThrows(RuntimeException.class, root::check));
            assertSame(
                    expected,
                    assertThrows(RuntimeException.class, () -> root.recordCancellation(cancelled)));
            assertSame(expected, first.get());
            assertSame(expected, root.terminalFailure());
            assertSame(expected, lease.terminalFailure());
        }
    }

    @Test
    void independentNestedRootFailureDoesNotPoisonTheParentAndSuspendRestoresIt() {
        var parentChecks = new AtomicInteger();
        try (var parent = KnowledgeModelAttemptScope.open(parentChecks::incrementAndGet)) {
            try (var ignored = KnowledgeModelAttemptScope.suspend()) {
                assertNull(KnowledgeModelAttemptScope.capture());
            }
            var innerFailure = sourceChanged();
            try (var nested =
                    KnowledgeModelAttemptScope.open(
                            () -> {
                                throw innerFailure;
                            })) {
                assertSame(
                        innerFailure, assertThrows(ResponseStatusException.class, nested::check));
            }
            assertNull(parent.terminalFailure());
            try (var captured = KnowledgeModelAttemptScope.capture()) {
                assertNotNull(captured);
                captured.check();
            }
            parent.check();
            assertTrue(parentChecks.get() >= 2);
        }
        assertNull(KnowledgeModelAttemptScope.capture());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void explicitCancellationPrecedesSourceFailureDiscoveredByCallbackCleanup(boolean wrapped) {
        var revoked = new AtomicBoolean();
        var source = sourceChanged();
        var cancelled = new CancellationException("original cancellation reason");
        try (var scope =
                KnowledgeModelAttemptScope.open(
                        () -> {
                            if (revoked.get()) throw source;
                        })) {
            var actual =
                    assertThrows(
                            CancellationException.class,
                            () ->
                                    scope.callback(
                                            () -> {
                                                revoked.set(true);
                                                if (wrapped)
                                                    throw new IllegalStateException(
                                                            "adapter wrapper", cancelled);
                                                throw cancelled;
                                            }));
            assertSame(cancelled, actual);
            assertSame(cancelled, scope.terminalFailure());
        }
    }

    @Test
    void ordinaryProviderFailureIsNotStickyButAConcurrentSourceFailureOverridesIt() {
        var revoked = new AtomicBoolean();
        var source = sourceChanged();
        var provider = new IllegalStateException("provider HTTP 503");
        try (var scope =
                KnowledgeModelAttemptScope.open(
                        () -> {
                            if (revoked.get()) throw source;
                        })) {
            assertSame(
                    provider,
                    assertThrows(
                            IllegalStateException.class,
                            () ->
                                    scope.callback(
                                            () -> {
                                                throw provider;
                                            })));
            assertNull(scope.terminalFailure());
            assertEquals("recovered", scope.callback(() -> "recovered"));
            assertSame(
                    source,
                    assertThrows(
                            ResponseStatusException.class,
                            () ->
                                    scope.callback(
                                            () -> {
                                                revoked.set(true);
                                                throw provider;
                                            })));
            assertSame(source, scope.terminalFailure());
        }
    }

    @Test
    void wrappedInterruptedExceptionRetainsCancellationAndRestoresTheInterruptFlag() {
        var interrupted = new InterruptedException("private host interruption");
        try (var scope = KnowledgeModelAttemptScope.open(null)) {
            var cancelled =
                    assertThrows(
                            CancellationException.class,
                            () ->
                                    scope.checkFailure(
                                            new IllegalStateException("wrapper", interrupted)));
            assertSame(interrupted, cancelled.getCause());
            assertFalse(cancelled.getMessage().contains("private"));
            assertTrue(Thread.currentThread().isInterrupted());
            assertSame(cancelled, scope.terminalFailure());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void cyclicProviderCauseIsBoundedAndDoesNotBecomeATrustedFailure() {
        var cyclic =
                new RuntimeException("cyclic provider failure") {
                    @Override
                    public synchronized Throwable getCause() {
                        return this;
                    }
                };
        try (var scope = KnowledgeModelAttemptScope.open(null)) {
            assertDoesNotThrow(() -> scope.checkFailure(cyclic));
            assertNull(scope.terminalFailure());
        }
    }

    @Test
    void subscriptionRechecksEachSubmissionAndKeepsTheDeferredSourceUnderTrustedContext() {
        Principal alice = () -> "alice";
        var original = new MockHttpServletRequest();
        original.setUserPrincipal(alice);
        var tenant = new TenantContext.TenantInfo("trusted");
        Consumer<ExecutionProgress.Event> progress = event -> {};
        TenantContext.set(tenant);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(original));
        MDC.setContextMap(Map.of("trace", "trusted"));
        ExecutionProgress.attach(progress);
        var sourceSubscriptions = new AtomicInteger();
        try (var scope = KnowledgeModelAttemptScope.open(() -> {});
                var lease = KnowledgeModelAttemptScope.capture()) {
            assertNotNull(lease);
            var source =
                    lease.guardSubscription(
                            () ->
                                    Mono.defer(
                                            () -> {
                                                assertIdentity(tenant, alice, "trusted", progress);
                                                sourceSubscriptions.incrementAndGet();
                                                return Mono.just("response");
                                            }));
            var baseline = new MockHttpServletRequest();
            baseline.setUserPrincipal(() -> "worker");
            var baselineAttributes = new ServletRequestAttributes(baseline);
            TenantContext.set(new TenantContext.TenantInfo("worker"));
            RequestContextHolder.setRequestAttributes(baselineAttributes);
            MDC.setContextMap(Map.of("trace", "worker"));
            ExecutionProgress.attach(null);
            assertEquals(
                    java.util.List.of("response", "response"),
                    source.repeat(1).collectList().block());
            assertEquals(2, sourceSubscriptions.get());
            assertSame(baselineAttributes, RequestContextHolder.getRequestAttributes());
            assertEquals("worker", TenantContext.tenantId());
            assertEquals(Map.of("trace", "worker"), MDC.getCopyOfContextMap());
            assertNull(ExecutionProgress.capture());
            lease.close();
            assertThrows(CancellationException.class, source::block);
            assertEquals(2, sourceSubscriptions.get());
        }
    }

    @Test
    void explicitWorkerHandleObservesOwnerInterruptionWithoutClearingEitherFlag() throws Exception {
        var submissions = new AtomicInteger();
        try (var root = KnowledgeModelAttemptScope.open(null);
                var lease = KnowledgeModelAttemptScope.capture();
                var worker = Executors.newSingleThreadExecutor()) {
            assertNotNull(lease);
            var owner = Thread.currentThread();
            owner.interrupt();
            var pending =
                    java.util.concurrent.CompletableFuture.runAsync(
                            () -> {
                                assertFalse(Thread.currentThread().isInterrupted());
                                assertTrue(owner.isInterrupted());
                                var cancelled =
                                        assertThrows(
                                                CancellationException.class,
                                                () -> lease.callback(submissions::incrementAndGet));
                                assertSame(cancelled, root.terminalFailure());
                                assertFalse(Thread.currentThread().isInterrupted());
                            },
                            worker);
            // An unfinished join temporarily clears this flag, so keep it set until the worker
            // ends.
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!pending.isDone() && System.nanoTime() - deadline < 0) {
                Thread.onSpinWait();
            }
            assertTrue(pending.isDone(), "worker did not observe the owner's interruption in time");
            pending.join();
            assertTrue(owner.isInterrupted());
            assertTrue(Thread.interrupted());
            assertEquals(0, submissions.get());
        } finally {
            Thread.interrupted();
        }
    }

    private static void assertIdentity(
            TenantContext.TenantInfo tenant,
            Principal principal,
            String trace,
            Consumer<ExecutionProgress.Event> progress) {
        assertSame(tenant, TenantContext.get());
        var attributes =
                assertInstanceOf(
                        ServletRequestAttributes.class,
                        RequestContextHolder.currentRequestAttributes());
        assertSame(principal, attributes.getRequest().getUserPrincipal());
        assertEquals(Map.of("trace", trace), MDC.getCopyOfContextMap());
        assertSame(progress, ExecutionProgress.capture());
    }

    private static ResponseStatusException sourceChanged() {
        return new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE, "original source changed");
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(3, TimeUnit.SECONDS))
                throw new AssertionError("validator was not released");
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }

    private static void clearContext() {
        TenantContext.clear();
        RequestContextHolder.resetRequestAttributes();
        MDC.clear();
        ExecutionProgress.attach(null);
    }
}
