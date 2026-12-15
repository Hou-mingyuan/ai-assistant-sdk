package com.aiassistant.execution;

import java.util.Objects;
import java.util.concurrent.CancellationException;

/** The original terminal reason of a server-owned task; never a retryable provider failure. */
public final class TaskDeadlineExceededException extends CancellationException {
    public enum Reason {
        DEADLINE_EXCEEDED,
        CLIENT_CANCELLED
    }

    private final Reason reason;

    public TaskDeadlineExceededException(Reason reason) {
        super(
                Objects.requireNonNull(reason) == Reason.DEADLINE_EXCEEDED
                        ? "Task execution deadline exceeded"
                        : "Task execution cancelled by client");
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
