package com.aiassistant.service.llm;

import com.aiassistant.audit.AttemptReceipt;
import com.aiassistant.audit.ProviderTransportAttribution;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/** Per-exchange, bounded metadata only. Does not retain the request URI or response tree. */
final class ProviderAttemptTracker {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern ROUTE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    private static final Pattern MODEL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:/@+-]{0,159}");

    private record Model(String value, boolean conflicting) {}

    private final String attemptId = UUID.randomUUID().toString();
    private final String route;
    private final AttemptReceipt.Protocol protocol;
    private final String requestedModel;
    private final AtomicReference<Model> reported = new AtomicReference<>(new Model(null, false));
    private volatile String endpointHash;

    ProviderAttemptTracker(
            String providerRoute, AttemptReceipt.Protocol protocol, String requestedModel) {
        this.route = identifier(providerRoute, ROUTE);
        this.protocol = java.util.Objects.requireNonNull(protocol);
        this.requestedModel = identifier(requestedModel, MODEL);
    }

    /**
     * Called after SDK guards pass, immediately before next.exchange; not proof of peer receipt.
     */
    void dispatched(URI endpoint) {
        try {
            String host = endpoint.getHost();
            if (host == null || endpoint.getScheme() == null) return;
            String path = endpoint.getRawPath();
            // Exclude query, userinfo and fragment, which may contain per-request credentials.
            String canonical =
                    URI.create(
                                    endpoint.getScheme().toLowerCase(Locale.ROOT)
                                            + "://"
                                            + host.toLowerCase(Locale.ROOT)
                                            + (endpoint.getPort() < 0
                                                    ? ""
                                                    : ":" + endpoint.getPort())
                                            + (path == null || path.isEmpty() ? "/" : path))
                            .normalize()
                            .toASCIIString();
            endpointHash =
                    HexFormat.of()
                            .formatHex(
                                    MessageDigest.getInstance("SHA-256")
                                            .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception unavailableMetadata) {
            // Optional attribution must not replace the actual exchange outcome.
        }
    }

    void response(String json) {
        if (json == null || json.isBlank()) return;
        try {
            response(JSON.readTree(json));
        } catch (Exception unavailableMetadata) {
            /* optional */
        }
    }

    void response(JsonNode root) {
        if (root == null) return;
        if (protocol == AttemptReceipt.Protocol.OPENAI_RESPONSES) {
            model(root.path("model"));
            model(root.path("response").path("model"));
            return;
        }
        if (protocol == AttemptReceipt.Protocol.ANTHROPIC_MESSAGES) {
            model(root.path("model"));
            model(root.path("message").path("model"));
            return;
        }
        JsonNode value =
                switch (protocol) {
                    case GEMINI_GENERATE_CONTENT -> root.path("modelVersion");
                    default -> root.path("model");
                };
        model(value);
    }

    private void model(JsonNode value) {
        String candidate = value.isTextual() ? identifier(value.textValue(), MODEL) : null;
        if (candidate == null) return;
        reported.updateAndGet(
                old ->
                        old.conflicting() || old.value() != null && !old.value().equals(candidate)
                                ? new Model(null, true)
                                : new Model(candidate, false));
    }

    ProviderTransportAttribution snapshot() {
        String hash = endpointHash;
        if (hash == null) return null;
        Model model = reported.get();
        return new ProviderTransportAttribution(
                attemptId,
                route,
                protocol,
                hash,
                requestedModel,
                model.value(),
                model.conflicting()
                        ? ProviderTransportAttribution.ModelEvidence.CONFLICTING
                        : model.value() == null
                                ? ProviderTransportAttribution.ModelEvidence.MISSING
                                : ProviderTransportAttribution.ModelEvidence.REPORTED);
    }

    private static String identifier(String value, Pattern pattern) {
        return value != null && pattern.matcher(value).matches() ? value : null;
    }
}
