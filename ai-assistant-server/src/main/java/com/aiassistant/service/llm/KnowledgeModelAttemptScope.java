package com.aiassistant.service.llm;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Internal knowledge-only model admission across executor attempts and explicitly captured
 * transport workers. It does not propagate automatically or control opaque host transport work.
 */
public final class KnowledgeModelAttemptScope implements AutoCloseable {
    private static final ThreadLocal<KnowledgeModelAttemptScope> CURRENT = new ThreadLocal<>();

    private final Shared shared;
    private final KnowledgeModelAttemptScope parent;
    private final AtomicBoolean active = new AtomicBoolean(true);
    private final Binding binding;

    private KnowledgeModelAttemptScope(
            Shared shared, KnowledgeModelAttemptScope parent, Binding binding) {
        this.shared = shared;
        this.parent = parent;
        this.binding = binding;
    }

    /**
     * Open only after service input, quota and interceptor admission. A null validator still
     * protects cancellation and lease lifetime for programmatic knowledge calls.
     */
    public static KnowledgeModelAttemptScope open(Runnable validator) {
        return open(validator, new AtomicReference<>());
    }

    /** Share the lexical caller's original terminal state with explicitly captured workers. */
    public static KnowledgeModelAttemptScope open(
            Runnable validator, AtomicReference<RuntimeException> failure) {
        var shared =
                new Shared(
                        validator,
                        StreamRequestContext.capture(),
                        Thread.currentThread(),
                        Objects.requireNonNull(failure));
        var previous = CURRENT.get();
        var scope =
                new KnowledgeModelAttemptScope(
                        shared, null, restoration(previous, Thread.currentThread()));
        CURRENT.set(scope);
        return scope;
    }

    /**
     * Borrow a new independently closeable lease on the calling thread. Carry this exact handle to
     * workers instead of consulting their ambient ThreadLocal. Null means an ordinary call.
     */
    public static KnowledgeModelAttemptScope capture() {
        var current = CURRENT.get();
        return current == null
                ? null
                : new KnowledgeModelAttemptScope(current.shared, current, null);
    }

    /** Hide knowledge admission from nested ordinary operations without resolving any identity. */
    public static Binding suspend() {
        var previous = CURRENT.get();
        CURRENT.remove();
        return restoration(previous, Thread.currentThread());
    }

    /** Install the fixed request identity and admission for an existing virtual host callback. */
    public Binding attach() {
        var previous = CURRENT.get();
        var thread = Thread.currentThread();
        var context = shared.context.attach();
        CURRENT.set(this);
        var restored = new AtomicBoolean();
        return () -> {
            requireThread(thread);
            if (restored.compareAndSet(false, true)) {
                try {
                    context.close();
                } finally {
                    setCurrent(previous);
                }
            }
        };
    }

    /** Context attachment alone neither validates sources nor records provider failures. */
    public StreamRequestContext.Scope attachContext() {
        return shared.context.attach();
    }

    /**
     * Recheck the fixed source validator under its trusted context and retain its first failure.
     */
    public void check() {
        throwIfTerminal();
        if (shared.validator != null) {
            try (var context = attachContext();
                    var ignored = suspend()) {
                shared.validator.run();
            } catch (RuntimeException failure) {
                shared.failure.compareAndSet(null, failure);
                throw shared.failure.get();
            }
        }
        throwIfTerminal();
    }

    /** Check durable failure, cancellation and every parent lease without a source callback. */
    public void throwIfTerminal() {
        shared.task.check();
        var failure = shared.failure.get();
        if (failure != null) {
            throw failure;
        }
        for (var lease = this; lease != null; lease = lease.parent) {
            if (!lease.active.get()) {
                recordCancellation(new CancellationException("知识模型调用已结束"));
            }
        }
        if (shared.owner.isInterrupted() || Thread.currentThread().isInterrupted()) {
            recordCancellation(new CancellationException("知识模型请求已取消"));
        }
        // Another explicitly captured worker can have failed while cancellation was checked.
        failure = shared.failure.get();
        if (failure != null) {
            throw failure;
        }
    }

