package com.aiassistant.database;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

record SelectPlan(String sql, List<String> parameters) {
    static final int MAX_ROWS = 100;

    static SelectPlan compile(JsonNode plan, PgCatalog catalog, String schema) {
        fields(
                plan,
                "from",
                "joins",
                "preAggregates",
                "select",
                "filters",
                "having",
                "order",
                "limit");
        String from = text(plan, "from");
        if (!catalog.tables.containsKey(from)) throw invalid("未知来源表");
        var joined = new LinkedHashSet<String>();
        joined.add(from);
        var source = new StringBuilder(catalog.source(schema, from));
        var remaining = new ArrayList<PgCatalog.Relation>();
        for (var node : array(plan, "joins", 12)) {
            var rel = catalog.relations.get(node.textValue());
            if (rel == null) throw invalid("请使用目录中列出的外键编号，如 fk1");
            validateRelation(catalog, rel);
            remaining.add(rel);
        }
        var relations = List.copyOf(remaining);
        while (!remaining.isEmpty()) {
            var rel =
                    remaining.stream()
                            .filter(r -> joined.contains(r.child()) != joined.contains(r.parent()))
                            .findFirst()
                            .orElseThrow(() -> invalid("所选外键未形成连通的联表路径，或存在重复关系"));
            remaining.remove(rel);
            String next = joined.contains(rel.child()) ? rel.parent() : rel.child();
            joined.add(next);
            source.append(" JOIN ").append(catalog.source(schema, next)).append(" ON ");
            var conditions = new StringJoiner(" AND ");
            for (var pair : rel.columns())
                conditions.add(
                        qualified(rel.child(), pair.left())
                                + " = "
                                + qualified(rel.parent(), pair.right()));
            source.append(conditions);
        }
        Map<String, String> columns = new HashMap<>();
        Map<String, String> types = new HashMap<>();
        Map<String, String> grains = new HashMap<>();
        Map<String, String> measures = new HashMap<>();
        // Keep the actual owner alongside the quoted expression. A PostgreSQL
        // identifier can contain dots, so inferring it from a string prefix is unsafe.
        for (String t : joined) {
            for (var entry : catalog.tables.get(t).entrySet()) {
                String key = t + "." + entry.getKey();
                if (columns.put(key, qualified(t, entry.getKey())) != null)
                    throw invalid("字段标识不唯一");
                types.put(key, entry.getValue());
                grains.put(key, t);
                // A bare name is safe only when it is an exact, authorized field of the
                // sole source. Do not guess across joins, qualified identifiers or stages.
                String field = entry.getKey();
                if (joined.size() == 1
                        && !plan.has("preAggregates")
                        && !field.contains(".")
                        && !field.equals("*")
                        && !field.equalsIgnoreCase("COUNT(*)")) {
                    columns.put(field, columns.get(key));
                    types.put(field, entry.getValue());
                    grains.put(field, t);
                }
            }
        }
        var filterColumns = Map.copyOf(columns);
        var bindings = new ArrayList<String>();
        int[] filterCount = {0};
        for (var stage :
                PreAggregationCompiler.compile(plan, catalog, schema, joined, filterCount)) {
            source.append(stage.sql());
            bindings.addAll(stage.parameters());
            for (var entry : stage.types().entrySet()) {
                String key = stage.alias() + "." + entry.getKey();
                String aggregate = stage.aggregates().get(entry.getKey());
                String expr = qualified(stage.alias(), entry.getKey());
                if (aggregate.startsWith("COUNT")) expr = "COALESCE(" + expr + ", 0)";
                if (columns.put(key, expr) != null) throw invalid("字段标识不唯一");
                types.put(key, entry.getValue());
                grains.put(key, stage.parent());
                measures.put(key, aggregate);
            }
        }
        // Check the original filters before considering any aggregate repair.
        // A malformed or invisible condition must not become an unfiltered retry.
        var predicates = new StringJoiner(" AND ");
        for (String table : joined) guard(catalog, table, predicates, bindings);
        for (var f : array(plan, "filters", 16))
            predicates.add(predicate(f, filterColumns, bindings, filterCount));
        var output = new ResultColumns(plan, filterCount);
        for (var node : array(plan, "select", 20)) {
            fields(
                    node,
                    "column",
                    "aggregate",
                    "multiply",
                    "distinct",
                    "zeroIfNull",
                    "as",
                    "hidden");
            if (node.has("aggregate") && !node.get("aggregate").isTextual())
                throw invalid("聚合函数必须是文本");
            String agg = node.path("aggregate").asText("").toUpperCase(Locale.ROOT);
            String col = text(node, "column");
            if (agg.equals("COUNT")
                    && col.equalsIgnoreCase("COUNT(*)")
                    && joined.size() == 1
                    && !catalog.tables.get(from).containsKey(col)) col = "*";
            String expr = ("*".equals(col) && agg.equals("COUNT")) ? "*" : column(columns, col);
            if (node.has("distinct") && !node.get("distinct").isBoolean())
                throw invalid("distinct 必须是布尔值");
            boolean distinct = node.path("distinct").asBoolean(false);
            if (distinct && (!agg.equals("COUNT") || col.equals("*") || node.has("multiply")))
                throw invalid("仅支持单字段 COUNT DISTINCT，不能用 SUM DISTINCT 修复金额重复");
            if (node.has("zeroIfNull")
                    && (!agg.equals("SUM") || !node.get("zeroIfNull").isBoolean()))
                throw invalid("zeroIfNull 仅支持 SUM 的布尔选项");
            if (measures.containsKey(col)) {
                if (node.has("multiply")
                        || node.has("distinct")
                        || !Set.of("", "SUM", "MIN", "MAX").contains(agg))
                    throw invalid("预聚合输出仅支持原值或 SUM、MIN、MAX 汇总");
                if (agg.equals("SUM") && !Set.of("SUM", "COUNT").contains(measures.get(col)))
                    throw invalid("只可累加 SUM 和非去重 COUNT 预聚合输出");
                if (agg.isEmpty() && !preservesGrain(grains.get(col), joined, relations))
                    throw new AmbiguousAggregation();
            }
            if (node.has("multiply")) {
                String multiplier = text(node, "multiply");
                String other = column(columns, multiplier);
                if (measures.containsKey(multiplier)
                        || !numeric(types.get(col))
                        || !numeric(types.get(multiplier))) throw invalid("乘法仅支持原表中的数值字段");
                if (!grains.get(col).equals(grains.get(multiplier)))
                    throw new AmbiguousAggregation();
                expr = product(expr, types.get(col), other, types.get(multiplier));
            }
            if (!agg.isEmpty()) {
                if (!Set.of("COUNT", "SUM", "MIN", "MAX", "AVG").contains(agg))
                    throw invalid("不支持的聚合函数");
                if (Set.of("SUM", "AVG").contains(agg) && !numeric(types.get(col)))
                    throw invalid("SUM 和 AVG 只支持数值字段");
                if (Set.of("COUNT", "SUM", "AVG").contains(agg)
                        && !distinct
                        && (col.equals("*")
                                ? !relations.isEmpty()
                                : !preservesGrain(grains.get(col), joined, relations)))
                    throw new AmbiguousAggregation();
                expr = agg + "(" + (distinct ? "DISTINCT " : "") + expr + ")";
                // SUM of counts still represents a count, including an empty parent set.
                if (node.path("zeroIfNull").asBoolean(false)
                        || (agg.equals("SUM") && "COUNT".equals(measures.get(col))))
                    expr = "COALESCE(" + expr + ", '0')";
            }
            output.add(node, expr, !agg.isEmpty(), agg.equals("COUNT") || numeric(types.get(col)));
        }
        var sql =
                new StringBuilder("SELECT ")
                        .append(output.projection())
                        .append(" FROM ")
                        .append(source);
        if (predicates.length() > 0) sql.append(" WHERE ").append(predicates);
        output.appendGroupingAndOrder(sql, plan, bindings);
        var limit = plan.get("limit");
        if (limit != null
                && (!limit.isIntegralNumber() || !limit.canConvertToInt() || limit.intValue() < 1))
            throw invalid("行数无效");
        sql.append(" LIMIT ")
                .append(limit == null ? MAX_ROWS : Math.min(MAX_ROWS, limit.intValue()));
        return new SelectPlan(sql.toString(), List.copyOf(bindings));
    }

