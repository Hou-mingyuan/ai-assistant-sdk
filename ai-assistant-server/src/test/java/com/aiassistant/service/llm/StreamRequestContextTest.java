package com.aiassistant.service.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.TenantContext;
import com.aiassistant.execution.ExecutionIdentity;
import com.aiassistant.execution.ExecutionIdentityContext;
import com.aiassistant.observability.ExecutionProgress;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.security.Principal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class StreamRequestContextTest {
    @AfterEach
    void clearCallerContext() {
        clearContext();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void capturesTrustedPrincipalAndFullContextBeforeLeavingTheCallerAndRestoresWorker(boolean fail)
            throws Exception {
        var principalContext = new ThreadLocal<Principal>();
        Principal alice = () -> "alice";
        principalContext.set(alice);
        var originalRequest = new MockHttpServletRequest();
        originalRequest.setAttribute("verified-tenant", "tenant-a");
        var securityRequest =
                new HttpServletRequestWrapper(originalRequest) {
                    @Override
                    public Principal getUserPrincipal() {
                        return principalContext.get();
                    }

                    @Override
                    public String getRemoteUser() {
                        var principal = principalContext.get();
                        return principal == null ? null : principal.getName();
                    }
                };
        var callerAttributes = new ServletRequestAttributes(securityRequest);
        var capturedTenant = fullTenant("tenant-a");
        List<ExecutionProgress.Event> capturedEvents = new CopyOnWriteArrayList<>();
        Consumer<ExecutionProgress.Event> capturedProgress = capturedEvents::add;
        install(
                capturedTenant,
                callerAttributes,
                Map.of("requestId", "request-a"),
                capturedProgress);
        var captured = StreamRequestContext.capture();
        assertSame(callerAttributes, RequestContextHolder.getRequestAttributes());
        assertSame(capturedTenant, TenantContext.get());
        assertSame(capturedProgress, ExecutionProgress.capture());

        principalContext.remove();
        var callerAfter = attributes("caller-after");
        var callerAfterTenant = fullTenant("caller-after");
        install(callerAfterTenant, callerAfter, Map.of("requestId", "caller-after"), null);
        try (var worker = Executors.newSingleThreadExecutor()) {
            worker.submit(
                            () -> {
                                var previousAttributes = attributes("worker-user");
                                var previousTenant = fullTenant("worker-tenant");
                                List<ExecutionProgress.Event> workerEvents = new ArrayList<>();
                                Consumer<ExecutionProgress.Event> previousProgress =
                                        workerEvents::add;
                                install(
                                        previousTenant,
                                        previousAttributes,
                                        Map.of("requestId", "worker-request", "workerOnly", "keep"),
                                        previousProgress);
                                try {
                                    Runnable callback =
                                            () -> {
                                                try (var ignored = captured.attach()) {
                                                    assertSame(capturedTenant, TenantContext.get());
                                                    assertEquals(
                                                            Map.of("requestId", "request-a"),
                                                            MDC.getCopyOfContextMap());
                                                    assertSame(
                                                            capturedProgress,
                                                            ExecutionProgress.capture());
                                                    var active =
                                                            (ServletRequestAttributes)
                                                                    RequestContextHolder
                                                                            .currentRequestAttributes();
                                                    assertSame(
                                                            alice,
                                                            active.getRequest().getUserPrincipal());
                                                    assertEquals(
                                                            "alice",
                                                            active.getRequest().getRemoteUser());
                                                    assertEquals(
                                                            "tenant-a",
                                                            active.getRequest()
                                                                    .getAttribute(
                                                                            "verified-tenant"));
                                                    ExecutionProgress.emit(
                                                            ExecutionProgress.Stage.QUERY,
                                                            ExecutionProgress.State.FINISHED,
                                                            3);
                                                    // A host callback may change any supported
                                                    // thread context.
                                                    install(
                                                            fullTenant("callback-mutated"),
                                                            attributes("callback-user"),
                                                            Map.of("requestId", "callback-mutated"),
                                                            null);
                                                    if (fail)
                                                        throw new IllegalStateException(
                                                                "synthetic callback failure");
                                                }
                                            };
                                    if (fail)
                                        assertThrows(IllegalStateException.class, callback::run);
                                    else callback.run();
                                    assertSame(previousTenant, TenantContext.get());
                                    assertSame(
                                            previousAttributes,
                                            RequestContextHolder.getRequestAttributes());
                                    assertEquals(
                                            Map.of(
                                                    "requestId",
                                                    "worker-request",
                                                    "workerOnly",
                                                    "keep"),
                                            MDC.getCopyOfContextMap());
                                    assertSame(previousProgress, ExecutionProgress.capture());
                                    assertTrue(workerEvents.isEmpty());
                                } finally {
                                    clearContext();
                                }
                            })
                    .get(3, TimeUnit.SECONDS);
        } finally {
            principalContext.remove();
        }
        assertEquals(1, capturedEvents.size());
        assertSame(callerAfterTenant, TenantContext.get());
        assertSame(callerAfter, RequestContextHolder.getRequestAttributes());
        assertEquals("caller-after", MDC.get("requestId"));
        assertNull(ExecutionProgress.capture());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void populatedCaptureRestoresAnInitiallyEmptyWorkerAfterSuccessOrException(boolean fail)
            throws Exception {
        install(
                fullTenant("captured"),
                attributes("alice"),
                Map.of("requestId", "captured"),
                event -> {});
        var captured = StreamRequestContext.capture();
        try (var worker = Executors.newSingleThreadExecutor()) {
            worker.submit(
                            () -> {
                                assertEmptyContext();
                                try {
                                    try (var ignored = captured.attach()) {
                                        assertEquals("captured", TenantContext.tenantId());
                                        if (fail)
                                            throw new IllegalArgumentException(
                                                    "synthetic callback failure");
                                    }
                                } catch (IllegalArgumentException failure) {
                                    assertTrue(fail);
                                }
                                assertEmptyContext();
                            })
                    .get(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void missingCapturedValuesClearEveryWorkerContextAndRestoreThemOnClose() {
        clearContext();
        var empty = StreamRequestContext.capture();
        var previousTenant = fullTenant("worker");
        var previousRequest = attributes("worker");
        Consumer<ExecutionProgress.Event> previousProgress = event -> {};
        install(previousTenant, previousRequest, Map.of("worker", "original"), previousProgress);
        try (var ignored = empty.attach()) {
            assertEmptyContext();
        }
        assertSame(previousTenant, TenantContext.get());
        assertSame(previousRequest, RequestContextHolder.getRequestAttributes());
        assertEquals(Map.of("worker", "original"), MDC.getCopyOfContextMap());
        assertSame(previousProgress, ExecutionProgress.capture());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nestedAttachmentsRestoreTheOuterCaptureThenTheOriginalWorker(boolean fail) {
        var firstTenant = fullTenant("first");
        var firstRequest = attributes("first-user");
        Consumer<ExecutionProgress.Event> firstProgress = event -> {};
        install(firstTenant, firstRequest, Map.of("requestId", "first"), firstProgress);
        var first = StreamRequestContext.capture();
        var secondTenant = fullTenant("second");
        Consumer<ExecutionProgress.Event> secondProgress = event -> {};
        install(
                secondTenant,
                attributes("second-user"),
                Map.of("requestId", "second"),
                secondProgress);
        var second = StreamRequestContext.capture();
        var workerTenant = fullTenant("worker");
        var workerRequest = attributes("worker-user");
        Consumer<ExecutionProgress.Event> workerProgress = event -> {};
        install(workerTenant, workerRequest, Map.of("worker", "keep"), workerProgress);
        try (var outer = first.attach()) {
            var outerRequest = RequestContextHolder.getRequestAttributes();
            Runnable innerCallback =
                    () -> {
                        try (var inner = second.attach()) {
                            assertSame(secondTenant, TenantContext.get());
                            assertEquals("second-user", currentPrincipal());
                            assertEquals(Map.of("requestId", "second"), MDC.getCopyOfContextMap());
                            assertSame(secondProgress, ExecutionProgress.capture());
                            if (fail) throw new IllegalStateException("synthetic nested failure");
                        }
                    };
            if (fail) assertThrows(IllegalStateException.class, innerCallback::run);
            else innerCallback.run();
            assertSame(firstTenant, TenantContext.get());
            assertSame(outerRequest, RequestContextHolder.getRequestAttributes());
            assertEquals("first-user", currentPrincipal());
            assertEquals(Map.of("requestId", "first"), MDC.getCopyOfContextMap());
            assertSame(firstProgress, ExecutionProgress.capture());
        }
        assertSame(workerTenant, TenantContext.get());
        assertSame(workerRequest, RequestContextHolder.getRequestAttributes());
        assertEquals(Map.of("worker", "keep"), MDC.getCopyOfContextMap());
        assertSame(workerProgress, ExecutionProgress.capture());
    }

    @Test
    void captureDoesNotInstallItsViewOrResolveThePrincipalAgainWhenAttached() {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        Principal alice = () -> "alice";
        var request =
                new HttpServletRequestWrapper(new MockHttpServletRequest()) {
                    @Override
                    public Principal getUserPrincipal() {
                        calls.incrementAndGet();
                        return alice;
                    }
                };
        var original = new ServletRequestAttributes(request);
        RequestContextHolder.setRequestAttributes(original);
        var captured = StreamRequestContext.capture();
        assertSame(original, RequestContextHolder.getRequestAttributes());
        assertEquals(1, calls.get());
        try (var ignored = captured.attach()) {
            assertEquals("alice", currentPrincipal());
            assertEquals("alice", currentPrincipal());
        }
        try (var ignored = captured.attach()) {
            assertEquals("alice", currentPrincipal());
        }
        assertEquals(1, calls.get());
        assertSame(original, RequestContextHolder.getRequestAttributes());
    }

    @Test
    void ordinaryCapturePreservesTheRawRequestBindingsInheritanceForANewThread() throws Exception {
        var principalReads = new java.util.concurrent.atomic.AtomicInteger();
        var nameReads = new java.util.concurrent.atomic.AtomicInteger();
        Principal alice =
                () -> {
                    nameReads.incrementAndGet();
                    return "alice";
                };
        var request =
                new HttpServletRequestWrapper(new MockHttpServletRequest()) {
                    @Override
                    public Principal getUserPrincipal() {
                        principalReads.incrementAndGet();
                        return alice;
                    }
                };
        var original = new ServletRequestAttributes(request);
        var inherited = new java.util.concurrent.atomic.AtomicReference<RequestAttributes>();
        var childFailure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        RequestContextHolder.setRequestAttributes(original, true);
        try {
            StreamRequestContext.capture();
            assertSame(original, RequestContextHolder.getRequestAttributes());
            assertEquals(1, principalReads.get());
            assertEquals(1, nameReads.get());
            var child =
                    new Thread(
                            () -> {
                                try {
                                    inherited.set(RequestContextHolder.getRequestAttributes());
                                    assertSame(
                                            original, RequestContextHolder.getRequestAttributes());
                                } catch (Throwable failure) {
                                    childFailure.set(failure);
                                } finally {
                                    clearContext();
                                }
                            },
                            "capture-inherited-request-check");
            child.start();
            child.join(3_000);
            assertFalse(child.isAlive(), "new request-binding check thread must finish");
            if (childFailure.get() != null) throw new AssertionError(childFailure.get());
            assertSame(original, inherited.get());
            assertSame(original, RequestContextHolder.getRequestAttributes());
            assertEquals(1, principalReads.get());
            assertEquals(1, nameReads.get());
        } finally {
            clearContext();
        }
    }

    @ParameterizedTest
    @CsvSource({"getUserPrincipal,false", "getUserPrincipal,true", "getName,false", "getName,true"})
    void principalResolutionCannotPoisonTheCallerOrLaterCapturedAttachments(
            String callback, boolean fail) {
        var armed = new java.util.concurrent.atomic.AtomicBoolean(true);
        var principalCalls = new java.util.concurrent.atomic.AtomicInteger();
        var nameCalls = new java.util.concurrent.atomic.AtomicInteger();
        var callbackFailure = new IllegalStateException("synthetic principal resolution failure");
        var forgedTenant = fullTenant("forged-tenant");
        var forgedRequest = attributes("forged-user");
        Consumer<ExecutionProgress.Event> forgedProgress = event -> {};
        var originalTenant = fullTenant("trusted-tenant");
        var originalMdc = Map.of("requestId", "trusted", "callerOnly", "retain");
        Consumer<ExecutionProgress.Event> originalProgress = event -> {};
        var originalBinding =
                new java.util.concurrent.atomic.AtomicReference<ServletRequestAttributes>();
        Runnable poison =
                () -> {
                    if (!armed.get()) return;
                    install(
                            forgedTenant,
                            forgedRequest,
                            Map.of("requestId", "forged", "forgedOnly", "must-not-escape"),
                            forgedProgress);
                    if (fail) throw callbackFailure;
                };
        Principal alice =
                () -> {
                    assertBoundContext(
                            originalTenant, originalBinding.get(), originalMdc, originalProgress);
                    nameCalls.incrementAndGet();
                    if ("getName".equals(callback)) poison.run();
                    return "alice";
                };
        var originalRequest = new MockHttpServletRequest();
        originalRequest.setAttribute("capture-source", "trusted-request");
        var securityRequest =
                new HttpServletRequestWrapper(originalRequest) {
                    @Override
                    public Principal getUserPrincipal() {
                        assertBoundContext(
                                originalTenant,
                                originalBinding.get(),
                                originalMdc,
                                originalProgress);
                        principalCalls.incrementAndGet();
                        if ("getUserPrincipal".equals(callback)) poison.run();
                        return alice;
                    }
                };
        var originalAttributes = new ServletRequestAttributes(securityRequest);
        originalBinding.set(originalAttributes);
        install(originalTenant, originalAttributes, originalMdc, originalProgress);

        StreamRequestContext captured;
        if (fail) {
            assertSame(
                    callbackFailure,
                    assertThrows(IllegalStateException.class, StreamRequestContext::capture));
            assertBoundContext(originalTenant, originalAttributes, originalMdc, originalProgress);
            assertEquals(1, principalCalls.get());
            assertEquals("getName".equals(callback) ? 1 : 0, nameCalls.get());
            // A failed capture must leave a fresh capture using the original caller bindings.
            armed.set(false);
            captured = StreamRequestContext.capture();
        } else {
            captured = StreamRequestContext.capture();
        }
        assertBoundContext(originalTenant, originalAttributes, originalMdc, originalProgress);
        assertEquals(fail ? 2 : 1, principalCalls.get());
        assertEquals(fail && "getName".equals(callback) ? 2 : 1, nameCalls.get());
        int principalReads = principalCalls.get();
        int nameReads = nameCalls.get();

        var workerTenant = fullTenant("worker-tenant");
        var workerAttributes = attributes("worker-user");
        var workerMdc = Map.of("requestId", "worker", "workerOnly", "retain");
        Consumer<ExecutionProgress.Event> workerProgress = event -> {};
        install(workerTenant, workerAttributes, workerMdc, workerProgress);
        try (var ignored = captured.attach()) {
            assertSame(originalTenant, TenantContext.get());
            assertEquals(originalMdc, MDC.getCopyOfContextMap());
            assertSame(originalProgress, ExecutionProgress.capture());
            var active =
                    assertInstanceOf(
                            ServletRequestAttributes.class,
                            RequestContextHolder.currentRequestAttributes());
            var stableRequest =
                    assertInstanceOf(HttpServletRequestWrapper.class, active.getRequest());
            assertSame(securityRequest, stableRequest.getRequest());
            assertEquals("trusted-request", stableRequest.getAttribute("capture-source"));
            assertEquals(
                    "trusted-request",
                    active.getAttribute("capture-source", RequestAttributes.SCOPE_REQUEST));
            assertSame(alice, stableRequest.getUserPrincipal());
            assertEquals("alice", stableRequest.getRemoteUser());
            assertEquals(principalReads, principalCalls.get());
            assertEquals(nameReads, nameCalls.get());
            assertSame(originalTenant, TenantContext.get());
            assertEquals(originalMdc, MDC.getCopyOfContextMap());
            assertSame(originalProgress, ExecutionProgress.capture());
        }
        assertBoundContext(workerTenant, workerAttributes, workerMdc, workerProgress);
        assertEquals(principalReads, principalCalls.get());
        assertEquals(nameReads, nameCalls.get());
    }

    @Test
    void anonymousPrincipalCannotBecomeAWorkersUnrelatedLoggedInUser() throws Exception {
        var securityPrincipal = new ThreadLocal<Principal>();
        var request =
                new HttpServletRequestWrapper(new MockHttpServletRequest()) {
                    @Override
                    public Principal getUserPrincipal() {
                        return securityPrincipal.get();
                    }

                    @Override
                    public String getRemoteUser() {
                        return "must-not-leak-worker-user";
                    }
                };
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        var captured = StreamRequestContext.capture();
        try (var worker = Executors.newSingleThreadExecutor()) {
            worker.submit(
                            () -> {
                                securityPrincipal.set(() -> "unrelated-worker-user");
                                try (var ignored = captured.attach()) {
                                    var active =
                                            (ServletRequestAttributes)
                                                    RequestContextHolder.currentRequestAttributes();
                                    assertNull(active.getRequest().getUserPrincipal());
                                    assertNull(active.getRequest().getRemoteUser());
                                } finally {
                                    securityPrincipal.remove();
                                }
                                assertNull(RequestContextHolder.getRequestAttributes());
                            })
                    .get(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void mdcSnapshotIsReusableAndCannotBeMutatedByCallerOrAnEarlierAttachment() {
        MDC.put("requestId", "captured");
        var captured = StreamRequestContext.capture();
        MDC.put("requestId", "caller-after");
        try (var ignored = captured.attach()) {
            assertEquals(Map.of("requestId", "captured"), MDC.getCopyOfContextMap());
            MDC.put("requestId", "first-attachment-change");
            MDC.put("extra", "first-only");
        }
        assertEquals(Map.of("requestId", "caller-after"), MDC.getCopyOfContextMap());
        try (var ignored = captured.attach()) {
            assertEquals(Map.of("requestId", "captured"), MDC.getCopyOfContextMap());
        }
    }

    @Test
    void duplicateCloseDoesNotOverwriteChangesMadeAfterRestoration() {
        MDC.put("requestId", "captured");
        var captured = StreamRequestContext.capture();
        MDC.put("requestId", "worker-original");
        var scope = captured.attach();
        scope.close();
        MDC.put("requestId", "worker-later");
        scope.close();
        assertEquals("worker-later", MDC.get("requestId"));
    }

    @Test
    void closingOnAnotherThreadIsRejectedWithoutModifyingEitherThreadsContext() throws Exception {
        MDC.put("requestId", "captured");
        var captured = StreamRequestContext.capture();
        MDC.put("requestId", "attaching-thread-original");
        var scope = captured.attach();
        try (var worker = Executors.newSingleThreadExecutor()) {
            worker.submit(
                            () -> {
                                MDC.put("requestId", "other-thread");
                                try {
                                    assertThrows(IllegalStateException.class, scope::close);
                                    assertEquals("other-thread", MDC.get("requestId"));
                                } finally {
                                    clearContext();
                                }
                            })
                    .get(3, TimeUnit.SECONDS);
            assertEquals("captured", MDC.get("requestId"));
        } finally {
            scope.close();
        }
        assertEquals("attaching-thread-original", MDC.get("requestId"));
    }

    @Test
    void sameCaptureCanAttachConcurrentlyWithoutSharingWorkerMdcOrRestorationState()
            throws Exception {
        var tenant = fullTenant("captured");
        install(tenant, attributes("alice"), Map.of("requestId", "captured"), null);
        var captured = StreamRequestContext.capture();
        var bothAttached = new java.util.concurrent.CyclicBarrier(2);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var futures = new ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 2; i++) {
                String workerName = "worker-" + i;
                futures.add(
                        workers.submit(
                                () -> {
                                    MDC.put("requestId", workerName);
                                    try {
                                        try (var ignored = captured.attach()) {
                                            assertSame(tenant, TenantContext.get());
                                            assertEquals("alice", currentPrincipal());
                                            MDC.put("attachment", workerName);
                                            bothAttached.await(2, TimeUnit.SECONDS);
                                            assertEquals(workerName, MDC.get("attachment"));
                                            assertEquals("captured", MDC.get("requestId"));
                                        }
                                        assertEquals(
                                                Map.of("requestId", workerName),
                                                MDC.getCopyOfContextMap());
                                        assertNull(TenantContext.get());
                                        assertNull(RequestContextHolder.getRequestAttributes());
                                    } finally {
                                        clearContext();
                                    }
                                    return null;
                                }));
            }
            for (var future : futures) future.get(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void explicitIdentityCapturesAcrossWorkerAndRestoresPreviousIdentity() throws Exception {
        var identity = new ExecutionIdentity("request-identity", "task-identity");
        StreamRequestContext captured;
        try (var installed = ExecutionIdentityContext.install(identity)) {
            captured = StreamRequestContext.capture();
            assertThat(StreamRequestContext.currentIdentity()).contains(identity);
        }
        assertThat(captured.identity()).contains(identity);
        assertThat(StreamRequestContext.currentIdentity()).isEmpty();

        try (var worker = Executors.newSingleThreadExecutor()) {
            worker.submit(
                            () -> {
                                var previous =
                                        new ExecutionIdentity("worker-request", "worker-task");
                                try (var previousContext =
                                        StreamRequestContext.capture(previous).attach()) {
                                    assertThat(StreamRequestContext.currentIdentity())
                                            .contains(previous);
                                    try (var attached = captured.attach()) {
                                        assertThat(StreamRequestContext.currentIdentity())
                                                .contains(identity);
                                        assertThat(captured.identity()).contains(identity);
                                    }
                                    assertThat(StreamRequestContext.currentIdentity())
                                            .contains(previous);
                                }
                                assertThat(StreamRequestContext.currentIdentity()).isEmpty();
                            })
                    .get(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void rejectedOuterCloseCannotReplaceOrLeakTheInnerPrincipal() throws Exception {
        install(fullTenant("alice"), attributes("alice"), Map.of("requestId", "a"), e -> {});
        var first = StreamRequestContext.capture(new ExecutionIdentity("a", "first"));
        Consumer<ExecutionProgress.Event> observer = e -> {};
        var bob = fullTenant("bob");
        install(bob, attributes("bob"), Map.of("requestId", "b"), observer);
        var second = StreamRequestContext.capture(new ExecutionIdentity("b", "second"));
        clearContext();
        try (var pool = Executors.newSingleThreadExecutor()) {
            pool.submit(
                            () -> {
                                try (var outer = first.attach();
                                        var inner = second.attach()) {
                                    assertThrows(IllegalStateException.class, outer::close);
                                    assertEquals("bob", currentPrincipal());
                                    assertSame(bob, TenantContext.get());
                                    assertSame(observer, ExecutionProgress.capture());
                                    assertEquals("b", MDC.get("requestId"));
                                    assertEquals(
                                            second.identity(),
                                            StreamRequestContext.currentIdentity());
                                }
                            })
                    .get(5, TimeUnit.SECONDS);
            pool.submit(
                            () -> {
                                assertNull(TenantContext.get());
                                assertNull(RequestContextHolder.getRequestAttributes());
                                assertNull(ExecutionProgress.capture());
                                assertTrue(StreamRequestContext.currentIdentity().isEmpty());
                                assertNull(MDC.get("requestId"));
                            })
                    .get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void noArgumentCapturePreservesAnAlreadyAttachedIdentity() {
        var identity = new ExecutionIdentity("request-ambient", "task-ambient");
        try (var ignored = ExecutionIdentityContext.install(identity)) {
            var recaptured = StreamRequestContext.capture();
            assertThat(recaptured.identity()).contains(identity);
            assertThat(StreamRequestContext.currentIdentity()).contains(identity);
        }
        assertThat(StreamRequestContext.currentIdentity()).isEmpty();
    }

    private static TenantContext.TenantInfo fullTenant(String name) {
        return new TenantContext.TenantInfo(
                name, "Full display " + name, "model-" + name, 7, Set.of("orders", "policies"));
    }

    private static ServletRequestAttributes attributes(String user) {
        var request = new MockHttpServletRequest();
        request.setUserPrincipal(() -> user);
        return new ServletRequestAttributes(request);
    }

    private static String currentPrincipal() {
        return ((ServletRequestAttributes) RequestContextHolder.currentRequestAttributes())
                .getRequest()
                .getUserPrincipal()
                .getName();
    }

    private static void install(
            TenantContext.TenantInfo tenant,
            RequestAttributes attributes,
            Map<String, String> mdc,
            Consumer<ExecutionProgress.Event> progress) {
        TenantContext.set(tenant);
        RequestContextHolder.setRequestAttributes(attributes);
        MDC.clear();
        MDC.setContextMap(mdc);
        ExecutionProgress.attach(progress);
    }

    private static void assertBoundContext(
            TenantContext.TenantInfo tenant,
            RequestAttributes attributes,
            Map<String, String> mdc,
            Consumer<ExecutionProgress.Event> progress) {
        assertSame(tenant, TenantContext.get());
        assertSame(attributes, RequestContextHolder.getRequestAttributes());
        assertEquals(mdc, MDC.getCopyOfContextMap());
        assertSame(progress, ExecutionProgress.capture());
    }

    private static void assertEmptyContext() {
        assertNull(TenantContext.get());
        assertNull(RequestContextHolder.getRequestAttributes());
        assertNull(ExecutionProgress.capture());
        var values = MDC.getCopyOfContextMap();
        assertTrue(values == null || values.isEmpty());
    }

    private static void clearContext() {
        TenantContext.clear();
        RequestContextHolder.resetRequestAttributes();
        MDC.clear();
        ExecutionProgress.attach(null);
    }
}
