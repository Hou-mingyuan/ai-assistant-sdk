package com.aiassistant.execution;

import com.aiassistant.config.TaskExecutionProperties;
import com.aiassistant.service.llm.BoundedCleanupHandoff;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Bounded task admission whose cancelled running workers retain capacity until physical exit. */
public final class TaskExecutionRunner implements AutoCloseable {
    private final ThreadLocal<ChatTaskLease> actualChatWorker = new ThreadLocal<>();
    private final boolean enabled;
    private final boolean chatEnabled;
    private final Duration timeout;
    private final int capacity;
    private final Semaphore admissions;
    private final ThreadPoolExecutor workers;
    private final ScheduledThreadPoolExecutor timer;
    private final BoundedCleanupHandoff cancellations;
    private final Set<TrackedFuture<?>> accepted = ConcurrentHashMap.newKeySet();
    private final Set<ChatTaskLease> chats = ConcurrentHashMap.newKeySet();
    private final BoundedCleanupHandoff chatBodies;
    private final BoundedCleanupHandoff chatSignals;
    private final BoundedCleanupHandoff chatResources;
    private volatile boolean closed;

    public TaskExecutionRunner(TaskExecutionProperties properties) {
        Objects.requireNonNull(properties, "properties").validate();
        enabled = properties.isEnabled();
        chatEnabled = properties.isChatEnabled();
        timeout = properties.getTimeout();
        capacity = properties.getWorkers() + properties.getQueueCapacity();
        admissions = new Semaphore(capacity);
        if (!enabled) {
            workers = null;
            timer = null;
            cancellations = null;
            chatBodies = null;
            chatSignals = null;
            chatResources = null;
            return;
        }
        // The semaphore remains the only request admission limit. Chat continuations already
        // own a permit, including when queue-capacity=0; this bounded internal handoff lets an
        // executor accept their next stage after the previous Runnable has actually returned.
        // It never accepts an additional request or creates an additional worker.
        BlockingQueue<Runnable> queue =
                chatEnabled
                        ? new ArrayBlockingQueue<>(capacity)
                        : properties.getQueueCapacity() == 0
                                ? new SynchronousQueue<>()
                                : new ArrayBlockingQueue<>(properties.getQueueCapacity());
        workers =
                new ThreadPoolExecutor(
                        properties.getWorkers(),
                        properties.getWorkers(),
                        0,
                        TimeUnit.MILLISECONDS,
                        queue,
                        Thread.ofPlatform()
                                .name("ai-task-worker-", 1)
                                .daemon()
                                .inheritInheritableThreadLocals(false)
                                .factory(),
                        new ThreadPoolExecutor.AbortPolicy()) {
                    @Override
                    protected void afterExecute(Runnable operation, Throwable failure) {
                        try {
                            if (operation instanceof PhysicalTask task) task.afterPhysicalExit();
                        } finally {
                            super.afterExecute(operation, failure);
                        }
                    }
                };
        timer =
                new ScheduledThreadPoolExecutor(
                        1,
                        Thread.ofPlatform()
                                .name("ai-task-deadline")
                                .daemon()
                                .inheritInheritableThreadLocals(false)
                                .factory());
        timer.setRemoveOnCancelPolicy(true);
        cancellations =
                new BoundedCleanupHandoff("ai-task-cancel", Math.min(2, capacity), capacity);
        chatBodies =
                chatEnabled
                        ? new BoundedCleanupHandoff(
                                "ai-chat-body-cancel", Math.min(2, capacity), capacity)
                        : null;
        chatSignals =
                chatEnabled
                        ? new BoundedCleanupHandoff(
                                "ai-chat-terminal", Math.min(2, capacity), capacity)
                        : null;
        chatResources =
                chatEnabled
                        ? new BoundedCleanupHandoff(
                                "ai-chat-resource-cancel",
                                Math.min(2, capacity),
                                ChatTaskLease.MAX_RESOURCES_PER_LEASE * capacity)
                        : null;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isChatEnabled() {
        return chatEnabled;
    }

    ChatTaskLease openChat(Instant businessAnchor) {
        if (!chatEnabled || closed)
            throw new RejectedExecutionException("Chat execution unavailable");
        var control = TaskExecutionControl.start(timeout);
        if (!admissions.tryAcquire())
            throw new RejectedExecutionException("Task execution admission capacity exhausted");
        BoundedCleanupHandoff.Lease cancel = null, body = null, signal = null;
        ChatTaskLease lease = null;
        try {
            cancel = cancellations.reserve();
            body = chatBodies.reserve();
            signal = chatSignals.reserve();
            lease = new ChatTaskLease(this, control, businessAnchor, cancel, body, signal);
            chats.add(lease);
            lease.start();
            if (closed) lease.cancel();
            return lease;
        } catch (RuntimeException | Error rejected) {
            if (lease != null) lease.abandonAdmission();
            else {
                if (cancel != null) cancel.close();
                if (body != null) body.close();
                if (signal != null) signal.close();
                admissions.release();
            }
            throw rejected;
        }
    }

    boolean ownsChatWorker(ChatTaskLease lease) {
        return actualChatWorker.get() == lease;
    }

    TaskExecutionControl.Scope chatWorker(ChatTaskLease lease) {
        var previous = actualChatWorker.get();
        actualChatWorker.set(lease);
        return () -> {
            if (previous == null) actualChatWorker.remove();
            else actualChatWorker.set(previous);
        };
    }

    void enqueueChat(Runnable stage) {
        workers.execute(stage);
    }

    boolean removeChat(Runnable stage) {
        return workers.remove(stage);
    }

    ScheduledFuture<?> chatDeadline(TaskExecutionControl control) {
        return timer.schedule(control::expire, control.remainingNanos(), TimeUnit.NANOSECONDS);
    }

    BoundedCleanupHandoff.Lease reserveChatResource() {
        return chatResources.reserve();
    }

    void releaseChat(ChatTaskLease lease) {
        if (chats.remove(lease)) admissions.release();
    }

    public <T> T execute(Callable<T> operation) {
        Objects.requireNonNull(operation, "operation");
        if (!enabled) {
            return call(operation);
        }
        var current = TaskExecutionControl.current();
        return execute(current == null ? TaskExecutionControl.start(timeout) : current, operation);
    }

    /** The supplied control was created at admission; neither queueing nor nesting restarts it. */
    public <T> T execute(TaskExecutionControl control, Callable<T> operation) {
        Objects.requireNonNull(control, "control");
        Objects.requireNonNull(operation, "operation");
        if (!enabled) {
            return call(operation);
        }
        var chat = ChatTaskLease.current();
        if (chat != null && chat.control() == control) return chat.call(operation);
        if (TaskExecutionControl.current() == control) {
            control.check();
            T value = call(operation);
            control.check();
            return value;
        }
        control.check();
        if (!admissions.tryAcquire()) {
            throw new RejectedExecutionException("Task execution admission capacity exhausted");
        }
        var task = new TrackedFuture<T>(control, operation);
        accepted.add(task);
        ScheduledFuture<?> deadline = null;
        TaskExecutionControl.Registration cancellation = null;
        BoundedCleanupHandoff.Lease cancellationLease = null;
        boolean ownsCancellation = false;
        try {
            cancellationLease = cancellations.reserve();
            var lease = cancellationLease;
            control.dispatchCancellationWith(callback -> lease.submit(callback));
            ownsCancellation = true;
            cancellation = control.register(() -> task.cancel(true));
            deadline =
                    timer.schedule(control::expire, control.remainingNanos(), TimeUnit.NANOSECONDS);
            control.commit(() -> workers.execute(task));
            T value;
            try {
                value = task.get(control.remainingNanos(), TimeUnit.NANOSECONDS);
                // FutureTask publishes its value before run() returns. Wait only for a normal
                // local retirement, under the original budget, before final acceptance.
                if (!task.physicallyExited.await(control.remainingNanos(), TimeUnit.NANOSECONDS)) {
                    throw new TimeoutException("Task worker did not retire before its deadline");
                }
            } catch (TimeoutException expired) {
                control.expire();
                control.check();
                throw new IllegalStateException("Deadline did not terminate task", expired);
            } catch (InterruptedException interrupted) {
                control.cancel();
                Thread.currentThread().interrupt();
                control.check();
                throw new IllegalStateException("Cancellation did not terminate task", interrupted);
            } catch (ExecutionException failed) {
                control.check();
                return control.finish(() -> rethrow(failed.getCause()));
            } catch (java.util.concurrent.CancellationException cancelled) {
                control.check();
                throw cancelled;
            }
            return control.finish(() -> value);
        } finally {
            if (deadline != null) {
                deadline.cancel(false);
            }
            if (cancellation != null) {
                cancellation.close();
            }
            // Rejected or expired before submission must return its queued permit too.
            if (!task.isDone()) {
                task.cancel(true);
            }
            if (cancellationLease != null) {
                if (ownsCancellation) {
                    control.releaseCancellationReservation(cancellationLease::close);
                } else {
                    cancellationLease.close();
                }
            }
        }
    }

    int admittedCount() {
        return capacity - admissions.availablePermits();
    }

    private static <T> T call(Callable<T> operation) {
        try {
            return operation.call();
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException("Task execution failed", failure);
        }
    }

    private static <T> T rethrow(Throwable failure) {
        if (failure instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        throw new IllegalStateException("Task execution failed", failure);
    }

    @Override
    public void close() {
        if (!enabled) {
            return;
        }
        closed = true;
        for (var chat : chats) chat.cancel();
        for (var task : accepted) {
            task.control.cancel();
        }
        workers.shutdownNow();
        timer.shutdownNow();
        cancellations.close();
        if (chatBodies != null) chatBodies.close();
        if (chatSignals != null) chatSignals.close();
        if (chatResources != null) chatResources.close();
    }

    interface PhysicalTask extends Runnable {
        void afterPhysicalExit();
    }

    private final class TrackedFuture<T> extends FutureTask<T> implements PhysicalTask {
        private final TaskExecutionControl control;
        private final java.util.concurrent.CountDownLatch physicallyExited =
                new java.util.concurrent.CountDownLatch(1);
        private Phase phase = Phase.QUEUED;

        private TrackedFuture(TaskExecutionControl control, Callable<T> operation) {
            super(
                    () -> {
                        try (var ignored = control.install()) {
                            control.check();
                            T value = operation.call();
                            control.check();
                            return value;
                        }
                    });
            this.control = control;
        }

        @Override
        public void run() {
            synchronized (this) {
                if (phase != Phase.QUEUED) {
                    return;
                }
                phase = Phase.RUNNING;
            }
            super.run();
        }

        @Override
        public void afterPhysicalExit() {
            synchronized (this) {
                release();
            }
        }

        @Override
        protected void done() {
            synchronized (this) {
                if (phase == Phase.QUEUED) {
                    workers.remove(this);
                    release();
                }
            }
        }

        private void release() {
            if (phase != Phase.EXITED) {
                phase = Phase.EXITED;
                accepted.remove(this);
                admissions.release();
                physicallyExited.countDown();
            }
        }
    }

    private enum Phase {
        QUEUED,
        RUNNING,
        EXITED
    }
}
