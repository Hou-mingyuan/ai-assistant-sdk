package com.aiassistant.observability;

import com.aiassistant.service.llm.StreamRequestContext;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Request-owned stage notifications. Never contains prompts, SQL, evidence or estimated progress.
 */
public final class ExecutionProgress {
    private record Binding(Consumer<Event> observer, Object request) {}

    private static final ThreadLocal<Binding> CURRENT = new ThreadLocal<>();
    private static final Scope NO_PHASE = () -> {};

    private ExecutionProgress() {}

    public enum Stage {
        CATALOG,
        PLANNING,
        QUERY,
        RETRIEVAL,
        RERANKING,
        GENERATION
    }

    public enum State {
        STARTED,
        FINISHED
    }

    public record Event(Stage stage, State state, long timestampMs, long durationMs) {}

    public static Consumer<Event> capture() {
        var binding = CURRENT.get();
        return binding == null ? null : binding.observer();
    }

    /** Restore observers on the installing thread, in reverse order. */
    public static Scope attach(Consumer<Event> observer) {
        return bind(observer, false);
    }

    /** Restore the enclosing request even if a host callback left another observer installed. */
    public static Scope attachForRequest(Consumer<Event> observer) {
        return bind(observer, true);
    }

    private static Scope bind(Consumer<Event> observer, boolean requestBoundary) {
        var owner = Thread.currentThread();
        var previous = CURRENT.get();
        var request = requestBoundary ? new Object() : previous == null ? null : previous.request();
        var installed = new Binding(observer, request);
        CURRENT.set(installed);
        return new Scope() {
            private boolean closed;

            @Override
            public void close() {
                if (Thread.currentThread() != owner)
                    throw new IllegalStateException(
                            "Progress scope must close on its installing thread");
                if (closed) return;
                var active = CURRENT.get();
                if (active != installed
                        && (!requestBoundary || active == null || active.request() != request))
                    throw new IllegalStateException("Progress scopes must close in reverse order");
                closed = true;
                if (previous == null) CURRENT.remove();
                else CURRENT.set(previous);
            }
        };
    }

    public static void emit(Stage stage, State state, long durationMs) {
        var observer = capture();
        if (observer != null) {
            try {
                observer.accept(
                        new Event(
                                stage, state, System.currentTimeMillis(), Math.max(0, durationMs)));
            } catch (RuntimeException ignored) {
                /* Telemetry must not change query correctness. */
            }
        }
    }

    /**
     * Enter an actual execution boundary. FINISHED means that the boundary was exited, including
     * failure or cancellation, not that it succeeded. A logical model stage may contain retries and
     * can be followed by another stage of the same kind. This is not a transport-start signal or a
     * deadline. Callers recheck cancellation and source authorization after notifications.
     *
     * <p>The observer and trusted request context are captured once. Notifications restore the
     * invoking thread's prior context even if a host observer mutates it or throws. Closing twice
     * emits at most one FINISHED event; closing on another thread restores that thread's context.
     */
    public static Scope phase(Stage stage) {
        Objects.requireNonNull(stage, "Progress stage is required");
        var observer = capture();
        if (observer == null) {
            return NO_PHASE;
        }
        StreamRequestContext context;
        try {
            context = StreamRequestContext.capture();
        } catch (RuntimeException unavailableContext) {
            // Telemetry preparation must not reject an otherwise valid operation.
            return NO_PHASE;
        }
        long started = System.nanoTime();
        notify(observer, context, stage, State.STARTED, 0);
        var closed = new AtomicBoolean();
        return () -> {
            if (closed.compareAndSet(false, true)) {
                notify(
                        observer,
                        context,
                        stage,
                        State.FINISHED,
                        Math.max(0L, (System.nanoTime() - started) / 1_000_000L));
            }
        };
    }

    private static void notify(
            Consumer<Event> observer,
            StreamRequestContext context,
            Stage stage,
            State state,
            long durationMs) {
        try (var ignored = context.attach()) {
            observer.accept(new Event(stage, state, System.currentTimeMillis(), durationMs));
        } catch (RuntimeException ignored) {
            // Neither observer failures nor context attachment failures change business results.
        }
    }

    @FunctionalInterface
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }
}
