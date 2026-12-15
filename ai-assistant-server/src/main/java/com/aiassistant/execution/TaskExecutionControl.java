package com.aiassistant.execution;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** One admission's monotonic deadline, durable cancellation and short publication gate. */
public final class TaskExecutionControl {
    private static final ThreadLocal<TaskExecutionControl> CURRENT = new ThreadLocal<>();
    private static final ThreadLocal<Scope> SCOPES = new ThreadLocal<>();
    private static final Object SUCCESS = new Object();
    private static final Object FAILURE = new Object();
    private final long admissionOrder;
    private final ReentrantLock gate = new ReentrantLock();
    private final LongSupplier ticker;
    private final long startedNanos;
    private final long timeoutNanos;
    private final LinkedHashSet<ResourceRegistration> registrations = new LinkedHashSet<>();
    private final List<Runnable> pendingCancellation = new ArrayList<>();
    private final List<Runnable> pendingResourceCancellation = new ArrayList<>();
    private Consumer<Runnable> cancellationDispatcher = Runnable::run;
    private boolean dispatcherInstalled;
    private boolean cancellationDispatchPending;
    private final AtomicReference<Object> terminalSignal = new AtomicReference<>();
    private final AtomicReference<Runnable> terminalObserver = new AtomicReference<>();
    private final java.util.concurrent.atomic.AtomicBoolean terminalObserved =
            new java.util.concurrent.atomic.AtomicBoolean();
    private State state = State.ACTIVE;
    private TaskDeadlineExceededException terminal;

    private enum State {
        ACTIVE,
        SUCCEEDED,
        FAILED,
        CANCELLED
    }

    private TaskExecutionControl(Duration timeout, LongSupplier ticker) {
        Objects.requireNonNull(timeout, "timeout");
        this.ticker = Objects.requireNonNull(ticker, "ticker");
        try {
            timeoutNanos = timeout.toNanos();
        } catch (ArithmeticException invalid) {
            throw new IllegalArgumentException("Task timeout is too large", invalid);
        }
        if (timeoutNanos <= 0 || timeout.compareTo(Duration.ofMinutes(10)) > 0) {
            throw new IllegalArgumentException(
                    "Task timeout must be positive and at most 10 minutes");
        }
        startedNanos = ticker.getAsLong();
        admissionOrder = TaskAdmissionOrder.admission();
    }

    public static TaskExecutionControl start(Duration timeout) {
        return new TaskExecutionControl(timeout, System::nanoTime);
    }

    static TaskExecutionControl start(Duration timeout, LongSupplier ticker) {
        return new TaskExecutionControl(timeout, ticker);
    }

    public static TaskExecutionControl current() {
        return CURRENT.get();
    }

    public long admissionOrder() {
        return admissionOrder;
    }

    void dispatchCancellationWith(Consumer<Runnable> dispatcher) {
        gate.lock();
        try {
            checkLocked();
            if (dispatcherInstalled) {
                throw new IllegalStateException("Task execution already has a cancellation owner");
            }
            cancellationDispatcher = Objects.requireNonNull(dispatcher);
            dispatcherInstalled = true;
        } finally {
            unlockAndCancel();
        }
    }

    /** Release an unused reservation only after a normal terminal result has won. */
    void releaseCancellationReservation(Runnable releaseUnused) {
        // A failed admission may leave this control active. Terminate it so there is exactly one
        // dispatch, even for an empty batch. A cancelled control retains its reservation until a
        // blocked gate owner exits and hands that batch off; the caller never waits for that gate.
        if (terminalSignal.get() == null) {
            cancel();
        }
        if (!(terminalSignal.get() instanceof TaskDeadlineExceededException)) {
            releaseUnused.run();
        }
    }

    /** Attach explicitly on a worker; closing restores its prior binding without cancelling. */
    public Scope install() {
        return bind(this);
    }

    /** Temporarily clear this SDK binding without cancelling the suspended task. */
    public static Scope suspend() {
        return bind(null);
    }

    private static Scope bind(TaskExecutionControl value) {
        var owner = Thread.currentThread();
        var previous = CURRENT.get();
        var previousScope = SCOPES.get();
        Scope scope =
                new Scope() {
                    private boolean closed;

                    @Override
                    public void close() {
                        if (owner != Thread.currentThread()) {
                            throw new IllegalStateException(
                                    "Task scope must close on its installing thread");
                        }
                        if (closed) {
                            return;
                        }
                        if (SCOPES.get() != this) {
                            throw new IllegalStateException(
                                    "Task scopes must close in reverse order");
                        }
                        closed = true;
                        if (previous == null) {
                            CURRENT.remove();
                        } else {
                            CURRENT.set(previous);
                        }
                        if (previousScope == null) {
                            SCOPES.remove();
                        } else {
                            SCOPES.set(previousScope);
                        }
                    }
                };
        if (value == null) CURRENT.remove();
        else CURRENT.set(value);
        SCOPES.set(scope);
        return scope;
    }

