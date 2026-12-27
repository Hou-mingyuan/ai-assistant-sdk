package com.aiassistant.knowledge.grounding;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** A generated citation could not be located in the supplied evidence. */
public final class KnowledgeCitationMismatchException extends ResponseStatusException {
    KnowledgeCitationMismatchException() {
        super(HttpStatus.BAD_GATEWAY, "Invalid knowledge grounding response");
    }
}
