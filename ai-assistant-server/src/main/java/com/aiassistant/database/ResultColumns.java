package com.aiassistant.database;

import static com.aiassistant.database.SelectPlan.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Projection metadata for a single validated plan. References resolve only to compiled expressions.
 */
final class ResultColumns {
    private static final Set<String> COMPARISONS = Set.of("=", "<>", "<", "<=", ">", ">=");

    private record Column(String expression, boolean aggregate, boolean numeric, boolean hidden) {}

    private record Threshold(String label, String operator, String value) {}

    private final List<Threshold> conditions = new ArrayList<>();

    private final Map<String, Column> byLabel = new LinkedHashMap<>();
    private final List<String> visible = new ArrayList<>();
    private final List<String> groups = new ArrayList<>();
    private final Set<String> used = new HashSet<>();
    private boolean aggregated;

    ResultColumns(JsonNode plan, int[] filterCount) {
        // Check the shape before a joined amount can trigger an automatic repair.
        for (var condition : array(plan, "having", 8)) {
            if (++filterCount[0] > 64) throw invalid("筛选组合超出支持范围");
            fields(condition, "as", "op", "value");
            String label = text(condition, "as");
            String op = text(condition, "op");
            if (!COMPARISONS.contains(op)) throw invalid("不支持的汇总比较条件");
            conditions.add(new Threshold(label, op, threshold(condition.path("value"))));
        }
    }

    void add(JsonNode output, String expression, boolean aggregate, boolean numeric) {
        String label = text(output, "as");
        if (label.getBytes(StandardCharsets.UTF_8).length > 63
                || !label.matches(
                        "[\\p{L}_][\\p{L}\\p{N}_]*(?:（[\\p{L}\\p{N}_%％]+）|\\([\\p{L}\\p{N}_%％]+\\))?")
                || byLabel.containsKey(label)) throw invalid("输出列别名无效或重复");
        if (output.has("hidden") && !output.get("hidden").isBoolean())
            throw invalid("hidden 必须是布尔值");
        boolean hidden = output.path("hidden").asBoolean(false);
        byLabel.put(label, new Column(expression, aggregate, numeric, hidden));
        aggregated |= aggregate;
        if (hidden) return;
        visible.add(expression + " AS " + PgCatalog.ident(label));
        if (!aggregate) groups.add(expression);
    }

    String projection() {
        if (visible.isEmpty()) throw invalid("至少需要一个可见输出列");
        return String.join(", ", visible);
    }

    void appendGroupingAndOrder(StringBuilder sql, JsonNode plan, List<String> bindings) {
        if (aggregated && !groups.isEmpty())
            sql.append(" GROUP BY ").append(String.join(", ", groups));
        var thresholds = new StringJoiner(" AND ");
        for (var condition : conditions) {
            var target = byLabel.get(condition.label());
            if (target == null || !target.aggregate() || !target.numeric())
                throw invalid("汇总条件必须引用已声明的数值统计列");
            bindings.add(condition.value());
            // HAVING cannot refer to a select-list alias in PostgreSQL.
            thresholds.add(
                    target.expression()
                            + " "
                            + condition.operator()
                            + " CAST(? AS pg_catalog.numeric)");
            used.add(condition.label());
        }
        if (thresholds.length() != 0) sql.append(" HAVING ").append(thresholds);
        var order = new StringJoiner(", ");
        for (var item : array(plan, "order", 8)) {
            fields(item, "as", "direction");
            String label = text(item, "as");
            String direction = text(item, "direction").toUpperCase(Locale.ROOT);
            var target = byLabel.get(label);
            if (target == null || !Set.of("ASC", "DESC").contains(direction))
                throw invalid("排序列或方向无效");
            if (target.hidden() && !target.aggregate() && aggregated)
                throw invalid("分组后不可按未显示的明细字段排序");
            order.add(
                    (target.hidden() ? target.expression() : PgCatalog.ident(label))
                            + " "
                            + direction);
            used.add(label);
        }
        if (order.length() > 0) sql.append(" ORDER BY ").append(order);
        byLabel.forEach(
                (label, target) -> {
                    if (target.hidden() && !used.contains(label))
                        throw invalid("未显示的字段必须用于汇总筛选或排序");
                });
    }

    private static String threshold(JsonNode value) {
        if (!value.isTextual() && !value.isNumber()) throw invalid("汇总阈值必须是数值");
        String raw = value.asText();
        if (raw.isEmpty() || raw.length() > 500) throw invalid("汇总阈值无效");
        try {
            var amount = new BigDecimal(raw);
            if (amount.precision() > 500 || amount.scale() < -500 || amount.scale() > 500)
                throw invalid("汇总阈值过长");
            String plain = amount.toPlainString();
            if (plain.length() > 500) throw invalid("汇总阈值过长");
            return plain;
        } catch (NumberFormatException e) {
            throw invalid("汇总阈值必须是数值");
        }
    }
}
