package com.aiassistant.service.llm;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.TenantContext;
import com.aiassistant.observability.ExecutionProgress;
import java.security.Principal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.reactivestreams.Subscription;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.util.context.Context;

class RequestContextFluxTest {
    @AfterEach
    void clearCallerContext() {
        clearContext();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deferredSubscriptionAndSynchronousSignalsUseTheirRespectiveContexts(boolean fail) {
        var request = state("request");
        var captured = capture(request);
        var caller = state("subscriber");
        install(caller);
        List<Observation> upstream = new ArrayList<>();
        var failure = new IllegalArgumentException("synthetic synchronous failure");
        var source =
                Flux.defer(
                        () -> {
                            upstream.add(observe("subscribe"));
                            return (fail ? Flux.<Integer>error(failure) : Flux.just(7))
                                    .doOnRequest(amount -> upstream.add(observe("request")));
                        });
        var downstream = new RecordingSubscriber<Integer>(1);

        RequestContextFlux.wrap(source, captured).subscribe(downstream);

        assertEquals(List.of("subscribe", "request"), names(upstream));
        assertObservations(request, upstream);
        assertEquals(
                fail
                        ? List.of("onSubscribe", "onError")
                        : List.of("onSubscribe", "onNext", "onComplete"),
                names(downstream.events));
        assertObservations(caller, downstream.events);
        assertEquals(fail ? List.of() : List.of(7), downstream.values);
        assertSame(fail ? failure : null, downstream.error);
        assertRestored(caller);
    }

    @Test
    void manualRequestAndCancelAttachTheRequestAndRestoreEachCallingContext() {
        var request = state("request");
        var captured = capture(request);
        List<Observation> upstream = new ArrayList<>();
        var source =
                Flux.defer(
                        () -> {
                            upstream.add(observe("subscribe"));
                            return Flux.range(1, 10)
                                    .doOnRequest(amount -> upstream.add(observe("request")))
                                    .doOnCancel(() -> upstream.add(observe("cancel")));
                        });
        var subscriberCaller = state("subscriber");
        install(subscriberCaller);
        var downstream = new RecordingSubscriber<Integer>(0);
        RequestContextFlux.wrap(source, captured).subscribe(downstream);
        assertRestored(subscriberCaller);
        assertObservations(subscriberCaller, downstream.events);

        var requestingCaller = state("requesting-caller");
        install(requestingCaller);
        downstream.subscription.request(1);
        assertRestored(requestingCaller);
        assertObservation(requestingCaller, downstream.events.getLast());

        var cancellingCaller = state("cancelling-caller");
        install(cancellingCaller);
        downstream.subscription.cancel();
        assertRestored(cancellingCaller);
        assertEquals(List.of("subscribe", "request", "cancel"), names(upstream));
        assertObservations(request, upstream);
        assertEquals(List.of(1), downstream.values);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void asynchronousSignalsRetainTheEmittersContextAndRestoreItsPopulatedState(boolean fail)
            throws Exception {
        var request = state("request");
        var captured = capture(request);
        var caller = state("subscriber");
        var emitter = state("emitter");
        var sink = new AtomicReference<FluxSink<Integer>>();
        List<Observation> upstream = new CopyOnWriteArrayList<>();
        var source =
                Flux.<Integer>create(
                        value -> {
                            upstream.add(observe("subscribe"));
                            sink.set(value);
                        });
        install(caller);
        var downstream = new RecordingSubscriber<Integer>(Long.MAX_VALUE);
        RequestContextFlux.wrap(source, captured).subscribe(downstream);
        assertRestored(caller);
        assertObservations(request, upstream);
        assertObservations(caller, downstream.events);
        var failure = new IllegalStateException("synthetic asynchronous failure");

        try (var worker = Executors.newSingleThreadExecutor()) {
            worker.submit(
                            () -> {
                                install(emitter);
                                try {
                                    sink.get().next(7);
                                    assertRestored(emitter);
                                    if (fail) sink.get().error(failure);
                                    else sink.get().complete();
                                    assertRestored(emitter);
                                } finally {
                                    clearContext();
                                }
                            })
                    .get(3, TimeUnit.SECONDS);
        }

        assertEquals(
                List.of("onSubscribe", "onNext", fail ? "onError" : "onComplete"),
                names(downstream.events));
        assertObservation(caller, downstream.events.getFirst());
        assertObservations(emitter, downstream.events.subList(1, downstream.events.size()));
        assertEquals(List.of(7), downstream.values);
        assertSame(fail ? failure : null, downstream.error);
        assertRestored(caller);
    }

    @ParameterizedTest
    @EnumSource(FailingOperation.class)
    void upstreamExceptionsRestoreTheCallingContext(FailingOperation operation) {
        var request = state("request");
        var captured = capture(request);
        var caller = state("caller");
        install(caller);
        var failure = new IllegalStateException("synthetic " + operation + " failure");
        var mutated = state("upstream-mutated");
        List<Observation> upstream = new ArrayList<>();
        var source =
                source(
                        actual -> {
                            upstream.add(observe("subscribe"));
                            if (operation == FailingOperation.SUBSCRIBE) {
                                install(mutated);
                                throw failure;
                            }
                            actual.onSubscribe(
                                    new Subscription() {
                                        @Override
                                        public void request(long amount) {
                                            upstream.add(observe("request"));
                                            if (operation == FailingOperation.REQUEST) {
                                                install(mutated);
                                                throw failure;
                                            }
                                        }

                                        @Override
                                        public void cancel() {
                                            upstream.add(observe("cancel"));
                                            if (operation == FailingOperation.CANCEL) {
                                                install(mutated);
                                                throw failure;
                                            }
                                        }
                                    });
                        });
        var wrapped = RequestContextFlux.wrap(source, captured);
        var downstream = new RecordingSubscriber<Integer>(0);

        if (operation == FailingOperation.SUBSCRIBE) {
            assertSame(
                    failure,
                    assertThrows(IllegalStateException.class, () -> wrapped.subscribe(downstream)));
        } else {
            wrapped.subscribe(downstream);
            assertRestored(caller);
            Runnable action =
                    operation == FailingOperation.REQUEST
                            ? () -> downstream.subscription.request(1)
                            : downstream.subscription::cancel;
            assertSame(failure, assertThrows(IllegalStateException.class, action::run));
        }

        assertObservations(request, upstream);
        assertObservations(caller, downstream.events);
        assertRestored(caller);
    }

    @Test
    void downstreamExceptionRestoresTheUpstreamRequestThenTheCallingContext() {
        var request = state("request");
        var captured = capture(request);
        var caller = state("caller");
        install(caller);
        var failure = new IllegalArgumentException("synthetic downstream failure");
        List<Observation> upstream = new ArrayList<>();
        var source =
                source(
                        actual ->
                                actual.onSubscribe(
                                        new Subscription() {
                                            @Override
                                            public void request(long amount) {
                                                upstream.add(observe("before-onNext"));
                                                try {
                                                    actual.onNext(7);
                                                } finally {
                                                    upstream.add(observe("after-onNext"));
                                                }
                                            }

                                            @Override
                                            public void cancel() {}
                                        }));
        var downstream = new RecordingSubscriber<Integer>(0);
        downstream.afterNext =
                value -> {
                    install(state("downstream-mutated"));
                    throw failure;
                };
        RequestContextFlux.wrap(source, captured).subscribe(downstream);

        assertSame(
                failure,
                assertThrows(
                        IllegalArgumentException.class, () -> downstream.subscription.request(1)));

        assertEquals(List.of("before-onNext", "after-onNext"), names(upstream));
        assertObservations(request, upstream);
        assertEquals(List.of("onSubscribe", "onNext"), names(downstream.events));
        assertObservations(caller, downstream.events);
        assertRestored(caller);
    }

    @Test
    void nestedWrappedPublishersRestoreTheOuterRequestBeforeTheOriginalCaller() {
        var outerRequest = state("outer-request");
        var outerCapture = capture(outerRequest);
        var innerRequest = state("inner-request");
        var innerCapture = capture(innerRequest);
        var caller = state("caller");
        install(caller);
        List<Observation> outerUpstream = new ArrayList<>();
        List<Observation> innerUpstream = new ArrayList<>();
        var innerDownstream = new RecordingSubscriber<Integer>(1);
        var innerSource =
                Flux.defer(
                        () -> {
                            innerUpstream.add(observe("inner-subscribe"));
                            return Flux.just(2)
                                    .doOnRequest(
                                            amount -> innerUpstream.add(observe("inner-request")));
                        });
        var outerSource =
                Flux.defer(
                        () -> {
                            outerUpstream.add(observe("before-inner"));
                            RequestContextFlux.wrap(innerSource, innerCapture)
                                    .subscribe(innerDownstream);
                            outerUpstream.add(observe("after-inner"));
                            return Flux.just(1);
                        });
        var outerDownstream = new RecordingSubscriber<Integer>(1);

        RequestContextFlux.wrap(outerSource, outerCapture).subscribe(outerDownstream);

        assertObservations(innerRequest, innerUpstream);
        assertObservations(outerRequest, innerDownstream.events);
        assertEquals(List.of("before-inner", "after-inner"), names(outerUpstream));
        assertObservations(outerRequest, outerUpstream);
        assertObservations(caller, outerDownstream.events);
        assertEquals(List.of(1), outerDownstream.values);
        assertEquals(List.of(2), innerDownstream.values);
        assertRestored(caller);
    }

    @Test
    void reentrantRequestRestoresTheOuterUpstreamAndDownstreamContexts() {
        var request = state("request");
        var captured = capture(request);
        var caller = state("caller");
        install(caller);
        var sequence = new AtomicInteger();
        List<Observation> upstream = new ArrayList<>();
        List<Observation> reentrantCaller = new ArrayList<>();
        var source =
                source(
                        actual ->
                                actual.onSubscribe(
                                        new Subscription() {
                                            @Override
                                            public void request(long amount) {
                                                int value = sequence.incrementAndGet();
                                                upstream.add(observe("before-" + value));
                                                actual.onNext(value);
                                                upstream.add(observe("after-" + value));
                                                if (value == 2) actual.onComplete();
                                            }

                                            @Override
                                            public void cancel() {}
                                        }));
        var downstream = new RecordingSubscriber<Integer>(0);
        downstream.afterNext =
                value -> {
                    if (value == 1) {
                        downstream.subscription.request(1);
                        reentrantCaller.add(observe("after-reentrant-request"));
                    }
                };
        RequestContextFlux.wrap(source, captured).subscribe(downstream);

        downstream.subscription.request(1);

        assertEquals(List.of("before-1", "before-2", "after-2", "after-1"), names(upstream));
        assertObservations(request, upstream);
        assertObservations(caller, reentrantCaller);
        assertObservations(caller, downstream.events);
        assertEquals(List.of(1, 2), downstream.values);
        assertRestored(caller);
    }

    @Test
    void emptyCaptureClearsUpstreamContextAndRestoresThePopulatedDownstreamCaller() {
        clearContext();
        var captured = StreamRequestContext.capture();
        var caller = state("caller");
        install(caller);
        List<Observation> upstream = new ArrayList<>();
        var source =
                Flux.defer(
                        () -> {
                            upstream.add(observe("subscribe"));
                            return Flux.just(7)
                                    .doOnRequest(amount -> upstream.add(observe("request")));
                        });
        var downstream = new RecordingSubscriber<Integer>(1);

        RequestContextFlux.wrap(source, captured).subscribe(downstream);

        assertEquals(2, upstream.size());
        for (var observation : upstream) {
            assertNull(observation.tenant());
            assertNull(observation.principal());
            assertEquals(Map.of(), observation.mdc());
            assertNull(observation.progress());
        }
        assertObservations(caller, downstream.events);
        assertRestored(caller);
    }

    @Test
    void reactorSubscriberContextRemainsVisibleToTheUpstream() {
        var captured = capture(state("request"));
        var caller = state("caller");
        install(caller);
        var downstream = new RecordingSubscriber<String>(1);
        var source =
                Flux.<String>deferContextual(view -> Flux.just(view.<String>get("correlation")));

        RequestContextFlux.wrap(source, captured).subscribe(downstream);

        assertNull(downstream.error);
        assertEquals(List.of("retained-context"), downstream.values);
        assertObservations(caller, downstream.events);
        assertRestored(caller);
    }

    private enum FailingOperation {
        SUBSCRIBE,
        REQUEST,
        CANCEL
    }

    private record State(
            TenantContext.TenantInfo tenant,
            ServletRequestAttributes attributes,
            Principal principal,
            Map<String, String> mdc,
            Consumer<ExecutionProgress.Event> progress) {}

    private record Observation(
            String name,
            TenantContext.TenantInfo tenant,
            Principal principal,
            Map<String, String> mdc,
            Consumer<ExecutionProgress.Event> progress) {}

    private static State state(String name) {
        var tenant =
                new TenantContext.TenantInfo(
                        name,
                        "Display " + name,
                        "model-" + name,
                        17,
                        Set.of("orders", "connector-" + name));
        Principal principal = () -> name;
        var request = new MockHttpServletRequest();
        request.setUserPrincipal(principal);
        return new State(
                tenant,
                new ServletRequestAttributes(request),
                principal,
                Map.of("requestId", name, "traceId", "trace-" + name),
                new ArrayList<ExecutionProgress.Event>()::add);
    }

    private static StreamRequestContext capture(State state) {
        install(state);
        return StreamRequestContext.capture();
    }

    private static void install(State state) {
        TenantContext.set(state.tenant());
        RequestContextHolder.setRequestAttributes(state.attributes());
        MDC.setContextMap(state.mdc());
        ExecutionProgress.attach(state.progress());
    }

    private static void clearContext() {
        TenantContext.clear();
        RequestContextHolder.resetRequestAttributes();
        MDC.clear();
        ExecutionProgress.attach(null);
    }

    private static Observation observe(String name) {
        var attributes = RequestContextHolder.getRequestAttributes();
        Principal principal =
                attributes instanceof ServletRequestAttributes servlet
                        ? servlet.getRequest().getUserPrincipal()
                        : null;
        var mdc = MDC.getCopyOfContextMap();
        return new Observation(
                name,
                TenantContext.get(),
                principal,
                mdc == null ? Map.of() : Map.copyOf(mdc),
                ExecutionProgress.capture());
    }

    private static List<String> names(List<Observation> observations) {
        return observations.stream().map(Observation::name).toList();
    }

    private static void assertObservations(State expected, List<Observation> observations) {
        for (var observation : observations) assertObservation(expected, observation);
    }

    private static void assertObservation(State expected, Observation observation) {
        assertSame(expected.tenant(), observation.tenant(), observation.name());
        assertSame(expected.principal(), observation.principal(), observation.name());
        assertEquals(expected.mdc(), observation.mdc(), observation.name());
        assertSame(expected.progress(), observation.progress(), observation.name());
    }

    private static void assertRestored(State expected) {
        assertSame(expected.attributes(), RequestContextHolder.getRequestAttributes());
        assertObservation(expected, observe("restored"));
    }

    private static Flux<Integer> source(Consumer<CoreSubscriber<? super Integer>> subscription) {
        return new Flux<>() {
            @Override
            public void subscribe(CoreSubscriber<? super Integer> actual) {
                subscription.accept(actual);
            }
        };
    }

    private static final class RecordingSubscriber<T> implements CoreSubscriber<T> {
        private final long initialRequest;
        private final List<Observation> events = new CopyOnWriteArrayList<>();
        private final List<T> values = new CopyOnWriteArrayList<>();
        private Subscription subscription;
        private volatile Throwable error;
        private Consumer<T> afterNext = value -> {};

        private RecordingSubscriber(long initialRequest) {
            this.initialRequest = initialRequest;
        }

        @Override
        public Context currentContext() {
            return Context.of("correlation", "retained-context");
        }

        @Override
        public void onSubscribe(Subscription subscription) {
            this.subscription = subscription;
            events.add(observe("onSubscribe"));
            if (initialRequest > 0) subscription.request(initialRequest);
        }

        @Override
        public void onNext(T value) {
            values.add(value);
            events.add(observe("onNext"));
            afterNext.accept(value);
        }

        @Override
        public void onError(Throwable failure) {
            error = failure;
            events.add(observe("onError"));
        }

        @Override
        public void onComplete() {
            events.add(observe("onComplete"));
        }
    }
}
