package com.aiassistant.database;

import static com.aiassistant.database.SelectPlan.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Compiles bounded direct-child aggregates, each guaranteed to contribute at most one row per
 * complete FK parent key. Raw joins retain their own grain checks in {@link SelectPlan}.
 *
 * <p>Stage filters run before aggregation and can reference only that child. Outer filters run
 * after these joins and reference only raw joined tables. No predicates are inferred or moved.
 */
final class PreAggregationCompiler {
    private PreAggregationCompiler() {}

    record Stage(
            String alias,
            String parent,
            String sql,
            List<String> parameters,
            Map<String, String> types,
            Map<String, String> aggregates) {}

    static List<Stage> compile(
            JsonNode plan,
            PgCatalog catalog,
            String schema,
            Set<String> joined,
            int[] filterCount) {
        var stages = new ArrayList<Stage>();
        var aliases = new HashSet<String>();
        for (var node : array(plan, "preAggregates", 6)) {
            fields(node, "as", "relation", "type", "select", "filters");
            String alias = text(node, "as");
            validateAlias(alias);
            if (catalog.tables.containsKey(alias) || !aliases.add(alias))
                throw invalid("预聚合别名与表名冲突或重复");
            String type = node.has("type") ? text(node, "type").toUpperCase(Locale.ROOT) : "LEFT";
            if (!Set.of("LEFT", "INNER").contains(type)) throw invalid("预聚合仅支持 LEFT 或 INNER 联表");
            var relation = catalog.relations.get(text(node, "relation"));
            if (relation == null) throw invalid("预聚合必须使用目录中的外键编号");
            if (!joined.contains(relation.parent()) || joined.contains(relation.child()))
                throw invalid("预聚合只能将未联表的直接子表汇总到已联表的父表");
            if (relation.columns().isEmpty() || relation.columns().size() > 8)
                throw invalid("预聚合外键需要 1 到 8 个完整连接字段");
            var childTypes = catalog.tables.get(relation.child());
            var parentTypes = catalog.tables.get(relation.parent());
            if (childTypes == null || parentTypes == null) throw invalid("预聚合外键表不可见");
            var columns = new HashMap<String, String>();
            childTypes
                    .keySet()
                    .forEach(
                            name ->
                                    columns.put(
                                            relation.child() + "." + name,
                                            qualified(relation.child(), name)));
            var projections = new ArrayList<String>();
            var groups = new ArrayList<String>();
            var joinConditions = new StringJoiner(" AND ");
            int index = 0;
            for (var pair : relation.columns()) {
                if (!childTypes.containsKey(pair.left()) || !parentTypes.containsKey(pair.right()))
                    throw invalid("预聚合外键字段不可见");
                String key = "__key" + index++;
                String expression = qualified(relation.child(), pair.left());
                projections.add(expression + " AS " + PgCatalog.ident(key));
                groups.add(expression);
                joinConditions.add(
                        qualified(alias, key) + " = " + qualified(relation.parent(), pair.right()));
            }
            var outputTypes = new LinkedHashMap<String, String>();
            var aggregates = new LinkedHashMap<String, String>();
            for (var selection : array(node, "select", 12)) {
                fields(selection, "column", "aggregate", "multiply", "distinct", "as");
                String name = text(selection, "as");
                validateAlias(name);
                if (name.startsWith("__key") || outputTypes.containsKey(name))
                    throw invalid("预聚合输出别名重复或使用保留名称");
                String aggregate = text(selection, "aggregate").toUpperCase(Locale.ROOT);
                if (!Set.of("SUM", "COUNT", "MIN", "MAX").contains(aggregate))
                    throw invalid("预聚合仅支持 SUM、COUNT、MIN、MAX");
                String column = text(selection, "column");
                String expression =
                        column.equals("*") && aggregate.equals("COUNT")
                                ? "*"
                                : column(columns, column);
                String fieldType =
                        column.equals("*")
                                ? null
                                : childTypes.get(column.substring(relation.child().length() + 1));
                if (selection.has("distinct") && !selection.get("distinct").isBoolean())
                    throw invalid("distinct 必须是布尔值");
                boolean distinct = selection.path("distinct").asBoolean(false);
                if (distinct
                        && (!aggregate.equals("COUNT")
                                || column.equals("*")
                                || selection.has("multiply")))
                    throw invalid("预聚合 distinct 仅支持单字段 COUNT DISTINCT");
                if (selection.has("multiply")) {
                    String multiplier = text(selection, "multiply");
                    String multiplierExpression = column(columns, multiplier);
                    String multiplierType =
                            childTypes.get(multiplier.substring(relation.child().length() + 1));
                    if (!aggregate.equals("SUM") || !numeric(fieldType) || !numeric(multiplierType))
                        throw invalid("预聚合乘法仅支持 SUM 数值字段");
                    expression =
                            product(expression, fieldType, multiplierExpression, multiplierType);
                }
                if (aggregate.equals("SUM") && !numeric(fieldType))
                    throw invalid("预聚合 SUM 仅支持数值字段");
                projections.add(
                        aggregate
                                + "("
                                + (distinct ? "DISTINCT " : "")
                                + expression
                                + ") AS "
                                + PgCatalog.ident(name));
                outputTypes.put(name, aggregate.equals("COUNT") ? "bigint" : fieldType);
                aggregates.put(name, distinct ? "COUNT_DISTINCT" : aggregate);
            }
            if (outputTypes.isEmpty()) throw invalid("预聚合至少需要一个输出指标");
            var parameters = new ArrayList<String>();
            var predicates = new StringJoiner(" AND ");
            // Apply hidden scope here, before aggregation, even when the outer join is LEFT.
            guard(catalog, relation.child(), predicates, parameters);
            for (var filter : array(node, "filters", 16))
                predicates.add(predicate(filter, columns, parameters, filterCount));
            var sql =
                    new StringBuilder(
                                    type.equals("LEFT") ? " LEFT JOIN (SELECT " : " JOIN (SELECT ")
                            .append(String.join(", ", projections))
                            .append(" FROM ")
                            .append(catalog.source(schema, relation.child()));
            if (predicates.length() > 0) sql.append(" WHERE ").append(predicates);
            sql.append(" GROUP BY ")
                    .append(String.join(", ", groups))
                    .append(") AS ")
                    .append(PgCatalog.ident(alias))
                    .append(" ON ")
                    .append(joinConditions);
            stages.add(
                    new Stage(
                            alias,
                            relation.parent(),
                            sql.toString(),
                            List.copyOf(parameters),
                            Map.copyOf(outputTypes),
                            Map.copyOf(aggregates)));
        }
        return List.copyOf(stages);
    }

    static void validateAlias(String alias) {
        if (alias.getBytes(StandardCharsets.UTF_8).length > 63
                || !alias.matches("[\\p{L}_][\\p{L}\\p{N}_]*")) throw invalid("预聚合别名无效");
    }
}
