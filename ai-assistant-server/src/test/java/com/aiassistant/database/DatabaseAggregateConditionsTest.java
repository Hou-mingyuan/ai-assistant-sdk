package com.aiassistant.database;

import static com.aiassistant.database.DatabaseScopeSqlTest.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DatabaseAggregateConditionsTest {
    static final String BY_ORDER =
            """
            {"from":"orders","joins":["fk1"],
             "select":[{"column":"orders.id","as":"order_id"},
                       {"column":"payments.amount","aggregate":"SUM","as":"total","hidden":true}],
             "filters":[{"column":"payments.amount","op":">","value":1}],
             "having":[{"as":"total","op":">","value":"85.00"}],
             "order":[{"as":"total","direction":"DESC"}],"limit":3}
            """;

    private static final String BY_COUNT =
            """
            {"from":"orders","select":[{"column":"orders.amount","as":"金额"},
                     {"column":"*","aggregate":"COUNT","as":"数量"}],
             "having":[{"as":"数量","op":">=","value":2}],
             "order":[{"as":"数量","direction":"DESC"}]}
            """;

    private ObjectNode input() throws Exception {
        return (ObjectNode) JSON.readTree(BY_ORDER);
    }

    @Test
    void usesOnlyVisibleColumnsAndBindsTheThresholdAfterBothScopesAndRowFilters() throws Exception {
        var result = plan(BY_ORDER, fixture().restrict(grant("red", "alice")));
        assertEquals(List.of("alice", "red", "alice", "red", "1", "85.00"), result.parameters());
        String sql = result.sql();
        assertTrue(sql.startsWith("SELECT \"orders\".\"id\" AS \"order_id\" FROM "));
        assertTrue(
                sql.contains(
                        " AND \"payments\".\"amount\" > ? GROUP BY \"orders\".\"id\" HAVING SUM(\"payments\".\"amount\") > CAST(? AS pg_catalog.numeric) ORDER BY SUM(\"payments\".\"amount\") DESC LIMIT 3"),
                sql);
        assertFalse(sql.contains("85.00"));
        assertFalse(sql.contains("alice"));
    }

    @Test
    void usesTheActualAggregateNotTheOutputLabelOrARawColumn() throws Exception {
        var result = plan(BY_COUNT, fixture());
        assertEquals(List.of("2"), result.parameters());
        assertTrue(result.sql().contains("COUNT(*) AS \"数量\""));
        assertTrue(
                result.sql()
                        .contains(
                                " HAVING COUNT(*) >= CAST(? AS pg_catalog.numeric) ORDER BY \"数量\" DESC"));
        var selector = BY_COUNT.replace("\"as\":\"数量\"}", "\"as\":\"数量\",\"hidden\":true}");
        var filtered = plan(selector, fixture());
        assertFalse(filtered.sql().contains("AS \"数量\""));
        assertTrue(filtered.sql().contains(" ORDER BY COUNT(*) DESC"));
    }

    @Test
    void permitsRankingByAnUnprojectedAuthorizedFieldOnlyForUngroupedRows() throws Exception {
        String data =
                """
              {"from":"orders","select":[{"column":"orders.id","as":"订单"},
                 {"column":"orders.amount","as":"金额","hidden":true}],
               "order":[{"as":"金额","direction":"DESC"}],"limit":2}
              """;
        var result = plan(data, fixture().restrict(grant("red", "alice")));
        assertTrue(result.sql().startsWith("SELECT \"orders\".\"id\" AS \"订单\" FROM "));
        assertTrue(result.sql().endsWith(" ORDER BY \"orders\".\"amount\" DESC LIMIT 2"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        plan(
                                data.replace("orders.amount", "orders.owner_id"),
                                fixture().restrict(grant("red", "alice"))));
    }

    @Test
    void preservesDecimalsAndBothBoundsInOrder() throws Exception {
        var node = input();
        node.set(
                "having",
                JSON.reader()
                        .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                        .readTree(
                                """
           [{"as":"total","op":">=","value":123456.0000000000000000001},
            {"as":"total","op":"<","value":"2.4e+6"}]
           """));
        var plan = SelectPlan.compile(node, fixture(), "scoped_orders");
        assertEquals(List.of("1", "123456.0000000000000000001", "2400000"), plan.parameters());
        assertFalse(plan.sql().contains("123456"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "null",
                "{}",
                "false",
                "[false]",
                "[{}]",
                "[{\"as\":\"total\",\"op\":\">\",\"value\":null}]",
                "[{\"as\":\"total\",\"op\":\">\",\"value\":true}]",
                "[{\"as\":\"total\",\"op\":\">\",\"value\":\"1元\"}]",
                "[{\"as\":\"total\",\"op\":\"LIKE\",\"value\":10}]",
                "[{\"as\":\"order_id\",\"op\":\">=\",\"value\":1}]",
                "[{\"as\":\"missing\",\"op\":\"=\",\"value\":1}]",
                "[{\"as\":\"total\",\"op\":\"<\",\"value\":\"1e9999999\"}]",
                "[{\"as\":\"total\",\"op\":\"=\",\"value\":\"NaN\"}]",
                "[{\"as\":\"total\",\"op\":\">\",\"value\":0,\"column\":\"orders.amount\"}]"
            })
    void rejectsUnknownFieldsAndMalformedGroupConditions(String invalid) throws Exception {
        var candidate = input();
        candidate.set("having", JSON.readTree(invalid));
        assertThrows(
                IllegalArgumentException.class,
                () -> SelectPlan.compile(candidate, fixture(), "scoped_orders"));
    }

    @Test
    void rejectsExcessiveAndUnreferencedOrInvisibleSelections() throws Exception {
        var node = input();
        var array = node.withArray("having");
        while (array.size() < 9) array.add(array.get(0));
        assertThrows(
                IllegalArgumentException.class,
                () -> SelectPlan.compile(node, fixture(), "scoped_orders"));
        for (String broken :
                List.of(
                        BY_ORDER.replace("\"hidden\":true", "\"hidden\":1"),
                        BY_ORDER.replace(
                                "\"as\":\"order_id\"", "\"as\":\"order_id\",\"hidden\":true"),
                        BY_ORDER.replace("\"aggregate\":\"SUM\",", ""),
                        BY_ORDER.replace("payments.amount", "payments.owner_id"),
                        BY_COUNT.replace(
                                "\"column\":\"orders.amount\"",
                                "\"column\":\"orders.amount\",\"hidden\":true"),
                        BY_COUNT.replace(
                                "\"column\":\"*\",\"aggregate\":\"COUNT\"",
                                "\"column\":\"orders.internal_note\",\"aggregate\":\"MIN\"")))
            assertThrows(IllegalArgumentException.class, () -> plan(broken, fixture()), broken);
        var unused = input();
        unused.remove(List.of("having", "order"));
        assertThrows(
                IllegalArgumentException.class,
                () -> SelectPlan.compile(unused, fixture(), "scoped_orders"));
    }

    @Test
    void acceptsExactSingleTableNamesAndCommonUnitLabelsWithoutChangingTheQuery() throws Exception {
        var authorized = fixture().restrict(grant("red", "alice"));
        var original = plan(BY_COUNT, authorized);
        var simplified =
                plan(
                        BY_COUNT.replace("orders.amount", "amount")
                                .replace("\"*\"", "\"COUNT(*)\""),
                        authorized);
        assertEquals(original, simplified);
        for (String label : List.of("收入（亿元）", "增幅(%)", "增长率（％）")) {
            var withUnits = plan(BY_COUNT.replace("金额", label), authorized);
            assertTrue(withUnits.sql().contains("AS \"" + label + "\""));
        }
        String row =
                BY_COUNT.replace(
                        "\"having\":",
                        "\"filters\":[{\"column\":\"amount\",\"op\":\">\",\"value\":\"0.1\"}],\"having\":");
        assertEquals(List.of("alice", "red", "0.1", "2"), plan(row, authorized).parameters());
    }

    @Test
    void neverGuessesABareColumnAcrossJoinedTablesOrAnUnapprovedName() throws Exception {
        var authorized = fixture().restrict(grant("red", "alice"));
        for (String column :
                List.of("id", "order_id", "amount", "unknown.amount", "orders.owner_id"))
            assertThrows(
                    IllegalArgumentException.class,
                    () -> plan(BY_ORDER.replace("orders.id", column), authorized));
        for (String column :
                List.of(
                        "owner_id",
                        "tenant_id",
                        "internal_note",
                        "salary",
                        "other.amount",
                        "(amount)",
                        "COUNT(amount)"))
            assertThrows(
                    IllegalArgumentException.class,
                    () -> plan(BY_COUNT.replace("orders.amount", column), authorized));
        for (String label : List.of("金额(元", "金额（元)", "金额()", "金额(元) 合计", "金额（元/天）", "金额\\n单位"))
            assertThrows(
                    IllegalArgumentException.class,
                    () -> plan(BY_COUNT.replace("金额", label), authorized));
    }

    @Test
    void hiddenMeasuresAreSubjectToTheSameGrainRules() {
        assertThrows(
                SelectPlan.AmbiguousAggregation.class,
                () -> plan(BY_ORDER.replace("payments.amount", "orders.amount"), fixture()));
    }
}
