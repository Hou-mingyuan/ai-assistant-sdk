package com.aiassistant.execution;

import com.aiassistant.service.llm.BoundedCleanupHandoff;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscription;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.publisher.Mono;
import reactor.core.publisher.MonoSink;
import reactor.util.context.Context;

/**
 * One admitted chat from preparation through its final result. Logical termination and physical
 * ownership are separate: cancelled workers, host callbacks and cancellation decorators retain
 * their admission until they actually return. A Publisher hiding background work needs explicit
 * resource tickets; a reactive CANCEL signal is never accepted as that work's physical exit.
 */
public final class ChatTaskLease {
    static final int MAX_RESOURCES_PER_LEASE = 8;
    private static final ThreadLocal<ChatTaskLease> CURRENT = new ThreadLocal<>();
    private static final ThreadLocal<TaskExecutionControl.Scope> SCOPES = new ThreadLocal<>();
    private final TaskExecutionRunner runner;
    private final TaskExecutionControl control;
    private final Instant anchor;
    private final AtomicReference<Throwable> ordinaryFailure = new AtomicReference<>();
    private final AtomicBoolean bodyBound = new AtomicBoolean();
    private final Set<Consumer<Throwable>> listeners = new LinkedHashSet<>();
    private final Set<Ticket> resources = new LinkedHashSet<>();
    private final Cleanup controlCleanup;
    private final Cleanup bodyCleanup;
    private final Cleanup notification;
    private ScheduledFuture<?> deadline;
    private Stage<?> active;
    private Stage<?> successor;
    private Body<?> body;
    private int references;
    private int resourceReservations;
    private boolean terminal;
    private boolean released;

    ChatTaskLease(
            TaskExecutionRunner runner,
            TaskExecutionControl control,
            Instant anchor,
            BoundedCleanupHandoff.Lease controlCleanup,
            BoundedCleanupHandoff.Lease bodyCleanup,
            BoundedCleanupHandoff.Lease notification) {
        this.runner = runner;
        this.control = control;
        this.anchor = anchor;
        this.controlCleanup = new Cleanup(controlCleanup);
        this.bodyCleanup = new Cleanup(bodyCleanup);
        this.notification = new Cleanup(notification);
    }

    void start() {
        control.dispatchCancellationWith(controlCleanup::submit);
        control.observeTerminal(this::terminalSelected);
        var scheduled = runner.chatDeadline(control);
        synchronized (this) {
            deadline = scheduled;
            if (terminal) scheduled.cancel(false);
        }
    }

    void abandonAdmission() {
        control.cancel();
        terminalSelected();
        controlCleanup.closeUnused();
    }

    public static ChatTaskLease current() {
        return CURRENT.get();
    }

    /** Clear only the lease binding; callers independently restore any control binding. */
    public static TaskExecutionControl.Scope suspend() {
        return bind(null);
    }

    private static TaskExecutionControl.Scope bind(ChatTaskLease value) {
        Thread owner = Thread.currentThread();
        var previous = CURRENT.get();
        var previousScope = SCOPES.get();
        var scope =
                new TaskExecutionControl.Scope() {
                    private boolean closed;

                    @Override
                    public void close() {
                        if (Thread.currentThread() != owner)
                            throw new IllegalStateException(
                                    "Chat scope belongs to its installing thread");
                        if (closed) return;
                        if (SCOPES.get() != this)
                            throw new IllegalStateException(
                                    "Chat scopes must close in reverse order");
                        closed = true;
                        if (previous == null) CURRENT.remove();
                        else CURRENT.set(previous);
                        if (previousScope == null) SCOPES.remove();
                        else SCOPES.set(previousScope);
                    }
                };
        if (value == null) CURRENT.remove();
        else CURRENT.set(value);
        SCOPES.set(scope);
        return scope;
    }

    public TaskExecutionControl control() {
        return control;
    }

    public Instant admissionAnchor() {
        return anchor;
    }

    public TaskExecutionControl.Scope install() {
        var leaseScope = bind(this);
        var controlScope = control.install();
        return () -> {
            controlScope.close();
            leaseScope.close();
        };
    }

    public void check() {
        var cancelled = control.cancellationFailure();
        if (cancelled != null) throw cancelled;
        var failure = ordinaryFailure.get();
        if (failure != null) throw propagate(failure);
        control.check();
    }

