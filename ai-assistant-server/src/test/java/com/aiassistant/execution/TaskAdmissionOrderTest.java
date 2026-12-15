package com.aiassistant.execution;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class TaskAdmissionOrderTest {
    @Test
    void queuedBudgetCannotOverwriteANewerLegacySourceSelection() {
        var key = UUID.randomUUID().toString();
        var queued = TaskExecutionControl.start(Duration.ofSeconds(30));
        // The old request has not resolved its trusted identity yet.
        TaskAdmissionOrder.check("test", key);
        try (var scope = queued.install()) {
            var conflict =
                    assertThrows(
                            ResponseStatusException.class,
                            () -> TaskAdmissionOrder.check("test", key));
            assertEquals(409, conflict.getStatusCode().value());
        }
    }

    @Test
    void newerBudgetWinsEvenIfTheOlderBudgetReachesTheContextLater() {
        var key = UUID.randomUUID().toString();
        var older = TaskExecutionControl.start(Duration.ofSeconds(30));
        var newer = TaskExecutionControl.start(Duration.ofSeconds(30));
        try (var scope = newer.install()) {
            TaskAdmissionOrder.check("test", key);
            TaskAdmissionOrder.check("test", key);
        }
        try (var scope = older.install()) {
            assertThrows(
                    ResponseStatusException.class, () -> TaskAdmissionOrder.check("test", key));
        }
    }

    @Test
    void legacyWriteSupersedesAnAlreadySelectedBudget() {
        var key = UUID.randomUUID().toString();
        var older = TaskExecutionControl.start(Duration.ofSeconds(30));
        try (var scope = older.install()) {
            TaskAdmissionOrder.check("test", key);
        }
        TaskAdmissionOrder.check("test", key);
        try (var scope = older.install()) {
            assertThrows(
                    ResponseStatusException.class, () -> TaskAdmissionOrder.check("test", key));
        }
    }

    @Test
    void trustedKeysAndNamespacesHaveIndependentOrdering() {
        var key = UUID.randomUUID().toString();
        var other = UUID.randomUUID().toString();
        var older = TaskExecutionControl.start(Duration.ofSeconds(30));
        TaskAdmissionOrder.check("test", key);
        try (var scope = older.install()) {
            assertDoesNotThrow(() -> TaskAdmissionOrder.check("test", other));
            assertDoesNotThrow(() -> TaskAdmissionOrder.check("other", key));
            assertDoesNotThrow(() -> TaskAdmissionOrder.check("test", null));
        }
    }
}
