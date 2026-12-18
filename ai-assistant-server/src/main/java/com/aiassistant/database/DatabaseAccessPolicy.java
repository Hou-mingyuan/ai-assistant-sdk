package com.aiassistant.database;

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Resolve a live grant from a verified host identity. No request headers, chat contents or
 * client-supplied session identifiers are passed to the policy. Returning null denies access.
 * Called again at each external boundary. A change in either revision or grants cancels the query.
 */
@FunctionalInterface
public interface DatabaseAccessPolicy {
    Grant resolve(Subject subject);

    /** A policy bean always receives an authenticated user. */
    record Subject(String tenantId, String userId) {
        public Subject {
            validate(tenantId);
            validate(userId);
        }

        @Override
        public String toString() {
            return "DatabaseSubject[redacted]";
        }
    }

    /** A table allow-list. Revision should change when host permissions change. */
    record Grant(String revision, Map<String, Table> tables) {
        public Grant {
            validate(revision);
            tables = Map.copyOf(tables);
            if (tables.isEmpty())
                throw new IllegalArgumentException("Database grant needs a table");
            tables.keySet().forEach(DatabaseAccessPolicy::validate);
        }

        @Override
        public String toString() {
            return "DatabaseGrant[redacted]";
        }
    }

    /**
     * columns are the only names that may be seen or used by the planner. rowEquals is an
     * additional conjunction for this table, including when joined or aggregated. Its keys need not
     * be public columns. Values are exact text identifiers, not expressions.
     */
    record Table(Set<String> columns, Map<String, String> rowEquals) {
        public Table {
            columns = Set.copyOf(columns);
            rowEquals = Collections.unmodifiableMap(new TreeMap<>(rowEquals));
            if (columns.isEmpty() || rowEquals.isEmpty() || rowEquals.size() > 16)
                throw new IllegalArgumentException("Database grants need columns and a row scope");
            columns.forEach(DatabaseAccessPolicy::validate);
            rowEquals.forEach(
                    (name, value) -> {
                        validate(name);
                        validate(value);
                    });
        }

        @Override
        public String toString() {
            return "DatabaseTable[redacted]";
        }
    }

    private static void validate(String value) {
        if (value == null
                || value.isBlank()
                || value.length() > 256
                || value.codePoints()
                        .anyMatch(
                                c ->
                                        Character.isISOControl(c)
                                                || (c >= Character.MIN_SURROGATE
                                                        && c <= Character.MAX_SURROGATE)))
            throw new IllegalArgumentException("Invalid database access identifier");
    }
}
