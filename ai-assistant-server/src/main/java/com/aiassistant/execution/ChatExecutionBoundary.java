package com.aiassistant.execution;

import java.time.Instant;
import java.util.Objects;

/** Optional ordinary-chat boundary backed by the same global task admission and workers. */
public final class ChatExecutionBoundary {
    private final TaskExecutionRunner runner;

    public ChatExecutionBoundary(TaskExecutionRunner runner) {
        this.runner = Objects.requireNonNull(runner, "runner");
    }

    public boolean enabled() {
        return runner.isChatEnabled();
    }

    /** Caller identity capture precedes this admission; it is not claimed as bounded here. */
    public ChatTaskLease admit(Instant businessAnchor) {
        return runner.openChat(Objects.requireNonNull(businessAnchor, "businessAnchor"));
    }
}
