package com.aiassistant.execution;

import java.util.Optional;

/** Thread-bound holder for a server-owned execution identity. */
public final class ExecutionIdentityContext {
    private static final ThreadLocal<ExecutionIdentity> CURRENT = new ThreadLocal<>();
    private static final ThreadLocal<Scope> SCOPES = new ThreadLocal<>();

    private ExecutionIdentityContext() {}

    public static Optional<ExecutionIdentity> current() {
        return Optional.ofNullable(CURRENT.get());
    }

    /** Install an identity for the current thread and restore the prior value when closed. */
    public static Scope install(ExecutionIdentity identity) {
        Thread owner = Thread.currentThread();
        ExecutionIdentity previousIdentity = CURRENT.get();
        Scope previousScope = SCOPES.get();
        Scope scope = new ScopeImpl(owner, previousIdentity, previousScope);
        set(identity);
        SCOPES.set(scope);
        return scope;
    }

    private static void set(ExecutionIdentity identity) {
        if (identity == null) CURRENT.remove();
        else CURRENT.set(identity);
    }

    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    private static final class ScopeImpl implements Scope {
        private final Thread owner;
        private final ExecutionIdentity previousIdentity;
        private final Scope previousScope;
        private boolean closed;

        private ScopeImpl(Thread owner, ExecutionIdentity previousIdentity, Scope previousScope) {
            this.owner = owner;
            this.previousIdentity = previousIdentity;
            this.previousScope = previousScope;
        }

        @Override
        public void close() {
            if (Thread.currentThread() != owner) {
                throw new IllegalStateException(
                        "Execution identity scope must close on its installing thread");
            }
            if (closed) return;
            if (SCOPES.get() != this) {
                throw new IllegalStateException(
                        "Execution identity scopes must close in reverse order");
            }
            closed = true;
            set(previousIdentity);
            if (previousScope == null) SCOPES.remove();
            else SCOPES.set(previousScope);
        }
    }
}
