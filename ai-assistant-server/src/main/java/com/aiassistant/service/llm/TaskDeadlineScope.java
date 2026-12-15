package com.aiassistant.service.llm;

import com.aiassistant.execution.ChatTaskLease;
import com.aiassistant.execution.TaskDeadlineExceededException;
import com.aiassistant.execution.TaskExecutionControl;
import java.time.Duration;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/** Explicitly captured task boundary for transport workers; never starts a new budget. */
public final class TaskDeadlineScope {
    private final TaskExecutionControl control;
    private final ChatTaskLease lease;

    private TaskDeadlineScope(TaskExecutionControl control) {
        this.control = control;
        var currentLease = ChatTaskLease.current();
        lease = currentLease != null && currentLease.control() == control ? currentLease : null;
    }

    public static TaskDeadlineScope capture() {
        return new TaskDeadlineScope(TaskExecutionControl.current());
    }

    public void check() {
        if (lease != null) lease.check();
        else if (control != null) control.check();
    }

    public boolean controlled() {
        return control != null;
    }

    public ChatTaskLease chatLease() {
        return lease;
    }

    public Duration remaining(Duration localCap) {
        return control == null ? localCap : control.remaining(localCap);
    }

    public TaskExecutionControl.Scope install() {
        if (lease != null) return lease.install();
        var previousLease = ChatTaskLease.suspend();
        TaskExecutionControl.Scope task;
        try {
            task = control == null ? TaskExecutionControl.suspend() : control.install();
        } catch (RuntimeException | Error failure) {
            previousLease.close();
            throw failure;
        }
        return () -> {
            try {
                task.close();
            } finally {
                previousLease.close();
            }
        };
    }

    public TaskExecutionControl.Registration register(Runnable cancellation) {
        return control == null ? () -> {} : control.register(cancellation);
    }

    /** A durable task reason wins over provider wrapping, key rotation and retry decisions. */
    public void checkFailure(Throwable failure) {
        check();
        var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        for (int depth = 0; failure != null && depth < 32 && seen.add(failure); depth++) {
            if (failure instanceof TaskDeadlineExceededException terminal) throw terminal;
            failure = failure.getCause();
        }
    }

    public <T> T callback(Supplier<T> action) {
        if (lease != null) return lease.callback(action);
        check();
        try (var ignored = install()) {
            try {
                T result = action.get();
                check();
                return result;
            } catch (RuntimeException failure) {
                checkFailure(failure);
                throw failure;
            }
        }
    }

    /** Schedule a blocking stage on the admitted chat worker, preserving its physical owner. */
    public <T> Mono<T> submit(java.util.concurrent.Callable<T> action) {
        java.util.concurrent.Callable<T> bound =
                () -> {
                    check();
                    try (var ignored = install()) {
                        try {
                            T result = action.call();
                            check();
                            return result;
                        } catch (Exception failure) {
                            checkFailure(failure);
                            throw failure;
                        }
                    }
                };
        return lease != null
                ? lease.submit(bound)
                : Mono.fromCallable(bound)
                        .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
    }

    /** Complete the companion to cancel upstream, then restore the durable task error below. */
    public <T> Flux<T> guard(Flux<T> source) {
        if (control == null) return source;
        return Flux.defer(
                () -> {
                    check();
                    Sinks.Empty<Void> cancelled = Sinks.empty();
                    var registration = control.register(() -> cancelled.tryEmitEmpty());
                    try {
                        Mono<Void> deadline =
                                Mono.delay(remaining(Duration.ofNanos(Long.MAX_VALUE)))
                                        .doOnNext(ignored -> control.expire())
                                        .then();
                        return source.takeUntilOther(cancelled.asMono().or(deadline))
                                .doOnNext(ignored -> check())
                                .doOnComplete(this::check)
                                .onErrorMap(
                                        failure -> {
                                            checkFailure(failure);
                                            return failure;
                                        })
                                .doFinally(ignored -> registration.close());
                    } catch (RuntimeException failure) {
                        registration.close();
                        throw failure;
                    }
                });
    }

    public <T> Mono<T> guard(Mono<T> source) {
        return control == null ? source : guard(source.flux()).singleOrEmpty();
    }

    /** Cancellation wakes backoff without interrupting a worker that may already be reused. */
    public void pause(Duration duration) {
        check();
        if (control == null) {
            try {
                TimeUnit.NANOSECONDS.sleep(duration.toNanos());
                return;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("LLM retry interrupted", interrupted);
            }
        }
        CompletableFuture<Void> stopped = new CompletableFuture<>();
        try (var registration = register(() -> stopped.complete(null))) {
            try {
                stopped.get(remaining(duration).toNanos(), TimeUnit.NANOSECONDS);
            } catch (TimeoutException elapsed) {
                // The shorter local backoff or the original task deadline elapsed.
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                check();
                throw new IllegalStateException("LLM retry interrupted", interrupted);
            } catch (ExecutionException impossible) {
                throw new IllegalStateException("LLM retry failed", impossible);
            }
            check();
        }
    }
}
