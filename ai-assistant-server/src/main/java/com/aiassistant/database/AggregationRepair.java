package com.aiassistant.database;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.HashMap;

/** Fail closed if the planner removes a requested total or condition to get past a grain check. */
final class AggregationRepair {
    private AggregationRepair() {}

    // Label, type or shape validation may fail before a repeated measure is reached.
    // Never route a failed joined aggregate through the generic free-form retry.
    static boolean needsReview(JsonNode plan) {
        if (plan.has("preAggregates")) return true;
        if (!plan.has("joins")) return false;
        if (!plan.get("joins").isArray() || !plan.path("select").isArray()) return true;
        if (plan.get("joins").isEmpty()) return false;
        for (var item : plan.get("select"))
            if (item.has("aggregate") || item.has("multiply")) return true;
        return false;
    }

    // Limit automatic repair to replacing raw child joins, never reinterpret a nested plan.
    static boolean canRetry(JsonNode previous) {
        if (previous.path("joins").isEmpty() || previous.has("preAggregates")) return false;
        // Jackson iterates scalar nodes as empty collections. Never interpret a
        // malformed filter as the absence of one, even if validation order changes.
        if (previous.has("filters") && !previous.get("filters").isArray()) return false;
        if (previous.has("having") && !previous.get("having").isArray()) return false;
        // A joined row is neither an order nor a receipt. There is no safe way
        // to deduce which entity a COUNT(*) was intended to count.
        for (var item : previous.path("select"))
            if ("*".equals(item.path("column").asText())) return false;
        return true;
    }

    // The candidate has already been compiled against the current authorization.
    static boolean preservesRequest(JsonNode previous, JsonNode candidate) {
        if (!canRetry(previous)
                || !previous.path("from").equals(candidate.path("from"))
                || !previous.path("having").equals(candidate.path("having"))
                || !previous.path("order").equals(candidate.path("order"))
                || !previous.path("limit").equals(candidate.path("limit"))) return false;
        var relations = new ArrayList<JsonNode>();
        previous.path("joins").forEach(relations::add);
        for (var join : candidate.path("joins")) if (!relations.remove(join)) return false;
        var filters = new ArrayList<JsonNode>();
        previous.path("filters").forEach(filters::add);
        for (var filter : candidate.path("filters")) if (!filters.remove(filter)) return false;
        var measures = new HashMap<String, JsonNode>();
        for (var stage : candidate.path("preAggregates")) {
            if (!relations.remove(stage.path("relation"))) return false;
            // The original INNER join requires a matching, accessible child
            // even in the absence of an explicit child filter.
            if (!"INNER".equalsIgnoreCase(stage.path("type").asText())) return false;
            for (var filter : stage.path("filters")) if (!filters.remove(filter)) return false;
            for (var item : stage.path("select"))
                measures.put(stage.path("as").asText() + "." + item.path("as").asText(), item);
        }
        if (!relations.isEmpty() || !filters.isEmpty()) return false;
        var before = previous.path("select");
        var after = candidate.path("select");
        if (!before.isArray() || before.size() != after.size()) return false;
        for (int i = 0; i < before.size(); i++) {
            var original = before.path(i);
            var output = after.path(i);
            if (!original.isObject() || !original.path("as").equals(output.path("as")))
                return false;
            var field = output.path("column").asText();
            ObjectNode normalized = output.deepCopy();
            var child = measures.get(field);
            if (child != null) {
                if (!"SUM".equalsIgnoreCase(output.path("aggregate").asText())) return false;
                normalized = child.deepCopy();
                normalized.set("as", output.get("as"));
                if (output.has("zeroIfNull"))
                    normalized.set("zeroIfNull", output.get("zeroIfNull"));
                if (output.has("hidden")) normalized.set("hidden", output.get("hidden"));
            }
            // A declared zero for a missing sum changes NULL semantics. Let the
            // caller request it explicitly, not infer it in a correction.
            if (!original.equals(normalized)) return false;
        }
        return true;
    }
}