    boolean succeeded() {
        return terminalSignal.get() == SUCCESS;
    }

    boolean terminated() {
        return terminalSignal.get() != null;
    }

    TaskDeadlineExceededException cancellationFailure() {
        return terminalSignal.get() instanceof TaskDeadlineExceededException failure
                ? failure
                : null;
    }

    /** SDK-owned short bookkeeping only, never a subscriber or host callback. */
    void observeTerminal(Runnable observer) {
        if (!terminalObserver.compareAndSet(null, Objects.requireNonNull(observer))) {
            throw new IllegalStateException("Task already has a terminal observer");
        }
        notifyTerminal();
    }

    private void notifyTerminal() {
        var observer = terminalObserver.get();
        if (terminalSignal.get() != null
                && observer != null
                && terminalObserved.compareAndSet(false, true)) {
            observer.run();
        }
    }

    public void check() {
        remainingNanos();
    }

    public long remainingNanos() {
        throwIfSignalled();
        long remaining = remainingLocked();
        if (remaining <= 0) {
            expire();
        }
        // Budget reads cannot queue behind a host-owned monitor inside a publication. In
        // particular the caller must reach its timed Future.get even if the worker got there
        // first. Publication and final acceptance retain their checked gate below.
        throwIfSignalled();
        return remaining;
    }

    public Duration remaining(Duration localCap) {
        Objects.requireNonNull(localCap, "localCap");
        if (localCap.isZero() || localCap.isNegative()) {
            throw new IllegalArgumentException("Local timeout cap must be positive");
        }
        Duration remaining = Duration.ofNanos(remainingNanos());
        return remaining.compareTo(localCap) <= 0 ? remaining : localCap;
    }

    /**
     * Register a bounded, idempotent cancellation action. A late registration is cancelled before
     * the original terminal exception is thrown. Closing disarms an action not yet claimed; an
     * action already claimed by cancellation may be running, so resource owners retain their own
     * close/cancel serialization (for example a JDBC statement registration).
     */
    public Registration register(Runnable cancellation) {
        var registration = new ResourceRegistration(Objects.requireNonNull(cancellation));
        gate.lock();
        try {
            expireIfDueLocked();
            if (terminal != null) {
                pendingCancellation.add(registration::invoke);
                throw terminal;
            }
            requireActiveLocked();
            registrations.add(registration);
            return registration;
        } finally {
            unlockAndCancel();
        }
    }

    /** The action is trusted, short publication only; it must never perform I/O or wait. */
    public void commit(Runnable publication) {
        Objects.requireNonNull(publication, "publication");
        gate.lock();
        try {
            checkLocked();
            publication.run();
        } finally {
            unlockAndCancel();
        }
    }

    /** Accept exactly one final result. Normal success/failure never invokes cancel callbacks. */
    public <T> T finish(Supplier<T> result) {
        Objects.requireNonNull(result, "result");
        gate.lock();
        try {
            checkLocked();
            try {
                T value = result.get();
                checkLocked();
                if (!terminalSignal.compareAndSet(null, SUCCESS)) {
                    throwIfSignalled();
                }
                state = State.SUCCEEDED;
                disarmLocked();
                return value;
            } catch (RuntimeException | Error failure) {
                expireIfDueLocked();
                if (!terminalSignal.compareAndSet(null, FAILURE)) {
                    throwIfSignalled();
                }
                state = State.FAILED;
                disarmLocked();
                throw failure;
            }
        } finally {
            unlockAndCancel();
        }
    }

    public void expire() {
        terminate(TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED);
    }

    public void cancel() {
        terminate(TaskDeadlineExceededException.Reason.CLIENT_CANCELLED);
    }

