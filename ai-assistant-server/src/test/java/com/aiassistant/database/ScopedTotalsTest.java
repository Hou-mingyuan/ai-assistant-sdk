package com.aiassistant.database;

import static com.aiassistant.database.DatabaseScopeSqlTest.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ScopedTotalsTest {
    static final String TOTALS =
            """
      {"from":"orders","preAggregates":[
        {"as":"lines","relation":"fk2","select":[
          {"column":"items.price","multiply":"items.qty","aggregate":"SUM","as":"net"},
          {"column":"*","aggregate":"COUNT","as":"n"}],
         "filters":[{"column":"items.kind","op":"=","value":"product"}]},
        {"as":"received","relation":"fk1","type":"LEFT","select":[
          {"column":"payments.amount","aggregate":"SUM","as":"net"}],
         "filters":[{"column":"payments.amount","op":"<>","value":0}]}],
       "select":[{"column":"orders.amount","aggregate":"SUM","as":"订单金额"},
                 {"column":"lines.net","aggregate":"SUM","as":"明细金额"},
                 {"column":"received.net","aggregate":"SUM","zeroIfNull":true,"as":"净收款"},
                 {"column":"lines.n","aggregate":"SUM","zeroIfNull":true,"as":"明细数"},
                 {"column":"orders.id","aggregate":"COUNT","as":"订单数"}],
       "filters":[{"column":"orders.id","op":">","value":0}],
       "order":[{"as":"订单数","direction":"DESC"}],"limit":7}
      """;

    static PgCatalog catalog(String user) {
        var source = fixture();
        source.tables.put(
                "items",
                Map.of(
                        "order_id",
                        "integer",
                        "price",
                        "numeric(8,2)",
                        "qty",
                        "integer",
                        "kind",
                        "text",
                        "account",
                        "text",
                        "workspace",
                        "text",
                        "private_note",
                        "text"));
        source.relations.put(
                "fk2",
                new PgCatalog.Relation(
                        "items", "orders", List.of(new PgCatalog.Pair("order_id", "id"))));
        var tables = new HashMap<>(grant("red", user).tables());
        tables.put(
                "items",
                new DatabaseAccessPolicy.Table(
                        Set.of("order_id", "price", "qty", "kind"),
                        Map.of("account", user, "workspace", "red")));
        return source.restrict(new DatabaseAccessPolicy.Grant("v2", tables));
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUM", "COUNT", "AVG"})
    void rejectsAmountsOrCountsDuplicatedByRawJoinsRegardlessOfOrder(String fn) throws Exception {
        for (String from : List.of("orders", "items", "payments")) {
            for (String joins : List.of("[\"fk1\",\"fk2\"]", "[\"fk2\",\"fk1\"]")) {
                for (String column : List.of("orders.amount", "payments.amount", "items.price")) {
                    var query =
                            """
                        {"from":"%s","joins":%s,"select":[{"column":"%s","aggregate":"%s","as":"结果"}]}
                        """
                                    .formatted(from, joins, column, fn);
                    var failure =
                            assertThrows(
                                    IllegalArgumentException.class,
                                    () -> plan(query, catalog("alice")),
                                    query);
                    assertTrue(failure.getMessage().contains("重复"));
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "\"column\":\"orders.amount\",\"aggregate\":\"SUM\"",
                "\"column\":\"orders.amount\",\"aggregate\":\"SUM\",\"distinct\":true",
                "\"column\":\"orders.amount\",\"aggregate\":\"AVG\"",
                "\"column\":\"orders.amount\",\"aggregate\":\"COUNT\"",
                "\"column\":\"*\",\"aggregate\":\"COUNT\"",
                "\"column\":\"*\",\"aggregate\":\"COUNT\",\"distinct\":true",
                "\"column\":\"payments.amount\",\"aggregate\":\"SUM\",\"multiply\":\"orders.amount\"",
                "\"column\":\"orders.amount\",\"aggregate\":\"SUM\",\"multiply\":\"payments.amount\"",
                "\"column\":\"orders.amount\",\"aggregate\":\"COUNT\",\"distinct\":\"yes\"",
                "\"column\":\"orders.id\",\"aggregate\":{}",
                "\"column\":\"payments.amount\",\"aggregate\":\"AVG\",\"zeroIfNull\":true"
            })
    void rejectsUnsafeOrAmbiguousAggregates(String fields) {
        String query =
                """
            {"from":"orders","joins":["fk1"],"select":[{%s,"as":"结果"}]}
            """
                        .formatted(fields);
        assertThrows(IllegalArgumentException.class, () -> plan(query, catalog("alice")));
    }

    @Test
    void childGrainRemainsSafeWhenJoiningOnlyParents() throws Exception {
        String query =
                """
           {"from":"orders","joins":["fk1"],
             "select":[{"column":"payments.amount","aggregate":"SUM","as":"净收款"},
                       {"column":"orders.id","aggregate":"COUNT","distinct":true,"as":"订单数"},
                       {"column":"orders.amount","aggregate":"MAX","as":"最大金额"}]}
           """;
        for (String from : List.of("orders", "payments")) {
            var result =
                    plan(
                            query.replace("\"from\":\"orders\"", "\"from\":\"" + from + "\""),
                            catalog("alice"));
            assertTrue(result.sql().contains("COUNT(DISTINCT \"orders\".\"id\")"));
            assertTrue(result.sql().contains("SUM(\"payments\".\"amount\")"));
        }
    }

    @Test
    void everySourceHasItsOwnHiddenGuardsBeforeAggregation() throws Exception {
        String user = "O'Brien";
        var result = plan(TOTALS, catalog(user));
        var sql = result.sql();
        assertEquals(
                List.of(user, "red", "product", user, "red", "0", user, "red", "0"),
                result.parameters());
        assertEquals(9, sql.chars().filter(c -> c == '?').count());
        assertFalse(sql.contains(user) || sql.contains("product"));
        assertEquals(6, sql.split("COLLATE pg_catalog\\.\"C\" = \\?", -1).length - 1);
        assertTrue(
                sql.contains(
                        "CAST(\"items\".\"workspace\" AS pg_catalog.text) COLLATE pg_catalog.\"C\" = ? AND \"items\".\"kind\" = ? GROUP BY \"items\".\"order_id\""));
        assertTrue(
                sql.contains(
                        "CAST(\"payments\".\"tenant_id\" AS pg_catalog.text) COLLATE pg_catalog.\"C\" = ? AND \"payments\".\"amount\" <> ? GROUP BY \"payments\".\"order_id\""));
        assertTrue(
                sql.contains(
                        "CAST(\"orders\".\"tenant_id\" AS pg_catalog.text) COLLATE pg_catalog.\"C\" = ? AND \"orders\".\"id\" > ?"));
        assertTrue(sql.endsWith("ORDER BY \"订单数\" DESC LIMIT 7"));
        assertEquals(1, sql.split("LIMIT", -1).length - 1);
        assertFalse(sql.contains("SUM(DISTINCT"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "items.account",
                "items.workspace",
                "items.private_note",
                "orders.id",
                "payments.amount",
                "lines.net",
                "*"
            })
    void childrenCannotFilterOrSumHiddenOrUnrelatedColumns(String key) {
        for (String field : List.of("items.kind", "items.price", "items.qty")) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> plan(TOTALS.replace(field, key), catalog("alice")));
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "items.price",
                "lines.net",
                "orders.owner_id",
                "payments.amount",
                "received.net"
            })
    void outerFiltersCannotReachSubqueryColumnsOrHiddenKeys(String key) {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        plan(
                                TOTALS.replace("\"orders.id\",\"op\"", "\"" + key + "\",\"op\""),
                                catalog("alice")));
    }

    @Test
    void anAdditionalRawChildMustNotMultiplyAPrecomputedTotal() throws Exception {
        var query = (ObjectNode) JSON.readTree(TOTALS);
        query.withArray("preAggregates").remove(1);
        query.putArray("joins").add("fk1");
        query.putArray("select")
                .addObject()
                .put("column", "lines.net")
                .put("aggregate", "SUM")
                .put("as", "明细");
        assertThrows(
                IllegalArgumentException.class, () -> plan(query.toString(), catalog("alice")));
    }

    @Test
    void allKeysOfACompositeRelationMustBeAuthorizedAndUsed() throws Exception {
        var source = catalog("alice");
        source.relations.put(
                "fk1",
                new PgCatalog.Relation(
                        "payments",
                        "orders",
                        List.of(
                                new PgCatalog.Pair("order_id", "id"),
                                new PgCatalog.Pair("tenant_id", "tenant_id"))));
        assertThrows(IllegalArgumentException.class, () -> plan(TOTALS, source));
        source.relations.put("fk1", new PgCatalog.Relation("payments", "orders", List.of()));
        assertThrows(IllegalArgumentException.class, () -> plan(TOTALS, source));
        source.relations.put(
                "fk1",
                new PgCatalog.Relation(
                        "payments",
                        "orders",
                        List.of(
                                new PgCatalog.Pair("order_id", "id"),
                                new PgCatalog.Pair("amount", "amount"))));
        var sql = plan(TOTALS, source).sql();
        assertTrue(sql.contains("GROUP BY \"payments\".\"order_id\", \"payments\".\"amount\""));
        assertTrue(
                sql.contains(
                        "\"received\".\"__key0\" = \"orders\".\"id\" AND \"received\".\"__key1\" = \"orders\".\"amount\""));
    }

    @Test
    void identifiersWithDotsMustNotChangeOwnership() {
        var source = fixture();
        source.tables.put("orders", Map.of("id", "integer", "payments.amount", "numeric"));
        source.tables.put("orders.payments", Map.of("parent", "integer", "amount", "numeric"));
        source.relations.put(
                "fk2",
                new PgCatalog.Relation(
                        "orders.payments", "orders", List.of(new PgCatalog.Pair("parent", "id"))));
        String query =
                """
            {"from":"orders","joins":["fk2"],"select":[{"column":"orders.payments.amount","aggregate":"SUM","as":"结果"}]}
            """;
        assertThrows(IllegalArgumentException.class, () -> plan(query, source));
    }
}
