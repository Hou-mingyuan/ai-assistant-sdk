package com.aiassistant.database;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DatabaseScopeSqlTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String ORDERS =
            """
            {"from":"orders","select":[{"column":"orders.amount","aggregate":"SUM","as":"orders_total"}]}
            """;
    static final String RECEIVED =
            """
            {"from":"orders","joins":["fk1"],"select":[{"column":"payments.amount","aggregate":"SUM","as":"received_total"}]}
            """;
    static final String COUNT =
            """
            {"from":"orders","select":[{"column":"*","aggregate":"COUNT","as":"order_count"}]}
            """;

    static PgCatalog fixture() {
        var catalog = new PgCatalog();
        catalog.tables.put(
                "orders",
                Map.of(
                        "id",
                        "integer",
                        "tenant_id",
                        "text",
                        "owner_id",
                        "text",
                        "amount",
                        "numeric",
                        "internal_note",
                        "text"));
        catalog.tables.put(
                "payments",
                Map.of(
                        "id",
                        "integer",
                        "order_id",
                        "integer",
                        "tenant_id",
                        "text",
                        "owner_id",
                        "text",
                        "amount",
                        "numeric"));
        catalog.tables.put(
                "payroll", Map.of("id", "integer", "owner_id", "text", "salary", "numeric"));
        catalog.relations.put(
                "fk1",
                new PgCatalog.Relation(
                        "payments", "orders", List.of(new PgCatalog.Pair("order_id", "id"))));
        return catalog;
    }

    static DatabaseAccessPolicy.Grant grant(String tenant, String user) {
        var rows = Map.of("tenant_id", tenant, "owner_id", user);
        return new DatabaseAccessPolicy.Grant(
                "revision-1",
                Map.of(
                        "orders", new DatabaseAccessPolicy.Table(Set.of("id", "amount"), rows),
                        "payments",
                                new DatabaseAccessPolicy.Table(
                                        Set.of("order_id", "amount"), rows)));
    }

    static SelectPlan plan(String json, PgCatalog catalog) throws Exception {
        return SelectPlan.compile(JSON.readTree(json), catalog, "scoped_orders");
    }

    @Test
    void preservesThePrivateCatalogAndDoesNotExposeScopesOrValues() {
        var original = fixture();
        var visible = original.restrict(grant("red", "alice"));
        String description = visible.describe();
        for (String hidden :
                List.of("payroll", "internal_note", "owner_id", "tenant_id", "alice", "salary"))
            assertFalse(description.contains(hidden));
        assertTrue(description.contains("payments"));
        assertTrue(description.contains("amount"));
        assertTrue(description.contains("fk1"));
        assertTrue(original.describe().contains("payroll"));
        assertFalse(grant("red", "alice").toString().contains("alice"));
        assertFalse(grant("red", "alice").tables().toString().contains("alice"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"from\":\"payroll\",\"select\":[{\"column\":\"*\",\"aggregate\":\"COUNT\",\"as\":\"n\"}]}",
                "{\"from\":\"orders\",\"select\":[{\"column\":\"orders.internal_note\",\"as\":\"text\"}]}",
                "{\"from\":\"orders\",\"select\":[{\"column\":\"orders.tenant_id\",\"as\":\"tenant\"}]}",
                "{\"from\":\"orders\",\"select\":[{\"column\":\"orders.owner_id\",\"as\":\"owner\"}]}",
                "{\"from\":\"orders\",\"select\":[{\"column\":\"orders.amount\",\"multiply\":\"orders.internal_note\",\"as\":\"amount\"}]}",
                "{\"from\":\"orders\",\"select\":[{\"column\":\"orders.id\",\"as\":\"x\"}],\"filters\":[{\"column\":\"orders.owner_id\",\"op\":\"=\",\"value\":\"bob\"}]}",
                "{\"from\":\"orders\",\"select\":[{\"column\":\"orders.id\",\"as\":\"x\"}],\"rowEquals\":{}}",
                "{\"from\":\"orders\",\"select\":[{\"column\":\"orders.id\",\"as\":\"x\"}],\"joins\":[\"fk2\"]}"
            })
    void modelCannotRequestAHiddenObject(String json) {
        var catalog = fixture().restrict(grant("red", "alice"));
        assertThrows(IllegalArgumentException.class, () -> plan(json, catalog));
    }

    @Test
    void removesCompositeRelationshipsWhenEvenOneKeyIsHidden() {
        var catalog = fixture();
        catalog.relations.put(
                "fk2",
                new PgCatalog.Relation(
                        "payments",
                        "orders",
                        List.of(
                                new PgCatalog.Pair("order_id", "id"),
                                new PgCatalog.Pair("owner_id", "owner_id"))));
        var filtered = catalog.restrict(grant("red", "alice"));
        assertEquals(Set.of("fk1"), filtered.relations.keySet());
        var grant =
                new DatabaseAccessPolicy.Grant(
                        "r",
                        Map.of(
                                "orders",
                                new DatabaseAccessPolicy.Table(
                                        Set.of("amount"), Map.of("tenant_id", "red"))));
        assertTrue(catalog.restrict(grant).relations.isEmpty());
        assertThrows(IllegalArgumentException.class, () -> plan(RECEIVED, catalog.restrict(grant)));
    }

    @Test
    void bindsBothSidesBeforeModelFiltersAndQuotesIdentifiers() throws Exception {
        String subject = "O'Brien";
        var catalog = fixture().restrict(grant("red", subject));
        var json = JSON.readTree(RECEIVED);
        ((com.fasterxml.jackson.databind.node.ObjectNode) json)
                .putArray("filters")
                .addObject()
                .put("column", "orders.amount")
                .put("op", ">")
                .put("value", 5);
        var compiled = plan(json.toString(), catalog);
        assertEquals(List.of(subject, "red", subject, "red", "5"), compiled.parameters());
        assertFalse(compiled.sql().contains(subject));
        assertTrue(compiled.sql().contains("\"orders\".\"owner_id\""));
        assertTrue(compiled.sql().contains("\"payments\".\"owner_id\""));
        assertEquals(5, compiled.sql().chars().filter(c -> c == '?').count());
    }

    @Test
    void scopesAreImmutableAndCannotBeRelaxedByChangingHostCollections() {
        var columns = new HashSet<>(Set.of("amount"));
        var rows = new HashMap<>(Map.of("owner_id", "alice"));
        var source = new HashMap<>(Map.of("orders", new DatabaseAccessPolicy.Table(columns, rows)));
        var access = new DatabaseAccessPolicy.Grant("rev", source);
        source.clear();
        columns.add("internal_note");
        rows.put("owner_id", "bob");
        var catalog = fixture().restrict(access);
        assertEquals(Set.of("amount"), catalog.tables.get("orders").keySet());
        assertEquals(Map.of("owner_id", "alice"), catalog.rowScope("orders"));
        assertThrows(UnsupportedOperationException.class, () -> catalog.rowScope("orders").clear());
    }

    @Test
    void cannotUseAnEmptyOrUnknownGuard() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new DatabaseAccessPolicy.Table(Set.of("amount"), Map.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> new DatabaseAccessPolicy.Table(Set.of("amount"), Map.of("owner_id", "")));
        assertThrows(
                IllegalArgumentException.class, () -> new DatabaseAccessPolicy.Grant("", Map.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> new DatabaseAccessPolicy.Subject("red", "\udc00"));
        for (String column : List.of("missing_user", "missing_table")) {
            var grant =
                    new DatabaseAccessPolicy.Grant(
                            "v1",
                            Map.of(
                                    column.equals("missing_table") ? column : "orders",
                                    new DatabaseAccessPolicy.Table(
                                            Set.of("amount"), Map.of(column, "alice"))));
            assertThrows(SecurityException.class, () -> fixture().restrict(grant));
        }
    }
}
