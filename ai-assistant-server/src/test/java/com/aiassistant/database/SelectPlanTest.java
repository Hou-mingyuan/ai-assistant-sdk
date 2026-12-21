package com.aiassistant.database;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SelectPlanTest {
    private final ObjectMapper json = new ObjectMapper();
    private final PgCatalog catalog = new PgCatalog();

    SelectPlanTest() {
        catalog.tables.put("items", Map.of("owner", "int", "zone", "int", "price", "numeric"));
        catalog.tables.put("owners", Map.of("id", "int", "zone", "int", "name", "text"));
        catalog.relations.put(
                "items.owner_fk",
                new PgCatalog.Relation(
                        "items",
                        "owners",
                        List.of(
                                new PgCatalog.Pair("owner", "id"),
                                new PgCatalog.Pair("zone", "zone"))));
    }

    @Test
    void aggregateJoinsBothPartsOfForeignKeyAndBindsFilter() throws Exception {
        var result =
                SelectPlan.compile(
                        json.readTree(
                                """
            {"from":"owners","joins":["items.owner_fk"],"select":[{"column":"owners.name","as":"owner"},{"column":"items.price","aggregate":"SUM","as":"total"}],
            "filters":[{"column":"owners.name","op":"=","value":"A'B"}],"order":[{"as":"total","direction":"DESC"}],"limit":900}
            """),
                        catalog,
                        "sales");
        assertEquals(
                """
            SELECT "owners"."name" AS "owner", SUM("items"."price") AS "total" FROM ONLY "sales"."owners" JOIN ONLY "sales"."items" ON "items"."owner" = "owners"."id" AND "items"."zone" = "owners"."zone" WHERE "owners"."name" = ? GROUP BY "owners"."name" ORDER BY "total" DESC LIMIT 100
            """
                        .strip(),
                result.sql());
        assertEquals(List.of("A'B"), result.parameters());
    }

    @Test
    void rejectsRawSqlUnjoinedColumnsAndUnknownOperations() {
        for (var plan :
                List.of(
                        "{\"sql\":\"DELETE FROM items\"}",
                        "{\"from\":\"items\",\"select\":[{\"column\":\"owners.name\",\"as\":\"name\"}]}",
                        "{\"from\":\"items\",\"select\":[{\"column\":\"items.price\",\"aggregate\":\"custom\",\"as\":\"amount\"}]}",
                        "{\"from\":\"items\",\"joins\":[\"unregistered\"],\"select\":[{\"column\":\"items.price\",\"as\":\"price\"}]}"))
            assertThrows(
                    IllegalArgumentException.class,
                    () -> SelectPlan.compile(json.readTree(plan), catalog, "sales"));
    }
}
