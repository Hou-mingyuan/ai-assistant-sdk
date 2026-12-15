package com.aiassistant.audit;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Sanitized observation of one actual provider HTTP attempt.
 *
 * <p>This is transport evidence, not a receipt and not a quality claim. The provider request ID is
 * stored only as a SHA-256 hash; request bodies, credentials, raw response text and exception text
 * are deliberately absent. A local outcome does not prove that remote computation or billing has
 * stopped after cancellation.
 */
public record ProviderAttemptObservation(
        int attemptNumber,
        Outcome outcome,
        Integer providerStatus,
        String providerRequestIdHash,
        AttemptReceipt.Usage usage,
        AttemptReceipt.UsageSource usageSource,
        long elapsedMs,
        ProviderTransportAttribution attribution) {

    /** Compatibility for hosts that cannot expose transport attribution. Never invent it. */
    public ProviderAttemptObservation(
            int attemptNumber,
            Outcome outcome,
            Integer providerStatus,
            String providerRequestIdHash,
            AttemptReceipt.Usage usage,
            AttemptReceipt.UsageSource usageSource,
            long elapsedMs) {
        this(
                attemptNumber,
                outcome,
                providerStatus,
                providerRequestIdHash,
                usage,
                usageSource,
                elapsedMs,
                null);
    }

    private static final Pattern SHA256 = Pattern.compile("[a-f0-9]{64}");

    public ProviderAttemptObservation {
        if (attemptNumber < 1) {
            throw new IllegalArgumentException("attemptNumber must be positive");
        }
        Objects.requireNonNull(outcome, "outcome");
        if (providerStatus != null && (providerStatus < 100 || providerStatus > 599)) {
            throw new IllegalArgumentException("providerStatus must be an HTTP status");
        }
        if (providerRequestIdHash != null && !SHA256.matcher(providerRequestIdHash).matches()) {
            throw new IllegalArgumentException("providerRequestIdHash must be lowercase sha256");
        }
        Objects.requireNonNull(usageSource, "usageSource");
        if (usageSource == AttemptReceipt.UsageSource.MISSING && usage != null) {
            throw new IllegalArgumentException("missing usage source cannot carry usage");
        }
        if (usageSource != AttemptReceipt.UsageSource.MISSING && usage == null) {
            throw new IllegalArgumentException("reported usage requires usage source and value");
        }
        if (elapsedMs < 0) {
            throw new IllegalArgumentException("elapsedMs cannot be negative");
        }
    }

    public enum Outcome {
        SUCCESS,
        FAILURE,
        CANCELLED
    }
}
