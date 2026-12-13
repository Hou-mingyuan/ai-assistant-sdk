package com.aiassistant.knowledge;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonValue;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.regex.Pattern;

/**
 * Declared policy applicability; storage versions and upload timestamps do not imply these dates.
 */
public record KnowledgePolicy(
        String key,
        String effectiveFrom,
        String effectiveUntil,
        @JsonInclude(JsonInclude.Include.NON_NULL) Audience audience) {
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_.:-]{1,128}");
    private static final Pattern DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");

    /** ALL declares applicability to both supported employee cohorts, not arbitrary persons. */
    public enum Audience {
        PROBATION("probation"),
        PERMANENT("permanent"),
        ALL("all");

        private final String value;

        Audience(String value) {
            this.value = value;
        }

        @JsonValue
        public String value() {
            return value;
        }

        @JsonCreator
        public static Audience parse(String value) {
            if (value == null) return null;
            for (var audience : values()) {
                if (audience.value.equals(value)) return audience;
            }
            throw new IllegalArgumentException("Invalid knowledge policy audience");
        }
    }

    public KnowledgePolicy(String key, String effectiveFrom, String effectiveUntil) {
        this(key, effectiveFrom, effectiveUntil, null);
    }

    public KnowledgePolicy {
        if (key == null || !KEY.matcher(key).matches()) {
            throw new IllegalArgumentException(
                    "Knowledge policy key must contain 1-128 ASCII identifier characters");
        }
        LocalDate from = date(effectiveFrom);
        if (effectiveUntil != null && !date(effectiveUntil).isAfter(from)) {
            throw new IllegalArgumentException(
                    "Knowledge policy effectiveUntil must be after effectiveFrom");
        }
    }

    /** Resolve an omitted query date once in UTC; explicit values must already be canonical. */
    public static String selectedAsOf(String value) {
        return value == null ? LocalDate.now(ZoneOffset.UTC).toString() : date(value).toString();
    }

    /** Inclusive start and exclusive end; a null end means no declared expiration date. */
    public boolean applies(String canonicalDate) {
        date(canonicalDate);
        return containsCanonicalDay(canonicalDate);
    }

    boolean coversDayOf(KnowledgeApplicability selection) {
        return containsCanonicalDay(selection.asOf());
    }

    private boolean containsCanonicalDay(String day) {
        // All three endpoints have already passed the fixed-width ASCII YYYY-MM-DD
        // calendar check. Their lexical order is exactly their chronological order.
        return day.compareTo(effectiveFrom) >= 0
                && (effectiveUntil == null || day.compareTo(effectiveUntil) < 0);
    }

    /** Omitted declarations never erase an existing audience during a legacy replacement. */
    public static KnowledgePolicy replacement(KnowledgePolicy previous, KnowledgePolicy requested) {
        if (requested == null) return previous;
        if (requested.audience() != null || previous == null || previous.audience() == null) {
            return requested;
        }
        return new KnowledgePolicy(
                requested.key(),
                requested.effectiveFrom(),
                requested.effectiveUntil(),
                previous.audience());
    }

    private static LocalDate date(String value) {
        if (value == null || !DATE.matcher(value).matches()) throw invalidDate();
        try {
            LocalDate parsed = LocalDate.parse(value, DateTimeFormatter.ISO_LOCAL_DATE);
            if (parsed.getYear() < 1 || parsed.getYear() > 9999) throw invalidDate();
            return parsed;
        } catch (DateTimeException ex) {
            throw invalidDate();
        }
    }

    private static IllegalArgumentException invalidDate() {
        return new IllegalArgumentException(
                "Knowledge policy dates must use canonical YYYY-MM-DD in years 0001-9999");
    }
}
