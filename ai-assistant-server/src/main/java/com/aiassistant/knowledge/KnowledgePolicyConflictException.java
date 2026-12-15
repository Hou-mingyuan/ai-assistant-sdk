package com.aiassistant.knowledge;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** A safe initial-selection conflict; no private source name or content is included. */
public final class KnowledgePolicyConflictException extends ResponseStatusException {
    /** Fixed user-facing reason for simultaneously applicable documents with one policy key. */
    public static final String MESSAGE = "同一制度存在多份同时有效的文档，请确认适用版本或调整查询日期。";

    /** Construct the explicit initial policy conflict response. */
    public KnowledgePolicyConflictException() {
        super(HttpStatus.CONFLICT, MESSAGE);
    }
}
