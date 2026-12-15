package com.aiassistant.service.llm;

import java.util.concurrent.atomic.AtomicBoolean;
import org.reactivestreams.Subscription;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Flux;
import reactor.util.context.Context;

/**
 * Install the captured request while subscribing/requesting/cancelling an upstream publisher.
 * Synchronous outgoing signals run in the caller's original context; asynchronous signals retain
 * their emitting thread's context. Host callbacks in asynchronous operators attach separately.
 */
public final class RequestContextFlux {
    private RequestContextFlux() {}

    public static <T> Flux<T> wrap(Flux<T> source, StreamRequestContext context) {
        return wrap(source, context, null, true);
    }

    /**
     * An owned transport's cancel callback is one attempt, even when an intermediate operator
     * cancels its source again while unwinding an in-flight drain. This synchronous wrapper adds no
     * worker or lifecycle claim; the caller still owns physical cancellation and exit.
     */
    public static <T> Flux<T> cancelOnce(Flux<T> source) {
        return new Flux<>() {
            @Override
            public void subscribe(CoreSubscriber<? super T> actual) {
                source.subscribe(
                        new CoreSubscriber<T>() {
                            private final AtomicBoolean stopped = new AtomicBoolean();

                            @Override
                            public Context currentContext() {
                                return actual.currentContext();
                            }

                            @Override
                            public void onSubscribe(Subscription subscription) {
                                actual.onSubscribe(
                                        new Subscription() {
                                            @Override
                                            public void request(long amount) {
                                                if (!stopped.get()) subscription.request(amount);
                                            }

                                            @Override
                                            public void cancel() {
                                                if (stopped.compareAndSet(false, true))
                                                    subscription.cancel();
                                            }
                                        });
                            }

                            @Override
                            public void onNext(T value) {
                                if (!stopped.get()) actual.onNext(value);
                            }

                            @Override
                            public void onError(Throwable error) {
                                if (stopped.compareAndSet(false, true)) actual.onError(error);
                            }

                            @Override
                            public void onComplete() {
                                if (stopped.compareAndSet(false, true)) actual.onComplete();
                            }
                        });
            }
        };
    }

    /** Restore a transport worker's raw bindings without interpreting its unrelated principal. */
    static <T> Flux<T> wrapBindings(Flux<T> source, StreamRequestContext context) {
        return wrap(source, context, null, false);
    }

    /**
     * Explicit outer stream boundary. The caller reserves capacity before accepting resources;
     * nested context wrappers retain their synchronous cancellation semantics. Late source signals
     * are suppressed as soon as cancel wins, even while the physical callback waits in the queue.
     */
    public static <T> Flux<T> wrapAsyncCancellation(
            Flux<T> source,
            StreamRequestContext context,
            BoundedCleanupHandoff.Lease cancellation) {
        return wrap(source, context, java.util.Objects.requireNonNull(cancellation), true);
    }

    private static <T> Flux<T> wrap(
            Flux<T> source,
            StreamRequestContext context,
            BoundedCleanupHandoff.Lease cancellation,
            boolean captureIdentity) {
        var task = TaskDeadlineScope.capture();
        return new Flux<>() {
            @Override
            public void subscribe(CoreSubscriber<? super T> actual) {
                com.aiassistant.execution.ChatTaskLease.ResourceTicket physical = null;
                ContextSubscriber<T> subscriber = null;
                try {
                    physical =
                            cancellation != null && task.chatLease() != null
                                    ? task.chatLease().resource()
                                    : null;
                    if (physical != null) physical.bindCancellation(() -> {});
                    subscriber =
                            new ContextSubscriber<T>(
                                    actual, context, task, cancellation, captureIdentity, physical);
                    var subscribing = subscriber;
                    subscribing.upstream(() -> source.subscribe(subscribing));
                } catch (RuntimeException | Error failure) {
                    if (subscriber != null) subscriber.subscriptionFailed();
                    else {
                        if (cancellation != null) cancellation.close();
                        if (physical != null) physical.physicalExit();
                    }
                    throw failure;
                }
            }
        };
    }