    static final class AmbiguousAggregation extends IllegalArgumentException {
        AmbiguousAggregation() {
            super("联表可能重复累计金额或数量。请按完整外键分别预聚合直接子表，或澄清要统计哪种记录。");
        }
    }

    private static void validateRelation(PgCatalog catalog, PgCatalog.Relation relation) {
        var child = catalog.tables.get(relation.child());
        var parent = catalog.tables.get(relation.parent());
        if (child == null
                || parent == null
                || relation.columns().isEmpty()
                || relation.columns().stream()
                        .anyMatch(
                                p ->
                                        !child.containsKey(p.left())
                                                || !parent.containsKey(p.right())))
            throw invalid("联表外键不完整");
    }

    static void guard(
            PgCatalog catalog, String table, StringJoiner predicates, List<String> bindings) {
        for (var guard : catalog.rowScope(table).entrySet()) {
            predicates.add(
                    "CAST("
                            + qualified(table, guard.getKey())
                            + " AS pg_catalog.text) COLLATE pg_catalog.\"C\" = ?");
            bindings.add(guard.getValue());
        }
    }

    static String predicate(
            JsonNode f, Map<String, String> columns, List<String> bindings, int[] count) {
        if (++count[0] > 64) throw invalid("筛选组合超出支持范围");
        fields(f, "column", "op", "value");
        String op = text(f, "op").toUpperCase(Locale.ROOT);
        if (!Set.of("=", "<>", "<", ">", "<=", ">=", "LIKE", "ILIKE").contains(op))
            throw invalid("不支持的筛选条件");
        JsonNode value = f.path("value");
        if (!(value.isTextual() || value.isNumber() || value.isBoolean())) throw invalid("筛选值无效");
        String binding = value.asText();
        if (value.isBigDecimal()) {
            var decimal = value.decimalValue();
            // Avoid a large allocation for a compact exponent. Keep plain integers
            // usable for PostgreSQL integer columns even when sent as 100.0.
            if (decimal.scale() < -500 || decimal.scale() > 500 || decimal.precision() > 500)
                throw invalid("筛选值无效");
            binding = decimal.toPlainString();
        }
        if (binding.length() > 500) throw invalid("筛选值无效");
        bindings.add(binding);
        return column(columns, text(f, "column")) + " " + op + " ?";
    }

