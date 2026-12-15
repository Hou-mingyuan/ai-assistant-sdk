package com.aiassistant.service.llm;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * Narrow lexical bindings for existing virtual knowledge-model entry points. Consumers capture and
 * suspend a binding before invoking host callbacks; asynchronous work receives captured values.
 */
public final class KnowledgeModelPolicy {
    private static final ThreadLocal<PurposeSelection> PURPOSE = new ThreadLocal<>();
    private static final ThreadLocal<OutputBudget> OUTPUT_BUDGET = new ThreadLocal<>();
    private static final PurposeSelection DEFAULT_PURPOSE =
            new PurposeSelection(Purpose.ANSWER, null);

    private KnowledgeModelPolicy() {}

    public enum Purpose {
        ANSWER,
        REVIEW
    }

    public record PurposeSelection(Purpose purpose, String trustedModelOverride) {
        public PurposeSelection {
            Objects.requireNonNull(purpose, "purpose");
            trustedModelOverride =
                    trustedModelOverride == null || trustedModelOverride.isBlank()
                            ? null
                            : trustedModelOverride.trim();
        }
    }

    private record OutputBudget(int maxOutputTokens, boolean effective) {}

    @FunctionalInterface
    public interface Binding extends AutoCloseable {
        @Override
        void close();
    }

    public static PurposeSelection currentPurpose() {
        PurposeSelection current = PURPOSE.get();
        return current == null ? DEFAULT_PURPOSE : current;
    }

    public static <T> T withPurpose(
            Purpose purpose, String trustedModelOverride, Supplier<T> action) {
        Objects.requireNonNull(action, "action");
        try (var ignored = bind(PURPOSE, new PurposeSelection(purpose, trustedModelOverride))) {
            return action.get();
        }
    }

    public static Binding suspendPurpose() {
        return bind(PURPOSE, null);
    }

    public static Integer currentMaxOutputTokens() {
        OutputBudget current = OUTPUT_BUDGET.get();
        return current == null ? null : current.maxOutputTokens();
    }

    /** Already resolved against the caller's captured global limit, or null for a requested cap. */
    public static Integer currentEffectiveMaxOutputTokens() {
        OutputBudget current = OUTPUT_BUDGET.get();
        return current == null || !current.effective() ? null : current.maxOutputTokens();
    }

    public static <T> T withMaxOutputTokens(int maxOutputTokens, Supplier<T> action) {
        requireOutputTokens(maxOutputTokens);
        Objects.requireNonNull(action, "action");
        try (var ignored = bind(OUTPUT_BUDGET, new OutputBudget(maxOutputTokens, false))) {
            return action.get();
        }
    }

    /** Bind a trusted cap already resolved from an immutable per-call global/purpose snapshot. */
    public static <T> T withEffectiveMaxOutputTokens(int maxOutputTokens, Supplier<T> action) {
        requireOutputTokens(maxOutputTokens);
        Objects.requireNonNull(action, "action");
        try (var ignored = bind(OUTPUT_BUDGET, new OutputBudget(maxOutputTokens, true))) {
            return action.get();
        }
    }

    public static Binding suspendOutputBudget() {
        return bind(OUTPUT_BUDGET, null);
    }

    public static int effectiveMaxOutputTokens(int global, Integer requested) {
        requireOutputTokens(global);
        if (requested == null) {
            return global;
        }
        requireOutputTokens(requested);
        return Math.min(global, requested);
    }

    private static void requireOutputTokens(int value) {
        if (value < 1 || value > 128000) {
            throw new IllegalArgumentException("Knowledge output token cap must be 1..128000");
        }
    }

    private static <T> Binding bind(ThreadLocal<T> local, T value) {
        T previous = local.get();
        Thread owner = Thread.currentThread();
        set(local, value);
        return new Binding() {
            private boolean closed;

            @Override
            public void close() {
                if (Thread.currentThread() != owner) {
                    throw new IllegalStateException(
                            "Knowledge model binding closed on another thread");
                }
                if (!closed) {
                    closed = true;
                    set(local, previous);
                }
            }
        };
    }

    private static <T> void set(ThreadLocal<T> local, T value) {
        if (value == null) {
            local.remove();
        } else {
            local.set(value);
        }
    }
}