    private void terminate(TaskDeadlineExceededException.Reason reason) {
        var failure =
                new TaskDeadlineExceededException(
                        remainingLocked() <= 0
                                ? TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED
                                : reason);
        if (!terminalSignal.compareAndSet(null, failure)) {
            return;
        }
        notifyTerminal();
        // Logical cancellation must not wait for a publication blocked on a host-owned monitor.
        // Its owner rechecks after acquiring that monitor; resource cancellation is drained after
        // the outermost gate exits. An already accepted short publication cannot be rolled back.
        if (gate.tryLock()) {
            try {
                applyCancellationLocked();
            } finally {
                unlockAndCancel();
            }
        }
    }

    private void throwIfSignalled() {
        Object signal = terminalSignal.get();
        if (signal instanceof TaskDeadlineExceededException failure) {
            throw failure;
        }
        if (signal != null) {
            throw new IllegalStateException("Task execution has already finished");
        }
    }

    private long remainingLocked() {
        long elapsed = ticker.getAsLong() - startedNanos;
        // nanoTime subtraction remains correct across its signed wrap for bounded intervals.
        return timeoutNanos - Math.max(0, elapsed);
    }

    private long checkLocked() {
        long remaining = remainingLocked();
        if (state == State.ACTIVE && remaining <= 0) {
            terminalSignal.compareAndSet(
                    null,
                    new TaskDeadlineExceededException(
                            TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED));
        }
        applyCancellationLocked();
        if (terminal != null) {
            throw terminal;
        }
        requireActiveLocked();
        return remaining;
    }

    private void requireActiveLocked() {
        if (state != State.ACTIVE) {
            throw new IllegalStateException("Task execution has already finished");
        }
    }

    private void expireIfDueLocked() {
        if (state == State.ACTIVE && remainingLocked() <= 0) {
            terminalSignal.compareAndSet(
                    null,
                    new TaskDeadlineExceededException(
                            TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED));
        }
        applyCancellationLocked();
    }

    private void applyCancellationLocked() {
        if (state != State.ACTIVE
                || !(terminalSignal.get() instanceof TaskDeadlineExceededException failure)) {
            return;
        }
        terminal = failure;
        state = State.CANCELLED;
        cancellationDispatchPending = true;
        for (var registration : registrations) {
            pendingResourceCancellation.add(registration::invoke);
        }
        registrations.clear();
    }

    private void disarmLocked() {
        registrations.forEach(ResourceRegistration::disarm);
        registrations.clear();
    }

    private void unlockAndCancel() {
        if (gate.getHoldCount() == 1) {
            applyCancellationLocked();
        }
        List<Runnable> callbacks = List.of();
        List<Runnable> resources = List.of();
        boolean dispatchResources = false;
        Consumer<Runnable> dispatcher = cancellationDispatcher;
        if (gate.getHoldCount() == 1 && !pendingCancellation.isEmpty()) {
            callbacks = new ArrayList<>(pendingCancellation);
            pendingCancellation.clear();
        }
        if (gate.getHoldCount() == 1 && cancellationDispatchPending) {
            resources = new ArrayList<>(pendingResourceCancellation);
            pendingResourceCancellation.clear();
            cancellationDispatchPending = false;
            dispatchResources = true;
        }
        gate.unlock();
        if (!gate.isHeldByCurrentThread()) notifyTerminal();
        if (dispatchResources) {
            List<Runnable> selected = resources;
            dispatcher.accept(() -> invokeAll(selected));
        }
        invokeAll(callbacks);
    }

    private static void invokeAll(List<Runnable> callbacks) {
        for (var callback : callbacks) {
            try {
                callback.run();
            } catch (RuntimeException | Error ignored) {
                // A broken resource cancellation cannot replace the durable task reason or skip
                // cancellation of the remaining independently registered resources.
            }
        }
    }

    private final class ResourceRegistration implements Registration {
        private final Runnable cancellation;
        private final java.util.concurrent.atomic.AtomicBoolean armed =
                new java.util.concurrent.atomic.AtomicBoolean(true);

        private ResourceRegistration(Runnable cancellation) {
            this.cancellation = cancellation;
        }

        private void invoke() {
            if (armed.compareAndSet(true, false)) {
                cancellation.run();
            }
        }

        private void disarm() {
            armed.set(false);
        }

        @Override
        public void close() {
            disarm();
            // A timeout recipient must not wait for a host monitor held by a publication. A
            // disarmed entry left in the bounded task-owned set is harmless until its owner exits.
            if (gate.tryLock()) {
                try {
                    registrations.remove(this);
                } finally {
                    unlockAndCancel();
                }
            }
        }
    }

    @FunctionalInterface
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    @FunctionalInterface
    public interface Registration extends AutoCloseable {
        @Override
        void close();
    }
}