    private static final class ContextSubscriber<T> implements CoreSubscriber<T>, Subscription {
        private final CoreSubscriber<? super T> actual;
        private final StreamRequestContext context;
        private final TaskDeadlineScope task;
        private final BoundedCleanupHandoff.Lease cancellation;
        private final boolean captureIdentity;
        private final com.aiassistant.execution.ChatTaskLease.ResourceTicket physical;
        private final AtomicBoolean terminated = new AtomicBoolean();
        // Request-local and strictly scoped; no scheduler/global hooks or inherited state.
        private final ThreadLocal<SignalContext> downstream = new ThreadLocal<>();
        private volatile Subscription subscription;

        private ContextSubscriber(
                CoreSubscriber<? super T> actual,
                StreamRequestContext context,
                TaskDeadlineScope task,
                BoundedCleanupHandoff.Lease cancellation,
                boolean captureIdentity,
                com.aiassistant.execution.ChatTaskLease.ResourceTicket physical) {
            this.actual = actual;
            this.context = context;
            this.task = task;
            this.cancellation = cancellation;
            this.captureIdentity = captureIdentity;
            this.physical = physical;
        }

        private void upstream(Runnable callback) {
            var previous = downstream.get();
            downstream.set(
                    new SignalContext(
                            captureIdentity
                                    ? StreamRequestContext.capture()
                                    : StreamRequestContext.captureBindings(),
                            TaskDeadlineScope.capture()));
            try (var ignored = context.attach();
                    var taskBinding = task.install()) {
                callback.run();
            } finally {
                if (previous == null) downstream.remove();
                else downstream.set(previous);
            }
        }

        private void downstream(Runnable callback) {
            var baseline = downstream.get();
            if (baseline == null) {
                callback.run();
            } else {
                try (var ignored = baseline.request().attach();
                        var taskBinding = baseline.task().install()) {
                    callback.run();
                }
            }
        }

        private record SignalContext(StreamRequestContext request, TaskDeadlineScope task) {}

        @Override
        public Context currentContext() {
            return actual.currentContext();
        }

        @Override
        public void onSubscribe(Subscription subscription) {
            this.subscription = subscription;
            downstream(() -> actual.onSubscribe(this));
        }

        @Override
        public void onNext(T value) {
            if (cancellation != null && terminated.get()) {
                return;
            }
            downstream(() -> actual.onNext(value));
        }

        @Override
        public void onError(Throwable error) {
            if (cancellation != null) {
                if (!terminated.compareAndSet(false, true)) {
                    return;
                }
                cancellation.close();
            }
            try {
                downstream(() -> actual.onError(error));
            } finally {
                if (physical != null) physical.physicalExit();
            }
        }

        @Override
        public void onComplete() {
            if (cancellation != null) {
                if (!terminated.compareAndSet(false, true)) {
                    return;
                }
                cancellation.close();
            }
            try {
                downstream(actual::onComplete);
            } finally {
                if (physical != null) physical.physicalExit();
            }
        }

        @Override
        public void request(long amount) {
            if (cancellation != null && terminated.get()) {
                return;
            }
            upstream(() -> subscription.request(amount));
        }

        @Override
        public void cancel() {
            if (cancellation == null) {
                upstream(subscription::cancel);
            } else if (terminated.compareAndSet(false, true)) {
                if (physical == null) cancellation.submit(() -> upstream(subscription::cancel));
                else
                    cancellation.submit(
                            () -> upstream(subscription::cancel), physical::physicalExit);
            }
        }

        private void subscriptionFailed() {
            if (cancellation == null) return;
            if (subscription != null) {
                cancel();
            } else if (terminated.compareAndSet(false, true)) {
                // No subscription was handed off. A conforming publisher cannot create more work
                // after throwing from subscribe; the synchronous frame is the only owned work.
                cancellation.close();
                if (physical != null) physical.physicalExit();
            }
        }
    }
}
