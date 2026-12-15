package com.aiassistant.audit;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Provider-neutral receipt for one model attempt.
 *
 * <p>This type is intentionally independent from {@link AuditEvent}. It can be emitted by a future
 * executor adapter without changing the existing audit contract. A receipt is immutable and
 * validates the invariants needed to account for retries, fallbacks, usage, and estimated cost.
 */
public record AttemptReceipt(
        String requestId,
        String taskId,
        String attemptId,
        int attemptNumber,
        AttemptKind attemptKind,
        String parentAttemptId,
        String provider,
        Protocol protocol,
        String model,
        String endpointHash,
        String providerRequestId,
        Integer providerStatus,
        Status status,
        Usage usage,
        UsageSource usageSource,
        PriceCard priceCard,
        Cost cost,
        Denominator denominator,
        Redaction redaction,
        Provenance provenance) {

    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9._:-]{1,160}");
    private static final Pattern SHA256 = Pattern.compile("[a-f0-9]{64}");
    private static final BigDecimal THOUSAND = BigDecimal.valueOf(1000);

    public AttemptReceipt {
        requireRequestId(requestId, "requestId");
        requireRequestId(taskId, "taskId");
        requireId(attemptId, "attemptId");
        if (attemptNumber < 1) throw new IllegalArgumentException("attemptNumber must be positive");
        Objects.requireNonNull(attemptKind, "attemptKind");
        Objects.requireNonNull(status, "status");
        requireId(provider, "provider");
        Objects.requireNonNull(protocol, "protocol");
        requireId(model, "model");
        if (endpointHash == null || !SHA256.matcher(endpointHash).matches())
            throw new IllegalArgumentException("endpointHash must be lowercase sha256");
        requireParent(attemptKind, attemptNumber, parentAttemptId);
        if (providerRequestId != null
                && (providerRequestId.isBlank() || providerRequestId.length() > 256))
            throw new IllegalArgumentException("providerRequestId must be at most 256 characters");
        if (providerStatus != null && (providerStatus < 100 || providerStatus > 599))
            throw new IllegalArgumentException("providerStatus must be an HTTP status");
        Objects.requireNonNull(usageSource, "usageSource");
        Objects.requireNonNull(denominator, "denominator");
        Objects.requireNonNull(redaction, "redaction");
        Objects.requireNonNull(provenance, "provenance");

        if (usageSource == UsageSource.MISSING && usage != null)
            throw new IllegalArgumentException("missing usage source cannot carry usage");
        if (usageSource != UsageSource.MISSING && usage == null)
            throw new IllegalArgumentException("reported usage requires a usage source and value");

        if (status == Status.SUCCESS) {
            if (providerRequestId == null || providerRequestId.isBlank())
                throw new IllegalArgumentException("success requires providerRequestId");
            if (providerStatus == null || providerStatus < 200 || providerStatus > 299)
                throw new IllegalArgumentException("success requires a 2xx providerStatus");
            if (usage == null || priceCard == null || cost == null)
                throw new IllegalArgumentException("success requires usage, priceCard, and cost");
        }
        boolean expectedFailure = status == Status.FAILURE;
        boolean expectedCancelled = status == Status.CANCELLED;
        if (denominator.countAsFailure() != expectedFailure)
            throw new IllegalArgumentException("failure denominator must match status");
        if (denominator.countAsCancelled() != expectedCancelled)
            throw new IllegalArgumentException("cancelled denominator must match status");
        if (usage != null && (priceCard == null || cost == null))
            throw new IllegalArgumentException("reported usage requires priceCard and cost");
        if (usage == null && (priceCard != null || cost != null))
            throw new IllegalArgumentException("priceCard and cost require usage");
        if (priceCard != null && cost != null) validateCost(usage, priceCard, cost);
    }

    public static Builder builder() {
        return new Builder();
    }

    private static void requireId(String value, String name) {
        if (value == null || !ID.matcher(value).matches())
            throw new IllegalArgumentException(name + " must be a non-blank identifier");
    }

    private static void requireRequestId(String value, String name) {
        if (value == null || !REQUEST_ID.matcher(value).matches())
            throw new IllegalArgumentException(
                    name + " must be a non-blank identifier of at most 128 characters");
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank())
            throw new IllegalArgumentException(name + " is required");
    }

    private static void requireParent(AttemptKind kind, int number, String parent) {
        if (kind == AttemptKind.INITIAL) {
            if (number != 1 || parent != null)
                throw new IllegalArgumentException(
                        "initial attempt must be number 1 without parent");
        } else if (number == 1 || parent == null || parent.isBlank()) {
            throw new IllegalArgumentException("retry/fallback attempt requires a parent");
        }
        if (parent != null) requireId(parent, "parentAttemptId");
    }

    private static void validateCost(Usage usage, PriceCard card, Cost receipt) {
        if (!card.currency().equals(receipt.currency()))
            throw new IllegalArgumentException("price card and cost currencies must match");
        if (usage == null) return;
        BigDecimal expected =
                card.inputPer1k()
                        .multiply(BigDecimal.valueOf(usage.inputTokens()).divide(THOUSAND))
                        .add(
                                card.outputPer1k()
                                        .multiply(
                                                BigDecimal.valueOf(usage.outputTokens())
                                                        .divide(THOUSAND)))
                        .setScale(6, RoundingMode.HALF_UP);
        if (receipt.amount().compareTo(expected) != 0)
            throw new IllegalArgumentException("cost does not match usage and price card");
    }

    public enum AttemptKind {
        INITIAL,
        RETRY,
        FALLBACK;

        public String wireValue() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    public enum Protocol {
        OPENAI_CHAT,
        OPENAI_RESPONSES,
        ANTHROPIC_MESSAGES,
        GEMINI_GENERATE_CONTENT,
        RELAY;

        public String wireValue() {
            return switch (this) {
                case OPENAI_CHAT -> "openai-chat";
                case OPENAI_RESPONSES -> "openai-responses";
                case ANTHROPIC_MESSAGES -> "anthropic-messages";
                case GEMINI_GENERATE_CONTENT -> "gemini-generate-content";
                case RELAY -> "relay";
            };
        }

        public static Protocol fromWireValue(String value) {
            for (Protocol protocol : values()) {
                if (protocol.wireValue().equals(value)) return protocol;
            }
            throw new IllegalArgumentException("unsupported protocol: " + value);
        }
    }

    public enum Status {
        SUCCESS,
        FAILURE,
        CANCELLED;

        public String wireValue() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    public enum UsageSource {
        PROVIDER,
        ESTIMATED,
        MISSING;

        public String wireValue() {
            return name();
        }
    }

    public record Usage(int inputTokens, int outputTokens, int totalTokens) {
        public Usage {
            if (inputTokens < 0 || outputTokens < 0 || totalTokens < 0)
                throw new IllegalArgumentException("token counts cannot be negative");
            if ((long) inputTokens + outputTokens != totalTokens)
                throw new IllegalArgumentException(
                        "totalTokens must equal inputTokens + outputTokens");
        }
    }

    public record PriceCard(
            String id,
            String version,
            String currency,
            BigDecimal inputPer1k,
            BigDecimal outputPer1k) {
        public PriceCard {
            requireText(id, "priceCard.id");
            requireText(version, "priceCard.version");
            if (!"USD".equals(currency))
                throw new IllegalArgumentException("priceCard.currency must be USD");
            requireRate(inputPer1k, "priceCard.inputPer1k");
            requireRate(outputPer1k, "priceCard.outputPer1k");
        }

        private static void requireRate(BigDecimal value, String name) {
            if (value == null || value.signum() < 0)
                throw new IllegalArgumentException(name + " must be finite and non-negative");
            if (value.scale() > 12)
                throw new IllegalArgumentException(
                        name + " must contain at most 12 fractional digits");
            String plain = value.toPlainString();
            int dot = plain.indexOf('.');
            if (dot >= 0 && plain.length() - dot - 1 < 1)
                throw new IllegalArgumentException(
                        name + " must contain between 1 and 12 fractional digits");
        }
    }

    public record Cost(BigDecimal amount, String currency, String calculationVersion) {
        public Cost {
            if (amount == null || amount.signum() < 0 || amount.scale() != 6)
                throw new IllegalArgumentException("cost.amount must be non-negative with scale 6");
            if (!"USD".equals(currency))
                throw new IllegalArgumentException("cost.currency must be USD");
            if (!"tokens-per-1k-v1".equals(calculationVersion))
                throw new IllegalArgumentException(
                        "cost.calculationVersion must be tokens-per-1k-v1");
        }
    }

    public record Denominator(boolean eligible, boolean countAsFailure, boolean countAsCancelled) {}

    public record Redaction(
            boolean sanitized, boolean rawPromptIncluded, boolean rawCredentialIncluded) {
        public Redaction {
            if (!sanitized || rawPromptIncluded || rawCredentialIncluded)
                throw new IllegalArgumentException(
                        "receipt must be sanitized and exclude raw prompt/credentials");
        }
    }

    public record Provenance(String source, Instant recordedAt, String environmentId) {
        public Provenance {
            if (!"synthetic".equals(source) && !"approved-business-run".equals(source))
                throw new IllegalArgumentException("provenance.source is unsupported");
            Objects.requireNonNull(recordedAt, "provenance.recordedAt");
            requireText(environmentId, "provenance.environmentId");
        }
    }

    /** Small fluent builder for adapters that construct receipts incrementally. */
    public static final class Builder {
        private String requestId;
        private String taskId;
        private String attemptId;
        private int attemptNumber;
        private AttemptKind attemptKind;
        private String parentAttemptId;
        private String provider;
        private Protocol protocol;
        private String model;
        private String endpointHash;
        private String providerRequestId;
        private Integer providerStatus;
        private Status status;
        private Usage usage;
        private UsageSource usageSource;
        private PriceCard priceCard;
        private Cost cost;
        private Denominator denominator;
        private Redaction redaction;
        private Provenance provenance;

        public Builder requestId(String value) {
            requestId = value;
            return this;
        }

        public Builder taskId(String value) {
            taskId = value;
            return this;
        }

        public Builder attemptId(String value) {
            attemptId = value;
            return this;
        }

        public Builder attemptNumber(int value) {
            attemptNumber = value;
            return this;
        }

        public Builder attemptKind(AttemptKind value) {
            attemptKind = value;
            return this;
        }

        public Builder parentAttemptId(String value) {
            parentAttemptId = value;
            return this;
        }

        public Builder provider(String value) {
            provider = value;
            return this;
        }

        public Builder protocol(Protocol value) {
            protocol = value;
            return this;
        }

        public Builder model(String value) {
            model = value;
            return this;
        }

        public Builder endpointHash(String value) {
            endpointHash = value;
            return this;
        }

        public Builder providerRequestId(String value) {
            providerRequestId = value;
            return this;
        }

        public Builder providerStatus(Integer value) {
            providerStatus = value;
            return this;
        }

        public Builder status(Status value) {
            status = value;
            return this;
        }

        public Builder usage(Usage value) {
            usage = value;
            return this;
        }

        public Builder usageSource(UsageSource value) {
            usageSource = value;
            return this;
        }

        public Builder priceCard(PriceCard value) {
            priceCard = value;
            return this;
        }

        public Builder cost(Cost value) {
            cost = value;
            return this;
        }

        public Builder denominator(Denominator value) {
            denominator = value;
            return this;
        }

        public Builder redaction(Redaction value) {
            redaction = value;
            return this;
        }

        public Builder provenance(Provenance value) {
            provenance = value;
            return this;
        }

        public AttemptReceipt build() {
            return new AttemptReceipt(
                    requestId,
                    taskId,
                    attemptId,
                    attemptNumber,
                    attemptKind,
                    parentAttemptId,
                    provider,
                    protocol,
                    model,
                    endpointHash,
                    providerRequestId,
                    providerStatus,
                    status,
                    usage,
                    usageSource,
                    priceCard,
                    cost,
                    denominator,
                    redaction,
                    provenance);
        }
    }
}
