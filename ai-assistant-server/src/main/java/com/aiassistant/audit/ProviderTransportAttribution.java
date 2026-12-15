package com.aiassistant.audit;

import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Attribution of an actual client exchange, independent from configured display metadata. Provider
 * route names describe local routing; a response model is only an upstream declaration. Neither is
 * proof of a gateway's underlying vendor, model weights, delivery or billing.
 */
public record ProviderTransportAttribution(
        String attemptId,
        String providerRoute,
        AttemptReceipt.Protocol protocol,
        String endpointHash,
        String requestedModel,
        String responseReportedModel,
        ModelEvidence modelEvidence) {
    private static final Pattern HASH = Pattern.compile("[a-f0-9]{64}");
    private static final Pattern ROUTE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    private static final Pattern MODEL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:/@+-]{0,159}");

    public enum ModelEvidence {
        MISSING,
        REPORTED,
        CONFLICTING
    }

    public ProviderTransportAttribution {
        var id = UUID.fromString(Objects.requireNonNull(attemptId));
        if (!id.toString().equals(attemptId) || id.version() != 4 || id.variant() != 2)
            throw new IllegalArgumentException("attemptId must be a canonical UUID v4");
        if (providerRoute != null && !ROUTE.matcher(providerRoute).matches())
            throw new IllegalArgumentException("Invalid provider route identifier");
        Objects.requireNonNull(protocol);
        if (endpointHash == null || !HASH.matcher(endpointHash).matches())
            throw new IllegalArgumentException("endpointHash must be lowercase sha256");
        if (requestedModel != null && !MODEL.matcher(requestedModel).matches())
            throw new IllegalArgumentException("Invalid requested model identifier");
        if (responseReportedModel != null && !MODEL.matcher(responseReportedModel).matches())
            throw new IllegalArgumentException("Invalid response model identifier");
        Objects.requireNonNull(modelEvidence);
        if ((modelEvidence == ModelEvidence.REPORTED) != (responseReportedModel != null))
            throw new IllegalArgumentException("Reported model must match its evidence state");
    }
}