    /** Return the original trusted terminal failure, or null; provider failures are not sticky. */
    public RuntimeException terminalFailure() {
        return shared.failure.get();
    }

    /** Preserve an explicit cancellation even if the host did not set an interruption flag. */
    public void recordCancellation(CancellationException failure) {
        shared.failure.compareAndSet(null, Objects.requireNonNull(failure));
        throw shared.failure.get();
    }

    /**
     * Before provider retry, wrapping or fallback, prefer the original trusted failure and detect
     * explicit cancellation in a bounded, identity-safe cause chain. Ordinary HTTP/network errors
     * are never recorded as source failures.
     */
    public void checkFailure(Throwable failure) {
        shared.task.checkFailure(failure);
        var terminal = shared.failure.get();
        if (terminal != null) {
            throw terminal;
        }
        var visited = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        Throwable cause = failure;
        for (int depth = 0; cause != null && depth < 32 && visited.add(cause); depth++) {
            if (cause instanceof CancellationException cancelled) {
                recordCancellation(cancelled);
            }
            if (cause instanceof InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                var cancelled = new CancellationException("知识模型请求已取消");
                cancelled.initCause(interrupted);
                recordCancellation(cancelled);
            }
            cause = cause.getCause();
        }
        check();
    }

    /** Run a host callback under fixed identity, checking before and after even when it fails. */
    public <T> T callback(Supplier<T> callback) {
        return shared.task.callback(() -> callbackUnderContext(callback));
    }

    private <T> T callbackUnderContext(Supplier<T> callback) {
        Objects.requireNonNull(callback);
        check();
        try (var ignored = attach()) {
            try {
                return callback.get();
            } catch (RuntimeException failure) {
                // Explicit cancellation wins over a source failure discovered by final cleanup.
                checkFailure(failure);
                throw failure;
            } finally {
                check();
            }
        }
    }

    /**
     * Guard each exchange subscription and preserve trusted identity while subscribing and
     * requesting its synchronous publisher. Host-private asynchronous scheduling needs its own
     * explicit captured boundary.
     */
    public <T> Mono<T> guardSubscription(Supplier<Mono<T>> factory) {
        Objects.requireNonNull(factory);
        return RequestContextFlux.wrapBindings(Flux.defer(() -> callback(factory)), shared.context)
                .singleOrEmpty();
    }

    /** Close only this lease; closing the root also restores the caller's prior ambient scope. */
    @Override
    public void close() {
        if (binding != null) {
            requireThread(shared.owner);
        }
        if (active.compareAndSet(true, false) && binding != null) {
            binding.close();
        }
    }

    @FunctionalInterface
    public interface Binding extends AutoCloseable {
        @Override
        void close();
    }

    private static Binding restoration(KnowledgeModelAttemptScope previous, Thread thread) {
        var restored = new AtomicBoolean();
        return () -> {
            requireThread(thread);
            if (restored.compareAndSet(false, true)) {
                setCurrent(previous);
            }
        };
    }

    private static void requireThread(Thread thread) {
        if (Thread.currentThread() != thread) {
            throw new IllegalStateException("Knowledge binding must close on its attaching thread");
        }
    }

    private static void setCurrent(KnowledgeModelAttemptScope scope) {
        if (scope == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(scope);
        }
    }

    private static final class Shared {
        private final TaskDeadlineScope task = TaskDeadlineScope.capture();
        private final Runnable validator;
        private final StreamRequestContext context;
        private final Thread owner;
        private final AtomicReference<RuntimeException> failure;

        private Shared(
                Runnable validator,
                StreamRequestContext context,
                Thread owner,
                AtomicReference<RuntimeException> failure) {
            this.validator = validator;
            this.context = context;
            this.owner = owner;
            this.failure = failure;
        }
    }
}
