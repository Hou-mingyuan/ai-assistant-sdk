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
        Path input = Files.write(work.resolve("cases.sql"), statements, StandardCharsets.UTF_8);
        var output = execute("postgres", input, "--single", "-D", data.toString(), "postgres");
        assertFalse(output.contains("ERROR:") || output.contains("FATAL:"), output);
        for (String value : expected)
            assertTrue(output.contains(value), value + " absent from " + output);
        assertEquals(
                expected.size(), output.lines().filter(line -> line.contains(" = \"")).count());
    }

    private void check(PgCatalog catalog, String json, String amount) throws Exception {
        String name = "case_" + (++next);
        var select = plan(json, catalog);
        // These fixed fixtures contain exactly one projection and no '?' in identifiers.
        String sql = select.sql().replaceFirst(" AS \"[a-z_]+\" FROM ", " AS " + name + " FROM ");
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
