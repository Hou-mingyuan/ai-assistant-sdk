package com.aiassistant.knowledge;

/** Per-request applicability and optional source restriction. Neither can expand host access. */
public record KnowledgeApplicability(
        String asOf,
        Integer effectiveYear,
        KnowledgePolicy.Audience audience,
        boolean declaredAudienceRequired,
        KnowledgeDocumentRef document) {
    public KnowledgeApplicability(
            String asOf,
            Integer effectiveYear,
            KnowledgePolicy.Audience audience,
            boolean declaredAudienceRequired) {
        this(asOf, effectiveYear, audience, declaredAudienceRequired, null);
    }

    public KnowledgeApplicability within(KnowledgeDocumentRef selected) {
        java.util.Objects.requireNonNull(selected, "Document selection is required");
        if (document != null && !document.equals(selected))
            throw new IllegalArgumentException("Incompatible knowledge document selections");
        return new KnowledgeApplicability(
                asOf, effectiveYear, audience, declaredAudienceRequired, selected);
    }

    boolean dayOnly() {
        return effectiveYear == null && audience == null && document == null;
    }

    public KnowledgeApplicability(String asOf, Integer effectiveYear) {
        this(asOf, effectiveYear, null, false);
    }

    public KnowledgeApplicability(
            String asOf, Integer effectiveYear, KnowledgePolicy.Audience audience) {
        this(asOf, effectiveYear, audience, false);
    }

    public KnowledgeApplicability {
        if (asOf == null) {
            throw new IllegalArgumentException("Knowledge applicability requires an explicit day");
        }
        KnowledgePolicy.selectedAsOf(asOf);
        if (effectiveYear != null && (effectiveYear < 1 || effectiveYear > 9999)) {
            throw new IllegalArgumentException("Knowledge effective year must be in 1-9999");
        }
        if (declaredAudienceRequired && audience == null) {
            throw new IllegalArgumentException(
                    "Declared employee applicability requires an audience");
        }
    }

    public boolean applies(KnowledgePolicy policy) {
        if (policy == null) {
            return effectiveYear == null && acceptsAudience(null);
        }
        return acceptsAudience(policy)
                && policy.coversDayOf(this)
                && (effectiveYear == null
                        || Integer.parseInt(policy.effectiveFrom(), 0, 4, 10) == effectiveYear);
    }

    /** Legacy undeclared policies remain usable but cannot prove declared cohort coverage. */
    public boolean acceptsAudience(KnowledgePolicy policy) {
        if (declaredAudienceRequired && (policy == null || policy.audience() == null)) return false;
        return audience == null
                || audience == KnowledgePolicy.Audience.ALL
                || policy == null
                || policy.audience() == null
                || policy.audience() == KnowledgePolicy.Audience.ALL
                || policy.audience() == audience;
    }

    public static boolean overlappingAudiences(KnowledgePolicy left, KnowledgePolicy right) {
        return left.audience() == null
                || right.audience() == null
                || left.audience() == KnowledgePolicy.Audience.ALL
                || right.audience() == KnowledgePolicy.Audience.ALL
                || left.audience() == right.audience();
    }
}
