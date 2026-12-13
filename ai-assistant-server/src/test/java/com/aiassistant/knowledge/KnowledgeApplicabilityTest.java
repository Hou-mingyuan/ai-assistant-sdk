package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class KnowledgeApplicabilityTest {
    @Test
    void policyAndValidatedSelectionAgreeWithCalendarAcrossYearAndLeapDayBoundaries() {
        var days =
                List.of(
                        "0001-01-01",
                        "0099-12-31",
                        "0100-01-01",
                        "1900-02-28",
                        "1900-03-01",
                        "2000-02-28",
                        "2000-02-29",
                        "2000-03-01",
                        "2024-12-31",
                        "2025-01-01",
                        "9999-12-31");
        for (int start = 0; start < days.size(); start++) {
            for (int end = start + 1; end <= days.size(); end++) {
                var from = LocalDate.parse(days.get(start));
                var until = end == days.size() ? null : LocalDate.parse(days.get(end));
                var policy =
                        new KnowledgePolicy(
                                "test", from.toString(), until == null ? null : until.toString());
                for (var text : days) {
                    var day = LocalDate.parse(text);
                    boolean expected =
                            !day.isBefore(from) && (until == null || day.isBefore(until));
                    assertEquals(expected, policy.applies(text));
                    assertEquals(expected, new KnowledgeApplicability(text, null).applies(policy));
                }
            }
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "2025-7-01", "2025-02-29", "0000-01-01", "10000-01-01"})
    void requiresAnExplicitCanonicalGregorianDay(String day) {
        assertThrows(IllegalArgumentException.class, () -> new KnowledgeApplicability(day, null));
    }

    @ParameterizedTest
    @ValueSource(ints = {Integer.MIN_VALUE, 0, 10000, Integer.MAX_VALUE})
    void rejectsAnInvalidEffectiveStartYear(int year) {
        assertThrows(
                IllegalArgumentException.class,
                () -> new KnowledgeApplicability("2025-07-01", year));
    }

    @Test
    void plainDayAcceptsLegacyButStillUsesInclusiveStartAndExclusiveEnd() {
        var selected = new KnowledgeApplicability("2025-07-01", null);
        assertTrue(selected.applies(null));
        assertTrue(selected.applies(new KnowledgePolicy("travel", "2025-07-01", "2025-07-02")));
        assertFalse(selected.applies(new KnowledgePolicy("travel", "2025-01-01", "2025-07-01")));
        assertFalse(selected.applies(new KnowledgePolicy("travel", "2025-07-02", null)));
    }

    @Test
    void effectiveYearRejectsLegacyPriorYearAndFuturePoliciesEvenWhenTheyShareWords() {
        var selected = new KnowledgeApplicability("2025-07-01", 2025);
        assertFalse(selected.applies(null));
        assertFalse(selected.applies(new KnowledgePolicy("old", "2024-01-01", null)));
        assertFalse(selected.applies(new KnowledgePolicy("future", "2025-07-02", null)));
        assertFalse(selected.applies(new KnowledgePolicy("expired", "2025-01-01", "2025-07-01")));
        assertTrue(selected.applies(new KnowledgePolicy("new", "2025-07-01", null)));
    }

    @Test
    void supportsTheDeclaredYearBoundariesWithoutInventingAJanuaryFirstQuery() {
        assertTrue(
                new KnowledgeApplicability("0001-12-31", 1)
                        .applies(new KnowledgePolicy("first", "0001-03-01", null)));
        assertTrue(
                new KnowledgeApplicability("9999-12-31", 9999)
                        .applies(new KnowledgePolicy("last", "9999-12-30", null)));
    }
}
