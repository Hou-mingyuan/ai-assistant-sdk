package com.aiassistant.execution;

import java.util.regex.Pattern;

/**
 * Server-owned identity for one top-level execution.
 *
 * <p>The values are deliberately small, opaque identifiers. This type does not derive identity from
 * queue order, an ambient thread-local, or caller-provided task content.
 */
public record ExecutionIdentity(String requestId, String taskId) {
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9._:-]{1,128}");

    public ExecutionIdentity {
        requireIdentifier(requestId, "requestId");
        requireIdentifier(taskId, "taskId");
    }

    private static void requireIdentifier(String value, String name) {
        if (value == null || !IDENTIFIER.matcher(value).matches()) {
            throw new IllegalArgumentException(
                    name + " must be a non-blank identifier of at most 128 characters");
        }
    }
}
