package com.aiassistant.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class ExecutionIdentityTest {
    @Test
    void acceptsOpaqueRequestAndTaskIdentifiers() {
        var identity = new ExecutionIdentity("request-1", "task:1");

        assertThat(identity.requestId()).isEqualTo("request-1");
        assertThat(identity.taskId()).isEqualTo("task:1");
    }

    @Test
    void rejectsBlankUnsafeAndOversizedIdentifiers() {
        assertThatThrownBy(() -> new ExecutionIdentity("", "task-1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requestId");
        assertThatThrownBy(() -> new ExecutionIdentity("request-1", "task with spaces"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("taskId");
        assertThatThrownBy(() -> new ExecutionIdentity("r".repeat(129), "task-1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("128");
        assertThatThrownBy(() -> new ExecutionIdentity("request/1", "task-1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requestId");
    }
}
