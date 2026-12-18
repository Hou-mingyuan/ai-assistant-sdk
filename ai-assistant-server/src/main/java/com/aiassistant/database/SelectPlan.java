package com.aiassistant.database;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

record SelectPlan(String sql, List<String> parameters) {
    static final int MAX_ROWS = 100;

    static SelectPlan compile(JsonNode plan, PgCatalog catalog, String schema) {
        fields(plan, "from", "joins", "select", "filters", "order", "limit");
        String from = text(plan, "from");
        if (!catalog.tables.containsKey(from)) throw invalid("未知来源表");
        var joined = new LinkedHashSet<String>();
        joined.add(from);
        var source = new StringBuilder(qualified(schema, from));
        var remaining = new ArrayList<PgCatalog.Relation>();
        for (var node : array(plan, "joins", 12)) {
            var rel = catalog.relations.get(node.asText());
            if (rel == null) throw invalid("请使用目录中列出的外键编号，如 fk1");
            remaining.add(rel);
        }
        while (!remaining.isEmpty()) {
            var rel =
                    remaining.stream()
                            .filter(r -> joined.contains(r.child()) != joined.contains(r.parent()))
                            .findFirst()
                            .orElseThrow(() -> invalid("所选外键未形成连通的联表路径，或存在重复关系"));
            remaining.remove(rel);
            String next = joined.contains(rel.child()) ? rel.parent() : rel.child();
            joined.add(next);
            source.append(" JOIN ").append(qualified(schema, next)).append(" ON ");
            var conditions = new StringJoiner(" AND ");
            for (var pair : rel.columns())
                conditions.add(
                        qualified(rel.child(), pair.left())
                                + " = "
                                + qualified(rel.parent(), pair.right()));
            source.append(conditions);
        }
        Map<String, String> columns = new HashMap<>();
        for (String t : joined)
            for (String c : catalog.tables.get(t).keySet())
                if (columns.put(t + "." + c, qualified(t, c)) != null) throw invalid("字段标识不唯一");
        var projections = new ArrayList<String>();
        var groups = new ArrayList<String>();
        var aliases = new HashSet<String>();
        boolean aggregates = false;
        for (var node : array(plan, "select", 20)) {
            fields(node, "column", "aggregate", "multiply", "as");
            String alias = text(node, "as");
            if (alias.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 63
                    || !alias.matches("[\\p{L}_][\\p{L}\\p{N}_]*")
                    || !aliases.add(alias)) throw invalid("输出列别名无效或重复");
            String agg = node.path("aggregate").asText("").toUpperCase(Locale.ROOT);
            String col = text(node, "column");
            String expr = ("*".equals(col) && agg.equals("COUNT")) ? "*" : column(columns, col);
            if (node.has("multiply"))
                expr =
                        "("
                                + column(columns, col)
                                + " * "
                                + column(columns, text(node, "multiply"))
                                + ")";
            if (!agg.isEmpty()) {
                if (!Set.of("COUNT", "SUM", "MIN", "MAX", "AVG").contains(agg))
                    throw invalid("不支持的聚合函数");
                expr = agg + "(" + expr + ")";
                aggregates = true;
            } else groups.add(expr);
            projections.add(expr + " AS " + PgCatalog.ident(alias));
        }
        if (projections.isEmpty()) throw invalid("至少需要一个输出列");
        var sql =
                new StringBuilder("SELECT ")
                        .append(String.join(", ", projections))
                        .append(" FROM ")
                        .append(source);
        var bindings = new ArrayList<String>();
        var predicates = new StringJoiner(" AND ");
        // A plan can omit or contradict the requested scope. Bind every participating
        // table independently, before a COUNT/SUM and independently of model filters.
        for (String table : joined) {
            for (var guard : catalog.rowScope(table).entrySet()) {
                predicates.add(
                        "CAST("
                                + qualified(table, guard.getKey())
                                + " AS pg_catalog.text) COLLATE pg_catalog.\"C\" = ?");
                bindings.add(guard.getValue());
            }
        }
        for (var f : array(plan, "filters", 16)) {
            fields(f, "column", "op", "value");
            String op = text(f, "op").toUpperCase(Locale.ROOT);
            if (!Set.of("=", "<>", "<", ">", "<=", ">=", "LIKE", "ILIKE").contains(op))
                throw invalid("不支持的筛选条件");
            JsonNode value = f.path("value");
            if (!(value.isTextual() || value.isNumber() || value.isBoolean())
                    || value.asText().length() > 500) throw invalid("筛选值无效");
            predicates.add(column(columns, text(f, "column")) + " " + op + " ?");
            bindings.add(value.asText());
        }
        if (predicates.length() > 0) sql.append(" WHERE ").append(predicates);
        if (aggregates && !groups.isEmpty())
            sql.append(" GROUP BY ").append(String.join(", ", groups));
        var order = new StringJoiner(", ");
        for (var item : array(plan, "order", 8)) {
            fields(item, "as", "direction");
            String alias = text(item, "as"), dir = text(item, "direction").toUpperCase(Locale.ROOT);
            if (!aliases.contains(alias) || !Set.of("ASC", "DESC").contains(dir))
                throw invalid("排序列或方向无效");
            order.add(PgCatalog.ident(alias) + " " + dir);
        }
        if (order.length() > 0) sql.append(" ORDER BY ").append(order);
        var limit = plan.get("limit");
        if (limit != null
                && (!limit.isIntegralNumber() || !limit.canConvertToInt() || limit.intValue() < 1))
            throw invalid("行数无效");
        sql.append(" LIMIT ")
                .append(limit == null ? MAX_ROWS : Math.min(MAX_ROWS, limit.intValue()));
        return new SelectPlan(sql.toString(), List.copyOf(bindings));
    }

    private static String qualified(String name, String member) {
        return PgCatalog.ident(name) + "." + PgCatalog.ident(member);
    }

    private static String column(Map<String, String> columns, String key) {
        String col = columns.get(key);
        if (col == null) throw invalid("未知字段或缺少联表关系");
        return col;
    }

    private static String text(JsonNode node, String key) {
        if (!node.path(key).isTextual() || node.get(key).textValue().isBlank())
            throw invalid("缺少 " + key);
        return node.get(key).textValue();
    }

    private static Iterable<JsonNode> array(JsonNode node, String key, int max) {
        JsonNode a = node.get(key);
        if (a == null) return List.of();
        if (!a.isArray() || a.size() > max) throw invalid(key + " 超出支持范围");
        return a;
    }

    private static void fields(JsonNode node, String... allowed) {
        if (!node.isObject()) throw invalid("需要 JSON 对象");
        var keys = Set.of(allowed);
        node.fieldNames()
                .forEachRemaining(
                        k -> {
                            if (!keys.contains(k)) throw invalid("不支持的查询属性");
                        });
    }

    private static IllegalArgumentException invalid(String msg) {
        return new IllegalArgumentException("只读查询计划无效：" + msg);
    }
}
