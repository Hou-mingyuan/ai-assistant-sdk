package com.aiassistant.database;

import static com.aiassistant.database.DatabaseScopeSqlTest.*;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

/**
 * Optional real-engine check. Uses a fresh PostgreSQL data directory, never a server, a listening
 * socket or a supplied connection string. The generated SQL is the only input under test; JDBC
 * transport and identity propagation have separate tests.
 */
@EnabledIfEnvironmentVariable(named = "ASSISTANT_TEST_PG_BIN", matches = ".+")
class DatabaseScopePostgresTest {
    @TempDir Path work;
    private final Path bin = Path.of(System.getenv("ASSISTANT_TEST_PG_BIN"));
    private int next;
    private final List<String> statements = new ArrayList<>();
    private final List<String> expected = new ArrayList<>();

    @Test
    void aggregatesOnlyAuthorizedRowsInBothJoinDirections() throws Exception {
        Path data = work.resolve("data");
        var password = new byte[32];
        new java.security.SecureRandom().nextBytes(password);
        Path secret =
                Files.writeString(
                        work.resolve("init.pw"), HexFormat.of().formatHex(password) + "\n");
        execute(
                "initdb",
                null,
                "-D",
                data.toString(),
                "-U",
                "scope_test_bootstrap",
                "--locale=C",
                "--encoding=UTF8",
                "--auth=scram-sha-256",
                "--pwfile=" + secret);
        try (var stream = getClass().getResourceAsStream("/database/isolated-scope.sql")) {
            assertNotNull(stream);
            statements.add(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
        }
        statements.add("SET ROLE sample_scope_reader;");
        statements.add("BEGIN READ ONLY;");
        statements.add("SET LOCAL search_path TO pg_catalog;");
        var full = fixture();
        // Control group: the database reader could access all these rows.
        check(full, ORDERS, "1450.00");
        check(full, RECEIVED, "1810.00");
        check(full, COUNT, "3");
        var red = full.restrict(grant("red", "alice"));
        var bob = full.restrict(grant("red", "bob"));
        var blue = full.restrict(grant("blue", "alice"));
        String reversed = RECEIVED.replace("\"from\":\"orders\"", "\"from\":\"payments\"");
        for (var sql : List.of(RECEIVED, reversed)) {
            check(red, sql, "80.00");
            check(bob, sql, "90.00");
            check(blue, sql, "990.00");
        }
        check(red, ORDERS, "120.00");
        check(bob, ORDERS, "340.00");
        check(blue, ORDERS, "990.00");
        // The full reader can see three groups. Alice's payment in a different user's
        // order and Bob's payment in Alice's order must not affect either scoped sum.
        checkGroups(full, "3:1,2,3");
        checkGroups(red, "0:none");
        checkGroups(bob, "1:2");
        checkGroups(blue, "1:3");
        check(red, COUNT, "1");
        check(full.restrict(grant("red", "ALICE")), COUNT, "0");
        check(full.restrict(grant("blue", "bob")), COUNT, "0");
        check(full.restrict(grant("red", "nobody")), COUNT, "0");
        check(full.restrict(grant("red", "O'Brien")), COUNT, "0");
        check(
                red,
                """
           {"from":"orders","select":[{"column":"*","aggregate":"COUNT","as":"n"}],
             "filters":[{"column":"orders.amount","op":">","value":"200"}]}
           """,
                "0");
        statements.add("ROLLBACK;");
        statements.add("RESET ROLE;");
        try (var stream = getClass().getResourceAsStream("/database/isolated-totals.sql")) {
            assertNotNull(stream);
            statements.add(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
        }
        statements.add("SET ROLE sample_scope_reader;");
        statements.add("BEGIN READ ONLY;");
        statements.add("SET LOCAL search_path TO pg_catalog;");
        var scoped = ScopedTotalsTest.catalog("alice");
        var totals = ScopedTotalsTest.TOTALS;
        // Two orders have the same amount. The first has two items and three
        // signed receipts. The other two parents have no accessible children.
        checkTotals(scoped, totals, "270.00|240.00|205.00|3|4");
        checkTotals(
                scoped,
                totals.replace("\"as\":\"lines\"", "\"type\":\"INNER\",\"as\":\"lines\""),
                "240.00|240.00|205.00|3|2");
        checkTotals(
                scoped,
                totals.replace(
                        "\"orders.id\",\"op\":\">\",\"value\":0",
                        "\"orders.id\",\"op\":\"=\",\"value\":1"),
                "120.00|120.00|85.00|2|1");
        checkTotals(
                scoped,
                totals.replace(
                        "\"orders.id\",\"op\":\">\",\"value\":0",
                        "\"orders.id\",\"op\":\"=\",\"value\":5"),
                "30.00|NULL|0|0|1");
        checkTotals(ScopedTotalsTest.catalog("nobody"), totals, "NULL|NULL|0|0|0");
        checkTotals(
                ScopedTotalsTest.catalog("nobody"),
                totals.replace(
                        "\"lines.n\",\"aggregate\":\"SUM\",\"zeroIfNull\":true",
                        "\"lines.n\",\"aggregate\":\"SUM\""),
                "NULL|NULL|0|0|0");
        check(
                scoped,
                """
           {"from":"orders","joins":["fk1","fk2"],"select":[{"column":"orders.id","aggregate":"COUNT","distinct":true,"as":"n"}]}
           """,
                "2");
        statements.add("ROLLBACK;");
        Path input = Files.write(work.resolve("cases.sql"), statements, StandardCharsets.UTF_8);
        var output = execute("postgres", input, "--single", "-D", data.toString(), "postgres");
        assertFalse(output.contains("ERROR:") || output.contains("FATAL:"), output);
        for (String value : expected)
            assertTrue(output.contains(value), value + " absent from " + output);
        assertEquals(
                expected.size(), output.lines().filter(line -> line.contains(" = \"")).count());
    }

    private void checkGroups(PgCatalog catalog, String groups) throws Exception {
        var query = plan(DatabaseAggregateConditionsTest.BY_ORDER, catalog);
        String name = "groups_" + (++next);
        String sql =
                "SELECT count(*)::text || ':' || COALESCE(string_agg(order_id::text, ',' ORDER BY order_id),'none') AS "
                        + name
                        + " FROM ("
                        + query.sql()
                        + ") q";
        executeCase(name, query, sql, groups);
    }

    private void check(PgCatalog catalog, String json, String amount) throws Exception {
        String name = "case_" + (++next);
        var select = plan(json, catalog);
        // These fixed fixtures contain exactly one projection and no '?' in identifiers.
        String sql = select.sql().replaceFirst(" AS \"[a-z_]+\" FROM ", " AS " + name + " FROM ");
        executeCase(name, select, sql, amount);
    }

    private void checkTotals(PgCatalog catalog, String json, String amounts) throws Exception {
        String name = "totals_" + (++next);
        var select = plan(json, catalog);
        String sql =
                "SELECT COALESCE(\"订单金额\"::text,'NULL') || '|' || COALESCE(\"明细金额\"::text,'NULL') || '|' || \"净收款\" || '|' || \"明细数\" || '|' || \"订单数\" AS "
                        + name
                        + " FROM ("
                        + select.sql()
                        + ") q";
        executeCase(name, select, sql, amounts);
    }

    private void executeCase(String name, SelectPlan select, String sql, String amount) {
        for (int i = 1; i <= select.parameters().size(); i++)
            sql = sql.replaceFirst("\\?", java.util.regex.Matcher.quoteReplacement("$" + i));
        assertFalse(sql.contains("?"));
        statements.add("PREPARE " + name + " AS " + sql + ";");
        var params =
                select.parameters().stream()
                        .map(value -> "'" + value.replace("'", "''") + "'")
                        .toList();
        statements.add(
                "EXECUTE "
                        + name
                        + (params.isEmpty() ? "" : "(" + String.join(",", params) + ")")
                        + ";");
        expected.add(name + " = \"" + amount + "\"");
    }

    private String execute(String command, Path input, String... args) throws Exception {
        String suffix = System.getProperty("os.name").startsWith("Windows") ? ".exe" : "";
        Path executable = bin.resolve(command + suffix).toRealPath();
        var invocation = new ArrayList<>(List.of(executable.toString()));
        invocation.addAll(Arrays.asList(args));
        Path out = work.resolve(command + ".log");
        var builder =
                new ProcessBuilder(invocation)
                        .directory(work.toFile())
                        .redirectErrorStream(true)
                        .redirectOutput(out.toFile());
        builder.environment().keySet().removeIf(key -> key.startsWith("PG"));
        builder.environment().put("LC_ALL", "C");
        if (input != null) builder.redirectInput(input.toFile());
        Process process = builder.start();
        try {
            process.getOutputStream().close();
            assertTrue(process.waitFor(45, TimeUnit.SECONDS), command + " timed out");
            String text = Files.readString(out);
            assertEquals(0, process.exitValue(), text);
            return text;
        } finally {
            if (process.isAlive()) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        }
    }
}
