package com.aiassistant.execution;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Bounded source-selection ordering across queued tasks and legacy synchronous admissions. */
public final class TaskAdmissionOrder {
    private static final AtomicLong SEQUENCE = new AtomicLong();
    private static final Map<Key, Entry> ORDERS = new HashMap<>();
    private static final int CAPACITY = 4096;
    // Longer than the validated maximum task duration. Never evict a live ordering tombstone.
    private static final long RETENTION_NANOS = Duration.ofMinutes(11).toNanos();
    private static volatile long lastBudgetAdmission;
    private static volatile boolean tracking;

    private TaskAdmissionOrder() {}

    public static long next() {
        return SEQUENCE.incrementAndGet();
    }

    /**
     * Activate legacy ordering before this budget can enter a queue, without resolving identity.
     */
    public static long admission() {
        synchronized (ORDERS) {
            tracking = true;
            lastBudgetAdmission = System.nanoTime();
            return next();
        }
    }

    /** Call under the owning context's monitor immediately before a source-selection write. */
    public static void check(String namespace, Object identity) {
        var control = TaskExecutionControl.current();
        if (identity == null) return;
        var key = new Key(namespace, identity);
        synchronized (ORDERS) {
            long now = System.nanoTime();
            ORDERS.entrySet()
                    .removeIf(entry -> now - entry.getValue().updatedAt() >= RETENTION_NANOS);
            var previous = ORDERS.get(key);
            if (control == null
                    && previous == null
                    && (!tracking || now - lastBudgetAdmission >= RETENTION_NANOS)) return;
            long order = control == null ? next() : control.admissionOrder();
            if (previous != null && order < previous.order()) {
                throw new ResponseStatusException(
                        HttpStatus.CONFLICT, "Task source selection was superseded");
            }
            if (previous == null && ORDERS.size() >= CAPACITY) {
                throw new RejectedExecutionException("Task admission ordering capacity exhausted");
            }
            ORDERS.put(key, new Entry(order, now));
        }
    }

    private record Key(String namespace, Object identity) {}

    private record Entry(long order, long updatedAt) {}
}
