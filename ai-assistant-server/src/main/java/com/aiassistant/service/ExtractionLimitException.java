package com.aiassistant.service;

/** Strict extraction rejected the whole document; no truncated source may be indexed. */
public final class ExtractionLimitException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public ExtractionLimitException(String message) {
        super(message);
    }
}
