package com.aiassistant.observability;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.TenantContext;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class ExecutionProgressPhaseTest {
    @Test
    void anOldCallbackCannotRestoreItsObserverAfterTheRequestExits() {
        ExecutionProgress.Scope stale;
        try (var first = ExecutionProgress.attachForRequest(event -> {})) {
            try (var second = ExecutionProgress.attachForRequest(event -> {})) {
                assertThrows(IllegalStateException.class, first::close);
                stale = ExecutionProgress.attach(event -> {});
            }
        }
        assertNull(ExecutionProgress.capture());
        assertThrows(IllegalStateException.class, stale::close);
        assertNull(ExecutionProgress.capture());
    }

    @Test
    void outOfOrderClosePreservesTheInnerObserverAndAllowsRetry() {
        Consumer<ExecutionProgress.Event> observer = event -> {};
        try (var outer = ExecutionProgress.attach(observer);
                var inner = ExecutionProgress.attach(observer)) {
            assertThrows(IllegalStateException.class, outer::close);
            assertSame(observer, ExecutionProgress.capture());
        }
        assertNull(ExecutionProgress.capture());
    }

    @Test
    void duplicateCloseCannotClearTheNextRequestObserver() {
        var old = ExecutionProgress.attach(event -> {});
        old.close();
        Consumer<ExecutionProgress.Event> next = event -> {};
        try (var ignored = ExecutionProgress.attach(next)) {
            old.close();
            assertSame(next, ExecutionProgress.capture());
        }
    }

    @Test
    void anotherThreadCannotRestoreAnUnrelatedObserver() throws Exception {
        try (var pool = Executors.newSingleThreadExecutor();
                var ignored = ExecutionProgress.attach(event -> {});
                var scope = ExecutionProgress.attach(event -> {})) {
            pool.submit(
                            () -> {
                                assertThrows(IllegalStateException.class, scope::close);
                                assertNull(ExecutionProgress.capture());
                            })
                    .get(5, TimeUnit.SECONDS);
        }
    }

    @AfterEach
    void clearContext() {
        TenantContext.clear();
        MDC.clear();
        RequestContextHolder.resetRequestAttributes();
        ExecutionProgress.attach(null);
        Thread.interrupted();
    }

    @ParameterizedTest
    @EnumSource(ExecutionProgress.Stage.class)
    void eachStagePublishesOneMonotonicExitEvenWhenTheOperationFails(
            ExecutionProgress.Stage stage) {
        var events = new CopyOnWriteArrayList<ExecutionProgress.Event>();
        var failure = new IllegalArgumentException("controlled business failure");
        try (var ignored = ExecutionProgress.attach(events::add)) {
            var phase = ExecutionProgress.phase(stage);
            assertSame(
                    failure,
                    assertThrows(
                            IllegalArgumentException.class,
                            () -> {
                                try (phase) {
                                    assertEquals(1, events.size());
                                    assertEquals(
                                            ExecutionProgress.State.STARTED,
                                            events.getFirst().state());
                                    throw failure;
                                }
                            }));
            phase.close();
            assertEquals(
                    List.of(ExecutionProgress.State.STARTED, ExecutionProgress.State.FINISHED),
                    events.stream().map(ExecutionProgress.Event::state).toList());
            assertTrue(events.stream().allMatch(event -> event.stage() == stage));
            assertEquals(0, events.getFirst().durationMs());
            assertTrue(events.getLast().durationMs() >= 0);
            assertTrue(events.stream().allMatch(event -> event.timestampMs() > 0));
        }
        assertNull(ExecutionProgress.capture());
    }

    @Test
    void absentObserverDoesNotConsultServletIdentityOrAttachContext() {
        var calls = new AtomicInteger();
        var request =
                new MockHttpServletRequest() {
                    @Override
                    public java.security.Principal getUserPrincipal() {
                        calls.incrementAndGet();
                        throw new IllegalStateException(
                                "identity should not be read for disabled progress");
                    }
                };
        var attributes = new ServletRequestAttributes(request);
        RequestContextHolder.setRequestAttributes(attributes);
        ExecutionProgress.phase(ExecutionProgress.Stage.RETRIEVAL).close();
        assertEquals(0, calls.get());
        assertSame(attributes, RequestContextHolder.getRequestAttributes());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void notificationCannotReplaceTrustedIdentityOrTheCapturedObserver(boolean throwsFailure) {
        var tenant = new TenantContext.TenantInfo("trusted");
        var request = new MockHttpServletRequest();
        java.security.Principal principal = () -> "alice";
        request.setUserPrincipal(principal);
        var attributes = new ServletRequestAttributes(request);
        TenantContext.set(tenant);
        RequestContextHolder.setRequestAttributes(attributes);
        MDC.put("traceId", "trusted-trace");
        var events = new CopyOnWriteArrayList<ExecutionProgress.Event>();
        var foreignEvents = new CopyOnWriteArrayList<ExecutionProgress.Event>();
        Consumer<ExecutionProgress.Event> observer =
                event -> {
                    assertSame(tenant, TenantContext.get());
                    assertEquals("trusted-trace", MDC.get("traceId"));
                    var active =
                            (ServletRequestAttributes)
                                    RequestContextHolder.currentRequestAttributes();
                    assertSame(principal, active.getRequest().getUserPrincipal());
                    events.add(event);
                    TenantContext.clear();
                    MDC.clear();
                    RequestContextHolder.resetRequestAttributes();
                    ExecutionProgress.attach(foreignEvents::add);
                    if (throwsFailure) {
                        throw new IllegalStateException("controlled observer failure");
                    }
                };
        try (var ignored = ExecutionProgress.attach(observer)) {
            var phase =
                    assertDoesNotThrow(
                            () -> ExecutionProgress.phase(ExecutionProgress.Stage.GENERATION));
            assertSame(attributes, RequestContextHolder.getRequestAttributes());
            assertSame(tenant, TenantContext.get());
            assertEquals("trusted-trace", MDC.get("traceId"));
            assertSame(observer, ExecutionProgress.capture());
            assertDoesNotThrow(phase::close);
            assertSame(attributes, RequestContextHolder.getRequestAttributes());
            assertSame(tenant, TenantContext.get());
            assertEquals("trusted-trace", MDC.get("traceId"));
            assertSame(observer, ExecutionProgress.capture());
            assertEquals(2, events.size());
            assertTrue(foreignEvents.isEmpty());
        }
    }

    @Test
    void finishingOnAnotherThreadRestoresThatWorkersBaselineAndDoesNotSwitchObserver()
            throws Exception {
        var owner = new TenantContext.TenantInfo("owner");
        var events = new CopyOnWriteArrayList<ExecutionProgress.Event>();
        TenantContext.set(owner);
        Consumer<ExecutionProgress.Event> observer =
                event -> {
                    assertSame(owner, TenantContext.get());
                    events.add(event);
                };
        ExecutionProgress.Scope phase;
        try (var ignored = ExecutionProgress.attach(observer)) {
            phase = ExecutionProgress.phase(ExecutionProgress.Stage.RERANKING);
        }
        try (var worker = Executors.newSingleThreadExecutor()) {
            worker.submit(
                            () -> {
                                var baseline = new TenantContext.TenantInfo("worker");
                                TenantContext.set(baseline);
                                MDC.put("traceId", "worker-trace");
                                Consumer<ExecutionProgress.Event> other =
                                        ignored -> fail("wrong observer");
                                try (var ignored = ExecutionProgress.attach(other)) {
                                    phase.close();
                                    phase.close();
                                    assertSame(baseline, TenantContext.get());
                                    assertEquals("worker-trace", MDC.get("traceId"));
                                    assertSame(other, ExecutionProgress.capture());
                                }
                                TenantContext.clear();
                                MDC.clear();
                            })
                    .get(3, TimeUnit.SECONDS);
        }
        assertEquals(2, events.size());
        assertSame(owner, TenantContext.get());
    }

    @Test
    void failedTelemetryContextCaptureDoesNotRejectTheBusinessBoundary() {
        var request =
                new MockHttpServletRequest() {
                    @Override
                    public java.security.Principal getUserPrincipal() {
                        throw new IllegalStateException("controlled unavailable request identity");
                    }
                };
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        var events = new CopyOnWriteArrayList<ExecutionProgress.Event>();
        try (var ignored = ExecutionProgress.attach(events::add)) {
            assertDoesNotThrow(
                    () -> ExecutionProgress.phase(ExecutionProgress.Stage.QUERY).close());
            assertTrue(events.isEmpty());
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void identityLookupCannotPoisonTheBusinessBoundaryOrTheProgressSnapshot(
            boolean mutateName, boolean fail) {
        var tenant = new TenantContext.TenantInfo("trusted");
        var foreignEvents = new CopyOnWriteArrayList<ExecutionProgress.Event>();
        Runnable mutate =
                () -> {
                    TenantContext.set(new TenantContext.TenantInfo("foreign"));
                    RequestContextHolder.resetRequestAttributes();
                    MDC.put("traceId", "foreign");
                    ExecutionProgress.attach(foreignEvents::add);
                };
        var lookupFailure = new IllegalStateException("controlled identity lookup failure");
        java.security.Principal principal =
                () -> {
                    // The name lookup must see the baseline even if the principal getter changed
                    // it.
                    assertSame(tenant, TenantContext.get());
                    assertEquals("trusted", MDC.get("traceId"));
                    if (mutateName) {
                        mutate.run();
                        if (fail) {
                            throw lookupFailure;
                        }
                    }
                    return "alice";
                };
        var request =
                new MockHttpServletRequest() {
                    @Override
                    public java.security.Principal getUserPrincipal() {
                        if (!mutateName) {
                            mutate.run();
                            if (fail) {
                                throw lookupFailure;
                            }
                        }
                        return principal;
                    }
                };
        var attributes = new ServletRequestAttributes(request);
        TenantContext.set(tenant);
        RequestContextHolder.setRequestAttributes(attributes);
        MDC.put("traceId", "trusted");
        var events = new CopyOnWriteArrayList<ExecutionProgress.Event>();
        Consumer<ExecutionProgress.Event> observer =
                event -> {
                    assertSame(tenant, TenantContext.get());
                    assertEquals("trusted", MDC.get("traceId"));
                    var active =
                            (ServletRequestAttributes)
                                    RequestContextHolder.currentRequestAttributes();
                    assertSame(principal, active.getRequest().getUserPrincipal());
                    assertEquals("alice", active.getRequest().getRemoteUser());
                    events.add(event);
                };
        try (var ignored = ExecutionProgress.attach(observer)) {
            try (var phase = ExecutionProgress.phase(ExecutionProgress.Stage.GENERATION)) {
                assertSame(tenant, TenantContext.get());
                assertSame(attributes, RequestContextHolder.getRequestAttributes());
                assertEquals("trusted", MDC.get("traceId"));
                assertSame(observer, ExecutionProgress.capture());
            }
            assertSame(tenant, TenantContext.get());
            assertSame(attributes, RequestContextHolder.getRequestAttributes());
            assertEquals("trusted", MDC.get("traceId"));
            assertSame(observer, ExecutionProgress.capture());
        }
        assertEquals(fail ? 0 : 2, events.size());
        assertTrue(foreignEvents.isEmpty());
    }
}