    public <T> T call(Callable<T> work) {
        Objects.requireNonNull(work, "work");
        if (runner.ownsChatWorker(this)) return callback(() -> invoke(work));
        if (reactor.core.scheduler.Schedulers.isInNonBlockingThread()) {
            throw new IllegalStateException("Use chat submit on a nonblocking thread");
        }
        var future = submit(work).toFuture();
        try {
            return future.get(control.remainingNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException expired) {
            control.expire();
            throw propagate(selectedFailure(expired));
        } catch (InterruptedException interrupted) {
            cancel();
            Thread.currentThread().interrupt();
            throw propagate(selectedFailure(interrupted));
        } catch (ExecutionException failed) {
            throw propagate(selectedFailure(failed.getCause()));
        }
    }

    /** One stage subscription, sharing the admission's original timer and bounded worker. */
    public <T> Mono<T> submit(Callable<T> work) {
        Objects.requireNonNull(work, "work");
        var subscribed = new AtomicBoolean();
        return Mono.create(
                sink -> {
                    if (!subscribed.compareAndSet(false, true)) {
                        sink.error(
                                new IllegalStateException(
                                        "Chat stage may only be subscribed once"));
                        return;
                    }
                    sink.onCancel(this::cancel);
                    try {
                        check();
                        if (runner.ownsChatWorker(this)) {
                            T result = callback(() -> invoke(work));
                            sink.success(result);
                        } else enqueue(new Stage<>(work, sink));
                    } catch (Throwable error) {
                        sink.error(fail(error));
                    }
                });
    }

    public <T> T callback(Supplier<T> callback) {
        Objects.requireNonNull(callback, "callback");
        retainActive();
        try (var ignored = install()) {
            check();
            T result = callback.get();
            check();
            return result;
        } catch (RuntimeException | Error error) {
            throw propagate(selectedFailure(error));
        } finally {
            releaseReference();
        }
    }

    public <T> T prepared(T response) {
        control.commit(() -> {});
        return response;
    }

    public <T> T finishValue(T response) {
        check();
        return control.finish(() -> response);
    }

    public Throwable fail(Throwable failure) {
        Objects.requireNonNull(failure, "failure");
        var durable = findCancellation(failure);
        if (durable != null && !control.terminated()) {
            if (durable.reason() == TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED)
                control.expire();
            else control.cancel();
        }
        if (!control.terminated()) {
            ordinaryFailure.compareAndSet(null, failure);
            try {
                control.finish(
                        () -> {
                            throw propagate(failure);
                        });
            } catch (RuntimeException | Error selected) {
                /* The selected error is read below. */
            }
        }
        return selectedFailure(failure);
    }

    public void cancel() {
        control.cancel();
    }

    private Throwable selectedFailure(Throwable fallback) {
        var durable = control.cancellationFailure();
        if (durable != null) return durable;
        var ordinary = ordinaryFailure.get();
        return ordinary == null ? fallback : ordinary;
    }

    private static TaskDeadlineExceededException findCancellation(Throwable failure) {
        var seen =
                java.util.Collections.newSetFromMap(
                        new java.util.IdentityHashMap<Throwable, Boolean>());
        for (int i = 0;
                failure != null && i < 32 && seen.add(failure);
                i++, failure = failure.getCause()) {
            if (failure instanceof TaskDeadlineExceededException durable) return durable;
        }
        return null;
    }

    private void retainActive() {
        check();
        synchronized (this) {
            if (terminal || released)
                throw propagate(
                        selectedFailure(new IllegalStateException("Chat execution has finished")));
            references++;
        }
    }

    private synchronized void retain() {
        references++;
    }

    private void releaseReference() {
        boolean release;
        synchronized (this) {
            if (--references < 0) throw new IllegalStateException("Chat ownership underflow");
            release = terminal && references == 0 && !released;
            if (release) released = true;
        }
        if (release) runner.releaseChat(this);
    }

    private void terminalSelected() {
        Stage<?> running, pending;
        Body<?> currentBody;
        ArrayList<Ticket> tickets;
        ArrayList<Consumer<Throwable>> errors;
        boolean success = control.succeeded();
        synchronized (this) {
            if (terminal) return;
            terminal = true;
            if (deadline != null) deadline.cancel(false);
            running = active;
            pending = successor;
            successor = null;
            currentBody = body;
            tickets = new ArrayList<>(resources);
            errors = new ArrayList<>(listeners);
            listeners.clear();
        }
        if (!success) {
            if (running != null) running.stop();
            if (pending != null) pending.abandon();
            for (var ticket : tickets) ticket.requestCancellation();
            if (currentBody == null) bodyCleanup.closeUnused();
            else currentBody.requestCancellation();
            Throwable selected =
                    selectedFailure(new IllegalStateException("Chat execution failed"));
            notification.submit(
                    () -> {
                        for (var error : errors) {
                            try {
                                error.accept(selected);
                            } catch (RuntimeException | Error ignored) {
                                /* One observer cannot skip the others. */
                            }
                        }
                        if (currentBody != null) currentBody.terminalError(selected);
                    });
        } else {
            bodyCleanup.closeUnused();
            notification.closeUnused();
        }
        if (control.cancellationFailure() == null) controlCleanup.closeUnused();
    }

    private void enqueue(Stage<?> stage) {
        check();
        boolean queue;
        synchronized (this) {
            if (terminal || released)
                throw propagate(
                        selectedFailure(new IllegalStateException("Chat execution has finished")));
            if (active != null && successor != null)
                throw new RejectedExecutionException("Chat already has a pending worker stage");
            references++;
            listeners.add(stage.error);
            queue = active == null;
            if (queue) active = stage;
            else successor = stage;
        }
        if (queue) {
            try {
                runner.enqueueChat(stage);
            } catch (RuntimeException | Error rejected) {
                fail(rejected);
                stage.abandon();
                throw rejected;
            }
        }
    }

    private Stage<?> retired(Stage<?> stage) {
        Stage<?> next;
        synchronized (this) {
            listeners.remove(stage.error);
            next = active == stage ? successor : null;
            if (active == stage) {
                active = next;
                successor = null;
            }
        }
        releaseReference();
        return next;
    }

    private final class Stage<T> implements TaskExecutionRunner.PhysicalTask {
        private final Callable<T> work;
        private final MonoSink<T> sink;
        private final AtomicBoolean emitted = new AtomicBoolean();
        private final AtomicBoolean retired = new AtomicBoolean();
        private final Consumer<Throwable> error;
        private Thread worker;
        private boolean stopped;

        private Stage(Callable<T> work, MonoSink<T> sink) {
            this.work = work;
            this.sink = sink;
            error =
                    failure -> {
                        if (emitted.compareAndSet(false, true)) sink.error(failure);
                    };
        }

        @Override
        public void run() {
            try {
                runStage();
            } catch (RuntimeException | Error observerFailure) {
                fail(observerFailure);
            }
        }

        /** Called by the owning executor only after this Runnable has actually returned. */
        @Override
        public void afterPhysicalExit() {
            Stage<?> next = retire();
            if (next == null) return;
            try {
                runner.enqueueChat(next);
            } catch (RuntimeException | Error rejected) {
                fail(rejected);
                next.abandon();
            }
        }

        private void runStage() {
            synchronized (this) {
                if (stopped || retired.get()) return;
                worker = Thread.currentThread();
            }
            try (var ownership = runner.chatWorker(ChatTaskLease.this);
                    var ignored = install()) {
                check();
                T value = work.call();
                check();
                if (emitted.compareAndSet(false, true)) sink.success(value);
            } catch (Throwable failure) {
                var selected = fail(failure);
                error.accept(selected);
            } finally {
                synchronized (this) {
                    worker = null;
                }
                // Interrupts belong to this tracked stage, never the next lease on this worker.
                Thread.interrupted();
            }
        }

        private Stage<?> retire() {
            return retired.compareAndSet(false, true) ? retired(this) : null;
        }

        private void abandon() {
            retire();
        }

        private void stop() {
            boolean removed = false;
            synchronized (this) {
                stopped = true;
                if (worker != null) worker.interrupt();
                else removed = runner.removeChat(this);
            }
            if (removed) abandon();
        }
    }

    /** Reservations themselves retain ownership; submission retains it until physical exit. */
    private final class Cleanup {
        private final BoundedCleanupHandoff.Lease reservation;
        private final AtomicBoolean claimed = new AtomicBoolean();

        private Cleanup(BoundedCleanupHandoff.Lease reservation) {
            this.reservation = reservation;
            retain();
        }

        private void submit(Runnable action) {
            if (claimed.compareAndSet(false, true))
                reservation.submit(action, ChatTaskLease.this::releaseReference);
        }

        private void closeUnused() {
            if (claimed.compareAndSet(false, true)) {
                reservation.close();
                releaseReference();
            }
        }
    }

    public interface ResourceTicket {
        void bindCancellation(Runnable cancellation);

        void physicalExit();
    }

    public ResourceTicket resource() {
        retainActive();
        synchronized (this) {
            if (resourceReservations == MAX_RESOURCES_PER_LEASE) {
                releaseReference();
                throw new RejectedExecutionException("Chat resource capacity exhausted");
            }
            resourceReservations++;
        }
        BoundedCleanupHandoff.Lease reservation;
        try {
            reservation = runner.reserveChatResource();
        } catch (RuntimeException | Error failure) {
            synchronized (this) {
                resourceReservations--;
            }
            releaseReference();
            throw failure;
        }
        var ticket = new Ticket(new Cleanup(reservation));
        synchronized (this) {
            resources.add(ticket);
        }
        try {
            ticket.registration = control.register(ticket::requestCancellation);
            check();
            return ticket;
        } catch (RuntimeException | Error failure) {
            ticket.physicalExit();
            throw failure;
        }
    }

    private final class Ticket implements ResourceTicket {
        private final Cleanup cleanup;
        private TaskExecutionControl.Registration registration;
        private Runnable cancellation;
        private boolean requested, exited, bound;

        private Ticket(Cleanup cleanup) {
            this.cleanup = cleanup;
        }

        @Override
        public void bindCancellation(Runnable action) {
            Objects.requireNonNull(action, "cancellation");
            boolean submit;
            synchronized (this) {
                if (bound) throw new IllegalStateException("Resource cancellation already bound");
                bound = true;
                cancellation = action;
                submit = requested && !exited;
            }
            if (submit)
                cleanup.submit(
                        () -> {
                            try (var ignored = install()) {
                                action.run();
                            }
                        });
        }

        private void requestCancellation() {
            Runnable action;
            synchronized (this) {
                requested = true;
                action = exited ? null : cancellation;
            }
            if (action != null)
                cleanup.submit(
                        () -> {
                            try (var ignored = install()) {
                                action.run();
                            }
                        });
        }

        @Override
        public void physicalExit() {
            synchronized (this) {
                if (exited) return;
                exited = true;
            }
            if (registration != null) registration.close();
            synchronized (ChatTaskLease.this) {
                resources.remove(this);
                resourceReservations--;
            }
            cleanup.closeUnused();
            releaseReference();
        }
    }

    /**
     * The success frame is already built. Final acceptance ends the business budget; the single
     * accepted frame then waits for downstream demand without restarting that budget or running
     * further business work. Its delivery/cancellation retains physical ownership. Typed failures
     * remain errors for the existing controller protocol mapping outside this boundary.
     */
    public <T> Flux<T> singleBody(
            Supplier<? extends Publisher<T>> business, Optional<T> successFrame) {
        return singleBody(business, successFrame, () -> {}, Optional::empty);
    }

    /**
     * Binds terminal metadata to a normally completed body. The pre-accept callback runs only after
     * the business publisher completes and before the lease accepts success. The optional extra
     * frame is evaluated only after that acceptance and is emitted before the ordinary success
     * frame. Metadata failures cannot replace an already accepted business result.
     */
    public <T> Flux<T> singleBody(
            Supplier<? extends Publisher<T>> business,
            Optional<T> successFrame,
            Runnable beforeAccept,
            Supplier<Optional<T>> acceptedFrame) {
        Objects.requireNonNull(business, "business");
        Objects.requireNonNull(successFrame, "successFrame");
        Objects.requireNonNull(beforeAccept, "beforeAccept");
        Objects.requireNonNull(acceptedFrame, "acceptedFrame");
        if (!bodyBound.compareAndSet(false, true))
            throw new IllegalStateException("Chat body already bound");
        var subscribed = new AtomicBoolean();
        return Flux.create(
                sink -> {
                    if (!subscribed.compareAndSet(false, true)) {
                        sink.error(
                                new IllegalStateException("Chat body may only be subscribed once"));
                        return;
                    }
                    Body<T> subscriber;
                    try {
                        retainActive();
                        subscriber = new Body<>(sink, successFrame, beforeAccept, acceptedFrame);
                        synchronized (this) {
                            body = subscriber;
                        }
                        sink.onRequest(subscriber::request);
                        sink.onCancel(subscriber::downstreamCancelled);
                        submit(() -> Objects.requireNonNull(business.get(), "business publisher"))
                                .subscribe(subscriber::subscribe, subscriber::factoryFailed);
                    } catch (Throwable failure) {
                        sink.error(selectedFailure(failure));
                    }
                },
                FluxSink.OverflowStrategy.ERROR);
    }

    private final class Body<T> implements CoreSubscriber<T> {
        private final FluxSink<T> sink;
        private final Optional<T> successFrame;
        private final Runnable beforeAccept;
        private final Supplier<Optional<T>> acceptedFrameSupplier;
        private final Object emissions = new Object();
        private final AtomicBoolean referenceClosed = new AtomicBoolean();
        private final AtomicBoolean ended = new AtomicBoolean();
        private Subscription upstream;
        private long requested;
        private boolean cancellationRequested;
        private boolean sourceTerminated;
        private boolean accepted;
        private int acceptedFramesEmitted;
        private Optional<T> acceptedFrame = Optional.empty();

        private Body(
                FluxSink<T> sink,
                Optional<T> successFrame,
                Runnable beforeAccept,
                Supplier<Optional<T>> acceptedFrameSupplier) {
            this.sink = sink;
            this.successFrame = successFrame;
            this.beforeAccept = beforeAccept;
            this.acceptedFrameSupplier = acceptedFrameSupplier;
        }

        @Override
        public Context currentContext() {
            return Context.of(sink.contextView());
        }

        private void subscribe(Publisher<T> publisher) {
            try (var ignored = install()) {
                if (!control.terminated()) Flux.from(publisher).subscribe(this);
                else
                    factoryFailed(
                            selectedFailure(
                                    new IllegalStateException("Chat ended before subscription")));
            } catch (Throwable failure) {
                factoryFailed(failure);
            }
        }

        @Override
        public void onSubscribe(Subscription value) {
            long demand;
            synchronized (this) {
                if (upstream != null)
                    throw new IllegalStateException("Multiple upstream subscriptions");
                upstream = value;
                demand = requested;
            }
            if (control.terminated() || cancellationRequested) requestCancellation();
            else if (demand > 0) requestUpstream(value, demand);
        }

        private void request(long amount) {
            Subscription source;
            boolean completed;
            synchronized (this) {
                if (amount <= 0 || ended.get() || cancellationRequested) return;
                long sum = requested + amount;
                requested = sum < 0 ? Long.MAX_VALUE : sum;
                source = upstream;
                completed = sourceTerminated;
            }
            if (completed) drainAccepted();
            else if (source != null && !control.terminated()) requestUpstream(source, amount);
        }

        private void requestUpstream(Subscription source, long amount) {
            boolean retained = false;
            try {
                retainActive();
                retained = true;
                try (var ignored = install()) {
                    check();
                    source.request(amount);
                    // A synchronous request may deliver the final business signal. Its already
                    // accepted immutable DONE must not become an "already finished" failure.
                    if (!control.succeeded()) check();
                }
            } catch (Throwable failure) {
                terminalError(fail(failure));
            } finally {
                if (retained) releaseReference();
            }
        }

        @Override
        public void onNext(T value) {
            synchronized (emissions) {
                if (ended.get() || sink.isCancelled() || control.terminated()) return;
                try {
                    synchronized (this) {
                        if (sourceTerminated || cancellationRequested) return;
                        if (requested == 0)
                            throw new IllegalStateException("Chat source emitted without demand");
                        if (requested != Long.MAX_VALUE) requested--;
                    }
                    callback(
                            () -> {
                                sink.next(value);
                                return null;
                            });
                } catch (Throwable failure) {
                    terminalError(fail(failure));
                }
            }
        }

        @Override
        public void onComplete() {
            synchronized (emissions) {
                if (ended.get() || !retainBodyCallback()) return;
                try (var ignored = install()) {
                    synchronized (this) {
                        if (sourceTerminated) return;
                        sourceTerminated = true;
                    }
                    beforeAccept.run();
                    finishValue(Boolean.TRUE);
                    Optional<T> extra;
                    try {
                        extra =
                                Objects.requireNonNull(
                                        acceptedFrameSupplier.get(), "accepted frame");
                    } catch (RuntimeException optionalMetadataFailure) {
                        extra = Optional.empty();
                    }
                    synchronized (this) {
                        acceptedFrame = extra;
                        accepted = true;
                    }
                    drainAccepted();
                } catch (Throwable failure) {
                    terminalError(fail(failure));
                } finally {
                    releaseReference();
                }
            }
        }

        @Override
        public void onError(Throwable error) {
            if (!retainBodyCallback()) return;
            try {
                synchronized (this) {
                    if (sourceTerminated || ended.get()) return;
                    sourceTerminated = true;
                }
                terminalError(fail(error));
            } finally {
                releaseReference();
            }
        }

        private void drainAccepted() {
            synchronized (emissions) {
                while (true) {
                    T frame = null;
                    boolean complete = false;
                    synchronized (this) {
                        if (!accepted || ended.get() || cancellationRequested) return;
                        int frameCount =
                                (acceptedFrame.isPresent() ? 1 : 0)
                                        + (successFrame.isPresent() ? 1 : 0);
                        if (acceptedFramesEmitted < frameCount) {
                            if (requested == 0 || !retainBodyCallback()) return;
                            if (requested != Long.MAX_VALUE) requested--;
                            frame = acceptedFrameAt(acceptedFramesEmitted++);
                        } else {
                            if (!retainBodyCallback()) return;
                            if (!ended.compareAndSet(false, true)) {
                                releaseReference();
                                return;
                            }
                            complete = true;
                        }
                    }
                    try (var ignored = install()) {
                        if (sink.isCancelled()) return;
                        if (complete) sink.complete();
                        else sink.next(frame);
                    } catch (Throwable failure) {
                        terminalError(fail(failure));
                        return;
                    } finally {
                        if (complete) closeReference();
                        releaseReference();
                    }
                    if (complete) return;
                }
            }
        }

        private T acceptedFrameAt(int index) {
            if (acceptedFrame.isPresent()) {
                if (index == 0) return acceptedFrame.orElseThrow();
                return successFrame.orElseThrow();
            }
            return successFrame.orElseThrow();
        }

        private void terminalError(Throwable error) {
            synchronized (emissions) {
                if (!ended.compareAndSet(false, true)) return;
                boolean retained = retainBodyCallback();
                try {
                    if (!sink.isCancelled()) sink.error(error);
                } finally {
                    // A cancelled source is released only by the actual cancel callback below.
                    synchronized (this) {
                        if (!cancellationRequested || sourceTerminated) closeReference();
                    }
                    if (retained) releaseReference();
                }
            }
        }

        private void factoryFailed(Throwable failure) {
            try {
                terminalError(fail(failure));
            } finally {
                bodyCleanup.closeUnused();
                closeReference();
            }
        }

        private void requestCancellation() {
            Subscription source;
            synchronized (this) {
                cancellationRequested = true;
                source = sourceTerminated ? null : upstream;
                if (sourceTerminated) {
                    bodyCleanup.closeUnused();
                    closeReference();
                    return;
                }
            }
            if (source != null)
                bodyCleanup.submit(
                        () -> {
                            try (var ignored = install()) {
                                source.cancel();
                            } finally {
                                closeReference();
                            }
                        });
        }

        private void downstreamCancelled() {
            ended.set(true);
            cancel();
            requestCancellation();
        }

        private synchronized boolean retainBodyCallback() {
            if (referenceClosed.get()) return false;
            retain();
            return true;
        }

        private void closeReference() {
            synchronized (this) {
                if (!referenceClosed.compareAndSet(false, true)) return;
            }
            releaseReference();
        }
    }

    private static <T> T invoke(Callable<T> operation) {
        try {
            return operation.call();
        } catch (Throwable failure) {
            throw propagate(failure);
        }
    }

    private static RuntimeException propagate(Throwable failure) {
        if (failure instanceof RuntimeException runtime) return runtime;
        if (failure instanceof Error error) throw error;
        return new IllegalStateException("Chat execution failed", failure);
    }
}