    static String product(String left, String leftType, String right, String rightType) {
        // PostgreSQL evaluates the multiplication before SUM widens an integer.
        var integers = Set.of("smallint", "integer", "bigint", "int", "int2", "int4", "int8");
        if (integers.contains(normalizedType(leftType))
                && integers.contains(normalizedType(rightType)))
            left = "CAST(" + left + " AS pg_catalog.numeric)";
        return "(" + left + " * " + right + ")";
    }

    static boolean numeric(String type) {
        return Set.of(
                        "smallint",
                        "integer",
                        "bigint",
                        "int",
                        "int2",
                        "int4",
                        "int8",
                        "numeric",
                        "decimal",
                        "real",
                        "double precision",
                        "float4",
                        "float8")
                .contains(normalizedType(type));
    }

    private static String normalizedType(String type) {
        return type == null
                ? ""
                : type.toLowerCase(Locale.ROOT).replaceAll("\\([^)]*\\)", "").strip();
    }

    /** A FK child has at most one parent; walking to another child can multiply this grain. */
    private static boolean preservesGrain(
            String source, Set<String> joined, List<PgCatalog.Relation> relations) {
        var reached = new HashSet<String>();
        reached.add(source);
        boolean changed;
        do {
            changed = false;
            for (var relation : relations)
                if (reached.contains(relation.child()) && reached.add(relation.parent()))
                    changed = true;
        } while (changed);
        return reached.containsAll(joined);
    }

    static String qualified(String name, String member) {
        return PgCatalog.ident(name) + "." + PgCatalog.ident(member);
    }

    static String column(Map<String, String> columns, String key) {
        String col = columns.get(key);
        if (col == null) throw invalid("未知字段或缺少联表关系");
        return col;
    }

    static String text(JsonNode node, String key) {
        if (!node.path(key).isTextual() || node.get(key).textValue().isBlank())
            throw invalid("缺少 " + key);
        return node.get(key).textValue();
    }

    static Iterable<JsonNode> array(JsonNode node, String key, int max) {
        JsonNode a = node.get(key);
        if (a == null) return List.of();
        if (!a.isArray() || a.size() > max) throw invalid(key + " 超出支持范围");
        return a;
    }

    static void fields(JsonNode node, String... allowed) {
        if (!node.isObject()) throw invalid("需要 JSON 对象");
        var keys = Set.of(allowed);
        node.fieldNames()
                .forEachRemaining(
                        k -> {
                            if (!keys.contains(k)) throw invalid("不支持的查询属性");
                        });
    }

    static IllegalArgumentException invalid(String msg) {
        return new IllegalArgumentException("只读查询计划无效：" + msg);
    }
}
