package com.aiassistant.service;

/**
 * Raised when the session backend cannot complete an operation. The REST layer returns HTTP 503 so
 * callers can preserve their current view and retry.
 */
public class SessionStoreUnavailableException extends RuntimeException {

    public SessionStoreUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
