package com.aiassistant.service.llm;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** The upstream reported a length stop. Keep the provider payload out of the exception. */
public final class KnowledgeOutputLimitException extends ResponseStatusException {
    KnowledgeOutputLimitException() {
        super(HttpStatus.BAD_GATEWAY, "Knowledge model reached its output limit");
    }
}
