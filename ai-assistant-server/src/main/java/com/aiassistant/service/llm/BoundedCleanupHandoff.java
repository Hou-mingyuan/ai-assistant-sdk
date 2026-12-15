package com.aiassistant.service.llm;

import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.scheduler.Schedulers;

/**
 * Reserve cleanup capacity before accepting work. A reservation covers the whole physical callback,
 * including a host that ignores interruption. Saturation rejects new work, never runs host cleanup
 * on the cancelling thread. Close rejects new reservations but drains existing ones without
 * waiting. One submission is one attempt: a host that mutates state and then throws must not be
 * retried. Reactor scheduling hooks are constructed and run on the cleanup worker, outside the
 * callback's request context attachment. Hook-specific submitting-thread state is not propagated. A
 * failed or no-op decorator cannot skip the callback; a blocking decorator retains its capacity.
 */
public final class BoundedCleanupHandoff implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(BoundedCleanupHandoff.class);
    private final ThreadPoolExecutor executor;
    private final int capacity;
    private int outstanding;
    private boolean closed;

    public BoundedCleanupHandoff(String name, int workers, int capacity) {
        if (workers < 1 || capacity < workers) {
            throw new IllegalArgumentException("Invalid cleanup capacity");
        }
        this.capacity = capacity;
        executor =
                new ThreadPoolExecutor(
                        workers,
                        workers,
                        30,
                        TimeUnit.SECONDS,
                        new ArrayBlockingQueue<>(capacity),
                        Thread.ofPlatform()
                                .name(name + "-", 1)
                                .daemon()
                                .inheritInheritableThreadLocals(false)
                                .factory(),
                        new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(true);
    }

    public synchronized Lease reserve() {
        if (closed || outstanding == capacity) {
            throw new RejectedExecutionException("Stream cleanup capacity unavailable");
        }
        outstanding++;
        return new Lease();
    }

    synchronized int availablePermits() {
        return capacity - outstanding;
    }

    private synchronized void release() {
        outstanding--;
        if (closed && outstanding == 0) {
            executor.shutdown();
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (outstanding == 0) {
            executor.shutdown();
        }
    }

    public final class Lease implements AutoCloseable {
        private final AtomicBoolean claimed = new AtomicBoolean();

        /** The reserved queue capacity remains valid even after the owner is closed. */
        public boolean submit(Runnable callback) {
            return submit(callback, () -> {});
        }

        /**
         * Internal lifecycle integration. The exit action must be trusted short bookkeeping; it
         * runs after both the physical callback and its scheduler decorator have returned.
         */
        public boolean submit(Runnable callback, Runnable onPhysicalExit) {
            Objects.requireNonNull(callback);
            Objects.requireNonNull(onPhysicalExit);
            if (!claimed.compareAndSet(false, true)) {
                return false;
            }
            // Reserved leases bound all queued + running callbacks. Shutdown only occurs when
            // there are no leases, so neither ordinary saturation nor close can reject this task.
            try {
                executor.execute(
                        () -> {
                            var invoked = new AtomicBoolean();
                            var pending = new AtomicInteger(2);
                            Runnable completed =
                                    () -> {
                                        if (pending.decrementAndGet() == 0) {
                                            try {
                                                release();
                                            } finally {
                                                onPhysicalExit.run();
                                            }
                                        }
                                    };
                            Runnable once =
                                    () -> {
                                        if (!invoked.compareAndSet(false, true)) {
                                            return;
                                        }
                                        try {
                                            callback.run();
                                        } finally {
                                            completed.run();
                                        }
                                    };
                            try {
                                // Both the hook factory and the decorated runnable are host
                                // callbacks. Keep both off the cancelling thread and around the
                                // complete request attachment/restoration performed by callback.
                                Schedulers.onSchedule(once).run();
                            } catch (Throwable failure) {
                                logFailure(failure);
                            } finally {
                                try {
                                    // An observer that throws before delegation or returns a no-op
                                    // must not drop required cancellation/accounting. If it ran the
                                    // callback (even before throwing), the CAS prevents replay.
                                    once.run();
                                } catch (Throwable failure) {
                                    logFailure(failure);
                                } finally {
                                    // A decorator may delegate asynchronously. Retain capacity
                                    // until both it and the one physical callback have returned.
                                    completed.run();
                                }
                            }
                        });
            } catch (RuntimeException | Error unavailable) {
                try {
                    release();
                } finally {
                    onPhysicalExit.run();
                }
                throw unavailable;
            }
            return true;
        }

        @Override
        public void close() {
            if (claimed.compareAndSet(false, true)) {
                release();
            }
        }
    }

    private static void logFailure(Throwable failure) {
        // Do not log provider diagnostics, credentials, or request material.
        log.warn("Stream cleanup callback failed ({})", failure.getClass().getSimpleName());
    }
}
