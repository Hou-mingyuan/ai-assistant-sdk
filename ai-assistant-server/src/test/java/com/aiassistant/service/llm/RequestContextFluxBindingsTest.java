package com.aiassistant.service.llm;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.TenantContext;
import com.aiassistant.observability.ExecutionProgress;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import reactor.core.publisher.Flux;

class RequestContextFluxBindingsTest {
    @AfterEach
    void clearContext() {
        TenantContext.clear();
        RequestContextHolder.resetRequestAttributes();
        MDC.clear();
        ExecutionProgress.attach(null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"complete", "error", "cancel"})
    void transportSubscriptionRestoresUnreadableWorkerIdentityWithoutResolvingIt(String outcome) {
        var owner = new TenantContext.TenantInfo("owner");
        var request = new MockHttpServletRequest();
        java.security.Principal principal = () -> "alice";
        request.setUserPrincipal(principal);
        TenantContext.set(owner);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        MDC.put("request", "trusted");
        Consumer<ExecutionProgress.Event> trustedProgress = ignored -> {};
        ExecutionProgress.attach(trustedProgress);
        var captured = StreamRequestContext.capture();

        var worker = new TenantContext.TenantInfo("foreign-worker");
        var identityReads = new AtomicInteger();
        var expired =
                new ServletRequestAttributes(
                        new MockHttpServletRequest() {
                            @Override
                            public java.security.Principal getUserPrincipal() {
                                identityReads.incrementAndGet();
                                throw new IllegalStateException(
                                        "Worker security identity has expired");
                            }
                        });
        Consumer<ExecutionProgress.Event> workerProgress = ignored -> {};
        TenantContext.set(worker);
        RequestContextHolder.setRequestAttributes(expired);
        MDC.clear();
        MDC.put("worker", "baseline");
        ExecutionProgress.attach(workerProgress);

        Runnable assertWorker =
                () -> {
                    assertSame(worker, TenantContext.get());
                    assertSame(expired, RequestContextHolder.getRequestAttributes());
                    assertEquals(Map.of("worker", "baseline"), MDC.getCopyOfContextMap());
                    assertSame(workerProgress, ExecutionProgress.capture());
                };
        Runnable assertOwner =
                () -> {
                    assertSame(owner, TenantContext.get());
                    var active =
                            (ServletRequestAttributes)
                                    RequestContextHolder.currentRequestAttributes();
                    assertSame(principal, active.getRequest().getUserPrincipal());
                    assertEquals("alice", active.getRequest().getRemoteUser());
                    assertEquals(Map.of("request", "trusted"), MDC.getCopyOfContextMap());
                    assertSame(trustedProgress, ExecutionProgress.capture());
                };
        var requests = new AtomicInteger();
        var signals = new AtomicInteger();
        var cancels = new AtomicInteger();
        var failure = new IllegalStateException("Controlled exchange failure");
        Flux<String> source =
                Flux.defer(
                        () -> {
                            assertOwner.run();
                            if (outcome.equals("error")) {
                                return Flux.error(failure);
                            }
                            return Flux.concat(
                                    Flux.just("ready"),
                                    outcome.equals("cancel") ? Flux.never() : Flux.empty());
                        });
        source =
                source.doOnRequest(
                                count -> {
                                    assertOwner.run();
                                    requests.incrementAndGet();
                                })
                        .doOnCancel(
                                () -> {
                                    assertOwner.run();
                                    cancels.incrementAndGet();
                                });
        var wrapped =
                RequestContextFlux.wrapBindings(source, captured)
                        .doOnNext(
                                value -> {
                                    assertWorker.run();
                                    signals.incrementAndGet();
                                })
                        .doOnError(error -> assertWorker.run());
        if (outcome.equals("error")) {
            assertSame(failure, assertThrows(IllegalStateException.class, wrapped::blockLast));
            assertEquals(0, signals.get());
        } else {
            assertEquals(
                    "ready", (outcome.equals("cancel") ? wrapped.take(1) : wrapped).blockLast());
            assertEquals(1, signals.get());
        }
        assertTrue(requests.get() > 0);
        assertEquals(outcome.equals("cancel") ? 1 : 0, cancels.get());
        assertEquals(
                0,
                identityReads.get(),
                "Restoring raw worker bindings must not read its principal");
        assertWorker.run();
    }
}
